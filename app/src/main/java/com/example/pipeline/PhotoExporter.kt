package com.example.pipeline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Gainmap
import android.graphics.Matrix
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

enum class PhotoExportFormat(
    val shortLabel: String,
    val label: String,
    val extension: String,
    val mimeType: String,
) {
    JPEG(
        shortLabel = "JPEG",
        label = "JPEG (sRGB 8-bit)",
        extension = "jpg",
        mimeType = "image/jpeg",
    ),
    HDR10(
        shortLabel = "HDR10",
        label = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            "HDR10 (Ultra HDR Gainmap)"
        } else {
            "HDR10 (BT.2020 ST.2084 PQ)"
        },
        extension = "jpg",
        mimeType = "image/jpeg",
    ),
    DNG(
        shortLabel = "DNG",
        label = "DNG (16-bit Linear RAW)",
        extension = "dng",
        mimeType = "image/x-adobe-dng",
    ),
}

data class PhotoExportSummary(
    val format: PhotoExportFormat,
    val width: Int,
    val height: Int,
    val elapsedSec: Float,
    val detail: String,
)

/**
 * Offscreen OpenGL ES 3.2 renderer & exporter for `.dng` RAW still photos.
 * Reuses [RawGlPipeline] shaders directly with zero native `.so` dependency, so DNG
 * preview and JPEG / HDR10 / DNG export work identically in preview builds and release APKs.
 *
 * All functions must be invoked on a dedicated single GL thread.
 */
object PhotoExporter {
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    private const val MAX_PREVIEW_LONG_EDGE = 1280
    private const val MAX_EXPORT_LONG_EDGE = 4096 // Balanced memory/quality cap on mobile GPUs
    private const val HDR_GAINMAP_MAX_RATIO = 4.0f // +2.0 EV HDR highlight headroom (~812 nits over 203-nit SDR white)

