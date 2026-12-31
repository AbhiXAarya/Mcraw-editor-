package com.example.pipeline

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Target wide color gamut spaces supported by RawCine's linear shader pipeline.
 * All XYZ -> Gamut matrices below are D65-referenced official specifications.
 */
enum class TargetGamut(
    val label: String,
    val shortLabel: String,
    /** Row-major 3x3 matrix mapping CIE 1931 XYZ (D65) -> linear gamut RGB. */
    val xyzToGamutRowMajor: FloatArray,
) {
    ARRI_WIDE_GAMUT_3(
        label = "ARRI Wide Gamut 3",
        shortLabel = "AWG3",
        // Official ARRI ALEXA LogC3 / AWG3 inverse matrix (XYZ D65 -> AWG3)
        xyzToGamutRowMajor = floatArrayOf(
            1.789066f, -0.482534f, -0.200076f,
            -0.639849f, 1.396400f, 0.194432f,
            -0.041532f, 0.082335f, 0.878868f,
        ),
    ),
    REC2020(
        label = "Rec.2020 (BT.2020)",
        shortLabel = "Rec.2020",
        xyzToGamutRowMajor = floatArrayOf(
            1.71665119f, -0.35567078f, -0.25336628f,
            -0.66668435f, 1.61648124f, 0.01576855f,
            0.01763986f, -0.04277061f, 0.94210312f,
        ),
    ),
    DAVINCI_WIDE_GAMUT(
        label = "DaVinci Wide Gamut",
        shortLabel = "DWG",
        // Official Blackmagic Design DaVinci Wide Gamut inverse matrix (XYZ D65 -> DWG)
        xyzToGamutRowMajor = floatArrayOf(
            1.51667204f, -0.28147805f, -0.14696363f,
            -0.46491710f, 1.25142378f, 0.17488461f,
            0.06484905f, 0.10913934f, 0.76141462f,
        ),
    ),
}

/**
 * Cinema transfer functions (OETF) matching `uLogCurve` in `stabilize_warp.frag`.
 */
enum class LogCurve(
    val shaderId: Int,
    val label: String,
    val shortLabel: String,
) {
    ARRI_LOG_C3(shaderId = 0, label = "ARRI LogC3 (EI 800)", shortLabel = "LogC3"),
    S_LOG3(shaderId = 1, label = "Sony S-Log3", shortLabel = "S-Log3"),
    HLG(shaderId = 2, label = "BT.2100 HLG", shortLabel = "HLG"),
}

data class NoiseSigmas(
    val lumaSigma: Float,
    val chromaSigma: Float,
    /** Exposure-scaled Poisson shot-noise slope `a` in linear working space: sigma^2(Y) = a*Y + b. */
    val shotSlopeA: Float = 0.0005f,
    /** Exposure-scaled Gaussian read-noise variance floor `b` in linear working space. */
    val readVarB: Float = 0.00004f,
)

object ColorScience {

    /**
     * Builds the combined column-major GLSL mat3 mapping:
     *   white-balanced Camera RGB -> CIE XYZ (D65) -> Target Wide Gamut.
     *
     * Prefers DNG ForwardMatrix2 (D65) when valid; otherwise inverts ColorMatrix2 (XYZ -> Cam).
     */
    fun buildCamToTargetGamutColMajor(
        forwardMatrix2: FloatArray,
        colorMatrix2: FloatArray,
        gamut: TargetGamut,
    ): FloatArray {
        val camToXyz = if (isUsableMatrix(forwardMatrix2)) {
            forwardMatrix2
        } else if (isUsableMatrix(colorMatrix2)) {
            invert3x3(colorMatrix2) ?: IDENTITY_3X3
        } else {
            IDENTITY_3X3
        }
        val combinedRowMajor = multiply3x3(gamut.xyzToGamutRowMajor, camToXyz)
        return transpose3x3(combinedRowMajor)
    }

    /**
     * Converts a DNG NoiseProfile [scale(a), offset(b)] + ISO + linear exposure scale (k)
     * into exact linear-space Poisson-Gaussian noise parameters:
     *   sigma^2(Y_scaled) = (a * k) * Y_scaled + (b * k^2)
     * matching MotionCam/DNG physics-based shadow & highlight noise modeling.
     */
    fun estimateNoiseSigmas(
        noiseProfile: FloatArray,
        iso: Int,
        exposureScale: Float = 1f,
    ): NoiseSigmas {
        val rawA = noiseProfile.getOrElse(0) { 0f }.coerceAtLeast(0f)
        val rawB = noiseProfile.getOrElse(1) { 0f }.coerceAtLeast(0f)
        val k = exposureScale.coerceIn(0.05f, 32f)

        val (shotA, readB) = if (rawA > 1e-8f || rawB > 1e-9f) {
            val scaledA = (rawA * k).coerceIn(1e-7f, 0.05f)
            val scaledB = (rawB * k * k).coerceIn(1e-8f, 0.02f)
            scaledA to scaledB
        } else {
            // Physics-based ISO scaling fallback when sensor NoiseProfile tag is absent
            val isoFactor = iso.coerceIn(50, 12800) / 800f
            val baseA = (0.00045f * isoFactor * k).coerceIn(1e-6f, 0.04f)
            val baseB = (0.00004f * isoFactor * isoFactor * k * k).coerceIn(1e-7f, 0.015f)
            baseA to baseB
        }

        // Reference std near mid-grey (Y = 0.18) for compatibility with scalar bilateral fallbacks
        val lumaMid = sqrt(shotA * 0.18f + readB).coerceIn(0.004f, 0.14f)

        // Chroma noise is visibly more objectionable in log-encoded footage -> wider sigma
        return NoiseSigmas(
            lumaSigma = lumaMid,
            chromaSigma = (lumaMid * 1.85f).coerceIn(0.010f, 0.24f),
            shotSlopeA = shotA,
            readVarB = readB,
        )
    }

