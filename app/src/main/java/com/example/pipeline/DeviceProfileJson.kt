package com.example.pipeline

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.example.nativebridge.LensCalibration
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.tan

/**
 * Simple rough smartphone lens/readout profile loaded from an optional `.json` file
 * when embedded MotionCam v6 gyro metadata is missing.
 *
 * Schema:
 * ```json
 * {
 *   "device_name": "Vivo T3 5G",
 *   "horizontal_fov_deg": 68.2,
 *   "frame_readout_time_ms": 11.5,
 *   "distortion_coeffs": [0.0, 0.0, 0.0, 0.0]
 * }
 * ```
 */
data class DeviceProfile(
    val deviceName: String = DEFAULT_DEVICE_NAME,
    val horizontalFovDeg: Double = DEFAULT_HORIZONTAL_FOV_DEG,
    val frameReadoutTimeMs: Double = DEFAULT_READOUT_TIME_MS,
    val distortionCoeffs: FloatArray = floatArrayOf(0f, 0f, 0f, 0f),
    val isDefault: Boolean = false,
) {
    /**
     * Automatically calculates camera intrinsics from the video's width and height:
     *   fx = fy = width / (2 * tan(radians(horizontal_fov_deg) / 2))
     *   cx = width / 2
     *   cy = height / 2
     */
    fun toLensCalibration(width: Int, height: Int): LensCalibration {
        val safeFovDeg = horizontalFovDeg.coerceIn(15.0, 170.0)
        val halfRad = (safeFovDeg * (PI / 180.0)) * 0.5
        val focal = (width.toDouble() / (2.0 * tan(halfRad))).toFloat()
        return LensCalibration(
            fx = focal,
            fy = focal,
            cx = width * 0.5f,
            cy = height * 0.5f,
            k1 = distortionCoeffs.getOrElse(0) { 0f },
            k2 = distortionCoeffs.getOrElse(1) { 0f },
            k3 = distortionCoeffs.getOrElse(2) { 0f },
            k4 = distortionCoeffs.getOrElse(3) { 0f },
        )
    }

    fun toJsonString(): String = JSONObject().apply {
        put("device_name", deviceName)
        put("horizontal_fov_deg", horizontalFovDeg)
        put("frame_readout_time_ms", frameReadoutTimeMs)
        put(
            "distortion_coeffs",
            JSONArray().apply {
                for (i in 0 until 4) {
                    put(distortionCoeffs.getOrElse(i) { 0f }.toDouble())
                }
            },
        )
    }.toString()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceProfile) return false
        return deviceName == other.deviceName &&
            horizontalFovDeg == other.horizontalFovDeg &&
            frameReadoutTimeMs == other.frameReadoutTimeMs &&
            distortionCoeffs.contentEquals(other.distortionCoeffs) &&
            isDefault == other.isDefault
    }

    override fun hashCode(): Int {
        var result = deviceName.hashCode()
        result = 31 * result + horizontalFovDeg.hashCode()
        result = 31 * result + frameReadoutTimeMs.hashCode()
        result = 31 * result + distortionCoeffs.contentHashCode()
        result = 31 * result + isDefault.hashCode()
        return result
    }

    companion object {
        const val DEFAULT_DEVICE_NAME = "Default Smartphone"
        const val DEFAULT_HORIZONTAL_FOV_DEG = 68.0
        const val DEFAULT_READOUT_TIME_MS = 12.0

        val DEFAULT = DeviceProfile(
            deviceName = DEFAULT_DEVICE_NAME,
            horizontalFovDeg = DEFAULT_HORIZONTAL_FOV_DEG,
            frameReadoutTimeMs = DEFAULT_READOUT_TIME_MS,
            distortionCoeffs = floatArrayOf(0f, 0f, 0f, 0f),
            isDefault = true,
        )
    }
}

object DeviceProfileStore {

    private const val PREFS_NAME = "rawcine_device_profile"
    private const val KEY_SAVED_PROFILE_JSON = "last_device_profile_json"

    fun parse(contentResolver: ContentResolver, uri: Uri): DeviceProfile {
        val displayName = queryDisplayName(contentResolver, uri) ?: "device.json"
        val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalArgumentException("Unable to read device profile: $displayName")
        return parseJsonString(raw, fallbackName = displayName.substringBeforeLast('.'))
    }

    fun parseJsonString(jsonText: String, fallbackName: String = DeviceProfile.DEFAULT_DEVICE_NAME): DeviceProfile {
        val obj = JSONObject(jsonText)
        val name = obj.optString("device_name", "").trim().ifEmpty { fallbackName }
        val fov = obj.optDouble("horizontal_fov_deg", DeviceProfile.DEFAULT_HORIZONTAL_FOV_DEG)
            .takeIf { it.isFinite() && it in 15.0..170.0 }
            ?: DeviceProfile.DEFAULT_HORIZONTAL_FOV_DEG
        val readoutMs = obj.optDouble("frame_readout_time_ms", DeviceProfile.DEFAULT_READOUT_TIME_MS)
            .takeIf { it.isFinite() && it >= 0.0 && it <= 100.0 }
            ?: DeviceProfile.DEFAULT_READOUT_TIME_MS

        val distArr = obj.optJSONArray("distortion_coeffs")
        val coeffs = FloatArray(4) { idx ->
            if (distArr != null && idx < distArr.length()) {
                val v = distArr.optDouble(idx, 0.0)
                if (v.isFinite()) v.toFloat() else 0f
            } else {
                0f
            }
        }

        return DeviceProfile(
            deviceName = name,
            horizontalFovDeg = fov,
            frameReadoutTimeMs = readoutMs,
            distortionCoeffs = coeffs,
            isDefault = false,
        )
    }

    fun saveLastProfile(context: Context, profile: DeviceProfile) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVED_PROFILE_JSON, profile.toJsonString())
            .apply()
    }

    fun loadLastProfile(context: Context): DeviceProfile? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVED_PROFILE_JSON, null) ?: return null
        return runCatching { parseJsonString(raw) }.getOrNull()
    }

    fun clearLastProfile(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SAVED_PROFILE_JSON)
            .apply()
    }

    private fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
}