    private val DUMMY_BAYER_BUF: ByteBuffer =
        ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN)

    fun renderPreviewBitmap(
        context: Context,
        dng: DngImage,
        baseSettings: RenderSettings,
        useDisplaySrgb: Boolean,
        maxLongEdge: Int = MAX_PREVIEW_LONG_EDGE,
    ): Bitmap {
        val (outW, outH) = computeScaledSize(dng.width, dng.height, maxLongEdge)
        OffscreenEglPbuffer(outW, outH).use { egl ->
            egl.makeCurrent()
            val maxTex = RawGlPipeline.queryMaxTextureSize()
            val safeDng = DngParser.downsampleForMaxSize(dng, maxTex)
            val effectiveSettings = if (useDisplaySrgb) {
                baseSettings.copy(
                    photoAdjustEnabled = true,
                    photoOutputMode = PhotoOutputMode.SDR_SRGB,
                    workingToOutputGamutColMajor = ColorScience.buildGamutToSrgbColMajor(baseSettings.targetGamut),
                    previewViewTransform = false,
                )
            } else {
                baseSettings.copy(
                    photoAdjustEnabled = true,
                    photoOutputMode = PhotoOutputMode.VIDEO,
                    previewViewTransform = false,
                )
            }

            RawGlPipeline(context).use { pipeline ->
                pipeline.initialize(
                    width = safeDng.width,
                    height = safeDng.height,
                    allocateTemporalHistory = false,
                )
                pipeline.renderFrame(
                    rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                    containerInfo = safeDng.containerInfo,
                    frameInfo = safeDng.frameInfo,
                    warpData = null,
                    settings = effectiveSettings,
                    outputWidth = outW,
                    outputHeight = outH,
                    linearRgb16Buffer = safeDng.linearRgb16,
                )
                GLES30.glFinish()
                val rawBmp = readRgbaToBitmapFlipped(outW, outH)
                return applyExifOrientation(rawBmp, safeDng.metadata.orientation)
            }
        }
    }

    fun exportPhoto(
        context: Context,
        dng: DngImage,
        outputUri: Uri,
        format: PhotoExportFormat,
        baseSettings: RenderSettings,
        jpegQuality: Int,
        sourceDisplayName: String,
    ): PhotoExportSummary {
        val startMs = System.currentTimeMillis()
        val (targetW, targetH) = computeScaledSize(dng.width, dng.height, MAX_EXPORT_LONG_EDGE)

        val summaryDetail: String
        val finalW: Int
        val finalH: Int

        OffscreenEglPbuffer(targetW, targetH).use { egl ->
            egl.makeCurrent()
            val maxTex = RawGlPipeline.queryMaxTextureSize()
            val safeDng = DngParser.downsampleForMaxSize(dng, maxTex)
            val (outW, outH) = computeScaledSize(safeDng.width, safeDng.height, MAX_EXPORT_LONG_EDGE.coerceAtMost(maxTex))

            RawGlPipeline(context).use { pipeline ->
                pipeline.initialize(
                    width = safeDng.width,
                    height = safeDng.height,
                    allocateTemporalHistory = false,
                )

                when (format) {
                    PhotoExportFormat.JPEG -> {
                        val settings = baseSettings.copy(
                            photoAdjustEnabled = true,
                            photoOutputMode = PhotoOutputMode.SDR_SRGB,
                            workingToOutputGamutColMajor = ColorScience.buildGamutToSrgbColMajor(baseSettings.targetGamut),
                            previewViewTransform = false,
                            bokehShowDepth = false,
                        )
                        pipeline.renderFrame(
                            rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                            containerInfo = safeDng.containerInfo,
                            frameInfo = safeDng.frameInfo,
                            warpData = null,
                            settings = settings,
                            outputWidth = outW,
                            outputHeight = outH,
                            linearRgb16Buffer = safeDng.linearRgb16,
                        )
                        GLES30.glFinish()
                        val bmp = applyExifOrientation(readRgbaToBitmapFlipped(outW, outH), safeDng.metadata.orientation)
                        finalW = bmp.width
                        finalH = bmp.height
                        try {
                            val q = jpegQuality.coerceIn(70, 100)
                            context.contentResolver.openOutputStream(outputUri, "wt")?.use { out ->
                                check(bmp.compress(Bitmap.CompressFormat.JPEG, q, out)) {
                                    "JPEG compression failed"
                                }
                            } ?: error("Cannot open output stream for JPEG export")
                            summaryDetail = "sRGB · Quality $q%"
                        } finally {
                            bmp.recycle()
                        }
                    }

                    PhotoExportFormat.HDR10 -> {
                        val q = jpegQuality.coerceIn(85, 100)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            // Pass A: SDR sRGB base image
                            val sdrSettings = baseSettings.copy(
                                photoAdjustEnabled = true,
                                photoOutputMode = PhotoOutputMode.SDR_SRGB,
                                workingToOutputGamutColMajor = ColorScience.buildGamutToSrgbColMajor(baseSettings.targetGamut),
                                previewViewTransform = false,
                                bokehShowDepth = false,
                            )
                            pipeline.renderFrame(
                                rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                                containerInfo = safeDng.containerInfo,
                                frameInfo = safeDng.frameInfo,
                                warpData = null,
                                settings = sdrSettings,
                                outputWidth = outW,
                                outputHeight = outH,
                                linearRgb16Buffer = safeDng.linearRgb16,
                            )
                            GLES30.glFinish()
                            val sdrBmp = applyExifOrientation(readRgbaToBitmapFlipped(outW, outH), safeDng.metadata.orientation)

                            // Pass B: Linear HDR Gainmap ratio (BT.2020 headroom relative to SDR base)
                            val gainSettings = baseSettings.copy(
                                photoAdjustEnabled = true,
                                photoOutputMode = PhotoOutputMode.HDR_GAINMAP_RATIO,
                                workingToOutputGamutColMajor = ColorScience.buildGamutToSrgbColMajor(baseSettings.targetGamut),
                                linearMaxValue = HDR_GAINMAP_MAX_RATIO,
                                previewViewTransform = false,
                                bokehShowDepth = false,
                            )
                            pipeline.renderFrame(
                                rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                                containerInfo = safeDng.containerInfo,
                                frameInfo = safeDng.frameInfo,
                                warpData = null,
                                settings = gainSettings,
                                outputWidth = outW,
                                outputHeight = outH,
                                linearRgb16Buffer = safeDng.linearRgb16,
                            )
                            GLES30.glFinish()
                            val gainBmp = applyExifOrientation(readRgbaToBitmapFlipped(outW, outH), safeDng.metadata.orientation)

                            finalW = sdrBmp.width
                            finalH = sdrBmp.height
                            try {
                                val gainmap = Gainmap(gainBmp).apply {
                                    setRatioMin(1f, 1f, 1f)
                                    setRatioMax(HDR_GAINMAP_MAX_RATIO, HDR_GAINMAP_MAX_RATIO, HDR_GAINMAP_MAX_RATIO)
                                    setGamma(1f, 1f, 1f)
                                    setEpsilonSdr(0.0f, 0.0f, 0.0f)
                                    setEpsilonHdr(0.0f, 0.0f, 0.0f)
                                    minDisplayRatioForHdrTransition = 1.0f
                                    displayRatioForFullHdr = HDR_GAINMAP_MAX_RATIO
                                }
                                sdrBmp.gainmap = gainmap
                                context.contentResolver.openOutputStream(outputUri, "wt")?.use { out ->
                                    check(sdrBmp.compress(Bitmap.CompressFormat.JPEG, q, out)) {
                                        "Ultra HDR JPEG compression failed"
                                    }
                                } ?: error("Cannot open output stream for HDR10 export")
                                summaryDetail = "Ultra HDR Gainmap (+2.0 EV) · Q$q%"
                            } finally {
                                gainBmp.recycle()
                                sdrBmp.recycle()
                            }
                        } else {
                            // API 24–33: Real BT.2020 SMPTE ST 2084 PQ OETF export (203-nit diffuse white)
                            val pqSettings = baseSettings.copy(
                                photoAdjustEnabled = true,
                                photoOutputMode = PhotoOutputMode.HDR10_PQ,
                                workingToOutputGamutColMajor = ColorScience.buildGamutToRec2020ColMajor(baseSettings.targetGamut),
                                previewViewTransform = false,
                                bokehShowDepth = false,
                            )
                            pipeline.renderFrame(
                                rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                                containerInfo = safeDng.containerInfo,
                                frameInfo = safeDng.frameInfo,
                                warpData = null,
                                settings = pqSettings,
                                outputWidth = outW,
                                outputHeight = outH,
                                linearRgb16Buffer = safeDng.linearRgb16,
                            )
                            GLES30.glFinish()
                            val pqBmp = applyExifOrientation(readRgbaToBitmapFlipped(outW, outH), safeDng.metadata.orientation)
                            finalW = pqBmp.width
                            finalH = pqBmp.height
                            try {
                                context.contentResolver.openOutputStream(outputUri, "wt")?.use { out ->
                                    check(pqBmp.compress(Bitmap.CompressFormat.JPEG, q, out)) {
                                        "HDR10 PQ JPEG compression failed"
                                    }
                                } ?: error("Cannot open output stream for HDR10 export")
                                summaryDetail = "BT.2020 ST.2084 PQ · Q$q%"
                            } finally {
                                pqBmp.recycle()
                            }
                        }
                    }

                    PhotoExportFormat.DNG -> {
                        // Exact 16-bit linear Wide Gamut readback via two guaranteed-universal 8-bit passes
                        val hiSettings = baseSettings.copy(
                            photoAdjustEnabled = true,
                            photoOutputMode = PhotoOutputMode.LINEAR_HIGH_BYTE,
                            linearMaxValue = 1.0f,
                            previewViewTransform = false,
                            bokehShowDepth = false,
                        )
                        pipeline.renderFrame(
                            rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                            containerInfo = safeDng.containerInfo,
                            frameInfo = safeDng.frameInfo,
                            warpData = null,
                            settings = hiSettings,
                            outputWidth = outW,
                            outputHeight = outH,
                            linearRgb16Buffer = safeDng.linearRgb16,
                        )
                        GLES30.glFinish()
                        val hiBytes = readRgbaFlippedBytes(outW, outH)

                        val loSettings = hiSettings.copy(photoOutputMode = PhotoOutputMode.LINEAR_LOW_BYTE)
                        pipeline.renderFrame(
                            rawBayerBuffer = safeDng.rawBayer16 ?: DUMMY_BAYER_BUF,
                            containerInfo = safeDng.containerInfo,
                            frameInfo = safeDng.frameInfo,
                            warpData = null,
                            settings = loSettings,
                            outputWidth = outW,
                            outputHeight = outH,
                            linearRgb16Buffer = safeDng.linearRgb16,
                        )
                        GLES30.glFinish()
                        val loBytes = readRgbaFlippedBytes(outW, outH)

                        val (orientedW, orientedH, rgb16) = combineAndOrientRgb16(
                            srcW = outW,
                            srcH = outH,
                            hiRgba = hiBytes,
                            loRgba = loBytes,
                            orientation = safeDng.metadata.orientation,
                        )
                        finalW = orientedW
                        finalH = orientedH

                        val make = safeDng.metadata.make.ifBlank { "RawCine" }
                        val model = safeDng.metadata.model.ifBlank {
                            sourceDisplayName.substringBeforeLast('.').ifBlank { "RawCine Linear DNG" }
                        }
                        context.contentResolver.openOutputStream(outputUri, "wt")?.use { out ->
                            DngWriter.writeLinearRawDng(
                                outputStream = out,
                                width = finalW,
                                height = finalH,
                                rgb16 = rgb16,
                                gamut = baseSettings.targetGamut,
                                make = make,
                                model = model,
                            )
                        } ?: error("Cannot open output stream for DNG export")
                        summaryDetail = "16-bit Linear ${baseSettings.targetGamut.shortLabel}"
                    }
                }
            }
        }

        val elapsed = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
        return PhotoExportSummary(
            format = format,
            width = finalW,
            height = finalH,
            elapsedSec = elapsed,
            detail = summaryDetail,
        )
    }

    private fun computeScaledSize(srcW: Int, srcH: Int, maxLongEdge: Int): Pair<Int, Int> {
        val longEdge = max(srcW, srcH).coerceAtLeast(1)
        val scale = if (longEdge > maxLongEdge) {
            maxLongEdge.toFloat() / longEdge.toFloat()
        } else {
            1f
        }
        val w = ((srcW * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        val h = ((srcH * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        return w to h
    }

    private fun readRgbaFlippedBytes(width: Int, height: Int): ByteArray {
        val rowBytes = width * 4
        val buf = ByteBuffer.allocateDirect(rowBytes * height).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)

        val out = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            buf.position((height - 1 - y) * rowBytes)
            buf.get(out, y * rowBytes, rowBytes)
        }
        return out
    }

    private fun readRgbaToBitmapFlipped(width: Int, height: Int): Bitmap {
        val flipped = readRgbaFlippedBytes(width, height)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(ByteBuffer.wrap(flipped))
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            6 -> matrix.setRotate(90f)
            7 -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            8 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) bitmap.recycle()
        return rotated
    }

    private fun combineAndOrientRgb16(
        srcW: Int,
        srcH: Int,
        hiRgba: ByteArray,
        loRgba: ByteArray,
        orientation: Int,
    ): Triple<Int, Int, ShortArray> {
        val swapDims = orientation == 5 || orientation == 6 || orientation == 7 || orientation == 8
        val dstW = if (swapDims) srcH else srcW
        val dstH = if (swapDims) srcW else srcH
        val out = ShortArray(dstW * dstH * 3)

        for (sy in 0 until srcH) {
            for (sx in 0 until srcW) {
                val (dx, dy) = when (orientation) {
                    2 -> (srcW - 1 - sx) to sy
                    3 -> (srcW - 1 - sx) to (srcH - 1 - sy)
                    4 -> sx to (srcH - 1 - sy)
                    5 -> sy to sx
                    6 -> (srcH - 1 - sy) to sx
                    7 -> (srcH - 1 - sy) to (srcW - 1 - sx)
                    8 -> sy to (srcW - 1 - sx)
                    else -> sx to sy
                }
                val sIdx = (sy * srcW + sx) * 4
                val dIdx = (dy * dstW + dx) * 3
                val r = ((hiRgba[sIdx].toInt() and 0xFF) shl 8) or (loRgba[sIdx].toInt() and 0xFF)
                val g = ((hiRgba[sIdx + 1].toInt() and 0xFF) shl 8) or (loRgba[sIdx + 1].toInt() and 0xFF)
                val b = ((hiRgba[sIdx + 2].toInt() and 0xFF) shl 8) or (loRgba[sIdx + 2].toInt() and 0xFF)
                out[dIdx] = r.toShort()
                out[dIdx + 1] = g.toShort()
                out[dIdx + 2] = b.toShort()
            }
        }
        return Triple(dstW, dstH, out)
    }

    private class OffscreenEglPbuffer(width: Int, height: Int) : AutoCloseable {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 default display" }

            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "Unable to initialize EGL14"
            }

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(
                EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) &&
                    numConfigs[0] > 0 && configs[0] != null,
            ) { "Unable to find ES3 Pbuffer EGLConfig for photo render" }

            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                EGL14.EGL_NONE,
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay,
                configs[0],
                EGL14.EGL_NO_CONTEXT,
                contextAttribs,
                0,
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create photo EGLContext" }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, width,
                EGL14.EGL_HEIGHT, height,
                EGL14.EGL_NONE,
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], pbufferAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create photo EGL Pbuffer" }
        }

        fun makeCurrent() {
            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "Photo eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
            }
        }

        override fun close() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        }
    }
}
