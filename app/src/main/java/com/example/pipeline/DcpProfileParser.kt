package com.example.pipeline

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Parsed 3D HSV Look/HueSat table from an Adobe DNG Camera Profile (.dcp).
 * Stored as RGBA float32 (hueShiftNorm, satScale, valScale, 1.0) indexed by
 * [val][hue][sat] mapped to OpenGL 3D texture axes (S=hue, T=sat, R=val).
 */
data class DcpHsvTable(
    val hueDivs: Int,
    val satDivs: Int,
    val valDivs: Int,
    val rgbaBuffer: FloatBuffer,
)

/**
 * Parsed Adobe DNG Camera Profile (.dcp).
 * Overrides the .mcraw container's default camera color/forward matrices and optionally
 * applies the profile's 3D HueSatMap / LookTable in linear working space.
 */
data class DcpProfile(
    val profileName: String,
    val displayName: String,
    val colorMatrix1: FloatArray?,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val illuminant1: Int,
    val illuminant2: Int,
    val hueSatTable: DcpHsvTable?,
    val lookTable: DcpHsvTable?,
) {
    /**
     * Best available camera-to-XYZ / XYZ-to-camera matrices preferring D65/Daylight (21/20).
     */
    val preferredForwardMatrix: FloatArray?
        get() = when {
            forwardMatrix2 != null && isDaylightLike(illuminant2) -> forwardMatrix2
            forwardMatrix1 != null && isDaylightLike(illuminant1) -> forwardMatrix1
            else -> forwardMatrix2 ?: forwardMatrix1
        }

    val preferredColorMatrix: FloatArray?
        get() = when {
            colorMatrix2 != null && isDaylightLike(illuminant2) -> colorMatrix2
            colorMatrix1 != null && isDaylightLike(illuminant1) -> colorMatrix1
            else -> colorMatrix2 ?: colorMatrix1
        }

    /** Prefers ProfileLookTableData (creative look), falling back to HueSatMapData2/1. */
    val activeHsvTable: DcpHsvTable?
        get() = lookTable ?: hueSatTable

    val hasMatrices: Boolean
        get() = preferredForwardMatrix != null || preferredColorMatrix != null

    val hasHsvTable: Boolean
        get() = activeHsvTable != null

    private fun isDaylightLike(illuminant: Int): Boolean =
        illuminant == 21 /* D65 */ || illuminant == 20 /* D55 */ || illuminant == 23 /* D50 */
}

/**
 * Real binary TIFF/IFD parser for Adobe DNG Camera Profiles (.dcp).
 * Supports both little-endian (`II`) and big-endian (`MM`), standard TIFF magic (`0x002A`)
 * and Adobe DCP magic (`0x4352` / "CR").
 */
object DcpProfileParser {

    private const val TAG_COLOR_MATRIX_1 = 0xC621
    private const val TAG_COLOR_MATRIX_2 = 0xC622
    private const val TAG_CALIB_ILLUMINANT_1 = 0xC65A
    private const val TAG_CALIB_ILLUMINANT_2 = 0xC65B
    private const val TAG_PROFILE_NAME = 0xC6F8
    private const val TAG_HUE_SAT_MAP_DIMS = 0xC6FC
    private const val TAG_HUE_SAT_MAP_DATA_1 = 0xC6FD
    private const val TAG_HUE_SAT_MAP_DATA_2 = 0xC6FE
    private const val TAG_FORWARD_MATRIX_1 = 0xC714
    private const val TAG_FORWARD_MATRIX_2 = 0xC715
    private const val TAG_LOOK_TABLE_DIMS = 0xC725
    private const val TAG_LOOK_TABLE_DATA = 0xC726

    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_SRATIONAL = 10
    private const val TYPE_FLOAT = 11

    fun parse(contentResolver: ContentResolver, uri: Uri): DcpProfile {
        val displayName = queryDisplayName(contentResolver, uri) ?: "profile.dcp"
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("Unable to read .dcp file: $displayName")
        return parseBytes(bytes, displayName)
    }

