package com.example.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.example.nativebridge.BayerPattern
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

data class RawNindProgress(
    val completedTiles: Int,
    val totalTiles: Int,
    val providerLabel: String,
    val elapsedSec: Float,
) {
    val fraction: Float
        get() = if (totalTiles > 0) (completedTiles.toFloat() / totalTiles.toFloat()).coerceIn(0f, 1f) else 0f
}

data class RawNindResult(
    val denoisedDng: DngImage,
    val providerLabel: String,
    val tileSizeQuad: Int,
    val elapsedSec: Float,
)

/**
 * Tiled ONNX Runtime inference engine for Darktable's official RawNIND UtNet2 Bayer denoiser
 * (`model_bayer.onnx`, GPL-3.0).
 *
 * Pipeline matches `darktable-org/darktable-ai` exactly:
 *  1. Normalizes raw CFA samples using per-site `blackLevel` and `whiteLevel` -> `[0, 1]`
 *     (no white balance multipliers are applied before inference).
 *  2. Aligns any Bayer pattern (`RGGB`, `GRBG`, `GBRG`, `BGGR`) to canonical `RGGB` via exact
 *     `(phaseShiftX, phaseShiftY)` read offset with mirror padding at sensor borders.
 *  3. Packs 4-channel Bayer tensor `float32 [1, 4, T, T]` (`[R, G1, G2, B]`).
 *  4. Runs ONNX Runtime (`NNAPI` for MediaTek APU/GPU when enabled and supported, else XNNPACK/CPU).
 *  5. Receives 2x upsampled denoised camera RGB `float32 [1, 3, 2T, 2T]`.
 *  6. Applies scalar mean-matching gain correction (`matchMean`) per tile to preserve exposure.
 *  7. Blends overlapping tiles using a smooth raised-cosine (Hann) feather window directly in
 *     native-heap buffers to stay comfortably inside mobile RAM limits (e.g., Vivo T3 8 GB).
 *  8. Outputs a pre-WB 16-bit LinearRaw [DngImage] (`GL_RGBA16UI`) preserving original DNG
 *     white balance, color matrices, forward matrices, and EXIF metadata so RawCine's existing
 *     Develop sliders and JPEG / HDR10 / 16-bit DNG exporters work seamlessly on top.
 */
object RawNindDenoiser {

    private const val MAX_AI_LONG_EDGE = 4096 // Matches PhotoExporter max export edge; keeps RAM safe on 50 MP DNGs
    private const val DEFAULT_DYNAMIC_TILE = 256
    private const val MIN_GAIN_SCALE = 0.50f
    private const val MAX_GAIN_SCALE = 2.00f

