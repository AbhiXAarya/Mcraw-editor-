#include "GyroflowBridge.hpp"
#include "gyroflow_ffi.h"

#include <android/log.h>
#include <algorithm>
#include <string>
#include <utility>
#include <vector>

namespace rawcine {

namespace {

constexpr const char* kLogTag = "RawCineGyro";
constexpr const char* kUnavailableMsg =
    "Gyroflow Core (libgyroflow_core.so) is not bundled in this build.";

std::string readRustLastError() {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    char buf[1024]{};
    const size_t n = gf_engine_copy_last_error(buf, sizeof(buf));
    if (n > 0) {
        return std::string(buf, n);
    }
#endif
    return {};
}

}  // namespace

void GyroflowBridge::initAndroid(void* javaVm, void* appContext) noexcept {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    if (javaVm != nullptr && appContext != nullptr) {
        gf_engine_init_android(javaVm, appContext);
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "Initialized Gyroflow Android context (ndk-context)");
    }
#else
    (void)javaVm;
    (void)appContext;
#endif
}

GyroflowBridge::GyroflowBridge() noexcept {
#if defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE
    mRustHandle = gf_engine_create();
    if (mRustHandle == nullptr) {
        const std::string detail = readRustLastError();
        if (!detail.empty()) {
            setError("gf_engine_create() failed: " + detail);
        } else {
            setError("gf_engine_create() returned null");
        }
    }
#else
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "%s", kUnavailableMsg);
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
    return "unavailable";
#endif
}

void GyroflowBridge::setError(std::string msg) {
    mLastError = std::move(msg);
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s", mLastError.c_str());
}

GyroflowStatus GyroflowBridge::configure(const StabilizationConfig& config) {
    std::lock_guard<std::mutex> lock(mMutex);

#if !(defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE)
    (void)config;
    setError(kUnavailableMsg);
    return GyroflowStatus::EngineUnavailable;
#else
    if (config.width <= 0 || config.height <= 0 || config.fps <= 0.0 || config.frameCount <= 0) {
        setError("Invalid stabilization configuration dimensions or timing");
        return GyroflowStatus::InvalidArg;
    }

    mConfig = config;
    mConfig.smoothness = std::clamp(config.smoothness, 0.0, 1.0);
    mConfig.maxZoomPercent = std::clamp(config.maxZoomPercent, 100.0, 200.0);
    mConfig.lowPassHz = std::clamp(config.lowPassHz, 0.0, 500.0);
    mConfig.horizonLockAmount = std::clamp(config.horizonLockAmount, 0.0, 1.0);
    mConfig.readoutTimeMs = std::max(0.0, config.readoutTimeMs);
    mConfig.rowBands = std::clamp(config.rowBands, 1, 128);

    // Default pinhole intrinsics if user has not selected a lens profile yet
    if (mLens.fx <= 0.0f || mLens.fy <= 0.0f) {
        const float focal = static_cast<float>(std::max(mConfig.width, mConfig.height)) * 0.85f;
        mLens = LensCalibration{
            .fx = focal,
            .fy = focal,
            .cx = static_cast<float>(mConfig.width) * 0.5f,
            .cy = static_cast<float>(mConfig.height) * 0.5f,
        };
    }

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
        mConfig.maxZoomPercent,
        mConfig.lowPassHz,
        mConfig.horizonLockAmount
    );
    if (rc != GF_OK) {
        const std::string detail = readRustLastError();
        setError("gf_engine_configure failed with code " + std::to_string(rc) +
                 (detail.empty() ? "" : ": " + detail));
        return GyroflowStatus::ComputeFailed;
    }

    mConfigured = true;
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Configured Gyroflow Core | %dx%d @ %.3f fps | readout=%.2fms | smoothness=%.2f | maxZoom=%.0f%% | lpf=%.0fHz | hlock=%.2f | bands=%d",
        mConfig.width,
        mConfig.height,
        mConfig.fps,
        mConfig.readoutTimeMs,
        mConfig.smoothness,
        mConfig.maxZoomPercent,
        mConfig.lowPassHz,
        mConfig.horizonLockAmount,
        mConfig.rowBands
    );
    return GyroflowStatus::Ok;
#endif
}

