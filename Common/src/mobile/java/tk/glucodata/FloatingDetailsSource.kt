package tk.glucodata

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import tk.glucodata.data.journal.JournalRepository

/**
 * What the floating glucose's details card shows: a 3-hour chart (with optional
 * prediction tail following the notification chart setting, plus rapid-acting
 * insulin and carb markers), the Δ, the IOB/COB line, and the last rapid-acting
 * insulin dose within 24 hours.
 */
object FloatingDetailsSource {
    private const val PREFS = "tk.glucodata_preferences"
    private const val JOURNAL_ENABLED_KEY = "dashboard_journal_enabled"
    private const val CHART_WINDOW_MS = 3L * 60L * 60L * 1000L

    data class Details(
        val chart: Bitmap?,
        /** Signed change over the notification's Δ interval, or "" when unknown. */
        val delta: String,
        /** The notification's IOB/COB line when it shows one, else null. */
        val iobLine: String?,
        /** Most recent rapid-acting insulin dose within 24 h, or null. */
        val lastRapidInsulin: FloatingDetailsJournalSummary.LastRapidInsulin? = null,
    )

    /** Reads history/journal and draws a bitmap: call it off the main thread. */
    @JvmStatic
    fun load(
        context: Context,
        sensorId: String?,
        isMmol: Boolean,
        viewMode: Int,
        shownAt: Long,
        chartWidthPx: Int,
        chartHeightPx: Int,
        darkTheme: Boolean,
        displayGlucose: Float,
    ): Details {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val isRawMode = viewMode == 1 || viewMode == 3
        val points = runCatching {
            NotificationHistorySource
                .getDisplayHistory(now - CHART_WINDOW_MS, isMmol, sensorId)
                .sortedBy { it.timestamp }
        }.getOrDefault(emptyList())

        val (lastRapidInsulin, chartMarkers) = if (prefs.getBoolean(JOURNAL_ENABLED_KEY, true)) {
            runCatching {
                val repository = JournalRepository()
                val (entries, presetsById) = runBlocking {
                    val rows = repository.getEntriesBetweenSnapshot(
                        now - FloatingDetailsJournalSummary.LAST_INJECTION_MAX_AGE_MS,
                        now,
                    )
                    val presets = repository.getInsulinPresetsSnapshot().associateBy { it.id }
                    rows to presets
                }
                val lastDose = FloatingDetailsJournalSummary.findLastRapidInsulin(entries, presetsById, now)
                val markers = FloatingDetailsJournalSummary.buildChartMarkers(
                    entries = entries,
                    presetsById = presetsById,
                    windowStartMillis = now - CHART_WINDOW_MS,
                    nowMillis = now,
                    insulinUnitShort = context.getString(R.string.unit_insulin_short),
                    carbsUnitShort = context.getString(R.string.unit_carbs_short),
                )
                lastDose to markers
            }.getOrDefault(null to emptyList())
        } else {
            null to emptyList()
        }

        val chart = if (points.size >= 2) {
            runCatching {
                NotificationChartDrawer.drawChartWithPredictionAndMarkers(
                    context,
                    points,
                    chartWidthPx,
                    chartHeightPx,
                    isMmol,
                    viewMode,
                    prefs.getBoolean("notification_chart_target_range", true),
                    CalibrationAccess.hasActiveCalibration(isRawMode, sensorId),
                    false,
                    sensorId,
                    CHART_WINDOW_MS,
                    chartMarkers,
                )
            }.getOrNull()
        } else {
            null
        }
        return Details(
            chart = chart,
            delta = delta(points, sensorId, shownAt, viewMode, isMmol, prefs.getInt(DisplayDeltaSource.INTERVAL, GlucoseDelta.DEFAULT_INTERVAL_MINUTES)),
            iobLine = iobLine(prefs, darkTheme, displayGlucose, isMmol),
            lastRapidInsulin = lastRapidInsulin,
        )
    }

    /**
     * The notification's and the pill's Δ, counted from the reading shown at [shownAt]. The card
     * says how old that reading is, so its Δ stays with it past the time a bare one is hidden.
     */
    private fun delta(
        points: List<GlucosePoint>,
        sensorId: String?,
        shownAt: Long,
        viewMode: Int,
        isMmol: Boolean,
        intervalMinutes: Int,
    ): String = DisplayDeltaSource.format(
        enabled = true, history = points, sensorId = sensorId, shownAt = shownAt, viewMode = viewMode,
        isMmol = isMmol, intervalMinutes = intervalMinutes, now = shownAt, maxAgeMillis = Notify.glucosetimeout,
    )

    /** Follows the notification's own IOB/COB switches, so both show the same. */
    private fun iobLine(
        prefs: android.content.SharedPreferences,
        darkTheme: Boolean,
        displayGlucose: Float,
        isMmol: Boolean,
    ): String? {
        val showIob = prefs.getBoolean("notification_show_iob", false)
        val showCob = prefs.getBoolean("notification_show_cob", false)
        if (!showIob && !showCob) return null
        return runCatching {
            JournalIobAccess.notificationLine(prefs, showIob, showCob, false, darkTheme, displayGlucose, isMmol)
                ?.toString()
        }.getOrNull()
    }
}
