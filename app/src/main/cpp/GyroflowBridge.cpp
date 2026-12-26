#include "GyroflowBridge.hpp"
#include "gyroflow_ffi.h"

#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstring>

namespace rawcine {

namespace {

constexpr const char* kLogTag = "RawCineGyro";
constexpr double kEpsilon = 1e-12;

std::array<double, 9> mat3Mul(const std::array<double, 9>& a, const std::array<double, 9>& b) noexcept {
    std::array<double, 9> r{};
    for (int row = 0; row < 3; ++row) {
        for (int col = 0; col < 3; ++col) {
            r[row * 3 + col] =
                a[row * 3 + 0] * b[0 * 3 + col] +
                a[row * 3 + 1] * b[1 * 3 + col] +
                a[row * 3 + 2] * b[2 * 3 + col];
        }
    }
    return r;
}

}  // namespace

GyroflowBridge::GyroflowBridge() noexcept {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    mRustHandle = gf_engine_create();
    if (mRustHandle == nullptr) {
        setError("gf_engine_create() returned null");
    }
#endif
}

GyroflowBridge::~GyroflowBridge() {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (mRustHandle != nullptr) {
        gf_engine_destroy(mRustHandle);
        mRustHandle = nullptr;
    }
#endif
}

bool GyroflowBridge::isGyroflowCoreLinked() noexcept {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    return true;
#else
    return false;
#endif
}

const char* GyroflowBridge::getBackendName() noexcept {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    return "gyroflow_core";
#else
    return "native_so3";
#endif
}

void GyroflowBridge::setError(std::string msg) {
    mLastError = std::move(msg);
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s", mLastError.c_str());
}

GyroflowStatus GyroflowBridge::configure(const StabilizationConfig& config) {
    std::lock_guard<std::mutex> lock(mMutex);

    if (config.width <= 0 || config.height <= 0 || config.fps <= 0.0 || config.frameCount <= 0) {
        setError("Invalid stabilization configuration dimensions or timing");
        return GyroflowStatus::InvalidArg;
    }

    mConfig = config;
    mConfig.smoothness = std::clamp(config.smoothness, 0.0, 1.0);
    mConfig.maxZoomPercent = std::clamp(config.maxZoomPercent, 100.0, 200.0);
    mConfig.readoutTimeMs = std::max(0.0, config.readoutTimeMs);
    mConfig.rowBands = std::clamp(config.rowBands, 1, 128);

    // Default pinhole intrinsics if user has not provided a calibrated lens profile yet
    if (mLens.fx <= 0.0f || mLens.fy <= 0.0f) {
        const float focal = static_cast<float>(std::max(mConfig.width, mConfig.height)) * 0.85f;
        mLens = LensCalibration{
            .fx = focal,
            .fy = focal,
            .cx = static_cast<float>(mConfig.width) * 0.5f,
            .cy = static_cast<float>(mConfig.height) * 0.5f,
        };
    }

#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (mRustHandle == nullptr) {
        return GyroflowStatus::InvalidHandle;
    }
    const int32_t rc = gf_engine_configure(
        mRustHandle,
        mConfig.width,
        mConfig.height,
        mConfig.fps,
        mConfig.frameCount,
        mConfig.readoutTimeMs,
        mConfig.smoothness,
        mConfig.maxZoomPercent
    );
    if (rc != GF_OK) {
        setError("gf_engine_configure failed with code " + std::to_string(rc));
        return GyroflowStatus::ComputeFailed;
    }
#endif

    mConfigured = true;
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Configured backend=%s | %dx%d @ %.3f fps | readout=%.2fms | smoothness=%.2f | bands=%d",
        getBackendName(),
        mConfig.width,
        mConfig.height,
        mConfig.fps,
        mConfig.readoutTimeMs,
        mConfig.smoothness,
        mConfig.rowBands
    );
    return GyroflowStatus::Ok;
}

