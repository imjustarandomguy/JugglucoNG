package tk.glucodata

import android.content.Context
import kotlin.math.round
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertDeliveryMode
import tk.glucodata.alerts.AlertNotificationDismissAction
import tk.glucodata.alerts.AlertRepository
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.QuietWindow
import tk.glucodata.alerts.WearAlertDeliveryPreferences
import tk.glucodata.alerts.sanitizeAlertDurationSeconds
import tk.glucodata.alerts.sanitizeExpiryWarningMinutes
import tk.glucodata.alerts.sanitizeSoundDelaySeconds

/**
 * Phone → watch mirror for full built-in alert configurations.
 *
 * [WearToggleSync] only mirrors alert enablement and DND override as booleans, so the
 * watch evaluated alarms with its own local default thresholds, durations, sound/vibration
 * flags, and quiet/hysteresis rules (for example High 9.0 mmol/L on the watch against
 * 10.0 mmol/L on the phone, or audible alarms on the watch after sound was disabled on
 * the phone).
 *
 * The phone remains authoritative for configuration. Device-local fields (custom ringtone
 * content URIs, phone camera flash, sound volume, and haptic profile) are preserved on
 * the receiving watch.
 */
object WearAlertConfigSync {
    private const val LOG_ID = "WearAlertConfigSync"
    private const val MGDL_PER_MMOL = 18.0182f
    private const val NONE = "none"

    private const val KEY_UNIT = "unit"
    private const val KEY_REVISION = "rev"
    private const val PREFIX_GLOBAL = "g:"
    private const val PREFIX_ALERT = "a:"

    private const val SYNC_PREFS_NAME = "wear_alert_config_sync"
    private const val PREF_PHONE_REVISION = "phone_rev"
    private const val PREF_WATCH_APPLIED_REVISION = "watch_applied_rev"

    private val phoneRevisionLock = Any()
    private var lastPhoneRevision = 0L
    private val watchApplyLock = Any()

    private const val GLOBAL_SAME_DIR_SUPP = "sameDirSupp"
    private const val GLOBAL_ACK_HIGH_COV = "ackHighCov"
    private const val GLOBAL_DISMISS_ACTION = "dismissAction"
    private const val GLOBAL_QUIET_UNTIL = "quietUntil"
    private const val GLOBAL_QUIET_MODE = "quietMode"
    private const val GLOBAL_QUIET_BT_MIN = "quietBtMin"
    private const val GLOBAL_QUIET_BT_SCOPE = "quietBtScope"

    private const val F_ENABLED = "enabled"
    private const val F_THRESHOLD = "threshold"
    private const val F_DURATION = "duration"
    private const val F_FORECAST = "forecast"
    private const val F_REARM_MARGIN = "rearmMargin"
    private const val F_REARM_MIN_INTERVAL = "rearmMinInterval"
    private const val F_IOB_COVERAGE = "iobCoverage"
    private const val F_PRE_LOW_EVIDENCE = "preLowEvidence"
    private const val F_FALL_RATE_SUPPRESS = "fallRateSuppress"
    private const val F_RISE_RATE_SUPPRESS = "riseRateSuppress"
    private const val F_DELTA_THRESHOLD = "deltaThreshold"
    private const val F_DELTA_COUNT = "deltaCount"
    private const val F_DELTA_BORDER = "deltaBorder"
    private const val F_DELTA_INTERVAL = "deltaInterval"
    private const val F_EARLY_TRIGGER = "earlyTrigger"
    private const val F_DELIVERY = "delivery"
    private const val F_DND = "dnd"
    private const val F_SOUND = "sound"
    private const val F_VIBRATION = "vibration"
    private const val F_SOUND_DELAY_ON = "soundDelayOn"
    private const val F_SOUND_DELAY_SEC = "soundDelaySec"
    private const val F_SNOOZE = "snooze"
    private const val F_ALARM_DUR = "alarmDur"
    private const val F_TIME_RANGE = "timeRange"
    private const val F_START_HOUR = "startHour"
    private const val F_START_MIN = "startMin"
    private const val F_END_HOUR = "endHour"
    private const val F_END_MIN = "endMin"
    private const val F_RETRY_ON = "retryOn"
    private const val F_RETRY_INT = "retryInt"
    private const val F_RETRY_CNT = "retryCnt"
    private const val F_EXPIRY_WARNINGS = "expiryWarnings"

