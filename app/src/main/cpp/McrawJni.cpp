#include "McrawReader.hpp"

#include <android/log.h>
#include <jni.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

namespace {

constexpr const char* kJniTag = "RawCineJni";

rawcine::McrawReader* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<rawcine::McrawReader*>(static_cast<intptr_t>(handle));
}

void throwMcrawException(JNIEnv* env, rawcine::McrawStatus status, const std::string& detail) {
    jclass exClass = env->FindClass("java/lang/IllegalStateException");
    if (exClass == nullptr) {
        return;
    }
    const std::string message =
        std::string("[") + rawcine::mcrawStatusToString(status) + "] " + detail;
    env->ThrowNew(exClass, message.c_str());
    env->DeleteLocalRef(exClass);
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeIsDecoderLinked(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return rawcine::McrawReader::isDecoderLinked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeCreate(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    auto* reader = new (std::nothrow) rawcine::McrawReader();
    return static_cast<jlong>(reinterpret_cast<intptr_t>(reader));
}

JNIEXPORT void JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeDestroy(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* reader = fromHandle(handle);
    if (reader != nullptr) {
        reader->close();
        delete reader;
    }
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeOpenFd(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint fd
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }
    const auto status = reader->open(static_cast<int>(fd));
    if (status != rawcine::McrawStatus::Ok) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kJniTag,
            "nativeOpenFd(%d) -> %s: %s",
            fd,
            rawcine::mcrawStatusToString(status),
            reader->getLastError().c_str()
        );
    }
    return static_cast<jint>(status);
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeOpenPath(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jstring path
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }
    if (path == nullptr) {
        return static_cast<jint>(rawcine::McrawStatus::OpenFailed);
    }
    const char* pathChars = env->GetStringUTFChars(path, nullptr);
    if (pathChars == nullptr) {
        return static_cast<jint>(rawcine::McrawStatus::OpenFailed);
    }
    std::string filePath(pathChars);
    env->ReleaseStringUTFChars(path, pathChars);

    const auto status = reader->openPath(filePath);
    if (status != rawcine::McrawStatus::Ok) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kJniTag,
            "nativeOpenPath(%s) -> %s: %s",
            filePath.c_str(),
            rawcine::mcrawStatusToString(status),
            reader->getLastError().c_str()
        );
    }
    return static_cast<jint>(status);
}

JNIEXPORT void JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeClose(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* reader = fromHandle(handle);
    if (reader != nullptr) {
        reader->close();
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetLastError(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr) {
        return env->NewStringUTF("Invalid native reader handle");
    }
    return env->NewStringUTF(reader->getLastError().c_str());
}

/**
 * Returns container metadata packed into a float[] (for matrix/calibration values)
 * plus an int[] (for dimensions/counts) to keep JNI calls minimal and allocation-light.
 *
 * intOut layout (length 9):
 *   [0] width, [1] height, [2] frameCount, [3] bayerPattern,
 *   [4] audioSampleRateHz, [5] audioChannels, [6] audioChunkCount,
 *   [7] gyroSampleCount, [8] accelSampleCount
 *
 * longOut layout (length 1):
 *   [0] durationNs
 *
 * floatOut layout (length 47):
 *   [0]      nominalFps
 *   [1..4]   blackLevel[4]
 *   [5]      whiteLevel
 *   [6..8]   asShotNeutral[3]
 *   [9..17]  colorMatrix1[9]
 *   [18..26] colorMatrix2[9]
 *   [27..35] forwardMatrix1[9]
 *   [36..44] forwardMatrix2[9]
 *   [45..46] noiseProfile[2]
 */
JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetContainerInfo(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jintArray intOut,
    jlongArray longOut,
    jfloatArray floatOut
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }

    if (env->GetArrayLength(intOut) < 9 ||
        env->GetArrayLength(longOut) < 1 ||
        env->GetArrayLength(floatOut) < 47) {
        return static_cast<jint>(rawcine::McrawStatus::BufferTooSmall);
    }

    const auto& info = reader->getContainerInfo();

    jint ints[9] = {
        info.width,
        info.height,
        info.frameCount,
        static_cast<jint>(info.bayerPattern),
        info.audioSampleRateHz,
        info.audioChannels,
        info.audioChunkCount,
        info.gyroSampleCount,
        info.accelSampleCount,
    };
    jlong longs[1] = {
        info.durationNs,
    };

    jfloat floats[47];
    size_t idx = 0;
    floats[idx++] = static_cast<jfloat>(info.nominalFps);
    for (float v : info.blackLevel) floats[idx++] = v;
    floats[idx++] = info.whiteLevel;
    for (float v : info.asShotNeutral) floats[idx++] = v;
    for (float v : info.colorMatrix1) floats[idx++] = v;
    for (float v : info.colorMatrix2) floats[idx++] = v;
    for (float v : info.forwardMatrix1) floats[idx++] = v;
    for (float v : info.forwardMatrix2) floats[idx++] = v;
    for (float v : info.noiseProfile) floats[idx++] = v;

    env->SetIntArrayRegion(intOut, 0, 9, ints);
    env->SetLongArrayRegion(longOut, 0, 1, longs);
    env->SetFloatArrayRegion(floatOut, 0, 47, floats);
    return static_cast<jint>(rawcine::McrawStatus::Ok);
}

