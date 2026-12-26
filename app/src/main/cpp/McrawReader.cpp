#include "McrawReader.hpp"

#include <android/log.h>
#include <algorithm>
#include <cctype>
#include <cerrno>
#include <climits>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sstream>
#include <stdexcept>
#include <sys/stat.h>
#include <type_traits>
#include <unistd.h>

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
#include <motioncam/Decoder.hpp>
#if defined(__has_include) && __has_include(<motioncam/AudioInterface.hpp>)
#include <motioncam/AudioInterface.hpp>
#endif
#endif

namespace rawcine {

namespace {

constexpr const char* kLogTag = "RawCineMcraw";

/**
 * Lightweight JSON field extraction helpers to read MotionCam container/frame
 * calibration fields without adding a heavyweight JSON dependency to the NDK build.
 */
std::optional<std::string> findJsonValueStart(const std::string& json, const char* key) {
    const std::string quotedKey = std::string("\"") + key + "\"";
    size_t pos = json.find(quotedKey);
    if (pos == std::string::npos) {
        return std::nullopt;
    }
    pos = json.find(':', pos + quotedKey.size());
    if (pos == std::string::npos) {
        return std::nullopt;
    }
    ++pos;
    while (pos < json.size() && std::isspace(static_cast<unsigned char>(json[pos]))) {
        ++pos;
    }
    if (pos >= json.size()) {
        return std::nullopt;
    }
    return json.substr(pos);
}

std::optional<double> extractJsonNumber(const std::string& json, const char* key) {
    const auto tail = findJsonValueStart(json, key);
    if (!tail.has_value()) {
        return std::nullopt;
    }
    char* endPtr = nullptr;
    const double val = std::strtod(tail->c_str(), &endPtr);
    if (endPtr == tail->c_str()) {
        return std::nullopt;
    }
    return val;
}

std::optional<std::string> extractJsonString(const std::string& json, const char* key) {
    const auto tail = findJsonValueStart(json, key);
    if (!tail.has_value() || tail->empty() || (*tail)[0] != '"') {
        return std::nullopt;
    }
    const size_t endQuote = tail->find('"', 1);
    if (endQuote == std::string::npos) {
        return std::nullopt;
    }
    return tail->substr(1, endQuote - 1);
}

template <size_t N>
bool extractJsonFloatArray(const std::string& json, const char* key, std::array<float, N>& out) {
    const auto tail = findJsonValueStart(json, key);
    if (!tail.has_value() || tail->empty() || (*tail)[0] != '[') {
        return false;
    }
    const size_t endBracket = tail->find(']');
    if (endBracket == std::string::npos) {
        return false;
    }
    const std::string slice = tail->substr(1, endBracket - 1);
    const char* cursor = slice.c_str();
    size_t idx = 0;

    while (idx < N && *cursor != '\0') {
        while (*cursor != '\0' && (std::isspace(static_cast<unsigned char>(*cursor)) || *cursor == ',')) {
            ++cursor;
        }
        if (*cursor == '\0') {
            break;
        }
        char* endPtr = nullptr;
        const float num = std::strtof(cursor, &endPtr);
        if (endPtr == cursor) {
            // Handle rational pair object or unexpected token by skipping forward
            while (*cursor != '\0' && *cursor != ',') {
                ++cursor;
            }
            continue;
        }
        out[idx++] = num;
        cursor = endPtr;
    }
    return idx == N;
}

BayerPattern parseBayerPattern(const std::string& pattern) {
    std::string upper;
    upper.reserve(pattern.size());
    for (char c : pattern) {
        upper.push_back(static_cast<char>(std::toupper(static_cast<unsigned char>(c))));
    }
    if (upper == "RGGB") return BayerPattern::RGGB;
    if (upper == "GRBG") return BayerPattern::GRBG;
    if (upper == "GBRG") return BayerPattern::GBRG;
    if (upper == "BGGR") return BayerPattern::BGGR;
    return BayerPattern::Unknown;
}

void populateCalibrationFromJson(const std::string& json, McrawContainerInfo& info) {
    if (const auto arr = extractJsonString(json, "sensorArrangment")) {
        info.bayerPattern = parseBayerPattern(*arr);
    } else if (const auto arrAlt = extractJsonString(json, "sensorArrangement")) {
        info.bayerPattern = parseBayerPattern(*arrAlt);
    }

    if (const auto wl = extractJsonNumber(json, "whiteLevel")) {
        info.whiteLevel = static_cast<float>(*wl);
    }
    extractJsonFloatArray(json, "blackLevel", info.blackLevel);
    extractJsonFloatArray(json, "asShotNeutral", info.asShotNeutral);
    extractJsonFloatArray(json, "colorMatrix1", info.colorMatrix1);
    extractJsonFloatArray(json, "colorMatrix2", info.colorMatrix2);
    extractJsonFloatArray(json, "forwardMatrix1", info.forwardMatrix1);
    extractJsonFloatArray(json, "forwardMatrix2", info.forwardMatrix2);
    extractJsonFloatArray(json, "noiseProfile", info.noiseProfile);

    if (const auto i1 = extractJsonNumber(json, "colorIlluminant1")) {
        info.illuminant1 = static_cast<int32_t>(*i1);
    }
    if (const auto i2 = extractJsonNumber(json, "colorIlluminant2")) {
        info.illuminant2 = static_cast<int32_t>(*i2);
    }
    if (const auto sr = extractJsonNumber(json, "audioSampleRate")) {
        info.audioSampleRateHz = static_cast<int32_t>(*sr);
    }
    if (const auto ch = extractJsonNumber(json, "audioChannels")) {
        info.audioChannels = static_cast<int32_t>(*ch);
    }
}

void populateFrameMetaFromJson(const std::string& json, McrawFrameInfo& frame) {
    if (const auto exp = extractJsonNumber(json, "exposureTime")) {
        frame.exposureTimeNs = static_cast<int64_t>(*exp);
    }
    if (const auto iso = extractJsonNumber(json, "iso")) {
        frame.iso = static_cast<int32_t>(*iso);
    }
    if (const auto wl = extractJsonNumber(json, "whiteLevel")) {
        frame.whiteLevel = static_cast<float>(*wl);
    }
    if (const auto be = extractJsonNumber(json, "baselineExposure")) {
        frame.baselineExposureEv = static_cast<float>(*be);
    }
    extractJsonFloatArray(json, "blackLevel", frame.blackLevel);
    extractJsonFloatArray(json, "asShotNeutral", frame.asShotNeutral);
    extractJsonFloatArray(json, "noiseProfile", frame.noiseProfile);
}

std::string buildProcFdPath(int fd) {
    return "/proc/self/fd/" + std::to_string(fd);
}

std::string resolveProcFdTarget(int fd) {
    const std::string linkPath = buildProcFdPath(fd);
    char buffer[PATH_MAX];
    const ssize_t len = ::readlink(linkPath.c_str(), buffer, sizeof(buffer) - 1);
    if (len <= 0) {
        return {};
    }
    buffer[len] = '\0';
    std::string target(buffer, static_cast<size_t>(len));
    constexpr const char* kDeletedSuffix = " (deleted)";
    const size_t suffixLen = std::strlen(kDeletedSuffix);
    if (target.size() >= suffixLen &&
        target.compare(target.size() - suffixLen, suffixLen, kDeletedSuffix) == 0) {
        return {};
    }
    return target;
}

bool canFopenRead(const std::string& path, int& outErrno) {
    errno = 0;
    FILE* fp = std::fopen(path.c_str(), "rb");
    if (fp != nullptr) {
        std::fclose(fp);
        outErrno = 0;
        return true;
    }
    outErrno = errno;
    return false;
}

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
template <typename DecoderT>
std::unique_ptr<DecoderT> openDecoderFromFd(int dupFd, std::string& outSourceDesc) {
    // Prefer direct FD or FILE* constructors if the linked motioncam-decoder exposes them,
    // bypassing Android's /proc/self/fd symlink reopen (which SELinux/FUSE may reject).
    if constexpr (std::is_constructible_v<DecoderT, int>) {
        const int decoderFd = ::dup(dupFd);
        if (decoderFd >= 0) {
            outSourceDesc = "fd=" + std::to_string(decoderFd);
            return std::make_unique<DecoderT>(decoderFd);
        }
    } else if constexpr (std::is_constructible_v<DecoderT, FILE*>) {
        const int decoderFd = ::dup(dupFd);
        if (decoderFd >= 0) {
            FILE* fp = ::fdopen(decoderFd, "rb");
            if (fp != nullptr) {
                outSourceDesc = "FILE*(fd=" + std::to_string(decoderFd) + ")";
                return std::make_unique<DecoderT>(fp);
            }
            ::close(decoderFd);
        }
    }

    // Fallback for path-only Decoder(const std::string&):
    // 1. Try resolved real path if readlink() yields a readable regular path.
    std::string lastErrDetail;
    const std::string resolved = resolveProcFdTarget(dupFd);
    if (!resolved.empty() && resolved[0] == '/') {
        int probeErr = 0;
        if (canFopenRead(resolved, probeErr)) {
            outSourceDesc = resolved;
            return std::make_unique<DecoderT>(resolved);
        }
        lastErrDetail = "resolved='" + resolved + "' fopen errno=" + std::to_string(probeErr) +
                        " (" + std::strerror(probeErr) + ")";
    }

    // 2. Try /proc/self/fd/<fd> directly and record exact errno if Android denies reopening it.
    const std::string procPath = buildProcFdPath(dupFd);
    int procErr = 0;
    if (!canFopenRead(procPath, procErr)) {
        std::string msg = "Failed to open " + procPath + " (errno=" + std::to_string(procErr) +
                          ": " + std::strerror(procErr) + ")";
        if (!lastErrDetail.empty()) {
            msg += "; " + lastErrDetail;
        }
        throw std::runtime_error(msg);
    }

    outSourceDesc = procPath;
    return std::make_unique<DecoderT>(procPath);
}
#endif

}  // namespace

struct McrawReader::Impl {
#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    std::unique_ptr<motioncam::Decoder> decoder;
    std::vector<motioncam::Timestamp> frameKeys;
#endif
};

McrawReader::McrawReader() noexcept : mImpl(std::make_unique<Impl>()) {}

McrawReader::~McrawReader() {
    close();
}

bool McrawReader::isDecoderLinked() noexcept {
#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    return true;
#else
    return false;
#endif
}

bool McrawReader::isOpen() const noexcept {
    std::lock_guard<std::mutex> lock(mMutex);
    return mIsOpen;
}

void McrawReader::setError(std::string msg) {
    mLastError = std::move(msg);
    __android_log_print(ANDROID_LOG_ERROR, kLogTag, "%s", mLastError.c_str());
}

void McrawReader::close() noexcept {
    std::lock_guard<std::mutex> lock(mMutex);
#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    mImpl->decoder.reset();
    mImpl->frameKeys.clear();
#endif
    mFrameTimestampsNs.clear();
    mContainerInfo = McrawContainerInfo{};
    mIsOpen = false;
    if (mDupFd >= 0) {
        ::close(mDupFd);
        mDupFd = -1;
    }
}

McrawStatus McrawReader::finishOpenLocked(const std::string& sourceLabel) {
#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    try {
        const auto containerMeta = mImpl->decoder->getContainerMetadata();
        populateCalibrationFromJson(containerMeta.dump(), mContainerInfo);

        mImpl->frameKeys = mImpl->decoder->getFrames();
        std::sort(mImpl->frameKeys.begin(), mImpl->frameKeys.end());

        mFrameTimestampsNs.clear();
        mFrameTimestampsNs.reserve(mImpl->frameKeys.size());
        for (const auto ts : mImpl->frameKeys) {
            mFrameTimestampsNs.push_back(static_cast<int64_t>(ts));
        }

        mContainerInfo.frameCount = static_cast<int32_t>(mImpl->frameKeys.size());
        if (mFrameTimestampsNs.size() >= 2) {
            const int64_t spanNs = mFrameTimestampsNs.back() - mFrameTimestampsNs.front();
            mContainerInfo.durationNs = spanNs;
            if (spanNs > 0) {
                const double framesMinusOne = static_cast<double>(mFrameTimestampsNs.size() - 1);
                mContainerInfo.nominalFps = framesMinusOne / (static_cast<double>(spanNs) * 1e-9);
            }
        }

        // Probe first frame dimensions & per-frame calibration fallback.
        if (!mImpl->frameKeys.empty()) {
            std::vector<uint8_t> probeRaw;
            nlohmann::json firstMeta;
            mImpl->decoder->loadFrame(mImpl->frameKeys.front(), probeRaw, firstMeta);

            const std::string metaStr = firstMeta.dump();
            if (const auto w = extractJsonNumber(metaStr, "width")) {
                mContainerInfo.width = static_cast<int32_t>(*w);
            }
            if (const auto h = extractJsonNumber(metaStr, "height")) {
                mContainerInfo.height = static_cast<int32_t>(*h);
            }
            populateCalibrationFromJson(metaStr, mContainerInfo);
        }

        // Probe embedded IMU streams (nanosecond timestamps).
        mContainerInfo.hasGyro = mImpl->decoder->hasGyroData();
        mContainerInfo.hasAccel = mImpl->decoder->hasAccelerometerData();
        if (mContainerInfo.hasGyro) {
            std::vector<motioncam::MotionSample> gyro;
            mImpl->decoder->loadGyroData(gyro);
            mContainerInfo.gyroSampleCount = static_cast<int32_t>(gyro.size());
        }
        if (mContainerInfo.hasAccel) {
            std::vector<motioncam::MotionSample> accel;
            mImpl->decoder->loadAccelerometerData(accel);
            mContainerInfo.accelSampleCount = static_cast<int32_t>(accel.size());
        }

        // Probe embedded audio stream metadata.
        std::vector<motioncam::AudioChunk> audioChunks;
        mImpl->decoder->loadAudio(audioChunks);
        mContainerInfo.audioChunkCount = static_cast<int32_t>(audioChunks.size());
        mContainerInfo.hasAudio = !audioChunks.empty();
        if (mContainerInfo.audioSampleRateHz <= 0) {
            mContainerInfo.audioSampleRateHz = mImpl->decoder->audioSampleRateHz();
        }
        if (mContainerInfo.audioChannels <= 0) {
            mContainerInfo.audioChannels = mImpl->decoder->numAudioChannels();
        }

        mIsOpen = true;
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "Opened .mcraw (%s) | %dx%d | frames=%d | fps=%.3f | gyro=%d | accel=%d | audioChunks=%d",
            sourceLabel.c_str(),
            mContainerInfo.width,
            mContainerInfo.height,
            mContainerInfo.frameCount,
            mContainerInfo.nominalFps,
            mContainerInfo.gyroSampleCount,
            mContainerInfo.accelSampleCount,
            mContainerInfo.audioChunkCount
        );
        return McrawStatus::Ok;
    } catch (const std::exception& e) {
        mImpl->decoder.reset();
        mImpl->frameKeys.clear();
        if (mDupFd >= 0) {
            ::close(mDupFd);
            mDupFd = -1;
        }
        setError(std::string("motioncam::Decoder failed to open stream: ") + e.what());
        return McrawStatus::OpenFailed;
    }
