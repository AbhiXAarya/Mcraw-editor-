package com.example.pipeline

import android.content.ContentResolver
import android.net.Uri
import com.example.nativebridge.BayerPattern
import com.example.nativebridge.McrawContainerInfo
import com.example.nativebridge.McrawFrameInfo
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

data class DngMetadata(
    val make: String = "",
    val model: String = "",
    val orientation: Int = 1,
    val iso: Int = 100,
    val exposureTimeSec: Float = 0f,
    val baselineExposureEv: Float = 0f,
    val compression: Int = 1,
    val bitsPerSample: Int = 16,
    val isLinearRgb: Boolean = false,
) {
    val cameraLabel: String
        get() = listOf(make.trim(), model.trim()).filter { it.isNotEmpty() }.joinToString(" ")
}

/**
 * Decoded DNG RAW still image ready for [RawGlPipeline].
 * For standard CFA Bayer DNGs, [rawBayer16] holds little-endian unsigned 16-bit samples (`GL_R16UI`).
 * For LinearRaw RGB DNGs (e.g., Apple ProRAW or RawCine-exported `.dng`), [linearRgb16] holds
 * little-endian unsigned 16-bit RGBA pixels (`GL_RGBA16UI`, normalized by `whiteLevel`).
 */
data class DngImage(
    val containerInfo: McrawContainerInfo,
    val frameInfo: McrawFrameInfo,
    val rawBayer16: ByteBuffer?,
    val linearRgb16: ByteBuffer?,
    val metadata: DngMetadata,
) {
    val isLinearRgb: Boolean get() = linearRgb16 != null
    val width: Int get() = frameInfo.width
    val height: Int get() = frameInfo.height
}

/**
 * Pure-Kotlin TIFF/EP & DNG reader supporting:
 *  - Little-Endian (`II`) and Big-Endian (`MM`) containers
 *  - IFD0 + SubIFDs traversal (finds full-resolution RAW CFA or LinearRaw subfile)
 *  - Strip and Tile image storage
 *  - Uncompressed (`Compression = 1`): 8 / 10 / 12 / 14 / 16-bit packed or aligned samples
 *  - Lossless JPEG (`Compression = 7`, ITU-T T.81 SOF3): predictors 1..7, 1/2/3/4 components,
 *    restart intervals (`DRI`/`RSTm`), custom or default Huffman tables
 *  - LinearizationTable, BlackLevel / BlackLevelRepeatDim, WhiteLevel, AsShotNeutral,
 *    ColorMatrix1/2, ForwardMatrix1/2, NoiseProfile, BaselineExposure, ActiveArea, DefaultCrop,
 *    Orientation, Make, Model, and EXIF ISO/ExposureTime.
 *
 * Zero native library dependency — works identically in preview builds and GitHub Actions APKs.
 */
object DngParser {
    private const val MAX_DNG_BYTES = 256 * 1024 * 1024 // 256 MB safety cap

    // TIFF Tag IDs
    private const val TAG_NEW_SUBFILE_TYPE = 254
    private const val TAG_IMAGE_WIDTH = 256
    private const val TAG_IMAGE_LENGTH = 257
    private const val TAG_BITS_PER_SAMPLE = 258
    private const val TAG_COMPRESSION = 259
    private const val TAG_PHOTOMETRIC = 262
    private const val TAG_MAKE = 271
    private const val TAG_MODEL = 272
    private const val TAG_STRIP_OFFSETS = 273
    private const val TAG_ORIENTATION = 274
    private const val TAG_SAMPLES_PER_PIXEL = 277
    private const val TAG_ROWS_PER_STRIP = 278
    private const val TAG_STRIP_BYTE_COUNTS = 279
    private const val TAG_PLANAR_CONFIG = 284
    private const val TAG_TILE_WIDTH = 322
    private const val TAG_TILE_LENGTH = 323
    private const val TAG_TILE_OFFSETS = 324
    private const val TAG_TILE_BYTE_COUNTS = 325
    private const val TAG_SUB_IFDS = 330
    private const val TAG_CFA_REPEAT_PATTERN_DIM = 33421
    private const val TAG_CFA_PATTERN = 33422
    private const val TAG_EXIF_IFD = 34665
    private const val TAG_EXPOSURE_TIME = 33434
    private const val TAG_ISO_SPEED = 34855
    private const val TAG_PHOTOGRAPHIC_SENSITIVITY = 34855
    private const val TAG_LINEARIZATION_TABLE = 50712
    private const val TAG_BLACK_LEVEL_REPEAT_DIM = 50713
    private const val TAG_BLACK_LEVEL = 50714
    private const val TAG_WHITE_LEVEL = 50717
    private const val TAG_DEFAULT_CROP_ORIGIN = 50719
    private const val TAG_DEFAULT_CROP_SIZE = 50720
    private const val TAG_COLOR_MATRIX_1 = 50721
    private const val TAG_COLOR_MATRIX_2 = 50722
    private const val TAG_AS_SHOT_NEUTRAL = 50728
    private const val TAG_BASELINE_EXPOSURE = 50730
    private const val TAG_ACTIVE_AREA = 50829
    private const val TAG_FORWARD_MATRIX_1 = 50964
    private const val TAG_FORWARD_MATRIX_2 = 50965
    private const val TAG_NOISE_PROFILE = 51041

    private const val PHOTOMETRIC_CFA = 32803
    private const val PHOTOMETRIC_LINEAR_RAW = 34892

    private const val COMPRESSION_NONE = 1
    private const val COMPRESSION_LJPEG = 7