    data class Snapshot(
        val sourceIsMmol: Boolean,
        val configs: List<AlertConfig>,
        val sameDirectionSuppressionMinutes: Int = AlertDefaults.SAME_DIRECTION_SUPPRESSION_MINUTES,
        val acknowledgedHighCoverageEnabled: Boolean = AlertDefaults.ACKNOWLEDGED_HIGH_COVERAGE_ENABLED,
        val notificationDismissAction: AlertNotificationDismissAction = AlertNotificationDismissAction.DISMISS,
        // Older watches can still apply the known types, but must not acknowledge the whole payload.
        val hasUnsupportedTypes: Boolean = false,
        // Optional monotonic revision emitted by phone deliveries so the watch ignores stale
        // out-of-order snapshots; null for legacy phones and unit fixtures.
        val revision: Long? = null,
        // Optional phone-owned quiet window state mirrored onto Wear OS; null for legacy peers/fixtures.
        val quietWindowUntilMs: Long? = null,
        val quietWindowMode: String? = null,
        val quietWindowBreakthroughMinutes: Int? = null,
        val quietWindowBreakthroughScope: String? = null,
    )

    @JvmStatic
    fun currentSnapshot(): Snapshot = currentSnapshot(revision = null)

    internal fun currentSnapshot(revision: Long?): Snapshot {
        val isMmol = runCatching { Applic.unit == 1 }.getOrDefault(false)
        val configs = AlertType.settingsEntries.mapNotNull { type ->
            runCatching {
                val config = AlertRepository.loadConfig(type)
                if (Applic.isWearable) config else WearAlertDeliveryPreferences.resolveForWatch(config)
            }.getOrNull()
        }
        val quietUntil = if (!Applic.isWearable) {
            runCatching { QuietWindow.untilMs(System.currentTimeMillis()) }.getOrNull()
        } else {
            null
        }
        val quietMode = if (!Applic.isWearable) {
            runCatching { QuietWindow.mode() }.getOrNull()
        } else {
            null
        }
        val quietBtMin = if (!Applic.isWearable) {
            runCatching { QuietWindow.breakthroughMinutes() }.getOrNull()
        } else {
            null
        }
        val quietBtScope = if (!Applic.isWearable) {
            runCatching { QuietWindow.breakthroughScope() }.getOrNull()
        } else {
            null
        }
        return Snapshot(
            sourceIsMmol = isMmol,
            configs = configs,
            sameDirectionSuppressionMinutes = runCatching {
                AlertRepository.loadSameDirectionSuppressionMinutes()
            }.getOrDefault(AlertDefaults.SAME_DIRECTION_SUPPRESSION_MINUTES),
            acknowledgedHighCoverageEnabled = runCatching {
                AlertRepository.loadAcknowledgedHighCoverageEnabled()
            }.getOrDefault(AlertDefaults.ACKNOWLEDGED_HIGH_COVERAGE_ENABLED),
            notificationDismissAction = runCatching {
                AlertRepository.loadNotificationDismissAction()
            }.getOrDefault(AlertNotificationDismissAction.DISMISS),
            revision = revision,
            quietWindowUntilMs = quietUntil,
            quietWindowMode = quietMode,
            quietWindowBreakthroughMinutes = quietBtMin,
            quietWindowBreakthroughScope = quietBtScope,
        )
    }

