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

data class RenderSettings(
    val targetGamut: TargetGamut = TargetGamut.ARRI_WIDE_GAMUT_3,
    val logCurve: LogCurve = LogCurve.ARRI_LOG_C3,
    val highlightRecoveryEnabled: Boolean = true,
    val highlightRecoveryStrength: Float = 0.85f,
    val denoiseEnabled: Boolean = true,
    val denoiseStrength: Float = 0.45f,
    val exposureOffsetEv: Float = 0f,
    val dcpProfile: DcpProfile? = null,
    val cubeLut: CubeLut3D? = null,
    val lutIntensity: Float = 1.0f,
)

/**
 * Two-pass OpenGL ES 3.2 GPU pipeline:
 *   Pass 1 (`raw_pipeline.frag`): lossless GL_R16UI Bayer -> highlight reconstruction ->
 *       Malvar-He-Cutler 5x5 demosaic -> linear Wide Gamut (AWG3 / Rec.2020 / DWG) RGBA16F FBO.
 *   Pass 2 (`stabilize_warp.frag`): rolling-shutter homography + lens distortion + Catmull-Rom
 *       linear resampling -> ISO/NoiseProfile-adaptive YCbCr denoise -> LogC3 / S-Log3 / HLG.
 *
 * Must be created, invoked, and closed on the thread owning the active EGLContext.
 */
class RawGlPipeline(private val context: Context) : Closeable {

    private var rawProgram = 0
    private var warpProgram = 0
    private var emptyVao = 0

    private var rawBayerTexId = 0
    private var linearFboTexId = 0
    private var linearFboId = 0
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
    private var uRawHighlightStrength = -1
    private var uRawCamToTargetGamut = -1
    private var uRawDcpHsvEnabled = -1
    private var uRawDcpHsvTex = -1
    private var uRawDcpHsvDims = -1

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
    private var uWarpDenoiseStrength = -1
    private var uWarpNoiseSigmaLuma = -1
    private var uWarpNoiseSigmaChroma = -1
    private var uWarpLogCurve = -1
    private var uWarpLut3dEnabled = -1
    private var uWarpLut3dTex = -1
    private var uWarpLut3dSize = -1
    private var uWarpLut3dDomainMin = -1
    private var uWarpLut3dDomainMax = -1
    private var uWarpLut3dIntensity = -1

    // Optional 3D texture objects for DCP HSV Look/HueSat table & .cube 3D LUT
    private var dcpHsvTexId = 0
    private var lut3dTexId = 0
    private var dummy3dTexId = 0
    private var uploadedDcpRef: DcpHsvTable? = null
    private var uploadedLutRef: CubeLut3D? = null

    private var identityWarpColMajor = ColorScience.rowMajorMatricesToColMajor(
        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
        count = 1,
    )

    fun initialize(width: Int, height: Int) {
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

        allocateTexturesAndFbo(width, height)
        allocateDummy3dTexture()
    }

    /**
     * Executes both GPU passes and draws the stabilized, denoised, Wide Gamut + Log frame
     * into the currently bound output framebuffer (typically an EGLSurface for 10-bit HEVC).
     */
    fun renderFrame(
        rawBayerBuffer: ByteBuffer,
        containerInfo: McrawContainerInfo,
        frameInfo: McrawFrameInfo,
        warpData: FrameWarpData?,
        settings: RenderSettings,
        outputWidth: Int,
        outputHeight: Int,
    ) {
        check(rawProgram != 0 && warpProgram != 0) { "RawGlPipeline not initialized" }
        if (frameInfo.width != allocatedWidth || frameInfo.height != allocatedHeight) {
            allocateTexturesAndFbo(frameInfo.width, frameInfo.height)
        }

        // Upload 16-bit Bayer sensor plane via double-buffered PBO for non-blocking DMA transfer
        val frameBytes = frameInfo.width * frameInfo.height * 2
        val currentPbo = uploadPboIds[pboIndex]
        pboIndex = (pboIndex + 1) and 1

        rawBayerBuffer.position(0)
        rawBayerBuffer.limit(frameBytes.coerceAtMost(rawBayerBuffer.capacity()))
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

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, rawBayerTexId)
        GLES32.glPixelStorei(GLES32.GL_UNPACK_ALIGNMENT, 2)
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

        // Prefer DCP profile color/forward matrices over container defaults when present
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

        // Upload optional DCP 3D HSV Look/HueSat table once when reference changes
        val activeDcpTable = dcp?.activeHsvTable
        if (activeDcpTable != uploadedDcpRef) {
            uploadDcpHsvTable(activeDcpTable)
            uploadedDcpRef = activeDcpTable
        }

