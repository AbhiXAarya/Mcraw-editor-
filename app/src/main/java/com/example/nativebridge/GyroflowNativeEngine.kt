package com.example.nativebridge

import java.io.Closeable

enum class GyroflowStatus(val code: Int) {
    OK(0),
    INVALID_HANDLE(-1),
    INVALID_ARG(-2),
    NO_IMU_DATA(-3),
    COMPUTE_FAILED(-4);

    companion object {
        fun fromCode(code: Int): GyroflowStatus =
            entries.firstOrNull { it.code == code } ?: COMPUTE_FAILED
    }
}

class GyroflowException(
    val status: GyroflowStatus,
    message: String,
) : RuntimeException("[${status.name}] $message")

data class LensCalibration(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val k1: Float = 0f,
    val k2: Float = 0f,
    val k3: Float = 0f,
    val k4: Float = 0f,
)

data class FrameWarpData(
    val rowCount: Int,
    val width: Int,
    val height: Int,
    val cropScale: Float,
    val lens: LensCalibration,
    val readoutTimeMs: Float,
    val timestampNs: Long,
    /** Packed row-major 3x3 homography matrices (rowCount * 9 floats). */
    val rowMatrices: FloatArray,
)

/**
 * Kotlin wrapper around native GyroflowBridge (Rust gyroflow_core C-ABI when linked,
 * or C++20 SO(3) quaternion SLERP + rolling-shutter homography solver).
 */
class GyroflowNativeEngine : Closeable {

    private var nativeHandle: Long = nativeCreate()
    private var configuredRowBands: Int = DEFAULT_ROW_BANDS

    val isGyroflowCoreLinked: Boolean
        get() = nativeIsGyroflowCoreLinked()

    val backendName: String
        get() = nativeGetBackendName()

    @Throws(GyroflowException::class)
    fun configure(
        width: Int,
        height: Int,
        fps: Double,
        frameCount: Int,
        readoutTimeMs: Double = 15.0,
        smoothness: Double = 0.5,
        maxZoomPercent: Double = 120.0,
        rowBands: Int = DEFAULT_ROW_BANDS,
    ) {
        checkOpen()
        configuredRowBands = rowBands.coerceIn(1, 128)
        val status = GyroflowStatus.fromCode(
            nativeConfigure(
                nativeHandle,
                width,
                height,
                fps,
                frameCount,
                readoutTimeMs,
                smoothness,
                maxZoomPercent,
                configuredRowBands,
            )
        )
        if (status != GyroflowStatus.OK) {
            throw GyroflowException(status, nativeGetLastError(nativeHandle))
        }
    }

    @Throws(GyroflowException::class)
    fun setLensCalibration(lens: LensCalibration) {
        checkOpen()
        val status = GyroflowStatus.fromCode(
            nativeSetLens(
                nativeHandle,
                lens.fx,
                lens.fy,
                lens.cx,
                lens.cy,
                lens.k1,
                lens.k2,
                lens.k3,
                lens.k4,
            )
        )
        if (status != GyroflowStatus.OK) {
            throw GyroflowException(status, nativeGetLastError(nativeHandle))
        }
    }

    @Throws(GyroflowException::class)
    fun loadImuSamples(
        gyroSamples: List<MotionSample>,
        accelSamples: List<MotionSample> = emptyList(),
        syncOffsetNs: Long = 0L,
    ) {
        checkOpen()
        val gyroTs = LongArray(gyroSamples.size) { gyroSamples[it].timestampNs }
        val gyroXyz = FloatArray(gyroSamples.size * 3)
        gyroSamples.forEachIndexed { idx, s ->
            val base = idx * 3
            gyroXyz[base] = s.x
            gyroXyz[base + 1] = s.y
            gyroXyz[base + 2] = s.z
        }

        val accelTs = LongArray(accelSamples.size) { accelSamples[it].timestampNs }
        val accelXyz = FloatArray(accelSamples.size * 3)
        accelSamples.forEachIndexed { idx, s ->
            val base = idx * 3
            accelXyz[base] = s.x
            accelXyz[base + 1] = s.y
            accelXyz[base + 2] = s.z
        }

        val status = GyroflowStatus.fromCode(
            nativeLoadImu(nativeHandle, gyroTs, gyroXyz, accelTs, accelXyz, syncOffsetNs)
        )
        if (status != GyroflowStatus.OK) {
            throw GyroflowException(status, nativeGetLastError(nativeHandle))
        }
    }

    @Throws(GyroflowException::class)
    fun computeFrameWarp(frameIndex: Int, timestampNs: Long): FrameWarpData {
        checkOpen()
        val matrices = FloatArray(configuredRowBands * 9)
        val metaFloat = FloatArray(10)
        val metaInt = IntArray(3)

        val status = GyroflowStatus.fromCode(
            nativeComputeFrameWarp(
                nativeHandle,
                frameIndex,
                timestampNs,
                matrices,
                metaFloat,
                metaInt,
            )
        )
        if (status != GyroflowStatus.OK) {
            throw GyroflowException(status, nativeGetLastError(nativeHandle))
        }

        val actualRows = metaInt[0]
        return FrameWarpData(
            rowCount = actualRows,
            width = metaInt[1],
            height = metaInt[2],
            cropScale = metaFloat[0],
            lens = LensCalibration(
                fx = metaFloat[1],
                fy = metaFloat[2],
                cx = metaFloat[3],
                cy = metaFloat[4],
                k1 = metaFloat[5],
                k2 = metaFloat[6],
                k3 = metaFloat[7],
                k4 = metaFloat[8],
            ),
            readoutTimeMs = metaFloat[9],
            timestampNs = timestampNs,
            rowMatrices = if (actualRows == configuredRowBands) {
                matrices
            } else {
                matrices.copyOf(actualRows * 9)
            },
        )
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private fun checkOpen() {
        if (nativeHandle == 0L) {
            throw GyroflowException(GyroflowStatus.INVALID_HANDLE, "GyroflowNativeEngine is closed")
        }
    }

    private external fun nativeIsGyroflowCoreLinked(): Boolean
    private external fun nativeGetBackendName(): String
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeGetLastError(handle: Long): String
    private external fun nativeConfigure(
        handle: Long,
        width: Int,
        height: Int,
        fps: Double,
        frameCount: Int,
        readoutTimeMs: Double,
        smoothness: Double,
        maxZoomPercent: Double,
        rowBands: Int,
    ): Int
    private external fun nativeSetLens(
        handle: Long,
        fx: Float,
        fy: Float,
        cx: Float,
        cy: Float,
        k1: Float,
        k2: Float,
        k3: Float,
        k4: Float,
    ): Int
    private external fun nativeLoadImu(
        handle: Long,
        gyroTimestampsNs: LongArray,
        gyroXyzInterleaved: FloatArray,
        accelTimestampsNs: LongArray,
        accelXyzInterleaved: FloatArray,
        syncOffsetNs: Long,
    ): Int
    private external fun nativeComputeFrameWarp(
        handle: Long,
        frameIndex: Int,
        timestampNs: Long,
        outMatrices: FloatArray,
        outMetaFloat: FloatArray,
        outMetaInt: IntArray,
    ): Int

    companion object {
        const val DEFAULT_ROW_BANDS = 32

        init {
            System.loadLibrary("rawcine_engine")
        }
    }
}