#else
    (void)sourceLabel;
    if (mDupFd >= 0) {
        ::close(mDupFd);
        mDupFd = -1;
    }
    setError(
        "MotionCam decoder (libmotioncam_decoder.a) is not bundled in this preview build. "
        "Build and install the arm64 APK from GitHub Actions to decode and preview .mcraw clips."
    );
    return McrawStatus::EngineNotLinked;
#endif
}

McrawStatus McrawReader::open(int rawFd) {
    if (rawFd < 0) {
        setError("Invalid FileDescriptor received by McrawReader::open");
        return McrawStatus::InvalidFd;
    }

    close();

    std::lock_guard<std::mutex> lock(mMutex);

    // Duplicate the FD so native code owns its descriptor lifetime independently of Kotlin.
    const int dupFd = ::dup(rawFd);
    if (dupFd < 0) {
        setError(std::string("dup() failed: ") + std::strerror(errno));
        return McrawStatus::InvalidFd;
    }

    // Rewind duplicated descriptor to start of container.
    if (::lseek(dupFd, 0, SEEK_SET) < 0) {
        // Non-seekable pipes cannot be parsed as random-access .mcraw containers.
        const int err = errno;
        ::close(dupFd);
        setError(std::string("FileDescriptor is not seekable: ") + std::strerror(err));
        return McrawStatus::OpenFailed;
    }

    struct stat st {};
    if (::fstat(dupFd, &st) == 0) {
        __android_log_print(
            ANDROID_LOG_INFO,
            kLogTag,
            "McrawReader::open rawFd=%d dupFd=%d size=%lld bytes mode=0%o",
            rawFd,
            dupFd,
            static_cast<long long>(st.st_size),
            static_cast<unsigned int>(st.st_mode)
        );
    }

    mDupFd = dupFd;

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    try {
        std::string sourceDesc;
        mImpl->decoder = openDecoderFromFd<motioncam::Decoder>(mDupFd, sourceDesc);
        return finishOpenLocked(sourceDesc);
    } catch (const std::exception& e) {
        mImpl->decoder.reset();
        mImpl->frameKeys.clear();
        ::close(mDupFd);
        mDupFd = -1;
        setError(std::string("motioncam::Decoder failed to open stream: ") + e.what());
        return McrawStatus::OpenFailed;
    }
#else
    return finishOpenLocked("fd");
#endif
}

