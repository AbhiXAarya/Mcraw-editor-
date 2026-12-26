#pragma once

#include <array>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

namespace rawcine {

/**
 * Bayer CFA pattern matching DNG / MotionCam sensor arrangement order.
 */
enum class BayerPattern : int32_t {
    RGGB = 0,
    GRBG = 1,
    GBRG = 2,
    BGGR = 3,
    Unknown = -1,
};

/**
 * Status codes returned by McrawReader operations and propagated across JNI.
 */
enum class McrawStatus : int32_t {
    Ok = 0,
    InvalidFd = -1,
    OpenFailed = -2,
    InvalidHandle = -3,
    OutOfRange = -4,
    BufferTooSmall = -5,
    DecodeFailed = -6,
    NoGyroData = -7,
    NoAccelData = -8,
    NoAudioData = -9,
    EngineNotLinked = -10,
};

/**
 * Single nanosecond-timestamped IMU sample.
 * Gyro values are rad/s; accelerometer values are m/s^2.
 */
struct MotionSample {
    int64_t timestampNs = 0;
    float x = 0.0f;
    float y = 0.0f;
    float z = 0.0f;
};

/**
 * Interleaved 16-bit signed PCM audio chunk extracted from the .mcraw container.
 */
struct AudioChunk {
    int64_t timestampNs = 0;
    int32_t sampleRateHz = 0;
    int32_t channels = 0;
    std::vector<int16_t> pcmSamples;
};

/**
 * Container-level metadata needed by Gyroflow stabilization,
 * OpenGL ES demosaic / ARRI Wide Gamut 3 + LogC3, denoise, and HEVC muxing.
 */
struct McrawContainerInfo {
    int32_t width = 0;
    int32_t height = 0;
    int32_t frameCount = 0;
    int32_t audioSampleRateHz = 0;
    int32_t audioChannels = 0;
    int32_t audioChunkCount = 0;
    int32_t gyroSampleCount = 0;
    int32_t accelSampleCount = 0;
    double nominalFps = 0.0;
    int64_t durationNs = 0;
    BayerPattern bayerPattern = BayerPattern::Unknown;
    bool hasGyro = false;
    bool hasAccel = false;
    bool hasAudio = false;

    // Color & sensor calibration extracted from container metadata
    std::array<float, 4> blackLevel{0.0f, 0.0f, 0.0f, 0.0f};
    float whiteLevel = 1023.0f;
    std::array<float, 3> asShotNeutral{1.0f, 1.0f, 1.0f};
    std::array<float, 9> colorMatrix1{1.0f, 0.0f, 0.0f,
                                      0.0f, 1.0f, 0.0f,
                                      0.0f, 0.0f, 1.0f};
    std::array<float, 9> colorMatrix2{1.0f, 0.0f, 0.0f,
                                      0.0f, 1.0f, 0.0f,
                                      0.0f, 0.0f, 1.0f};
    std::array<float, 9> forwardMatrix1{1.0f, 0.0f, 0.0f,
                                        0.0f, 1.0f, 0.0f,
                                        0.0f, 0.0f, 1.0f};
    std::array<float, 9> forwardMatrix2{1.0f, 0.0f, 0.0f,
                                        0.0f, 1.0f, 0.0f,
                                        0.0f, 0.0f, 1.0f};
    // DNG NoiseProfile shot/read noise coefficients (scale, offset)
    std::array<float, 2> noiseProfile{0.0f, 0.0f};
    int32_t illuminant1 = 17;  // Standard A
    int32_t illuminant2 = 21;  // D65
};

/**
 * Per-frame metadata populated alongside each decoded 16-bit Bayer plane.
 * Drives accurate exposure normalization, white balance, highlight recovery,
 * ARRI Wide Gamut 3 / LogC3 matrices, and ISO-adaptive denoising in Step 4.
 */
struct McrawFrameInfo {
    int32_t frameIndex = 0;
    int32_t width = 0;
    int32_t height = 0;
    int32_t rowStrideBytes = 0;
    int64_t timestampNs = 0;
    int64_t exposureTimeNs = 0;
    int32_t iso = 100;
    BayerPattern bayerPattern = BayerPattern::Unknown;
    std::array<float, 4> blackLevel{0.0f, 0.0f, 0.0f, 0.0f};
    float whiteLevel = 1023.0f;
    std::array<float, 3> asShotNeutral{1.0f, 1.0f, 1.0f};
    std::array<float, 2> noiseProfile{0.0f, 0.0f};
    float baselineExposureEv = 0.0f;
    float dynamicRangeBias = 0.0f;
};

/**
 * Thread-safe native reader for MotionCam .mcraw files backed by an Android FileDescriptor.
 * Duplicates the incoming FD so Kotlin can safely close its ParcelFileDescriptor at any time.
 */
class McrawReader {
public:
    McrawReader() noexcept;
    ~McrawReader();