JNIEXPORT jlongArray JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetFrameTimestampsNs(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return nullptr;
    }
    const auto& timestamps = reader->getFrameTimestampsNs();
    jlongArray out = env->NewLongArray(static_cast<jsize>(timestamps.size()));
    if (out != nullptr && !timestamps.empty()) {
        env->SetLongArrayRegion(
            out,
            0,
            static_cast<jsize>(timestamps.size()),
            reinterpret_cast<const jlong*>(timestamps.data())
        );
    }
    return out;
}

/**
 * Decodes frame [frameIndex] directly into a direct java.nio.ByteBuffer (zero extra JVM copy).
 *
 * metaLongOut (length 2):  [0] timestampNs, [1] exposureTimeNs
 * metaIntOut  (length 4):  [0] width, [1] height, [2] rowStrideBytes, [3] iso
 * metaFloatOut (length 12):
 *   [0..3]  blackLevel[4]
 *   [4]     whiteLevel
 *   [5..7]  asShotNeutral[3]
 *   [8..9]  noiseProfile[2]
 *   [10]    baselineExposureEv
 *   [11]    dynamicRangeBias
 */
JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeDecodeFrameDirect(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jint frameIndex,
    jobject directByteBuffer,
    jlongArray metaLongOut,
    jintArray metaIntOut,
    jfloatArray metaFloatOut
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }
    void* addr = env->GetDirectBufferAddress(directByteBuffer);
    const jlong capacity = env->GetDirectBufferCapacity(directByteBuffer);
    if (addr == nullptr || capacity <= 0) {
        throwMcrawException(
            env,
            rawcine::McrawStatus::BufferTooSmall,
            "Frame destination must be an allocated direct ByteBuffer"
        );
        return static_cast<jint>(rawcine::McrawStatus::BufferTooSmall);
    }

    rawcine::McrawFrameInfo frameInfo{};
    const auto status = reader->decodeFrame(
        static_cast<int32_t>(frameIndex),
        static_cast<uint16_t*>(addr),
        static_cast<size_t>(capacity),
        frameInfo
    );
    if (status != rawcine::McrawStatus::Ok) {
        return static_cast<jint>(status);
    }

    jlong longs[2] = {frameInfo.timestampNs, frameInfo.exposureTimeNs};
    jint ints[4] = {frameInfo.width, frameInfo.height, frameInfo.rowStrideBytes, frameInfo.iso};
    jfloat floats[12] = {
        frameInfo.blackLevel[0], frameInfo.blackLevel[1],
        frameInfo.blackLevel[2], frameInfo.blackLevel[3],
        frameInfo.whiteLevel,
        frameInfo.asShotNeutral[0], frameInfo.asShotNeutral[1], frameInfo.asShotNeutral[2],
        frameInfo.noiseProfile[0], frameInfo.noiseProfile[1],
        frameInfo.baselineExposureEv,
        frameInfo.dynamicRangeBias,
    };

    env->SetLongArrayRegion(metaLongOut, 0, 2, longs);
    env->SetIntArrayRegion(metaIntOut, 0, 4, ints);
    env->SetFloatArrayRegion(metaFloatOut, 0, 12, floats);
    return static_cast<jint>(rawcine::McrawStatus::Ok);
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetMotionSamples(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jboolean isGyro,
    jlongArray outTimestampsNs,
    jfloatArray outXyzInterleaved
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }

    std::vector<rawcine::MotionSample> samples;
    const auto status = (isGyro == JNI_TRUE)
        ? reader->loadGyroSamples(samples)
        : reader->loadAccelSamples(samples);

    if (status != rawcine::McrawStatus::Ok) {
        return static_cast<jint>(status);
    }

    const jsize count = static_cast<jsize>(samples.size());
    if (env->GetArrayLength(outTimestampsNs) < count ||
        env->GetArrayLength(outXyzInterleaved) < count * 3) {
        return static_cast<jint>(rawcine::McrawStatus::BufferTooSmall);
    }

    std::vector<jlong> ts;
    std::vector<jfloat> xyz;
    ts.reserve(samples.size());
    xyz.reserve(samples.size() * 3);
    for (const auto& s : samples) {
        ts.push_back(static_cast<jlong>(s.timestampNs));
        xyz.push_back(s.x);
        xyz.push_back(s.y);
        xyz.push_back(s.z);
    }

    env->SetLongArrayRegion(outTimestampsNs, 0, count, ts.data());
    env->SetFloatArrayRegion(outXyzInterleaved, 0, count * 3, xyz.data());
    return static_cast<jint>(rawcine::McrawStatus::Ok);
}

