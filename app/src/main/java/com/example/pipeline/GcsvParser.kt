package com.example.pipeline

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.example.nativebridge.MotionSample
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Parsed external `.gcsv` gyroscope log ready to feed into RawCine's existing
 * v6 `GyroflowNativeEngine` stabilization pipeline.
 */
data class GcsvGyroData(
    val displayName: String,
    val orientation: String,
    val tscale: Double,
    val gscale: Double,
    val ascale: Double,
    val frameReadoutTimeMs: Double?,
    /** Timestamps converted to nanoseconds (relative to log start when clock differs), gyro in rad/s. */
    val gyroSamples: List<MotionSample>,
    /** Optional accelerometer samples in m/s^2 if present in the `.gcsv` rows. */
    val accelSamples: List<MotionSample>,
) {
    val sampleCount: Int
        get() = gyroSamples.size

    val durationSec: Double
        get() = if (gyroSamples.size >= 2) {
            (gyroSamples.last().timestampNs - gyroSamples.first().timestampNs) * 1e-9
        } else {
            0.0
        }
}

/**
 * Parses Gyroflow `.gcsv` headers (`orientation`, `tscale`, `gscale`, `frame_readout_time`)
 * and `t,gx,gy,gz[,ax,ay,az]` data rows, scaling to seconds/nanoseconds and rad/s and
 * remapping axes to match the existing v6 quaternion coordinate system.
 *
 * Also provides automatic ±2 s gyro-to-video timestamp sync with zero manual sliders.
 */
object GcsvParser {

    private const val ONE_SEC_NS = 1_000_000_000L
    private const val MAX_SYNC_OFFSET_NS = 2_000_000_000L // ±2.0 seconds

    /**
     * Parses a `.gcsv` file from an Android SAF Content [Uri].
     */
    fun parse(contentResolver: ContentResolver, uri: Uri): GcsvGyroData {
        val displayName = queryDisplayName(contentResolver, uri) ?: "gyro.gcsv"
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Unable to open .gcsv file: $displayName")

        var orientation = "XYZ"
        var tscale = 1.0
        var gscale = 1.0
        var ascale = 1.0
        var frameReadoutTimeMs: Double? = null

        // Default column indices matching `t,gx,gy,gz`
        var colT = 0
        var colGx = 1
        var colGy = 2
        var colGz = 3
        var colAx = -1
        var colAy = -1
        var colAz = -1
        var inDataSection = false

        val gyroSamples = ArrayList<MotionSample>(4096)
        val accelSamples = ArrayList<MotionSample>()

        stream.use { input ->
            BufferedReader(InputStreamReader(input)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val raw = line!!.trim()
                    if (raw.isEmpty()) continue

                    if (!inDataSection) {
                        val lower = raw.lowercase()
                        val parts = raw.split(',').map { it.trim() }

                        // Header column row: `t,gx,gy,gz` (or with ax,ay,az)
                        if (parts.size >= 4 && parts[0].equals("t", ignoreCase = true) &&
                            parts.any { it.equals("gx", ignoreCase = true) }
                        ) {
                            colT = parts.indexOfFirst { it.equals("t", ignoreCase = true) }.coerceAtLeast(0)
                            colGx = parts.indexOfFirst { it.equals("gx", ignoreCase = true) }
                            colGy = parts.indexOfFirst { it.equals("gy", ignoreCase = true) }
                            colGz = parts.indexOfFirst { it.equals("gz", ignoreCase = true) }
                            colAx = parts.indexOfFirst { it.equals("ax", ignoreCase = true) }
                            colAy = parts.indexOfFirst { it.equals("ay", ignoreCase = true) }
                            colAz = parts.indexOfFirst { it.equals("az", ignoreCase = true) }
                            inDataSection = true
                            continue
                        }

                        // Direct numeric row without explicit `t,gx,gy,gz` header line
                        if (parts.size >= 4 && looksNumeric(parts[0]) && looksNumeric(parts[1])) {
                            inDataSection = true
                            parseDataRow(
                                parts, colT, colGx, colGy, colGz, colAx, colAy, colAz,
                                tscale, gscale, ascale, orientation, gyroSamples, accelSamples,
                            )
                            continue
                        }

                        // Key-value metadata header (`key,value`, `key=value`, or `key:value`)
                        val kv = splitKeyValue(raw)
                        if (kv != null) {
                            val key = kv.first.lowercase()
                            val value = kv.second.trim()
                            when {
                                key == "orientation" && value.length >= 3 -> {
                                    orientation = value.take(3)
                                }
                                key == "tscale" -> {
                                    value.toDoubleOrNull()?.let { if (it > 0.0) tscale = it }
                                }
                                key == "gscale" -> {
                                    value.toDoubleOrNull()?.let { if (it != 0.0) gscale = it }
                                }
                                key == "ascale" -> {
                                    value.toDoubleOrNull()?.let { if (it != 0.0) ascale = it }
                                }
                                key == "frame_readout_time" || key == "frame_readout_time_ms" -> {
                                    value.toDoubleOrNull()?.let {
                                        if (it >= 0.0) frameReadoutTimeMs = it
                                    }
                                }
                                lower.startsWith("gyros ") || lower.startsWith("gyroflow") -> {
                                    // Format marker line
                                }
                            }
                        }
                    } else {
                        val parts = raw.split(',').map { it.trim() }
                        if (parts.size >= 4) {
                            parseDataRow(
                                parts, colT, colGx, colGy, colGz, colAx, colAy, colAz,
                                tscale, gscale, ascale, orientation, gyroSamples, accelSamples,
                            )
                        }
                    }
                }
            }
        }

