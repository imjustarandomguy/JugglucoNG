package tk.glucodata.journal

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.SettingsExporter
import tk.glucodata.data.food.FoodLibraryDatabase

/** The basal reminders' alarms on a real AlarmManager: set after a restore, quiet when told to be. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = InsulinReminderAlarmTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class InsulinReminderAlarmTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    private lateinit var app: TestApplication
    private lateinit var history: HistoryDatabase
    private lateinit var foods: FoodLibraryDatabase
    private var previousApp: Applic? = null
    private val prefs get() = app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications

    @Before
    fun open() {
        previousApp = Applic.app
        app = ApplicationProvider.getApplicationContext()
        Applic.app = app
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        history = Room.inMemoryDatabaseBuilder(app, HistoryDatabase::class.java).allowMainThreadQueries().build()
        foods = Room.inMemoryDatabaseBuilder(app, FoodLibraryDatabase::class.java).allowMainThreadQueries().build()
        setSingleton(HistoryDatabase::class.java, "INSTANCE", history)
        setSingleton(FoodLibraryDatabase::class.java, "instance", foods)
    }

    @After
    fun close() {
        InsulinReminders.preFireSyncForTests = null
        setSingleton(HistoryDatabase::class.java, "INSTANCE", null)
        setSingleton(FoodLibraryDatabase::class.java, "instance", null)
        history.close()
        foods.close()
        Applic.app = previousApp
    }

    @Test
    fun aRestoredBackupSetsItsRemindersOnThisPhone() {
        assertTrue(alarms.isEmpty())
        restore()

        // The backup's own list of alarms names one this phone never set; the presets decide.
        val alarm = alarms.single()
        val at = Calendar.getInstance().apply { timeInMillis = alarm.triggerAtTime }
        assertEquals(21 * 60, at.get(Calendar.HOUR_OF_DAY) * 60 + at.get(Calendar.MINUTE))
        assertTrue(alarm.triggerAtTime > System.currentTimeMillis())
        assertEquals(setOf("$PRESET:1260"), prefs.getStringSet("insulin_reminder_alarm_slots", null))
        assertEquals(listOf(1260), presetReminderTimes())
    }

    @Test
    fun aReminderSpeaksOnlyWhileTheJournalAndItsInsulinLibraryAreOn() {
        restore()
        for (switch in listOf("dashboard_journal_insulin_library_enabled", "dashboard_journal_enabled")) {
            assertTrue(prefs.edit().putBoolean(switch, false).commit())
            ring()
            assertTrue("$switch off", notifications.isEmpty())
            // The next day's alarm is set all the same, for when it is on again.
            assertEquals(1, alarms.size)
            assertTrue(prefs.edit().putBoolean(switch, true).commit())
        }
        ring()
        assertEquals(1, notifications.size)
    }

    @Test
    fun preFireExternalSyncSuppressesReminderWhenDoseArrivesJustInTime() {
        restore()
        val now = System.currentTimeMillis()
        val intent: Intent = Intent(shadowOf(alarms.single().operation).savedIntent)
            .putExtra("due_at", now)
            .putExtra("scheduled_for", now)
        InsulinReminders.preFireSyncForTests = {
            tk.glucodata.data.journal.JournalRepository().upsertEntry(
                tk.glucodata.data.journal.JournalEntryInput(
                    timestamp = now - 60_000L,
                    type = tk.glucodata.data.journal.JournalEntryType.INSULIN,
                    title = "Tresiba",
                    amount = 18f,
                    insulinPresetId = PRESET.toLong(),
                    source = tk.glucodata.data.journal.JournalEntrySource.NIGHTSCOUT,
                )
            )
        }
        val done = CountDownLatch(1)
        InsulinReminders.handleAsync(app, intent) { done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertTrue("reminder must stay silent when pre-fire sync imports the dose", notifications.isEmpty())
    }

    @Test
    fun preFireExternalSyncFailureDoesNotSuppressReminder() {
        restore()
        InsulinReminders.preFireSyncForTests = {
            throw java.io.IOException("offline")
        }
        ring()
        assertEquals(1, notifications.size)
    }

    @Test
    fun importedExternalInsulinDoseDismissesAlreadyPostedReminderIncludingTitleMatch() = runBlocking {
        restore()
        InsulinReminders.preFireSyncForTests = {}
        ring()
        assertEquals(1, notifications.size)

        // Backdated dose from 2 days ago must NOT dismiss tonight's active reminder.
        val oldEntry = tk.glucodata.data.journal.JournalEntry(
            id = 100L,
            timestamp = System.currentTimeMillis() - 48L * 60L * 60L * 1000L,
            sensorSerial = null,
            type = tk.glucodata.data.journal.JournalEntryType.INSULIN,
            title = "Tresiba",
            note = null,
            amount = 18f,
            glucoseValueMgDl = null,
            durationMinutes = null,
            intensity = null,
            insulinPresetId = PRESET.toLong(),
            foodId = null,
            proteinGrams = null,
            fatGrams = null,
            source = tk.glucodata.data.journal.JournalEntrySource.NIGHTSCOUT,
            sourceRecordId = null,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        InsulinReminders.dismissMatchingActiveReminders(app, oldEntry)
        assertEquals("historical backfill must not clear active reminder", 1, notifications.size)

        // Current Nightscout dose matched only by preset title (insulinPresetId = null) MUST dismiss.
        val currentTitleOnly = oldEntry.copy(
            id = 101L,
            timestamp = System.currentTimeMillis(),
            insulinPresetId = null,
        )
        InsulinReminders.dismissMatchingActiveReminders(app, currentTitleOnly)
        assertTrue("current external title-matched dose must clear active reminder", notifications.isEmpty())
    }

    @Test
    fun asymmetricSplitBasalScheduleHasNoDeadZoneBetweenSlots() {
        val splitPreset = tk.glucodata.data.journal.JournalInsulinPreset(
            id = PRESET.toLong(),
            displayName = "Levemir",
            onsetMinutes = 60,
            durationMinutes = 1440,
            accentColor = 0,
            curveJson = "[]",
            isBuiltIn = false,
            isArchived = false,
            countsTowardIob = false,
            sortOrder = 0,
            reminderTimes = listOf(8 * 60, 22 * 60), // 10h / 14h asymmetric split
        )
        // Check at 14:00 (6h after 08:00, 8h before 22:00 — previously a dead zone under before-gap horizon).
        val checkAt = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 14)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dose = tk.glucodata.data.journal.JournalEntry(
            id = 200L,
            timestamp = checkAt,
            sensorSerial = null,
            type = tk.glucodata.data.journal.JournalEntryType.INSULIN,
            title = "Levemir",
            note = null,
            amount = 10f,
            glucoseValueMgDl = null,
            durationMinutes = null,
            intensity = null,
            insulinPresetId = PRESET.toLong(),
            foodId = null,
            proteinGrams = null,
            fatGrams = null,
            source = tk.glucodata.data.journal.JournalEntrySource.NIGHTSCOUT,
            sourceRecordId = null,
            createdAt = checkAt,
            updatedAt = checkAt,
        )
        assertTrue(
            "asymmetric split-basal dose logged at 14:00 must still cover the 08:00 slot",
            InsulinReminders.coversAnyCurrentReminderWindow(splitPreset, dose, checkAt),
        )
    }

    private fun restore() = runBlocking {
        SettingsExporter.importPayload(app, backup()).getOrThrow()
        Unit
    }

    /** Delivers the alarm that is set, as AlarmManager would. */
    private fun ring() {
        val intent: Intent = shadowOf(alarms.single().operation).savedIntent
        val done = CountDownLatch(1)
        InsulinReminders.handleAsync(app, intent) { done.countDown() }
        assertTrue(done.await(20, TimeUnit.SECONDS))
    }

    private fun presetReminderTimes(): List<Int> = runBlocking {
        tk.glucodata.data.journal.JournalRepository().getInsulinPresetsSnapshot().single().reminderTimes
    }

    private fun backup() = JSONObject()
        .put("schema", SettingsExporter.SCHEMA)
        .put("schemaVersion", 4)
        .put("sharedPreferences", JSONObject().put("tk.glucodata_preferences", JSONObject().put("values", JSONObject()
            .put("insulin_reminder_alarm_slots", JSONObject().put("type", "string_set")
                .put("value", JSONArray().put("99:480"))))))
        .put("nativeSettingsFiles", JSONObject())
        .put("journalData", JSONObject()
            .put("entries", JSONArray())
            .put("insulinPresets", JSONArray().put(JSONObject()
                .put("id", PRESET).put("displayName", "Tresiba")
                .put("onsetMinutes", 60).put("durationMinutes", 2520).put("accentColor", 0)
                .put("countsTowardIob", false).put("defaultDose", 18.0).put("reminderTimes", "1260")))
            .put("foods", JSONArray())
            .put("foodDetails", JSONArray())
            .put("cloneTombstones", JSONArray()))

    private fun setSingleton(type: Class<*>, field: String, database: RoomDatabase?) {
        type.getDeclaredField(field).apply { isAccessible = true }.set(null, database)
    }

    private companion object {
        const val PRESET = 7
    }
}
