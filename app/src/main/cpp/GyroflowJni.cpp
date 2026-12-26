#include "GyroflowBridge.hpp"

#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>

#include <mutex>

namespace {

rawcine::GyroflowBridge* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<rawcine::GyroflowBridge*>(static_cast<intptr_t>(handle));
}

std::once_flag gAndroidInitFlag;
jobject gAppContextGlobalRef = nullptr;

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_example_nativebridge_NativeEngineLoader_nativeInitAndroid(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject appContext
) {
    if (env == nullptr || appContext == nullptr) {
        return;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        return;
    }
    std::call_once(gAndroidInitFlag, [env, vm, appContext]() {
        gAppContextGlobalRef = env->NewGlobalRef(appContext);
        if (gAppContextGlobalRef != nullptr) {
            rawcine::GyroflowBridge::initAndroid(vm, gAppContextGlobalRef);
        }
    });
}

JNIEXPORT jboolean JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeIsGyroflowCoreLinked(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return rawcine::GyroflowBridge::isGyroflowCoreLinked() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeGetBackendName(
    JNIEnv* env,
    jobject /*thiz*/
) {
    return env->NewStringUTF(rawcine::GyroflowBridge::getBackendName());
}

JNIEXPORT jlong JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeCreate(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    auto* engine = new (std::nothrow) rawcine::GyroflowBridge();
    return static_cast<jlong>(reinterpret_cast<intptr_t>(engine));
}

JNIEXPORT void JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeDestroy(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    auto* engine = fromHandle(handle);
    delete engine;
}

JNIEXPORT jstring JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeGetLastError(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return env->NewStringUTF("Invalid GyroflowBridge handle");
    }
    return env->NewStringUTF(engine->getLastError().c_str());
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeConfigure(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint width,
    jint height,
    jdouble fps,
    jint frameCount,
    jdouble readoutTimeMs,
    jdouble smoothness,
    jdouble maxZoomPercent,
    jdouble lowPassHz,
    jdouble horizonLockAmount,
    jint rowBands
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidHandle);
    }
    rawcine::StabilizationConfig cfg{
        .width = static_cast<int32_t>(width),
        .height = static_cast<int32_t>(height),
        .fps = static_cast<double>(fps),
        .frameCount = static_cast<int32_t>(frameCount),
        .readoutTimeMs = static_cast<double>(readoutTimeMs),
        .smoothness = static_cast<double>(smoothness),
        .maxZoomPercent = static_cast<double>(maxZoomPercent),
        .lowPassHz = static_cast<double>(lowPassHz),
        .horizonLockAmount = static_cast<double>(horizonLockAmount),
        .syncOffsetNs = 0,
        .rowBands = static_cast<int32_t>(rowBands),
    };
    return static_cast<jint>(engine->configure(cfg));
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeSetLens(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jfloat fx,
    jfloat fy,
    jfloat cx,
    jfloat cy,
    jfloat k1,
    jfloat k2,
    jfloat k3,
    jfloat k4
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidHandle);
    }
    rawcine::LensCalibration lens{fx, fy, cx, cy, k1, k2, k3, k4};
    return static_cast<jint>(engine->setLensCalibration(lens));
}

JNIEXPORT jint JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeLoadImu(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jlongArray gyroTimestampsNs,
    jfloatArray gyroXyzInterleaved,
    jlongArray accelTimestampsNs,
    jfloatArray accelXyzInterleaved,
    jlong syncOffsetNs,
    jstring imuOrientation
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidHandle);
    }

    auto readSamples = [env](jlongArray tsArr, jfloatArray xyzArr) {
        std::vector<rawcine::MotionSample> out;
        if (tsArr == nullptr || xyzArr == nullptr) return out;
        const jsize n = env->GetArrayLength(tsArr);
        if (n <= 0 || env->GetArrayLength(xyzArr) < n * 3) return out;

        std::vector<jlong> ts(static_cast<size_t>(n));
        std::vector<jfloat> xyz(static_cast<size_t>(n) * 3u);
        env->GetLongArrayRegion(tsArr, 0, n, ts.data());
        env->GetFloatArrayRegion(xyzArr, 0, n * 3, xyz.data());

        out.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            const size_t base = static_cast<size_t>(i) * 3u;
            out.push_back(rawcine::MotionSample{
                .timestampNs = static_cast<int64_t>(ts[static_cast<size_t>(i)]),
                .x = xyz[base],
                .y = xyz[base + 1u],
                .z = xyz[base + 2u],
            });
        }
        return out;
    };

    std::string orient = "XYZ";
    if (imuOrientation != nullptr) {
        const char* chars = env->GetStringUTFChars(imuOrientation, nullptr);
        if (chars != nullptr) {
            orient = chars;
            env->ReleaseStringUTFChars(imuOrientation, chars);
        }
    }

    const auto gyro = readSamples(gyroTimestampsNs, gyroXyzInterleaved);
    const auto accel = readSamples(accelTimestampsNs, accelXyzInterleaved);
    return static_cast<jint>(engine->loadImuSamples(gyro, accel, static_cast<int64_t>(syncOffsetNs), orient));
}

/**
 * Computes rolling-shutter row homographies for [frameIndex] at [timestampNs].
 *
 * outMatrices: caller buffer sized at least maxRows * 9 floats.
 * outMetaFloat (length 10):
 *   [0] cropScale, [1] fx, [2] fy, [3] cx, [4] cy,
 *   [5] k1, [6] k2, [7] k3, [8] k4, [9] readoutTimeMs
 * outMetaInt (length 3):
 *   [0] actualRowCount, [1] width, [2] height
 */
JNIEXPORT jint JNICALL
Java_com_example_nativebridge_GyroflowNativeEngine_nativeComputeFrameWarp(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jint frameIndex,
    jlong timestampNs,
    jfloatArray outMatrices,
    jfloatArray outMetaFloat,
    jintArray outMetaInt
) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidHandle);
    }
    if (outMatrices == nullptr || outMetaFloat == nullptr || outMetaInt == nullptr) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidArg);
    }

    rawcine::FrameWarpResult result;
    const auto status = engine->computeFrameWarp(
        static_cast<int32_t>(frameIndex),
        static_cast<int64_t>(timestampNs),
        result
    );
    if (status != rawcine::GyroflowStatus::Ok) {
        return static_cast<jint>(status);
    }

    const jsize needed = static_cast<jsize>(result.rowMatrices.size());
    if (env->GetArrayLength(outMatrices) < needed ||
        env->GetArrayLength(outMetaFloat) < 10 ||
        env->GetArrayLength(outMetaInt) < 3) {
        return static_cast<jint>(rawcine::GyroflowStatus::InvalidArg);
    }

    env->SetFloatArrayRegion(outMatrices, 0, needed, result.rowMatrices.data());

    jfloat metaFloat[10] = {
        result.cropScale,
        result.lens.fx,
        result.lens.fy,
        result.lens.cx,
        result.lens.cy,
        result.lens.k1,
        result.lens.k2,
        result.lens.k3,
        result.lens.k4,
        result.readoutTimeMs,
    };
    jint metaInt[3] = {result.rowCount, result.width, result.height};

    env->SetFloatArrayRegion(outMetaFloat, 0, 10, metaFloat);
    env->SetIntArrayRegion(outMetaInt, 0, 3, metaInt);
    return static_cast<jint>(rawcine::GyroflowStatus::Ok);
}

}  // extern "C"