    fun parseBytes(bytes: ByteArray, displayName: String = "profile.dcp"): DcpProfile {
        require(bytes.size >= 8) { "$displayName is too small to be a valid DCP/TIFF file" }

        val byteOrder = when {
            bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Invalid TIFF/DCP byte-order marker in $displayName")
        }

        val buf = ByteBuffer.wrap(bytes).order(byteOrder)
        val magic = buf.getShort(2).toInt() and 0xFFFF
        require(magic == 0x4352 || magic == 0x002A) {
            "Unsupported DCP/TIFF magic 0x${magic.toString(16)} in $displayName"
        }

        val ifdOffset = buf.getInt(4).toLong() and 0xFFFFFFFFL
        require(ifdOffset in 8L..(bytes.size - 2L)) {
            "Invalid IFD offset ($ifdOffset) in $displayName"
        }

        val entryCount = buf.getShort(ifdOffset.toInt()).toInt() and 0xFFFF

        var profileName: String? = null
        var colorMatrix1: FloatArray? = null
        var colorMatrix2: FloatArray? = null
        var forwardMatrix1: FloatArray? = null
        var forwardMatrix2: FloatArray? = null
        var illum1 = 17
        var illum2 = 21
        var hueSatDims: IntArray? = null
        var hueSatData1: FloatArray? = null
        var hueSatData2: FloatArray? = null
        var lookDims: IntArray? = null
        var lookData: FloatArray? = null

        var cursor = ifdOffset.toInt() + 2
        for (i in 0 until entryCount) {
            if (cursor + 12 > bytes.size) break

            val tag = buf.getShort(cursor).toInt() and 0xFFFF
            val type = buf.getShort(cursor + 2).toInt() and 0xFFFF
            val count = (buf.getInt(cursor + 4).toLong() and 0xFFFFFFFFL).toInt()
            val valueFieldOffset = cursor + 8

            when (tag) {
                TAG_PROFILE_NAME -> {
                    if (type == TYPE_ASCII && count > 0) {
                        profileName = readAscii(bytes, buf, count, valueFieldOffset)
                    }
                }
                TAG_CALIB_ILLUMINANT_1 -> {
                    if (type == TYPE_SHORT && count >= 1) {
                        illum1 = buf.getShort(valueFieldOffset).toInt() and 0xFFFF
                    }
                }
                TAG_CALIB_ILLUMINANT_2 -> {
                    if (type == TYPE_SHORT && count >= 1) {
                        illum2 = buf.getShort(valueFieldOffset).toInt() and 0xFFFF
                    }
                }
                TAG_COLOR_MATRIX_1 -> {
                    colorMatrix1 = readMatrix3x3(bytes, buf, type, count, valueFieldOffset)
                }
                TAG_COLOR_MATRIX_2 -> {
                    colorMatrix2 = readMatrix3x3(bytes, buf, type, count, valueFieldOffset)
                }
                TAG_FORWARD_MATRIX_1 -> {
                    forwardMatrix1 = readMatrix3x3(bytes, buf, type, count, valueFieldOffset)
                }
                TAG_FORWARD_MATRIX_2 -> {
                    forwardMatrix2 = readMatrix3x3(bytes, buf, type, count, valueFieldOffset)
                }
                TAG_HUE_SAT_MAP_DIMS -> {
                    hueSatDims = readLongArray(bytes, buf, type, count, valueFieldOffset, expected = 3)
                }
                TAG_HUE_SAT_MAP_DATA_1 -> {
                    if (type == TYPE_FLOAT && count >= 3) {
                        hueSatData1 = readFloatArray(bytes, buf, count, valueFieldOffset)
                    }
                }
                TAG_HUE_SAT_MAP_DATA_2 -> {
                    if (type == TYPE_FLOAT && count >= 3) {
                        hueSatData2 = readFloatArray(bytes, buf, count, valueFieldOffset)
                    }
                }
                TAG_LOOK_TABLE_DIMS -> {
                    lookDims = readLongArray(bytes, buf, type, count, valueFieldOffset, expected = 3)
                }
                TAG_LOOK_TABLE_DATA -> {
                    if (type == TYPE_FLOAT && count >= 3) {
                        lookData = readFloatArray(bytes, buf, count, valueFieldOffset)
                    }
                }
            }
            cursor += 12
        }

        val hueSatTable = buildHsvTable(hueSatDims, hueSatData2 ?: hueSatData1)
        val lookTable = buildHsvTable(lookDims, lookData)

        if (colorMatrix1 == null && colorMatrix2 == null &&
            forwardMatrix1 == null && forwardMatrix2 == null &&
            hueSatTable == null && lookTable == null
        ) {
            throw IllegalArgumentException(
                "No valid DNG color matrices or look tables found in $displayName",
            )
        }

        return DcpProfile(
            profileName = profileName?.ifBlank { null } ?: displayName.substringBeforeLast('.'),
            displayName = displayName,
            colorMatrix1 = colorMatrix1,
            colorMatrix2 = colorMatrix2,
            forwardMatrix1 = forwardMatrix1,
            forwardMatrix2 = forwardMatrix2,
            illuminant1 = illum1,
            illuminant2 = illum2,
            hueSatTable = hueSatTable,
            lookTable = lookTable,
        )
    }

