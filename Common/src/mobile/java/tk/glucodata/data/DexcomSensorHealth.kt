package tk.glucodata.data

import android.content.Context
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.DexcomSensorErrorRecorder
import tk.glucodata.Natives

/**
 * Computes a factual Dexcom G7 sensor health and replacement scorecard from stored Room
 * readings and recorded non-warmup sensor-side error frames.
 *
 * Never fabricates readings or diagnoses beyond observed capture rate, gap distribution,
 * second-difference signal jitter, and Brief Sensor Issue counts.
 */
object DexcomSensorHealthAnalyzer {
    const val SLOT_INTERVAL_MS = 5L * 60L * 1000L
    const val WARMUP_DURATION_MS = 30L * 60L * 1000L
    const val WINDOW_24H_MS = 24L * 60L * 60L * 1000L
    /** > 8 minutes between consecutive readings means at least one missed 5-min Dexcom slot. */
    const val GAP_THRESHOLD_MS = 8L * 60L * 1000L
    private const val CONSECUTIVE_MIN_MS = 4L * 60L * 1000L
    private const val CONSECUTIVE_MAX_MS = 6L * 60L * 1000L
    private const val MIN_SLOTS_FOR_VERDICT = 6
    private const val MGDL_PER_MMOLL = 18.0182f

    enum class Verdict {
        COLLECTING,
        HEALTHY,
        WATCH,
        CHECK_REPLACEMENT,
    }

    enum class JitterLevel {
        UNKNOWN,
        STEADY,
        MODERATE,
        NOISY,
    }

    enum class GapCause {
        NONE,
        CONNECTION_GAPS,
        SENSOR_ERRORS,
    }

    data class Sample(
        val timestamp: Long,
        val valueMgDl: Float,
    )

    data class Report(
        val verdict: Verdict,
        val capture24hPercent: Int?,
        val captureLifetimePercent: Int?,
        val gapCount24h: Int,
        val longestGapMinutes24h: Int,
        val sensorErrors24h: Int,
        val jitterLevel: JitterLevel,
        val medianJitterMgDl: Float?,
        val gapCause: GapCause,
        val isMmol: Boolean,
    )