McrawStatus McrawReader::openPath(const std::string& filePath) {
    if (filePath.empty()) {
        setError("Empty file path passed to McrawReader::openPath");
        return McrawStatus::OpenFailed;
    }

    close();

    std::lock_guard<std::mutex> lock(mMutex);

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    int probeErr = 0;
    if (!canFopenRead(filePath, probeErr)) {
        setError(
            "Failed to open path '" + filePath + "' (errno=" + std::to_string(probeErr) +
            ": " + std::strerror(probeErr) + ")"
        );
        return McrawStatus::OpenFailed;
    }

    try {
        mImpl->decoder = std::make_unique<motioncam::Decoder>(filePath);
        return finishOpenLocked(filePath);
    } catch (const std::exception& e) {
        mImpl->decoder.reset();
        mImpl->frameKeys.clear();
        setError(std::string("motioncam::Decoder failed to open path: ") + e.what());
        return McrawStatus::OpenFailed;
    }
#else
    setError(
        "MotionCam decoder (libmotioncam_decoder.a) is not bundled in this preview build. "
        "Build and install the arm64 APK from GitHub Actions to decode and preview .mcraw clips."
    );
    return McrawStatus::EngineNotLinked;
#endif
}

size_t McrawReader::getFrameBufferSizeBytes() const noexcept {
    std::lock_guard<std::mutex> lock(mMutex);
    if (mContainerInfo.width <= 0 || mContainerInfo.height <= 0) {
        return 0;
    }
    return static_cast<size_t>(mContainerInfo.width) *
           static_cast<size_t>(mContainerInfo.height) *
           sizeof(uint16_t);
}

