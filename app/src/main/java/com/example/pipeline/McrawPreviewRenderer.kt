package com.example.pipeline

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import com.example.nativebridge.McrawNativeReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Offscreen OpenGL ES 3.2 preview renderer executing the exact same [RawGlPipeline]
 * shaders used for 10-bit HEVC export (including DCP, LUT, highlight recovery,
 * independent Luminance/Chroma NR, and multi-frame Temporal NR with sharpness window).
 *
 * All calls must execute on a single dedicated GL thread.
 */
object McrawPreviewRenderer {
    private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    private const val MAX_PREVIEW_LONG_EDGE = 1080

    fun renderFrameBitmap(
        context: Context,
        clipUri: Uri,
        frameIndex: Int,
        settings: RenderSettings,
    ): Bitmap {
        com.example.nativebridge.NativeEngineLoader.ensureLoaded(context.applicationContext)
        McrawNativeReader().use { reader ->
            val container = reader.open(context.contentResolver, clipUri, context.cacheDir)
            require(container.frameCount > 0) { "Clip has no decodable frames" }
            val safeIndex = frameIndex.coerceIn(0, container.frameCount - 1)

            val (outW, outH) = computePreviewSize(container.width, container.height)

            OffscreenEglPbuffer(outW, outH).use { egl ->
                egl.makeCurrent()

                val needTemporal = settings.activeTemporalPrevFrames > 0
                RawGlPipeline(context).use { pipeline ->
                    pipeline.initialize(
                        width = container.width,
                        height = container.height,
                        allocateTemporalHistory = needTemporal,
                    )

                    val frameBuffer = reader.allocateReusableFrameBuffer()
                    val prevNeeded = settings.activeTemporalPrevFrames
                    val startIndex = (safeIndex - prevNeeded).coerceAtLeast(0)

                    // Seed previous frames into the linear RGBA16F ring buffer so preview
                    // matches the exact temporal frame window & sharpness trade-off of export.
                    for (idx in startIndex until safeIndex) {
                        val prevInfo = reader.decodeFrameInto(idx, frameBuffer)
                        pipeline.pushTemporalFrameOnly(
                            rawBayerBuffer = frameBuffer,
                            containerInfo = container,
                            frameInfo = prevInfo,
                            settings = settings,
                        )
                    }

                    val targetInfo = reader.decodeFrameInto(safeIndex, frameBuffer)
                    pipeline.renderFrame(
                        rawBayerBuffer = frameBuffer,
                        containerInfo = container,
                        frameInfo = targetInfo,
                        warpData = null,
                        settings = settings,
                        outputWidth = outW,
                        outputHeight = outH,
                    )
                    GLES30.glFinish()

                    return readPixelsToBitmapFlipped(outW, outH)
                }
            }
        }
    }

    private fun computePreviewSize(srcW: Int, srcH: Int): Pair<Int, Int> {
        val longEdge = max(srcW, srcH).coerceAtLeast(1)
        val scale = if (longEdge > MAX_PREVIEW_LONG_EDGE) {
            MAX_PREVIEW_LONG_EDGE.toFloat() / longEdge.toFloat()
        } else {
            1f
        }
        val w = ((srcW * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        val h = ((srcH * scale).roundToInt().coerceAtLeast(2)) and 1.inv()
        return w to h
    }

    private fun readPixelsToBitmapFlipped(width: Int, height: Int): Bitmap {
        val rowBytes = width * 4
        val buf = ByteBuffer.allocateDirect(rowBytes * height).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)

        val flipped = ByteBuffer.allocateDirect(rowBytes * height).order(ByteOrder.nativeOrder())
        val rowTemp = ByteArray(rowBytes)
        for (y in 0 until height) {
            val srcPos = (height - 1 - y) * rowBytes
            buf.position(srcPos)
            buf.get(rowTemp, 0, rowBytes)
            flipped.put(rowTemp, 0, rowBytes)
        }
        flipped.position(0)

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(flipped)
        }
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
            ) { "Unable to find ES3 Pbuffer EGLConfig for preview" }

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
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create preview EGLContext" }

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, width,
                EGL14.EGL_HEIGHT, height,
                EGL14.EGL_NONE,
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], pbufferAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create preview EGL Pbuffer" }
        }

        fun makeCurrent() {
            check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                "Preview eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}"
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
