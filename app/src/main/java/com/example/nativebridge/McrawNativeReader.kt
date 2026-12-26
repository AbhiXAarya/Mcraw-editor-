package com.example.nativebridge

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.OpenableColumns
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class BayerPattern(val code: Int) {
    RGGB(0),
    GRBG(1),
    GBRG(2),
    BGGR(3),
    UNKNOWN(-1);

    companion object {
        fun fromCode(code: Int): BayerPattern =
            entries.firstOrNull { it.code == code } ?: UNKNOWN
    }
}

enum class McrawStatus(val code: Int) {
    OK(0),
    INVALID_FD(-1),
    OPEN_FAILED(-2),
    INVALID_HANDLE(-3),
    OUT_OF_RANGE(-4),
    BUFFER_TOO_SMALL(-5),
    DECODE_FAILED(-6),
    NO_GYRO_DATA(-7),
    NO_ACCEL_DATA(-8),
    NO_AUDIO_DATA(-9),
    ENGINE_NOT_LINKED(-10);

    companion object {
        fun fromCode(code: Int): McrawStatus =
            entries.firstOrNull { it.code == code } ?: DECODE_FAILED
    }
}

class McrawException(
    val status: McrawStatus,
    message: String,
) : RuntimeException("[${status.name}] $message")

data class MotionSample(
    val timestampNs: Long,
    val x: Float,
    val y: Float,
    val z: Float,
)

data class AudioPayload(
    val sampleRateHz: Int,
    val channels: Int,
    val chunkTimestampsNs: LongArray,
    val chunkSampleCounts: IntArray,
    val interleavedPcm: ShortArray,
)

data class McrawContainerInfo(
    val width: Int,
    val height: Int,
    val frameCount: Int,
    val nominalFps: Float,
    val durationNs: Long,
    val bayerPattern: BayerPattern,
    val audioSampleRateHz: Int,
    val audioChannels: Int,
    val audioChunkCount: Int,
    val gyroSampleCount: Int,
    val accelSampleCount: Int,
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val asShotNeutral: FloatArray,
    val colorMatrix1: FloatArray,
    val colorMatrix2: FloatArray,
    val forwardMatrix1: FloatArray,
    val forwardMatrix2: FloatArray,
    val noiseProfile: FloatArray,
) {
    val frameBufferSizeBytes: Long
        get() = width.toLong() * height.toLong() * 2L
}

data class McrawFrameInfo(
    val frameIndex: Int,
    val width: Int,
    val height: Int,
    val rowStrideBytes: Int,
    val timestampNs: Long,
    val exposureTimeNs: Long,
    val iso: Int,
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val asShotNeutral: FloatArray,
    val noiseProfile: FloatArray,
    val baselineExposureEv: Float,
    val dynamicRangeBias: Float,
)

/**
 * Thread-safe Kotlin wrapper over the native C++20 McrawReader.
 * Accepts an Android Content URI or ParcelFileDescriptor without requiring
 * broad storage permissions (Storage Access Framework compliant).
 */
class McrawNativeReader : Closeable {

    private var nativeHandle: Long = 0L

    val isOpen: Boolean
        get() = nativeHandle != 0L

    val isDecoderLinked: Boolean
        get() = NativeEngineLoader.ensureLoaded() && nativeIsDecoderLinked()

    @Throws(McrawException::class)
    fun open(
        contentResolver: ContentResolver,
        uri: Uri,
        cacheDir: File? = null,
    ): McrawContainerInfo {
        val pfd = contentResolver.openFileDescriptor(uri, "r")
            ?: throw McrawException(McrawStatus.OPEN_FAILED, "Unable to open ParcelFileDescriptor for $uri")
        val fdFailure: McrawException = try {
            return pfd.use { descriptor ->
                open(descriptor)
            }
        } catch (ex: McrawException) {
            if (ex.status != McrawStatus.OPEN_FAILED || cacheDir == null) {
                throw ex
            }
            ex
        }

        // Android Scoped Storage / FUSE / SELinux can reject reopening /proc/self/fd/<fd> by path.
        // Fall back to staging into app-private cacheDir (reused across probe + export) and open
        // by real filesystem path without requiring any broad storage permissions.
        Log.w(TAG, "Direct FD open failed (${fdFailure.message}); staging .mcraw into private cache")
        val stagedFile = stageUriToCache(contentResolver, uri, cacheDir)
        return openPath(stagedFile.absolutePath)
    }