GyroflowStatus GyroflowBridge::setLensCalibration(const LensCalibration& lens) {
    std::lock_guard<std::mutex> lock(mMutex);
    if (lens.fx <= 0.0f || lens.fy <= 0.0f) {
        setError("Lens focal length fx/fy must be > 0");
        return GyroflowStatus::InvalidArg;
    }
    mLens = lens;

#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (mRustHandle == nullptr) {
        return GyroflowStatus::InvalidHandle;
    }
    GfLensParams cLens{
        .fx = lens.fx,
        .fy = lens.fy,
        .cx = lens.cx,
        .cy = lens.cy,
        .k1 = lens.k1,
        .k2 = lens.k2,
        .k3 = lens.k3,
        .k4 = lens.k4,
    };
    const int32_t rc = gf_engine_set_lens(mRustHandle, &cLens);
    if (rc != GF_OK) {
        setError("gf_engine_set_lens failed with code " + std::to_string(rc));
        return GyroflowStatus::ComputeFailed;
    }
#endif
    return GyroflowStatus::Ok;
}

GyroflowStatus GyroflowBridge::loadImuSamples(
    const std::vector<MotionSample>& gyroSamples,
    const std::vector<MotionSample>& accelSamples,
    int64_t syncOffsetNs
) {
    std::lock_guard<std::mutex> lock(mMutex);
    if (gyroSamples.empty()) {
        mHasImu = false;
        mTimeline.clear();
        setError("No gyroscope samples provided");
        return GyroflowStatus::NoImuData;
    }

    mConfig.syncOffsetNs = syncOffsetNs;

#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (mRustHandle == nullptr) {
        return GyroflowStatus::InvalidHandle;
    }
    std::vector<GfMotionSample> cGyro;
    cGyro.reserve(gyroSamples.size());
    for (const auto& s : gyroSamples) {
        cGyro.push_back(GfMotionSample{s.timestampNs, s.x, s.y, s.z});
    }
    std::vector<GfMotionSample> cAccel;
    cAccel.reserve(accelSamples.size());
    for (const auto& s : accelSamples) {
        cAccel.push_back(GfMotionSample{s.timestampNs, s.x, s.y, s.z});
    }

    const int32_t rc = gf_engine_load_imu(
        mRustHandle,
        cGyro.data(),
        cGyro.size(),
        cAccel.empty() ? nullptr : cAccel.data(),
        cAccel.size(),
        syncOffsetNs
    );
    if (rc != GF_OK) {
        setError("gf_engine_load_imu failed with code " + std::to_string(rc));
        return GyroflowStatus::ComputeFailed;
    }
#else
    (void)accelSamples;
    integrateAndSmoothNative(gyroSamples);
#endif

    mHasImu = true;
    return GyroflowStatus::Ok;
}

GyroflowStatus GyroflowBridge::computeFrameWarp(
    int32_t frameIndex,
    int64_t timestampNs,
    FrameWarpResult& outResult
) {
    std::lock_guard<std::mutex> lock(mMutex);
    if (!mConfigured) {
        setError("GyroflowBridge::configure must be called before computeFrameWarp");
        return GyroflowStatus::InvalidArg;
    }
    if (!mHasImu) {
        return GyroflowStatus::NoImuData;
    }

#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (mRustHandle == nullptr) {
        return GyroflowStatus::InvalidHandle;
    }
    const int32_t maxRows = mConfig.rowBands;
    outResult.rowMatrices.assign(static_cast<size_t>(maxRows) * 9u, 0.0f);
    GfFrameWarpParams cParams{};

    const int32_t rc = gf_engine_compute_frame_warp(
        mRustHandle,
        frameIndex,
        timestampNs + mConfig.syncOffsetNs,
        outResult.rowMatrices.data(),
        static_cast<size_t>(maxRows),
        &cParams
    );
    if (rc != GF_OK) {
        setError("gf_engine_compute_frame_warp failed with code " + std::to_string(rc));
        return GyroflowStatus::ComputeFailed;
    }
    outResult.rowCount = cParams.row_count;
    outResult.rowMatrices.resize(static_cast<size_t>(cParams.row_count) * 9u);
    outResult.width = cParams.width;
    outResult.height = cParams.height;
    outResult.cropScale = cParams.crop_scale;
    outResult.readoutTimeMs = cParams.readout_time_ms;
    outResult.timestampNs = cParams.timestamp_ns;
    outResult.lens = LensCalibration{
        .fx = cParams.fx,
        .fy = cParams.fy,
        .cx = cParams.cx,
        .cy = cParams.cy,
        .k1 = cParams.k1,
        .k2 = cParams.k2,
        .k3 = cParams.k3,
        .k4 = cParams.k4,
    };
    return GyroflowStatus::Ok;
