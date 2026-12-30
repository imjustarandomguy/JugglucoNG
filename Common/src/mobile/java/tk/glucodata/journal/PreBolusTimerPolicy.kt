package tk.glucodata.journal

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure policy for the glucose-aware pre-bolus countdown timer.
 *
 * When a user logs rapid-acting insulin with a pre-bolus wait (e.g. 15 min), the timer counts
 * down until [ActivePreBolusTimer.endsAtMillis] and also watches incoming live glucose readings.
 * If glucose is already at/below the eat-early floor or dropping fast toward it, the policy
 * recommends eating early instead of waiting out the remaining minutes.
 */
object PreBolusTimerPolicy {
    const val MIN_DURATION_MINUTES = 5
    const val MAX_DURATION_MINUTES = 45
    const val EXTEND_MINUTES = 5
    const val DEFAULT_EAT_EARLY_FLOOR_MGDL = 90f
    private const val MIN_EAT_EARLY_FLOOR_MGDL = 75f
    private const val MAX_EAT_EARLY_FLOOR_MGDL = 110f
    private const val TARGET_LOW_HEADROOM_MGDL = 18f
    private const val DROPPING_FAST_RATE_MGDL_PER_MIN = -1.5f
    private const val DROPPING_FAST_BUFFER_MGDL = 25f
    private const val READING_FRESHNESS_MAX_AGE_MS = 6L * 60_000L
    // Allow any fresh reading (up to 6 min old, covering 5-min Dexcom/Libre cadences)
    // when evaluating immediately at timer start, while excluding stale older readings.
    private const val READING_PRE_START_GRACE_MS = READING_FRESHNESS_MAX_AGE_MS
    private const val MGDL_PER_MMOLL = 18.0182f

    val presetDurationOptionsMinutes: List<Int?> = listOf(null, 10, 15, 20)

    data class ActivePreBolusTimer(
        val startedAtMillis: Long,
        val endsAtMillis: Long,
        val durationMinutes: Int,
        val doseUnits: Float,
        val presetName: String,
        val accentColorArgb: Int,
        val eatEarlyFloorMgDl: Float,
        val doseEntryId: Long? = null,
        val doseTimestampMillis: Long = startedAtMillis,
    ) {
        fun remainingMillis(nowMillis: Long): Long = (endsAtMillis - nowMillis).coerceAtLeast(0L)
        fun isExpired(nowMillis: Long): Boolean = nowMillis >= endsAtMillis
    }

    sealed class Evaluation {
        data object Complete : Evaluation()
        data class EatEarlyBelowFloor(val glucoseMgDl: Float) : Evaluation()
        data class EatEarlyDroppingFast(val glucoseMgDl: Float, val rateMgDlPerMin: Float) : Evaluation()
        data class Waiting(val remainingMillis: Long) : Evaluation()
    }

    /**
     * Derives the eat-early floor from the user's configured target low (plus ~1.0 mmol/L / 18 mg/dL
     * buffer so they eat before crossing low), clamped to a sensible clinical band [75, 110] mg/dL.
     */
    fun resolveEatEarlyFloorMgDl(targetLowValue: Float, isMmol: Boolean): Float {
        if (!targetLowValue.isFinite() || targetLowValue <= 0f) return DEFAULT_EAT_EARLY_FLOOR_MGDL
        val targetLowMgDl = if (isMmol) targetLowValue * MGDL_PER_MMOLL else targetLowValue
        return (targetLowMgDl + TARGET_LOW_HEADROOM_MGDL)
            .coerceIn(MIN_EAT_EARLY_FLOOR_MGDL, MAX_EAT_EARLY_FLOOR_MGDL)
    }

    fun evaluate(
        timer: ActivePreBolusTimer,
        nowMillis: Long,
        glucoseMgDl: Float? = null,
        rateMgDlPerMin: Float? = null,
        readingTimeMillis: Long = 0L,
    ): Evaluation {
        if (nowMillis >= timer.endsAtMillis) {
            return Evaluation.Complete
        }
        val freshReading = glucoseMgDl != null &&
            glucoseMgDl.isFinite() &&
            glucoseMgDl > 20f &&
            readingTimeMillis > 0L &&
            nowMillis - readingTimeMillis <= READING_FRESHNESS_MAX_AGE_MS &&
            readingTimeMillis >= timer.startedAtMillis - READING_PRE_START_GRACE_MS

        if (freshReading) {
            val mgdl = glucoseMgDl!!
            if (mgdl <= timer.eatEarlyFloorMgDl) {
                return Evaluation.EatEarlyBelowFloor(mgdl)
            }
            if (
                rateMgDlPerMin != null &&
                rateMgDlPerMin.isFinite() &&
                rateMgDlPerMin <= DROPPING_FAST_RATE_MGDL_PER_MIN &&
                mgdl <= timer.eatEarlyFloorMgDl + DROPPING_FAST_BUFFER_MGDL
            ) {
                return Evaluation.EatEarlyDroppingFast(mgdl, rateMgDlPerMin)
            }
        }
        return Evaluation.Waiting((timer.endsAtMillis - nowMillis).coerceAtLeast(0L))
    }

    fun remainingWholeMinutes(remainingMillis: Long): Int {
        if (remainingMillis <= 0L) return 0
        return ceil(remainingMillis / 60_000.0).toInt().coerceAtLeast(1)
    }

    fun formatCountdownMmSs(remainingMillis: Long): String {
        val totalSeconds = ceil(remainingMillis.coerceAtLeast(0L) / 1000.0).toInt()
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "%d:%02d".format(java.util.Locale.US, minutes, seconds)
    }

    fun formatGlucoseForDisplay(glucoseMgDl: Float, isMmol: Boolean): String =
        if (isMmol) {
            String.format(java.util.Locale.getDefault(), "%.1f mmol/L", glucoseMgDl / MGDL_PER_MMOLL)
        } else {
            "${glucoseMgDl.roundToInt()} mg/dL"
        }

    fun formatCompactUnits(units: Float, locale: java.util.Locale = java.util.Locale.getDefault()): String {
        val formatter = java.text.DecimalFormat("#.##", java.text.DecimalFormatSymbols.getInstance(locale)).apply {
            roundingMode = java.math.RoundingMode.HALF_UP
            isGroupingUsed = false
        }
        return formatter.format(units.toDouble())
    }
}