    @Throws(McrawException::class)
    fun open(pfd: ParcelFileDescriptor): McrawContainerInfo {
        ensureHandle()
        val statusCode = nativeOpenFd(nativeHandle, pfd.fd)
        val status = McrawStatus.fromCode(statusCode)
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }
        return getContainerInfo()
    }

    @Throws(McrawException::class)
    fun openPath(filePath: String): McrawContainerInfo {
        ensureHandle()
        val statusCode = nativeOpenPath(nativeHandle, filePath)
        val status = McrawStatus.fromCode(statusCode)
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }
        return getContainerInfo()
    }

    private fun stageUriToCache(
        contentResolver: ContentResolver,
        uri: Uri,
        cacheDir: File,
    ): File {
        val stageDir = File(cacheDir, STAGED_DIR_NAME).apply { mkdirs() }
        val activeFile = File(stageDir, STAGED_FILE_NAME)
        val metaFile = File(stageDir, STAGED_META_NAME)
        val expectedSize = queryFileSize(contentResolver, uri)
        val uriString = uri.toString()

        // Reuse the staged file if it already matches this URI and size (e.g., probe -> export).
        if (activeFile.exists() && activeFile.length() > 0L && metaFile.exists()) {
            val lines = runCatching { metaFile.readLines() }.getOrDefault(emptyList())
            val cachedUri = lines.getOrNull(0)
            val cachedSize = lines.getOrNull(1)?.toLongOrNull() ?: -1L
            if (cachedUri == uriString && (expectedSize <= 0L || (cachedSize == expectedSize && activeFile.length() == expectedSize))) {
                Log.i(TAG, "Reusing staged .mcraw (${activeFile.length()} bytes)")
                return activeFile
            }
        }

        // Check free disk space before copying.
        if (expectedSize > 0L) {
            val availableBytes = runCatching { StatFs(stageDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            val requiredBytes = expectedSize + MIN_FREE_HEADROOM_BYTES
            if (availableBytes < requiredBytes) {
                val needMb = requiredBytes / (1024L * 1024L)
                val availMb = availableBytes / (1024L * 1024L)
                throw McrawException(
                    McrawStatus.OPEN_FAILED,
                    "Android blocked direct .mcraw access and not enough free cache space to stage clip " +
                        "(need ${needMb} MB, have ${availMb} MB)."
                )
            }
        }

        // Remove previous staged clip before writing the new one.
        activeFile.delete()
        metaFile.delete()
        val tempFile = File(stageDir, "$STAGED_FILE_NAME.tmp")
        tempFile.delete()

        val input = contentResolver.openInputStream(uri)
            ?: throw McrawException(McrawStatus.OPEN_FAILED, "Unable to read .mcraw stream for $uri")

        try {
            input.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buffer = ByteArray(STAGE_BUFFER_BYTES)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                    }
                    dst.flush()
                }
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw McrawException(
                McrawStatus.OPEN_FAILED,
                "Failed to copy .mcraw into app cache: ${t.message ?: t::class.java.simpleName}"
            )
        }

        if (tempFile.length() <= 0L) {
            tempFile.delete()
            throw McrawException(McrawStatus.OPEN_FAILED, "Selected .mcraw file is empty (0 bytes)")
        }

        if (!tempFile.renameTo(activeFile)) {
            tempFile.copyTo(activeFile, overwrite = true)
            tempFile.delete()
        }
        runCatching {
            metaFile.writeText("$uriString\n${activeFile.length()}")
        }
        Log.i(TAG, "Staged .mcraw into ${activeFile.absolutePath} (${activeFile.length()} bytes)")
        return activeFile
    }

    private fun queryFileSize(contentResolver: ContentResolver, uri: Uri): Long =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)

    @Throws(McrawException::class)
    fun getContainerInfo(): McrawContainerInfo {
        checkOpen()
        val ints = IntArray(9)
        val longs = LongArray(1)
        val floats = FloatArray(47)
        val status = McrawStatus.fromCode(
            nativeGetContainerInfo(nativeHandle, ints, longs, floats)
        )
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }
        return McrawContainerInfo(
            width = ints[0],
            height = ints[1],
            frameCount = ints[2],
            bayerPattern = BayerPattern.fromCode(ints[3]),
            audioSampleRateHz = ints[4],
            audioChannels = ints[5],
            audioChunkCount = ints[6],
            gyroSampleCount = ints[7],
            accelSampleCount = ints[8],
            durationNs = longs[0],
            nominalFps = floats[0],
            blackLevel = floats.copyOfRange(1, 5),
            whiteLevel = floats[5],
            asShotNeutral = floats.copyOfRange(6, 9),
            colorMatrix1 = floats.copyOfRange(9, 18),
            colorMatrix2 = floats.copyOfRange(18, 27),
            forwardMatrix1 = floats.copyOfRange(27, 36),
            forwardMatrix2 = floats.copyOfRange(36, 45),
            noiseProfile = floats.copyOfRange(45, 47),
        )
    }

    fun getFrameTimestampsNs(): LongArray {
        checkOpen()
        return nativeGetFrameTimestampsNs(nativeHandle) ?: LongArray(0)
    }

    /**
     * Allocates a reusable native-order direct ByteBuffer sized for one unpacked 16-bit Bayer plane.
     */
    fun allocateReusableFrameBuffer(): ByteBuffer {
        checkOpen()
        val bytes = nativeGetFrameBufferSizeBytes(nativeHandle)
        require(bytes > 0L && bytes <= Int.MAX_VALUE) {
            "Invalid frame buffer size reported by native reader: $bytes"
        }
        return ByteBuffer.allocateDirect(bytes.toInt()).order(ByteOrder.nativeOrder())
    }

    /**
     * Decodes a frame directly into [targetBuffer] with zero JVM heap copy.
     */
    @Throws(McrawException::class)
    fun decodeFrameInto(frameIndex: Int, targetBuffer: ByteBuffer): McrawFrameInfo {
        checkOpen()
        require(targetBuffer.isDirect) { "targetBuffer must be a direct ByteBuffer" }
        targetBuffer.clear()

        val metaLongs = LongArray(2)
        val metaInts = IntArray(4)
        val metaFloats = FloatArray(12)

        val status = McrawStatus.fromCode(
            nativeDecodeFrameDirect(
                nativeHandle,
                frameIndex,
                targetBuffer,
                metaLongs,
                metaInts,
                metaFloats,
            )
        )
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }

        val requiredBytes = metaInts[1] * metaInts[2]
        if (requiredBytes in 1..targetBuffer.capacity()) {
            targetBuffer.limit(requiredBytes)
        }

        return McrawFrameInfo(
            frameIndex = frameIndex,
            width = metaInts[0],
            height = metaInts[1],
            rowStrideBytes = metaInts[2],
            iso = metaInts[3],
            timestampNs = metaLongs[0],
            exposureTimeNs = metaLongs[1],
            blackLevel = metaFloats.copyOfRange(0, 4),
            whiteLevel = metaFloats[4],
            asShotNeutral = metaFloats.copyOfRange(5, 8),
            noiseProfile = metaFloats.copyOfRange(8, 10),
            baselineExposureEv = metaFloats[10],
            dynamicRangeBias = metaFloats[11],
        )
    }

    @Throws(McrawException::class)
    fun loadGyroSamples(expectedCount: Int): List<MotionSample> =
        loadMotionSamples(isGyro = true, expectedCount = expectedCount)

    @Throws(McrawException::class)
    fun loadAccelSamples(expectedCount: Int): List<MotionSample> =
        loadMotionSamples(isGyro = false, expectedCount = expectedCount)

    private fun loadMotionSamples(isGyro: Boolean, expectedCount: Int): List<MotionSample> {
        checkOpen()
        if (expectedCount <= 0) return emptyList()

        val timestamps = LongArray(expectedCount)
        val xyz = FloatArray(expectedCount * 3)
        val status = McrawStatus.fromCode(
            nativeGetMotionSamples(nativeHandle, isGyro, timestamps, xyz)
        )
        if (status == McrawStatus.NO_GYRO_DATA || status == McrawStatus.NO_ACCEL_DATA) {
            return emptyList()
        }
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }

        return List(expectedCount) { i ->
            val base = i * 3
            MotionSample(
                timestampNs = timestamps[i],
                x = xyz[base],
                y = xyz[base + 1],
                z = xyz[base + 2],
            )
        }
    }

    @Throws(McrawException::class)
    fun loadAudioPayload(containerInfo: McrawContainerInfo): AudioPayload? {
        checkOpen()
        if (containerInfo.audioChunkCount <= 0) return null

        val holder = arrayOfNulls<Any>(3)
        val status = McrawStatus.fromCode(nativeGetAudioPayload(nativeHandle, holder))
        if (status == McrawStatus.NO_AUDIO_DATA) return null
        if (status != McrawStatus.OK) {
            throw McrawException(status, nativeGetLastError(nativeHandle))
        }

        val chunkTimestamps = holder[0] as LongArray
        val chunkLengths = holder[1] as IntArray
        val pcmSamples = holder[2] as ShortArray

        return AudioPayload(
            sampleRateHz = containerInfo.audioSampleRateHz,
            channels = containerInfo.audioChannels,
            chunkTimestampsNs = chunkTimestamps,
            chunkSampleCounts = chunkLengths,
            interleavedPcm = pcmSamples,
        )
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeClose(nativeHandle)
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private fun ensureHandle() {
        if (!NativeEngineLoader.ensureLoaded()) {
            throw McrawException(
                McrawStatus.ENGINE_NOT_LINKED,
                NativeEngineLoader.formatUnavailableMessage("McrawNativeReader"),
            )
        }
        if (nativeHandle == 0L) {
            nativeHandle = nativeCreate()
            if (nativeHandle == 0L) {
                throw McrawException(McrawStatus.OPEN_FAILED, "Failed to allocate native McrawReader")
            }
        }
    }

    private fun checkOpen() {
        if (nativeHandle == 0L) {
            throw McrawException(McrawStatus.INVALID_HANDLE, "McrawNativeReader is not open")
        }
    }

    private external fun nativeIsDecoderLinked(): Boolean
    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeOpenFd(handle: Long, fd: Int): Int
    private external fun nativeOpenPath(handle: Long, path: String): Int
    private external fun nativeClose(handle: Long)
    private external fun nativeGetLastError(handle: Long): String
    private external fun nativeGetContainerInfo(
        handle: Long,
        intOut: IntArray,
        longOut: LongArray,
        floatOut: FloatArray,
    ): Int
    private external fun nativeGetFrameTimestampsNs(handle: Long): LongArray?
    private external fun nativeGetFrameBufferSizeBytes(handle: Long): Long
    private external fun nativeDecodeFrameDirect(
        handle: Long,
        frameIndex: Int,
        directByteBuffer: ByteBuffer,
        metaLongOut: LongArray,
        metaIntOut: IntArray,
        metaFloatOut: FloatArray,
    ): Int
    private external fun nativeGetMotionSamples(
        handle: Long,
        isGyro: Boolean,
        outTimestampsNs: LongArray,
        outXyzInterleaved: FloatArray,
    ): Int
    private external fun nativeGetAudioPayload(
        handle: Long,
        outResultHolder: Array<Any?>,
    ): Int

    companion object {
        private const val TAG = "McrawNativeReader"
        private const val STAGED_DIR_NAME = "mcraw_staged"
        private const val STAGED_FILE_NAME = "active.mcraw"
        private const val STAGED_META_NAME = "active.meta"
        private const val STAGE_BUFFER_BYTES = 1024 * 1024
        private const val MIN_FREE_HEADROOM_BYTES = 64L * 1024L * 1024L

        fun clearStagedCache(cacheDir: File) {
            runCatching {
                val stageDir = File(cacheDir, STAGED_DIR_NAME)
                if (stageDir.exists()) {
                    stageDir.deleteRecursively()
                }
            }
        }
    }
}
