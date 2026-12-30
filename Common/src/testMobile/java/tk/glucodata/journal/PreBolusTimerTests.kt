package tk.glucodata.journal

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.journal.PreBolusTimerPolicy.ActivePreBolusTimer
import tk.glucodata.journal.PreBolusTimerPolicy.Evaluation

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PreBolusTimerTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PreBolusTimerTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var app: TestApplication
    private var previousApp: Applic? = null
    private val minute = 60_000L
    private val startMs = 1_797_000_000_000L
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms

    @Before
    fun setUp() {
        previousApp = Applic.app
        app = ApplicationProvider.getApplicationContext()
        Applic.app = app
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        PreBolusTimer.cancel(app)
    }

    @After
    fun tearDown() {
        PreBolusTimer.cancel(app)
        Applic.app = previousApp
    }

    @Test
    fun policyDerivesSafeEatEarlyFloorFromTargetLow() {
        assertEquals(88f, PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(70f, isMmol = false), 0.1f)
        assertEquals(90.07f, PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(4.0f, isMmol = true), 0.2f)
        assertEquals(75f, PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(40f, isMmol = false), 0.1f)
        assertEquals(110f, PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(120f, isMmol = false), 0.1f)
        assertEquals(PreBolusTimerPolicy.DEFAULT_EAT_EARLY_FLOOR_MGDL, PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(0f, isMmol = true), 0.1f)
    }

    @Test
    fun policyEvaluatesCompletionEarlyFloorDroppingFastAndStaleReadings() {
        val timer = ActivePreBolusTimer(
            startedAtMillis = startMs,
            endsAtMillis = startMs + 15 * minute,
            durationMinutes = 15,
            doseUnits = 5f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            eatEarlyFloorMgDl = 90f,
        )

        // Stable above floor -> keep waiting
        assertTrue(
            PreBolusTimerPolicy.evaluate(
                timer, nowMillis = startMs + 5 * minute, glucoseMgDl = 135f, rateMgDlPerMin = -0.3f, readingTimeMillis = startMs + 5 * minute,
            ) is Evaluation.Waiting
        )

        // Below floor -> eat early
        assertTrue(
            PreBolusTimerPolicy.evaluate(
                timer, nowMillis = startMs + 5 * minute, glucoseMgDl = 88f, rateMgDlPerMin = 0f, readingTimeMillis = startMs + 5 * minute,
            ) is Evaluation.EatEarlyBelowFloor
        )

        // Dropping fast within buffer above floor -> eat early
        assertTrue(
            PreBolusTimerPolicy.evaluate(
                timer, nowMillis = startMs + 5 * minute, glucoseMgDl = 110f, rateMgDlPerMin = -1.8f, readingTimeMillis = startMs + 5 * minute,
            ) is Evaluation.EatEarlyDroppingFast
        )

        // Fresh 3-min-old Dexcom reading at timer start (still <= 6 min old) -> eat early immediately
        assertTrue(
            PreBolusTimerPolicy.evaluate(
                timer, nowMillis = startMs, glucoseMgDl = 85f, rateMgDlPerMin = -0.5f, readingTimeMillis = startMs - 3 * minute,
            ) is Evaluation.EatEarlyBelowFloor
        )

        // Stale reading from before freshness window -> ignore and keep waiting
        assertTrue(
            PreBolusTimerPolicy.evaluate(
                timer, nowMillis = startMs + 5 * minute, glucoseMgDl = 80f, rateMgDlPerMin = -2.0f, readingTimeMillis = startMs - 10 * minute,
            ) is Evaluation.Waiting
        )

        // Timer elapsed -> complete
        assertEquals(
            Evaluation.Complete,
            PreBolusTimerPolicy.evaluate(timer, nowMillis = startMs + 15 * minute),
        )
    }

    @Test
    fun startExtendAndCarbsAutoCancelUpdateStateAlarmAndNotifications() {
        PreBolusTimer.start(app, durationMinutes = 15, doseUnits = 4.5f, presetName = "Admelog", accentColorArgb = 0xFFF06292.toInt(), doseTimestampMillis = startMs, nowMillis = startMs)
        val active = PreBolusTimer.activeTimer.value
        assertNotNull(active)
        assertEquals(startMs + 15 * minute, active!!.endsAtMillis)
        assertEquals(1, alarms.size)
        assertEquals(1, notifications.size)

        PreBolusTimer.extend(app, nowMillis = startMs + 2 * minute)
        assertEquals(startMs + 20 * minute, PreBolusTimer.activeTimer.value!!.endsAtMillis)

        // Historical carbs from an hour ago must NOT cancel an active timer.
        PreBolusTimer.onCarbsLogged(app, carbTimestampMillis = startMs - 60 * minute)
        assertNotNull("backdated carbs must not cancel active timer", PreBolusTimer.activeTimer.value)

        // Carbs logged for the current meal DO cancel the timer.
        PreBolusTimer.onCarbsLogged(app, carbTimestampMillis = startMs + 5 * minute)
        assertNull(PreBolusTimer.activeTimer.value)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun liveEarlyEatReadingCompletesTimerAndPostsHighPriorityAlert() {
        PreBolusTimer.start(app, durationMinutes = 15, doseUnits = 4f, presetName = "Admelog", accentColorArgb = 0xFFF06292.toInt(), doseTimestampMillis = startMs, nowMillis = startMs)
        val decision = PreBolusTimer.evaluateLiveReading(
            context = app,
            glucoseMgDl = 82f,
            rateMgDlPerMin = -0.8f,
            readingTimeMillis = startMs + 4 * minute,
            nowMillis = startMs + 4 * minute,
        )
        assertTrue(decision is Evaluation.EatEarlyBelowFloor)
        assertNull("timer cleared after early-eat alert", PreBolusTimer.activeTimer.value)
        assertEquals("ready alert posted and progress dismissed", 1, notifications.size)
    }

    @Test
    fun backdatedBolusAnchorsTimerToInjectionTime() {
        val injectedAt = startMs - 8 * minute
        PreBolusTimer.start(
            app,
            durationMinutes = 15,
            doseUnits = 4f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = injectedAt,
            nowMillis = startMs,
        )
        val active = PreBolusTimer.activeTimer.value
        assertNotNull(active)
        assertEquals(injectedAt + 15 * minute, active!!.endsAtMillis)
        assertEquals(7 * minute, active.remainingMillis(startMs))
    }

    @Test
    fun coldStartRestoreDeliversRecentlyExpiredAlertIdempotently() {
        PreBolusTimer.start(app, durationMinutes = 10, doseUnits = 3f, presetName = "Admelog", accentColorArgb = 0xFFF06292.toInt(), doseTimestampMillis = startMs, nowMillis = startMs)
        PreBolusTimer.restoreIfActive(app, nowMillis = startMs + 10 * minute + 2_000L)
        assertNull(PreBolusTimer.activeTimer.value)
        assertEquals("Time to eat alert posted on cold-start expiry", 1, notifications.size)
        PreBolusTimer.handleAction(app, PreBolusTimer.ACTION_COMPLETE)
        assertEquals(1, notifications.size)
    }

    @Test
    fun alarmCompletionPostsTimeToEatNotificationAndClearsState() {
        val now = System.currentTimeMillis()
        PreBolusTimer.start(
            app,
            durationMinutes = 10,
            doseUnits = 3f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = now - 10 * minute + 1_000L,
            nowMillis = now,
        )
        PreBolusTimer.handleAction(app, PreBolusTimer.ACTION_COMPLETE)
        assertNull(PreBolusTimer.activeTimer.value)
        assertEquals(1, notifications.size)
    }

    @Test
    fun earlyAlarmAfterExtendRearmsInsteadOfAlertingEarly() {
        val now = System.currentTimeMillis()
        PreBolusTimer.start(
            app,
            durationMinutes = 10,
            doseUnits = 3f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = now,
            nowMillis = now,
        )
        PreBolusTimer.extend(app, nowMillis = now)
        PreBolusTimer.handleAction(app, PreBolusTimer.ACTION_COMPLETE)
        assertNotNull("extended timer must remain active", PreBolusTimer.activeTimer.value)
    }

    @Test
    fun deletingLinkedInsulinEntryCancelsTimerAndDismissesNotification() {
        val doseTime = startMs + 2 * minute // slight future timestamp to verify un-clamped matching
        PreBolusTimer.start(
            app,
            durationMinutes = 15,
            doseUnits = 4.5f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = doseTime,
            nowMillis = startMs,
        )
        PreBolusTimer.onInsulinEntrySaved(app, entryId = 42L, timestampMillis = doseTime, doseUnits = 4.5f)
        assertEquals(42L, PreBolusTimer.activeTimer.value?.doseEntryId)
        assertEquals(1, notifications.size)

        // Deleting an unrelated older insulin entry must NOT cancel the active timer.
        PreBolusTimer.onInsulinEntryDeleted(app, entryId = 17L, timestampMillis = startMs - 60 * minute, doseUnits = 4.5f)
        assertNotNull("unrelated entry deletion must keep timer active", PreBolusTimer.activeTimer.value)
        assertEquals(1, notifications.size)

        // Deleting the linked entry (even if its dose/timestamp were edited) cancels the timer and notification.
        PreBolusTimer.onInsulinEntryDeleted(app, entryId = 42L, timestampMillis = doseTime + minute, doseUnits = 5.0f)
        assertNull("linked entry deletion must clear timer", PreBolusTimer.activeTimer.value)
        assertTrue("linked entry deletion must dismiss notification", notifications.isEmpty())
    }

    @Test
    fun deletingUnlinkedInsulinEntryMatchesByTimestampAndDose() {
        PreBolusTimer.start(
            app,
            durationMinutes = 15,
            doseUnits = 3.0f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = startMs,
            nowMillis = startMs,
        )
        // Non-matching dose does not cancel
        PreBolusTimer.onInsulinEntryDeleted(app, entryId = 99L, timestampMillis = startMs, doseUnits = 6.0f)
        assertNotNull(PreBolusTimer.activeTimer.value)

        // Matching timestamp + dose cancels even before entryId was linked
        PreBolusTimer.onInsulinEntryDeleted(app, entryId = 99L, timestampMillis = startMs, doseUnits = 3.0f)
        assertNull(PreBolusTimer.activeTimer.value)
        assertTrue(notifications.isEmpty())
    }

    @Test
    fun deletingAllEntriesCancelsActiveTimer() {
        PreBolusTimer.start(
            app,
            durationMinutes = 15,
            doseUnits = 4.0f,
            presetName = "Admelog",
            accentColorArgb = 0xFFF06292.toInt(),
            doseTimestampMillis = startMs,
            nowMillis = startMs,
        )
        PreBolusTimer.onAllEntriesDeleted(app)
        assertNull(PreBolusTimer.activeTimer.value)
        assertTrue(notifications.isEmpty())
    }
}