#else
    (void)frameIndex;
    const int32_t rows = mConfig.rowBands;
    outResult.rowCount = rows;
    outResult.width = mConfig.width;
    outResult.height = mConfig.height;
    outResult.lens = mLens;
    outResult.readoutTimeMs = static_cast<float>(mConfig.readoutTimeMs);
    outResult.timestampNs = timestampNs;
    outResult.rowMatrices.resize(static_cast<size_t>(rows) * 9u);

    const int64_t readoutNs = static_cast<int64_t>(mConfig.readoutTimeMs * 1e6);
    const int64_t centerTsNs = timestampNs + mConfig.syncOffsetNs;
    const Quat qSmoothCenter = interpolateOrientation(centerTsNs, /*smoothed=*/true);

    float maxCrop = 1.0f;
    for (int32_t r = 0; r < rows; ++r) {
        // Fraction from top (-0.5) to bottom (+0.5) of sensor readout window
        const double frac = (rows > 1)
            ? (static_cast<double>(r) / static_cast<double>(rows - 1)) - 0.5
            : 0.0;
        const int64_t rowTsNs = centerTsNs + static_cast<int64_t>(frac * static_cast<double>(readoutNs));

        const Quat qRawRow = interpolateOrientation(rowTsNs, /*smoothed=*/false);
        // Corrective rotation maps distorted/shaken input ray into stabilized reference frame
        const Quat qCorr = normalize(multiply(qSmoothCenter, conjugate(qRawRow)));
        const auto rCorr = quatToMat3(qCorr);
        const auto h = buildHomography(rCorr, mLens);

        std::memcpy(
            outResult.rowMatrices.data() + static_cast<size_t>(r) * 9u,
            h.data(),
            sizeof(float) * 9u
        );
        maxCrop = std::max(maxCrop, estimateCropScale(h));
    }

    const float zoomCap = static_cast<float>(mConfig.maxZoomPercent / 100.0);
    outResult.cropScale = std::clamp(maxCrop, 1.0f, zoomCap);
    return GyroflowStatus::Ok;
#endif
}

void GyroflowBridge::integrateAndSmoothNative(const std::vector<MotionSample>& gyro) {
    // Ensure ascending nanosecond timestamp order before SO(3) integration.
    std::vector<MotionSample> sorted = gyro;
    std::sort(sorted.begin(), sorted.end(), [](const MotionSample& a, const MotionSample& b) {
        return a.timestampNs < b.timestampNs;
    });

    mTimeline.clear();
    mTimeline.reserve(sorted.size());

    Quat current{};
    for (size_t i = 0; i < sorted.size(); ++i) {
        if (i > 0) {
            const double dtSec = static_cast<double>(sorted[i].timestampNs - sorted[i - 1].timestampNs) * 1e-9;
            // Clamp pathological gaps (> 200ms) to avoid quaternion blow-up on dropped packets
            const double safeDt = std::clamp(dtSec, 0.0, 0.2);
            const auto& prev = sorted[i - 1];
            const auto& curr = sorted[i];
            // Trapezoidal midpoint integration of angular velocity (rad/s) on SO(3)
            const double wx = 0.5 * (static_cast<double>(prev.x) + static_cast<double>(curr.x));
            const double wy = 0.5 * (static_cast<double>(prev.y) + static_cast<double>(curr.y));
            const double wz = 0.5 * (static_cast<double>(prev.z) + static_cast<double>(curr.z));
            const Quat dq = fromAngularVelocity(wx, wy, wz, safeDt);
            current = normalize(multiply(current, dq));
        }
        mTimeline.push_back(IntegratedSample{
            .timestampNs = sorted[i].timestampNs,
            .raw = current,
            .smoothed = current,
        });
    }

    // Zero-phase bidirectional exponential SLERP smoothing (eliminates phase lag).
    // smoothness 0.0 -> ~20ms time constant; smoothness 1.0 -> ~1200ms time constant.
    const double tauSec = 0.02 + (mConfig.smoothness * mConfig.smoothness) * 1.18;
    const size_t n = mTimeline.size();
    if (n < 2) {
        return;
    }

    std::vector<Quat> forward(n);
    forward[0] = mTimeline[0].raw;
    for (size_t i = 1; i < n; ++i) {
        const double dtSec = std::max(
            0.0,
            static_cast<double>(mTimeline[i].timestampNs - mTimeline[i - 1].timestampNs) * 1e-9
        );
        const double alpha = 1.0 - std::exp(-dtSec / tauSec);
        forward[i] = slerp(forward[i - 1], mTimeline[i].raw, alpha);
    }

    mTimeline[n - 1].smoothed = forward[n - 1];
    for (size_t i = n - 1; i-- > 0;) {
        const double dtSec = std::max(
            0.0,
            static_cast<double>(mTimeline[i + 1].timestampNs - mTimeline[i].timestampNs) * 1e-9
        );
        const double alpha = 1.0 - std::exp(-dtSec / tauSec);
        mTimeline[i].smoothed = slerp(mTimeline[i + 1].smoothed, forward[i], alpha);
    }
}

