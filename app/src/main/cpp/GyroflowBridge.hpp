#pragma once

#include "McrawReader.hpp"

#include <array>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace rawcine {

enum class GyroflowStatus : int32_t {
    Ok = 0,
    InvalidHandle = -1,
    InvalidArg = -2,
    NoImuData = -3,
    ComputeFailed = -4,
};

struct LensCalibration {
    float fx = 0.0f;
    float fy = 0.0f;
    float cx = 0.0f;
    float cy = 0.0f;
    float k1 = 0.0f;
    float k2 = 0.0f;
    float k3 = 0.0f;
    float k4 = 0.0f;
};

struct StabilizationConfig {
    int32_t width = 0;
    int32_t height = 0;
    double fps = 30.0;
    int32_t frameCount = 0;
    double readoutTimeMs = 15.0;     // Typical smartphone rolling shutter readout
    double smoothness = 0.5;         // 0.0 = raw/minimal, 1.0 = locked/cinematic
    double maxZoomPercent = 120.0;   // Adaptive zoom ceiling (100..200%)
    int64_t syncOffsetNs = 0;        // Fine nanosecond gyro-to-frame sync offset
    int32_t rowBands = 32;           // Rolling-shutter row bands sent to GLSL shader
};

/**
 * Per-frame warp output consumed directly by Step 4's stabilize_warp.frag shader.
 * rowMatrices holds rowCount row-major 3x3 homography matrices (rowCount * 9 floats).
 */
struct FrameWarpResult {
    int32_t rowCount = 0;
    int32_t width = 0;
    int32_t height = 0;
    float cropScale = 1.0f;
    LensCalibration lens{};
    float readoutTimeMs = 0.0f;
    int64_t timestampNs = 0;
    std::vector<float> rowMatrices;
};

/**
 * Thread-safe bridge between C++20 / OpenGL ES 3.2 and the Rust gyroflow_core crate.
 * Uses libgyroflow_core.so when linked (RAWCINE_HAS_GYROFLOW_CORE=1), or executes a
 * real SO(3) quaternion integration + bidirectional Gaussian SLERP smoother +
 * rolling-shutter homography solver natively in C++20 when libgyroflow_core.so
 * has not been built yet.
 */
class GyroflowBridge {
public:
    GyroflowBridge() noexcept;
    ~GyroflowBridge();

    GyroflowBridge(const GyroflowBridge&) = delete;
    GyroflowBridge& operator=(const GyroflowBridge&) = delete;

    static bool isGyroflowCoreLinked() noexcept;
    static const char* getBackendName() noexcept;

    GyroflowStatus configure(const StabilizationConfig& config);
    GyroflowStatus setLensCalibration(const LensCalibration& lens);
    GyroflowStatus loadImuSamples(
        const std::vector<MotionSample>& gyroSamples,
        const std::vector<MotionSample>& accelSamples,
        int64_t syncOffsetNs = 0
    );

    /**
     * Computes per-row 3x3 stabilization homographies (rolling-shutter aware)
     * aligned to the frame timestamp in nanoseconds.
     */
    GyroflowStatus computeFrameWarp(
        int32_t frameIndex,
        int64_t timestampNs,
        FrameWarpResult& outResult
    );

    const std::string& getLastError() const noexcept { return mLastError; }

private:
    struct Quat {
        double w = 1.0;
        double x = 0.0;
        double y = 0.0;
        double z = 0.0;
    };

    struct IntegratedSample {
        int64_t timestampNs = 0;
        Quat raw{};
        Quat smoothed{};
    };

    mutable std::mutex mMutex;
    void* mRustHandle = nullptr;
    StabilizationConfig mConfig{};
    LensCalibration mLens{};
    bool mConfigured = false;
    bool mHasImu = false;
    std::vector<IntegratedSample> mTimeline;
    std::string mLastError;

    void setError(std::string msg);
    void integrateAndSmoothNative(const std::vector<MotionSample>& gyro);
    Quat interpolateOrientation(int64_t timestampNs, bool smoothed) const noexcept;
    float estimateCropScale(const std::array<float, 9>& h) const noexcept;

    static Quat normalize(const Quat& q) noexcept;
    static Quat conjugate(const Quat& q) noexcept;
    static Quat multiply(const Quat& a, const Quat& b) noexcept;
    static Quat fromAngularVelocity(double wx, double wy, double wz, double dtSec) noexcept;
    static Quat slerp(const Quat& a, const Quat& b, double t) noexcept;
    static std::array<double, 9> quatToMat3(const Quat& q) noexcept;
    static std::array<float, 9> buildHomography(
        const std::array<double, 9>& rCorr,
        const LensCalibration& lens
    ) noexcept;
};

const char* gyroflowStatusToString(GyroflowStatus status) noexcept;

}  // namespace rawcine
