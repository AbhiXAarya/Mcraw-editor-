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
import java.nio.ShortBuffer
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
 * Memory-efficient tiled ONNX Runtime inference engine for Darktable's official RawNIND
 * UtNet2 Bayer denoiser (`model_bayer.onnx`, GPL-3.0).
 *
 * Eliminates full-frame float accumulation buffers (`accumRgb` + `accumWeight`, previously ~192 MB
 * at 4096×3072) by feather-blending overlapping tiles directly into the single output `GL_RGBA16UI`
 * buffer using exact neighbor-overlap spans and the alpha channel as a zero-overhead written mask.
 */
object RawNindDenoiser {

    private const val MAX_AI_LONG_EDGE_LARGE_HEAP = 4096 // ~96 MB RGBA16 at 4:3
    private const val MAX_AI_LONG_EDGE_COMPACT_HEAP = 3072
    private const val LARGE_HEAP_THRESHOLD_BYTES = 380L * 1024L * 1024L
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
        val maxHeap = Runtime.getRuntime().maxMemory()
        val maxLongEdge = if (maxHeap >= LARGE_HEAP_THRESHOLD_BYTES) {
            MAX_AI_LONG_EDGE_LARGE_HEAP
        } else {
            MAX_AI_LONG_EDGE_COMPACT_HEAP
        }

        // Downsample ultra-high-res (e.g. 50 MP) sensor arrays preserving exact Bayer phase
        val workingDng = DngParser.downsampleForMaxSize(dng, maxLongEdge)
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

            // Nominal overlap margin in quad-pixels (64 for 512 tile, 32 for 256 tile)
            val overlapX = (tileW / 8).coerceIn(16, 64).coerceAtMost(tileW / 4)
            val overlapY = (tileH / 8).coerceIn(16, 64).coerceAtMost(tileH / 4)
            val stepX = (tileW - overlapX).coerceAtLeast(16)
            val stepY = (tileH - overlapY).coerceAtLeast(16)

            val tileOriginsX = computeTileOrigins(quadW, tileW, stepX)
            val tileOriginsY = computeTileOrigins(quadH, tileH, stepY)
            val totalTiles = tileOriginsX.size * tileOriginsY.size

            val outTileW = tileW * 2
            val outTileH = tileH * 2

            // Single direct RGBA16UI output buffer — no 192 MB float accumulator buffers needed.
            // Alpha = 0 marks untouched pixels; alpha = 65535 marks pixels already written by a tile.
            val pixelCount = width * height
            val rgba16Buf = allocateRgba16Buffer(pixelCount)
            val outShorts = rgba16Buf.asShortBuffer()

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
                val prevTileEndY = if (iy > 0) (tileOriginsY[iy - 1] + tileH) * 2 + shiftY else 0
                val curDyBase = qy0 * 2 + shiftY
                val topOverlapPx = if (iy > 0) (prevTileEndY - curDyBase).coerceIn(0, outTileH) else 0