    @JvmStatic
    fun encode(snapshot: Snapshot): ByteArray = buildString {
        append(WearProtocol.versionLine()).append('\n')
        append(KEY_UNIT).append('=').append(if (snapshot.sourceIsMmol) 1 else 0).append('\n')
        snapshot.revision?.takeIf { it > 0L }?.let { rev ->
            append(KEY_REVISION).append('=').append(rev).append('\n')
        }
        append(PREFIX_GLOBAL).append(GLOBAL_SAME_DIR_SUPP).append('=').append(snapshot.sameDirectionSuppressionMinutes).append('\n')
        append(PREFIX_GLOBAL).append(GLOBAL_ACK_HIGH_COV).append('=').append(snapshot.acknowledgedHighCoverageEnabled).append('\n')
        append(PREFIX_GLOBAL).append(GLOBAL_DISMISS_ACTION).append('=').append(snapshot.notificationDismissAction.name).append('\n')
        snapshot.quietWindowUntilMs?.let { append(PREFIX_GLOBAL).append(GLOBAL_QUIET_UNTIL).append('=').append(it.coerceAtLeast(0L)).append('\n') }
        snapshot.quietWindowMode?.let { append(PREFIX_GLOBAL).append(GLOBAL_QUIET_MODE).append('=').append(QuietWindow.parseMode(it)).append('\n') }
        snapshot.quietWindowBreakthroughMinutes?.let { append(PREFIX_GLOBAL).append(GLOBAL_QUIET_BT_MIN).append('=').append(QuietWindow.sanitizeBreakthroughMinutes(it)).append('\n') }
        snapshot.quietWindowBreakthroughScope?.let { append(PREFIX_GLOBAL).append(GLOBAL_QUIET_BT_SCOPE).append('=').append(AlertDeliveryPolicy.normalizeBreakthroughScope(it)).append('\n') }

        snapshot.configs.forEach { config ->
            val prefix = "$PREFIX_ALERT${config.type.id}:"
            fun line(field: String, value: Any?) {
                append(prefix).append(field).append('=').append(value?.toString() ?: NONE).append('\n')
            }
            line(F_ENABLED, config.enabled)
            line(F_THRESHOLD, config.threshold)
            line(F_DURATION, config.durationMinutes)
            line(F_FORECAST, config.forecastMinutes)
            line(F_REARM_MARGIN, config.rearmMargin)
            line(F_REARM_MIN_INTERVAL, config.rearmMinIntervalMinutes)
            line(F_IOB_COVERAGE, config.iobCoverageFactor)
            line(F_PRE_LOW_EVIDENCE, config.preLowEvidenceEnabled)
            line(F_FALL_RATE_SUPPRESS, config.fallRateSuppress)
            line(F_RISE_RATE_SUPPRESS, config.riseRateSuppress)
            line(F_DELTA_THRESHOLD, config.deltaThreshold)
            line(F_DELTA_COUNT, config.deltaCount)
            line(F_DELTA_BORDER, config.deltaBorder)
            line(F_DELTA_INTERVAL, config.deltaIntervalMinutes)
            line(F_EARLY_TRIGGER, config.earlyTriggerEnabled)
            line(F_DELIVERY, config.deliveryMode.name)
            line(F_DND, config.overrideDND)
            line(F_SOUND, config.soundEnabled)
            line(F_VIBRATION, config.vibrationEnabled)
            line(F_SOUND_DELAY_ON, config.soundDelayEnabled)
            line(F_SOUND_DELAY_SEC, sanitizeSoundDelaySeconds(config.type, config.soundDelaySeconds))
            line(F_SNOOZE, config.defaultSnoozeMinutes)
            line(F_ALARM_DUR, sanitizeAlertDurationSeconds(config.alarmDurationSeconds))
            line(F_TIME_RANGE, config.timeRangeEnabled)
            line(F_START_HOUR, config.activeStartHour)
            line(F_START_MIN, config.activeStartMinute)
            line(F_END_HOUR, config.activeEndHour)
            line(F_END_MIN, config.activeEndMinute)
            line(F_RETRY_ON, config.retryEnabled)
            line(F_RETRY_INT, config.retryIntervalMinutes)
            line(F_RETRY_CNT, config.retryCount)
            if (config.type == AlertType.SENSOR_EXPIRY) {
                line(
                    F_EXPIRY_WARNINGS,
                    sanitizeExpiryWarningMinutes(config.expiryWarningMinutes).sorted().joinToString(","),
                )
            }
        }
    }.toByteArray(Charsets.UTF_8)

