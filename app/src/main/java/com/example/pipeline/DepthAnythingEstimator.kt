package com.example.pipeline

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import ai.onnxruntime.providers.NNAPIFlags
import android.graphics.Bitmap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import java.util.EnumSet
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Holds a computed monocular relative inverse-depth map (`0.0 = far background / sky .. 1.0 = closest subject`).
 *
 * [orientedDepth] matches the upright preview Bitmap so tap-to-focus coordinates map 1:1.
 * [sensorDepthBuffer] is mapped back into raw un-rotated OpenGL `srcUv` coordinates for
 * zero-mismatch sampling inside `stabilize_warp.frag` (preview, JPEG, HDR10, and DNG export).
 */
data class DepthMapData(
    val orientedWidth: Int,
    val orientedHeight: Int,
    val orientedDepth: FloatArray,
    val sensorWidth: Int,
    val sensorHeight: Int,
    val sensorDepthBuffer: ByteBuffer,
    val suggestedFocusDepth: Float,
    val providerLabel: String,
    val elapsedSec: Float,
    val sourceExifOrientation: Int,
    val resolutionLabel: String = "",
) {
    /** Samples normalized depth `[0..1]` at a tap point in upright preview coordinates `[0..1]`. */
    fun sampleAtOrientedUv(normX: Float, normY: Float): Float {
        val cx = (normX.coerceIn(0f, 1f) * (orientedWidth - 1)).roundToInt()
        val cy = (normY.coerceIn(0f, 1f) * (orientedHeight - 1)).roundToInt()
        var sum = 0f
        var count = 0
        for (dy in -2..2) {
            val y = (cy + dy).coerceIn(0, orientedHeight - 1)
            val row = y * orientedWidth
            for (dx in -2..2) {
                val x = (cx + dx).coerceIn(0, orientedWidth - 1)
                sum += orientedDepth[row + x]
                count++
            }
        }
        return if (count > 0) (sum / count).coerceIn(0f, 1f) else suggestedFocusDepth
    }

    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = System.identityHashCode(this)
}

/**
 * Flagship on-device monocular depth estimator built for **Depth Anything V3 Mono Large**
 * (`Jens-Duttke/Depth-Anything-3-MONO-ONNX`, Apache-2.0, ViT-L/14 0.35B, baked-in sky mask)
 * running through ONNX Runtime 1.28.0.
 *
 * Key upgrades for flagship-beating portrait bokeh on 8 GB phones (Vivo T3 / Dimensity 7200):
 *  - **728×728 HD inference** (nearly 2× the pixels of 518px for crisp stray hair, glasses & ears)
 *    with automatic `518×518` fallback if the device is low on RAM.
 *  - **Aspect-preserving edge-replicated square padding** for preset-square DA3 graphs so geometry
 *    is never squashed and padded borders never create artificial depth cliffs.
 *  - **Runtime `FLOAT16` / `FLOAT` tensor auto-detection** — feeds packed IEEE-754 `ShortBuffer`
 *    for native FP16 DA3 graphs and `FloatBuffer` for any manually imported FP32/INT8 ONNX model.
 *  - **Two-stage joint luma-guided bilateral edge refinement** + **sky-aware zero anchoring** so
 *    skies and distant backgrounds fall cleanly to `0.0` while hair contours lock to real image edges.
 */
object DepthAnythingEstimator {

