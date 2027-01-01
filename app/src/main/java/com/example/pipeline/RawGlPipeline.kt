package com.example.pipeline

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLES32
import androidx.annotation.RawRes
import com.example.R
import com.example.nativebridge.BayerPattern
import com.example.nativebridge.FrameWarpData
import com.example.nativebridge.McrawContainerInfo
import com.example.nativebridge.McrawFrameInfo
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class PhotoOutputMode(val shaderId: Int) {
    VIDEO(0),
    SDR_SRGB(1),
    HDR10_PQ(2),
    LINEAR_HIGH_BYTE(3),
    LINEAR_LOW_BYTE(4),
    HDR_GAINMAP_RATIO(5),
}

data class RenderSettings(
    val targetGamut: TargetGamut = TargetGamut.ARRI_WIDE_GAMUT_3,
    val logCurve: LogCurve = LogCurve.ARRI_LOG_C3,
    val highlightRecoveryEnabled: Boolean = true,
    val denoiseEnabled: Boolean = true,
    val lumaDenoiseEnabled: Boolean = true,
    val lumaDenoiseStrength: Float = 0.40f,
    val chromaDenoiseEnabled: Boolean = true,
    val chromaDenoiseStrength: Float = 0.65f,
    val temporalDenoiseEnabled: Boolean = false,
    val temporalDenoiseStrength: Float = 0.55f,
    /**
     * Controls temporal window size & motion rejection threshold:
     *   0.00..0.24 -> 8 frames (7 prev + current, maximum noise reduction)
     *   0.25..0.49 -> 6 frames (5 prev + current, clean)
     *   0.50..0.74 -> 4 frames (3 prev + current, balanced)
     *   0.75..1.00 -> 2 frames (1 prev + current, sharpest with more noise)
     */
    val temporalSharpness: Float = 0.35f,
    /** Enables coarse-to-fine patch block-matching optical flow for moving subjects & pans. */
    val motionCompensationEnabled: Boolean = true,
    val exposureOffsetEv: Float = 0f,
    val dcpProfile: DcpProfile? = null,
    val cubeLut: CubeLut3D? = null,
    val lutIntensity: Float = 1.0f,
    /** True only during interactive editor preview for display-referred tone curve. Always false on export. */
    val previewViewTransform: Boolean = false,
    // RAW photo develop controls (neutral defaults keep .mcraw video 100% unchanged)
    val wbTempOffset: Float = 0f,
    val wbTintOffset: Float = 0f,
    val photoAdjustEnabled: Boolean = false,
    val photoContrast: Float = 0f,
    val photoHighlights: Float = 0f,
    val photoShadows: Float = 0f,
    val photoSaturation: Float = 0f,
    val photoOutputMode: PhotoOutputMode = PhotoOutputMode.VIDEO,
    /** Optional column-major 3x3 working->output gamut matrix for sRGB JPEG or Rec.2020 HDR10 export. */
    val workingToOutputGamutColMajor: FloatArray? = null,
    /** Linear ceiling for DNG 16-bit readback OR max HDR ratio for Ultra HDR Gainmap. */
    val linearMaxValue: Float = 1.0f,
    // Linear-RAW Optical Bokeh (powered by Depth Anything V2; disabled by default for video)
    val bokehEnabled: Boolean = false,
    val depthMap: DepthMapData? = null,
    val bokehFocusDepth: Float = 0.72f,
    val bokehAperture: Float = 0.65f,
    val bokehHighlightBoost: Float = 0.65f,
    val bokehShowDepth: Boolean = false,
) {
    val activeTemporalPrevFrames: Int
        get() = if (!denoiseEnabled || !temporalDenoiseEnabled || temporalDenoiseStrength <= 0.001f) {
            0
        } else {
            temporalPrevFramesForSharpness(temporalSharpness)
        }

    val activeTemporalTotalFrames: Int
        get() = activeTemporalPrevFrames + 1

    companion object {
        const val MAX_TEMPORAL_PREV_FRAMES = 7
        const val RING_SIZE = MAX_TEMPORAL_PREV_FRAMES + 1

        fun temporalPrevFramesForSharpness(sharpness: Float): Int = when {
            sharpness.coerceIn(0f, 1f) < 0.25f -> 7 // 8-frame window (max clean)
            sharpness.coerceIn(0f, 1f) < 0.50f -> 5 // 6-frame window (clean)
            sharpness.coerceIn(0f, 1f) < 0.75f -> 3 // 4-frame window (balanced)
            else -> 1                               // 2-frame window (sharpest, more noise)
        }
    }
}

/**
 * Two-pass OpenGL ES 3.2 GPU pipeline:
 *   Pass 1 (`raw_pipeline.frag`): lossless GL_R16UI Bayer -> highlight reconstruction ->
 *       Malvar-He-Cutler 5x5 demosaic -> linear Wide Gamut (AWG3 / Rec.2020 / DWG) RGBA16F ring FBO.
 *   Pass 2 (`stabilize_warp.frag`): rolling-shutter homography + lens distortion + Catmull-Rom
 *       linear resampling -> multi-frame Temporal NR (2..8 frames driven by sharpness) ->
 *       independent Luminance & wide Chroma bilateral NR -> LogC3 / S-Log3 / HLG -> optional 3D LUT.
 *
 * Must be created, invoked, and closed on the thread owning the active EGLContext.
 */
class RawGlPipeline(private val context: Context) : Closeable {

    private var rawProgram = 0
    private var warpProgram = 0
    private var emptyVao = 0

    private var rawBayerTexId = 0
    private val linearFboTexIds = IntArray(RenderSettings.RING_SIZE)
    private val linearFboIds = IntArray(RenderSettings.RING_SIZE)
    private var allocatedRingCount = 0
    private var ringWriteIndex = 0
    private var temporalHistoryCount = 0

