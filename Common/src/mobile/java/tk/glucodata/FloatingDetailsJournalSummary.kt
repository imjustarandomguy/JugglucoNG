package tk.glucodata

import android.content.Context
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalInsulinPreset
import tk.glucodata.data.journal.JournalTreatmentTransfer
import java.math.RoundingMode
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * Pure filtering and formatting for rapid-acting insulin and carb summaries shown in
 * [FloatingDetailsSource] and [tk.glucodata.ui.overlay.FloatingDetailsCard].
 */
object FloatingDetailsJournalSummary {
    const val LAST_INJECTION_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    internal const val DEFAULT_INSULIN_COLOR_ARGB = 0xFF4F78A8.toInt()
    internal const val DEFAULT_CARBS_COLOR_ARGB = 0xFF5F8B5D.toInt()
    private const val MINUTE_MS = 60_000L

    data class LastRapidInsulin(
        val timestamp: Long,
        val units: Float,
        val presetName: String,
        val accentColorArgb: Int,
    )

    internal sealed class ElapsedAge {
        data object JustNow : ElapsedAge()
        data class Minutes(val minutes: Int) : ElapsedAge()
        data class Hours(val hours: Int) : ElapsedAge()
        data class HoursMinutes(val hours: Int, val minutes: Int) : ElapsedAge()
    }

    private val BASAL_KEYWORDS = listOf(
        "basal", "long-acting", "long acting", "longacting",
        "tresiba", "degludec", "lantus", "toujeo", "basaglar", "semglee", "glargine",
        "levemir", "detemir", "nph", "humulin n", "novolin n", "icodec", "awiqli",
    )

    /**
     * Rapid-acting insulin follows Glucy's "Active insulin" setting ([JournalInsulinPreset.countsTowardIob]).
     * Recorded basal curve profiles always take precedence; deleted presets without a recorded
     * non-basal profile are excluded rather than guessed rapid, and unlinked entries with basal
     * keywords are excluded so basal doses are never misclassified as rapid boluses.
     */
    internal fun isRapidActingInsulin(
        entry: JournalEntry,
        presetsById: Map<Long, JournalInsulinPreset>,
    ): Boolean {
        if (entry.type != JournalEntryType.INSULIN) return false
        val units = entry.amount
        if (units == null || !units.isFinite() || units <= 0f) return false
        val basalProfile = JournalTreatmentTransfer.isBasalProfile(entry.insulinCurveProfileId)
        if (basalProfile == true) return false
        val preset = entry.insulinPresetId?.let(presetsById::get)
        if (preset != null) {
            return preset.countsTowardIob
        }
        if (basalProfile == false) return true
        // Entry referenced a preset that has since been deleted and carries no curve profile:
        // do not guess whether it was rapid or basal (matches JournalIobCalculator safety).
        if (entry.insulinPresetId != null) return false
        val haystack = "${entry.title} ${entry.note.orEmpty()}".lowercase(Locale.ROOT)
        return BASAL_KEYWORDS.none { keyword -> haystack.contains(keyword) }
    }

    /**
     * Returns the most recent rapid-acting insulin entry at or before [nowMillis] within the
     * 24-hour cutoff, or null if none exists.
     */
    internal fun findLastRapidInsulin(
        entries: List<JournalEntry>,
        presetsById: Map<Long, JournalInsulinPreset>,
        nowMillis: Long,
    ): LastRapidInsulin? {
        val cutoff = nowMillis - LAST_INJECTION_MAX_AGE_MS
        val latest = entries
            .asSequence()
            .filter { entry ->
                entry.timestamp in cutoff..nowMillis && isRapidActingInsulin(entry, presetsById)
            }
            .maxWithOrNull(compareBy<JournalEntry> { it.timestamp }.thenBy { it.id })
            ?: return null
        val preset = latest.insulinPresetId?.let(presetsById::get)
        val units = latest.amount ?: return null
        val presetName = preset?.displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: latest.title.trim()
        val accentColorArgb = preset?.accentColor ?: DEFAULT_INSULIN_COLOR_ARGB
        return LastRapidInsulin(
            timestamp = latest.timestamp,
            units = units,
            presetName = presetName,
            accentColorArgb = accentColorArgb,
        )
    }