    fun parse(contentResolver: ContentResolver, uri: Uri): DngImage {
        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read <= 0) break
                total += read
                require(total <= MAX_DNG_BYTES) { "DNG file exceeds 256 MB limit" }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        } ?: throw IllegalArgumentException("Unable to open DNG file")

        return parseBytes(bytes)
    }

    fun parseBytes(data: ByteArray): DngImage {
        require(data.size >= 8) { "Invalid DNG: file too small" }
        val order = when {
            data[0] == 'I'.code.toByte() && data[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            data[0] == 'M'.code.toByte() && data[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Invalid DNG: missing TIFF byte-order header")
        }
        val buf = ByteBuffer.wrap(data).order(order)
        val magic = buf.getShort(2).toInt() and 0xFFFF
        require(magic == 42) { "Invalid DNG: unexpected TIFF magic $magic" }

        val firstIfdOffset = buf.getInt(4).toLong() and 0xFFFFFFFFL
        val allIfds = ArrayList<Ifd>()
        collectIfds(buf, firstIfdOffset, depth = 0, out = allIfds)
        require(allIfds.isNotEmpty()) { "Invalid DNG: no IFD directories found" }

        val ifd0 = allIfds[0]
        val exifIfd = ifd0.getLong(TAG_EXIF_IFD)?.let { offset ->
            runCatching { readIfd(buf, offset) }.getOrNull()
        }

        // Select best full-resolution RAW IFD (prefer CFA full-res, then LinearRaw full-res)
        val rawIfd = allIfds
            .filter { ifd ->
                val photo = ifd.getInt(TAG_PHOTOMETRIC) ?: -1
                val w = ifd.getInt(TAG_IMAGE_WIDTH) ?: 0
                val h = ifd.getInt(TAG_IMAGE_LENGTH) ?: 0
                w > 16 && h > 16 && (photo == PHOTOMETRIC_CFA || photo == PHOTOMETRIC_LINEAR_RAW)
            }
            .sortedWith(
                compareByDescending<Ifd> { (it.getInt(TAG_NEW_SUBFILE_TYPE) ?: 0) == 0 }
                    .thenByDescending { it.getInt(TAG_PHOTOMETRIC) == PHOTOMETRIC_CFA }
                    .thenByDescending {
                        (it.getInt(TAG_IMAGE_WIDTH) ?: 0).toLong() *
                            (it.getInt(TAG_IMAGE_LENGTH) ?: 0).toLong()
                    },
            )
            .firstOrNull()
            ?: throw IllegalArgumentException("No RAW CFA or LinearRaw image found in this DNG")

        val width = rawIfd.getInt(TAG_IMAGE_WIDTH) ?: throw IllegalArgumentException("Missing ImageWidth")
        val height = rawIfd.getInt(TAG_IMAGE_LENGTH) ?: throw IllegalArgumentException("Missing ImageLength")
        val photometric = rawIfd.getInt(TAG_PHOTOMETRIC) ?: PHOTOMETRIC_CFA
        val samplesPerPixel = rawIfd.getInt(TAG_SAMPLES_PER_PIXEL) ?: if (photometric == PHOTOMETRIC_LINEAR_RAW) 3 else 1
        val bitsPerSampleArr = rawIfd.getIntArray(TAG_BITS_PER_SAMPLE) ?: intArrayOf(16)
        val bitsPerSample = bitsPerSampleArr[0]
        val compression = rawIfd.getInt(TAG_COMPRESSION) ?: COMPRESSION_NONE
        val isLinearRaw = photometric == PHOTOMETRIC_LINEAR_RAW && samplesPerPixel >= 3

        val linearization = rawIfd.getIntArray(TAG_LINEARIZATION_TABLE)

        val rawSamples: ShortArray = when (compression) {
            COMPRESSION_NONE -> decodeUncompressed(data, buf, rawIfd, width, height, samplesPerPixel, bitsPerSample)
            COMPRESSION_LJPEG -> decodeLosslessJpeg(data, buf, rawIfd, width, height, samplesPerPixel, bitsPerSample)
            else -> throw IllegalArgumentException("Unsupported DNG compression ($compression). Use uncompressed or Lossless JPEG DNG.")
        }

        // Apply LinearizationTable if present
        if (linearization != null && linearization.isNotEmpty()) {
            val maxIdx = linearization.size - 1
            for (i in rawSamples.indices) {
                val idx = (rawSamples[i].toInt() and 0xFFFF).coerceIn(0, maxIdx)
                rawSamples[i] = linearization[idx].coerceIn(0, 65535).toShort()
            }
        }

        // Metadata extraction (rawIfd overrides ifd0 when present)
        val make = ifd0.getString(buf, TAG_MAKE).orEmpty()
        val model = ifd0.getString(buf, TAG_MODEL).orEmpty()
        val orientation = ifd0.getInt(TAG_ORIENTATION) ?: 1
        val iso = exifIfd?.getInt(TAG_PHOTOGRAPHIC_SENSITIVITY)
            ?: exifIfd?.getInt(TAG_ISO_SPEED)
            ?: ifd0.getInt(TAG_ISO_SPEED)
            ?: 100
        val exposureTimeSec = exifIfd?.getFloatArray(buf, TAG_EXPOSURE_TIME)?.firstOrNull() ?: 0f
        val baselineExposureEv = (ifd0.getFloatArray(buf, TAG_BASELINE_EXPOSURE)
            ?: rawIfd.getFloatArray(buf, TAG_BASELINE_EXPOSURE))
            ?.firstOrNull()
            ?: 0f

        val rawWhiteLevels = rawIfd.getFloatArray(buf, TAG_WHITE_LEVEL)
            ?: ifd0.getFloatArray(buf, TAG_WHITE_LEVEL)
        val whiteLevel = rawWhiteLevels?.firstOrNull()?.takeIf { it > 1f }
            ?: ((1 shl bitsPerSample.coerceIn(8, 16)) - 1).toFloat()

        val rawBlackLevels = rawIfd.getFloatArray(buf, TAG_BLACK_LEVEL)
            ?: ifd0.getFloatArray(buf, TAG_BLACK_LEVEL)
            ?: floatArrayOf(0f)
        val blackLevel = expandBlackLevel4(rawBlackLevels)

        val asShotNeutral = (ifd0.getFloatArray(buf, TAG_AS_SHOT_NEUTRAL)
            ?: rawIfd.getFloatArray(buf, TAG_AS_SHOT_NEUTRAL))
            ?.takeIf { it.size >= 3 }
            ?.let { floatArrayOf(it[0].coerceAtLeast(1e-4f), it[1].coerceAtLeast(1e-4f), it[2].coerceAtLeast(1e-4f)) }
            ?: floatArrayOf(1f, 1f, 1f)

        val colorMatrix1 = readMatrix3x3(ifd0, buf, TAG_COLOR_MATRIX_1)
            ?: readMatrix3x3(rawIfd, buf, TAG_COLOR_MATRIX_1)
            ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val colorMatrix2 = readMatrix3x3(ifd0, buf, TAG_COLOR_MATRIX_2)
            ?: readMatrix3x3(rawIfd, buf, TAG_COLOR_MATRIX_2)
            ?: colorMatrix1.copyOf()
        val forwardMatrix1 = readMatrix3x3(ifd0, buf, TAG_FORWARD_MATRIX_1)
            ?: readMatrix3x3(rawIfd, buf, TAG_FORWARD_MATRIX_1)
            ?: FloatArray(9)
        val forwardMatrix2 = readMatrix3x3(ifd0, buf, TAG_FORWARD_MATRIX_2)
            ?: readMatrix3x3(rawIfd, buf, TAG_FORWARD_MATRIX_2)
            ?: forwardMatrix1.copyOf()

        val noiseProfile = (rawIfd.getFloatArray(buf, TAG_NOISE_PROFILE)
            ?: ifd0.getFloatArray(buf, TAG_NOISE_PROFILE))
            ?.takeIf { it.size >= 2 }
            ?.let { floatArrayOf(it[0].coerceAtLeast(0f), it[1].coerceAtLeast(0f)) }
            ?: floatArrayOf(0f, 0f)

        val bayerPattern = if (isLinearRaw) {
            BayerPattern.RGGB
        } else {
            parseBayerPattern(rawIfd.getByteArray(buf, TAG_CFA_PATTERN))
        }

        // Apply ActiveArea / DefaultCrop safely (preserving even Bayer phase alignment)
        var cropX = 0
        var cropY = 0
        var cropW = width
        var cropH = height

        val activeArea = rawIfd.getIntArray(TAG_ACTIVE_AREA)
        if (activeArea != null && activeArea.size >= 4) {
            val top = activeArea[0].coerceIn(0, height - 2)
            val left = activeArea[1].coerceIn(0, width - 2)
            val bottom = activeArea[2].coerceIn(top + 2, height)
            val right = activeArea[3].coerceIn(left + 2, width)
            cropX = left
            cropY = top
            cropW = right - left
            cropH = bottom - top
        }
        val defaultOrigin = rawIfd.getFloatArray(buf, TAG_DEFAULT_CROP_ORIGIN)
        val defaultSize = rawIfd.getFloatArray(buf, TAG_DEFAULT_CROP_SIZE)
        if (defaultOrigin != null && defaultOrigin.size >= 2 && defaultSize != null && defaultSize.size >= 2) {
            val ox = (cropX + defaultOrigin[0].toInt()).coerceIn(0, width - 2)
            val oy = (cropY + defaultOrigin[1].toInt()).coerceIn(0, height - 2)
            val cw = defaultSize[0].toInt().coerceIn(2, width - ox)
            val ch = defaultSize[1].toInt().coerceIn(2, height - oy)
            cropX = ox
            cropY = oy
            cropW = cw
            cropH = ch
        }
        if (!isLinearRaw) {
            cropX = cropX and 1.inv()
            cropY = cropY and 1.inv()
        }
        cropW = (cropW and 1.inv()).coerceAtLeast(2).coerceAtMost(width - cropX)
        cropH = (cropH and 1.inv()).coerceAtLeast(2).coerceAtMost(height - cropY)

        val rawBayerBuffer: ByteBuffer?
        val linearRgbBuffer: ByteBuffer?
        if (isLinearRaw) {
            val rgbaBuf = ByteBuffer.allocateDirect(cropW * cropH * 8).order(ByteOrder.LITTLE_ENDIAN)
            val shortView = rgbaBuf.asShortBuffer()
            val invWhite = 1.0f / max(whiteLevel - blackLevel[0], 1f)
            for (y in 0 until cropH) {
                val srcRow = (cropY + y) * width + cropX
                for (x in 0 until cropW) {
                    val base = (srcRow + x) * samplesPerPixel
                    val rRaw = ((rawSamples[base].toInt() and 0xFFFF) - blackLevel[0]).coerceAtLeast(0f) * invWhite
                    val gRaw = ((rawSamples[base + 1].toInt() and 0xFFFF) - blackLevel[1]).coerceAtLeast(0f) * invWhite
                    val bRaw = ((rawSamples[base + 2].toInt() and 0xFFFF) - blackLevel[2]).coerceAtLeast(0f) * invWhite
                    shortView.put((rRaw.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort())
                    shortView.put((gRaw.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort())
                    shortView.put((bRaw.coerceIn(0f, 1f) * 65535f + 0.5f).toInt().toShort())
                    shortView.put(65535.toShort())
                }
            }
            rgbaBuf.position(0)
            rawBayerBuffer = null
            linearRgbBuffer = rgbaBuf
        } else {
            val bayerBuf = ByteBuffer.allocateDirect(cropW * cropH * 2).order(ByteOrder.LITTLE_ENDIAN)
            val shortView = bayerBuf.asShortBuffer()
            if (cropX == 0 && cropY == 0 && cropW == width && cropH == height) {
                shortView.put(rawSamples)
            } else {
                for (y in 0 until cropH) {
                    val srcOffset = (cropY + y) * width + cropX
                    shortView.put(rawSamples, srcOffset, cropW)
                }
            }
            bayerBuf.position(0)
            rawBayerBuffer = bayerBuf
            linearRgbBuffer = null
        }

        val containerInfo = McrawContainerInfo(
            width = cropW,
            height = cropH,
            frameCount = 1,
            nominalFps = 1f,
            durationNs = 0L,
            bayerPattern = bayerPattern,
            audioSampleRateHz = 0,
            audioChannels = 0,
            audioChunkCount = 0,
            gyroSampleCount = 0,
            accelSampleCount = 0,
            blackLevel = if (isLinearRaw) floatArrayOf(0f, 0f, 0f, 0f) else blackLevel,
            whiteLevel = if (isLinearRaw) 65535f else whiteLevel,
            asShotNeutral = asShotNeutral,
            colorMatrix1 = colorMatrix1,
            colorMatrix2 = colorMatrix2,
            forwardMatrix1 = forwardMatrix1,
            forwardMatrix2 = forwardMatrix2,
            noiseProfile = noiseProfile,
        )

        val frameInfo = McrawFrameInfo(
            frameIndex = 0,
            width = cropW,
            height = cropH,
            rowStrideBytes = if (isLinearRaw) cropW * 8 else cropW * 2,
            timestampNs = 0L,
            exposureTimeNs = (exposureTimeSec * 1_000_000_000f).toLong(),
            iso = iso,
            blackLevel = if (isLinearRaw) floatArrayOf(0f, 0f, 0f, 0f) else blackLevel,
            whiteLevel = if (isLinearRaw) 65535f else whiteLevel,
            asShotNeutral = asShotNeutral,
            noiseProfile = noiseProfile,
            baselineExposureEv = baselineExposureEv,
            dynamicRangeBias = 0f,
        )

        return DngImage(
            containerInfo = containerInfo,
            frameInfo = frameInfo,
            rawBayer16 = rawBayerBuffer,
            linearRgb16 = linearRgbBuffer,
            metadata = DngMetadata(
                make = make,
                model = model,
                orientation = orientation,
                iso = iso,
                exposureTimeSec = exposureTimeSec,
                baselineExposureEv = baselineExposureEv,
                compression = compression,
                bitsPerSample = bitsPerSample,
                isLinearRgb = isLinearRaw,
            ),
        )
    }

    /**
     * Bayer-preserving 2x2 downsampler used only when a sensor image exceeds the device's
     * `GL_MAX_TEXTURE_SIZE`. Averages same-color sites in each 4x4 Bayer block.
     */
    fun downsampleForMaxSize(image: DngImage, maxTextureSize: Int): DngImage {
        if (image.width <= maxTextureSize && image.height <= maxTextureSize) return image
        var current = image
        while (current.width > maxTextureSize || current.height > maxTextureSize) {
            current = if (current.isLinearRgb) {
                downsampleLinearRgb2x(current)
            } else {
                downsampleBayer2x(current)
            }
        }
        return current
    }

    private fun downsampleBayer2x(image: DngImage): DngImage {
        val src = image.rawBayer16 ?: return image
        val sw = image.width
        val sh = image.height
        val dw = (sw / 2) and 1.inv()
        val dh = (sh / 2) and 1.inv()
        if (dw < 4 || dh < 4) return image

        val dst = ByteBuffer.allocateDirect(dw * dh * 2).order(ByteOrder.LITTLE_ENDIAN)
        val srcShorts = src.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { position(0) }.asShortBuffer()
        val dstShorts = dst.asShortBuffer()

        for (y in 0 until dh) {
            val py = y and 1
            val by = (y and 1.inv()) * 2 + py
            for (x in 0 until dw) {
                val px = x and 1
                val bx = (x and 1.inv()) * 2 + px
                val x1 = (bx + 2).coerceAtMost(sw - 1)
                val y1 = (by + 2).coerceAtMost(sh - 1)
                val v0 = srcShorts.get(by * sw + bx).toInt() and 0xFFFF
                val v1 = srcShorts.get(by * sw + x1).toInt() and 0xFFFF
                val v2 = srcShorts.get(y1 * sw + bx).toInt() and 0xFFFF
                val v3 = srcShorts.get(y1 * sw + x1).toInt() and 0xFFFF
                dstShorts.put(((v0 + v1 + v2 + v3 + 2) ushr 2).toShort())
            }
        }
        dst.position(0)
        return image.copy(
            containerInfo = image.containerInfo.copy(width = dw, height = dh),
            frameInfo = image.frameInfo.copy(width = dw, height = dh, rowStrideBytes = dw * 2),
            rawBayer16 = dst,
        )
    }

    private fun downsampleLinearRgb2x(image: DngImage): DngImage {
        val src = image.linearRgb16 ?: return image
        val sw = image.width
        val sh = image.height
        val dw = (sw / 2).coerceAtLeast(2)
        val dh = (sh / 2).coerceAtLeast(2)

        val dst = ByteBuffer.allocateDirect(dw * dh * 8).order(ByteOrder.LITTLE_ENDIAN)
        val srcShorts = src.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { position(0) }.asShortBuffer()
        val dstShorts = dst.asShortBuffer()

        for (y in 0 until dh) {
            val sy0 = (y * 2).coerceAtMost(sh - 1)
            val sy1 = (sy0 + 1).coerceAtMost(sh - 1)
            for (x in 0 until dw) {
                val sx0 = (x * 2).coerceAtMost(sw - 1)
                val sx1 = (sx0 + 1).coerceAtMost(sw - 1)
                val p0 = (sy0 * sw + sx0) * 4
                val p1 = (sy0 * sw + sx1) * 4
                val p2 = (sy1 * sw + sx0) * 4
                val p3 = (sy1 * sw + sx1) * 4
                for (c in 0 until 3) {
                    val sum = (srcShorts.get(p0 + c).toInt() and 0xFFFF) +
                        (srcShorts.get(p1 + c).toInt() and 0xFFFF) +
                        (srcShorts.get(p2 + c).toInt() and 0xFFFF) +
                        (srcShorts.get(p3 + c).toInt() and 0xFFFF)
                    dstShorts.put(((sum + 2) ushr 2).toShort())
                }
                dstShorts.put(65535.toShort())
            }
        }
        dst.position(0)
        return image.copy(
            containerInfo = image.containerInfo.copy(width = dw, height = dh),
            frameInfo = image.frameInfo.copy(width = dw, height = dh, rowStrideBytes = dw * 8),
            linearRgb16 = dst,
        )
    }

    // -----------------------------------------------------------------------
    // Uncompressed Decoder (Strips & Tiles, 8/10/12/14/16-bit)
    // -----------------------------------------------------------------------
    private fun decodeUncompressed(
        data: ByteArray,
        buf: ByteBuffer,
        ifd: Ifd,
        width: Int,
        height: Int,
        spp: Int,
        bps: Int,
    ): ShortArray {
        val out = ShortArray(width * height * spp)
        val order = buf.order()

        val tileW = ifd.getInt(TAG_TILE_WIDTH)
        val tileH = ifd.getInt(TAG_TILE_LENGTH)
        val tileOffsets = ifd.getLongArray(TAG_TILE_OFFSETS)
        val tileByteCounts = ifd.getLongArray(TAG_TILE_BYTE_COUNTS)

        if (tileW != null && tileH != null && tileOffsets != null && tileByteCounts != null) {
            val tilesAcross = (width + tileW - 1) / tileW
            for (tileIdx in tileOffsets.indices) {
                val tx = (tileIdx % tilesAcross) * tileW
                val ty = (tileIdx / tilesAcross) * tileH
                val offset = tileOffsets[tileIdx].toInt()
                val byteCount = tileByteCounts[tileIdx].toInt()
                val tileSamples = unpackSamples(data, offset, byteCount, tileW * tileH * spp, bps, order)
                val copyW = min(tileW, width - tx)
                val copyH = min(tileH, height - ty)
                for (row in 0 until copyH) {
                    val srcStart = row * tileW * spp
                    val dstStart = ((ty + row) * width + tx) * spp
                    System.arraycopy(tileSamples, srcStart, out, dstStart, copyW * spp)
                }
            }
            return out
        }

        val stripOffsets = ifd.getLongArray(TAG_STRIP_OFFSETS)
            ?: throw IllegalArgumentException("Missing StripOffsets/TileOffsets in DNG")
        val stripByteCounts = ifd.getLongArray(TAG_STRIP_BYTE_COUNTS)
        val rowsPerStrip = ifd.getInt(TAG_ROWS_PER_STRIP) ?: height

        var dstRow = 0
        for (i in stripOffsets.indices) {
            val rowsThisStrip = min(rowsPerStrip, height - dstRow)
            if (rowsThisStrip <= 0) break
            val offset = stripOffsets[i].toInt()
            val expectedCount = rowsThisStrip * width * spp
            val byteCount = stripByteCounts?.getOrNull(i)?.toInt()
                ?: ((expectedCount * bps + 7) / 8)
            val stripSamples = unpackSamples(data, offset, byteCount, expectedCount, bps, order)
            System.arraycopy(stripSamples, 0, out, dstRow * width * spp, min(stripSamples.size, expectedCount))
            dstRow += rowsThisStrip
        }
        return out
    }

    private fun unpackSamples(
        data: ByteArray,
        offset: Int,
        byteCount: Int,
        sampleCount: Int,
        bps: Int,
        order: ByteOrder,
    ): ShortArray {
        val out = ShortArray(sampleCount)
        val safeEnd = (offset + byteCount).coerceAtMost(data.size)
        if (offset < 0 || offset >= safeEnd) return out

        when (bps) {
            16 -> {
                val available = (safeEnd - offset) / 2
                val n = min(sampleCount, available)
                if (order == ByteOrder.LITTLE_ENDIAN) {
                    var p = offset
                    for (i in 0 until n) {
                        val lo = data[p].toInt() and 0xFF
                        val hi = data[p + 1].toInt() and 0xFF
                        out[i] = ((hi shl 8) or lo).toShort()
                        p += 2
                    }
                } else {
                    var p = offset
                    for (i in 0 until n) {
                        val hi = data[p].toInt() and 0xFF
                        val lo = data[p + 1].toInt() and 0xFF
                        out[i] = ((hi shl 8) or lo).toShort()
                        p += 2
                    }
                }
            }
            8 -> {
                val n = min(sampleCount, safeEnd - offset)
                for (i in 0 until n) {
                    out[i] = (data[offset + i].toInt() and 0xFF).toShort()
                }
            }
            else -> {
                // Packed MSB-first bitstream (10, 12, 14-bit TIFF/DNG packing)
                var bitBuf = 0
                var bitsInBuf = 0
                var pos = offset
                val mask = (1 shl bps) - 1
                for (i in 0 until sampleCount) {
                    while (bitsInBuf < bps && pos < safeEnd) {
                        bitBuf = (bitBuf shl 8) or (data[pos].toInt() and 0xFF)
                        bitsInBuf += 8
                        pos++
                    }
                    if (bitsInBuf < bps) break
                    bitsInBuf -= bps
                    out[i] = ((bitBuf ushr bitsInBuf) and mask).toShort()
                }
            }
        }
        return out
    }

    // -----------------------------------------------------------------------
    // Lossless JPEG (ITU-T T.81 SOF3) Decoder for DNG Compression = 7
    // -----------------------------------------------------------------------
    private fun decodeLosslessJpeg(
        data: ByteArray,
        @Suppress("UNUSED_PARAMETER") buf: ByteBuffer,
        ifd: Ifd,
        width: Int,
        height: Int,
        spp: Int,
        @Suppress("UNUSED_PARAMETER") bps: Int,
    ): ShortArray {
        val out = ShortArray(width * height * spp)
        val tileW = ifd.getInt(TAG_TILE_WIDTH)
        val tileH = ifd.getInt(TAG_TILE_LENGTH)
        val tileOffsets = ifd.getLongArray(TAG_TILE_OFFSETS)
        val tileByteCounts = ifd.getLongArray(TAG_TILE_BYTE_COUNTS)

        if (tileW != null && tileH != null && tileOffsets != null && tileByteCounts != null) {
            val tilesAcross = (width + tileW - 1) / tileW
            for (tileIdx in tileOffsets.indices) {
                val tx = (tileIdx % tilesAcross) * tileW
                val ty = (tileIdx / tilesAcross) * tileH
                val offset = tileOffsets[tileIdx].toInt()
                val byteCount = tileByteCounts[tileIdx].toInt()
                val decoded = LjpegDecoder(data, offset, byteCount).decode()
                val dw = decoded.width
                val dh = decoded.height
                val dc = decoded.components
                // DNG frequently packs a Bayer tile as (tileW/2 x tileH) x 2 components OR (tileW/2 x tileH/2) x 4 components
                copyDecodedLjpegRegion(decoded.samples, dw, dh, dc, out, width, height, spp, tx, ty, tileW, tileH)
            }
            return out
        }

        val stripOffsets = ifd.getLongArray(TAG_STRIP_OFFSETS)
            ?: throw IllegalArgumentException("Missing StripOffsets/TileOffsets in compressed DNG")
        val stripByteCounts = ifd.getLongArray(TAG_STRIP_BYTE_COUNTS)
            ?: throw IllegalArgumentException("Missing StripByteCounts in compressed DNG")
        val rowsPerStrip = ifd.getInt(TAG_ROWS_PER_STRIP) ?: height

        var dstRow = 0
        for (i in stripOffsets.indices) {
            val rowsThisStrip = min(rowsPerStrip, height - dstRow)
            if (rowsThisStrip <= 0) break
            val offset = stripOffsets[i].toInt()
            val byteCount = stripByteCounts[i].toInt()
            val decoded = LjpegDecoder(data, offset, byteCount).decode()
            copyDecodedLjpegRegion(
                src = decoded.samples,
                srcW = decoded.width,
                srcH = decoded.height,
                srcComp = decoded.components,
                dst = out,
                dstW = width,
                dstH = height,
                dstSpp = spp,
                dx = 0,
                dy = dstRow,
                regionW = width,
                regionH = rowsThisStrip,
            )
            dstRow += rowsThisStrip
        }
        return out
    }

    private fun copyDecodedLjpegRegion(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        srcComp: Int,
        dst: ShortArray,
        dstW: Int,
        dstH: Int,
        dstSpp: Int,
        dx: Int,
        dy: Int,
        regionW: Int,
        regionH: Int,
    ) {
        if (dstSpp == 1 && srcComp == 2 && srcW * 2 == regionW) {
            // Interleaved 2-component Bayer row packing (most common Android/Canon/Adobe DNG layout!)
            val copyH = min(regionH, min(srcH, dstH - dy))
            for (y in 0 until copyH) {
                val srcRow = y * srcW * 2
                val dstRow = (dy + y) * dstW + dx
                val copyCols = min(srcW, (dstW - dx) / 2)
                for (x in 0 until copyCols) {
                    dst[dstRow + x * 2] = src[srcRow + x * 2].coerceIn(0, 65535).toShort()
                    dst[dstRow + x * 2 + 1] = src[srcRow + x * 2 + 1].coerceIn(0, 65535).toShort()
                }
            }
        } else if (dstSpp == 1 && srcComp == 4 && srcW * 2 == regionW && srcH * 2 == regionH) {
            // 2x2 quad Bayer component packing
            val copyH = min(srcH, (dstH - dy) / 2)
            val copyW = min(srcW, (dstW - dx) / 2)
            for (y in 0 until copyH) {
                val dstRow0 = (dy + y * 2) * dstW + dx
                val dstRow1 = (dy + y * 2 + 1) * dstW + dx
                val srcRow = y * srcW * 4
                for (x in 0 until copyW) {
                    val s = srcRow + x * 4
                    dst[dstRow0 + x * 2] = src[s].coerceIn(0, 65535).toShort()
                    dst[dstRow0 + x * 2 + 1] = src[s + 1].coerceIn(0, 65535).toShort()
                    dst[dstRow1 + x * 2] = src[s + 2].coerceIn(0, 65535).toShort()
                    dst[dstRow1 + x * 2 + 1] = src[s + 3].coerceIn(0, 65535).toShort()
                }
            }
        } else {
            // Direct pixel layout (1-comp Bayer or 3-comp LinearRaw RGB)
            val copyH = min(regionH, min(srcH, dstH - dy))
            val copyW = min(regionW, min(srcW, dstW - dx))
            val compCopy = min(srcComp, dstSpp)
            for (y in 0 until copyH) {
                val srcRow = y * srcW * srcComp
                val dstRow = (dy + y) * dstW * dstSpp + dx * dstSpp
                for (x in 0 until copyW) {
                    val sb = srcRow + x * srcComp
                    val db = dstRow + x * dstSpp
                    for (c in 0 until compCopy) {
                        dst[db + c] = src[sb + c].coerceIn(0, 65535).toShort()
                    }
                }
            }
        }
    }

    private class LjpegResult(
        val width: Int,
        val height: Int,
        val components: Int,
        val samples: IntArray,
    )

    private class HuffmanTable {
        val minCode = IntArray(17)
        val maxCode = IntArray(17) { -1 }
        val valPtr = IntArray(17)
        var huffVal = IntArray(0)

        fun build(counts: IntArray, values: IntArray) {
            huffVal = values
            var code = 0
            var k = 0
            for (len in 1..16) {
                if (counts[len] == 0) {
                    maxCode[len] = -1
                } else {
                    valPtr[len] = k
                    minCode[len] = code
                    code += counts[len]
                    maxCode[len] = code - 1
                    k += counts[len]
                }
                code = code shl 1
            }
        }
    }

    private class LjpegDecoder(
        private val data: ByteArray,
        private val start: Int,
        length: Int,
    ) {
        private val end = (start + length).coerceAtMost(data.size)
        private var pos = start
        private var bitBuf = 0
        private var bitCount = 0

        private var width = 0
        private var height = 0
        private var precision = 12
        private var numComp = 0
        private var compIds = IntArray(0)
        private var compDcTable = IntArray(0)
        private var restartInterval = 0
        private val tables = arrayOfNulls<HuffmanTable>(4)

        fun decode(): LjpegResult {
            if (readU16() != 0xFFD8) {
                throw IllegalArgumentException("Invalid Lossless JPEG stream (missing SOI)")
            }
            var predictorSel = 1
            var pointTransform = 0
            var foundSos = false

            while (pos < end - 1 && !foundSos) {
                val marker = readMarker()
                when (marker) {
                    0xFFC3 -> { // SOF3 (Lossless, Huffman)
                        val len = readU16()
                        precision = readU8()
                        height = readU16()
                        width = readU16()
                        numComp = readU8()
                        compIds = IntArray(numComp)
                        compDcTable = IntArray(numComp)
                        for (c in 0 until numComp) {
                            compIds[c] = readU8()
                            readU8() // sampling factors (usually 1x1)
                            readU8() // quant table selector (unused)
                        }
                        val expected = 8 + numComp * 3
                        if (len > expected) pos += (len - expected)
                    }
                    0xFFC4 -> { // DHT
                        val len = readU16()
                        val limit = (pos + len - 2).coerceAtMost(end)
                        while (pos < limit) {
                            val tcTh = readU8()
                            val th = tcTh and 0x0F
                            val counts = IntArray(17)
                            var total = 0
                            for (i in 1..16) {
                                counts[i] = readU8()
                                total += counts[i]
                            }
                            val vals = IntArray(total) { readU8() }
                            if (th in 0..3) {
                                tables[th] = HuffmanTable().apply { build(counts, vals) }
                            }
                        }
                    }
                    0xFFDD -> { // DRI
                        readU16() // length = 4
                        restartInterval = readU16()
                    }
                    0xFFDA -> { // SOS
                        readU16() // length
                        val ns = readU8()
                        for (i in 0 until ns) {
                            val id = readU8()
                            val tdTa = readU8()
                            val td = (tdTa ushr 4) and 0x0F
                            val idx = compIds.indexOf(id).takeIf { it >= 0 } ?: i
                            if (idx in compDcTable.indices) compDcTable[idx] = td
                        }
                        predictorSel = readU8()
                        readU8() // Se (ignored in lossless)
                        pointTransform = readU8() and 0x0F
                        foundSos = true
                    }
                    0xFFD9 -> break
                    else -> {
                        val len = readU16()
                        pos = (pos + len - 2).coerceAtMost(end)
                    }
                }
            }

            require(foundSos && width > 0 && height > 0 && numComp > 0) {
                "Unsupported or corrupted Lossless JPEG stream"
            }

            val samples = IntArray(width * height * numComp)
            val initPred = 1 shl (precision - pointTransform - 1).coerceAtLeast(0)
            var mcuCount = 0

            for (y in 0 until height) {
                for (x in 0 until width) {
                    if (restartInterval > 0 && mcuCount > 0 && mcuCount % restartInterval == 0) {
                        alignAndConsumeRestartMarker()
                    }
                    val restartHere = (restartInterval > 0 && mcuCount % restartInterval == 0)
                    val rowStart = y * width * numComp
                    val pxBase = rowStart + x * numComp

                    for (c in 0 until numComp) {
                        val table = tables[compDcTable[c].coerceIn(0, 3)]
                            ?: tables.firstNotNullOf { it }
                        val ssss = decodeHuff(table)
                        val diff = decodeDiff(ssss)

                        val pred = when {
                            restartHere || (x == 0 && y == 0) -> initPred
                            x == 0 -> samples[(y - 1) * width * numComp + c]
                            y == 0 -> samples[rowStart + (x - 1) * numComp + c]
                            else -> {
                                val ra = samples[rowStart + (x - 1) * numComp + c]
                                val rb = samples[(y - 1) * width * numComp + x * numComp + c]
                                val rc = samples[(y - 1) * width * numComp + (x - 1) * numComp + c]
                                predict(predictorSel, ra, rb, rc)
                            }
                        }
                        val value = (pred + diff) and 0xFFFF
                        samples[pxBase + c] = value
                    }
                    mcuCount++
                }
            }

            if (pointTransform > 0) {
                for (i in samples.indices) {
                    samples[i] = (samples[i] shl pointTransform) and 0xFFFF
                }
            }
            return LjpegResult(width, height, numComp, samples)
        }

        private fun predict(sel: Int, ra: Int, rb: Int, rc: Int): Int = when (sel) {
            1 -> ra
            2 -> rb
            3 -> rc
            4 -> ra + rb - rc
            5 -> ra + ((rb - rc) shr 1)
            6 -> rb + ((ra - rc) shr 1)
            7 -> (ra + rb) ushr 1
            else -> ra
        }

        private fun decodeHuff(table: HuffmanTable): Int {
            var code = 0
            for (len in 1..16) {
                code = (code shl 1) or readBit()
                val maxC = table.maxCode[len]
                if (maxC >= 0 && code <= maxC) {
                    val idx = table.valPtr[len] + (code - table.minCode[len])
                    return table.huffVal[idx]
                }
            }
            throw IllegalArgumentException("Invalid Huffman code in Lossless JPEG stream")
        }

        private fun decodeDiff(ssss: Int): Int {
            if (ssss == 0) return 0
            if (ssss == 16) return -32768 // ITU-T T.81 special modulo-2^16 case
            val bits = readBits(ssss)
            return if (bits < (1 shl (ssss - 1))) {
                bits - ((1 shl ssss) - 1)
            } else {
                bits
            }
        }

        private fun readBit(): Int {
            if (bitCount == 0) {
                refillByte()
            }
            bitCount--
            return (bitBuf ushr bitCount) and 1
        }

        private fun readBits(count: Int): Int {
            var v = 0
            for (i in 0 until count) {
                v = (v shl 1) or readBit()
            }
            return v
        }

        private fun refillByte() {
            if (pos >= end) {
                bitBuf = 0
                bitCount = 8
                return
            }
            var b = data[pos++].toInt() and 0xFF
            if (b == 0xFF) {
                while (pos < end) {
                    val next = data[pos++].toInt() and 0xFF
                    if (next == 0x00) {
                        b = 0xFF
                        break
                    } else if (next == 0xFF) {
                        continue
                    } else {
                        // Unexpected marker (e.g., RSTm or EOI) -> push back & feed zeros
                        pos -= 2
                        b = 0
                        break
                    }
                }
            }
            bitBuf = b
            bitCount = 8
        }

        private fun alignAndConsumeRestartMarker() {
            bitBuf = 0
            bitCount = 0
            while (pos < end - 1) {
                val b = data[pos].toInt() and 0xFF
                if (b == 0xFF) {
                    val next = data[pos + 1].toInt() and 0xFF
                    if (next in 0xD0..0xD7) {
                        pos += 2
                        return
                    }
                }
                pos++
            }
        }

        private fun readU8(): Int = if (pos < end) data[pos++].toInt() and 0xFF else 0

        private fun readU16(): Int {
            val hi = readU8()
            val lo = readU8()
            return (hi shl 8) or lo
        }

        private fun readMarker(): Int {
            var b = readU8()
            while (b != 0xFF && pos < end) b = readU8()
            while (b == 0xFF && pos < end) b = readU8()
            return 0xFF00 or b
        }
    }

    // -----------------------------------------------------------------------
    // TIFF IFD Parsing Helpers
    // -----------------------------------------------------------------------
    private class IfdEntry(
        val tag: Int,
        val type: Int,
        val count: Int,
        val rawValueBytes: ByteArray,
        val valueOffset: Long,
        val order: ByteOrder,
    ) {
        val totalBytes: Long get() = count.toLong() * typeSize(type)
    }

    private class Ifd(val entries: Map<Int, IfdEntry>, private val buf: ByteBuffer) {
        fun getInt(tag: Int): Int? {
            val e = entries[tag] ?: return null
            if (e.count <= 0) return null
            return readIntAt(e, 0)
        }

        fun getLong(tag: Int): Long? {
            val e = entries[tag] ?: return null
            if (e.count <= 0) return null
            return readLongAt(e, 0)
        }

        fun getIntArray(tag: Int): IntArray? {
            val e = entries[tag] ?: return null
            if (e.count <= 0) return null
            return IntArray(e.count) { i -> readIntAt(e, i) }
        }

        fun getLongArray(tag: Int): LongArray? {
            val e = entries[tag] ?: return null
            if (e.count <= 0) return null
            return LongArray(e.count) { i -> readLongAt(e, i) }
        }

        fun getFloatArray(b: ByteBuffer, tag: Int): FloatArray? {
            val e = entries[tag] ?: return null
            if (e.count <= 0) return null
            val out = FloatArray(e.count)
            val base = if (e.totalBytes <= 4) -1 else e.valueOffset.toInt()
            for (i in 0 until e.count) {
                out[i] = when (e.type) {
                    1 -> readByteVal(b, e, i).toFloat()
                    3 -> readShortVal(b, e, i).toFloat()
                    4 -> readUIntVal(b, e, i).toFloat()
                    5 -> { // RATIONAL
                        val o = (base + i * 8)
                        if (o < 0 || o + 8 > b.limit()) 0f else {
                            val num = (b.getInt(o).toLong() and 0xFFFFFFFFL).toDouble()
                            val den = (b.getInt(o + 4).toLong() and 0xFFFFFFFFL).toDouble()
                            if (den == 0.0) 0f else (num / den).toFloat()
                        }
                    }
                    10 -> { // SRATIONAL
                        val o = (base + i * 8)
                        if (o < 0 || o + 8 > b.limit()) 0f else {
                            val num = b.getInt(o).toDouble()
                            val den = b.getInt(o + 4).toDouble()
                            if (den == 0.0) 0f else (num / den).toFloat()
                        }
                    }
                    11 -> { // FLOAT
                        val o = if (base < 0) -1 else base + i * 4
                        if (o < 0) ByteBuffer.wrap(e.rawValueBytes).order(e.order).getFloat(0)
                        else if (o + 4 <= b.limit()) b.getFloat(o) else 0f
                    }
                    12 -> { // DOUBLE
                        val o = base + i * 8
                        if (base < 0 || o + 8 > b.limit()) 0f else b.getDouble(o).toFloat()
                    }
                    else -> readIntAt(e, i).toFloat()
                }
            }
            return out
        }

        fun getByteArray(b: ByteBuffer, tag: Int): ByteArray? {
            val e = entries[tag] ?: return null
            val out = ByteArray(e.count)
            if (e.totalBytes <= 4) {
                System.arraycopy(e.rawValueBytes, 0, out, 0, min(e.count, 4))
            } else {
                val o = e.valueOffset.toInt()
                if (o >= 0 && o + e.count <= b.limit()) {
                    b.duplicate().apply { position(o) }.get(out)
                }
            }
            return out
        }

        fun getString(b: ByteBuffer, tag: Int): String? {
            val raw = getByteArray(b, tag) ?: return null
            val len = raw.indexOf(0).takeIf { it >= 0 } ?: raw.size
            return String(raw, 0, len, Charsets.US_ASCII).trim()
        }

        private fun readIntAt(e: IfdEntry, idx: Int): Int = when (e.type) {
            1, 2, 7 -> readByteVal(buf, e, idx)
            3 -> readShortVal(buf, e, idx)
            4, 13 -> readUIntVal(buf, e, idx).toInt()
            8 -> readShortVal(buf, e, idx).toShort().toInt()
            9 -> {
                if (e.totalBytes <= 4) ByteBuffer.wrap(e.rawValueBytes).order(e.order).getInt(0)
                else buf.getInt(e.valueOffset.toInt() + idx * 4)
            }
            else -> readLongAt(e, idx).toInt()
        }

        private fun readLongAt(e: IfdEntry, idx: Int): Long = when (e.type) {
            1, 2, 7 -> readByteVal(buf, e, idx).toLong()
            3 -> readShortVal(buf, e, idx).toLong()
            4, 13 -> readUIntVal(buf, e, idx)
            else -> readUIntVal(buf, e, idx)
        }

        private fun readByteVal(b: ByteBuffer, e: IfdEntry, idx: Int): Int =
            if (e.totalBytes <= 4) e.rawValueBytes[idx].toInt() and 0xFF
            else b.get(e.valueOffset.toInt() + idx).toInt() and 0xFF

        private fun readShortVal(b: ByteBuffer, e: IfdEntry, idx: Int): Int =
            if (e.totalBytes <= 4) {
                ByteBuffer.wrap(e.rawValueBytes).order(e.order).getShort(idx * 2).toInt() and 0xFFFF
            } else {
                b.getShort(e.valueOffset.toInt() + idx * 2).toInt() and 0xFFFF
            }

        private fun readUIntVal(b: ByteBuffer, e: IfdEntry, idx: Int): Long =
            if (e.totalBytes <= 4) {
                ByteBuffer.wrap(e.rawValueBytes).order(e.order).getInt(0).toLong() and 0xFFFFFFFFL
            } else {
                b.getInt(e.valueOffset.toInt() + idx * 4).toLong() and 0xFFFFFFFFL
            }
    }

    private fun collectIfds(buf: ByteBuffer, offset: Long, depth: Int, out: MutableList<Ifd>) {
        if (depth > 4 || offset <= 0 || offset + 2 > buf.limit()) return
        val ifd = readIfd(buf, offset)
        out.add(ifd)

        // SubIFDs
        ifd.getLongArray(TAG_SUB_IFDS)?.forEach { subOff ->
            collectIfds(buf, subOff, depth + 1, out)
        }

        // Next chained IFD
        val count = buf.getShort(offset.toInt()).toInt() and 0xFFFF
        val nextPtrPos = offset.toInt() + 2 + count * 12
        if (nextPtrPos + 4 <= buf.limit()) {
            val nextOff = buf.getInt(nextPtrPos).toLong() and 0xFFFFFFFFL
            if (nextOff != 0L && nextOff != offset) {
                collectIfds(buf, nextOff, depth + 1, out)
            }
        }
    }

    private fun readIfd(buf: ByteBuffer, offset: Long): Ifd {
        val base = offset.toInt()
        val count = buf.getShort(base).toInt() and 0xFFFF
        val map = HashMap<Int, IfdEntry>(count)
        for (i in 0 until count) {
            val p = base + 2 + i * 12
            if (p + 12 > buf.limit()) break
            val tag = buf.getShort(p).toInt() and 0xFFFF
            val type = buf.getShort(p + 2).toInt() and 0xFFFF
            val cnt = buf.getInt(p + 4)
            val raw = ByteArray(4)
            buf.duplicate().apply { position(p + 8) }.get(raw)
            val valOff = buf.getInt(p + 8).toLong() and 0xFFFFFFFFL
            map[tag] = IfdEntry(tag, type, cnt, raw, valOff, buf.order())
        }
        return Ifd(map, buf)
    }

    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11, 13 -> 4
        5, 10, 12 -> 8
        else -> 1
    }

    private fun readMatrix3x3(ifd: Ifd, buf: ByteBuffer, tag: Int): FloatArray? {
        val arr = ifd.getFloatArray(buf, tag) ?: return null
        return if (arr.size >= 9) FloatArray(9) { arr[it] } else null
    }

    private fun expandBlackLevel4(raw: FloatArray): FloatArray = when {
        raw.size >= 4 -> floatArrayOf(raw[0], raw[1], raw[2], raw[3])
        raw.size == 1 -> floatArrayOf(raw[0], raw[0], raw[0], raw[0])
        raw.isNotEmpty() -> FloatArray(4) { raw[it % raw.size] }
        else -> floatArrayOf(0f, 0f, 0f, 0f)
    }

    private fun parseBayerPattern(bytes: ByteArray?): BayerPattern {
        if (bytes == null || bytes.size < 4) return BayerPattern.RGGB
        val c0 = bytes[0].toInt() and 0xFF
        val c1 = bytes[1].toInt() and 0xFF
        val c2 = bytes[2].toInt() and 0xFF
        val c3 = bytes[3].toInt() and 0xFF
        // TIFF CFA color IDs: 0=R, 1=G, 2=B
        return when {
            c0 == 0 && c1 == 1 && c2 == 1 && c3 == 2 -> BayerPattern.RGGB
            c0 == 1 && c1 == 0 && c2 == 2 && c3 == 1 -> BayerPattern.GRBG
            c0 == 1 && c1 == 2 && c2 == 0 && c3 == 1 -> BayerPattern.GBRG
            c0 == 2 && c1 == 1 && c2 == 1 && c3 == 0 -> BayerPattern.BGGR
            else -> BayerPattern.RGGB
        }
    }
}