    /**
     * Reorders DNG HueSat/LookTable triples (stored as [hue][sat][val] or [val][hue][sat])
     * into OpenGL 3D texture RGBA order (X=hue, Y=sat, Z=val) normalized to:
     *   R = hueShift / 360.0 (degrees -> wrapped [0..1])
     *   G = satScale
     *   B = valScale
     *   A = 1.0
     */
    private fun buildHsvTable(dims: IntArray?, floats: FloatArray?): DcpHsvTable? {
        if (dims == null || floats == null || dims.size < 3) return null
        val hueDivs = dims[0].coerceAtLeast(1)
        val satDivs = dims[1].coerceAtLeast(1)
        val valDivs = dims[2].coerceAtLeast(1)
        val expectedFloats = hueDivs * satDivs * valDivs * 3
        if (floats.size < expectedFloats) return null

        val rgba = FloatArray(hueDivs * satDivs * valDivs * 4)
        // Per DNG 1.4 spec, HueSatMap & LookTable iterate: for v in valDivs, for h in hueDivs, for s in satDivs
        var src = 0
        for (v in 0 until valDivs) {
            for (h in 0 until hueDivs) {
                for (s in 0 until satDivs) {
                    val dst = ((v * satDivs + s) * hueDivs + h) * 4
                    rgba[dst + 0] = floats[src + 0] / 360.0f // Hue shift in normalized turns
                    rgba[dst + 1] = floats[src + 1].coerceIn(0f, 4f)
                    rgba[dst + 2] = floats[src + 2].coerceIn(0f, 4f)
                    rgba[dst + 3] = 1.0f
                    src += 3
                }
            }
        }

        val direct = ByteBuffer
            .allocateDirect(rgba.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        direct.put(rgba)
        direct.position(0)

        return DcpHsvTable(
            hueDivs = hueDivs,
            satDivs = satDivs,
            valDivs = valDivs,
            rgbaBuffer = direct,
        )
    }

    private fun readAscii(bytes: ByteArray, buf: ByteBuffer, count: Int, valueFieldOffset: Int): String {
        val offset = if (count <= 4) valueFieldOffset else (buf.getInt(valueFieldOffset).toLong() and 0xFFFFFFFFL).toInt()
        if (offset < 0 || offset >= bytes.size) return ""
        val len = count.coerceAtMost(bytes.size - offset)
        return String(bytes, offset, len, Charsets.US_ASCII).trimEnd('\u0000').trim()
    }

    private fun readMatrix3x3(
        bytes: ByteArray,
        buf: ByteBuffer,
        type: Int,
        count: Int,
        valueFieldOffset: Int,
    ): FloatArray? {
        if (type != TYPE_SRATIONAL || count < 9) return null
        val offset = (buf.getInt(valueFieldOffset).toLong() and 0xFFFFFFFFL).toInt()
        if (offset < 0 || offset + 9 * 8 > bytes.size) return null

        val out = FloatArray(9)
        for (i in 0 until 9) {
            val num = buf.getInt(offset + i * 8)
            val den = buf.getInt(offset + i * 8 + 4)
            out[i] = if (den != 0) num.toFloat() / den.toFloat() else 0f
        }
        return out
    }

    private fun readLongArray(
        bytes: ByteArray,
        buf: ByteBuffer,
        type: Int,
        count: Int,
        valueFieldOffset: Int,
        expected: Int,
    ): IntArray? {
        if (count < expected) return null
        val elemSize = when (type) {
            TYPE_SHORT -> 2
            TYPE_LONG -> 4
            else -> return null
        }
        val totalBytes = count * elemSize
        val offset = if (totalBytes <= 4) valueFieldOffset else (buf.getInt(valueFieldOffset).toLong() and 0xFFFFFFFFL).toInt()
        if (offset < 0 || offset + expected * elemSize > bytes.size) return null

        return IntArray(expected) { i ->
            if (type == TYPE_SHORT) {
                buf.getShort(offset + i * 2).toInt() and 0xFFFF
            } else {
                buf.getInt(offset + i * 4)
            }
        }
    }

    private fun readFloatArray(
        bytes: ByteArray,
        buf: ByteBuffer,
        count: Int,
        valueFieldOffset: Int,
    ): FloatArray? {
        val totalBytes = count.toLong() * 4L
        val offset = if (totalBytes <= 4L) valueFieldOffset else (buf.getInt(valueFieldOffset).toLong() and 0xFFFFFFFFL).toInt()
        if (offset < 0 || offset.toLong() + totalBytes > bytes.size.toLong()) return null

        return FloatArray(count) { i ->
            buf.getFloat(offset + i * 4)
        }
    }

    fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
}

/**
 * Persists a default `.dcp` camera profile in app-private storage so every imported
 * `.mcraw` clip automatically uses it without re-selecting from SAF or needing broad
 * storage permissions.
 */
object DefaultDcpStore {