GyroflowBridge::Quat GyroflowBridge::interpolateOrientation(
    int64_t timestampNs,
    bool smoothed
) const noexcept {
    if (mTimeline.empty()) {
        return Quat{};
    }
    if (timestampNs <= mTimeline.front().timestampNs) {
        return smoothed ? mTimeline.front().smoothed : mTimeline.front().raw;
    }
    if (timestampNs >= mTimeline.back().timestampNs) {
        return smoothed ? mTimeline.back().smoothed : mTimeline.back().raw;
    }

    auto it = std::lower_bound(
        mTimeline.begin(),
        mTimeline.end(),
        timestampNs,
        [](const IntegratedSample& s, int64_t ts) { return s.timestampNs < ts; }
    );
    if (it == mTimeline.begin()) {
        return smoothed ? it->smoothed : it->raw;
    }
    const auto& hi = *it;
    const auto& lo = *(it - 1);
    const double span = static_cast<double>(hi.timestampNs - lo.timestampNs);
    const double t = (span > 0.0)
        ? std::clamp(static_cast<double>(timestampNs - lo.timestampNs) / span, 0.0, 1.0)
        : 0.0;

    return smoothed ? slerp(lo.smoothed, hi.smoothed, t) : slerp(lo.raw, hi.raw, t);
}

float GyroflowBridge::estimateCropScale(const std::array<float, 9>& h) const noexcept {
    const float w = static_cast<float>(mConfig.width);
    const float hgt = static_cast<float>(mConfig.height);
    const float halfW = w * 0.5f;
    const float halfH = hgt * 0.5f;

    const std::array<std::pair<float, float>, 4> corners = {{
        {0.0f, 0.0f},
        {w, 0.0f},
        {0.0f, hgt},
        {w, hgt},
    }};

    float requiredScale = 1.0f;
    for (const auto& [cx, cy] : corners) {
        const float px = h[0] * cx + h[1] * cy + h[2];
        const float py = h[3] * cx + h[4] * cy + h[5];
        const float pz = h[6] * cx + h[7] * cy + h[8];
        if (std::fabs(pz) < 1e-5f) continue;

        const float dx = std::fabs((px / pz) - halfW);
        const float dy = std::fabs((py / pz) - halfH);
        if (dx > 1e-3f) requiredScale = std::max(requiredScale, halfW / dx);
        if (dy > 1e-3f) requiredScale = std::max(requiredScale, halfH / dy);
    }
    return requiredScale;
}

GyroflowBridge::Quat GyroflowBridge::normalize(const Quat& q) noexcept {
    const double norm = std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
    if (norm < kEpsilon) {
        return Quat{};
    }
    const double inv = 1.0 / norm;
    return Quat{q.w * inv, q.x * inv, q.y * inv, q.z * inv};
}

GyroflowBridge::Quat GyroflowBridge::conjugate(const Quat& q) noexcept {
    return Quat{q.w, -q.x, -q.y, -q.z};
}

GyroflowBridge::Quat GyroflowBridge::multiply(const Quat& a, const Quat& b) noexcept {
    return Quat{
        a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
        a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
    };
}

