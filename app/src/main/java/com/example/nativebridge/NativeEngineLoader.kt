package com.example.nativebridge

import android.content.Context
import android.util.Log

/**
 * Centralized, non-poisoning loader for RawCine's native shared libraries.
 *
 * Calling [System.loadLibrary] directly inside a class `companion object { init }`
 * permanently marks the entire class as erroneous (`NoClassDefFoundError: Failed resolution of ...`)
 * if loading throws `UnsatisfiedLinkError` once. Pre-loading dependencies in reverse link order
 * inside a guarded singleton ensures:
 *  1. Android 7.x/8.x and strict OEM linkers find `libc++_shared.so` and `libgyroflow_core.so`
 *     before resolving `librawcine_engine.so`.
 *  2. `ndk-context` receives the `JavaVM*` and global `Application` `Context` before
 *     `gyroflow-core` instantiates `StabilizationManager::default()`.
 *  3. Preview builds (or devices with ABI/linker issues) surface the real cause cleanly
 *     instead of crashing with `NoClassDefFoundError` on `McrawNativeReader`.
 */
object NativeEngineLoader {
    private const val TAG = "NativeEngineLoader"

    @Volatile
    private var attempted = false

    @Volatile
    private var androidContextInitialized = false

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var isGyroflowLibLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    var gyroflowLoadError: String? = null
        private set

    @Synchronized
    fun ensureLoaded(context: Context? = null): Boolean {
        if (!attempted) {
            attempted = true

            // 1. Pre-load shared C++ runtime (optional if statically linked or already resident).
            try {
                System.loadLibrary("c++_shared")
            } catch (t: Throwable) {
                Log.w(TAG, "Optional preload of libc++_shared.so skipped: ${t.message}")
            }

            // 2. Pre-load upstream Gyroflow Core engine when bundled by GitHub Actions.
            try {
                System.loadLibrary("gyroflow_core")
                isGyroflowLibLoaded = true
            } catch (t: Throwable) {
                isGyroflowLibLoaded = false
                gyroflowLoadError = t.message ?: t::class.java.simpleName
                Log.i(TAG, "libgyroflow_core.so not loaded (expected in preview builds): $gyroflowLoadError")
            }

            // 3. Load RawCine JNI engine.
            try {
                System.loadLibrary("rawcine_engine")
                isLoaded = true
                loadError = null
            } catch (t: Throwable) {
                isLoaded = false
                val detail = buildString {
                    append("Failed to load native engine (librawcine_engine.so): ")
                    append(t.message ?: t::class.java.simpleName)
                    if (!isGyroflowLibLoaded && gyroflowLoadError != null) {
                        append(" | gyroflow_core: ")
                        append(gyroflowLoadError)
                    }
                }
                loadError = detail
                Log.e(TAG, detail, t)
            }
        }

        if (isLoaded && context != null && !androidContextInitialized) {
            try {
                nativeInitAndroid(context.applicationContext)
                androidContextInitialized = true
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize Gyroflow Android context: ${t.message}", t)
            }
        }
        return isLoaded
    }

    fun formatUnavailableMessage(component: String): String =
        loadError ?: "$component native engine is not available in this build. Install the GitHub Actions arm64 APK."

    private external fun nativeInitAndroid(appContext: Context)
}