McrawStatus McrawReader::decodeFrame(
    int32_t frameIndex,
    uint16_t* dstBuffer,
    size_t dstCapacityBytes,
    McrawFrameInfo& outFrameInfo
) {
    std::lock_guard<std::mutex> lock(mMutex);

    if (!mIsOpen) {
        return McrawStatus::InvalidHandle;
    }
    if (frameIndex < 0 || frameIndex >= mContainerInfo.frameCount) {
        setError("Frame index out of range: " + std::to_string(frameIndex));
        return McrawStatus::OutOfRange;
    }
    const size_t requiredBytes =
        static_cast<size_t>(mContainerInfo.width) *
        static_cast<size_t>(mContainerInfo.height) *
        sizeof(uint16_t);

    if (dstBuffer == nullptr || dstCapacityBytes < requiredBytes) {
        setError("Destination ByteBuffer too small for decoded 16-bit Bayer plane");
        return McrawStatus::BufferTooSmall;
    }

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    try {
        std::vector<uint8_t> rawBytes;
        nlohmann::json frameMeta;
        const auto key = mImpl->frameKeys[static_cast<size_t>(frameIndex)];
        mImpl->decoder->loadFrame(key, rawBytes, frameMeta);

        if (rawBytes.size() < requiredBytes) {
            setError("Decoded frame payload smaller than expected 16-bit Bayer dimensions");
            return McrawStatus::DecodeFailed;
        }

        std::memcpy(dstBuffer, rawBytes.data(), requiredBytes);

        outFrameInfo = McrawFrameInfo{};
        outFrameInfo.frameIndex = frameIndex;
        outFrameInfo.width = mContainerInfo.width;
        outFrameInfo.height = mContainerInfo.height;
        outFrameInfo.rowStrideBytes = mContainerInfo.width * static_cast<int32_t>(sizeof(uint16_t));
        outFrameInfo.timestampNs = static_cast<int64_t>(key);
        outFrameInfo.bayerPattern = mContainerInfo.bayerPattern;
        outFrameInfo.blackLevel = mContainerInfo.blackLevel;
        outFrameInfo.whiteLevel = mContainerInfo.whiteLevel;
        outFrameInfo.asShotNeutral = mContainerInfo.asShotNeutral;
        outFrameInfo.noiseProfile = mContainerInfo.noiseProfile;

        populateFrameMetaFromJson(frameMeta.dump(), outFrameInfo);
        return McrawStatus::Ok;
    } catch (const std::exception& e) {
        setError(std::string("Frame decode failed: ") + e.what());
        return McrawStatus::DecodeFailed;
    }
#else
    (void)dstBuffer;
    (void)dstCapacityBytes;
    (void)outFrameInfo;
    return McrawStatus::EngineNotLinked;
#endif
}

