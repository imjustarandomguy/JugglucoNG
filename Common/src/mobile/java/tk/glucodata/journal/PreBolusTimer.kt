package tk.glucodata.journal

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.Log
import tk.glucodata.MainActivity
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.UiRefreshBus
import tk.glucodata.journal.PreBolusTimerPolicy.ActivePreBolusTimer
import tk.glucodata.journal.PreBolusTimerPolicy.Evaluation

/**
 * Manages an active glucose-aware pre-bolus countdown timer.
 *
 * - Persists timer state in SharedPreferences so process restarts keep the countdown intact.
 * - Posts an ongoing native-chronometer countdown notification (zero wakeups while waiting)
 *   with "+5 min" and "Cancel" actions.
 * - Watches live glucose updates via [UiRefreshBus.events] ONLY while a timer is active so
 *   glucose dipping to the eat-early floor or dropping fast triggers an early "Time to eat" alert.
 * - Auto-cancels cleanly if carbs are logged before the countdown finishes.
 */
object PreBolusTimer {
    private const val LOG_ID = "PreBolusTimer"
    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val KEY_STARTED_AT = "pre_bolus_timer_started_at"
    private const val KEY_ENDS_AT = "pre_bolus_timer_ends_at"
    private const val KEY_DURATION_MIN = "pre_bolus_timer_duration_min"
    private const val KEY_DOSE_UNITS = "pre_bolus_timer_dose_units"
    private const val KEY_PRESET_NAME = "pre_bolus_timer_preset_name"
    private const val KEY_ACCENT_COLOR = "pre_bolus_timer_accent_color"
    private const val KEY_FLOOR_MGDL = "pre_bolus_timer_floor_mgdl"
    private const val KEY_DOSE_ENTRY_ID = "pre_bolus_timer_dose_entry_id"
    private const val KEY_DOSE_TIMESTAMP = "pre_bolus_timer_dose_timestamp"

    private const val PROGRESS_CHANNEL_ID = "pre_bolus_timer_progress"
    private const val ALERT_CHANNEL_ID = "pre_bolus_timer_ready"
    private const val PROGRESS_NOTIFICATION_ID = 81491
    private const val ALERT_NOTIFICATION_ID = 81492
    private const val URI_SCHEME = "tk.glucodata.pre-bolus-timer"
    private const val EXPIRED_RESTORE_ALERT_GRACE_MS = 5L * 60_000L
    private const val ALARM_EARLY_TOLERANCE_MS = 5_000L
    private const val CARB_CANCEL_PRE_START_GRACE_MS = 60_000L
    private const val PROGRESS_TIMEOUT_SLACK_MS = 60_000L
    private const val MGDL_PER_MMOLL = 18.0182f

    internal const val ACTION_COMPLETE = "tk.glucodata.pre_bolus_timer.COMPLETE"
    internal const val ACTION_EXTEND = "tk.glucodata.pre_bolus_timer.EXTEND"
    internal const val ACTION_CANCEL = "tk.glucodata.pre_bolus_timer.CANCEL"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val _activeTimer = MutableStateFlow<ActivePreBolusTimer?>(null)
    val activeTimer: StateFlow<ActivePreBolusTimer?> = _activeTimer.asStateFlow()

    @Volatile
    private var glucoseWatcherJob: Job? = null

    /** Restores any still-running timer after app/process startup. */
    @JvmStatic
    @JvmOverloads
    fun restoreIfActive(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        val stored = loadFromPrefs(app) ?: return
        if (stored.isExpired(nowMillis)) {
            if (nowMillis - stored.endsAtMillis <= EXPIRED_RESTORE_ALERT_GRACE_MS) {
                // Cold-start alarm delivery runs Applic.onCreate() before BroadcastReceiver.onReceive().
                // Deliver the completion alert here idempotently so the user never loses it.
                synchronized(stateLock) { _activeTimer.value = stored }
                finishWithAlert(app, stored, earlyReason = null)
            } else {
                cancel(app)
            }
            return
        }
        synchronized(stateLock) {
            _activeTimer.value = stored
        }
        armAlarm(app, stored.endsAtMillis)
        postProgressNotification(app, stored, nowMillis)
        startGlucoseWatcher(app)
    }