    private val uploadPboIds = IntArray(2)
    private var pboIndex = 0
    private var pboSizeBytes = 0
    private var allocatedWidth = 0
    private var allocatedHeight = 0

    // Cached uniform locations — Pass 1
    private var uRawTex = -1
    private var uRawImageSize = -1
    private var uRawBayerPattern = -1
    private var uRawBlackLevel = -1
    private var uRawWhiteLevel = -1
    private var uRawAsShotNeutral = -1
    private var uRawExposureScale = -1
    private var uRawHighlightEnabled = -1
    private var uRawCamToTargetGamut = -1
    private var uRawDcpHsvEnabled = -1
    private var uRawDcpHsvTex = -1
    private var uRawDcpHsvDims = -1
    private var uRawIsLinearRgb = -1
    private var uRawLinearRgbTex = -1

    // Cached uniform locations — Pass 2
    private var uWarpLinearTex = -1
    private var uWarpImageSize = -1
    private var uWarpRowCount = -1
    private var uWarpRowMatrices = -1
    private var uWarpCropScale = -1
    private var uWarpFocalLength = -1
    private var uWarpPrincipalPoint = -1
    private var uWarpDistortion = -1
    private var uWarpDenoiseEnabled = -1
    private var uWarpLumaDenoiseStrength = -1
    private var uWarpChromaDenoiseStrength = -1
    private var uWarpNoiseSigmaLuma = -1
    private var uWarpNoiseSigmaChroma = -1
    private var uWarpNoiseShotA = -1
    private var uWarpNoiseReadVarB = -1
    private var uWarpTemporalEnabled = -1
    private var uWarpTemporalPrevCount = -1
    private var uWarpTemporalStrength = -1
    private var uWarpTemporalSharpness = -1
    private var uWarpMotionCompensationEnabled = -1
    private var uWarpPrevFrame0 = -1
    private var uWarpPrevFrame1 = -1
    private var uWarpPrevFrame2 = -1
    private var uWarpPrevFrame3 = -1
    private var uWarpPrevFrame4 = -1
    private var uWarpPrevFrame5 = -1
    private var uWarpPrevFrame6 = -1
    private var uWarpLogCurve = -1
    private var uWarpPreviewViewTransform = -1
    private var uWarpLut3dEnabled = -1
    private var uWarpLut3dTex = -1
    private var uWarpLut3dSize = -1
    private var uWarpLut3dDomainMin = -1
    private var uWarpLut3dDomainMax = -1
    private var uWarpLut3dIntensity = -1
    private var uWarpPhotoAdjustEnabled = -1
    private var uWarpContrast = -1
    private var uWarpHighlights = -1
    private var uWarpShadows = -1
    private var uWarpSaturation = -1
    private var uWarpWorkingToOutputGamut = -1
    private var uWarpPhotoOutputMode = -1
    private var uWarpLinearMaxValue = -1
    private var uWarpBokehEnabled = -1
    private var uWarpDepthTex = -1
    private var uWarpBokehFocusDepth = -1
    private var uWarpBokehAperture = -1
    private var uWarpBokehHighlightBoost = -1
    private var uWarpBokehShowDepth = -1

    // Optional 3D texture objects for DCP HSV Look/HueSat table & .cube 3D LUT + dummy fallbacks
    private var dcpHsvTexId = 0
    private var lut3dTexId = 0
    private var depthTexId = 0
    private var uploadedDepthRef: DepthMapData? = null
    private var dummy3dTexId = 0
    private var dummy2dTexId = 0
    private var linearRgbTexId = 0
    private var linearRgbAllocatedW = 0
    private var linearRgbAllocatedH = 0
    private var dummyUint2dTexId = 0
    private var uploadedDcpRef: DcpHsvTable? = null
    private var uploadedLutRef: CubeLut3D? = null

    private var identityWarpColMajor = ColorScience.rowMajorMatricesToColMajor(
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
        count = 1,
    )

    fun initialize(width: Int, height: Int, allocateTemporalHistory: Boolean = false) {
        require(width > 0 && height > 0) { "Invalid GL pipeline dimensions: ${width}x${height}" }

        val vertSrc = loadRawString(R.raw.fullscreen_quad)
        val rawFragSrc = loadRawString(R.raw.raw_pipeline)
        val warpFragSrc = loadRawString(R.raw.stabilize_warp)

        rawProgram = linkProgram(vertSrc, rawFragSrc)
        warpProgram = linkProgram(vertSrc, warpFragSrc)

        cacheUniformLocations()

        val vaoArr = IntArray(1)
        GLES32.glGenVertexArrays(1, vaoArr, 0)
        emptyVao = vaoArr[0]

        val ringCount = if (allocateTemporalHistory) RenderSettings.RING_SIZE else 1
        allocateTexturesAndFbo(width, height, ringCount)
        allocateDummyTextures()
    }

    fun resetTemporalHistory() {
        ringWriteIndex = 0
        temporalHistoryCount = 0
    }

    /**
     * Executes only Pass 1 (`raw_pipeline.frag`) and stores the linear Wide Gamut frame inside
     * the temporal history ring buffer. Used by live preview to seed previous frames fast
     * before drawing the target frame with Pass 2.
     */
    fun pushTemporalFrameOnly(
        rawBayerBuffer: ByteBuffer,
        containerInfo: McrawContainerInfo,
        frameInfo: McrawFrameInfo,
        settings: RenderSettings,
    ) {
        check(rawProgram != 0) { "RawGlPipeline not initialized" }
        ensureStorageFor(frameInfo.width, frameInfo.height, needTemporalRing = true)
        val currSlot = ringWriteIndex
        runPass1(rawBayerBuffer, containerInfo, frameInfo, settings, linearFboIds[currSlot])
        advanceRing()
    }

