package com.example.encoder

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.view.Surface
import com.example.nativebridge.AudioPayload
import com.example.nativebridge.GyroflowNativeEngine
import com.example.nativebridge.LensCalibration
import com.example.nativebridge.McrawFrameInfo
import com.example.nativebridge.McrawNativeReader
import com.example.pipeline.CubeLut3D
import com.example.pipeline.DcpProfile
import com.example.pipeline.DeviceProfile
import com.example.pipeline.GcsvGyroData
import com.example.pipeline.GcsvParser
import com.example.pipeline.LogCurve
import com.example.pipeline.RawGlPipeline
import com.example.pipeline.RenderSettings
import com.example.pipeline.TargetGamut
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

enum class ExportPhase(val label: String) {
    OPENING("Opening .mcraw container"),
    LOADING_GYRO("Synchronizing gyro telemetry"),
    INIT_ENCODER("Initializing 10-bit HEVC encoder"),
    ENCODING("Processing & encoding frames"),
    MUXING_AUDIO("Encoding & syncing audio track"),
    FINALIZING("Finalizing MP4 container"),
    COMPLETED("Export complete"),
}

data class ExportProgress(
    val phase: ExportPhase,
    val currentFrame: Int = 0,
    val totalFrames: Int = 0,
    val elapsedSeconds: Float = 0f,
    val processingFps: Float = 0f,
    val is10BitActive: Boolean = false,
    val gyroBackend: String = "",
    val encoderName: String = "",
) {
    val fraction: Float
        get() = when {
            phase == ExportPhase.COMPLETED -> 1f
            totalFrames <= 0 -> 0f
            else -> (currentFrame.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
        }
}

data class ExportRequest(
    val inputUri: Uri,
    val outputUri: Uri,
    val targetGamut: TargetGamut = TargetGamut.ARRI_WIDE_GAMUT_3,
    val logCurve: LogCurve = LogCurve.ARRI_LOG_C3,
    val highlightRecoveryEnabled: Boolean = true,
    val highlightRecoveryStrength: Float = 0.85f,
    val denoiseEnabled: Boolean = true,
    val lumaDenoiseEnabled: Boolean = true,
    val lumaDenoiseStrength: Float = 0.40f,
    val chromaDenoiseEnabled: Boolean = true,
    val chromaDenoiseStrength: Float = 0.65f,
    val temporalDenoiseEnabled: Boolean = false,
    val temporalDenoiseStrength: Float = 0.55f,
    val temporalSharpness: Float = 0.35f,
    val motionCompensationEnabled: Boolean = true,
    val stabilizationEnabled: Boolean = true,
    val smoothness: Float = 0.5f,
    val readoutTimeMs: Float = 15.0f,
    val maxZoomPercent: Float = 125.0f,
    val lowPassHz: Float = 0.0f,
    val horizonLockAmount: Float = 0.0f,
    val syncOffsetMs: Float = 0.0f,
    val imuOrientation: String = "XYZ",
    val exposureOffsetEv: Float = 0f,
    val dcpProfile: DcpProfile? = null,
    val cubeLut: CubeLut3D? = null,
    val lutIntensity: Float = 1.0f,
    val externalGyroData: GcsvGyroData? = null,
    val deviceProfile: DeviceProfile? = null,
    val lensCalibration: LensCalibration? = null,
    val bitrateBpsOverride: Int? = null,
)

data class ExportSummary(
    val outputUri: Uri,
    val frameCount: Int,
    val width: Int,
    val height: Int,
    val fps: Float,
    val durationSec: Float,
    val is10BitMain10: Boolean,
    val hasAudioTrack: Boolean,
    val gyroBackend: String,
    val encoderName: String,
    val elapsedSec: Float,
)

data class EncoderCapability(
    val codecName: String,
    val supportsMain10: Boolean,
    val supportsHlg10: Boolean,
)

/**
 * Hardware-accelerated 10-bit HEVC (Main10) encoder paired with an AAC-LC audio track
 * and MediaMuxer MP4 output. Uses a zero-copy EGLSurface connected directly to
 * [RawGlPipeline] so frames never leave GPU memory during encoding.
 */
class HevcVideoEncoder(
    val width: Int,
    val height: Int,
    val fps: Float,
    val logCurve: LogCurve,
    private val bitrateBps: Int = recommendBitrateBps(width, height, fps),
    private val outputFd: FileDescriptor? = null,
    private val outputFile: File? = null,
    private val audioSampleRateHz: Int = 0,
    private val audioChannels: Int = 0,
) : Closeable {

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var eglSurface: EglCoreSurface? = null
    private var muxer: MediaMuxer? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val hasAudioTrack: Boolean = audioSampleRateHz > 0 && audioChannels in 1..2

    private val videoBufferInfo = MediaCodec.BufferInfo()
    private val audioBufferInfo = MediaCodec.BufferInfo()

    private data class PendingSample(
        val isVideo: Boolean,
        val data: ByteArray,
        val info: MediaCodec.BufferInfo,
    )

    private val pendingSamples = ArrayDeque<PendingSample>()
    private var videoFramesSubmitted = 0
    private var videoFramesWritten = 0
    private var audioPacketsWritten = 0
    private var lastVideoPtsNs = -1L

    // Incremental audio pump state so AAC track format is ready during video encoding
    private var audioPayloadState: AudioPayload? = null
    private var audioBaseTimestampNs = 0L
    private var audioSampleCursor = 0
    private var audioChunkIdx = 0
    private var audioChunkCursor = 0
    private var audioEosQueued = false
    private var lastAudioPtsUs = -1L
    private var audioScratch: ByteBuffer? = null

    var encoderName: String = ""
        private set
    var is10BitMain10: Boolean = false
        private set
    var isEgl10Bit: Boolean = false
        private set

    fun start(): EglCoreSurface {
        require(width > 0 && height > 0 && fps > 0f) { "Invalid encoder format: ${width}x${height}@$fps" }

        // Ensure even dimensions required by hardware YUV420 / P010 encoders
        val alignedW = width and 1.inv()
        val alignedH = height and 1.inv()

        val cap = queryBestHevcEncoder()
        encoderName = cap?.codecName ?: "video/hevc-default"
        is10BitMain10 = cap?.supportsMain10 == true

        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, alignedW, alignedH).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setFloat(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )

            // Wide-gamut BT.2020 color tags & 10-bit HEVC Main10 profile
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            if (logCurve == LogCurve.HLG) {
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else {
                // LogC3 / S-Log3 preserve full code-value headroom across 10-bit [0..1023]
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
            }

            if (is10BitMain10) {
                val profile = if (logCurve == LogCurve.HLG && cap?.supportsHlg10 == true) {
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                } else {
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                setInteger(MediaFormat.KEY_PROFILE, profile)
            } else {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                )
            }
        }

        val codec = if (cap != null) {
            MediaCodec.createByCodecName(cap.codecName)
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
        }
        codec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()

        videoCodec = codec
        inputSurface = surface
        val egl = EglCoreSurface(surface, prefer10Bit = is10BitMain10)
        eglSurface = egl
        isEgl10Bit = egl.is10BitConfig

        if (hasAudioTrack) {
            val audioFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                audioSampleRateHz,
                audioChannels,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (audioChannels == 1) 128_000 else 256_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            audioCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { aac ->
                aac.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                aac.start()
            }
        }

        muxer = when {
            outputFd != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                MediaMuxer(outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            outputFile != null -> {
                MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            else -> throw IllegalArgumentException("Either outputFd (API 26+) or outputFile is required")
        }

        return egl
    }

    /**
     * Submits the frame currently rendered into [eglSurface] with an exact presentation timestamp,
     * keeping the AAC audio track interleaved so [muxer] starts as soon as both formats emit.
     */
    fun submitRenderedFrame(ptsNs: Long) {
        val egl = checkNotNull(eglSurface) { "Encoder not started" }
        val safePtsNs = if (lastVideoPtsNs < 0L) {
            max(0L, ptsNs)
        } else {
            max(ptsNs, lastVideoPtsNs + 1_000L)
        }
        lastVideoPtsNs = safePtsNs

        if (hasAudioTrack && !audioEosQueued) {
            // Keep audio slightly ahead of video so the muxer receives both track formats right away.
            pumpAudioUpTo(safePtsNs + AUDIO_LEAD_NS)
        }
        drainVideo(endOfStream = false)
        egl.setPresentationTimeNs(safePtsNs)
        egl.swapBuffers()
        videoFramesSubmitted++
        drainVideo(endOfStream = false)
    }

    /**
     * Prepares incremental PCM -> AAC encoding synchronized to [baseTimestampNs] and primes
     * the initial audio window so [audioTrackIndex] becomes available at the start of export.
     */
    fun prepareAudioStream(audio: AudioPayload, baseTimestampNs: Long) {
        if (audioCodec == null || audio.interleavedPcm.isEmpty() || audio.channels <= 0 || audio.sampleRateHz <= 0) {
            return
        }
        audioPayloadState = audio
        audioBaseTimestampNs = baseTimestampNs
        audioSampleCursor = 0
        audioChunkIdx = 0
        audioChunkCursor = 0
        audioEosQueued = false
        lastAudioPtsUs = -1L
        audioScratch = ByteBuffer.allocate(4096 * audio.channels * 2).order(ByteOrder.LITTLE_ENDIAN)

        // Prime initial audio chunk(s) before frame 0 so INFO_OUTPUT_FORMAT_CHANGED fires early,
        // even if the first audio chunk starts slightly after video frame 0.
        val firstAudioPtsNs = currentAudioSamplePtsNs(audio, baseTimestampNs)
        pumpAudioUpTo(max(AUDIO_LEAD_NS, firstAudioPtsNs + AUDIO_LEAD_NS))
    }

    /**
     * Feeds interleaved PCM samples whose presentation time is <= [targetRelPtsNs] into AAC codec.
     */
    fun pumpAudioUpTo(targetRelPtsNs: Long) {
        val aac = audioCodec ?: return
        val audio = audioPayloadState ?: return
        if (audioEosQueued) return

        val pcm = audio.interleavedPcm
        val channels = audio.channels
        val sampleRate = audio.sampleRateHz
        val byteScratch = audioScratch ?: return

        while (audioSampleCursor < pcm.size) {
            val nextPtsNs = currentAudioSamplePtsNs(audio, audioBaseTimestampNs)
            if (nextPtsNs > targetRelPtsNs) break

            val inIdx = aac.dequeueInputBuffer(0L)
            if (inIdx < 0) {
                drainAudio(endOfStream = false)
                break
            }
            val inputBuf = aac.getInputBuffer(inIdx) ?: break
            inputBuf.clear()

            val rawPtsUs = max(0L, nextPtsNs / 1_000L)
            val ptsUs = if (lastAudioPtsUs < 0L) rawPtsUs else max(rawPtsUs, lastAudioPtsUs + 1L)
            lastAudioPtsUs = ptsUs

            val maxSamplesByBuffer = inputBuf.remaining() / 2
            val remainingInChunk = if (audioChunkIdx < audio.chunkSampleCounts.size &&
                audio.chunkSampleCounts[audioChunkIdx] > audioChunkCursor
            ) {
                audio.chunkSampleCounts[audioChunkIdx] - audioChunkCursor
            } else {
                pcm.size - audioSampleCursor
            }
            val countToWrite = minOf(
                maxSamplesByBuffer,
                remainingInChunk,
                pcm.size - audioSampleCursor,
                byteScratch.capacity() / 2,
            )
            if (countToWrite <= 0) break

            byteScratch.clear()
            for (i in 0 until countToWrite) {
                byteScratch.putShort(pcm[audioSampleCursor + i])
            }
            byteScratch.flip()
            inputBuf.put(byteScratch)

            aac.queueInputBuffer(inIdx, 0, countToWrite * 2, ptsUs, 0)
            audioSampleCursor += countToWrite
            audioChunkCursor += countToWrite

            if (audioChunkIdx < audio.chunkSampleCounts.size &&
                audioChunkCursor >= audio.chunkSampleCounts[audioChunkIdx]
            ) {
                audioChunkIdx++
                audioChunkCursor = 0
            }

            drainAudio(endOfStream = false)
        }
        drainAudio(endOfStream = false)
    }

    /**
     * Flushes any remaining PCM audio, queues AAC EOS, and drains remaining compressed AAC packets.
     */
    fun finishAudioStream() {
        val aac = audioCodec ?: return
        val audio = audioPayloadState ?: return
        if (audioEosQueued) return

        val pcm = audio.interleavedPcm
        val channels = audio.channels
        val sampleRate = audio.sampleRateHz
        val byteScratch = audioScratch ?: ByteBuffer.allocate(4096 * channels * 2).order(ByteOrder.LITTLE_ENDIAN)

        while (audioSampleCursor < pcm.size) {
            val inIdx = aac.dequeueInputBuffer(TIMEOUT_US)
            if (inIdx >= 0) {
                val inputBuf = aac.getInputBuffer(inIdx) ?: continue
                inputBuf.clear()

                val rawPtsUs = max(0L, currentAudioSamplePtsNs(audio, audioBaseTimestampNs) / 1_000L)
                val ptsUs = if (lastAudioPtsUs < 0L) rawPtsUs else max(rawPtsUs, lastAudioPtsUs + 1L)
                lastAudioPtsUs = ptsUs

                val maxSamplesByBuffer = inputBuf.remaining() / 2
                val remainingInChunk = if (audioChunkIdx < audio.chunkSampleCounts.size &&
                    audio.chunkSampleCounts[audioChunkIdx] > audioChunkCursor
                ) {
                    audio.chunkSampleCounts[audioChunkIdx] - audioChunkCursor
                } else {
                    pcm.size - audioSampleCursor
                }
                val countToWrite = minOf(
                    maxSamplesByBuffer,
                    remainingInChunk,
                    pcm.size - audioSampleCursor,
                    byteScratch.capacity() / 2,
                )
                if (countToWrite <= 0) break

                byteScratch.clear()
                for (i in 0 until countToWrite) {
                    byteScratch.putShort(pcm[audioSampleCursor + i])
                }
                byteScratch.flip()
                inputBuf.put(byteScratch)

                aac.queueInputBuffer(inIdx, 0, countToWrite * 2, ptsUs, 0)
                audioSampleCursor += countToWrite
                audioChunkCursor += countToWrite

                if (audioChunkIdx < audio.chunkSampleCounts.size &&
                    audioChunkCursor >= audio.chunkSampleCounts[audioChunkIdx]
                ) {
                    audioChunkIdx++
                    audioChunkCursor = 0
                }
            }
            drainAudio(endOfStream = false)
        }

        // Signal audio EOS (bounded retries so a stalled codec cannot hang)
        val totalFrames = pcm.size / channels
        val computedEosPtsUs = (totalFrames.toLong() * 1_000_000L) / sampleRate
        val eosPtsUs = if (lastAudioPtsUs < 0L) computedEosPtsUs else max(computedEosPtsUs, lastAudioPtsUs + 1L)
        for (attempt in 0 until MAX_EOS_INPUT_RETRIES) {
            val eosIdx = aac.dequeueInputBuffer(TIMEOUT_US)
            if (eosIdx >= 0) {
                aac.queueInputBuffer(eosIdx, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                audioEosQueued = true
                break
            }
            drainAudio(endOfStream = false)
        }
        drainAudio(endOfStream = true)
    }

    /**
     * Convenience wrapper to encode an entire [AudioPayload] in one call.
     */
    fun encodeAudioPayload(audio: AudioPayload, baseTimestampNs: Long) {
        prepareAudioStream(audio, baseTimestampNs)
        finishAudioStream()
    }

    private fun currentAudioSamplePtsNs(audio: AudioPayload, baseTimestampNs: Long): Long {
        val chunkStartNs = if (audioChunkIdx < audio.chunkTimestampsNs.size) {
            audio.chunkTimestampsNs[audioChunkIdx]
        } else {
            val fallbackFrames = audioSampleCursor / audio.channels
            baseTimestampNs + (fallbackFrames.toLong() * 1_000_000_000L) / audio.sampleRateHz
        }
        val framesOffsetInChunk = audioChunkCursor / audio.channels
        val extraNs = (framesOffsetInChunk.toLong() * 1_000_000_000L) / audio.sampleRateHz
        return max(0L, chunkStartNs + extraNs - baseTimestampNs)
    }

    /**
     * Signals EOS on the video input surface, drains remaining compressed HEVC packets,
     * validates video output exists, and finalizes the MP4 container.
     */
    fun finish() {
        if (hasAudioTrack && !audioEosQueued) {
            if (audioPayloadState != null) {
                finishAudioStream()
            } else {
                drainAudio(endOfStream = true)
            }
        }
        videoCodec?.signalEndOfInputStream()
        drainVideo(endOfStream = true)

        if (!muxerStarted) {
            tryStartMuxer()
        }
        if (muxerStarted) {
            flushPendingSamples()
            muxer?.stop()
            muxerStarted = false
        }

        check(videoFramesWritten > 0) {
            "HEVC encoder produced 0 video frames (encoder=$encoderName, 10bit=$is10BitMain10, " +
                "egl10bit=$isEgl10Bit, submitted=$videoFramesSubmitted, " +
                "videoTrack=$videoTrackIndex, audioTrack=$audioTrackIndex, audioWritten=$audioPacketsWritten)"
        }
    }

    private fun drainVideo(endOfStream: Boolean) {
        val codec = videoCodec ?: return
        val timeout = if (endOfStream) TIMEOUT_US else 0L
        var emptyTries = 0

        while (true) {
            val status = codec.dequeueOutputBuffer(videoBufferInfo, timeout)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    emptyTries++
                    if (emptyTries >= MAX_EOS_DRAIN_RETRIES) break
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyTries = 0
                    if (videoTrackIndex < 0) {
                        videoTrackIndex = muxer!!.addTrack(codec.outputFormat)
                        tryStartMuxer()
                    }
                }
                status >= 0 -> {
                    emptyTries = 0
                    val outBuf = codec.getOutputBuffer(status)
                    val isCodecConfig = (videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && videoBufferInfo.size > 0 && !isCodecConfig) {
                        writeOrQueueSample(isVideo = true, buffer = outBuf, info = videoBufferInfo)
                    }
                    codec.releaseOutputBuffer(status, false)
                    if ((videoBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun drainAudio(endOfStream: Boolean) {
        val codec = audioCodec ?: return
        val timeout = if (endOfStream) TIMEOUT_US else 0L
        var emptyTries = 0

        while (true) {
            val status = codec.dequeueOutputBuffer(audioBufferInfo, timeout)
            when {
                status == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    emptyTries++
                    if (emptyTries >= MAX_EOS_DRAIN_RETRIES) break
                }
                status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    emptyTries = 0
                    if (audioTrackIndex < 0) {
                        audioTrackIndex = muxer!!.addTrack(codec.outputFormat)
                        tryStartMuxer()
                    }
                }
                status >= 0 -> {
                    emptyTries = 0
                    val outBuf = codec.getOutputBuffer(status)
                    val isCodecConfig = (audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && audioBufferInfo.size > 0 && !isCodecConfig) {
                        writeOrQueueSample(isVideo = false, buffer = outBuf, info = audioBufferInfo)
                    }
                    codec.releaseOutputBuffer(status, false)
                    if ((audioBufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun writeOrQueueSample(
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
    ) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)

        if (muxerStarted) {
            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx >= 0) {
                muxer?.writeSampleData(trackIdx, buffer, info)
                if (isVideo) videoFramesWritten++ else audioPacketsWritten++
            }
        } else {
            val copy = ByteArray(info.size)
            buffer.get(copy)
            val infoCopy = MediaCodec.BufferInfo().apply {
                set(0, info.size, info.presentationTimeUs, info.flags)
            }
            pendingSamples.addLast(PendingSample(isVideo = isVideo, data = copy, info = infoCopy))
        }
    }

    private fun flushPendingSamples() {
        if (!muxerStarted) return
        val m = muxer ?: return
        while (pendingSamples.isNotEmpty()) {
            val sample = pendingSamples.removeFirst()
            val trackIdx = if (sample.isVideo) videoTrackIndex else audioTrackIndex
            if (trackIdx >= 0) {
                m.writeSampleData(trackIdx, ByteBuffer.wrap(sample.data), sample.info)
                if (sample.isVideo) videoFramesWritten++ else audioPacketsWritten++
            }
        }
    }

    private fun tryStartMuxer() {
        if (muxerStarted) return
        val videoReady = videoTrackIndex >= 0
        val audioReady = !hasAudioTrack || audioTrackIndex >= 0
        if (videoReady && audioReady) {
            muxer?.start()
            muxerStarted = true
            flushPendingSamples()
        }
    }

    override fun close() {
        runCatching { eglSurface?.close() }
        eglSurface = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        videoCodec = null

        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null

        if (muxerStarted) {
            runCatching { muxer?.stop() }
            muxerStarted = false
        }
        runCatching { muxer?.release() }
        muxer = null
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
        private const val AUDIO_LEAD_NS = 250_000_000L
        private const val MAX_EOS_INPUT_RETRIES = 100
        private const val MAX_EOS_DRAIN_RETRIES = 200

        fun recommendBitrateBps(width: Int, height: Int, fps: Float): Int {
            // Cinema-grade 10-bit HEVC target (~0.18 bits/pixel/frame, clamped 15..160 Mbps)
            val bpp = 0.18
            val raw = (width.toDouble() * height.toDouble() * fps.toDouble() * bpp).roundToInt()
            return raw.coerceIn(15_000_000, 160_000_000)
        }

        /**
         * Queries hardware/system codecs for the highest-capability HEVC Main10 encoder.
         */
        fun queryBestHevcEncoder(): EncoderCapability? {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var fallback: EncoderCapability? = null

            for (info in codecList.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                    continue
                }
                val caps = runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                }.getOrNull() ?: continue

                val supportsMain10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                val supportsHlg10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                }
                val entry = EncoderCapability(
                    codecName = info.name,
                    supportsMain10 = supportsMain10 || supportsHlg10,
                    supportsHlg10 = supportsHlg10,
                )
                val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !info.name.contains("OMX.google", ignoreCase = true)
                }

                if (isHardware && entry.supportsMain10) {
                    return entry
                }
                if (fallback == null || (entry.supportsMain10 && !fallback.supportsMain10)) {
                    fallback = entry
                }
            }
            return fallback
        }

        /**
         * Full one-tap offline export coordinator wired across Steps 2 -> 3 -> 4 -> 5.
         * Must be invoked on a dedicated background dispatcher (creates its own EGL context).
         */
        suspend fun exportMcrawToHevc(
            context: Context,
            request: ExportRequest,
            onProgress: (ExportProgress) -> Unit,
        ): ExportSummary {
            val startTimeNs = System.nanoTime()
            val resolver = context.contentResolver

            onProgress(ExportProgress(phase = ExportPhase.OPENING))
            com.example.nativebridge.NativeEngineLoader.ensureLoaded(context.applicationContext)

            McrawNativeReader().use { reader ->
                val container = reader.open(resolver, request.inputUri, context.cacheDir)
                val frameTimestamps = reader.getFrameTimestampsNs()
                val totalFrames = container.frameCount
                require(totalFrames > 0) { "No video frames found in .mcraw container" }

                val baseTsNs = frameTimestamps.firstOrNull() ?: 0L
                val fps = if (container.nominalFps > 1f) container.nominalFps else 24f

                onProgress(
                    ExportProgress(
                        phase = ExportPhase.LOADING_GYRO,
                        totalFrames = totalFrames,
                    )
                )

                GyroflowNativeEngine().use { gyroEngine ->
                    val gyroBackend = gyroEngine.backendName
                    val hasEmbeddedV6Gyro = container.gyroSampleCount > 0
                    val externalGcsv = request.externalGyroData
                    val useStabilization = request.stabilizationEnabled && (hasEmbeddedV6Gyro || externalGcsv != null)

                    if (useStabilization) {
                        if (!gyroEngine.isGyroflowCoreLinked) {
                            throw com.example.nativebridge.GyroflowException(
                                com.example.nativebridge.GyroflowStatus.ENGINE_UNAVAILABLE,
                                "Gyroflow Core (libgyroflow_core.so) is not bundled in this build. Turn off stabilization or use the GitHub Actions APK.",
                            )
                        }
                        val manualSyncOffsetNs = (request.syncOffsetMs.toDouble() * 1_000_000.0).toLong()
                        if (hasEmbeddedV6Gyro) {
                            // MotionCam v6 embedded gyro workflow powered by Gyroflow core
                            val gyroSamples = reader.loadGyroSamples(container.gyroSampleCount)
                            val accelSamples = if (container.accelSampleCount > 0) {
                                reader.loadAccelSamples(container.accelSampleCount)
                            } else {
                                emptyList()
                            }
                            gyroEngine.configure(
                                width = container.width,
                                height = container.height,
                                fps = fps.toDouble(),
                                frameCount = totalFrames,
                                readoutTimeMs = request.readoutTimeMs.toDouble(),
                                smoothness = request.smoothness.toDouble(),
                                maxZoomPercent = request.maxZoomPercent.toDouble(),
                                lowPassHz = request.lowPassHz.toDouble(),
                                horizonLockAmount = request.horizonLockAmount.toDouble(),
                                rowBands = RawGlPipeline.MAX_ROW_BANDS,
                            )
                            request.lensCalibration?.let { gyroEngine.setLensCalibration(it) }
                            gyroEngine.loadImuSamples(
                                gyroSamples = gyroSamples,
                                accelSamples = accelSamples,
                                syncOffsetNs = manualSyncOffsetNs,
                                imuOrientation = request.imuOrientation,
                            )
                        } else if (externalGcsv != null) {
                            // External .gcsv + lens profile .json from folder
                            val profile = request.deviceProfile ?: DeviceProfile.DEFAULT
                            val readoutMs = if (!profile.isDefault) {
                                profile.frameReadoutTimeMs
                            } else {
                                externalGcsv.frameReadoutTimeMs ?: profile.frameReadoutTimeMs
                            }
                            val lens = request.lensCalibration
                                ?: profile.toLensCalibration(container.width, container.height)

                            val (alignedGyro, autoSyncOffsetNs) = GcsvParser.alignAndAutoSync(
                                gcsv = externalGcsv,
                                frameTimestampsNs = frameTimestamps,
                                nominalFps = fps,
                            )
                            val alignedAccel = GcsvParser.alignAccelToGyroEpoch(
                                gcsv = externalGcsv,
                                videoStartNs = baseTsNs,
                            )

                            gyroEngine.configure(
                                width = container.width,
                                height = container.height,
                                fps = fps.toDouble(),
                                frameCount = totalFrames,
                                readoutTimeMs = readoutMs,
                                smoothness = request.smoothness.toDouble(),
                                maxZoomPercent = request.maxZoomPercent.toDouble(),
                                lowPassHz = request.lowPassHz.toDouble(),
                                horizonLockAmount = request.horizonLockAmount.toDouble(),
                                rowBands = RawGlPipeline.MAX_ROW_BANDS,
                            )
                            gyroEngine.setLensCalibration(lens)
                            gyroEngine.loadImuSamples(
                                gyroSamples = alignedGyro,
                                accelSamples = alignedAccel,
                                syncOffsetNs = autoSyncOffsetNs + manualSyncOffsetNs,
                                imuOrientation = request.imuOrientation,
                            )
                        }
                    }

                    val audioPayload = if (container.audioChunkCount > 0) {
                        reader.loadAudioPayload(container)
                    } else {
                        null
                    }
                    val hasAudio = audioPayload != null &&
                        audioPayload.interleavedPcm.isNotEmpty() &&
                        audioPayload.channels in 1..2 &&
                        audioPayload.sampleRateHz > 0

                    onProgress(
                        ExportProgress(
                            phase = ExportPhase.INIT_ENCODER,
                            totalFrames = totalFrames,
                            gyroBackend = gyroBackend,
                        )
                    )

                    val outPfd = resolver.openFileDescriptor(request.outputUri, "rw")
                        ?: throw IllegalStateException("Unable to open output MP4 destination URI")
                    val tempFallbackFile = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                        File.createTempFile("rawcine_export_", ".mp4", context.cacheDir)
                    } else {
                        null
                    }

                    val bitrate = request.bitrateBpsOverride
                        ?: recommendBitrateBps(container.width, container.height, fps)

                    outPfd.use { pfd ->
                        if (tempFallbackFile == null) {
                            runCatching { android.system.Os.ftruncate(pfd.fileDescriptor, 0L) }
                        }
                        HevcVideoEncoder(
                            width = container.width,
                            height = container.height,
                            fps = fps,
                            logCurve = request.logCurve,
                            bitrateBps = bitrate,
                            outputFd = if (tempFallbackFile == null) pfd.fileDescriptor else null,
                            outputFile = tempFallbackFile,
                            audioSampleRateHz = if (hasAudio) audioPayload!!.sampleRateHz else 0,
                            audioChannels = if (hasAudio) audioPayload!!.channels else 0,
                        ).use { encoder ->
                            encoder.start()
                            if (hasAudio && audioPayload != null) {
                                encoder.prepareAudioStream(audioPayload, baseTsNs)
                            }
                            val alignedW = container.width and 1.inv()
                            val alignedH = container.height and 1.inv()

                            val renderSettings = RenderSettings(
                                targetGamut = request.targetGamut,
                                logCurve = request.logCurve,
                                highlightRecoveryEnabled = request.highlightRecoveryEnabled,
                                highlightRecoveryStrength = request.highlightRecoveryStrength,
                                denoiseEnabled = request.denoiseEnabled,
                                lumaDenoiseEnabled = request.lumaDenoiseEnabled,
                                lumaDenoiseStrength = request.lumaDenoiseStrength,
                                chromaDenoiseEnabled = request.chromaDenoiseEnabled,
                                chromaDenoiseStrength = request.chromaDenoiseStrength,
                                temporalDenoiseEnabled = request.temporalDenoiseEnabled,
                                temporalDenoiseStrength = request.temporalDenoiseStrength,
                                temporalSharpness = request.temporalSharpness,
                                motionCompensationEnabled = request.motionCompensationEnabled,
                                exposureOffsetEv = request.exposureOffsetEv,
                                dcpProfile = request.dcpProfile,
                                cubeLut = request.cubeLut,
                                lutIntensity = request.lutIntensity,
                                previewViewTransform = false,
                            )

                            RawGlPipeline(context).use { glPipeline ->
                                glPipeline.initialize(
                                    width = container.width,
                                    height = container.height,
                                    allocateTemporalHistory = renderSettings.activeTemporalPrevFrames > 0,
                                )

                                // Double-buffered producer-consumer pipeline:
                                // CPU decodes frame N+1 + computes gyro warp while GPU shaders
                                // and the 10-bit HEVC hardware encoder process frame N.
                                data class DecodedPacket(
                                    val index: Int,
                                    val buffer: ByteBuffer,
                                    val info: McrawFrameInfo,
                                    val warpData: com.example.nativebridge.FrameWarpData?,
                                )

                                val freeBuffers = Channel<ByteBuffer>(capacity = 2)
                                freeBuffers.trySend(reader.allocateReusableFrameBuffer())
                                freeBuffers.trySend(reader.allocateReusableFrameBuffer())
                                val readyFrames = Channel<DecodedPacket>(capacity = 2)

                                val encodeStartNs = System.nanoTime()
                                coroutineScope {
                                    val producerJob = launch(Dispatchers.IO) {
                                        try {
                                            for (frameIdx in 0 until totalFrames) {
                                                ensureActive()
                                                val buf = freeBuffers.receive()
                                                val frameInfo = reader.decodeFrameInto(frameIdx, buf)
                                                val warpData = if (useStabilization) {
                                                    gyroEngine.computeFrameWarp(frameIdx, frameInfo.timestampNs)
                                                } else {
                                                    null
                                                }
                                                readyFrames.send(DecodedPacket(frameIdx, buf, frameInfo, warpData))
                                            }
                                            readyFrames.close()
                                        } catch (t: Throwable) {
                                            readyFrames.close(t)
                                            throw t
                                        }
                                    }

                                    try {
                                        for (packet in readyFrames) {
                                            currentCoroutineContext().ensureActive()

                                            glPipeline.renderFrame(
                                                rawBayerBuffer = packet.buffer,
                                                containerInfo = container,
                                                frameInfo = packet.info,
                                                warpData = packet.warpData,
                                                settings = renderSettings,
                                                outputWidth = alignedW,
                                                outputHeight = alignedH,
                                            )

                                            val relPtsNs = max(0L, packet.info.timestampNs - baseTsNs)
                                            encoder.submitRenderedFrame(relPtsNs)
                                            freeBuffers.send(packet.buffer)

                                            val done = packet.index + 1
                                            val encodeElapsed = max(0.001f, (System.nanoTime() - encodeStartNs) / 1e9f)
                                            onProgress(
                                                ExportProgress(
                                                    phase = ExportPhase.ENCODING,
                                                    currentFrame = done,
                                                    totalFrames = totalFrames,
                                                    elapsedSeconds = (System.nanoTime() - startTimeNs) / 1e9f,
                                                    processingFps = done / encodeElapsed,
                                                    is10BitActive = encoder.is10BitMain10,
                                                    gyroBackend = gyroBackend,
                                                    encoderName = encoder.encoderName,
                                                )
                                            )
                                        }
                                        producerJob.join()
                                    } catch (t: Throwable) {
                                        producerJob.cancel()
                                        throw t
                                    } finally {
                                        freeBuffers.close()
                                    }
                                }
                            }

                            if (hasAudio && audioPayload != null) {
                                currentCoroutineContext().ensureActive()
                                onProgress(
                                    ExportProgress(
                                        phase = ExportPhase.MUXING_AUDIO,
                                        currentFrame = totalFrames,
                                        totalFrames = totalFrames,
                                        elapsedSeconds = (System.nanoTime() - startTimeNs) / 1e9f,
                                        is10BitActive = encoder.is10BitMain10,
                                        gyroBackend = gyroBackend,
                                        encoderName = encoder.encoderName,
                                    )
                                )
                                encoder.finishAudioStream()
                            }

                            onProgress(
                                ExportProgress(
                                    phase = ExportPhase.FINALIZING,
                                    currentFrame = totalFrames,
                                    totalFrames = totalFrames,
                                    elapsedSeconds = (System.nanoTime() - startTimeNs) / 1e9f,
                                    is10BitActive = encoder.is10BitMain10,
                                    gyroBackend = gyroBackend,
                                    encoderName = encoder.encoderName,
                                )
                            )
                            encoder.finish()

                            // API 24-25 fallback copy into SAF destination stream
                            if (tempFallbackFile != null) {
                                resolver.openOutputStream(request.outputUri, "w")?.use { dst ->
                                    tempFallbackFile.inputStream().use { src -> src.copyTo(dst) }
                                }
                                tempFallbackFile.delete()
                            }

                            val elapsedSec = (System.nanoTime() - startTimeNs) / 1e9f
                            val durationSec = if (container.durationNs > 0L) {
                                container.durationNs / 1e9f
                            } else {
                                totalFrames / fps
                            }

                            onProgress(
                                ExportProgress(
                                    phase = ExportPhase.COMPLETED,
                                    currentFrame = totalFrames,
                                    totalFrames = totalFrames,
                                    elapsedSeconds = elapsedSec,
                                    is10BitActive = encoder.is10BitMain10,
                                    gyroBackend = gyroBackend,
                                    encoderName = encoder.encoderName,
                                )
                            )

                            return ExportSummary(
                                outputUri = request.outputUri,
                                frameCount = totalFrames,
                                width = alignedW,
                                height = alignedH,
                                fps = fps,
                                durationSec = durationSec,
                                is10BitMain10 = encoder.is10BitMain10,
                                hasAudioTrack = hasAudio,
                                gyroBackend = gyroBackend,
                                encoderName = encoder.encoderName,
                                elapsedSec = elapsedSec,
                            )
                        }
                    }
                }
            }
        }
    }
}