GyroflowBridge::Quat GyroflowBridge::fromAngularVelocity(
    double wx, double wy, double wz, double dtSec
) noexcept {
    const double theta = std::sqrt(wx * wx + wy * wy + wz * wz) * dtSec;
    if (theta < kEpsilon) {
        return normalize(Quat{1.0, 0.5 * wx * dtSec, 0.5 * wy * dtSec, 0.5 * wz * dtSec});
    }
    const double halfTheta = 0.5 * theta;
    const double s = std::sin(halfTheta) / theta;
    return Quat{std::cos(halfTheta), wx * dtSec * s, wy * dtSec * s, wz * dtSec * s};
}

GyroflowBridge::Quat GyroflowBridge::slerp(const Quat& a, const Quat& bIn, double t) noexcept {
    double dot = a.w * bIn.w + a.x * bIn.x + a.y * bIn.y + a.z * bIn.z;
    Quat b = bIn;
    if (dot < 0.0) {
        dot = -dot;
        b = Quat{-b.w, -b.x, -b.y, -b.z};
    }
    if (dot > 0.9995) {
        return normalize(Quat{
            a.w + t * (b.w - a.w),
            a.x + t * (b.x - a.x),
            a.y + t * (b.y - a.y),
            a.z + t * (b.z - a.z),
        });
    }
    const double theta0 = std::acos(std::clamp(dot, -1.0, 1.0));
    const double theta = theta0 * t;
    const double sinTheta0 = std::sin(theta0);
    const double s0 = std::cos(theta) - dot * std::sin(theta) / sinTheta0;
    const double s1 = std::sin(theta) / sinTheta0;
    return Quat{
        s0 * a.w + s1 * b.w,
        s0 * a.x + s1 * b.x,
        s0 * a.y + s1 * b.y,
        s0 * a.z + s1 * b.z,
    };
}

std::array<double, 9> GyroflowBridge::quatToMat3(const Quat& q) noexcept {
    const double xx = q.x * q.x;
    const double yy = q.y * q.y;
    const double zz = q.z * q.z;
    const double xy = q.x * q.y;
    const double xz = q.x * q.z;
    const double yz = q.y * q.z;
    const double wx = q.w * q.x;
    const double wy = q.w * q.y;
    const double wz = q.w * q.z;

    return {
        1.0 - 2.0 * (yy + zz), 2.0 * (xy - wz),       2.0 * (xz + wy),
        2.0 * (xy + wz),       1.0 - 2.0 * (xx + zz), 2.0 * (yz - wx),
        2.0 * (xz - wy),       2.0 * (yz + wx),       1.0 - 2.0 * (xx + yy),
    };
}

std::array<float, 9> GyroflowBridge::buildHomography(
    const std::array<double, 9>& rCorr,
    const LensCalibration& lens
) noexcept {
    const double fx = static_cast<double>(lens.fx);
    const double fy = static_cast<double>(lens.fy);
    const double cx = static_cast<double>(lens.cx);
    const double cy = static_cast<double>(lens.cy);

    const std::array<double, 9> k = {
        fx, 0.0, cx,
        0.0, fy, cy,
        0.0, 0.0, 1.0,
    };
    const std::array<double, 9> kInv = {
        1.0 / fx, 0.0,      -cx / fx,
        0.0,      1.0 / fy, -cy / fy,
        0.0,      0.0,       1.0,
    };

    const auto h = mat3Mul(mat3Mul(k, rCorr), kInv);
    const double invScale = (std::fabs(h[8]) > 1e-9) ? (1.0 / h[8]) : 1.0;

    return {
        static_cast<float>(h[0] * invScale),
        static_cast<float>(h[1] * invScale),
        static_cast<float>(h[2] * invScale),
        static_cast<float>(h[3] * invScale),
        static_cast<float>(h[4] * invScale),
        static_cast<float>(h[5] * invScale),
        static_cast<float>(h[6] * invScale),
        static_cast<float>(h[7] * invScale),
        1.0f,
    };
}

const char* gyroflowStatusToString(GyroflowStatus status) noexcept {
    switch (status) {
        case GyroflowStatus::Ok: return "OK";
        case GyroflowStatus::InvalidHandle: return "INVALID_HANDLE";
        case GyroflowStatus::InvalidArg: return "INVALID_ARG";
        case GyroflowStatus::NoImuData: return "NO_IMU_DATA";
        case GyroflowStatus::ComputeFailed: return "COMPUTE_FAILED";
        default: return "UNKNOWN_ERROR";
    }
}

}  // namespace rawcine