                for ((ix, qx0) in tileOriginsX.withIndex()) {
                    currentCoroutineContext().ensureActive()

                    val prevTileEndX = if (ix > 0) (tileOriginsX[ix - 1] + tileW) * 2 + shiftX else 0
                    val curDxBase = qx0 * 2 + shiftX
                    val leftOverlapPx = if (ix > 0) (prevTileEndX - curDxBase).coerceIn(0, outTileW) else 0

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
                    OnnxTensor.createTensor(env, inputBuffer, inputShape).use { inTensor ->
                        ortSession.run(mapOf(inputName to inTensor)).use { results ->
                            val outTensor = results[0] as? OnnxTensor
                                ?: error("Unexpected output tensor type from RawNIND model")
                            val outInfo = outTensor.info
                            val actualOutH = if (outInfo.shape.size == 4) outInfo.shape[2].toInt() else outTileH
                            val actualOutW = if (outInfo.shape.size == 4) outInfo.shape[3].toInt() else outTileW
                            val outBuf: FloatBuffer = outTensor.floatBuffer
                            outBuf.position(0)
                            val expectedCount = 3 * actualOutW * actualOutH
                            if (expectedCount == outArray.size) {
                                outBuf.get(outArray)
                            } else {
                                error(
                                    "Unexpected RawNIND output size: ${outActualDesc(outInfo.shape)} " +
                                        "(expected 1x3x${outTileH}x${outTileW})",
                                )
                            }
                        }
                    }

                    // 3. Mean-matching scalar gain calibration (`matchMean`) across valid interior
                    var outSum = 0.0
                    var outValidCount = 0
                    for (oy in 0 until outTileH) {
                        val dstY = curDyBase + oy
                        if (dstY !in 0 until height) continue
                        val oRow = oy * outTileW
                        for (ox in 0 until outTileW) {
                            val dstX = curDxBase + ox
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

                    // 4. Write & cosine feather-blend directly into RGBA16UI buffer in-place
                    for (oy in 0 until outTileH) {
                        val dstY = curDyBase + oy
                        if (dstY !in 0 until height) continue
                        val wy = if (topOverlapPx > 0 && oy < topOverlapPx) {
                            cosineRamp((oy + 0.5f) / topOverlapPx.toFloat())
                        } else {
                            1f
                        }
                        val oRow = oy * outTileW
                        val dstRow = dstY * width

                        for (ox in 0 until outTileW) {
                            val dstX = curDxBase + ox
                            if (dstX !in 0 until width) continue
                            val wx = if (leftOverlapPx > 0 && ox < leftOverlapPx) {
                                cosineRamp((ox + 0.5f) / leftOverlapPx.toFloat())
                            } else {
                                1f
                            }

                            val oi = oRow + ox
                            val curR = (outArray[outROff + oi] * gainScale).coerceIn(0f, 1f) * 65535f
                            val curG = (outArray[outGOff + oi] * gainScale).coerceIn(0f, 1f) * 65535f
                            val curB = (outArray[outBOff + oi] * gainScale).coerceIn(0f, 1f) * 65535f

                            val dp = (dstRow + dstX) * 4
                            val blend = min(wx, wy)
                            if (blend < 0.9999f && outShorts.get(dp + 3).toInt() != 0) {
                                val prevR = (outShorts.get(dp).toInt() and 0xFFFF).toFloat()
                                val prevG = (outShorts.get(dp + 1).toInt() and 0xFFFF).toFloat()
                                val prevB = (outShorts.get(dp + 2).toInt() and 0xFFFF).toFloat()
                                val invB = 1f - blend
                                outShorts.put(dp, (prevR * invB + curR * blend + 0.5f).toInt().coerceIn(0, 65535).toShort())
                                outShorts.put(dp + 1, (prevG * invB + curG * blend + 0.5f).toInt().coerceIn(0, 65535).toShort())
                                outShorts.put(dp + 2, (prevB * invB + curB * blend + 0.5f).toInt().coerceIn(0, 65535).toShort())
                            } else {
                                outShorts.put(dp, (curR + 0.5f).toInt().coerceIn(0, 65535).toShort())
                                outShorts.put(dp + 1, (curG + 0.5f).toInt().coerceIn(0, 65535).toShort())
                                outShorts.put(dp + 2, (curB + 0.5f).toInt().coerceIn(0, 65535).toShort())
                            }
                            outShorts.put(dp + 3, 65535.toShort())
                        }
                    }

                    completed++
                    val elapsed = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
                    onProgress(RawNindProgress(completed, totalTiles, providerLabel, elapsed))
                }
            }

            // Fill any 1-pixel border gaps caused by GRBG/GBRG/BGGR phase shift
            if (shiftX != 0 || shiftY != 0) {
                fillShiftedBorderEdges(outShorts, width, height)
            }
            rgba16Buf.position(0)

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

    private fun allocateRgba16Buffer(pixelCount: Int): ByteBuffer {
        val totalBytes = pixelCount.toLong() * 8L
        require(totalBytes <= Int.MAX_VALUE) {
            "Image is too large for in-memory RAW denoising (${totalBytes / (1024 * 1024)} MB)"
        }
        return try {
            ByteBuffer.allocateDirect(totalBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        } catch (oom: OutOfMemoryError) {
            throw IllegalStateException(
                "Not enough memory to allocate ${totalBytes / (1024 * 1024)} MB output buffer. " +
                    "Close background apps and try again.",
                oom,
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
        rawShorts: ShortBuffer,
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

    private fun cosineRamp(t: Float): Float =
        (0.5f - 0.5f * cos(t.coerceIn(0f, 1f) * PI)).toFloat()

    private fun fillShiftedBorderEdges(
        outShorts: ShortBuffer,
        width: Int,
        height: Int,
    ) {
        if (width < 2 || height < 2) return
        // Only check the 1-pixel outer border rows and columns
        for (x in 0 until width) {
            copyIfUntouched(outShorts, width, x, 0, x.coerceIn(1, width - 2), 1)
            copyIfUntouched(outShorts, width, x, height - 1, x.coerceIn(1, width - 2), height - 2)
        }
        for (y in 0 until height) {
            copyIfUntouched(outShorts, width, 0, y, 1, y.coerceIn(1, height - 2))
            copyIfUntouched(outShorts, width, width - 1, y, width - 2, y.coerceIn(1, height - 2))
        }
    }

    private fun copyIfUntouched(
        outShorts: ShortBuffer,
        width: Int,
        x: Int,
        y: Int,
        srcX: Int,
        srcY: Int,
    ) {
        val dp = (y * width + x) * 4
        if (outShorts.get(dp + 3).toInt() != 0) return
        val sp = (srcY * width + srcX) * 4
        outShorts.put(dp, outShorts.get(sp))
        outShorts.put(dp + 1, outShorts.get(sp + 1))
        outShorts.put(dp + 2, outShorts.get(sp + 2))
        outShorts.put(dp + 3, 65535.toShort())
    }

    private fun outActualDesc(shape: LongArray): String = shape.joinToString("x")
}