McrawStatus McrawReader::loadGyroSamples(std::vector<MotionSample>& outSamples) {
    std::lock_guard<std::mutex> lock(mMutex);
    outSamples.clear();

    if (!mIsOpen) {
        return McrawStatus::InvalidHandle;
    }

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    if (!mImpl->decoder->hasGyroData()) {
        return McrawStatus::NoGyroData;
    }
    try {
        std::vector<motioncam::MotionSample> nativeGyro;
        mImpl->decoder->loadGyroData(nativeGyro);
        if (nativeGyro.empty()) {
            return McrawStatus::NoGyroData;
        }
        outSamples.reserve(nativeGyro.size());
        for (const auto& s : nativeGyro) {
            outSamples.push_back(MotionSample{
                .timestampNs = static_cast<int64_t>(s.timestampNs),
                .x = static_cast<float>(s.x),
                .y = static_cast<float>(s.y),
                .z = static_cast<float>(s.z),
            });
        }
        return McrawStatus::Ok;
    } catch (const std::exception& e) {
        setError(std::string("loadGyroSamples failed: ") + e.what());
        return McrawStatus::DecodeFailed;
    }
#else
    return McrawStatus::EngineNotLinked;
#endif
}

McrawStatus McrawReader::loadAccelSamples(std::vector<MotionSample>& outSamples) {
    std::lock_guard<std::mutex> lock(mMutex);
    outSamples.clear();

    if (!mIsOpen) {
        return McrawStatus::InvalidHandle;
    }

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    if (!mImpl->decoder->hasAccelerometerData()) {
        return McrawStatus::NoAccelData;
    }
    try {
        std::vector<motioncam::MotionSample> nativeAccel;
        mImpl->decoder->loadAccelerometerData(nativeAccel);
        if (nativeAccel.empty()) {
            return McrawStatus::NoAccelData;
        }
        outSamples.reserve(nativeAccel.size());
        for (const auto& s : nativeAccel) {
            outSamples.push_back(MotionSample{
                .timestampNs = static_cast<int64_t>(s.timestampNs),
                .x = static_cast<float>(s.x),
                .y = static_cast<float>(s.y),
                .z = static_cast<float>(s.z),
            });
        }
        return McrawStatus::Ok;
    } catch (const std::exception& e) {
        setError(std::string("loadAccelSamples failed: ") + e.what());
        return McrawStatus::DecodeFailed;
    }
#else
    return McrawStatus::EngineNotLinked;
#endif
}