    /**
     * Executes both GPU passes and draws the stabilized, denoised, Wide Gamut + Log frame
     * into the currently bound output framebuffer (EGLSurface for HEVC export or offscreen preview).
     */
    fun renderFrame(
        rawBayerBuffer: ByteBuffer,
        containerInfo: McrawContainerInfo,
        frameInfo: McrawFrameInfo,
        warpData: FrameWarpData?,
        settings: RenderSettings,
        outputWidth: Int,
        outputHeight: Int,
        linearRgb16Buffer: ByteBuffer? = null,
    ) {
        check(rawProgram != 0 && warpProgram != 0) { "RawGlPipeline not initialized" }
        val needTemporalRing = settings.activeTemporalPrevFrames > 0
        ensureStorageFor(frameInfo.width, frameInfo.height, needTemporalRing = needTemporalRing)

        val currSlot = ringWriteIndex
        val activeLut = settings.cubeLut
        if (activeLut != uploadedLutRef) {
            uploadCubeLut(activeLut)
            uploadedLutRef = activeLut
        }

        // ----------------- Pass 1: RAW -> Linear Wide Gamut RGBA16F -----------------
        runPass1(
            rawBayerBuffer = rawBayerBuffer,
            containerInfo = containerInfo,
            frameInfo = frameInfo,
            settings = settings,
            targetFboId = linearFboIds[currSlot],
            linearRgb16Buffer = linearRgb16Buffer,
        )

        // ---- Pass 2: Rolling-Shutter Warp + Lens + Temporal + Spatial NR + Log/HDR ----
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
        GLES32.glViewport(0, 0, outputWidth, outputHeight)
        GLES32.glUseProgram(warpProgram)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearFboTexIds[currSlot])
        GLES32.glUniform1i(uWarpLinearTex, 0)
        GLES32.glUniform2i(uWarpImageSize, frameInfo.width, frameInfo.height)

        if (warpData != null && warpData.rowCount > 0) {
            val count = warpData.rowCount.coerceAtMost(MAX_ROW_BANDS)
            val colMajorMatrices = ColorScience.rowMajorMatricesToColMajor(warpData.rowMatrices, count)
            GLES32.glUniform1i(uWarpRowCount, count)
            GLES32.glUniformMatrix3fv(uWarpRowMatrices, count, false, colMajorMatrices, 0)
            GLES32.glUniform1f(uWarpCropScale, warpData.cropScale)
            GLES32.glUniform2f(uWarpFocalLength, warpData.lens.fx, warpData.lens.fy)
            GLES32.glUniform2f(uWarpPrincipalPoint, warpData.lens.cx, warpData.lens.cy)
            GLES32.glUniform4f(
                uWarpDistortion,
                warpData.lens.k1,
                warpData.lens.k2,
                warpData.lens.k3,
                warpData.lens.k4,
            )
        } else {
            GLES32.glUniform1i(uWarpRowCount, 1)
            GLES32.glUniformMatrix3fv(uWarpRowMatrices, 1, false, identityWarpColMajor, 0)
            GLES32.glUniform1f(uWarpCropScale, 1.0f)
            GLES32.glUniform2f(uWarpFocalLength, frameInfo.width.toFloat(), frameInfo.height.toFloat())
            GLES32.glUniform2f(uWarpPrincipalPoint, frameInfo.width * 0.5f, frameInfo.height * 0.5f)
            GLES32.glUniform4f(uWarpDistortion, 0f, 0f, 0f, 0f)
        }

        val exposureScale = ColorScience.pow2Ev(
            frameInfo.baselineExposureEv + settings.exposureOffsetEv
        )
        val noiseSigmas = ColorScience.estimateNoiseSigmas(
            noiseProfile = frameInfo.noiseProfile,
            iso = frameInfo.iso,
            exposureScale = exposureScale,
        )
        val lumaStrength = if (settings.lumaDenoiseEnabled) settings.lumaDenoiseStrength.coerceIn(0f, 1f) else 0f
        val chromaStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength.coerceIn(0f, 1f) else 0f
        val allowedPrev = settings.activeTemporalPrevFrames
        val effectivePrevCount = if (needTemporalRing) {
            minOf(allowedPrev, temporalHistoryCount, allocatedRingCount - 1).coerceAtLeast(0)
        } else {
            0
        }

        GLES32.glUniform1i(uWarpDenoiseEnabled, if (settings.denoiseEnabled) 1 else 0)
        GLES32.glUniform1f(uWarpLumaDenoiseStrength, lumaStrength)
        GLES32.glUniform1f(uWarpChromaDenoiseStrength, chromaStrength)
        GLES32.glUniform1f(uWarpNoiseSigmaLuma, noiseSigmas.lumaSigma)
        GLES32.glUniform1f(uWarpNoiseSigmaChroma, noiseSigmas.chromaSigma)
        GLES32.glUniform1f(uWarpNoiseShotA, noiseSigmas.shotSlopeA)
        GLES32.glUniform1f(uWarpNoiseReadVarB, noiseSigmas.readVarB)

        GLES32.glUniform1i(uWarpTemporalEnabled, if (effectivePrevCount > 0) 1 else 0)
        GLES32.glUniform1i(uWarpTemporalPrevCount, effectivePrevCount)
        GLES32.glUniform1f(uWarpTemporalStrength, settings.temporalDenoiseStrength.coerceIn(0f, 1f))
        GLES32.glUniform1f(uWarpTemporalSharpness, settings.temporalSharpness.coerceIn(0f, 1f))
        GLES32.glUniform1i(
            uWarpMotionCompensationEnabled,
            if (settings.motionCompensationEnabled) 1 else 0,
        )

