package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.journal.JournalBuiltInCurveProfile
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalInsulinPreset
import java.util.Locale

class FloatingDetailsJournalSummaryTests {
    private val minute = 60_000L
    private val hour = 60L * minute
    private val now = 1_797_000_000_000L

    private val admelogPink = 0xFFF06292.toInt()
    private val tresibaBlue = 0xFF1976D2.toInt()

    private fun preset(
        id: Long,
        name: String,
        countsTowardIob: Boolean,
        accentColor: Int,
        archived: Boolean = false,
    ) = JournalInsulinPreset(
        id = id,
        displayName = name,
        onsetMinutes = 15,
        durationMinutes = 240,
        accentColor = accentColor,
        curveJson = "[]",
        isBuiltIn = false,
        isArchived = archived,
        countsTowardIob = countsTowardIob,
        sortOrder = 0,
    )

    private fun entry(
        id: Long,
        timestamp: Long,
        type: JournalEntryType,
        amount: Float? = null,
        title: String = "",
        presetId: Long? = null,
        curveProfileId: String? = null,
    ) = JournalEntry(
        id = id,
        timestamp = timestamp,
        sensorSerial = null,
        type = type,
        title = title,
        note = null,
        amount = amount,
        glucoseValueMgDl = null,
        durationMinutes = null,
        intensity = null,
        insulinPresetId = presetId,
        foodId = null,
        proteinGrams = null,
        fatGrams = null,
        source = JournalEntrySource.MANUAL,
        sourceRecordId = null,
        createdAt = timestamp,
        updatedAt = timestamp,
        insulinCurveProfileId = curveProfileId,
    )

