package tk.glucodata.data.prediction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.journal.JournalEntry
import tk.glucodata.data.journal.JournalEntrySource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalIntensity
import tk.glucodata.ui.GlucosePoint

/** Steps inside a workout imported from Health Connect count once in the forecast. */
class ImportedWorkoutStepsTests {
    private val now = 1_700_000_000_000L
    private val history = (9 downTo 0).map { GlucosePoint(value = 150f, time = "", timestamp = now - it * 300_000L) }

    private fun forecast(vararg entries: JournalEntry): List<Float> = buildGlucosePrediction(
        history = history,
        journalEntries = entries.toList(),
        insulinPresetsById = emptyMap(),
        unit = "mg/dl",
        targetLow = 70f,
        targetHigh = 180f,
        settings = PredictiveSimulationSettings(enabled = true, trendMomentumEnabled = false),
    ).map { it.value }

    private fun assertSameForecast(expected: List<Float>, actual: List<Float>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, 0.01f) }
    }

    private fun activity(
        fromMinute: Int,
        minutes: Int,
        recordId: String? = null,
        origin: JournalEntrySource? = null,
        intensity: JournalIntensity = JournalIntensity.MODERATE,
    ) = JournalEntry(
        id = 1L,
        timestamp = now + fromMinute * 60_000L,
        sensorSerial = null,
        type = JournalEntryType.ACTIVITY,
        title = "",
        note = null,
        amount = null,
        glucoseValueMgDl = null,
        durationMinutes = minutes,
        intensity = intensity,
        insulinPresetId = null,
        foodId = null,
        proteinGrams = null,
        fatGrams = null,
        source = if (recordId == null) JournalEntrySource.MANUAL else JournalEntrySource.HEALTH_CONNECT,
        sourceRecordId = recordId,
        createdAt = 0L,
        updatedAt = 0L,
        originSource = origin,
    )

    private fun steps(fromMinute: Int, minutes: Int, origin: JournalEntrySource? = null) =
        activity(fromMinute, minutes, "health_connect:steps:s", origin)

    private fun workout(fromMinute: Int, minutes: Int, origin: JournalEntrySource? = null) =
        activity(fromMinute, minutes, "health_connect:exercise:w", origin, JournalIntensity.INTENSE)

    @Test
    fun stepsAloneLowerTheForecast() {
        assertTrue(forecast(steps(0, 30)).last() < forecast().last() - 1f)
    }

    @Test
    fun stepsInsideAWorkoutAddNothing() {
        val workout = workout(0, 60)
        assertSameForecast(forecast(workout), forecast(steps(0, 60), workout))
        assertSameForecast(forecast(workout), forecast(workout, steps(10, 15), steps(25, 15)))
    }

    @Test
    fun onlyTheStepsOutsideAWorkoutCount() {
        val workout = workout(20, 30)
        assertSameForecast(forecast(workout, activity(0, 20)), forecast(workout, steps(0, 40)))
        assertSameForecast(forecast(workout, activity(50, 20)), forecast(workout, steps(30, 40)))
        assertSameForecast(forecast(workout, activity(0, 20), activity(50, 10)), forecast(workout, steps(0, 60)))
    }

    @Test
    fun overlappingWorkoutsAreTakenOutOnce() {
        val first = workout(0, 30)
        val second = workout(20, 30)
        assertSameForecast(forecast(first, second, activity(50, 10)), forecast(first, second, steps(0, 60)))
    }

    @Test
    fun aWorkoutThatIsAddedMovedOrDeletedLaterChangesWhatItsStepsCountFor() {
        val steps = steps(0, 30)
        val alone = forecast(steps)
        assertSameForecast(forecast(workout(0, 30)), forecast(steps, workout(0, 30)))
        val moved = workout(60, 30)
        assertSameForecast(forecast(activity(0, 30), moved), forecast(steps, moved))
        assertSameForecast(alone, forecast(steps))
    }

    @Test
    fun aBatchShorterThanItsEffectGoesByItsOwnTime() {
        val workout = workout(0, 30)
        assertSameForecast(forecast(workout), forecast(workout, steps(28, 2)))
        val later = workout(3, 30)
        assertSameForecast(forecast(later, activity(0, 2)), forecast(later, steps(0, 2)))
    }

    @Test
    fun whatTheUserLoggedOrEditedCountsInFull() {
        val workout = workout(0, 60)
        assertSameForecast(
            forecast(workout, activity(0, 30)),
            forecast(workout, steps(0, 30, origin = JournalEntrySource.MANUAL)),
        )
        assertTrue(forecast(workout, activity(0, 30)).last() < forecast(workout).last() - 1f)
        // An imported workout whose details were edited is still that workout.
        val edited = workout(0, 60, origin = JournalEntrySource.MANUAL)
        assertSameForecast(forecast(edited), forecast(edited, steps(0, 30)))
        // Steps beside a workout the user logged by hand are not known to be the same walk.
        val logged = activity(0, 60)
        assertSameForecast(forecast(logged, activity(0, 30)), forecast(logged, steps(0, 30)))
    }
}