/**
 * Extracts all embedded audio chunks into flat arrays for efficient MediaMuxer/MediaCodec encoding:
 *   chunkTimestampsNs: per-chunk presentation timestamp (ns)
 *   chunkSampleCounts: number of interleaved int16 samples in each chunk
 *   pcmOut: concatenated interleaved int16 PCM samples across all chunks
 */
JNIEXPORT jint JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetAudioPayload(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobjectArray outResultHolder
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return static_cast<jint>(rawcine::McrawStatus::InvalidHandle);
    }

    if (outResultHolder == nullptr || env->GetArrayLength(outResultHolder) < 3) {
        return static_cast<jint>(rawcine::McrawStatus::BufferTooSmall);
    }

    std::vector<rawcine::AudioChunk> chunks;
    const auto status = reader->loadAudioChunks(chunks);
    if (status != rawcine::McrawStatus::Ok) {
        return static_cast<jint>(status);
    }

    const jsize chunkCount = static_cast<jsize>(chunks.size());
    size_t totalSamples = 0;
    for (const auto& c : chunks) {
        totalSamples += c.pcmSamples.size();
    }

    jlongArray tsArray = env->NewLongArray(chunkCount);
    jintArray lenArray = env->NewIntArray(chunkCount);
    jshortArray pcmArray = env->NewShortArray(static_cast<jsize>(totalSamples));
    if (tsArray == nullptr || lenArray == nullptr || pcmArray == nullptr) {
        return static_cast<jint>(rawcine::McrawStatus::BufferTooSmall);
    }

    std::vector<jlong> tsVec;
    std::vector<jint> lenVec;
    tsVec.reserve(chunks.size());
    lenVec.reserve(chunks.size());

    jsize pcmOffset = 0;
    for (const auto& c : chunks) {
        tsVec.push_back(static_cast<jlong>(c.timestampNs));
        const jsize n = static_cast<jsize>(c.pcmSamples.size());
        lenVec.push_back(static_cast<jint>(n));
        if (n > 0) {
            env->SetShortArrayRegion(
                pcmArray,
                pcmOffset,
                n,
                reinterpret_cast<const jshort*>(c.pcmSamples.data())
            );
            pcmOffset += n;
        }
    }

    env->SetLongArrayRegion(tsArray, 0, chunkCount, tsVec.data());
    env->SetIntArrayRegion(lenArray, 0, chunkCount, lenVec.data());

    env->SetObjectArrayElement(outResultHolder, 0, tsArray);
    env->SetObjectArrayElement(outResultHolder, 1, lenArray);
    env->SetObjectArrayElement(outResultHolder, 2, pcmArray);

    env->DeleteLocalRef(tsArray);
    env->DeleteLocalRef(lenArray);
    env->DeleteLocalRef(pcmArray);
    return static_cast<jint>(rawcine::McrawStatus::Ok);
}

JNIEXPORT jlong JNICALL
Java_com_example_nativebridge_McrawNativeReader_nativeGetFrameBufferSizeBytes(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* reader = fromHandle(handle);
    if (reader == nullptr || !reader->isOpen()) {
        return 0L;
    }
    return static_cast<jlong>(reader->getFrameBufferSizeBytes());
}

}  // extern "C"
