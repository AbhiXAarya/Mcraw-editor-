#include <android/log.h>
#include <cstdint>
#include <string>

#ifndef RAWCINE_HAS_MOTIONCAM_DECODER
#define RAWCINE_HAS_MOTIONCAM_DECODER 0
#endif

#ifndef RAWCINE_HAS_GYROFLOW_CORE
#define RAWCINE_HAS_GYROFLOW_CORE 0
#endif

namespace rawcine {

struct NativeBuildInfo {
    const char* abi;
    int32_t cppStandard;
    bool hasMotioncamDecoder;
    bool hasGyroflowCore;
};

constexpr NativeBuildInfo kBuildInfo{
    .abi =
#if defined(__aarch64__)
        "arm64-v8a",
#elif defined(__arm__)
        "armeabi-v7a",
#elif defined(__x86_64__)
        "x86_64",
#else
        "unknown",
#endif
    .cppStandard = static_cast<int32_t>(__cplusplus),
    .hasMotioncamDecoder = (RAWCINE_HAS_MOTIONCAM_DECODER != 0),
    .hasGyroflowCore = (RAWCINE_HAS_GYROFLOW_CORE != 0),
};

const NativeBuildInfo& getNativeBuildInfo() noexcept {
    return kBuildInfo;
}

__attribute__((constructor))
void logNativeEngineLoad() {
    __android_log_print(
        ANDROID_LOG_INFO,
        "RawCineNative",
        "librawcine_engine.so loaded | abi=%s | C++=%d | motioncam_decoder=%d | gyroflow_core=%d",
        kBuildInfo.abi,
        kBuildInfo.cppStandard,
        kBuildInfo.hasMotioncamDecoder ? 1 : 0,
        kBuildInfo.hasGyroflowCore ? 1 : 0
    );
}

}  // namespace rawcine
