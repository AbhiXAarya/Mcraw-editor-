package com.example.encoder

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface
import java.io.Closeable

/**
 * Manages an OpenGL ES 3.2 EGL context bound to a MediaCodec input [Surface].
 * Requests a 10-bit RGBA1010102 recordable EGLConfig first so LogC3 / S-Log3 / HLG
 * frames travel into the HEVC Main10 hardware encoder with zero CPU readback.
 */
class EglCoreSurface(
    encoderInputSurface: Surface,
    prefer10Bit: Boolean = true,
) : Closeable {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    val is10BitConfig: Boolean

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 default display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Unable to initialize EGL14"
        }

        val (selectedConfig, got10Bit) = chooseRecordableConfig(eglDisplay, prefer10Bit)
        is10BitConfig = got10Bit

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
            EGL14.EGL_NONE,
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay,
            selectedConfig,
            EGL14.EGL_NO_CONTEXT,
            contextAttribs,
            0,
        )
        checkEglError("eglCreateContext")
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGL ES 3.x context" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay,
            selectedConfig,
            encoderInputSurface,
            surfaceAttribs,
            0,
        )
        checkEglError("eglCreateWindowSurface")
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create EGL window surface" }

        makeCurrent()
    }

    fun makeCurrent() {
        val ok = EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        check(ok) { "eglMakeCurrent failed: 0x${Integer.toHexString(EGL14.eglGetError())}" }
    }

    /**
     * Stamps the current rendered frame with an exact nanosecond presentation timestamp.
     */
    fun setPresentationTimeNs(ptsNs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
        checkEglError("eglPresentationTimeANDROID")
    }

    fun swapBuffers(): Boolean = EGL14.eglSwapBuffers(eglDisplay, eglSurface)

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

    private fun chooseRecordableConfig(
        display: EGLDisplay,
        prefer10Bit: Boolean,
    ): Pair<EGLConfig, Boolean> {
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)

        if (prefer10Bit) {
            val attribs10Bit = intArrayOf(
                EGL14.EGL_RED_SIZE, 10,
                EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_NONE,
            )
            if (EGL14.eglChooseConfig(display, attribs10Bit, 0, configs, 0, 1, numConfigs, 0) &&
                numConfigs[0] > 0 && configs[0] != null
            ) {
                return configs[0]!! to true
            }
        }

        // Graceful fallback to 8-bit recordable config if GPU/device lacks RGBA1010102
        val attribs8Bit = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        val ok = EGL14.eglChooseConfig(display, attribs8Bit, 0, configs, 0, 1, numConfigs, 0)
        check(ok && numConfigs[0] > 0 && configs[0] != null) {
            "Unable to find a recordable OpenGL ES 3 EGLConfig"
        }
        return configs[0]!! to false
    }

    private fun checkEglError(op: String) {
        val err = EGL14.eglGetError()
        if (err != EGL14.EGL_SUCCESS) {
            throw IllegalStateException("EGL error in $op: 0x${Integer.toHexString(err)}")
        }
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val EGL_OPENGL_ES3_BIT_KHR = 0x0040
    }
}