    @JvmStatic
    fun decode(data: ByteArray?): Snapshot? {
        if (data == null || data.isEmpty()) return null
        val text = runCatching { data.toString(Charsets.UTF_8) }.getOrElse {
            Log.stack(LOG_ID, "decode", it)
            return null
        }
        val declaredVersion = WearProtocol.declaredVersion(text)
        if (!WearProtocol.accepts(declaredVersion)) {
            Log.w(LOG_ID, "ignoring alert configs from a newer protocol: v$declaredVersion")
            return null
        }

        var unitValue: Int? = null
        var revisionValue: Long? = null
        val globals = HashMap<String, String>()
        val perAlert = LinkedHashMap<Int, MutableMap<String, String>>()

        text.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            when {
                key == KEY_UNIT -> unitValue = value.toIntOrNull()?.takeIf { it == 0 || it == 1 }
                key == KEY_REVISION -> revisionValue = value.toLongOrNull()?.takeIf { it > 0L }
                key.startsWith(PREFIX_GLOBAL) -> globals[key.removePrefix(PREFIX_GLOBAL)] = value
                key.startsWith(PREFIX_ALERT) -> {
                    val rest = key.removePrefix(PREFIX_ALERT)
                    val split = rest.indexOf(':')
                    if (split <= 0) return@forEach
                    val typeId = rest.substring(0, split).toIntOrNull() ?: return@forEach
                    val field = rest.substring(split + 1)
                    if (field.isEmpty()) return@forEach
                    perAlert.getOrPut(typeId) { HashMap() }[field] = value
                }
            }
        }

        val sourceIsMmol = (unitValue ?: return null) == 1
        if (perAlert.isEmpty()) return null