McrawStatus McrawReader::loadAudioChunks(std::vector<AudioChunk>& outChunks) {
    std::lock_guard<std::mutex> lock(mMutex);
    outChunks.clear();

    if (!mIsOpen) {
        return McrawStatus::InvalidHandle;
    }

#if defined(RAWCINE_HAS_MOTIONCAM_DECODER) && RAWCINE_HAS_MOTIONCAM_DECODER
    try {
        std::vector<motioncam::AudioChunk> nativeChunks;
        mImpl->decoder->loadAudio(nativeChunks);
        if (nativeChunks.empty()) {
            return McrawStatus::NoAudioData;
        }
        outChunks.reserve(nativeChunks.size());
        const int32_t sampleRate = mContainerInfo.audioSampleRateHz;
        const int32_t channels = mContainerInfo.audioChannels;

        for (const auto& chunk : nativeChunks) {
            AudioChunk dst;
            dst.timestampNs = static_cast<int64_t>(chunk.first);
            dst.sampleRateHz = sampleRate;
            dst.channels = channels;
            dst.pcmSamples.assign(chunk.second.begin(), chunk.second.end());
            outChunks.push_back(std::move(dst));
        }
        return McrawStatus::Ok;
    } catch (const std::exception& e) {
        setError(std::string("loadAudioChunks failed: ") + e.what());
        return McrawStatus::DecodeFailed;
    }
#else
    return McrawStatus::EngineNotLinked;
#endif
}

const char* mcrawStatusToString(McrawStatus status) noexcept {
    switch (status) {
        case McrawStatus::Ok: return "OK";
        case McrawStatus::InvalidFd: return "INVALID_FD";
        case McrawStatus::OpenFailed: return "OPEN_FAILED";
        case McrawStatus::InvalidHandle: return "INVALID_HANDLE";
        case McrawStatus::OutOfRange: return "OUT_OF_RANGE";
        case McrawStatus::BufferTooSmall: return "BUFFER_TOO_SMALL";
        case McrawStatus::DecodeFailed: return "DECODE_FAILED";
        case McrawStatus::NoGyroData: return "NO_GYRO_DATA";
        case McrawStatus::NoAccelData: return "NO_ACCEL_DATA";
        case McrawStatus::NoAudioData: return "NO_AUDIO_DATA";
        case McrawStatus::EngineNotLinked: return "ENGINE_NOT_LINKED";
        default: return "UNKNOWN_ERROR";
    }
}

}  // namespace rawcine
