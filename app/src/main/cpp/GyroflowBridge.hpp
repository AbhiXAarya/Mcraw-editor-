#pragma once

#include "McrawReader.hpp"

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
    EngineUnavailable = -5,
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
    double maxZoomPercent = 125.0;   // Adaptive zoom ceiling (100..200%)
    double lowPassHz = 0.0;          // 0 = disabled; otherwise IMU low-pass cutoff (Hz)
    double horizonLockAmount = 0.0;  // 0.0 = off, 1.0 = full horizon lock
    int64_t syncOffsetNs = 0;        // Fine nanosecond gyro-to-frame sync offset
    int32_t rowBands = 32;           // Rolling-shutter row bands sent to GLSL shader
};

/**
 * Per-frame warp output consumed directly by stabilize_warp.frag.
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
 * Thread-safe bridge strictly backed by the upstream open-source Gyroflow Core
 * Rust crate (libgyroflow_core.so). No custom stabilization fallback engine exists.
 */
class GyroflowBridge {
public:
    GyroflowBridge() noexcept;
    ~GyroflowBridge();

    GyroflowBridge(const GyroflowBridge&) = delete;
    GyroflowBridge& operator=(const GyroflowBridge&) = delete;

    static void initAndroid(void* javaVm, void* appContext) noexcept;
    static bool isGyroflowCoreLinked() noexcept;
    static const char* getBackendName() noexcept;

    GyroflowStatus configure(const StabilizationConfig& config);
    GyroflowStatus setLensCalibration(const LensCalibration& lens);
    GyroflowStatus loadImuSamples(
        const std::vector<MotionSample>& gyroSamples,
        const std::vector<MotionSample>& accelSamples,
        int64_t syncOffsetNs = 0,
        const std::string& imuOrientation = "XYZ"
    );

    GyroflowStatus computeFrameWarp(
        int32_t frameIndex,
        int64_t timestampNs,
        FrameWarpResult& outResult
    );

    const std::string& getLastError() const noexcept { return mLastError; }

private:
    mutable std::mutex mMutex;
    void* mRustHandle = nullptr;
    StabilizationConfig mConfig{};
    LensCalibration mLens{};
    bool mConfigured = false;
    bool mHasImu = false;
    std::string mLastError;

    void setError(std::string msg);
};

const char* gyroflowStatusToString(GyroflowStatus status) noexcept;

}  // namespace rawcine