        val configs = ArrayList<AlertConfig>(perAlert.size)
        perAlert.forEach { (typeId, fields) ->
            val type = AlertType.settingsEntries.firstOrNull { it.id == typeId } ?: return@forEach
            val base = AlertDefaults.defaultConfig(type, sourceIsMmol)
            val parsed = base.copy(
                enabled = fields[F_ENABLED]?.toBooleanStrictOrNull() ?: base.enabled,
                threshold = parseNullableFloat(fields, F_THRESHOLD, base.threshold)?.takeIf { it > 0f },
                durationMinutes = parseNullableInt(fields, F_DURATION, base.durationMinutes)?.takeIf { it > 0 },
                forecastMinutes = parseNullableInt(fields, F_FORECAST, base.forecastMinutes)?.takeIf { it > 0 },
                rearmMargin = parseNullableFloat(fields, F_REARM_MARGIN, base.rearmMargin)?.coerceAtLeast(0f),
                rearmMinIntervalMinutes = parseNullableInt(fields, F_REARM_MIN_INTERVAL, base.rearmMinIntervalMinutes)?.coerceAtLeast(0),
                iobCoverageFactor = parseNullableFloat(fields, F_IOB_COVERAGE, base.iobCoverageFactor)?.coerceAtLeast(0f),
                preLowEvidenceEnabled = fields[F_PRE_LOW_EVIDENCE]?.toBooleanStrictOrNull() ?: base.preLowEvidenceEnabled,
                fallRateSuppress = parseNullableFloat(fields, F_FALL_RATE_SUPPRESS, base.fallRateSuppress)?.coerceAtLeast(0f),
                riseRateSuppress = parseNullableFloat(fields, F_RISE_RATE_SUPPRESS, base.riseRateSuppress)?.coerceAtLeast(0f),
                deltaThreshold = parseNullableFloat(fields, F_DELTA_THRESHOLD, base.deltaThreshold)?.takeIf { it > 0f },
                deltaCount = parseNullableInt(fields, F_DELTA_COUNT, base.deltaCount)?.takeIf { it > 0 },
                deltaBorder = parseNullableFloat(fields, F_DELTA_BORDER, base.deltaBorder)?.takeIf { it > 0f },
                deltaIntervalMinutes = parseNullableInt(fields, F_DELTA_INTERVAL, base.deltaIntervalMinutes)
                    ?.takeIf { it > 0 }
                    ?.let { GlucoseDelta.sanitizeIntervalMinutes(it) },
                earlyTriggerEnabled = fields[F_EARLY_TRIGGER]?.toBooleanStrictOrNull() ?: base.earlyTriggerEnabled,
                deliveryMode = parseEnum(fields[F_DELIVERY], base.deliveryMode),
                overrideDND = fields[F_DND]?.toBooleanStrictOrNull() ?: base.overrideDND,
                soundEnabled = fields[F_SOUND]?.toBooleanStrictOrNull() ?: base.soundEnabled,
                vibrationEnabled = fields[F_VIBRATION]?.toBooleanStrictOrNull() ?: base.vibrationEnabled,
                soundDelayEnabled = fields[F_SOUND_DELAY_ON]?.toBooleanStrictOrNull() ?: base.soundDelayEnabled,
                soundDelaySeconds = sanitizeSoundDelaySeconds(
                    type,
                    fields[F_SOUND_DELAY_SEC]?.toIntOrNull() ?: base.soundDelaySeconds,
                ),
                defaultSnoozeMinutes = fields[F_SNOOZE]?.toIntOrNull()?.takeIf { it > 0 } ?: base.defaultSnoozeMinutes,
                alarmDurationSeconds = sanitizeAlertDurationSeconds(
                    fields[F_ALARM_DUR]?.toIntOrNull() ?: base.alarmDurationSeconds,
                ),
                timeRangeEnabled = fields[F_TIME_RANGE]?.toBooleanStrictOrNull() ?: base.timeRangeEnabled,
                activeStartHour = parseNullableInt(fields, F_START_HOUR, base.activeStartHour)?.takeIf { it in 0..23 },
                activeStartMinute = parseNullableInt(fields, F_START_MIN, base.activeStartMinute)?.takeIf { it in 0..59 },
                activeEndHour = parseNullableInt(fields, F_END_HOUR, base.activeEndHour)?.takeIf { it in 0..23 },
                activeEndMinute = parseNullableInt(fields, F_END_MIN, base.activeEndMinute)?.takeIf { it in 0..59 },
                retryEnabled = fields[F_RETRY_ON]?.toBooleanStrictOrNull() ?: base.retryEnabled,
                retryIntervalMinutes = fields[F_RETRY_INT]?.toIntOrNull()?.takeIf { it > 0 } ?: base.retryIntervalMinutes,
                retryCount = fields[F_RETRY_CNT]?.toIntOrNull()?.coerceAtLeast(0) ?: base.retryCount,
                expiryWarningMinutes = if (type == AlertType.SENSOR_EXPIRY && fields.containsKey(F_EXPIRY_WARNINGS)) {
                    val raw = fields[F_EXPIRY_WARNINGS].orEmpty()
                    if (raw.isEmpty() || raw == NONE) {
                        emptySet()
                    } else {
                        sanitizeExpiryWarningMinutes(raw.split(',').mapNotNull { it.trim().toIntOrNull() }.toSet())
                    }
                } else {
                    base.expiryWarningMinutes
                },
            )
            configs += parsed
        }
        if (configs.isEmpty()) return null

        val sameDirSupp = globals[GLOBAL_SAME_DIR_SUPP]?.toIntOrNull()
            ?.coerceIn(0, AlertDefaults.SAME_DIRECTION_SUPPRESSION_MAX_MINUTES)
            ?: AlertDefaults.SAME_DIRECTION_SUPPRESSION_MINUTES
        val ackHighCov = globals[GLOBAL_ACK_HIGH_COV]?.toBooleanStrictOrNull()
            ?: AlertDefaults.ACKNOWLEDGED_HIGH_COVERAGE_ENABLED
        val dismissAction = parseEnum(globals[GLOBAL_DISMISS_ACTION], AlertNotificationDismissAction.DISMISS)
        val quietUntil = globals[GLOBAL_QUIET_UNTIL]?.toLongOrNull()?.takeIf { it >= 0L }
        val quietMode = globals[GLOBAL_QUIET_MODE]?.let { QuietWindow.parseMode(it) }
        val quietBtMin = globals[GLOBAL_QUIET_BT_MIN]?.toIntOrNull()?.let { QuietWindow.sanitizeBreakthroughMinutes(it) }
        val quietBtScope = globals[GLOBAL_QUIET_BT_SCOPE]?.let { AlertDeliveryPolicy.normalizeBreakthroughScope(it) }