        // Upload optional .cube 3D LUT once when reference changes
        val activeLut = settings.cubeLut
        if (activeLut != uploadedLutRef) {
            uploadCubeLut(activeLut)
            uploadedLutRef = activeLut
        }

        // ----------------- Pass 1: RAW -> Linear Wide Gamut RGBA16F -----------------
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, linearFboId)
        GLES32.glViewport(0, 0, frameInfo.width, frameInfo.height)
        GLES32.glUseProgram(rawProgram)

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
        GLES32.glUniform3fv(uRawAsShotNeutral, 1, frameInfo.asShotNeutral, 0)
        GLES32.glUniform1f(uRawExposureScale, exposureScale)
        GLES32.glUniform1i(uRawHighlightEnabled, if (settings.highlightRecoveryEnabled) 1 else 0)
        GLES32.glUniform1f(uRawHighlightStrength, settings.highlightRecoveryStrength.coerceIn(0f, 1f))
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

        GLES32.glBindVertexArray(emptyVao)
        GLES32.glDrawArrays(GLES32.GL_TRIANGLES, 0, 3)

        // ---- Pass 2: Rolling-Shutter Warp + Lens + Denoise + LogC3/S-Log3/HLG ----
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)
        GLES32.glViewport(0, 0, outputWidth, outputHeight)
        GLES32.glUseProgram(warpProgram)

        GLES32.glActiveTexture(GLES32.GL_TEXTURE0)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearFboTexId)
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

        val noiseSigmas = ColorScience.estimateNoiseSigmas(frameInfo.noiseProfile, frameInfo.iso)
        GLES32.glUniform1i(uWarpDenoiseEnabled, if (settings.denoiseEnabled) 1 else 0)
        GLES32.glUniform1f(uWarpDenoiseStrength, settings.denoiseStrength.coerceIn(0f, 1f))
        GLES32.glUniform1f(uWarpNoiseSigmaLuma, noiseSigmas.lumaSigma)
        GLES32.glUniform1f(uWarpNoiseSigmaChroma, noiseSigmas.chromaSigma)
        GLES32.glUniform1i(uWarpLogCurve, settings.logCurve.shaderId)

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

        GLES32.glDrawArrays(GLES32.GL_TRIANGLES, 0, 3)
        GLES32.glBindVertexArray(0)
        checkGlError("renderFrame")
    }

    override fun close() {
        if (uploadPboIds[0] != 0 || uploadPboIds[1] != 0) {
            GLES32.glDeleteBuffers(2, uploadPboIds, 0)
            uploadPboIds[0] = 0
            uploadPboIds[1] = 0
        }
        if (dcpHsvTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dcpHsvTexId), 0)
            dcpHsvTexId = 0
        }
        if (lut3dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(lut3dTexId), 0)
            lut3dTexId = 0
        }
        if (dummy3dTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(dummy3dTexId), 0)
            dummy3dTexId = 0
        }
        if (linearFboId != 0) {
            GLES32.glDeleteFramebuffers(1, intArrayOf(linearFboId), 0)
            linearFboId = 0
        }
        if (linearFboTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(linearFboTexId), 0)
            linearFboTexId = 0
        }
        if (rawBayerTexId != 0) {
            GLES32.glDeleteTextures(1, intArrayOf(rawBayerTexId), 0)
            rawBayerTexId = 0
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

    private fun allocateTexturesAndFbo(width: Int, height: Int) {
        if (uploadPboIds[0] != 0 || uploadPboIds[1] != 0) {
            GLES32.glDeleteBuffers(2, uploadPboIds, 0)
            uploadPboIds[0] = 0
            uploadPboIds[1] = 0
        }
        if (rawBayerTexId != 0) GLES32.glDeleteTextures(1, intArrayOf(rawBayerTexId), 0)
        if (linearFboTexId != 0) GLES32.glDeleteTextures(1, intArrayOf(linearFboTexId), 0)
        if (linearFboId != 0) GLES32.glDeleteFramebuffers(1, intArrayOf(linearFboId), 0)

        pboSizeBytes = width * height * 2
        GLES32.glGenBuffers(2, uploadPboIds, 0)
        for (id in uploadPboIds) {
            GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, id)
            GLES32.glBufferData(GLES30.GL_PIXEL_UNPACK_BUFFER, pboSizeBytes, null, GLES30.GL_STREAM_DRAW)
        }
        GLES32.glBindBuffer(GLES30.GL_PIXEL_UNPACK_BUFFER, 0)
        pboIndex = 0

        val texIds = IntArray(2)
        GLES32.glGenTextures(2, texIds, 0)
        rawBayerTexId = texIds[0]
        linearFboTexId = texIds[1]

        // Lossless 16-bit integer Bayer texture (must use NEAREST filtering)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, rawBayerTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_NEAREST)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES30.GL_R16UI, width, height)

        // Intermediate linear RGBA16F texture (high-precision scene-referred working buffer)
        GLES32.glBindTexture(GLES32.GL_TEXTURE_2D, linearFboTexId)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MIN_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_MAG_FILTER, GLES32.GL_LINEAR)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_S, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexParameteri(GLES32.GL_TEXTURE_2D, GLES32.GL_TEXTURE_WRAP_T, GLES32.GL_CLAMP_TO_EDGE)
        GLES32.glTexStorage2D(GLES32.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, width, height)

        val fboArr = IntArray(1)
        GLES32.glGenFramebuffers(1, fboArr, 0)
        linearFboId = fboArr[0]
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, linearFboId)
        GLES32.glFramebufferTexture2D(
            GLES32.GL_FRAMEBUFFER,
            GLES32.GL_COLOR_ATTACHMENT0,
            GLES32.GL_TEXTURE_2D,
            linearFboTexId,
            0,
        )
        val status = GLES32.glCheckFramebufferStatus(GLES32.GL_FRAMEBUFFER)
        check(status == GLES32.GL_FRAMEBUFFER_COMPLETE) {
            "RGBA16F intermediate FBO incomplete: 0x${Integer.toHexString(status)}"
        }
        GLES32.glBindFramebuffer(GLES32.GL_FRAMEBUFFER, 0)

        allocatedWidth = width
        allocatedHeight = height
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
        uRawHighlightStrength = GLES32.glGetUniformLocation(rawProgram, "uHighlightRecoveryStrength")
        uRawCamToTargetGamut = GLES32.glGetUniformLocation(rawProgram, "uCamToTargetGamut")
        uRawDcpHsvEnabled = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvEnabled")
        uRawDcpHsvTex = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvTex")
        uRawDcpHsvDims = GLES32.glGetUniformLocation(rawProgram, "uDcpHsvDims")

        uWarpLinearTex = GLES32.glGetUniformLocation(warpProgram, "uLinearFrameTex")
        uWarpImageSize = GLES32.glGetUniformLocation(warpProgram, "uImageSize")
        uWarpRowCount = GLES32.glGetUniformLocation(warpProgram, "uRowCount")
        uWarpRowMatrices = GLES32.glGetUniformLocation(warpProgram, "uRowMatrices")
        uWarpCropScale = GLES32.glGetUniformLocation(warpProgram, "uCropScale")
        uWarpFocalLength = GLES32.glGetUniformLocation(warpProgram, "uFocalLength")
        uWarpPrincipalPoint = GLES32.glGetUniformLocation(warpProgram, "uPrincipalPoint")
        uWarpDistortion = GLES32.glGetUniformLocation(warpProgram, "uDistortion")
        uWarpDenoiseEnabled = GLES32.glGetUniformLocation(warpProgram, "uDenoiseEnabled")
        uWarpDenoiseStrength = GLES32.glGetUniformLocation(warpProgram, "uDenoiseStrength")
        uWarpNoiseSigmaLuma = GLES32.glGetUniformLocation(warpProgram, "uNoiseSigmaLuma")
        uWarpNoiseSigmaChroma = GLES32.glGetUniformLocation(warpProgram, "uNoiseSigmaChroma")
        uWarpLogCurve = GLES32.glGetUniformLocation(warpProgram, "uLogCurve")
        uWarpLut3dEnabled = GLES32.glGetUniformLocation(warpProgram, "uLut3dEnabled")
        uWarpLut3dTex = GLES32.glGetUniformLocation(warpProgram, "uLut3dTex")
        uWarpLut3dSize = GLES32.glGetUniformLocation(warpProgram, "uLut3dSize")
        uWarpLut3dDomainMin = GLES32.glGetUniformLocation(warpProgram, "uLut3dDomainMin")
        uWarpLut3dDomainMax = GLES32.glGetUniformLocation(warpProgram, "uLut3dDomainMax")
        uWarpLut3dIntensity = GLES32.glGetUniformLocation(warpProgram, "uLut3dIntensity")
    }

    private fun allocateDummy3dTexture() {
        val ids = IntArray(1)
        GLES32.glGenTextures(1, ids, 0)
        dummy3dTexId = ids[0]
        val buf = java.nio.ByteBuffer.allocateDirect(4 * 4)
            .order(java.nio.ByteOrder.nativeOrder())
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
        // Hue axis wraps around 360 degrees; sat and val axes clamp cleanly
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

        init {
            System.loadLibrary("rawcine_engine")
        }
    }
}
