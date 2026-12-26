package com.example.pipeline

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale

/**
 * Parsed 3D .cube LUT ready to upload as an OpenGL ES 3.2 `GL_TEXTURE_3D` (`GL_RGBA16F` / `GL_RGBA32F`).
 */
data class CubeLut3D(
    val title: String,
    val displayName: String,
    val size: Int,
    val domainMin: FloatArray,
    val domainMax: FloatArray,
    /** Packed RGBA float32 buffer of length size * size * size * 4 (alpha = 1.0f). */
    val rgbaBuffer: FloatBuffer,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut3D) return false
        return title == other.title &&
            displayName == other.displayName &&
            size == other.size &&
            domainMin.contentEquals(other.domainMin) &&
            domainMax.contentEquals(other.domainMax)
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + size
        result = 31 * result + domainMin.contentHashCode()
        result = 31 * result + domainMax.contentHashCode()
        return result
    }
}

object CubeLutParser {

    /**
     * Parses an Adobe / DaVinci Resolve `.cube` 3D LUT file from a SAF Content [Uri].
     * Rejects malformed headers, 1D-only LUTs, or mismatched entry counts clearly.
     */
    fun parse(contentResolver: ContentResolver, uri: Uri): CubeLut3D {
        val displayName = queryDisplayName(contentResolver, uri) ?: "custom.cube"
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Unable to open .cube LUT stream for $displayName")

        var title = displayName.substringBeforeLast('.')
        var lutSize = 0
        var is1D = false
        val domainMin = floatArrayOf(0f, 0f, 0f)
        val domainMax = floatArrayOf(1f, 1f, 1f)

        var rgbaData: FloatArray? = null
        var writeIdx = 0
        var expectedTriples = 0

        stream.use { input ->
            BufferedReader(InputStreamReader(input)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val trimmed = line!!.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                    when {
                        trimmed.startsWith("TITLE", ignoreCase = true) -> {
                            title = trimmed.substringAfter(" ", title).trim().trim('"')
                                .ifEmpty { displayName.substringBeforeLast('.') }
                        }
                        trimmed.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                            is1D = true
                        }
                        trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            val parsed = trimmed.substringAfterLast(' ').toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE header in $displayName")
                            require(parsed in 2..129) {
                                "Unsupported LUT_3D_SIZE ($parsed). Expected between 2 and 129."
                            }
                            lutSize = parsed
                            expectedTriples = lutSize * lutSize * lutSize
                            rgbaData = FloatArray(expectedTriples * 4)
                        }
                        trimmed.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                            val parts = splitTokens(trimmed)
                            if (parts.size >= 4) {
                                domainMin[0] = parts[1].toFloat()
                                domainMin[1] = parts[2].toFloat()
                                domainMin[2] = parts[3].toFloat()
                            }
                        }
                        trimmed.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                            val parts = splitTokens(trimmed)
                            if (parts.size >= 4) {
                                domainMax[0] = parts[1].toFloat()
                                domainMax[1] = parts[2].toFloat()
                                domainMax[2] = parts[3].toFloat()
                            }
                        }
                        trimmed.startsWith("LUT_3D_INPUT_RANGE", ignoreCase = true) ||
                            trimmed.startsWith("LUT_1D_INPUT_RANGE", ignoreCase = true) -> {
                            // Ignore optional non-standard range hints safely
                        }
                        else -> {
                            val firstChar = trimmed[0]
                            if (firstChar.isDigit() || firstChar == '-' || firstChar == '+' || firstChar == '.') {
                                val target = rgbaData
                                    ?: throw IllegalArgumentException("LUT data encountered before LUT_3D_SIZE in $displayName")
                                val parts = splitTokens(trimmed)
                                if (parts.size < 3) {
                                    throw IllegalArgumentException("Malformed RGB entry in $displayName: '$trimmed'")
                                }
                                if (writeIdx >= target.size) {
                                    continue
                                }
                                target[writeIdx++] = parts[0].toFloat()
                                target[writeIdx++] = parts[1].toFloat()
                                target[writeIdx++] = parts[2].toFloat()
                                target[writeIdx++] = 1.0f
                            }
                        }
                    }
                }
            }
        }

        if (is1D && lutSize == 0) {
            throw IllegalArgumentException("Only 3D .cube LUTs (LUT_3D_SIZE) are supported.")
        }
        val finalData = rgbaData
            ?: throw IllegalArgumentException("Missing LUT_3D_SIZE header in $displayName")

        val readTriples = writeIdx / 4
        if (readTriples != expectedTriples) {
            throw IllegalArgumentException(
                String.format(
                    Locale.US,
                    "Expected %d RGB entries for %dx%dx%d LUT, found %d in %s",
                    expectedTriples,
                    lutSize,
                    lutSize,
                    lutSize,
                    readTriples,
                    displayName,
                ),
            )
        }

        // Direct native-order FloatBuffer for zero-copy glTexImage3D upload
        val directBuf = ByteBuffer
            .allocateDirect(finalData.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        directBuf.put(finalData)
        directBuf.position(0)

        return CubeLut3D(
            title = title,
            displayName = displayName,
            size = lutSize,
            domainMin = domainMin,
            domainMax = domainMax,
            rgbaBuffer = directBuf,
        )
    }

    private fun splitTokens(line: String): List<String> =
        line.split(' ', '\t').filter { it.isNotEmpty() }

    private fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
}