    suspend fun denoiseDng(
        dng: DngImage,
        modelFile: File,
        useNnapi: Boolean,
        onProgress: (RawNindProgress) -> Unit,
    ): RawNindResult {
        require(!dng.isLinearRgb && dng.rawBayer16 != null) {
            "RawNIND Bayer denoising requires a CFA Bayer .dng (this image is already LinearRaw RGB)."
        }
        require(modelFile.exists() && modelFile.isFile) {
            "RawNIND model file not found. Download or import model_bayer.onnx first."
        }

        val startMs = System.currentTimeMillis()
        // Downsample ultra-high-res (e.g. 50 MP) sensor arrays to <= 4096 long edge preserving Bayer phase
        val workingDng = DngParser.downsampleForMaxSize(dng, MAX_AI_LONG_EDGE)
        val rawBuf = workingDng.rawBayer16
            ?: error("Missing Bayer buffer after preparing DNG")
        val width = workingDng.width and 1.inv()
        val height = workingDng.height and 1.inv()
        val quadW = width / 2
        val quadH = height / 2
        val rawShorts = rawBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { position(0) }.asShortBuffer()

        val (shiftX, shiftY) = bayerToRggbShift(workingDng.containerInfo.bayerPattern)
        val blackLevel = workingDng.frameInfo.blackLevel
        val whiteLevel = workingDng.frameInfo.whiteLevel

        val env = OrtEnvironment.getEnvironment()
        val (session, providerLabel) = createSession(env, modelFile, useNnapi)

        session.use { ortSession ->
            val inputName = ortSession.inputNames.firstOrNull()
                ?: error("ONNX model has no input tensor")
            val inputInfo = ortSession.inputInfo[inputName]?.info as? TensorInfo
            val declaredShape = inputInfo?.shape

            val tileW = if (declaredShape != null && declaredShape.size == 4 && declaredShape[3] > 0L) {
                declaredShape[3].toInt()
            } else {
                DEFAULT_DYNAMIC_TILE
            }
            val tileH = if (declaredShape != null && declaredShape.size == 4 && declaredShape[2] > 0L) {
                declaredShape[2].toInt()
            } else {
                DEFAULT_DYNAMIC_TILE
            }

            // Detect overlap margin in quad-pixels (e.g. 64 for 512 tile, 32 for 256 tile)
            val overlapX = (tileW / 8).coerceIn(16, 64).coerceAtMost(tileW / 4)
            val overlapY = (tileH / 8).coerceIn(16, 64).coerceAtMost(tileH / 4)
            val stepX = (tileW - overlapX).coerceAtLeast(16)
            val stepY = (tileH - overlapY).coerceAtLeast(16)

            val tileOriginsX = computeTileOrigins(quadW, tileW, stepX)
            val tileOriginsY = computeTileOrigins(quadH, tileH, stepY)
            val totalTiles = tileOriginsX.size * tileOriginsY.size

            val outTileW = tileW * 2
            val outTileH = tileH * 2
            val outOverlapX = overlapX * 2
            val outOverlapY = overlapY * 2

            // Precompute 1D feather ramps for seamless overlapping tile reconstruction
            val featherX = buildFeatherWeights(outTileW, outOverlapX)
            val featherY = buildFeatherWeights(outTileH, outOverlapY)

            // Native-heap float accumulation buffers (avoids Java heap OOM on 12–16 MP stills)
            val pixelCount = width * height
            val accumRgbBuf = ByteBuffer.allocateDirect(pixelCount * 3 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            val accumWeightBuf = ByteBuffer.allocateDirect(pixelCount * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()

            val inputPlaneSize = tileW * tileH
            val inputBuffer = ByteBuffer.allocateDirect(4 * inputPlaneSize * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            val inputArray = FloatArray(4 * inputPlaneSize)
            val inputShape = longArrayOf(1L, 4L, tileH.toLong(), tileW.toLong())

            val outPlaneSize = outTileW * outTileH
            val outArray = FloatArray(3 * outPlaneSize)

            val rOff = 0
            val g1Off = inputPlaneSize
            val g2Off = inputPlaneSize * 2
            val bOff = inputPlaneSize * 3

            val outROff = 0
            val outGOff = outPlaneSize
            val outBOff = outPlaneSize * 2

            var completed = 0
            onProgress(RawNindProgress(0, totalTiles, providerLabel, 0f))

            for ((iy, qy0) in tileOriginsY.withIndex()) {
                for ((ix, qx0) in tileOriginsX.withIndex()) {
                    currentCoroutineContext().ensureActive()

                    var inSum = 0.0
                    var inValidCount = 0

                    // 1. Pack 4-channel RGGB Bayer quad tile with mirror boundary padding
                    for (ty in 0 until tileH) {
                        val srcQy = qy0 + ty
                        val validY = srcQy in 0 until quadH
                        val clampedQy = mirrorIndex(srcQy, quadH)
                        val sy0 = mirrorIndex(clampedQy * 2 + shiftY, height)
                        val sy1 = mirrorIndex(clampedQy * 2 + 1 + shiftY, height)
                        val rowBase = ty * tileW

                        for (tx in 0 until tileW) {
                            val srcQx = qx0 + tx
                            val clampedQx = mirrorIndex(srcQx, quadW)
                            val sx0 = mirrorIndex(clampedQx * 2 + shiftX, width)
                            val sx1 = mirrorIndex(clampedQx * 2 + 1 + shiftX, width)

                            val rVal = sampleNorm(rawShorts, width, sx0, sy0, blackLevel, whiteLevel)
                            val g1Val = sampleNorm(rawShorts, width, sx1, sy0, blackLevel, whiteLevel)
                            val g2Val = sampleNorm(rawShorts, width, sx0, sy1, blackLevel, whiteLevel)
                            val bVal = sampleNorm(rawShorts, width, sx1, sy1, blackLevel, whiteLevel)

                            val idx = rowBase + tx
                            inputArray[rOff + idx] = rVal
                            inputArray[g1Off + idx] = g1Val
                            inputArray[g2Off + idx] = g2Val
                            inputArray[bOff + idx] = bVal

                            if (validY && srcQx in 0 until quadW) {
                                inSum += (rVal + g1Val + g2Val + bVal)
                                inValidCount += 4
                            }
                        }
                    }

                    inputBuffer.position(0)
                    inputBuffer.put(inputArray)
                    inputBuffer.position(0)

                    // 2. Run ONNX Runtime inference on tile
                    var actualOutW = outTileW
                    var actualOutH = outTileH
                    OnnxTensor.createTensor(env, inputBuffer, inputShape).use { inTensor ->
                        ortSession.run(mapOf(inputName to inTensor)).use { results ->
                            val outTensor = results[0] as? OnnxTensor
                                ?: error("Unexpected output tensor type from RawNIND model")
                            val outInfo = outTensor.info
                            if (outInfo.shape.size == 4) {
                                actualOutH = outInfo.shape[2].toInt()
                                actualOutW = outInfo.shape[3].toInt()
                            }
                            val outBuf: FloatBuffer = outTensor.floatBuffer
                            outBuf.position(0)
                            val expectedCount = 3 * actualOutW * actualOutH
                            if (expectedCount == outArray.size) {
                                outBuf.get(outArray)
                            } else {
                                error("Unexpected RawNIND output size: ${outActualDesc(outInfo.shape)} (expected 1x3x${outTileH}x${outTileW})")
                            }
                        }
                    }

                    // 3. Mean-matching scalar gain calibration (`matchMean`) across valid interior
                    var outSum = 0.0
                    var outValidCount = 0
                    val dxBase = qx0 * 2 + shiftX
                    val dyBase = qy0 * 2 + shiftY
                    for (oy in 0 until outTileH) {
                        val dstY = dyBase + oy
                        if (dstY !in 0 until height) continue
                        val oRow = oy * outTileW
                        for (ox in 0 until outTileW) {
                            val dstX = dxBase + ox
                            if (dstX !in 0 until width) continue
                            val oi = oRow + ox
                            outSum += (outArray[outROff + oi] + outArray[outGOff + oi] + outArray[outBOff + oi])
                            outValidCount += 3
                        }
                    }
                    val inMean = if (inValidCount > 0) (inSum / inValidCount).toFloat() else 0f
                    val outMean = if (outValidCount > 0) (outSum / outValidCount).toFloat() else 0f
                    val gainScale = if (inMean > 1e-4f && outMean > 1e-4f) {
                        (inMean / outMean).coerceIn(MIN_GAIN_SCALE, MAX_GAIN_SCALE)
                    } else {
                        1.0f
                    }

                    // 4. Feather-blend output tile back into sensor geometry coordinates
                    val isLeftEdge = ix == 0
                    val isRightEdge = ix == tileOriginsX.lastIndex
                    val isTopEdge = iy == 0
                    val isBottomEdge = iy == tileOriginsY.lastIndex

                    for (oy in 0 until outTileH) {
                        val dstY = dyBase + oy
                        if (dstY !in 0 until height) continue
                        val wy = when {
                            isTopEdge && oy < outOverlapY -> 1f
                            isBottomEdge && oy >= outTileH - outOverlapY -> 1f
                            else -> featherY[oy]
                        }
                        val oRow = oy * outTileW
                        val dstRow = dstY * width

                        for (ox in 0 until outTileW) {
                            val dstX = dxBase + ox
                            if (dstX !in 0 until width) continue
                            val wx = when {
                                isLeftEdge && ox < outOverlapX -> 1f
                                isRightEdge && ox >= outTileW - outOverlapX -> 1f
                                else -> featherX[ox]
                            }
                            val w = max(1e-4f, wx * wy)
                            val oi = oRow + ox
                            val r = (outArray[outROff + oi] * gainScale).coerceIn(0f, 1f)
                            val g = (outArray[outGOff + oi] * gainScale).coerceIn(0f, 1f)
                            val b = (outArray[outBOff + oi] * gainScale).coerceIn(0f, 1f)

                            val pIdx = dstRow + dstX
                            val rgbIdx = pIdx * 3
                            accumRgbBuf.put(rgbIdx, accumRgbBuf.get(rgbIdx) + r * w)
                            accumRgbBuf.put(rgbIdx + 1, accumRgbBuf.get(rgbIdx + 1) + g * w)
                            accumRgbBuf.put(rgbIdx + 2, accumRgbBuf.get(rgbIdx + 2) + b * w)
                            accumWeightBuf.put(pIdx, accumWeightBuf.get(pIdx) + w)
                        }
                    }

                    completed++
                    val elapsed = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
                    onProgress(RawNindProgress(completed, totalTiles, providerLabel, elapsed))
                }
            }

            // 5. Normalize accumulated floats -> GL_RGBA16UI direct buffer (pre-WB camera RGB)
            val rgba16Buf = ByteBuffer.allocateDirect(pixelCount * 8).order(ByteOrder.LITTLE_ENDIAN)
            val outShorts = rgba16Buf.asShortBuffer()
            for (p in 0 until pixelCount) {
                val wSum = accumWeightBuf.get(p)
                val rgbIdx = p * 3
                val invW = if (wSum > 1e-6f) 1f / wSum else 0f
                val r = (accumRgbBuf.get(rgbIdx) * invW).coerceIn(0f, 1f)
                val g = (accumRgbBuf.get(rgbIdx + 1) * invW).coerceIn(0f, 1f)
                val b = (accumRgbBuf.get(rgbIdx + 2) * invW).coerceIn(0f, 1f)
                outShorts.put((r * 65535f + 0.5f).toInt().toShort())
                outShorts.put((g * 65535f + 0.5f).toInt().toShort())
                outShorts.put((b * 65535f + 0.5f).toInt().toShort())
                outShorts.put(65535.toShort())
            }
            rgba16Buf.position(0)

            // If shiftX or shiftY was 1, edge pixel row/col of original sensor may have zero weight —
            // fill any single-pixel border gaps by copying their nearest valid interior neighbor.
            if (shiftX != 0 || shiftY != 0) {
                fillShiftedBorder(outShorts, accumWeightBuf, width, height)
            }

            val denoisedDng = workingDng.copy(
                containerInfo = workingDng.containerInfo.copy(
                    blackLevel = floatArrayOf(0f, 0f, 0f, 0f),
                    whiteLevel = 65535f,
                ),
                frameInfo = workingDng.frameInfo.copy(
                    rowStrideBytes = width * 8,
                    blackLevel = floatArrayOf(0f, 0f, 0f, 0f),
                    whiteLevel = 65535f,
                ),
                rawBayer16 = null,
                linearRgb16 = rgba16Buf,
                metadata = workingDng.metadata.copy(isLinearRgb = true),
            )

            val totalElapsed = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
            return RawNindResult(
                denoisedDng = denoisedDng,
                providerLabel = providerLabel,
                tileSizeQuad = tileW,
                elapsedSec = totalElapsed,
            )
        }
    }

    private fun createSession(
        env: OrtEnvironment,
        modelFile: File,
        useNnapi: Boolean,
    ): Pair<OrtSession, String> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        if (useNnapi) {
            try {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(threads)
                    addNnapi()
                }
                return env.createSession(modelFile.absolutePath, opts) to "NNAPI (APU/GPU)"
            } catch (_: Throwable) {
                // MediaTek / OEM NNAPI drivers can reject specific ops; safely fall back to CPU/XNNPACK
            }
        }
        val cpuOpts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
        }
        return env.createSession(modelFile.absolutePath, cpuOpts) to "CPU (${threads}T)"
    }