    /** Starts (or replaces) the pre-bolus countdown timer for a newly logged rapid bolus. */
    @JvmStatic
    @JvmOverloads
    fun start(
        context: Context,
        durationMinutes: Int,
        doseUnits: Float,
        presetName: String,
        accentColorArgb: Int,
        doseTimestampMillis: Long = System.currentTimeMillis(),
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val app = context.applicationContext
        val clampedMinutes = durationMinutes.coerceIn(
            PreBolusTimerPolicy.MIN_DURATION_MINUTES,
            PreBolusTimerPolicy.MAX_DURATION_MINUTES,
        )
        val isMmol = runCatching { Natives.getunit() == 1 }.getOrDefault(false)
        val targetLow = runCatching { Natives.targetlow() }.getOrDefault(0f)
        val floorMgDl = PreBolusTimerPolicy.resolveEatEarlyFloorMgDl(targetLow, isMmol)
        val anchorStart = doseTimestampMillis.coerceAtMost(nowMillis)
        val endsAt = anchorStart + clampedMinutes * 60_000L
        val timer = ActivePreBolusTimer(
            startedAtMillis = anchorStart,
            endsAtMillis = endsAt,
            durationMinutes = clampedMinutes,
            doseUnits = doseUnits,
            presetName = presetName.trim(),
            accentColorArgb = accentColorArgb,
            eatEarlyFloorMgDl = floorMgDl,
            doseEntryId = null,
            doseTimestampMillis = doseTimestampMillis,
        )
        if (timer.isExpired(nowMillis)) {
            cancel(app)
            postAlertNotification(app, timer, earlyReason = null)
            return
        }
        synchronized(stateLock) {
            saveToPrefs(app, timer)
            _activeTimer.value = timer
        }
        cancelNotification(app, ALERT_NOTIFICATION_ID)
        armAlarm(app, timer.endsAtMillis)
        postProgressNotification(app, timer, nowMillis)
        startGlucoseWatcher(app)
        scope.launch { evaluateCurrentSnapshot(app) }
        Log.i(LOG_ID, "started ${clampedMinutes}m pre-bolus timer for ${PreBolusTimerPolicy.formatCompactUnits(doseUnits)}U ${timer.presetName}")
    }

    /** Adds [PreBolusTimerPolicy.EXTEND_MINUTES] minutes to an active timer. */
    fun extend(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        val updated = synchronized(stateLock) {
            val current = _activeTimer.value ?: loadFromPrefs(app) ?: return
            val newEnd = maxOf(current.endsAtMillis, nowMillis) + PreBolusTimerPolicy.EXTEND_MINUTES * 60_000L
            val next = current.copy(
                endsAtMillis = newEnd,
                durationMinutes = current.durationMinutes + PreBolusTimerPolicy.EXTEND_MINUTES,
            )
            saveToPrefs(app, next)
            _activeTimer.value = next
            next
        }
        armAlarm(app, updated.endsAtMillis)
        postProgressNotification(app, updated, nowMillis)
        startGlucoseWatcher(app)
        Log.i(LOG_ID, "extended pre-bolus timer by +${PreBolusTimerPolicy.EXTEND_MINUTES}m")
    }

    /** Cancels any active pre-bolus timer and dismisses its progress notification. */
    @JvmStatic
    fun cancel(context: Context) {
        val app = context.applicationContext
        clearState(app)
        cancelAlarm(app)
        cancelNotification(app, PROGRESS_NOTIFICATION_ID)
    }

    /**
     * Auto-cancels an active pre-bolus countdown once carbs are logged for the current meal.
     * Historical/backdated carb entries (from before the bolus was logged) are ignored so
     * delayed Nightscout/Clone/Health Connect syncs never cancel a live pre-bolus wait.
     */
    @JvmStatic
    @JvmOverloads
    fun onCarbsLogged(
        context: Context,
        carbTimestampMillis: Long = System.currentTimeMillis(),
    ) {
        val app = context.applicationContext
        val active = synchronized(stateLock) {
            _activeTimer.value ?: loadFromPrefs(app)
        } ?: return
        if (carbTimestampMillis < active.startedAtMillis - CARB_CANCEL_PRE_START_GRACE_MS) {
            return
        }
        cancel(app)
        cancelNotification(app, ALERT_NOTIFICATION_ID)
        Log.i(LOG_ID, "cancelled pre-bolus timer after carbs logged")
    }

    /** Links an active pre-bolus timer to its persisted journal row id once written. */
    @JvmStatic
    fun onInsulinEntrySaved(
        context: Context,
        entryId: Long,
        timestampMillis: Long,
        doseUnits: Float?,
    ) {
        if (entryId <= 0L) return
        val app = context.applicationContext
        synchronized(stateLock) {
            val active = _activeTimer.value ?: loadFromPrefs(app) ?: return
            if (active.doseEntryId != null) return
            if (!matchesUnlinkedDose(active, timestampMillis, doseUnits)) return
            val linked = active.copy(doseEntryId = entryId)
            saveToPrefs(app, linked)
            _activeTimer.value = linked
        }
    }