    private const val PREFS_NAME = "rawcine_default_dcp"
    private const val KEY_DISPLAY_NAME = "default_dcp_display_name"
    private const val FILE_NAME = "default_profile.dcp"

    fun saveDefault(context: android.content.Context, contentResolver: ContentResolver, uri: Uri): DcpProfile {
        val displayName = DcpProfileParser.queryDisplayName(contentResolver, uri) ?: "default.dcp"
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("Unable to read .dcp file: $displayName")
        // Validate before overwriting the existing saved default
        val parsed = DcpProfileParser.parseBytes(bytes, displayName)
        val outFile = java.io.File(context.filesDir, FILE_NAME)
        outFile.writeBytes(bytes)
        context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DISPLAY_NAME, displayName)
            .apply()
        return parsed
    }

    fun loadDefault(context: android.content.Context): DcpProfile? {
        val file = java.io.File(context.filesDir, FILE_NAME)
        if (!file.exists() || file.length() < 8L) return null
        val displayName = context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .getString(KEY_DISPLAY_NAME, null)
            ?.takeIf { it.isNotBlank() }
            ?: "default.dcp"
        return runCatching {
            DcpProfileParser.parseBytes(file.readBytes(), displayName)
        }.getOrNull()
    }

    fun clearDefault(context: android.content.Context) {
        runCatching {
            val file = java.io.File(context.filesDir, FILE_NAME)
            if (file.exists()) file.delete()
        }
        context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_DISPLAY_NAME)
            .apply()
    }
}