    /**
     * Transposes a packed array of row-major 3x3 homographies into column-major order for GLSL.
     */
    fun rowMajorMatricesToColMajor(rowMajor: FloatArray, count: Int): FloatArray {
        val out = FloatArray(count * 9)
        for (i in 0 until count) {
            val base = i * 9
            // Row 0 -> Col 0, etc.
            out[base + 0] = rowMajor[base + 0]
            out[base + 1] = rowMajor[base + 3]
            out[base + 2] = rowMajor[base + 6]
            out[base + 3] = rowMajor[base + 1]
            out[base + 4] = rowMajor[base + 4]
            out[base + 5] = rowMajor[base + 7]
            out[base + 6] = rowMajor[base + 2]
            out[base + 7] = rowMajor[base + 5]
            out[base + 8] = rowMajor[base + 8]
        }
        return out
    }

    /**
     * Converts a DNG white-balance `AsShotNeutral` triplet using user Temperature (-1 cool .. +1 warm)
     * and Tint (-1 green .. +1 magenta) offsets.
     * Remember: shader multiplies by `(1 / asShotNeutral) / (1 / asShotNeutral.g)`.
     */
    fun applyTempTint(
        baseNeutral: FloatArray,
        tempOffset: Float,
        tintOffset: Float,
    ): FloatArray {
        val r0 = baseNeutral.getOrElse(0) { 1f }.coerceAtLeast(1e-4f)
        val g0 = baseNeutral.getOrElse(1) { 1f }.coerceAtLeast(1e-4f)
        val b0 = baseNeutral.getOrElse(2) { 1f }.coerceAtLeast(1e-4f)

        val temp = tempOffset.coerceIn(-1f, 1f)
        val tint = tintOffset.coerceIn(-1f, 1f)

        // Warm (+temp) increases Red gain / decreases Blue gain (i.e., lowers neutral.r / raises neutral.b)
        val rGainScale = Math.pow(2.0, (temp * 0.65).toDouble()).toFloat()
        val bGainScale = Math.pow(2.0, (-temp * 0.65).toDouble()).toFloat()
        // Magenta (+tint) decreases Green gain relative to R/B (raises neutral.g)
        val gGainScale = Math.pow(2.0, (-tint * 0.45).toDouble()).toFloat()

        return floatArrayOf(
            (r0 / rGainScale).coerceIn(1e-4f, 10f),
            (g0 / gGainScale).coerceIn(1e-4f, 10f),
            (b0 / bGainScale).coerceIn(1e-4f, 10f),
        )
    }

    /** Official CIE 1931 XYZ (D65) -> linear sRGB / Rec.709 matrix (row-major). */
    val XYZ_D65_TO_SRGB_ROW_MAJOR = floatArrayOf(
        3.2404542f, -1.5371385f, -0.4985314f,
        -0.9692660f, 1.8760108f, 0.0415560f,
        0.0556434f, -0.2040259f, 1.0572252f,
    )

    /**
     * Builds a column-major GLSL mat3 mapping from [sourceGamut] linear RGB -> linear sRGB/Rec.709.
     */
    fun buildGamutToSrgbColMajor(sourceGamut: TargetGamut): FloatArray {
        val gamutToXyz = invert3x3(sourceGamut.xyzToGamutRowMajor) ?: IDENTITY_3X3
        return transpose3x3(multiply3x3(XYZ_D65_TO_SRGB_ROW_MAJOR, gamutToXyz))
    }

    /**
     * Builds a column-major GLSL mat3 mapping from [sourceGamut] linear RGB -> linear BT.2020.
     */
    fun buildGamutToRec2020ColMajor(sourceGamut: TargetGamut): FloatArray {
        if (sourceGamut == TargetGamut.REC2020) return transpose3x3(IDENTITY_3X3)
        val gamutToXyz = invert3x3(sourceGamut.xyzToGamutRowMajor) ?: IDENTITY_3X3
        return transpose3x3(multiply3x3(TargetGamut.REC2020.xyzToGamutRowMajor, gamutToXyz))
    }

    private fun isUsableMatrix(m: FloatArray): Boolean {
        if (m.size < 9) return false
        val det = determinant3x3(m)
        if (!det.isFinite() || abs(det) < 1e-5f) return false
        return true
    }

    private fun determinant3x3(m: FloatArray): Float =
        m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])

    fun invert3x3(m: FloatArray): FloatArray? {
        val det = determinant3x3(m)
        if (!det.isFinite() || abs(det) < 1e-6f) return null
        val invDet = 1.0f / det
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * invDet,
            (m[2] * m[7] - m[1] * m[8]) * invDet,
            (m[1] * m[5] - m[2] * m[4]) * invDet,
            (m[5] * m[6] - m[3] * m[8]) * invDet,
            (m[0] * m[8] - m[2] * m[6]) * invDet,
            (m[2] * m[3] - m[0] * m[5]) * invDet,
            (m[3] * m[7] - m[4] * m[6]) * invDet,
            (m[1] * m[6] - m[0] * m[7]) * invDet,
            (m[0] * m[4] - m[1] * m[3]) * invDet,
        )
    }

    private fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    private fun transpose3x3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8],
    )

    val IDENTITY_3X3 = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f,
    )

    fun pow2Ev(ev: Float): Float = max(0.01f, Math.pow(2.0, ev.toDouble()).toFloat())
}