        // Bind previous linear RGBA16F frames onto units 2..8
        val prevUniforms = intArrayOf(
            uWarpPrevFrame0,
            uWarpPrevFrame1,
            uWarpPrevFrame2,
            uWarpPrevFrame3,
            uWarpPrevFrame4,
            uWarpPrevFrame5,
            uWarpPrevFrame6,
        )
        for (age in 0 until RenderSettings.MAX_TEMPORAL_PREV_FRAMES) {
            val unit = 2 + age
            GLES32.glActiveTexture(GLES32.GL_TEXTURE0 + unit)
            val texId = if (age < effectivePrevCount && allocatedRingCount > 1) {
                val prevSlot = (currSlot - (age + 1) + allocatedRingCount) % allocatedRingCount
                linearFboTexIds[prevSlot]
            } else {
                dummy2dTexId
            }
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, texId)
            GLES32.glUniform1i(prevUniforms[age], unit)
        }

        GLES32.glUniform1i(uWarpLogCurve, settings.logCurve.shaderId)
        GLES32.glUniform1i(uWarpPreviewViewTransform, if (settings.previewViewTransform) 1 else 0)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE1)
        if (activeLut != null && lut3dTexId != 0 && settings.lutIntensity > 0.001f) {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, lut3dTexId)
            GLES32.glUniform1i(uWarpLut3dEnabled, 1)
            GLES32.glUniform1f(uWarpLut3dSize, activeLut.size.toFloat())
            GLES32.glUniform3fv(uWarpLut3dDomainMin, 1, activeLut.domainMin, 0)
            GLES32.glUniform3fv(uWarpLut3dDomainMax, 1, activeLut.domainMax, 0)
            GLES32.glUniform1f(uWarpLut3dIntensity, settings.lutIntensity.coerceIn(0f, 1f))
        } else {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, dummy3dTexId)
            GLES32.glUniform1i(uWarpLut3dEnabled, 0)
            GLES32.glUniform1f(uWarpLut3dSize, 1f)
            GLES32.glUniform3f(uWarpLut3dDomainMin, 0f, 0f, 0f)
            GLES32.glUniform3f(uWarpLut3dDomainMax, 1f, 1f, 1f)
            GLES32.glUniform1f(uWarpLut3dIntensity, 0f)
        }
        GLES32.glUniform1i(uWarpLut3dTex, 1)

        GLES32.glUniform1i(uWarpPhotoAdjustEnabled, if (settings.photoAdjustEnabled) 1 else 0)
        GLES32.glUniform1f(uWarpContrast, settings.photoContrast.coerceIn(-1f, 1f))
        GLES32.glUniform1f(uWarpHighlights, settings.photoHighlights.coerceIn(-1f, 1f))
        GLES32.glUniform1f(uWarpShadows, settings.photoShadows.coerceIn(-1f, 1f))
        GLES32.glUniform1f(uWarpSaturation, settings.photoSaturation.coerceIn(-1f, 1f))
        GLES32.glUniformMatrix3fv(
            uWarpWorkingToOutputGamut,
            1,
            false,
            settings.workingToOutputGamutColMajor ?: identityWarpColMajor,
            0,
        )
        GLES32.glUniform1i(uWarpPhotoOutputMode, settings.photoOutputMode.shaderId)
        GLES32.glUniform1f(uWarpLinearMaxValue, settings.linearMaxValue.coerceAtLeast(0.01f))

        // Bind Depth Anything V2 GL_R16F depth texture onto unit 9
        val activeDepth = if (settings.bokehEnabled) settings.depthMap else null
        if (activeDepth != uploadedDepthRef) {
            uploadDepthTexture(activeDepth)
            uploadedDepthRef = activeDepth
        }
        GLES32.glActiveTexture(GLES32.GL_TEXTURE9)
        if (activeDepth != null && depthTexId != 0) {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, depthTexId)
            GLES32.glUniform1i(uWarpBokehEnabled, 1)
        } else {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, dummy2dTexId)
            GLES32.glUniform1i(uWarpBokehEnabled, 0)
        }
        GLES32.glUniform1i(uWarpDepthTex, 9)
        GLES32.glUniform1f(uWarpBokehFocusDepth, settings.bokehFocusDepth.coerceIn(0f, 1f))
        GLES32.glUniform1f(uWarpBokehAperture, settings.bokehAperture.coerceIn(0f, 1f))
        GLES32.glUniform1f(uWarpBokehHighlightBoost, settings.bokehHighlightBoost.coerceIn(0f, 1f))
        GLES32.glUniform1i(uWarpBokehShowDepth, if (settings.bokehShowDepth) 1 else 0)

        GLES32.glBindVertexArray(emptyVao)
        GLES32.glDrawArrays(GLES32.GL_TRIANGLES, 0, 3)
        GLES32.glBindVertexArray(0)
        checkGlError("renderFrame")

        if (needTemporalRing) {
            advanceRing()
        } else {
            temporalHistoryCount = 0
        }
    }

    private fun runPass1(
        rawBayerBuffer: ByteBuffer,
        containerInfo: McrawContainerInfo,
        frameInfo: McrawFrameInfo,
        settings: RenderSettings,
        targetFboId: Int,
        linearRgb16Buffer: ByteBuffer? = null,
    ) {
        val isLinearRgb = linearRgb16Buffer != null
        if (isLinearRgb) {
            uploadLinearRgbTexture(linearRgb16Buffer!!, frameInfo.width, frameInfo.height)
        } else {
            val frameBytes = frameInfo.width * frameInfo.height * 2
            rawBayerBuffer.position(0)
            rawBayerBuffer.limit(frameBytes.coerceAtMost(rawBayerBuffer.capacity()))
            GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, rawBayerTexId)
            GLES32.glPixelStorei(GLES32.GL_UNPACK_ALIGNMENT, 2)
            if (com.example.nativebridge.NativeEngineLoader.isLoaded) {
                val currentPbo = uploadPboIds[pboIndex]
                pboIndex = (pboIndex + 1) and 1
                GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, currentPbo)
                GLES32.glBufferData(
                    GLES30.GL_PIXEL_UNPACK_BUFFER,
                    pboSizeBytes,
                    null,
                    GLES30.GL_STREAM_DRAW,
                )
                GLES32.glBufferSubData(
                    GLES30.GL_PIXEL_UNPACK_BUFFER,
                    0,
                    rawBayerBuffer.remaining(),
                    rawBayerBuffer,
                )
                nativeTexSubImage2dPbo(
                    GLES32.GL_TEXTURE_2D,
                    0,
                    0,
                    0,
                    frameInfo.width,
                    frameInfo.height,
                    GLES32.GL_RED_INTEGER,
                    GLES32.GL_UNSIGNED_SHORT,
                    0L,
                )
                GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, 0)
            } else {
                // Direct GLES 3.2 upload — works in preview builds without librawcine_engine.so
                GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, 0)
                GLES32.glTexSubImage2D(
                    GLES32.GL_TEXTURE_2D,
                    0,
                    0,
                    0,
                    frameInfo.width,
                    frameInfo.height,
                    GLES32.GL_RED_INTEGER,
                    GLES32.GL_UNSIGNED_SHORT,
                    rawBayerBuffer,
                )
            }
        }

        val dcp = settings.dcpProfile
        val effectiveForward = dcp?.preferredForwardMatrix ?: containerInfo.forwardMatrix2
        val effectiveColor = dcp?.preferredColorMatrix ?: containerInfo.colorMatrix2
        val camToTarget = ColorScience.buildCamToTargetGamutColMajor(
            forwardMatrix2 = effectiveForward,
            colorMatrix2 = effectiveColor,
            gamut = settings.targetGamut,
        )
        val exposureScale = ColorScience.pow2Ev(
            frameInfo.baselineExposureEv + settings.exposureOffsetEv
        )
        val effectiveNeutral = if (settings.wbTempOffset != 0f || settings.wbTintOffset != 0f) {
            ColorScience.applyTempTint(
                baseNeutral = frameInfo.asShotNeutral,
                tempOffset = settings.wbTempOffset,
                tintOffset = settings.wbTintOffset,
            )
        } else {
            frameInfo.asShotNeutral
        }

        val activeDcpTable = dcp?.activeHsvTable
        if (activeDcpTable != uploadedDcpRef) {
            uploadDcpHsvTable(activeDcpTable)
            uploadedDcpRef = activeDcpTable
        }

        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, targetFboId)
        GLES32.glViewport(0, 0, frameInfo.width, frameInfo.height)
        GLES32.glUseProgram(rawProgram)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, rawBayerTexId)
        GLES32.glUniform1i(uRawTex, 0)
        GLES32.glUniform2i(uRawImageSize, frameInfo.width, frameInfo.height)
        val bayerCode = if (containerInfo.bayerPattern == BayerPattern.UNKNOWN) {
            BayerPattern.RGGB.code
        } else {
            containerInfo.bayerPattern.code
        }
        GLES32.glUniform1i(uRawBayerPattern, bayerCode)
        GLES32.glUniform4fv(uRawBlackLevel, 1, frameInfo.blackLevel, 0)
        GLES32.glUniform1f(uRawWhiteLevel, frameInfo.whiteLevel)
        GLES32.glUniform3fv(uRawAsShotNeutral, 1, effectiveNeutral, 0)
        GLES32.glUniform1f(uRawExposureScale, exposureScale)
        GLES32.glUniform1i(uRawHighlightEnabled, if (settings.highlightRecoveryEnabled) 1 else 0)
        GLES32.glUniformMatrix3fv(uRawCamToTargetGamut, 1, false, camToTarget, 0)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE1)
        if (activeDcpTable != null && dcpHsvTexId != 0) {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, dcpHsvTexId)
            GLES32.glUniform1i(uRawDcpHsvEnabled, 1)
            GLES32.glUniform3f(
                uRawDcpHsvDims,
                activeDcpTable.hueDivs.toFloat(),
                activeDcpTable.satDivs.toFloat(),
                activeDcpTable.valDivs.toFloat(),
            )
        } else {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, dummy3dTexId)
            GLES32.glUniform1i(uRawDcpHsvEnabled, 0)
            GLES32.glUniform3f(uRawDcpHsvDims, 1f, 1f, 1f)
        }
        GLES32.glUniform1i(uRawDcpHsvTex, 1)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE2)
        if (isLinearRgb && linearRgbTexId != 0) {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearRgbTexId)
            GLES32.glUniform1i(uRawIsLinearRgb, 1)
        } else {
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, dummyUint2dTexId)
            GLES32.glUniform1i(uRawIsLinearRgb, 0)
        }
        GLES32.glUniform1i(uRawLinearRgbTex, 2)

        GLES32.glBindVertexArray(emptyVao)
        GLES32.glDrawArrays(GLES32.GL_TRIANGLES, 0, 3)
        GLES32.glBindVertexArray(0)
    }

    private fun uploadLinearRgbTexture(buffer: ByteBuffer, width: Int, height: Int) {
        if (linearRgbTexId == 0 || width != linearRgbAllocatedW || height != linearRgbAllocatedH) {
            if (linearRgbTexId != 0) {
                GLES32.glDeleteTextures(1, intArrayOf(linearRgbTexId), 0)
            }
            val arr = IntArray(1)
            GLES32.glGenTextures(1, arr, 0)
            linearRgbTexId = arr[0]
            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearRgbTexId)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_NEAREST)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_NEAREST)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
            GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16UI, width, height)
            linearRgbAllocatedW = width
            linearRgbAllocatedH = height
        }
        buffer.position(0)
        GLES32.glActiveTexture(GLES32.GL_TEXTURE2)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearRgbTexId)
        GLES32.glPixelStorei(GLES32.GL_UNPACK_ALIGNMENT, 2)
        GLES32.glTexSubImage2D(
            GLES32.GL_TEXTURE_2D,
            0,
            0,
            0,
            width,
            height,
            GLES32.GL_RGBA_INTEGER,
            GLES32.GL_UNSIGNED_SHORT,
            buffer,
        )
    }

    private fun advanceRing() {
        if (allocatedRingCount <= 1) {
            ringWriteIndex = 0
            temporalHistoryCount = 0
            return
        }
        ringWriteIndex = (ringWriteIndex + 1) % allocatedRingCount
        temporalHistoryCount = (temporalHistoryCount + 1).coerceAtMost(allocatedRingCount - 1)
    }

    private fun ensureStorageFor(width: Int, height: Int, needTemporalRing: Boolean) {
        val requiredRing = if (needTemporalRing) RenderSettings.RING_SIZE else 1
        if (width != allocatedWidth || height != allocatedHeight || requiredRing > allocatedRingCount) {
            allocateTexturesAndFbo(width, height, requiredRing)
        }
    }

    override fun close() {
        releaseFrameStorage()
        if (dcpHsvTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dcpHsvTexId), 0)
            dcpHsvTexId = 0
        }
        if (lut3dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(lut3dTexId), 0)
            lut3dTexId = 0
        }
        if (depthTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(depthTexId), 0)
            depthTexId = 0
            uploadedDepthRef = null
        }
        if (dummy3dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dummy3dTexId), 0)
            dummy3dTexId = 0
        }
        if (dummy2dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dummy2dTexId), 0)
            dummy2dTexId = 0
        }
        if (dummyUint2dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dummyUint2dTexId), 0)
            dummyUint2dTexId = 0
        }
        if (linearRgbTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(linearRgbTexId), 0)
            linearRgbTexId = 0
            linearRgbAllocatedW = 0
            linearRgbAllocatedH = 0
        }
        if (emptyVao != 0) {
            GLES32.glDeleteVertexArrays(1, intArrayOf(emptyVao), 0)
            emptyVao = 0
        }
        if (rawProgram != 0) {
            GLES32.glDeleteProgram(rawProgram)
            rawProgram = 0
        }
        if (warpProgram != 0) {
            GLES32.glDeleteProgram(warpProgram)
            warpProgram = 0
        }
    }

    private fun releaseFrameStorage() {
        if (uploadPboIds[0] != 0 || uploadPboIds[1] != 0) {
            GLES32.glDeleteBuffers(2, uploadPboIds, 0)
            uploadPboIds[0] = 0
            uploadPboIds[1] = 0
        }
        for (i in 0 until RenderSettings.RING_SIZE) {
            if (linearFboIds[i] != 0) {
                GLES32.glDeleteFramebuffers(1, intArrayOf(linearFboIds[i]), 0)
                linearFboIds[i] = 0
            }
            if (linearFboTexIds[i] != 0) {
                GLES32.glDeleteTextures(1, intArrayOf(linearFboTexIds[i]), 0)
                linearFboTexIds[i] = 0
            }
        }
        if (rawBayerTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(rawBayerTexId), 0)
            rawBayerTexId = 0
        }
        allocatedRingCount = 0
        ringWriteIndex = 0
        temporalHistoryCount = 0
    }

    private fun allocateTexturesAndFbo(width: Int, height: Int, ringCount: Int) {
        releaseFrameStorage()

        pboSizeBytes = width * height * 2
        GLES32.glGenBuffers(2, uploadPboIds, 0)
        for (id in uploadPboIds) {
            GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, id)
            GLES32.glBufferData(GLES30.GL_PIXEL_UNPACK_BUFFER, pboSizeBytes, null, GLES30.GL_STREAM_DRAW)
        }
        GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, 0)
        pboIndex = 0

        val bayerArr = IntArray(1)
        GLES32.glGenTextures(1, bayerArr, 0)
        rawBayerTexId = bayerArr[0]
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, rawBayerTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES30.GL_R16UI, width, height)

        val safeCount = ringCount.coerceIn(1, RenderSettings.RING_SIZE)
        val ringTexIds = IntArray(safeCount)
        val ringFboIds = IntArray(safeCount)
        GLES32.glGenTextures(safeCount, ringTexIds, 0)
        GLES32.glGenFramebuffers(safeCount, ringFboIds, 0)

        for (i in 0 until safeCount) {
            linearFboTexIds[i] = ringTexIds[i]
            linearFboIds[i] = ringFboIds[i]

            GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, ringTexIds[i])
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
            GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
            GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, width, height)

            GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, ringFboIds[i])
            GLES32.glFramebufferTexture2D(
                GLES32.GL_FRAMEBUFFER,
                GLES32.GL_COLOR_ATTACHMENT0,
                GLES32.GL_TEXTURE_2D,
                ringTexIds[i],
                0,
            )
            val status = GLES32.glCheckFramebufferStatus(GLES32.GL_FRAMEBUFFER)
            check(status == GLES32.GL_FRAMEBUFFER_COMPLETE) {
                "RGBA16F intermediate FBO[$i] incomplete: 0x${Integer.toHexString(status)}"
            }
        }
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)

        allocatedRingCount = safeCount
        allocatedWidth = width
        allocatedHeight = height
        ringWriteIndex = 0
        temporalHistoryCount = 0
        checkGlError("allocateTexturesAndFbo")
    }

    private fun cacheUniformLocations() {
        uRawTex = GLES32.glGetUniformLocation(rawProgram, "uRawBayerTex")
        uRawImageSize = GLES32.glGetUniformLocation(rawProgram, "uImageSize")
        uRawBayerPattern = GLES32.glGetUniformLocation(rawProgram, "uBayerPattern")
        uRawBlackLevel = GLES32.glGetUniformLocation(rawProgram, "uBlackLevel")
        uRawWhiteLevel = GLES32.glGetUniformLocation(rawProgram, "uWhiteLevel")
        uRawAsShotNeutral = GLES32.glGetUniformLocation(rawProgram, "uAsShotNeutral")
        uRawExposureScale = GLES32.glGetUniformLocation(rawProgram, "uExposureScale")
        uRawHighlightEnabled = GLES32.glGetUniformLocation(rawProgram, "uHighlightRecoveryEnabled")
        uRawCamToTargetGamut = GLES32.glGetUniformLocation(rawProgram, "uCamToTargetGamut")
        uRawDcpHsvEnabled = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvEnabled")
        uRawDcpHsvTex = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvTex")
        uRawDcpHsvDims = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvDims")
        uRawIsLinearRgb = GLES32.glGetUniformLocation(rawProgram, "uIsLinearRgb")
        uRawLinearRgbTex = GLES32.glGetUniformLocation(rawProgram, "uLinearRgbTex")

        uWarpLinearTex = GLES32.glGetUniformLocation(warpProgram, "uLinearFrameTex")
        uWarpImageSize = GLES32.glGetUniformLocation(warpProgram, "uImageSize")
        uWarpRowCount = GLES32.glGetUniformLocation(warpProgram, "uRowCount")
        uWarpRowMatrices = GLES32.glGetUniformLocation(warpProgram, "uRowMatrices")
        uWarpCropScale = GLES32.glGetUniformLocation(warpProgram, "uCropScale")
        uWarpFocalLength = GLES32.glGetUniformLocation(warpProgram, "uFocalLength")
        uWarpPrincipalPoint = GLES32.glGetUniformLocation(warpProgram, "uPrincipalPoint")
        uWarpDistortion = GLES32.glGetUniformLocation(warpProgram, "uDistortion")
        uWarpDenoiseEnabled = GLES32.glGetUniformLocation(warpProgram, "uDenoiseEnabled")
        uWarpLumaDenoiseStrength = GLES32.glGetUniformLocation(warpProgram, "uLumaDenoiseStrength")
        uWarpChromaDenoiseStrength = GLES32.glGetUniformLocation(warpProgram, "uChromaDenoiseStrength")
        uWarpNoiseSigmaLuma = GLES32.glGetUniformLocation(warpProgram, "uNoiseSigmaLuma")
        uWarpNoiseSigmaChroma = GLES32.glGetUniformLocation(warpProgram, "uNoiseSigmaChroma")
        uWarpNoiseShotA = GLES32.glGetUniformLocation(warpProgram, "uNoiseShotA")
        uWarpNoiseReadVarB = GLES32.glGetUniformLocation(warpProgram, "uNoiseReadVarB")
        uWarpTemporalEnabled = GLES32.glGetUniformLocation(warpProgram, "uTemporalEnabled")
        uWarpTemporalPrevCount = GLES32.glGetUniformLocation(warpProgram, "uTemporalPrevCount")
        uWarpTemporalStrength = GLES32.glGetUniformLocation(warpProgram, "uTemporalStrength")
        uWarpTemporalSharpness = GLES32.glGetUniformLocation(warpProgram, "uTemporalSharpness")
        uWarpMotionCompensationEnabled = GLES32.glGetUniformLocation(warpProgram, "uMotionCompensationEnabled")
        uWarpPrevFrame0 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame0")
        uWarpPrevFrame1 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame1")
        uWarpPrevFrame2 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame2")
        uWarpPrevFrame3 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame3")
        uWarpPrevFrame4 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame4")
        uWarpPrevFrame5 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame5")
        uWarpPrevFrame6 = GLES32.glGetUniformLocation(warpProgram, "uPrevFrame6")
        uWarpLogCurve = GLES32.glGetUniformLocation(warpProgram, "uLogCurve")
        uWarpPreviewViewTransform = GLES32.glGetUniformLocation(warpProgram, "uPreviewViewTransform")
        uWarpLut3dEnabled = GLES32.glGetUniformLocation(warpProgram, "uLut3dEnabled")
        uWarpLut3dTex = GLES32.glGetUniformLocation(warpProgram, "uLut3dTex")
        uWarpLut3dSize = GLES32.glGetUniformLocation(warpProgram, "uLut3dSize")
        uWarpLut3dDomainMin = GLES32.glGetUniformLocation(warpProgram, "uLut3dDomainMin")
        uWarpLut3dDomainMax = GLES32.glGetUniformLocation(warpProgram, "uLut3dDomainMax")
        uWarpLut3dIntensity = GLES32.glGetUniformLocation(warpProgram, "uLut3dIntensity")
        uWarpPhotoAdjustEnabled = GLES32.glGetUniformLocation(warpProgram, "uPhotoAdjustEnabled")
        uWarpContrast = GLES32.glGetUniformLocation(warpProgram, "uContrast")
        uWarpHighlights = GLES32.glGetUniformLocation(warpProgram, "uHighlights")
        uWarpShadows = GLES32.glGetUniformLocation(warpProgram, "uShadows")
        uWarpSaturation = GLES32.glGetUniformLocation(warpProgram, "uSaturation")
        uWarpWorkingToOutputGamut = GLES32.glGetUniformLocation(warpProgram, "uWorkingToOutputGamut")
        uWarpPhotoOutputMode = GLES32.glGetUniformLocation(warpProgram, "uPhotoOutputMode")
        uWarpLinearMaxValue = GLES32.glGetUniformLocation(warpProgram, "uLinearMaxValue")
        uWarpBokehEnabled = GLES32.glGetUniformLocation(warpProgram, "uBokehEnabled")
        uWarpDepthTex = GLES32.glGetUniformLocation(warpProgram, "uDepthTex")
        uWarpBokehFocusDepth = GLES32.glGetUniformLocation(warpProgram, "uBokehFocusDepth")
        uWarpBokehAperture = GLES32.glGetUniformLocation(warpProgram, "uBokehAperture")
        uWarpBokehHighlightBoost = GLES32.glGetUniformLocation(warpProgram, "uBokehHighlightBoost")
        uWarpBokehShowDepth = GLES32.glGetUniformLocation(warpProgram, "uBokehShowDepth")
    }

    private fun allocateDummyTextures() {
        val ids = IntArray(3)
        GLES32.glGenTextures(3, ids, 0)
        dummy3dTexId = ids[0]
        dummy2dTexId = ids[1]
        dummyUint2dTexId = ids[2]

        val buf = ByteBuffer.allocateDirect(4 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buf.put(floatArrayOf(0f, 1f, 1f, 1f)).position(0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, dummy3dTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_R, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage3D(
            GLES32.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            1, 1, 1, 0,
            GLES32.GL_RGBA, GLES32.GL_FLOAT, buf,
        )

        val buf2d = ByteBuffer.allocateDirect(4 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        buf2d.put(floatArrayOf(0f, 0f, 0f, 1f)).position(0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, dummy2dTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            1, 1, 0,
            GLES32.GL_RGBA, GLES32.GL_FLOAT, buf2d,
        )

        val bufUint = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder())
        bufUint.putShort(0).putShort(0).putShort(0).putShort(65535.toShort()).position(0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, dummyUint2dTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16UI,
            1, 1, 0,
            GLES32.GL_RGBA_INTEGER, GLES32.GL_UNSIGNED_SHORT, bufUint,
        )
    }

    private fun uploadDcpHsvTable(table: DcpHsvTable?) {
        if (dcpHsvTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dcpHsvTexId), 0)
            dcpHsvTexId = 0
        }
        if (table == null) return

        val ids = IntArray(1)
        GLES32.glGenTextures(1, ids, 0)
        dcpHsvTexId = ids[0]
        table.rgbaBuffer.position(0)

        GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, dcpHsvTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_REPEAT)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_R, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage3D(
            GLES32.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            table.hueDivs, table.satDivs, table.valDivs, 0,
            GLES32.GL_RGBA, GLES32.GL_FLOAT, table.rgbaBuffer,
        )
        checkGlError("uploadDcpHsvTable")
    }

    private fun uploadCubeLut(lut: CubeLut3D?) {
        if (lut3dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(lut3dTexId), 0)
            lut3dTexId = 0
        }
        if (lut == null) return

        val ids = IntArray(1)
        GLES32.glGenTextures(1, ids, 0)
        lut3dTexId = ids[0]
        lut.rgbaBuffer.position(0)

        GLES32.glBindTexture(GLES32.GL_TEXTURE_3D, lut3dTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_3D, GLES32.GL_TEXTURE_WRAP_R, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexImage3D(
            GLES32.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
            lut.size, lut.size, lut.size, 0,
            GLES32.GL_RGBA, GLES32.GL_FLOAT, lut.rgbaBuffer,
        )
        checkGlError("uploadCubeLut")
    }

    private fun uploadDepthTexture(depth: DepthMapData?) {
        if (depthTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(depthTexId), 0)
            depthTexId = 0
        }
        if (depth == null) return

        val ids = IntArray(1)
        GLES32.glGenTextures(1, ids, 0)
        depthTexId = ids[0]
        depth.sensorDepthBuffer.position(0)

        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, depthTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glPixelStorei(GLES32.GL_UNPACK_ALIGNMENT, 4)
        GLES32.glTexImage2D(
            GLES32.GL_TEXTURE_2D,
            0,
            GLES30.GL_R16F,
            depth.sensorWidth,
            depth.sensorHeight,
            0,
            GLES30.GL_RED,
            GLES32.GL_FLOAT,
            depth.sensorDepthBuffer,
        )
        checkGlError("uploadDepthTexture")
    }

    private fun linkProgram(vertSrc: String, fragSrc: String): Int {
        val vert = compileShader(GLES32.GL_VERTEX_SHADER, vertSrc)
        val frag = compileShader(GLES32.GL_FRAGMENT_SHADER, fragSrc)
        val program = GLES32.glCreateProgram()
        GLES32.glAttachShader(program, vert)
        GLES32.glAttachShader(program, frag)
        GLES32.glLinkProgram(program)

        val linked = IntArray(1)
        GLES32.glGetProgramiv(program, GLES32.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            val log = GLES32.glGetProgramInfoLog(program)
            GLES32.glDeleteProgram(program)
            GLES32.glDeleteShader(vert)
            GLES32.glDeleteShader(frag)
            throw IllegalStateException("GLES 3.2 program link failed:\n$log")
        }
        GLES32.glDeleteShader(vert)
        GLES32.glDeleteShader(frag)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES32.glCreateShader(type)
        GLES32.glShaderSource(shader, source)
        GLES32.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES32.glGetShaderiv(shader, GLES32.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES32.glGetShaderInfoLog(shader)
            GLES32.glDeleteShader(shader)
            throw IllegalStateException("GLES 3.2 shader compile failed (type=$type):\n$log")
        }
        return shader
    }

    private fun loadRawString(@RawRes resId: Int): String =
        context.resources.openRawResource(resId).bufferedReader().use { it.readText() }

    private fun checkGlError(op: String) {
        val err = GLES32.glGetError()
        if (err != GLES32.GL_NO_ERROR) {
            throw IllegalStateException("GLES 3.2 error in $op: 0x${Integer.toHexString(err)}")
        }
    }

    private external fun nativeTexSubImage2dPbo(
        target: Int,
        level: Int,
        xOffset: Int,
        yOffset: Int,
        width: Int,
        height: Int,
        format: Int,
        type: Int,
        byteOffset: Long,
    )

    companion object {
        const val MAX_ROW_BANDS = 32

        fun queryMaxTextureSize(): Int {
            val out = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, out, 0)
            return out[0].takeIf { it >= 2048 } ?: 4096
        }

        init {
            com.example.nativebridge.NativeEngineLoader.ensureLoaded()
        }
    }
}