    fun analyze(
        samples: List<Sample>,
        sensorStartMs: Long,
        officialEndMs: Long,
        nowMs: Long,
        sensorErrors24h: Int,
        isMmol: Boolean,
    ): Report {
        val valid = samples
            .filter { it.timestamp > 0L && it.timestamp <= nowMs + 60_000L && it.valueMgDl.isFinite() && it.valueMgDl > 20f }
            .sortedBy { it.timestamp }

        val effectiveEndMs = if (officialEndMs in 1L until nowMs) officialEndMs else nowMs
        val postWarmupStart = when {
            sensorStartMs > 0L -> sensorStartMs + WARMUP_DURATION_MS
            valid.isNotEmpty() -> valid.first().timestamp
            else -> effectiveEndMs
        }

        val window24Start = maxOf(postWarmupStart, effectiveEndMs - WINDOW_24H_MS)
        val samples24h = valid.filter { it.timestamp in window24Start..effectiveEndMs }
        val samplesLifetime = valid.filter { it.timestamp in postWarmupStart..effectiveEndMs }

        val expected24h = expectedSlotCount(window24Start, effectiveEndMs)
        val received24h = distinctSlotCount(samples24h, window24Start)
        val capture24h = if (expected24h >= MIN_SLOTS_FOR_VERDICT) {
            ((received24h.toDouble() / expected24h.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            null
        }

        val expectedLife = expectedSlotCount(postWarmupStart, effectiveEndMs)
        val receivedLife = distinctSlotCount(samplesLifetime, postWarmupStart)
        val captureLife = if (expectedLife >= MIN_SLOTS_FOR_VERDICT) {
            ((receivedLife.toDouble() / expectedLife.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            null
        }

        val (gapCount24h, longestGapMs24h) = computeGaps(samples24h, window24Start, effectiveEndMs)
        val longestGapMinutes24h = (longestGapMs24h / 60_000L).toInt()

        val medianJitter = computeMedianSecondDifferenceMgDl(samples24h)
        val jitterLevel = when {
            medianJitter == null -> JitterLevel.UNKNOWN
            medianJitter < 6f -> JitterLevel.STEADY
            medianJitter < 12f -> JitterLevel.MODERATE
            else -> JitterLevel.NOISY
        }

        val gapCause = when {
            sensorErrors24h > 0 -> GapCause.SENSOR_ERRORS
            gapCount24h > 0 -> GapCause.CONNECTION_GAPS
            else -> GapCause.NONE
        }

        val verdict = when {
            capture24h == null -> Verdict.COLLECTING
            sensorErrors24h >= 8 -> Verdict.CHECK_REPLACEMENT
            capture24h < 75 && sensorErrors24h >= 2 -> Verdict.CHECK_REPLACEMENT
            jitterLevel == JitterLevel.NOISY && (capture24h < 85 || sensorErrors24h >= 3) -> Verdict.CHECK_REPLACEMENT
            capture24h < 90 || sensorErrors24h >= 3 || jitterLevel == JitterLevel.NOISY -> Verdict.WATCH
            else -> Verdict.HEALTHY
        }

        return Report(
            verdict = verdict,
            capture24hPercent = capture24h,
            captureLifetimePercent = captureLife,
            gapCount24h = gapCount24h,
            longestGapMinutes24h = longestGapMinutes24h,
            sensorErrors24h = sensorErrors24h.coerceAtLeast(0),
            jitterLevel = jitterLevel,
            medianJitterMgDl = medianJitter,
            gapCause = gapCause,
            isMmol = isMmol,
        )
    }

    fun formatJitterValue(medianJitterMgDl: Float, isMmol: Boolean): String =
        if (isMmol) {
            String.format(java.util.Locale.getDefault(), "±%.1f", medianJitterMgDl / MGDL_PER_MMOLL)
        } else {
            "±${medianJitterMgDl.roundToInt()}"
        }

    private fun expectedSlotCount(startMs: Long, endMs: Long): Int {
        if (endMs <= startMs) return 0
        return ((endMs - startMs) / SLOT_INTERVAL_MS).toInt() + 1
    }

    private fun distinctSlotCount(samples: List<Sample>, anchorStartMs: Long): Int {
        if (samples.isEmpty()) return 0
        val buckets = HashSet<Long>(samples.size)
        for (sample in samples) {
            val bucket = ((sample.timestamp - anchorStartMs).coerceAtLeast(0L) + SLOT_INTERVAL_MS / 2L) / SLOT_INTERVAL_MS
            buckets.add(bucket)
        }
        return buckets.size
    }

    private fun computeGaps(samples: List<Sample>, windowStartMs: Long, windowEndMs: Long): Pair<Int, Long> {
        if (samples.isEmpty()) {
            val span = (windowEndMs - windowStartMs).coerceAtLeast(0L)
            return if (span > GAP_THRESHOLD_MS) 1 to span else 0 to 0L
        }
        var count = 0
        var longest = 0L
        // Leading gap from window start to first sample
        val leading = samples.first().timestamp - windowStartMs
        if (leading > GAP_THRESHOLD_MS) {
            count++
            longest = maxOf(longest, leading)
        }
        for (i in 1 until samples.size) {
            val delta = samples[i].timestamp - samples[i - 1].timestamp
            if (delta > GAP_THRESHOLD_MS) {
                count++
                longest = maxOf(longest, delta)
            }
        }
        // Trailing gap from last sample to window end
        val trailing = windowEndMs - samples.last().timestamp
        if (trailing > GAP_THRESHOLD_MS) {
            count++
            longest = maxOf(longest, trailing)
        }
        return count to longest
    }

    /**
     * Median absolute second difference |Δ₂| across adjacent 5-minute triplets.
     * A steady linear rise or fall has Δ₂ = 0; erratic sensor noise produces large |Δ₂|.
     */
    private fun computeMedianSecondDifferenceMgDl(samples: List<Sample>): Float? {
        if (samples.size < 6) return null
        val diffs = ArrayList<Float>(samples.size)
        for (i in 2 until samples.size) {
            val dt1 = samples[i - 1].timestamp - samples[i - 2].timestamp
            val dt2 = samples[i].timestamp - samples[i - 1].timestamp
            if (dt1 in CONSECUTIVE_MIN_MS..CONSECUTIVE_MAX_MS && dt2 in CONSECUTIVE_MIN_MS..CONSECUTIVE_MAX_MS) {
                val d1 = samples[i - 1].valueMgDl - samples[i - 2].valueMgDl
                val d2 = samples[i].valueMgDl - samples[i - 1].valueMgDl
                diffs += abs(d2 - d1)
            }
        }
        if (diffs.size < 4) return null
        diffs.sort()
        val mid = diffs.size / 2
        return if (diffs.size % 2 == 1) diffs[mid] else (diffs[mid - 1] + diffs[mid]) * 0.5f
    }
}

/** Loads Room history and error telemetry off the main thread for [tk.glucodata.ui.SensorCard]. */
object DexcomSensorHealthLoader {
    suspend fun load(
        context: Context,
        serial: String,
        sensorStartMs: Long,
        officialEndMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): DexcomSensorHealthAnalyzer.Report? {
        if (serial.isBlank()) return null
        val dao = HistoryDatabase.getInstance(context).historyDao()
        val queryStart = if (sensorStartMs > 0L) sensorStartMs else (nowMs - 15L * 24L * 60L * 60L * 1000L)
        val rows = runCatching { dao.getReadingsSinceForSensor(serial, queryStart) }.getOrDefault(emptyList())
        val samples = rows.map { DexcomSensorHealthAnalyzer.Sample(it.timestamp, it.value) }
        val errors24h = DexcomSensorErrorRecorder.countSince(
            context,
            serial,
            nowMs - DexcomSensorHealthAnalyzer.WINDOW_24H_MS,
        )
        val isMmol = runCatching { Natives.getunit() == 1 }.getOrDefault(false)
        return DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStartMs,
            officialEndMs = officialEndMs,
            nowMs = nowMs,
            sensorErrors24h = errors24h,
            isMmol = isMmol,
        )
    }
}