    /** Cancels an active pre-bolus timer when the insulin entry that started it is deleted. */
    @JvmStatic
    fun onInsulinEntryDeleted(
        context: Context,
        entryId: Long,
        timestampMillis: Long,
        doseUnits: Float?,
    ) {
        val app = context.applicationContext
        val cancelled = synchronized(stateLock) {
            val active = _activeTimer.value ?: loadFromPrefs(app) ?: return
            val linkedId = active.doseEntryId
            val matches = if (linkedId != null) {
                linkedId == entryId
            } else {
                matchesUnlinkedDose(active, timestampMillis, doseUnits)
            }
            if (!matches) return
            clearStateLocked(app)
            true
        }
        if (!cancelled) return
        cancelAlarm(app)
        cancelNotification(app, PROGRESS_NOTIFICATION_ID)
        cancelNotification(app, ALERT_NOTIFICATION_ID)
        Log.i(LOG_ID, "cancelled pre-bolus timer after insulin entry $entryId deleted")
    }

    /** Cancels any active pre-bolus timer when all journal entries are deleted. */
    @JvmStatic
    fun onAllEntriesDeleted(context: Context) {
        val app = context.applicationContext
        val cancelled = synchronized(stateLock) {
            if ((_activeTimer.value ?: loadFromPrefs(app)) == null) return
            clearStateLocked(app)
            true
        }
        if (!cancelled) return
        cancelAlarm(app)
        cancelNotification(app, PROGRESS_NOTIFICATION_ID)
        cancelNotification(app, ALERT_NOTIFICATION_ID)
        Log.i(LOG_ID, "cancelled pre-bolus timer after all journal entries deleted")
    }

    private fun matchesUnlinkedDose(
        timer: ActivePreBolusTimer,
        timestampMillis: Long,
        doseUnits: Float?,
    ): Boolean {
        if (timestampMillis != timer.doseTimestampMillis) return false
        if (doseUnits == null || !doseUnits.isFinite()) return false
        return kotlin.math.abs(doseUnits - timer.doseUnits) < 0.001f
    }

    internal fun handleAction(context: Context, action: String?) {
        val app = context.applicationContext
        when (action) {
            ACTION_COMPLETE -> onAlarmComplete(app)
            ACTION_EXTEND -> extend(app)
            ACTION_CANCEL -> cancel(app)
        }
    }

    /** Evaluates a live glucose reading against an active timer; exposed internally for tests. */
    internal fun evaluateLiveReading(
        context: Context,
        glucoseMgDl: Float,
        rateMgDlPerMin: Float?,
        readingTimeMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): Evaluation? {
        val app = context.applicationContext
        val timer = synchronized(stateLock) { _activeTimer.value ?: loadFromPrefs(app) } ?: return null
        val decision = PreBolusTimerPolicy.evaluate(
            timer = timer,
            nowMillis = nowMillis,
            glucoseMgDl = glucoseMgDl,
            rateMgDlPerMin = rateMgDlPerMin,
            readingTimeMillis = readingTimeMillis,
        )
        when (decision) {
            is Evaluation.Complete -> finishWithAlert(app, timer, earlyReason = null)
            is Evaluation.EatEarlyBelowFloor -> {
                val isMmol = runCatching { Natives.getunit() == 1 }.getOrDefault(false)
                val bgText = PreBolusTimerPolicy.formatGlucoseForDisplay(decision.glucoseMgDl, isMmol)
                finishWithAlert(
                    app,
                    timer,
                    earlyReason = app.getString(R.string.pre_bolus_eat_early_floor, bgText),
                )
            }
            is Evaluation.EatEarlyDroppingFast -> {
                val isMmol = runCatching { Natives.getunit() == 1 }.getOrDefault(false)
                val bgText = PreBolusTimerPolicy.formatGlucoseForDisplay(decision.glucoseMgDl, isMmol)
                finishWithAlert(
                    app,
                    timer,
                    earlyReason = app.getString(R.string.pre_bolus_eat_early_dropping, bgText),
                )
            }
            is Evaluation.Waiting -> Unit
        }
        return decision
    }

    private fun onAlarmComplete(app: Context, nowMillis: Long = System.currentTimeMillis()) {
        val timer = synchronized(stateLock) { _activeTimer.value ?: loadFromPrefs(app) } ?: return
        // Stale alarm racing with "+5 min" extend or early inexact delivery: re-arm instead of alerting early.
        if (nowMillis + ALARM_EARLY_TOLERANCE_MS < timer.endsAtMillis) {
            armAlarm(app, timer.endsAtMillis)
            return
        }
        finishWithAlert(app, timer, earlyReason = null)
    }

