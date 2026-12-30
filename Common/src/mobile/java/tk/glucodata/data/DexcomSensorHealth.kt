package tk.glucodata.data

import android.content.Context
import kotlin.math.abs
import kotlin.math.roundToInt
import tk.glucodata.DexcomSensorErrorRecorder
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity

/**
 * Computes a factual Dexcom G7 sensor health and replacement scorecard from stored Room
 * readings and recorded non-warmup sensor-side error frames.
 *
 * Never fabricates readings or diagnoses beyond observed capture rate, gap distribution,
 * second-difference signal jitter, and Brief Sensor Issue counts.
 */
object DexcomSensorHealthAnalyzer {
    const val SLOT_INTERVAL_MS = 5L * 60L * 1000L
    const val DEFAULT_WARMUP_DURATION_MS = 30L * 60L * 1000L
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

    internal fun effectiveEndMillis(sensorEndMs: Long, nowMs: Long): Long =
        if (sensorEndMs in 1L until nowMs) sensorEndMs else nowMs

    fun analyze(
        samples: List<Sample>,
        sensorStartMs: Long,
        sensorEndMs: Long,
        nowMs: Long,
        sensorErrors24h: Int,
        isMmol: Boolean,
        warmupDurationMs: Long = DEFAULT_WARMUP_DURATION_MS,
    ): Report {
        val valid = samples
            .filter { it.timestamp > 0L && it.timestamp <= nowMs + 60_000L && it.valueMgDl.isFinite() && it.valueMgDl > 20f }
            .sortedBy { it.timestamp }

        val effectiveEndMs = effectiveEndMillis(sensorEndMs, nowMs)
        val warmupMs = if (warmupDurationMs > 0L) warmupDurationMs else DEFAULT_WARMUP_DURATION_MS
        val postWarmupStart = when {
            sensorStartMs > 0L -> sensorStartMs + warmupMs
            valid.isNotEmpty() -> valid.first().timestamp
            else -> effectiveEndMs
        }

        val window24Start = maxOf(postWarmupStart, effectiveEndMs - WINDOW_24H_MS)
        // Use half-open (start, end] windows so an exact 5-min cadence produces at most
        // expectedSlotCount samples instead of an extra boundary fencepost.
        val samples24h = valid.filter { it.timestamp > window24Start && it.timestamp <= effectiveEndMs }
        val samplesLifetime = valid.filter { it.timestamp > postWarmupStart && it.timestamp <= effectiveEndMs }

        val (gapCount24h, longestGapMs24h) = computeGaps(samples24h, window24Start, effectiveEndMs)
        val longestGapMinutes24h = (longestGapMs24h / 60_000L).toInt()

        val expected24h = expectedSlotCount(window24Start, effectiveEndMs)
        val received24h = distinctSlotCount(samples24h, window24Start).coerceAtMost(expected24h)
        val capture24h = capturePercent(received24h, expected24h)?.let { pct ->
            if (gapCount24h > 0) pct.coerceAtMost(99) else pct
        }

        val expectedLife = expectedSlotCount(postWarmupStart, effectiveEndMs)
        val receivedLife = distinctSlotCount(samplesLifetime, postWarmupStart).coerceAtMost(expectedLife)
        val captureLife = capturePercent(receivedLife, expectedLife)?.let { pct ->
            if (capture24h != null && capture24h < 100) pct.coerceAtMost(99) else pct
        }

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

    private fun capturePercent(received: Int, expected: Int): Int? {
        if (expected < MIN_SLOTS_FOR_VERDICT) return null
        if (received >= expected) return 100
        return ((received.toDouble() / expected.toDouble()) * 100.0)
            .roundToInt()
            .coerceIn(0, 99)
    }

    private fun expectedSlotCount(startMs: Long, endMs: Long): Int {
        if (endMs <= startMs) return 0
        return ((endMs - startMs) / SLOT_INTERVAL_MS).toInt()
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
        expectedEndMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): DexcomSensorHealthAnalyzer.Report? {
        if (serial.isBlank()) return null
        val dao = HistoryDatabase.getInstance(context).historyDao()
        val queryStart = if (sensorStartMs > 0L) sensorStartMs else (nowMs - 16L * 24L * 60L * 60L * 1000L)
        val serials = runCatching { SensorIdentity.resolveRoomQuerySensorIds(serial) }
            .getOrDefault(listOf(serial))
            .ifEmpty { listOf(serial) }
        val rows = runCatching { dao.getReadingsSinceForSensors(serials, queryStart) }.getOrDefault(emptyList())
        val samples = rows.map { DexcomSensorHealthAnalyzer.Sample(it.timestamp, it.value) }

        // Preserve the 12-hour Dexcom G7 grace period (expectedEndMs > officialEndMs).
        val sensorEndMs = maxOf(expectedEndMs, officialEndMs)
        val effectiveEndMs = DexcomSensorHealthAnalyzer.effectiveEndMillis(sensorEndMs, nowMs)
        val errors24h = DexcomSensorErrorRecorder.countBetween(
            context = context,
            serial = serial,
            startMillis = effectiveEndMs - DexcomSensorHealthAnalyzer.WINDOW_24H_MS,
            endMillis = effectiveEndMs,
        )
        val warmupMinutes = runCatching { Natives.getSensorWarmupMinutesByName(serial) }.getOrDefault(0)
        val warmupDurationMs = if (warmupMinutes > 0) {
            warmupMinutes * 60_000L
        } else {
            DexcomSensorHealthAnalyzer.DEFAULT_WARMUP_DURATION_MS
        }
        val isMmol = runCatching { Natives.getunit() == 1 }.getOrDefault(false)
        return DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStartMs,
            sensorEndMs = sensorEndMs,
            nowMs = nowMs,
            sensorErrors24h = errors24h,
            isMmol = isMmol,
            warmupDurationMs = warmupDurationMs,
        )
    }
}