        return Snapshot(
            sourceIsMmol = sourceIsMmol,
            configs = configs,
            sameDirectionSuppressionMinutes = sameDirSupp,
            acknowledgedHighCoverageEnabled = ackHighCov,
            notificationDismissAction = dismissAction,
            hasUnsupportedTypes = perAlert.size != configs.size,
            revision = revisionValue,
            quietWindowUntilMs = quietUntil,
            quietWindowMode = quietMode,
            quietWindowBreakthroughMinutes = quietBtMin,
            quietWindowBreakthroughScope = quietBtScope,
        )
    }

    /**
     * Converts a glucose-unit field only when phone and watch disagree on display unit.
     * When both sides use the same unit, values pass through verbatim with zero rounding drift.
     */
    internal fun convertDisplayUnit(value: Float?, sourceIsMmol: Boolean, targetIsMmol: Boolean): Float? {
        val v = value?.takeIf { it.isFinite() } ?: return null
        if (sourceIsMmol == targetIsMmol) return v
        if (v == 0f) return 0f
        return if (sourceIsMmol) {
            round(v * MGDL_PER_MMOL)
        } else {
            round((v / MGDL_PER_MMOL) * 10f) / 10f
        }
    }

    /**
     * Resolves the rearm margin for the target unit without re-deriving an
     * unchanged value from its rounded display form: when the incoming value
     * equals the stored value expressed in the transfer unit, the existing
     * display value wins, so the canonical whole-mg/dL store survives sync.
     */
    internal fun resolveRearmMargin(
        incoming: Float?,
        existingDisplay: Float?,
        sourceIsMmol: Boolean,
        targetIsMmol: Boolean,
    ): Float? {
        if (incoming == null) return null
        // Compare in the transfer unit, before any conversion: the existing
        // display value lies in the target unit, so convert it target -> source.
        val existingInSource = convertDisplayUnit(existingDisplay, targetIsMmol, sourceIsMmol)
        if (existingInSource != null && incoming == existingInSource) return existingDisplay
        return convertDisplayUnit(incoming, sourceIsMmol, targetIsMmol)?.coerceAtLeast(0f)
    }

    /**
     * Adapts one phone-authored [AlertConfig] for the watch: converts display-unit fields if
     * needed and preserves device-local ringtone URI, flash, volume, and haptic profile.
     */
    internal fun resolveForTarget(
        incoming: AlertConfig,
        existingLocal: AlertConfig,
        sourceIsMmol: Boolean,
        targetIsMmol: Boolean,
    ): AlertConfig = incoming.copy(
        threshold = convertDisplayUnit(incoming.threshold, sourceIsMmol, targetIsMmol)?.takeIf { it > 0f },
        rearmMargin = resolveRearmMargin(incoming.rearmMargin, existingLocal.rearmMargin, sourceIsMmol, targetIsMmol),
        deltaThreshold = convertDisplayUnit(incoming.deltaThreshold, sourceIsMmol, targetIsMmol)?.takeIf { it > 0f },
        deltaBorder = convertDisplayUnit(incoming.deltaBorder, sourceIsMmol, targetIsMmol)?.takeIf { it > 0f },
        customSoundUri = existingLocal.customSoundUri,
        flashEnabled = existingLocal.flashEnabled,
        soundVolumePercent = existingLocal.soundVolumePercent,
        hapticProfile = existingLocal.hapticProfile,
    )

    internal fun apply(snapshot: Snapshot, targetIsMmol: Boolean, onComplete: () -> Unit = {}): Int =
        synchronized(watchApplyLock) {
            val incomingRevision = snapshot.revision
            if (incomingRevision != null) {
                val lastApplied = readLastAppliedRevision()
                if (lastApplied > 0L && incomingRevision < lastApplied) {
                    Log.i(LOG_ID, "ignoring stale alert config rev=$incomingRevision < lastApplied=$lastApplied")
                    return 0
                }
            }

            val globals = runCatching {
                AlertRepository.applySyncedGlobalsFromPhone(
                    sameDirectionSuppressionMinutes = snapshot.sameDirectionSuppressionMinutes,
                    acknowledgedHighCoverageEnabled = snapshot.acknowledgedHighCoverageEnabled,
                    notificationDismissAction = snapshot.notificationDismissAction,
                )
            }.onFailure { Log.stack(LOG_ID, "apply globals", it) }

            var applied = 0
            snapshot.configs.forEach { incoming ->
                runCatching {
                    val existingLocal = AlertRepository.loadConfig(incoming.type)
                    val resolved = resolveForTarget(incoming, existingLocal, snapshot.sourceIsMmol, targetIsMmol)
                    // A phone sending mg/dL already supplied the exact margin. The
                    // watch's rounded display value can represent two different edits.
                    AlertRepository.applySyncedConfigFromPhone(
                        resolved,
                        phoneMarginMgdl = if (snapshot.sourceIsMmol) null else incoming.rearmMargin,
                    )
                    applied++
                }.onFailure { Log.stack(LOG_ID, "apply ${incoming.type}", it) }
            }
            if (snapshot.quietWindowUntilMs != null) {
                runCatching {
                    Applic.app?.let { app ->
                        QuietWindow.applySyncedFromPhone(
                            context = app,
                            untilMs = snapshot.quietWindowUntilMs,
                            mode = snapshot.quietWindowMode,
                            breakthroughMinutes = snapshot.quietWindowBreakthroughMinutes,
                            breakthroughScope = snapshot.quietWindowBreakthroughScope,
                        )
                    }
                }.onFailure { Log.stack(LOG_ID, "apply quiet window", it) }
            }
            if (incomingRevision != null && applied > 0) {
                writeLastAppliedRevision(incomingRevision)
            }
            if (applied > 0) UiRefreshBus.requestStatusRefresh()
            if (globals.isSuccess && !snapshot.hasUnsupportedTypes && applied > 0 && applied == snapshot.configs.size) onComplete()
            applied
        }

    // ------------------------------------------------------------- watch side

    @JvmStatic
    fun onState(data: ByteArray?): Boolean {
        if (!Applic.isWearable) return false
        val snapshot = decode(data) ?: return false
        val targetIsMmol = runCatching { Applic.unit == 1 }.getOrDefault(snapshot.sourceIsMmol)
        var complete = false
        apply(snapshot, targetIsMmol) { complete = true }
        // Check the alerts under what just arrived while this message keeps the
        // watch awake: the runtime's 15 s check does not run while it sleeps.
        runCatching { tk.glucodata.alerts.AlertRuntimeManager.ensureMonitoring() }
            .onFailure { Log.stack(LOG_ID, "evaluate", it) }
        return complete
    }

    // ------------------------------------------------------------- phone side

    /**
     * Serializes and coalesces outgoing alert-config snapshots so rapid toggle bursts
     * collapse into at most one in-flight send plus one latest-state follow-up rather
     * than racing concurrent MessageClient sends.
     */
    internal class CoalescingDelivery(
        private val encode: () -> ByteArray,
        private val send: suspend (String?, ByteArray) -> Unit,
        private val launch: (suspend () -> Unit) -> Unit,
    ) {
        private val lock = Any()
        private var running = false
        private var pendingBroadcast = false
        private val pendingNodes = LinkedHashSet<String>()

        fun push() = enqueue(null)

        fun pushTo(nodeName: String?) {
            if (nodeName != null) enqueue(nodeName)
        }

        private fun enqueue(nodeName: String?) {
            val shouldStart = synchronized(lock) {
                if (nodeName == null) {
                    pendingBroadcast = true
                    pendingNodes.clear()
                } else if (!pendingBroadcast) {
                    pendingNodes.add(nodeName)
                }
                if (running) {
                    false
                } else {
                    running = true
                    true
                }
            }
            if (shouldStart) {
                try {
                    launch { drain() }
                } catch (th: Throwable) {
                    synchronized(lock) { running = false }
                    throw th
                }
            }
        }

        private suspend fun drain() {
            var normalExit = false
            try {
                while (true) {
                    val batch: List<String?> = synchronized(lock) {
                        when {
                            pendingBroadcast -> {
                                pendingBroadcast = false
                                pendingNodes.clear()
                                listOf(null)
                            }
                            pendingNodes.isNotEmpty() -> {
                                val nodes = pendingNodes.toList()
                                pendingNodes.clear()
                                nodes
                            }
                            else -> {
                                running = false
                                normalExit = true
                                return
                            }
                        }
                    }
                    try {
                        val payload = encode()
                        if (payload.isNotEmpty()) {
                            for (target in batch) {
                                send(target, payload)
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (th: Throwable) {
                        Log.stack(LOG_ID, "drain", th)
                    }
                }
            } finally {
                if (!normalExit) {
                    synchronized(lock) { running = false }
                }
            }
        }
    }

    internal fun nextPhoneRevision(): Long = synchronized(phoneRevisionLock) {
        val prefs = runCatching {
            Applic.app?.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
        val persisted = prefs?.getLong(PREF_PHONE_REVISION, 0L) ?: 0L
        val next = maxOf(System.currentTimeMillis(), lastPhoneRevision + 1L, persisted + 1L)
        lastPhoneRevision = next
        prefs?.edit()?.putLong(PREF_PHONE_REVISION, next)?.apply()
        next
    }

    private fun readLastAppliedRevision(): Long = runCatching {
        Applic.app?.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            ?.getLong(PREF_WATCH_APPLIED_REVISION, 0L) ?: 0L
    }.getOrDefault(0L)

    private fun writeLastAppliedRevision(revision: Long) {
        runCatching {
            Applic.app?.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()?.putLong(PREF_WATCH_APPLIED_REVISION, revision)?.apply()
        }
    }

    // MessageClient completion does not acknowledge application on the watch. Answer every
    // request with a snapshot while serializing and coalescing bursts on the phone.
    internal val delivery = CoalescingDelivery(
        encode = { encode(currentSnapshot(revision = nextPhoneRevision())) },
        send = { node, payload ->
            val sender = MessageSender.getMessageSender()
            if (sender != null && MessageSender.outgoingAllowed()) {
                sender.sendAlertConfigSequential(node, payload)
            }
        },
        launch = { block -> MessageSender.scope.launch { block() } },
    )

    @JvmStatic
    fun pushTo(nodeName: String?) {
        if (Applic.isWearable) return
        runCatching { delivery.pushTo(nodeName) }.onFailure { Log.stack(LOG_ID, "pushTo", it) }
    }

    @JvmStatic
    fun push() {
        if (Applic.isWearable) return
        runCatching { delivery.push() }.onFailure { Log.stack(LOG_ID, "push", it) }
    }

    private fun parseNullableFloat(fields: Map<String, String>, key: String, fallback: Float?): Float? {
        if (!fields.containsKey(key)) return fallback
        val raw = fields[key].orEmpty()
        if (raw == NONE || raw.isEmpty()) return null
        return raw.toFloatOrNull()?.takeIf { it.isFinite() } ?: fallback
    }

    private fun parseNullableInt(fields: Map<String, String>, key: String, fallback: Int?): Int? {
        if (!fields.containsKey(key)) return fallback
        val raw = fields[key].orEmpty()
        if (raw == NONE || raw.isEmpty()) return null
        return raw.toIntOrNull() ?: fallback
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T =
        raw?.let { name -> runCatching { enumValueOf<T>(name.uppercase()) }.getOrNull() } ?: fallback
}