    McrawReader(const McrawReader&) = delete;
    McrawReader& operator=(const McrawReader&) = delete;
    McrawReader(McrawReader&&) = delete;
    McrawReader& operator=(McrawReader&&) = delete;

    /**
     * Opens an .mcraw stream from an Android FileDescriptor (duped internally).
     */
    McrawStatus open(int rawFd);

    /**
     * Opens an .mcraw container directly from a filesystem path (e.g., app-private staged cache
     * fallback when Android Scoped Storage / SELinux denies reopening /proc/self/fd/<fd>).
     */
    McrawStatus openPath(const std::string& filePath);

    /**
     * Releases decoder resources and closes the duplicated FileDescriptor.
     */
    void close() noexcept;

    bool isOpen() const noexcept;

    const McrawContainerInfo& getContainerInfo() const noexcept { return mContainerInfo; }
    const std::string& getLastError() const noexcept { return mLastError; }

    /**
     * Returns required byte size for a single unpacked 16-bit Bayer frame buffer.
     */
    size_t getFrameBufferSizeBytes() const noexcept;

    /**
     * Decodes a single RAW Bayer frame directly into caller-owned memory (zero extra copy).
     * Expects dstCapacityBytes >= width * height * sizeof(uint16_t).
     */
    McrawStatus decodeFrame(
        int32_t frameIndex,
        uint16_t* dstBuffer,
        size_t dstCapacityBytes,
        McrawFrameInfo& outFrameInfo
    );

    /**
     * Extracts all embedded nanosecond-timestamped gyroscope samples (rad/s).
     */
    McrawStatus loadGyroSamples(std::vector<MotionSample>& outSamples);

    /**
     * Extracts all embedded nanosecond-timestamped accelerometer samples (m/s^2).
     */
    McrawStatus loadAccelSamples(std::vector<MotionSample>& outSamples);

    /**
     * Extracts embedded interleaved PCM audio chunks (16-bit signed).
     */
    McrawStatus loadAudioChunks(std::vector<AudioChunk>& outChunks);

    /**
     * Returns all frame presentation timestamps in nanoseconds (indexed 0..frameCount-1).
     */
    const std::vector<int64_t>& getFrameTimestampsNs() const noexcept { return mFrameTimestampsNs; }

    /**
     * Indicates whether libmotioncam_decoder was linked into this build.
     */
    static bool isDecoderLinked() noexcept;

private:
    struct Impl;
    std::unique_ptr<Impl> mImpl;
    mutable std::mutex mMutex;
    int mDupFd = -1;
    bool mIsOpen = false;
    McrawContainerInfo mContainerInfo{};
    std::vector<int64_t> mFrameTimestampsNs;
    std::string mLastError;

    McrawStatus finishOpenLocked(const std::string& sourceLabel);
    void setError(std::string msg);
};

const char* mcrawStatusToString(McrawStatus status) noexcept;

}  // namespace rawcine