    private fun finishWithAlert(app: Context, timer: ActivePreBolusTimer, earlyReason: String?) {
        val cleared = synchronized(stateLock) {
            val current = _activeTimer.value ?: loadFromPrefs(app) ?: return@synchronized false
            if (current.startedAtMillis != timer.startedAtMillis || current.endsAtMillis != timer.endsAtMillis) {
                return@synchronized false
            }
            clearStateLocked(app)
            true
        }
        if (!cleared) return
        cancelAlarm(app)
        cancelNotification(app, PROGRESS_NOTIFICATION_ID)
        postAlertNotification(app, timer, earlyReason)
    }

    private fun startGlucoseWatcher(app: Context) {
        synchronized(stateLock) {
            if (glucoseWatcherJob?.isActive == true) return
            glucoseWatcherJob = scope.launch {
                UiRefreshBus.events.collect { event ->
                    if (event != UiRefreshBus.Event.DataChanged) return@collect
                    val shouldContinue = synchronized(stateLock) {
                        if (_activeTimer.value == null) {
                            stopGlucoseWatcherLocked()
                            false
                        } else {
                            true
                        }
                    }
                    if (!shouldContinue) return@collect
                    evaluateCurrentSnapshot(app)
                }
            }
        }
    }

    private fun evaluateCurrentSnapshot(app: Context) {
        val snapshot = runCatching { CurrentDisplaySource.resolveCurrent() }.getOrNull() ?: return
        val primary = snapshot.primaryValue
        if (!primary.isFinite() || primary <= 0.1f) return
        val mgdl = if (snapshot.isMmol) primary * MGDL_PER_MMOLL else primary
        evaluateLiveReading(
            context = app,
            glucoseMgDl = mgdl,
            rateMgDlPerMin = snapshot.rate.takeIf { it.isFinite() },
            readingTimeMillis = snapshot.timeMillis,
        )
    }

    private fun stopGlucoseWatcherLocked() {
        glucoseWatcherJob?.cancel()
        glucoseWatcherJob = null
    }

    private fun clearState(app: Context) {
        synchronized(stateLock) { clearStateLocked(app) }
    }