GyroflowStatus GyroflowBridge::setLensCalibration(const LensCalibration& lens) {
    std::lock_guard<std::mutex> lock(mMutex);

#if !(defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE)
    (void)lens;
    setError(kUnavailableMsg);
    return GyroflowStatus::EngineUnavailable;
#else
    if (lens.fx <= 0.0f || lens.fy <= 0.0f) {
        setError("Lens focal length fx/fy must be > 0");
        return GyroflowStatus::InvalidArg;
    }
    mLens = lens;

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
        const std::string detail = readRustLastError();
        setError("gf_engine_set_lens failed with code " + std::to_string(rc) +
                 (detail.empty() ? "" : ": " + detail));
        return GyroflowStatus::ComputeFailed;
    }
    return GyroflowStatus::Ok;
#endif
}

GyroflowStatus GyroflowBridge::loadImuSamples(
    const std::vector<MotionSample>& gyroSamples,
    const std::vector<MotionSample>& accelSamples,
    int64_t syncOffsetNs,
    const std::string& imuOrientation
) {
    std::lock_guard<std::mutex> lock(mMutex);

#if !(defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE)
    (void)gyroSamples;
    (void)accelSamples;
    (void)syncOffsetNs;
    (void)imuOrientation;
    mHasImu = false;
    setError(kUnavailableMsg);
    return GyroflowStatus::EngineUnavailable;
#else
    if (gyroSamples.empty()) {
        mHasImu = false;
        setError("No gyroscope samples provided");
        return GyroflowStatus::NoImuData;
    }

    mConfig.syncOffsetNs = syncOffsetNs;
    const std::string safeOrient = (imuOrientation.size() == 3) ? imuOrientation : "XYZ";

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
        syncOffsetNs,
        safeOrient.c_str()
    );
    if (rc != GF_OK) {
        const std::string detail = readRustLastError();
        setError("gf_engine_load_imu failed with code " + std::to_string(rc) +
                 (detail.empty() ? "" : ": " + detail));
        return GyroflowStatus::ComputeFailed;
    }

    mHasImu = true;
    return GyroflowStatus::Ok;
#endif
}

GyroflowStatus GyroflowBridge::computeFrameWarp(
    int32_t frameIndex,
    int64_t timestampNs,
    FrameWarpResult& outResult
) {
    std::lock_guard<std::mutex> lock(mMutex);

#if !(defined(RAWCINE_HAS_GYROFLOW_CORE) && RAWCINE_HAS_GYROFLOW_CORE)
    (void)frameIndex;
    (void)timestampNs;
    (void)outResult;
    setError(kUnavailableMsg);
    return GyroflowStatus::EngineUnavailable;
#else
    if (!mConfigured) {
        setError("GyroflowBridge::configure must be called before computeFrameWarp");
        return GyroflowStatus::InvalidArg;
    }
    if (!mHasImu) {
        return GyroflowStatus::NoImuData;
    }
    if (mRustHandle == nullptr) {
        return GyroflowStatus::InvalidHandle;
    }
    const int32_t maxRows = mConfig.rowBands;
    outResult.rowMatrices.assign(static_cast<size_t>(maxRows) * 9u, 0.0f);
    GfFrameWarpParams cParams{};

    // syncOffsetNs is already applied once inside gf_engine_load_imu().
    const int32_t rc = gf_engine_compute_frame_warp(
        mRustHandle,
        frameIndex,
        timestampNs,
        outResult.rowMatrices.data(),
        static_cast<size_t>(maxRows),
        &cParams
    );
    if (rc != GF_OK) {
        const std::string detail = readRustLastError();
        setError("gf_engine_compute_frame_warp failed with code " + std::to_string(rc) +
                 (detail.empty() ? "" : ": " + detail));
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
#endif
}

const char* gyroflowStatusToString(GyroflowStatus status) noexcept {
    switch (status) {
        case GyroflowStatus::Ok: return "OK";
        case GyroflowStatus::InvalidHandle: return "INVALID_HANDLE";
        case GyroflowStatus::InvalidArg: return "INVALID_ARG";
        case GyroflowStatus::NoImuData: return "NO_IMU_DATA";
        case GyroflowStatus::ComputeFailed: return "COMPUTE_FAILED";
        case GyroflowStatus::EngineUnavailable: return "ENGINE_UNAVAILABLE";
        default: return "UNKNOWN_ERROR";
    }
}

}  // namespace rawcine