    /**
     * Builds 3-hour chart markers for rapid-acting insulin boluses (using each preset's
     * [JournalInsulinPreset.accentColor]) and carb entries (using Glucy's carb green).
     * Basal insulin, fingersticks, activity, notes, and other types are excluded to keep the
     * compact details chart uncluttered.
     */
    internal fun buildChartMarkers(
        entries: List<JournalEntry>,
        presetsById: Map<Long, JournalInsulinPreset>,
        windowStartMillis: Long,
        nowMillis: Long,
        insulinUnitShort: String,
        carbsUnitShort: String,
        locale: Locale = Locale.getDefault(),
    ): List<NotificationChartMarker> {
        if (entries.isEmpty() || nowMillis < windowStartMillis) return emptyList()
        return entries
            .asSequence()
            .filter { it.timestamp in windowStartMillis..nowMillis }
            .sortedWith(compareBy<JournalEntry> { it.timestamp }.thenBy { it.id })
            .mapNotNull { entry ->
                when {
                    isRapidActingInsulin(entry, presetsById) -> {
                        val units = entry.amount ?: return@mapNotNull null
                        val preset = entry.insulinPresetId?.let(presetsById::get)
                        NotificationChartMarker(
                            timestamp = entry.timestamp,
                            label = "${formatCompactAmount(units, locale)}$insulinUnitShort",
                            accentColorArgb = preset?.accentColor ?: DEFAULT_INSULIN_COLOR_ARGB,
                        )
                    }
                    entry.type == JournalEntryType.CARBS -> {
                        val grams = entry.amount?.takeIf { it.isFinite() && it > 0f } ?: return@mapNotNull null
                        NotificationChartMarker(
                            timestamp = entry.timestamp,
                            label = "${formatCompactAmount(grams, locale)}$carbsUnitShort",
                            accentColorArgb = DEFAULT_CARBS_COLOR_ARGB,
                        )
                    }
                    else -> null
                }
            }
            .toList()
    }

    internal fun classifyElapsedAge(elapsedMillis: Long): ElapsedAge? {
        if (elapsedMillis > LAST_INJECTION_MAX_AGE_MS) return null
        val clamped = elapsedMillis.coerceAtLeast(0L)
        val totalMinutes = (clamped / MINUTE_MS).toInt()
        if (totalMinutes < 1) return ElapsedAge.JustNow
        if (totalMinutes < 60) return ElapsedAge.Minutes(totalMinutes)
        val hours = totalMinutes / 60
        val remMinutes = totalMinutes % 60
        return if (remMinutes == 0) {
            ElapsedAge.Hours(hours)
        } else {
            ElapsedAge.HoursMinutes(hours, remMinutes)
        }
    }

    internal fun formatElapsed(context: Context, elapsedMillis: Long): String? =
        when (val age = classifyElapsedAge(elapsedMillis)) {
            null -> null
            ElapsedAge.JustNow -> context.getString(R.string.android_auto_just_now)
            is ElapsedAge.Minutes -> context.getString(R.string.android_auto_minutes_ago, age.minutes)
            is ElapsedAge.Hours -> context.getString(R.string.floating_details_hours_ago, age.hours)
            is ElapsedAge.HoursMinutes -> context.getString(
                R.string.floating_details_hours_minutes_ago,
                age.hours,
                age.minutes,
            )
        }

    internal fun formatLastInjectionPrefix(
        context: Context,
        dose: LastRapidInsulin,
        locale: Locale = Locale.getDefault(),
    ): String {
        val amount = "${formatCompactAmount(dose.units, locale)}${context.getString(R.string.unit_insulin_short)}"
        val name = dose.presetName.ifBlank { context.getString(R.string.journal_type_insulin) }
        return "$amount $name"
    }

    internal fun formatLastInjectionTiming(
        elapsedText: String,
        clockTimeText: String,
    ): String = " · $elapsedText ($clockTimeText)"

    internal fun formatLastInjectionLine(
        context: Context,
        dose: LastRapidInsulin,
        elapsedText: String,
        clockTimeText: String,
        locale: Locale = Locale.getDefault(),
    ): String = formatLastInjectionPrefix(context, dose, locale) +
        formatLastInjectionTiming(elapsedText, clockTimeText)

    internal fun formatCompactAmount(value: Float, locale: Locale = Locale.getDefault()): String {
        val formatter = DecimalFormat("#.##", DecimalFormatSymbols.getInstance(locale)).apply {
            roundingMode = RoundingMode.HALF_UP
            isGroupingUsed = false
        }
        return formatter.format(value.toDouble())
    }
}