    private fun bayerToRggbShift(pattern: BayerPattern): Pair<Int, Int> = when (pattern) {
        BayerPattern.RGGB, BayerPattern.UNKNOWN -> 0 to 0
        BayerPattern.GRBG -> 1 to 0
        BayerPattern.GBRG -> 0 to 1
        BayerPattern.BGGR -> 1 to 1
    }

    private fun sampleNorm(
        rawShorts: java.nio.ShortBuffer,
        width: Int,
        sx: Int,
        sy: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
    ): Float {
        val rawVal = (rawShorts.get(sy * width + sx).toInt() and 0xFFFF).toFloat()
        val blPhase = (sx and 1) or ((sy and 1) shl 1)
        val bl = blackLevel.getOrElse(blPhase) { 0f }
        val denom = max(whiteLevel - bl, 1f)
        return ((rawVal - bl) / denom).coerceIn(0f, 1f)
    }

    private fun mirrorIndex(i: Int, size: Int): Int {
        if (size <= 1) return 0
        var v = i
        if (v < 0) v = -v
        val period = (size - 1) * 2
        v %= period
        if (v >= size) v = period - v
        return v.coerceIn(0, size - 1)
    }

    private fun computeTileOrigins(totalSize: Int, tileSize: Int, step: Int): List<Int> {
        if (totalSize <= tileSize) {
            // Center image inside a single padded tile for cleanest mirror borders
            return listOf(-(tileSize - totalSize) / 2)
        }
        val origins = ArrayList<Int>()
        var pos = 0
        while (pos + tileSize < totalSize) {
            origins.add(pos)
            pos += step
        }
        val last = totalSize - tileSize
        if (origins.isEmpty() || origins.last() != last) {
            origins.add(last)
        }
        return origins
    }

