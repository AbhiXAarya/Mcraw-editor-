package com.example.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import com.example.nativebridge.BayerPattern
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.EnumSet
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

enum class RawNindAccelMode(val shortLabel: String) {
    /** ARM64 NEON/dotprod accelerated XNNPACK backend — fastest & most reliable on Vivo T3 / Dimensity 7200. */
    XNNPACK_FAST("Auto (XNNPACK)"),
    /** Portable CPU-only with BASIC_OPT and no memory arena — lowest peak RAM & maximum compatibility. */
    CPU_SAFE("CPU Safe"),
    /** Experimental Android NNAPI with CPU_DISABLED fail-fast + automatic fallback to XNNPACK/CPU. */
    NNAPI_EXP("NNAPI (Beta)"),
}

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
 * Key stability fixes for mobile devices (including Vivo T3 / MediaTek Dimensity 7200):
 *  - Uses XNNPACK (`addXnnpack`) as the default Auto backend instead of bare `addNnapi()`,
 *    which stalls/hangs in MediaTek NNAPI compilation on `512×512 → 1024×1024` UtNet2 graphs.
 *  - Disables ONNX Runtime's CPU memory arena & pattern pre-allocation and uses `BASIC_OPT`
 *    so peak RAM stays far lower on large `512×512` tiles.
 *  - Uses `NNAPIFlags.CPU_DISABLED` when NNAPI (Beta) is selected so unsupported ops fail fast
 *    and fall back cleanly to XNNPACK/CPU instead of hanging at 0%.
 *  - Eliminates separate 192 MB float accumulation buffers by feather-blending directly into
 *    the single output `GL_RGBA16UI` buffer.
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
        accelMode: RawNindAccelMode,
        onStatus: (String) -> Unit = {},
        onProgress: (RawNindProgress) -> Unit,
    ): RawNindResult {
        require(!dng.isLinearRgb && dng.rawBayer16 != null) {
            "RawNIND Bayer denoising requires a CFA Bayer .dng (this image is already LinearRaw RGB)."
        }
        require(modelFile.exists() && modelFile.isFile && modelFile.length() > 1024L) {
            "RawNIND model file is missing or incomplete (${modelFile.length()} bytes). Re-download model_bayer.onnx."
        }

        val startMs = System.currentTimeMillis()
        val maxHeap = Runtime.getRuntime().maxMemory()
        val maxLongEdge = if (maxHeap >= LARGE_HEAP_THRESHOLD_BYTES) {
            MAX_AI_LONG_EDGE_LARGE_HEAP
        } else {
            MAX_AI_LONG_EDGE_COMPACT_HEAP
        }

        onStatus("Preparing Bayer RAW tiles...")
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

        onStatus("Loading model (${accelMode.shortLabel})...")
        val env = try {
            OrtEnvironment.getEnvironment()
        } catch (t: Throwable) {
            throw IllegalStateException("[ORT Init] Failed to start ONNX Runtime: ${t.message}", t)
        }

        val (session, providerLabel) = createSession(env, modelFile, accelMode, onStatus)

        session.use { ortSession ->
            val inputName = ortSession.inputNames.firstOrNull()
                ?: error("[Model] ONNX model has no input tensor")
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

            onStatus("Allocating ${width}×${height} output buffer...")
            val pixelCount = width * height
            val rgba16Buf = allocateRgba16Buffer(pixelCount)
            val outShorts = rgba16Buf.asShortBuffer()

            val inputPlaneSize = tileW * tileH
            val inputBuffer = try {
                ByteBuffer.allocateDirect(4 * inputPlaneSize * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
            } catch (oom: OutOfMemoryError) {
                throw IllegalStateException("[Buffer Alloc] Out of memory allocating input tile buffer (${tileW}×${tileH}).", oom)
            }
            val inputArray = FloatArray(4 * inputPlaneSize)
            val inputShape = longArrayOf(1L, 4L, tileH.toLong(), tileW.toLong())

            val outPlaneSize = outTileW * outTileH
            val outArray = try {
                FloatArray(3 * outPlaneSize)
            } catch (oom: OutOfMemoryError) {
                throw IllegalStateException("[Buffer Alloc] Out of memory allocating output tile buffer (${outTileW}×${outTileH}).", oom)
            }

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
                    try {
                        OnnxTensor.createTensor(env, inputBuffer, inputShape).use { inTensor ->
                            ortSession.run(mapOf(inputName to inTensor)).use { results ->
                                val outTensor = results[0] as? OnnxTensor
                                    ?: error("[Output] Unexpected output tensor type from RawNIND model")
                                val outInfo = outTensor.info
                                val actualOutH = if (outInfo.shape.size == 4) outInfo.shape[2].toInt() else outTileH
                                val actualOutW = if (outInfo.shape.size == 4) outInfo.shape[3].toInt() else outTileW
                                val expectedCount = 3 * actualOutW * actualOutH
                                val outBuf: FloatBuffer = outTensor.floatBuffer
                                    ?: error("[Output] Model output tensor is not float32 (type=${outInfo.type})")
                                outBuf.position(0)
                                if (expectedCount == outArray.size && outBuf.remaining() >= expectedCount) {
                                    outBuf.get(outArray, 0, expectedCount)
                                } else {
                                    error(
                                        "[Output Shape] Got ${outActualDesc(outInfo.shape)} (${outBuf.remaining()} floats), " +
                                            "expected 1x3x${outTileH}x${outTileW} (${outArray.size} floats).",
                                    )
                                }
                            }
                        }
                    } catch (e: OrtException) {
                        throw IllegalStateException(
                            "[Inference ${completed + 1}/$totalTiles · $providerLabel] ${e.message}",
                            e,
                        )
                    } catch (oom: OutOfMemoryError) {
                        throw IllegalStateException(
                            "[Inference ${completed + 1}/$totalTiles] Out of memory on $providerLabel. " +
                                "Try CPU Safe mode or close background apps.",
                            oom,
                        )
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
            "[Buffer Alloc] Image is too large for in-memory RAW denoising (${totalBytes / (1024 * 1024)} MB)"
        }
        return try {
            ByteBuffer.allocateDirect(totalBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        } catch (oom: OutOfMemoryError) {
            throw IllegalStateException(
                "[Buffer Alloc] Not enough memory for ${totalBytes / (1024 * 1024)} MB output buffer. " +
                    "Close background apps and try again.",
                oom,
            )
        }
    }

    private fun createSession(
        env: OrtEnvironment,
        modelFile: File,
        accelMode: RawNindAccelMode,
        onStatus: (String) -> Unit,
    ): Pair<OrtSession, String> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        // 1. Try NNAPI (fail-fast with CPU_DISABLED so MediaTek HAL doesn't hang on mixed partitions)
        if (accelMode == RawNindAccelMode.NNAPI_EXP) {
            onStatus("Loading NNAPI session (Beta)...")
            try {
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    setCPUArenaAllocator(false)
                    setMemoryPatternOptimization(false)
                    setIntraOpNumThreads(threads)
                    addNnapi(EnumSet.of(NNAPIFlags.CPU_DISABLED, NNAPIFlags.USE_FP16))
                }
                return env.createSession(modelFile.absolutePath, opts) to "NNAPI (FP16)"
            } catch (_: Throwable) {
                onStatus("NNAPI unavailable, falling back to XNNPACK...")
            }
        }

        // 2. XNNPACK ARM64 NEON/dotprod accelerated execution provider (default recommended for mobile)
        if (accelMode == RawNindAccelMode.XNNPACK_FAST || accelMode == RawNindAccelMode.NNAPI_EXP) {
            onStatus("Loading XNNPACK (${threads}T)...")
            try {
                val xnnOpts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    setCPUArenaAllocator(false)
                    setMemoryPatternOptimization(false)
                    setIntraOpNumThreads(1)
                    addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
                return env.createSession(modelFile.absolutePath, xnnOpts) to "XNNPACK (${threads}T)"
            } catch (_: Throwable) {
                onStatus("XNNPACK unavailable, falling back to CPU Safe...")
            }
        }

        // 3. Guaranteed low-RAM CPU Safe fallback (BASIC_OPT, no memory arena)
        onStatus("Loading CPU Safe (${threads}T)...")
        try {
            val cpuOpts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                setIntraOpNumThreads(threads)
            }
            return env.createSession(modelFile.absolutePath, cpuOpts) to "CPU Safe (${threads}T)"
        } catch (t: Throwable) {
            val sizeMb = modelFile.length() / (1024f * 1024f)
            throw IllegalStateException(
                "[Session] Could not load model_bayer.onnx (%.1f MB): %s".format(sizeMb, t.message ?: t::class.java.simpleName),
                t,
            )
        }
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
