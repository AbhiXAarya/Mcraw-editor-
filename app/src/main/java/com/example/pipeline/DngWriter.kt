package com.example.pipeline

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure-Kotlin TIFF/EP & DNG v1.4 binary writer for exporting edited linear wide-gamut
 * 16-bit LinearRaw RGB (`PhotometricInterpretation = 34892`, `SamplesPerPixel = 3`,
 * `Compression = 1` uncompressed) `.dng` files.
 *
 * Output opens cleanly in Adobe Lightroom, Photoshop, RawTherapee, Darktable, Snapseed,
 * and RawCine itself.
 */
object DngWriter {

    private class TagEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val inlineBytes: ByteArray? = null,
        val extBytes: ByteArray? = null,
    )

    /**
     * Writes an uncompressed 16-bit LinearRaw RGB `.dng` to [outputStream].
     *
     * @param width Image width in pixels.
     * @param height Image height in pixels.
     * @param rgb16 Unsigned 16-bit RGB samples, chunky `[R, G, B, R, G, B, ...]` length = `width * height * 3`.
     * @param gamut Working color space of the linear RGB pixel data.
     * @param make Optional camera manufacturer metadata.
     * @param model Optional camera model metadata.
     */
    fun writeLinearRawDng(
        outputStream: OutputStream,
        width: Int,
        height: Int,
        rgb16: ShortArray,
        gamut: TargetGamut,
        make: String = "RawCine",
        model: String = "RawCine Linear DNG",
    ) {
        require(width > 0 && height > 0) { "Invalid DNG dimensions: ${width}x${height}" }
        val expectedSamples = width * height * 3
        require(rgb16.size >= expectedSamples) {
            "Insufficient RGB16 sample data: ${rgb16.size} < $expectedSamples"
        }

        val xyzToGamut = gamut.xyzToGamutRowMajor
        val gamutToXyz = ColorScience.invert3x3(xyzToGamut) ?: ColorScience.IDENTITY_3X3

        val makeBytes = asciiNullTerminated(make.ifBlank { "RawCine" })
        val modelBytes = asciiNullTerminated(model.ifBlank { "RawCine Linear DNG" })
        val softwareBytes = asciiNullTerminated("RawCine")
        val uniqueModelBytes = asciiNullTerminated(model.ifBlank { "RawCine Linear DNG" })

        val pixelByteCount = expectedSamples * 2

        val entries = ArrayList<TagEntry>()
        entries.add(longTag(254, 0))                                     // NewSubfileType (full-res)
        entries.add(longTag(256, width))                                 // ImageWidth
        entries.add(longTag(257, height))                                // ImageLength
        entries.add(shortArrayTag(258, intArrayOf(16, 16, 16)))          // BitsPerSample
        entries.add(shortTag(259, 1))                                    // Compression = Uncompressed
        entries.add(shortTag(262, 34892))                                // PhotometricInterpretation = LinearRaw
        entries.add(asciiTag(271, makeBytes))                            // Make
        entries.add(asciiTag(272, modelBytes))                           // Model
        // 273 StripOffsets placeholder — patched after computing layout
        val stripOffsetEntry = longTag(273, 0)
        entries.add(stripOffsetEntry)
        entries.add(shortTag(274, 1))                                    // Orientation = Top-Left (pixels pre-rotated)
        entries.add(shortTag(277, 3))                                    // SamplesPerPixel = 3
        entries.add(longTag(278, height))                                // RowsPerStrip
        entries.add(longTag(279, pixelByteCount))                        // StripByteCounts
        entries.add(shortTag(284, 1))                                    // PlanarConfiguration = Chunky
        entries.add(asciiTag(305, softwareBytes))                        // Software
        entries.add(shortArrayTag(339, intArrayOf(1, 1, 1)))             // SampleFormat = Unsigned int
        entries.add(byteArrayTag(50706, byteArrayOf(1, 4, 0, 0)))        // DNGVersion 1.4.0.0
        entries.add(byteArrayTag(50707, byteArrayOf(1, 1, 0, 0)))        // DNGBackwardVersion 1.1.0.0
        entries.add(asciiTag(50708, uniqueModelBytes))                   // UniqueCameraModel
        entries.add(rationalArrayTag(50714, floatArrayOf(0f, 0f, 0f)))   // BlackLevel = [0,0,0]
        entries.add(longArrayTag(50717, intArrayOf(65535, 65535, 65535))) // WhiteLevel
        entries.add(srationalArrayTag(50721, xyzToGamut))                // ColorMatrix1 (XYZ D65 -> Gamut)
        entries.add(srationalArrayTag(50722, xyzToGamut))                // ColorMatrix2 (XYZ D65 -> Gamut)
        entries.add(rationalArrayTag(50728, floatArrayOf(1f, 1f, 1f)))   // AsShotNeutral
        entries.add(srationalArrayTag(50730, floatArrayOf(0f)))          // BaselineExposure
        entries.add(shortTag(50778, 21))                                 // CalibrationIlluminant1 = D65
        entries.add(shortTag(50779, 21))                                 // CalibrationIlluminant2 = D65
        entries.add(srationalArrayTag(50964, gamutToXyz))                // ForwardMatrix1 (Gamut -> XYZ D65)
        entries.add(srationalArrayTag(50965, gamutToXyz))                // ForwardMatrix2 (Gamut -> XYZ D65)

        // TIFF spec requires IFD entries sorted in ascending tag order
        entries.sortBy { it.tag }

        // Layout: [8B Header] + [2B Count + N*12B Entries + 4B NextIFD(0)] + [Aligned Ext Data] + [Pixel Strip]
        val ifdStart = 8
        val ifdSize = 2 + entries.size * 12 + 4
        var cursor = align4(ifdStart + ifdSize)

        val extOffsets = IntArray(entries.size)
        for (i in entries.indices) {
            val ext = entries[i].extBytes
            if (ext != null) {
                extOffsets[i] = cursor
                cursor = align4(cursor + ext.size)
            }
        }
        val stripOffset = align4(cursor)

        val headerAndMeta = ByteBuffer.allocate(stripOffset).order(ByteOrder.LITTLE_ENDIAN)
        // TIFF Header ("II", 42, IFD0 offset = 8)
        headerAndMeta.put('I'.code.toByte())
        headerAndMeta.put('I'.code.toByte())
        headerAndMeta.putShort(42)
        headerAndMeta.putInt(ifdStart)

        // IFD0
        headerAndMeta.putShort(entries.size.toShort())
        for (i in entries.indices) {
            val e = entries[i]
            headerAndMeta.putShort(e.tag.toShort())
            headerAndMeta.putShort(e.type.toShort())
            headerAndMeta.putInt(e.count)
            when {
                e.tag == 273 -> headerAndMeta.putInt(stripOffset)
                e.extBytes != null -> headerAndMeta.putInt(extOffsets[i])
                e.inlineBytes != null -> {
                    val padded = ByteArray(4)
                    e.inlineBytes.copyInto(padded, endIndex = e.inlineBytes.size.coerceAtMost(4))
                    headerAndMeta.put(padded)
                }
                else -> headerAndMeta.putInt(0)
            }
        }
        headerAndMeta.putInt(0) // Next IFD = none

        // Extended tag values
        for (i in entries.indices) {
            val ext = entries[i].extBytes ?: continue
            headerAndMeta.position(extOffsets[i])
            headerAndMeta.put(ext)
        }

        outputStream.write(headerAndMeta.array(), 0, stripOffset)

        // Stream pixel data in 64 KB chunks to minimize temporary heap pressure
        val chunkShorts = 32 * 1024
        val chunkBuf = ByteBuffer.allocate(chunkShorts * 2).order(ByteOrder.LITTLE_ENDIAN)
        var written = 0
        while (written < expectedSamples) {
            val count = (expectedSamples - written).coerceAtMost(chunkShorts)
            chunkBuf.clear()
            for (i in 0 until count) {
                chunkBuf.putShort(rgb16[written + i])
            }
            outputStream.write(chunkBuf.array(), 0, count * 2)
            written += count
        }
        outputStream.flush()
    }

    private fun align4(v: Int): Int = (v + 3) and 3.inv()

    private fun asciiNullTerminated(s: String): ByteArray =
        (s.toByteArray(Charsets.US_ASCII) + 0.toByte())

    private fun shortTag(tag: Int, value: Int): TagEntry {
        val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(value.toShort())
        return TagEntry(tag = tag, type = 3, count = 1, inlineBytes = bb.array())
    }

    private fun longTag(tag: Int, value: Int): TagEntry {
        val bb = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
        return TagEntry(tag = tag, type = 4, count = 1, inlineBytes = bb.array())
    }

    private fun byteArrayTag(tag: Int, bytes: ByteArray): TagEntry =
        if (bytes.size <= 4) {
            TagEntry(tag = tag, type = 1, count = bytes.size, inlineBytes = bytes)
        } else {
            TagEntry(tag = tag, type = 1, count = bytes.size, extBytes = bytes)
        }

    private fun asciiTag(tag: Int, bytes: ByteArray): TagEntry =
        if (bytes.size <= 4) {
            TagEntry(tag = tag, type = 2, count = bytes.size, inlineBytes = bytes)
        } else {
            TagEntry(tag = tag, type = 2, count = bytes.size, extBytes = bytes)
        }

    private fun shortArrayTag(tag: Int, values: IntArray): TagEntry {
        val bb = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) bb.putShort(v.toShort())
        val bytes = bb.array()
        return if (bytes.size <= 4) {
            TagEntry(tag = tag, type = 3, count = values.size, inlineBytes = bytes)
        } else {
            TagEntry(tag = tag, type = 3, count = values.size, extBytes = bytes)
        }
    }

    private fun longArrayTag(tag: Int, values: IntArray): TagEntry {
        val bb = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) bb.putInt(v)
        val bytes = bb.array()
        return if (bytes.size <= 4) {
            TagEntry(tag = tag, type = 4, count = values.size, inlineBytes = bytes)
        } else {
            TagEntry(tag = tag, type = 4, count = values.size, extBytes = bytes)
        }
    }

    private fun rationalArrayTag(tag: Int, values: FloatArray): TagEntry {
        val scale = 10_000
        val bb = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) {
            val num = (v.coerceAtLeast(0f) * scale).roundToInt()
            bb.putInt(num)
            bb.putInt(scale)
        }
        return TagEntry(tag = tag, type = 5, count = values.size, extBytes = bb.array())
    }

    private fun srationalArrayTag(tag: Int, values: FloatArray): TagEntry {
        val scale = 10_000
        val bb = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) {
            val num = (v * scale).roundToInt()
            bb.putInt(num)
            bb.putInt(scale)
        }
        return TagEntry(tag = tag, type = 10, count = values.size, extBytes = bb.array())
    }
}