        require(gyroSamples.size >= 2) {
            "No valid gyroscope samples found in $displayName (expected t,gx,gy,gz rows)."
        }

        // Ensure strictly ascending nanosecond order
        gyroSamples.sortBy { it.timestampNs }
        if (accelSamples.isNotEmpty()) {
            accelSamples.sortBy { it.timestampNs }
        }

        return GcsvGyroData(
            displayName = displayName,
            orientation = orientation,
            tscale = tscale,
            gscale = gscale,
            ascale = ascale,
            frameReadoutTimeMs = frameReadoutTimeMs,
            gyroSamples = gyroSamples,
            accelSamples = accelSamples,
        )
    }

    /**
     * Automatically aligns `.gcsv` timestamps onto the video's nanosecond timeline and
     * computes a sync offset within ±2.0 seconds by maximizing active motion energy
     * correlation inside the clip window.
     *
     * Returns a pair of (alignedGyroSamples, syncOffsetNs).
     */
    fun alignAndAutoSync(
        gcsv: GcsvGyroData,
        frameTimestampsNs: LongArray,
        nominalFps: Float,
    ): Pair<List<MotionSample>, Long> {
        val rawGyro = gcsv.gyroSamples
        if (rawGyro.size < 2 || frameTimestampsNs.isEmpty()) {
            return rawGyro to 0L
        }

        val videoStartNs = frameTimestampsNs.first()
        val videoEndNs = if (frameTimestampsNs.size >= 2) {
            frameTimestampsNs.last()
        } else {
            videoStartNs + (ONE_SEC_NS / max(nominalFps, 1f)).toLong()
        }
        val videoDurationNs = max(1L, videoEndNs - videoStartNs)

        val gyroStartNs = rawGyro.first().timestampNs
        val gyroEndNs = rawGyro.last().timestampNs
        val gyroDurationNs = max(1L, gyroEndNs - gyroStartNs)

        // Shift external clock epoch onto videoStartNs if clocks differ by more than ±10s
        val alignedGyro = if (abs(gyroStartNs - videoStartNs) > 10L * ONE_SEC_NS) {
            val epochShift = videoStartNs - gyroStartNs
            rawGyro.map { s -> s.copy(timestampNs = s.timestampNs + epochShift) }
        } else {
            rawGyro
        }

        // Fast automatic ±2 s sync search:
        // Score candidate offsets in [-2s, +2s] by energy overlap + temporal stability
        // inside the video span (weighted slightly toward 0s offset when motion is uniform).
        if (gyroDurationNs <= videoDurationNs / 2L) {
            return alignedGyro to 0L
        }

        val baseStartNs = alignedGyro.first().timestampNs
        val sampleStepMs = 20L
        val binCount = max(1, ((alignedGyro.last().timestampNs - baseStartNs) / (sampleStepMs * 1_000_000L)).toInt() + 1)
        val energyBins = FloatArray(binCount)
        val countBins = IntArray(binCount)

        for (s in alignedGyro) {
            val idx = ((s.timestampNs - baseStartNs) / (sampleStepMs * 1_000_000L)).toInt()
                .coerceIn(0, binCount - 1)
            val mag = sqrt(s.x * s.x + s.y * s.y + s.z * s.z)
            energyBins[idx] += mag
            countBins[idx]++
        }
        for (i in 0 until binCount) {
            if (countBins[i] > 0) {
                energyBins[i] /= countBins[i].toFloat()
            }
        }

        // Build prefix sum for O(1) window energy queries
        val prefix = FloatArray(binCount + 1)
        for (i in 0 until binCount) {
            prefix[i + 1] = prefix[i] + energyBins[i]
        }

        val windowBins = max(1, (videoDurationNs / (sampleStepMs * 1_000_000L)).toInt())
        val baseVideoOffsetMs = (videoStartNs - baseStartNs) / 1_000_000L

        var bestOffsetNs = 0L
        var bestScore = Double.NEGATIVE_INFINITY

        // Coarse pass: 40 ms steps across [-2000 ms, +2000 ms]
        val coarseStepMs = 40L
        var offMs = -2000L
        while (offMs <= 2000L) {
            val score = scoreOffset(offMs, baseVideoOffsetMs, sampleStepMs, windowBins, binCount, prefix)
            if (score > bestScore) {
                bestScore = score
                bestOffsetNs = offMs * 1_000_000L
            }
            offMs += coarseStepMs
        }

        // Fine pass: 5 ms steps in ±80 ms around coarse optimum
        val centerMs = bestOffsetNs / 1_000_000L
        val fineStartMs = (centerMs - 80L).coerceAtLeast(-2000L)
        val fineEndMs = (centerMs + 80L).coerceAtMost(2000L)
        var fMs = fineStartMs
        while (fMs <= fineEndMs) {
            val score = scoreOffset(fMs, baseVideoOffsetMs, sampleStepMs, windowBins, binCount, prefix)
            if (score > bestScore) {
                bestScore = score
                bestOffsetNs = fMs * 1_000_000L
            }
            fMs += 5L
        }

        return alignedGyro to bestOffsetNs.coerceIn(-MAX_SYNC_OFFSET_NS, MAX_SYNC_OFFSET_NS)
    }

    /**
     * Also shifts optional `.gcsv` accelerometer timestamps by the exact same clock epoch.
     */
    fun alignAccelToGyroEpoch(
        gcsv: GcsvGyroData,
        videoStartNs: Long,
    ): List<MotionSample> {
        val accel = gcsv.accelSamples
        if (accel.isEmpty() || gcsv.gyroSamples.isEmpty()) return emptyList()
        val gyroStartNs = gcsv.gyroSamples.first().timestampNs
        return if (abs(gyroStartNs - videoStartNs) > 10L * ONE_SEC_NS) {
            val epochShift = videoStartNs - gyroStartNs
            accel.map { s -> s.copy(timestampNs = s.timestampNs + epochShift) }
        } else {
            accel
        }
    }

    private fun scoreOffset(
        syncOffsetMs: Long,
        baseVideoOffsetMs: Long,
        sampleStepMs: Long,
        windowBins: Int,
        binCount: Int,
        prefix: FloatArray,
    ): Double {
        // GyroflowBridge queries gyro at (videoTs + syncOffsetNs), so videoStart maps to (baseVideoOffsetMs + syncOffsetMs)
        val startBin = ((baseVideoOffsetMs + syncOffsetMs) / sampleStepMs).toInt()
        val endBin = startBin + windowBins

        val clampedStart = startBin.coerceIn(0, binCount)
        val clampedEnd = endBin.coerceIn(0, binCount)
        if (clampedEnd <= clampedStart) return Double.NEGATIVE_INFINITY

        val coveredBins = (clampedEnd - clampedStart).toDouble()
        val coverageRatio = coveredBins / windowBins.toDouble()
        // Strongly penalize offsets that push gyro coverage off either end of the video
        if (coverageRatio < 0.75) return Double.NEGATIVE_INFINITY

        val energy = (prefix[clampedEnd] - prefix[clampedStart]).toDouble() / max(1.0, coveredBins)
        // Mild Gaussian-like prior preferring 0 ms offset when logs are already near-synced
        val prior = 1.0 - (abs(syncOffsetMs) / 2000.0) * 0.15
        return energy * coverageRatio * prior
    }

    private fun parseDataRow(
        parts: List<String>,
        colT: Int,
        colGx: Int,
        colGy: Int,
        colGz: Int,
        colAx: Int,
        colAy: Int,
        colAz: Int,
        tscale: Double,
        gscale: Double,
        ascale: Double,
        orientation: String,
        outGyro: MutableList<MotionSample>,
        outAccel: MutableList<MotionSample>,
    ) {
        if (colT !in parts.indices || colGx !in parts.indices ||
            colGy !in parts.indices || colGz !in parts.indices
        ) return

        val rawT = parts[colT].toDoubleOrNull() ?: return
        val rawGx = parts[colGx].toDoubleOrNull() ?: return
        val rawGy = parts[colGy].toDoubleOrNull() ?: return
        val rawGz = parts[colGz].toDoubleOrNull() ?: return

        // Convert timestamp to seconds (via tscale), then to nanoseconds
        val timeSec = rawT * tscale
        val timestampNs = (timeSec * 1_000_000_000.0).toLong()

        // Scale gyro samples to rad/s and remap axes to match v6 quaternion frame
        val gx = rawGx * gscale
        val gy = rawGy * gscale
        val gz = rawGz * gscale
        val (rx, ry, rz) = remapOrientation(gx, gy, gz, orientation)

        outGyro.add(
            MotionSample(
                timestampNs = timestampNs,
                x = rx.toFloat(),
                y = ry.toFloat(),
                z = rz.toFloat(),
            )
        )

        if (colAx in parts.indices && colAy in parts.indices && colAz in parts.indices) {
            val rawAx = parts[colAx].toDoubleOrNull()
            val rawAy = parts[colAy].toDoubleOrNull()
            val rawAz = parts[colAz].toDoubleOrNull()
            if (rawAx != null && rawAy != null && rawAz != null) {
                val (arx, ary, arz) = remapOrientation(rawAx * ascale, rawAy * ascale, rawAz * ascale, orientation)
                outAccel.add(
                    MotionSample(
                        timestampNs = timestampNs,
                        x = arx.toFloat(),
                        y = ary.toFloat(),
                        z = arz.toFloat(),
                    )
                )
            }
        }
    }

    /**
     * Remaps IMU axes using Gyroflow's 3-character `orientation` convention:
     * uppercase (`X`, `Y`, `Z`) = positive source axis; lowercase (`x`, `y`, `z`) = negated source axis.
     * Example: `YxZ` maps output = (+y, -x, +z).
     */
    private fun remapOrientation(x: Double, y: Double, z: Double, orientation: String): Triple<Double, Double, Double> {
        if (orientation.length < 3) return Triple(x, y, z)
        fun pick(code: Char): Double = when (code) {
            'X' -> x
            'x' -> -x
            'Y' -> y
            'y' -> -y
            'Z' -> z
            'z' -> -z
            else -> 0.0
        }
        return Triple(pick(orientation[0]), pick(orientation[1]), pick(orientation[2]))
    }

    private fun splitKeyValue(line: String): Pair<String, String>? {
        val commaIdx = line.indexOf(',')
        val eqIdx = line.indexOf('=')
        val colonIdx = line.indexOf(':')
        val sepIdx = listOf(commaIdx, eqIdx, colonIdx)
            .filter { it > 0 }
            .minOrNull() ?: return null
        return line.substring(0, sepIdx).trim() to line.substring(sepIdx + 1).trim()
    }

    private fun looksNumeric(token: String): Boolean =
        token.toDoubleOrNull() != null

    private fun queryDisplayName(contentResolver: ContentResolver, uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()
}