    private fun clearStateLocked(app: Context) {
        _activeTimer.value = null
        stopGlucoseWatcherLocked()
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_STARTED_AT)
            .remove(KEY_ENDS_AT)
            .remove(KEY_DURATION_MIN)
            .remove(KEY_DOSE_UNITS)
            .remove(KEY_PRESET_NAME)
            .remove(KEY_ACCENT_COLOR)
            .remove(KEY_FLOOR_MGDL)
            .remove(KEY_DOSE_ENTRY_ID)
            .remove(KEY_DOSE_TIMESTAMP)
            .apply()
    }

    private fun saveToPrefs(app: Context, timer: ActivePreBolusTimer) {
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_STARTED_AT, timer.startedAtMillis)
            .putLong(KEY_ENDS_AT, timer.endsAtMillis)
            .putInt(KEY_DURATION_MIN, timer.durationMinutes)
            .putFloat(KEY_DOSE_UNITS, timer.doseUnits)
            .putString(KEY_PRESET_NAME, timer.presetName)
            .putInt(KEY_ACCENT_COLOR, timer.accentColorArgb)
            .putFloat(KEY_FLOOR_MGDL, timer.eatEarlyFloorMgDl)
            .putLong(KEY_DOSE_ENTRY_ID, timer.doseEntryId ?: -1L)
            .putLong(KEY_DOSE_TIMESTAMP, timer.doseTimestampMillis)
            .apply()
    }

    private fun loadFromPrefs(app: Context): ActivePreBolusTimer? {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val endsAt = prefs.getLong(KEY_ENDS_AT, 0L)
        val startedAt = prefs.getLong(KEY_STARTED_AT, 0L)
        if (endsAt <= 0L || startedAt <= 0L) return null
        val storedEntryId = prefs.getLong(KEY_DOSE_ENTRY_ID, -1L).takeIf { it > 0L }
        val storedDoseTimestamp = prefs.getLong(KEY_DOSE_TIMESTAMP, startedAt).takeIf { it > 0L } ?: startedAt
        return ActivePreBolusTimer(
            startedAtMillis = startedAt,
            endsAtMillis = endsAt,
            durationMinutes = prefs.getInt(KEY_DURATION_MIN, 15),
            doseUnits = prefs.getFloat(KEY_DOSE_UNITS, 0f),
            presetName = prefs.getString(KEY_PRESET_NAME, "").orEmpty(),
            accentColorArgb = prefs.getInt(KEY_ACCENT_COLOR, 0xFF4F78A8.toInt()),
            eatEarlyFloorMgDl = prefs.getFloat(KEY_FLOOR_MGDL, PreBolusTimerPolicy.DEFAULT_EAT_EARLY_FLOOR_MGDL),
            doseEntryId = storedEntryId,
            doseTimestampMillis = storedDoseTimestamp,
        )
    }

    private fun postProgressNotification(app: Context, timer: ActivePreBolusTimer, nowMillis: Long) {
        val manager = notificationManager(app) ?: return
        ensureChannels(app, manager)
        val doseSummary = doseSummaryText(app, timer)
        val openApp = PendingIntent.getActivity(
            app,
            0,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val timeoutMs = timer.remainingMillis(nowMillis) + PROGRESS_TIMEOUT_SLACK_MS
        val builder = NotificationCompat.Builder(app, PROGRESS_CHANNEL_ID)
            .setSmallIcon(R.drawable.novalue)
            .setContentTitle(app.getString(R.string.pre_bolus_notification_title, doseSummary))
            .setContentText(app.getString(R.string.pre_bolus_notification_waiting))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setWhen(timer.endsAtMillis)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setTimeoutAfter(timeoutMs)
            .setColor(timer.accentColorArgb)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .addAction(
                0,
                app.getString(R.string.pre_bolus_action_extend_5m),
                actionBroadcast(app, ACTION_EXTEND),
            )
            .addAction(
                0,
                app.getString(R.string.cancel),
                actionBroadcast(app, ACTION_CANCEL),
            )
        manager.notify(PROGRESS_NOTIFICATION_ID, builder.build())
    }

    private fun postAlertNotification(app: Context, timer: ActivePreBolusTimer, earlyReason: String?) {
        val manager = notificationManager(app) ?: return
        ensureChannels(app, manager)
        val doseSummary = doseSummaryText(app, timer)
        val openApp = PendingIntent.getActivity(
            app,
            1,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (earlyReason != null) {
            app.getString(R.string.pre_bolus_eat_early_title)
        } else {
            app.getString(R.string.pre_bolus_ready_title)
        }
        val body = earlyReason ?: app.getString(
            R.string.pre_bolus_ready_body,
            timer.durationMinutes,
            doseSummary,
        )
        val builder = NotificationCompat.Builder(app, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.novalue)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setColor(timer.accentColorArgb)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        manager.notify(ALERT_NOTIFICATION_ID, builder.build())
    }

    private fun doseSummaryText(app: Context, timer: ActivePreBolusTimer): String {
        val amount = app.getString(R.string.unit_insulin_value, PreBolusTimerPolicy.formatCompactUnits(timer.doseUnits))
        val name = timer.presetName.ifBlank { app.getString(R.string.journal_type_insulin) }
        return "$amount $name"
    }

    private fun notificationManager(app: Context): NotificationManager? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    }

    private fun ensureChannels(app: Context, manager: NotificationManager) {
        if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    app.getString(R.string.pre_bolus_channel_progress),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = app.getString(R.string.pre_bolus_channel_progress_desc)
                    setShowBadge(false)
                }
            )
        }
        if (manager.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    app.getString(R.string.pre_bolus_channel_ready),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = app.getString(R.string.pre_bolus_channel_ready_desc)
                }
            )
        }
    }

    private fun cancelNotification(app: Context, id: Int) {
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(id)
    }

    private fun armAlarm(app: Context, triggerAtMillis: Long) {
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pendingIntent = actionBroadcast(app, ACTION_COMPLETE)
        val exactAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        try {
            if (exactAllowed) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        } catch (e: SecurityException) {
            Log.stack(LOG_ID, "exact alarm denied, falling back", e)
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
        }
    }

    private fun cancelAlarm(app: Context) {
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val existing = PendingIntent.getBroadcast(
            app,
            0,
            receiverIntent(app, ACTION_COMPLETE),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return
        alarmManager.cancel(existing)
        existing.cancel()
    }

    private fun actionBroadcast(app: Context, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            app,
            0,
            receiverIntent(app, action),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun receiverIntent(app: Context, action: String): Intent =
        Intent(app, PreBolusTimerReceiver::class.java)
            .setAction(action)
            .setData(Uri.parse("$URI_SCHEME://${action.substringAfterLast('.').lowercase()}"))
}