    @Test
    fun rapidFilterFollowsActiveInsulinSettingAndFallback() {
        val rapid = preset(1L, "Admelog", countsTowardIob = true, accentColor = admelogPink)
        val basal = preset(2L, "Tresiba", countsTowardIob = false, accentColor = tresibaBlue)
        val archivedRapid = preset(3L, "Humalog", countsTowardIob = true, accentColor = 0xFF00897B.toInt(), archived = true)
        val presets = mapOf(1L to rapid, 2L to basal, 3L to archivedRapid)

        assertTrue(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(1, now, JournalEntryType.INSULIN, 4f, presetId = 1L), presets))
        assertFalse(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(2, now, JournalEntryType.INSULIN, 20f, presetId = 2L), presets))
        assertTrue(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(3, now, JournalEntryType.INSULIN, 3f, presetId = 3L), presets))
        assertTrue(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(4, now, JournalEntryType.INSULIN, 2f, presetId = null), presets))
        assertFalse(
            FloatingDetailsJournalSummary.isRapidActingInsulin(
                entry(5, now, JournalEntryType.INSULIN, 18f, presetId = null, curveProfileId = JournalBuiltInCurveProfile.DEGLUDEC.storageValue),
                presets,
            )
        )
        assertFalse(
            "recorded basal curve profile overrides preset flag",
            FloatingDetailsJournalSummary.isRapidActingInsulin(
                entry(8, now, JournalEntryType.INSULIN, 18f, presetId = 1L, curveProfileId = JournalBuiltInCurveProfile.GLARGINE_U100.storageValue),
                presets,
            )
        )
        assertFalse(
            "deleted custom preset with no curve profile is not guessed rapid",
            FloatingDetailsJournalSummary.isRapidActingInsulin(
                entry(9, now, JournalEntryType.INSULIN, 18f, title = "Custom Basal", presetId = 999L, curveProfileId = null),
                presets,
            )
        )
        assertFalse(
            "unlinked entry with basal keyword is excluded",
            FloatingDetailsJournalSummary.isRapidActingInsulin(
                entry(10, now, JournalEntryType.INSULIN, 20f, title = "Tresiba", presetId = null, curveProfileId = null),
                presets,
            )
        )
        assertFalse(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(6, now, JournalEntryType.CARBS, 45f), presets))
        assertFalse(FloatingDetailsJournalSummary.isRapidActingInsulin(entry(7, now, JournalEntryType.INSULIN, 0f, presetId = 1L), presets))
    }

    @Test
    fun findLastRapidInsulinPicksLatestRapidWithin24HoursAndUsesPresetColor() {
        val rapid = preset(1L, "Admelog", countsTowardIob = true, accentColor = admelogPink)
        val basal = preset(2L, "Tresiba", countsTowardIob = false, accentColor = tresibaBlue)
        val presets = mapOf(1L to rapid, 2L to basal)

        val entries = listOf(
            entry(1, now - 4 * hour, JournalEntryType.INSULIN, 3f, title = "Old", presetId = 1L),
            entry(2, now - 82 * minute, JournalEntryType.INSULIN, 4.5f, title = "Admelog", presetId = 1L),
            entry(3, now - 20 * minute, JournalEntryType.INSULIN, 22f, title = "Tresiba", presetId = 2L),
            entry(4, now + 5 * minute, JournalEntryType.INSULIN, 5f, title = "Future", presetId = 1L),
        )

        val last = FloatingDetailsJournalSummary.findLastRapidInsulin(entries, presets, now)
        assertNotNull(last)
        assertEquals(now - 82 * minute, last!!.timestamp)
        assertEquals(4.5f, last.units, 0f)
        assertEquals("Admelog", last.presetName)
        assertEquals(admelogPink, last.accentColorArgb)
    }

    @Test
    fun findLastRapidInsulinHidesDosesOlderThan24Hours() {
        val rapid = preset(1L, "Admelog", countsTowardIob = true, accentColor = admelogPink)
        val presets = mapOf(1L to rapid)

        val expired = listOf(entry(1, now - 24 * hour - 1L, JournalEntryType.INSULIN, 4f, presetId = 1L))
        assertNull(FloatingDetailsJournalSummary.findLastRapidInsulin(expired, presets, now))

        val atBoundary = listOf(entry(2, now - 24 * hour, JournalEntryType.INSULIN, 4f, presetId = 1L))
        assertNotNull(FloatingDetailsJournalSummary.findLastRapidInsulin(atBoundary, presets, now))
    }

    @Test
    fun buildChartMarkersIncludesRapidBolusesAndCarbsOnlyWithinWindow() {
        val rapid = preset(1L, "Admelog", countsTowardIob = true, accentColor = admelogPink)
        val basal = preset(2L, "Tresiba", countsTowardIob = false, accentColor = tresibaBlue)
        val presets = mapOf(1L to rapid, 2L to basal)
        val windowStart = now - 3 * hour

        val entries = listOf(
            entry(1, windowStart - minute, JournalEntryType.INSULIN, 6f, presetId = 1L), // before window
            entry(2, now - 2 * hour, JournalEntryType.INSULIN, 4f, presetId = 1L),
            entry(3, now - 110 * minute, JournalEntryType.CARBS, 45f),
            entry(4, now - 90 * minute, JournalEntryType.INSULIN, 20f, presetId = 2L), // basal -> excluded
            entry(5, now - 60 * minute, JournalEntryType.ACTIVITY, 30f), // activity -> excluded
            entry(6, now - 45 * minute, JournalEntryType.FINGERSTICK, null), // fingerstick -> excluded
            entry(7, now - 30 * minute, JournalEntryType.NOTE, null), // note -> excluded
            entry(8, now - 15 * minute, JournalEntryType.INSULIN, 1.5f, presetId = 1L),
        )

        val markers = FloatingDetailsJournalSummary.buildChartMarkers(
            entries = entries,
            presetsById = presets,
            windowStartMillis = windowStart,
            nowMillis = now,
            insulinUnitShort = "U",
            carbsUnitShort = "g",
            locale = Locale.US,
        )

        assertEquals(3, markers.size)
        assertEquals(NotificationChartMarker(now - 2 * hour, "4U", admelogPink), markers[0])
        assertEquals(
            NotificationChartMarker(now - 110 * minute, "45g", FloatingDetailsJournalSummary.DEFAULT_CARBS_COLOR_ARGB),
            markers[1],
        )
        assertEquals(NotificationChartMarker(now - 15 * minute, "1.5U", admelogPink), markers[2])
    }

    @Test
    fun classifyElapsedAgeBucketsAnd24HourCutoff() {
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.JustNow, FloatingDetailsJournalSummary.classifyElapsedAge(-5_000L))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.JustNow, FloatingDetailsJournalSummary.classifyElapsedAge(59_999L))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.Minutes(1), FloatingDetailsJournalSummary.classifyElapsedAge(60_000L))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.Minutes(59), FloatingDetailsJournalSummary.classifyElapsedAge(59 * minute))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.Hours(1), FloatingDetailsJournalSummary.classifyElapsedAge(hour))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.HoursMinutes(1, 22), FloatingDetailsJournalSummary.classifyElapsedAge(82 * minute))
        assertEquals(FloatingDetailsJournalSummary.ElapsedAge.Hours(24), FloatingDetailsJournalSummary.classifyElapsedAge(24 * hour))
        assertNull(FloatingDetailsJournalSummary.classifyElapsedAge(24 * hour + 1L))
    }

    @Test
    fun formatCompactAmountStripsTrailingZeros() {
        assertEquals("4", FloatingDetailsJournalSummary.formatCompactAmount(4.0f, Locale.US))
        assertEquals("4.5", FloatingDetailsJournalSummary.formatCompactAmount(4.5f, Locale.US))
        assertEquals("4.25", FloatingDetailsJournalSummary.formatCompactAmount(4.25f, Locale.US))
        assertEquals("45", FloatingDetailsJournalSummary.formatCompactAmount(45.0f, Locale.US))
    }
}