    const val PREFERRED_HD_LONG_EDGE = 728 // 52 * 14 (DA3 preset HD square resolution)
    private const val FALLBACK_LONG_EDGE = 518 // 37 * 14 (DA3 preset standard resolution)
    private const val PATCH_MULTIPLE = 14
    private val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val IMAGENET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)

    private data class PreparedGuide(
        val feedWidth: Int,
        val feedHeight: Int,
        val cropX: Int,
        val cropY: Int,
        val cropWidth: Int,
        val cropHeight: Int,
        val guideLumaCropped: FloatArray,
        val normalizedChw: FloatArray,
    )

    suspend fun estimateDepth(
        orientedSrgbPreview: Bitmap,
        exifOrientation: Int,
        modelFile: File,
        accelMode: RawNindAccelMode,
        onStatus: (String) -> Unit = {},
    ): DepthMapData {
        require(modelFile.exists() && modelFile.isFile && modelFile.length() > 1024L) {
            "Depth Anything V3 model file is missing or incomplete. Download it first."
        }
        val startMs = System.currentTimeMillis()
        currentCoroutineContext().ensureActive()

        onStatus("Loading DA3 Mono Large (${accelMode.shortLabel})...")
        val env = try {
            OrtEnvironment.getEnvironment()
        } catch (t: Throwable) {
            throw IllegalStateException("[ORT Init] Failed to start ONNX Runtime: ${t.message}", t)
        }

        val (session, providerLabel) = createSession(env, modelFile, accelMode, onStatus)
        val rawCropDepth: FloatArray
        val contentW: Int
        val contentH: Int
        val guideLuma: FloatArray
        val usedResLabel: String

        session.use { ortSession ->
            val inputEntry = ortSession.inputInfo.entries.firstOrNull()
                ?: error("[Model] Depth model has no input tensor")
            val inputName = inputEntry.key
            val tensorInfo = inputEntry.value.info as? TensorInfo
            val expectsFp16 = tensorInfo?.type == OnnxJavaType.FLOAT16
            val inputShapeMeta = tensorInfo?.shape
            val isStaticSquare = inputShapeMeta != null &&
                inputShapeMeta.size == 4 &&
                inputShapeMeta[2] == inputShapeMeta[3] &&
                inputShapeMeta[2] > 0L

            // Decide whether the graph requires square preset sizes (DA3 Mono ONNX supports 1036/728/518/364/252)
            // Dynamic models still use square 728/518 for DA3 preset safety when named "da_v3_mono_large",
            // or aspect-preserved multiples of 14 for generic imported models.
            val useSquarePreset = isStaticSquare || modelFile.name.contains("da_v3_mono_large")
            val fixedPresetEdge = if (isStaticSquare) inputShapeMeta!![2].toInt() else PREFERRED_HD_LONG_EDGE

            val preferredEdge = if (useSquarePreset) {
                if (isStaticSquare) fixedPresetEdge else pickSafeHdEdge(PREFERRED_HD_LONG_EDGE)
            } else {
                pickSafeHdEdge(PREFERRED_HD_LONG_EDGE)
            }

            val candidateEdges = buildList {
                add(preferredEdge)
                if (!isStaticSquare && preferredEdge > FALLBACK_LONG_EDGE) {
                    add(FALLBACK_LONG_EDGE)
                }
            }

            var inferredDepth: FloatArray? = null
            var inferredW = 0
            var inferredH = 0
            var inferredLuma = FloatArray(0)
            var inferredRes = ""
            var lastError: Throwable? = null

            for ((attemptIdx, edge) in candidateEdges.withIndex()) {
                currentCoroutineContext().ensureActive()
                val label = if (useSquarePreset) "${edge}×${edge} HD" else "${edge}px HD"
                onStatus(
                    if (attemptIdx == 0) {
                        "Preparing $label sRGB guide..."
                    } else {
                        "Retrying at ${edge}×${edge} for available RAM..."
                    },
                )
                val guide = prepareGuide(
                    src = orientedSrgbPreview,
                    targetLongEdge = edge,
                    padToSquare = useSquarePreset,
                )

                val inputShape = longArrayOf(1L, 3L, guide.feedHeight.toLong(), guide.feedWidth.toLong())
                onStatus("Running DA3 Mono Large (${guide.feedWidth}×${guide.feedHeight} · $providerLabel)...")

                try {
                    val out = runSingleInference(
                        env = env,
                        session = ortSession,
                        inputName = inputName,
                        normalizedChw = guide.normalizedChw,
                        inputShape = inputShape,
                        expectsFp16 = expectsFp16,
                    )
                    // DA3 Mono returns [1, 1, 1, 1] NaN if an unsupported resolution was passed; detect & retry 518
                    if (out.outW <= 2 || out.outH <= 2 || !hasValidValues(out.values)) {
                        throw IllegalStateException(
                            "[Output] Model rejected ${guide.feedWidth}×${guide.feedHeight} (${out.outW}×${out.outH})",
                        )
                    }

                    // Align raw output to feed resolution (usually already 1:1), then crop away any square padding
                    val alignedFull = if (out.outW == guide.feedWidth && out.outH == guide.feedHeight) {
                        out.values
                    } else {
                        bilinearResize(out.values, out.outW, out.outH, guide.feedWidth, guide.feedHeight)
                    }
                    inferredDepth = cropFloatArray(
                        src = alignedFull,
                        srcW = guide.feedWidth,
                        cropX = guide.cropX,
                        cropY = guide.cropY,
                        cropW = guide.cropWidth,
                        cropH = guide.cropHeight,
                    )
                    inferredW = guide.cropWidth
                    inferredH = guide.cropHeight
                    inferredLuma = guide.guideLumaCropped
                    inferredRes = if (useSquarePreset) {
                        "${guide.cropWidth}×${guide.cropHeight} (${guide.feedWidth}px)"
                    } else {
                        "${guide.cropWidth}×${guide.cropHeight}"
                    }
                    break
                } catch (oom: OutOfMemoryError) {
                    lastError = oom
                    System.gc()
                } catch (e: OrtException) {
                    lastError = IllegalStateException("[Depth Inference · $providerLabel] ${e.message}", e)
                    break
                } catch (t: Throwable) {
                    lastError = t
                    if (attemptIdx == candidateEdges.lastIndex) break
                }
            }

            if (inferredDepth == null) {
                throw IllegalStateException(
                    lastError?.message ?: "[Depth Inference] Failed on $providerLabel. Try CPU Safe mode.",
                    lastError,
                )
            }
            rawCropDepth = inferredDepth
            contentW = inferredW
            contentH = inferredH
            guideLuma = inferredLuma
            usedResLabel = inferredRes
        }

        currentCoroutineContext().ensureActive()
        onStatus("Refining hair & subject boundaries...")

        // 1. Sky-preserving robust percentile normalization (`0 = far / sky .. 1 = closest foreground`)
        val normDepth = normalizeSkyAware(rawCropDepth)

        // 2. Two-stage joint luma-guided bilateral refinement:
        //    Pass A removes subtle patch texture inside smooth walls/skies.
        //    Pass B tightly locks contours onto real hair, glasses, ear & shoulder edges.
        val smoothed = jointBilateralRefine(
            depth = normDepth,
            guideLuma = guideLuma,
            width = contentW,
            height = contentH,
            radius = 5,
            sigmaSpace = 3.2f,
            sigmaRange = 0.080f,
        )
        val refinedDepth = jointBilateralRefine(
            depth = smoothed,
            guideLuma = guideLuma,
            width = contentW,
            height = contentH,
            radius = 2,
            sigmaSpace = 1.6f,
            sigmaRange = 0.036f,
        )

        // 3. Auto-pick subject focus depth (center-weighted 72nd percentile biased toward foreground subject)
        val suggestedFocus = estimateSubjectFocusDepth(refinedDepth, contentW, contentH)

        // 4. Map upright display-space depth back into un-rotated OpenGL sensor UV space (`srcUv`)
        val swapDims = exifOrientation == 5 || exifOrientation == 6 || exifOrientation == 7 || exifOrientation == 8
        val sensorW = if (swapDims) contentH else contentW
        val sensorH = if (swapDims) contentW else contentH
        val sensorBuf = ByteBuffer.allocateDirect(sensorW * sensorH * 4).order(ByteOrder.nativeOrder())
        val sensorFloats = sensorBuf.asFloatBuffer()

        for (glY in 0 until sensorH) {
            val sy = sensorH - 1 - glY
            for (sx in 0 until sensorW) {
                val (ox, oy) = applyExifCoord(sx, sy, sensorW, sensorH, exifOrientation)
                val valClamped = refinedDepth[oy.coerceIn(0, contentH - 1) * contentW + ox.coerceIn(0, contentW - 1)]
                sensorFloats.put(valClamped)
            }
        }
        sensorBuf.position(0)

        val elapsed = ((System.currentTimeMillis() - startMs).coerceAtLeast(1L)) / 1000f
        return DepthMapData(
            orientedWidth = contentW,
            orientedHeight = contentH,
            orientedDepth = refinedDepth,
            sensorWidth = sensorW,
            sensorHeight = sensorH,
            sensorDepthBuffer = sensorBuf,
            suggestedFocusDepth = suggestedFocus,
            providerLabel = providerLabel,
            elapsedSec = elapsed,
            sourceExifOrientation = exifOrientation,
            resolutionLabel = usedResLabel,
        )
    }

    private data class RawInferenceOut(
        val values: FloatArray,
        val outW: Int,
        val outH: Int,
    )

    private fun runSingleInference(
        env: OrtEnvironment,
        session: OrtSession,
        inputName: String,
        normalizedChw: FloatArray,
        inputShape: LongArray,
        expectsFp16: Boolean,
    ): RawInferenceOut {
        val tensor = if (expectsFp16) {
            val buf = ByteBuffer.allocateDirect(normalizedChw.size * 2)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer()
            for (v in normalizedChw) {
                buf.put(floatToHalfBits(v))
            }
            buf.position(0)
            OnnxTensor.createTensor(env, buf, inputShape, OnnxJavaType.FLOAT16)
        } else {
            val buf = ByteBuffer.allocateDirect(normalizedChw.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            buf.put(normalizedChw)
            buf.position(0)
            OnnxTensor.createTensor(env, buf, inputShape)
        }

        tensor.use { inTensor ->
            session.run(mapOf(inputName to inTensor)).use { results ->
                val outTensor = results[0] as? OnnxTensor
                    ?: error("[Output] Unexpected output tensor type from DA3 Mono Large")
                val shape = outTensor.info.shape
                val (outW, outH) = when (shape.size) {
                    4 -> shape[3].toInt() to shape[2].toInt()
                    3 -> shape[2].toInt() to shape[1].toInt()
                    2 -> shape[1].toInt() to shape[0].toInt()
                    else -> error("[Output Shape] Unsupported depth shape: ${shape.joinToString("x")}")
                }
                val count = outW.coerceAtLeast(1) * outH.coerceAtLeast(1)
                val values = FloatArray(count)
                when (outTensor.info.type) {
                    OnnxJavaType.FLOAT16 -> {
                        val sb: ShortBuffer = outTensor.shortBuffer
                            ?: error("[Output] Missing shortBuffer for FLOAT16 depth output")
                        sb.position(0)
                        if (sb.remaining() < count) {
                            error("[Output Shape] Got ${sb.remaining()} half-floats, expected $count")
                        }
                        for (i in 0 until count) {
                            values[i] = halfBitsToFloat(sb.get())
                        }
                    }
                    OnnxJavaType.FLOAT -> {
                        val fb: FloatBuffer = outTensor.floatBuffer
                            ?: error("[Output] Missing floatBuffer for FLOAT32 depth output")
                        fb.position(0)
                        if (fb.remaining() < count) {
                            error("[Output Shape] Got ${fb.remaining()} floats, expected $count")
                        }
                        fb.get(values, 0, count)
                    }
                    else -> error("[Output] Unsupported depth output type: ${outTensor.info.type}")
                }
                return RawInferenceOut(values = values, outW = outW, outH = outH)
            }
        }
    }

    private fun prepareGuide(
        src: Bitmap,
        targetLongEdge: Int,
        padToSquare: Boolean,
    ): PreparedGuide {
        val (fitW, fitH) = computePatchAlignedSize(src.width, src.height, targetLongEdge)
        val scaled = if (src.width == fitW && src.height == fitH) {
            src
        } else {
            Bitmap.createScaledBitmap(src, fitW, fitH, true)
        }
        val ownedScaled = scaled !== src

        val cropPixels = IntArray(fitW * fitH)
        scaled.getPixels(cropPixels, 0, fitW, 0, 0, fitW, fitH)
        if (ownedScaled) scaled.recycle()

        val feedW = if (padToSquare) targetLongEdge else fitW
        val feedH = if (padToSquare) targetLongEdge else fitH
        val offX = (feedW - fitW) / 2
        val offY = (feedH - fitH) / 2

        val guideLumaCropped = FloatArray(fitW * fitH)
        for (i in cropPixels.indices) {
            val c = cropPixels[i]
            val r = ((c ushr 16) and 0xFF) / 255f
            val g = ((c ushr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            guideLumaCropped[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        // Fill square canvas with edge-replicated pixels (no harsh black bars that fool ViT attention)
        val plane = feedW * feedH
        val normalizedChw = FloatArray(3 * plane)
        for (y in 0 until feedH) {
            val sy = (y - offY).coerceIn(0, fitH - 1)
            val srcRow = sy * fitW
            val dstRow = y * feedW
            for (x in 0 until feedW) {
                val sx = (x - offX).coerceIn(0, fitW - 1)
                val c = cropPixels[srcRow + sx]
                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val idx = dstRow + x
                normalizedChw[idx] = (r - IMAGENET_MEAN[0]) / IMAGENET_STD[0]
                normalizedChw[plane + idx] = (g - IMAGENET_MEAN[1]) / IMAGENET_STD[1]
                normalizedChw[plane * 2 + idx] = (b - IMAGENET_MEAN[2]) / IMAGENET_STD[2]
            }
        }

        return PreparedGuide(
            feedWidth = feedW,
            feedHeight = feedH,
            cropX = offX,
            cropY = offY,
            cropWidth = fitW,
            cropHeight = fitH,
            guideLumaCropped = guideLumaCropped,
            normalizedChw = normalizedChw,
        )
    }

    private fun pickSafeHdEdge(preferred: Int): Int {
        val rt = Runtime.getRuntime()
        val freeMb = (rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())) / (1024L * 1024L)
        return if (freeMb >= 140L) preferred else FALLBACK_LONG_EDGE
    }

    private fun hasValidValues(values: FloatArray): Boolean {
        var finite = 0
        val step = max(1, values.size / 128)
        var i = 0
        while (i < values.size) {
            if (values[i].isFinite()) finite++
            i += step
        }
        return finite >= 8
    }

    private fun cropFloatArray(
        src: FloatArray,
        srcW: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int,
    ): FloatArray {
        val out = FloatArray(cropW * cropH)
        for (y in 0 until cropH) {
            val sRow = (cropY + y) * srcW + cropX
            val dRow = y * cropW
            System.arraycopy(src, sRow, out, dRow, cropW)
        }
        return out
    }

    private fun computePatchAlignedSize(srcW: Int, srcH: Int, longEdge: Int): Pair<Int, Int> {
        val safeW = srcW.coerceAtLeast(PATCH_MULTIPLE)
        val safeH = srcH.coerceAtLeast(PATCH_MULTIPLE)
        val scale = if (safeW >= safeH) {
            longEdge.toFloat() / safeW.toFloat()
        } else {
            longEdge.toFloat() / safeH.toFloat()
        }
        val w = (((safeW * scale) / PATCH_MULTIPLE).roundToInt().coerceAtLeast(4)) * PATCH_MULTIPLE
        val h = (((safeH * scale) / PATCH_MULTIPLE).roundToInt().coerceAtLeast(4)) * PATCH_MULTIPLE
        return w.coerceAtMost(longEdge) to h.coerceAtMost(longEdge)
    }

    private fun createSession(
        env: OrtEnvironment,
        modelFile: File,
        accelMode: RawNindAccelMode,
        onStatus: (String) -> Unit,
    ): Pair<OrtSession, String> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        if (accelMode == RawNindAccelMode.NNAPI_EXP) {
            onStatus("Loading NNAPI depth session (Beta)...")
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
                "[Depth Session] Could not load DA3 Mono Large (%.1f MB): %s".format(
                    sizeMb,
                    t.message ?: t::class.java.simpleName,
                ),
                t,
            )
        }
    }

    /**
     * Preserves DA3 Mono Large's baked-in sky anchoring (`<= 0.0` stays `0.0`) while stretching
     * the remaining valid scene disparity cleanly across `[0..1]`.
     */
    private fun normalizeSkyAware(src: FloatArray): FloatArray {
        val out = FloatArray(src.size)
        val step = max(1, src.size / 4096)
        val samples = FloatArray((src.size + step - 1) / step)
        var n = 0
        var i = 0
        while (i < src.size && n < samples.size) {
            val v = src[i]
            if (v.isFinite()) {
                samples[n++] = v
            }
            i += step
        }
        if (n < 4) return out
        java.util.Arrays.sort(samples, 0, n)
        val pLowRaw = samples[(n * 0.005f).toInt().coerceIn(0, n - 1)]
        val pLow = if (pLowRaw >= 0f && pLowRaw < 0.02f) 0f else pLowRaw
        val pHigh = samples[(n * 0.992f).toInt().coerceIn(0, n - 1)]
        val span = (pHigh - pLow).coerceAtLeast(1e-5f)
        for (idx in src.indices) {
            val v = src[idx]
            out[idx] = if (v.isFinite()) ((v - pLow) / span).coerceIn(0f, 1f) else 0f
        }
        return out
    }

    private fun jointBilateralRefine(
        depth: FloatArray,
        guideLuma: FloatArray,
        width: Int,
        height: Int,
        radius: Int,
        sigmaSpace: Float,
        sigmaRange: Float,
    ): FloatArray {
        val out = FloatArray(depth.size)
        val invTwoSpaceVar = 0.5f / (sigmaSpace * sigmaSpace)
        val invTwoRangeVar = 0.5f / (sigmaRange * sigmaRange)
        val stride = radius * 2 + 1
        val spatialW = FloatArray(stride * stride)
        var k = 0
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                spatialW[k++] = exp(-(dx * dx + dy * dy).toFloat() * invTwoSpaceVar)
            }
        }
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val cIdx = row + x
                val cLuma = guideLuma[cIdx]
                var sum = 0f
                var wSum = 0f
                for (dy in -radius..radius) {
                    val ny = (y + dy).coerceIn(0, height - 1)
                    val nRow = ny * width
                    val swRow = (dy + radius) * stride
                    for (dx in -radius..radius) {
                        val nx = (x + dx).coerceIn(0, width - 1)
                        val nIdx = nRow + nx
                        val dl = guideLuma[nIdx] - cLuma
                        val w = spatialW[swRow + (dx + radius)] * exp(-(dl * dl) * invTwoRangeVar)
                        sum += depth[nIdx] * w
                        wSum += w
                    }
                }
                out[cIdx] = if (wSum > 1e-5f) (sum / wSum).coerceIn(0f, 1f) else depth[cIdx]
            }
        }
        return out
    }

    private fun estimateSubjectFocusDepth(depth: FloatArray, width: Int, height: Int): Float {
        val x0 = (width * 0.25f).toInt()
        val x1 = (width * 0.75f).toInt().coerceAtLeast(x0 + 1)
        val y0 = (height * 0.18f).toInt()
        val y1 = (height * 0.75f).toInt().coerceAtLeast(y0 + 1)
        val list = ArrayList<Float>()
        val stepX = max(1, (x1 - x0) / 40)
        val stepY = max(1, (y1 - y0) / 40)
        var y = y0
        while (y < y1) {
            val row = y * width
            var x = x0
            while (x < x1) {
                list.add(depth[row + x])
                x += stepX
            }
            y += stepY
        }
        if (list.isEmpty()) return 0.75f
        list.sort()
        return list[(list.size * 0.72f).toInt().coerceIn(0, list.lastIndex)].coerceIn(0.1f, 0.98f)
    }

    private fun bilinearResize(
        src: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): FloatArray {
        val out = FloatArray(dstW * dstH)
        val sxScale = srcW.toFloat() / dstW.toFloat()
        val syScale = srcH.toFloat() / dstH.toFloat()
        for (y in 0 until dstH) {
            val sy = ((y + 0.5f) * syScale - 0.5f).coerceIn(0f, (srcH - 1).toFloat())
            val y0 = sy.toInt().coerceIn(0, srcH - 1)
            val y1 = (y0 + 1).coerceAtMost(srcH - 1)
            val ty = sy - y0
            for (x in 0 until dstW) {
                val sx = ((x + 0.5f) * sxScale - 0.5f).coerceIn(0f, (srcW - 1).toFloat())
                val x0 = sx.toInt().coerceIn(0, srcW - 1)
                val x1 = (x0 + 1).coerceAtMost(srcW - 1)
                val tx = sx - x0
                val v00 = src[y0 * srcW + x0]
                val v10 = src[y0 * srcW + x1]
                val v01 = src[y1 * srcW + x0]
                val v11 = src[y1 * srcW + x1]
                val top = v00 + (v10 - v00) * tx
                val bot = v01 + (v11 - v01) * tx
                out[y * dstW + x] = top + (bot - top) * ty
            }
        }
        return out
    }

    private fun applyExifCoord(
        x: Int,
        y: Int,
        srcW: Int,
        srcH: Int,
        orientation: Int,
    ): Pair<Int, Int> = when (orientation) {
        2 -> (srcW - 1 - x) to y
        3 -> (srcW - 1 - x) to (srcH - 1 - y)
        4 -> x to (srcH - 1 - y)
        5 -> y to x
        6 -> (srcH - 1 - y) to x
        7 -> (srcH - 1 - y) to (srcW - 1 - x)
        8 -> y to (srcW - 1 - x)
        else -> x to y
    }

    /** Exact IEEE-754 float32 -> float16 bit packing (round-to-nearest-even). */
    private fun floatToHalfBits(value: Float): Short {
        val fbits = java.lang.Float.floatToIntBits(value)
        val sign = (fbits ushr 16) and 0x8000
        var exp = ((fbits ushr 23) and 0xFF) - 127 + 15
        val mantissa = fbits and 0x007FFFFF

        return when {
            exp <= 0 -> {
                if (exp < -10) {
                    sign.toShort()
                } else {
                    val m = (mantissa or 0x00800000) ushr (1 - exp)
                    (sign or ((m + 0x1000) ushr 13)).toShort()
                }
            }
            exp >= 31 -> {
                if (mantissa != 0 && ((fbits ushr 23) and 0xFF) == 0xFF) {
                    (sign or 0x7E00).toShort() // quiet NaN
                } else {
                    (sign or 0x7C00).toShort() // Inf
                }
            }
            else -> {
                (sign or (exp shl 10) or ((mantissa + 0x1000) ushr 13)).toShort()
            }
        }
    }

    /** Exact IEEE-754 float16 -> float32 unpacking. */
    private fun halfBitsToFloat(bits: Short): Float {
        val h = bits.toInt() and 0xFFFF
        val sign = (h and 0x8000) shl 16
        var exp = (h ushr 10) and 0x1F
        var mant = h and 0x03FF
        return when (exp) {
            0 -> {
                if (mant == 0) {
                    java.lang.Float.intBitsToFloat(sign)
                } else {
                    exp = 1
                    while ((mant and 0x0400) == 0) {
                        mant = mant shl 1
                        exp--
                    }
                    mant = mant and 0x03FF
                    java.lang.Float.intBitsToFloat(sign or ((exp + 127 - 15) shl 23) or (mant shl 13))
                }
            }
            31 -> {
                java.lang.Float.intBitsToFloat(sign or 0x7F800000 or (mant shl 13))
            }
            else -> {
                java.lang.Float.intBitsToFloat(sign or ((exp + 127 - 15) shl 23) or (mant shl 13))
            }
        }
    }
}