    private fun buildFeatherWeights(size: Int, overlap: Int): FloatArray {
        val weights = FloatArray(size) { 1f }
        if (overlap <= 0) return weights
        val ramp = min(overlap, size / 2)
        for (i in 0 until ramp) {
            val t = (i + 0.5f) / ramp.toFloat()
            val w = (0.5f - 0.5f * cos(t * PI)).toFloat().coerceAtLeast(0.01f)
            weights[i] = w
            weights[size - 1 - i] = w
        }
        return weights
    }

    private fun fillShiftedBorder(
        outShorts: java.nio.ShortBuffer,
        accumWeight: FloatBuffer,
        width: Int,
        height: Int,
    ) {
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = y * width + x
                if (accumWeight.get(p) <= 1e-6f) {
                    val nx = x.coerceIn(1, (width - 2).coerceAtLeast(0))
                    val ny = y.coerceIn(1, (height - 2).coerceAtLeast(0))
                    val np = (ny * width + nx) * 4
                    val dp = p * 4
                    outShorts.put(dp, outShorts.get(np))
                    outShorts.put(dp + 1, outShorts.get(np + 1))
                    outShorts.put(dp + 2, outShorts.get(np + 2))
                    outShorts.put(dp + 3, 65535.toShort())
                }
            }
        }
    }

    private fun outActualDesc(shape: LongArray): String = shape.joinToString("x")
}
