package tk.glucodata

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SensorHandoffUiState {
    NONE,
    HANDING_TO_WATCH,
    STREAMING_FROM_WATCH,
}

internal fun resolveSensorHandoffUiState(
    companionEnabled: Boolean,
    releasedLocally: Boolean,
    peerOwns: Boolean,
    peerReportFresh: Boolean,
    peerHasReading: Boolean,
): SensorHandoffUiState = when {
    !companionEnabled -> SensorHandoffUiState.NONE
    !releasedLocally -> SensorHandoffUiState.NONE
    peerOwns && peerReportFresh && peerHasReading -> SensorHandoffUiState.STREAMING_FROM_WATCH
    else -> SensorHandoffUiState.HANDING_TO_WATCH
}

internal fun resolveSensorOwnershipIntent(
    isWearable: Boolean,
    companionEnabled: Boolean,
    directRequested: Boolean,
    assignedToWatch: Boolean,
): SensorOwnershipPolicy.Intent = when {
    isWearable && directRequested -> SensorOwnershipPolicy.Intent.PREFER
    isWearable -> SensorOwnershipPolicy.Intent.TAKE
    companionEnabled && assignedToWatch -> SensorOwnershipPolicy.Intent.YIELD
    else -> SensorOwnershipPolicy.Intent.TAKE
}

/**
 * Whether the other device should be treated as gone rather than merely quiet.
 *
 * Only automatic switching acts on this: it is the one mode where the peer
 * leaving has to be noticed within a minute rather than within the silence
 * timeout, because nobody is coming to press a button.
 *
 * @param undiscoverableForMs how long capability discovery has reported no peer,
 *   or a negative value while it is finding one.
 */
internal fun resolvePeerGone(
    autoSwitchEnabled: Boolean,
    undiscoverableForMs: Long,
    graceMs: Long,
): Boolean {
    if (!autoSwitchEnabled) return false
    // Discovery alone decides, and only after its grace. A send that did not
    // land used to count as the peer gone on the spot; a busy or dozing Data
    // Layer drops one without the peer going anywhere, and an empty capability
    // snapshot can be just as brief, so neither may skip the grace: acting early
    // pulled a device onto a sensor the peer was still reading.
    return undiscoverableForMs >= 0L && undiscoverableForMs >= graceMs
}

/**
 * When the peer stopped owning a sensor it had owned, after a new report.
 *
 * A single owns=false announcement can be the peer's own reconnect taking a
 * moment rather than it actually letting go of the sensor: acting on it in the
 * same tick pulled a device that could not even reach the sensor into a
 * multi-minute connectGatt() storm over a blip the peer recovered from on its
 * own a few seconds later. So a peer that WAS reading gets a short grace before
 * its "I let go" is believed.
 *
 * Only a peer that was reading. An owns=false from a peer never seen owning the
 * sensor is the plain truth, and debouncing it as if it were a blip invented an
 * owner: two devices starting up idle each held the other's first "I don't have
 * it" as "I have it" for the window, and both stood down from a sensor neither
 * was reading.
 *
 * @param previousOwns what the peer said last time, or null if nothing yet.
 * @param currentFalseSinceMs the window already running, if any.
 * @return when the grace window started, or null when there is none.
 */
internal fun resolvePeerStandDownStart(
    previousOwns: Boolean?,
    reportOwns: Boolean,
    currentFalseSinceMs: Long?,
    nowMs: Long,
): Long? {
    if (reportOwns) return null
    if (previousOwns == true) return currentFalseSinceMs ?: nowMs
    return currentFalseSinceMs
}

/**
 * Whether the peer's owns=false is believed yet; see [resolvePeerStandDownStart].
 * With no grace window running there is nothing to wait for.
 */
internal fun resolvePeerStandDownConfirmed(
    falseSinceMs: Long?,
    nowMs: Long,
    confirmMs: Long,
): Boolean = falseSinceMs == null || nowMs - falseSinceMs >= confirmMs

/**
 * Whether this device can show that it is the one reading a sensor.
 *
 * "Has a GATT connection" was the whole test before, which was wrong both ways.
 * A Dexcom G7 connects for a few seconds per five-minute reading, so the phone
 * reading one announced "not mine" most of the time; every flip woke the watch,
 * and history the watch echoed back was accepted as if someone else were reading
 * it (#767). And a link that stayed up while delivering nothing kept the other
 * device off the sensor for as long as the link lasted.
 *
 * @param lastLocalReadingSeenAtMs this device's clock when a local driver last
 *   accepted a live reading, since the sensor was last released here; null when
 *   none has been. Synced or imported history never sets it.
 */
internal fun resolveLocalOwnershipProof(
    released: Boolean,
    gattConnected: Boolean,
    connectsPerReading: Boolean,
    lastLocalReadingSeenAtMs: Long?,
    nowMs: Long,
    perReadingFreshMs: Long,
    connectedStaleMs: Long,
): Boolean {
    if (released) return false
    val sinceReading = lastLocalReadingSeenAtMs?.let { nowMs - it }
    if (connectsPerReading) {
        // Hanging up between readings is normal; missing two of them is not.
        return sinceReading != null && sinceReading <= perReadingFreshMs
    }
    if (!gattConnected) return false
    // Connected but nothing accepted yet: pairing, warm-up, a new sensor. The
    // link is the only evidence there can be, and the other device could not
    // connect to a one-client sensor anyway.
    if (sinceReading == null) return true
    return sinceReading <= connectedStaleMs
}

/**
 * The key this device files [serial] under, the same for every name of one
 * sensor: [crossDeviceKey] (SensorIdentity.crossDeviceKey), or — for a name
 * shorter than any alias that it leaves as it is — the key of the one sensor
 * in [localNames] the name is a native form of
 * ([SensorIdentity.nativeMatchesOfOne]); itself when that is none, or several.
 *
 * The second step is for a watch that reports a G7 it holds as "12345678901"
 * under the name native lists that record by, "678901". No record on the
 * phone has that name, so it was filed apart from 12345678901: the phone's
 * card never found the watch's reports, and its arbitration stood down from
 * a sensor that did not exist.
 */
internal fun resolveOwnershipKey(
    serial: String,
    crossDeviceKey: (String) -> String?,
    localNames: () -> Iterable<String?>,
): String {
    val raw = serial.trim()
    val direct = crossDeviceKey(raw) ?: raw.lowercase(Locale.ROOT)
    if (raw.length >= OWNERSHIP_ALIAS_LENGTH || !direct.equals(raw, ignoreCase = true)) return direct
    val local = SensorIdentity.nativeMatchesOfOne(raw, localNames())
    if (local.isEmpty() || local.any { it.equals(raw, ignoreCase = true) }) return direct
    val fullest = SensorIdentity.fullestName(local) ?: return direct
    return crossDeviceKey(fullest) ?: fullest.lowercase(Locale.ROOT)
}

/** A sensor's native alias is 11 characters; only a shorter name can be a listing of one. */
private const val OWNERSHIP_ALIAS_LENGTH = 11

/** The state of one sensor's handover window; see [resolveYieldWindow]. */
internal data class SensorYieldWindow(
    /** When the current handover attempt began, or null to forget it. */
    val startedAtMs: Long?,
    /** Stay off the sensor until this time; 0 means read it. */
    val deadlineMs: Long,
    /** `%s` stands for the sensor. Null when nothing changed worth saying. */
    val logMessage: String? = null,
)

/**
 * Until when this device stays off a sensor it has assigned to the peer.
 *
 * A sensor that serves one client at a time cannot be handed over any other
 * way: the peer can never get a reading — and so can never claim ownership —
 * while this device holds the connection. So the handover is a bounded window
 * of standing aside, retried periodically if the peer does not take it.
 *
 * [peerGone] short-circuits all of that. Yielding to a device that is not there
 * only loses readings, and it is what let an assigned-but-absent watch keep the
 * phone off its own sensor.
 */
internal fun resolveYieldWindow(
    intent: SensorOwnershipPolicy.Intent,
    peerOwns: Boolean,
    peerGone: Boolean,
    startedAtMs: Long?,
    nowMs: Long,
    windowMs: Long,
    retryIntervalMs: Long,
): SensorYieldWindow {
    if (intent != SensorOwnershipPolicy.Intent.YIELD || peerGone) {
        return SensorYieldWindow(startedAtMs = null, deadlineMs = 0L)
    }
    // The peer has it: no window needed, the normal rules apply. Record when
    // that was, rather than forgetting the handover happened — otherwise the
    // moment the peer loses the sensor looks like a fresh handover and opens
    // a new window, so a watch dropping its connection put the phone into a
    // blackout instead of straight back onto the sensor.
    if (peerOwns) return SensorYieldWindow(startedAtMs = nowMs, deadlineMs = 0L)
    if (startedAtMs == null) {
        return SensorYieldWindow(
            startedAtMs = nowMs,
            deadlineMs = nowMs + windowMs,
            logMessage = "handing %s to the watch: standing down for ${windowMs / 1000}s",
        )
    }
    if (nowMs < startedAtMs + windowMs) {
        return SensorYieldWindow(startedAtMs = startedAtMs, deadlineMs = startedAtMs + windowMs)
    }
    if (nowMs >= startedAtMs + retryIntervalMs) {
        return SensorYieldWindow(
            startedAtMs = nowMs,
            deadlineMs = nowMs + windowMs,
            logMessage = "offering %s to the watch again",
        )
    }
    // Window spent and the peer did not take it: read it ourselves again.
    return SensorYieldWindow(startedAtMs = startedAtMs, deadlineMs = 0L)
}

/**
 * Whether a watch keeps off a sensor it could read alongside the phone: when
 * it was not told to read it ("Direct sensor on watch") and the phone reports
 * reading it now. A watch without a phone, or whose phone does not read the
 * sensor, reads it itself.
 */
internal fun resolveWatchStaysOffAlongside(
    isWearable: Boolean,
    directRequested: Boolean,
    readsAlongside: Boolean,
    phoneReadsIt: Boolean,
): Boolean = isWearable && readsAlongside && !directRequested && phoneReadsIt

/**
 * Whether a sensor is read alongside the other device: as its driver says
 * ([driverReadsAlongside]), and while this device has no driver for it, as
 * its record says.
 *
 * Asking only the driver let a restarted phone hand a G7 to the watch: the
 * first reconciliation runs before the G7's driver exists, so the G7 looked
 * like a sensor only one device can read, and the phone stood down for three
 * minutes and missed the next reading.
 */
internal fun resolveReadsAlongside(
    driverReadsAlongside: Boolean?,
    recordReadsAlongside: () -> Boolean,
): Boolean = driverReadsAlongside ?: recordReadsAlongside()

/**
 * Keeps exactly one device reading each sensor, and hands it over when that
 * device stops being able to.
 *
 * Both ends run this. Each announces, once a minute and whenever something
 * changes, whether it currently holds a sensor and how recent its newest reading
 * is; each then applies [SensorOwnershipPolicy] and either keeps its connection
 * or stands down. Releasing is per sensor — pausing that sensor's driver, the
 * same way the phone's own pause button does — because tearing down Bluetooth
 * wholesale would drop every other sensor with it.
 *
 * Nothing here is destructive: a released sensor keeps its record, its history
 * and its calibration, and resuming is a reconnect.
 */
object SensorOwnershipRuntime {
    private const val LOG_ID = "SensorOwnership"

    /** How often each device says what it is holding. */
    private const val ANNOUNCE_INTERVAL_MS = 60_000L

    /**
     * How often an unchanged ownership state is repeated. Long, because every
     * one of these wakes the peer out of doze, and a change is sent at once.
     */
    private const val ANNOUNCE_HEARTBEAT_MS = 15L * 60_000L

    /** Three missed announcements before the peer counts as gone. */
    // Must outlast the heartbeat, or a quiet-but-present peer looks gone.
    private const val PEER_SILENT_AFTER_MS = 2L * ANNOUNCE_HEARTBEAT_MS + 60_000L

    /**
     * Heartbeat used while automatic switching is on.
     *
     * Half an hour of silence is a reasonable price for battery when ownership
     * only ever changes because the user asked it to. It is not when the point
     * of the setting is that the other device takes over on its own: a watch
     * left at home would keep the phone off its sensor for the whole timeout.
     * The user opted into the extra traffic by turning the switch on.
     */
    private const val AUTO_SWITCH_HEARTBEAT_MS = 5L * 60_000L
    private const val AUTO_SWITCH_PEER_SILENT_AFTER_MS = 2L * AUTO_SWITCH_HEARTBEAT_MS + 60_000L

    /** How long discovery must find no peer before that counts as it leaving. */
    private const val PEER_UNDISCOVERABLE_GRACE_MS = 30_000L

    /**
     * How long a peer's owns=false report must persist before it is believed.
     *
     * Short enough that a genuine handover is barely delayed — well under the
     * ~60s reading cadence — but long enough to outlast the peer's own
     * reconnect blips, which is what a live handoff storm turned out to be.
     * See [resolvePeerStandDownStart].
     */
    private const val PEER_STOOD_DOWN_CONFIRM_MS = 15_000L

    /**
     * How long the phone lets go for, when the user hands a sensor to the watch.
     *
     * This window is the one time neither device is reading, so it is kept as
     * short as a handover allows. It was briefly widened to six minutes after a
     * watch took three and a half to connect; that doubled the outage whenever
     * the watch could not take the sensor at all, which is the more common case
     * and the more costly one. A handover that needs longer than this should be
     * fixed by having the watch say it is actively scanning, not by making the
     * gap bigger.
     */
    private const val YIELD_WINDOW_MS = 3L * 60L * 1000L

    /** After a failed handover, how long before offering the watch another go. */
    private const val YIELD_RETRY_INTERVAL_MS = 15L * 60L * 1000L

    /**
     * How long a connect-per-reading sensor (Dexcom G7/ONE+, one reading per five
     * minutes) still counts as ours after its last accepted reading: two missed
     * readings and a minute of slack.
     */
    private const val PER_READING_OWNERSHIP_FRESH_MS = 11L * 60_000L

    /**
     * How long a connected sensor that has stopped delivering readings still
     * counts as ours. Long, because handing over is the bigger disruption: this
     * is for a link that is up and dead, not for a slow minute.
     */
    private const val CONNECTED_OWNERSHIP_STALE_MS = 20L * 60_000L

    /**
     * Longest the ownership probe may block the arbitration thread. The default
     * send wait is a minute per watch, and discovery-grace and stand-down
     * deadlines queue behind it on this executor.
     */
    private const val PROBE_SEND_TIMEOUT_SECONDS = 5L

    /** Reconnect delay when taking a sensor back, in ms. */
    private const val RESUME_DELAY_MS = 200L

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SensorOwnership").apply { isDaemon = true }
    }

    private val peerReports = ConcurrentHashMap<String, SensorOwnershipPolicy.PeerReport>()
    /** Serials as the peer spells them, so we can answer about sensors we lack. */
    private val peerSerials = ConcurrentHashMap<String, String>()
    private val localReadings = ConcurrentHashMap<String, Long>()
    /**
     * This device's clock when a local driver last accepted a live reading.
     * [localReadings] keeps the sample time, which is the sensor's idea of when
     * and only fit for comparing with the peer; freshness is judged on this.
     * Cleared on release, so a device taking a sensor back has to prove it anew.
     */
    internal data class LocalReadingReceipt(val sampleTimeMs: Long, val arrivalTimeMs: Long)
    private val localReadingSeenAt = ConcurrentHashMap<String, LocalReadingReceipt>()
    private val releaseState = SensorOwnershipReleaseState(::key)
    private val yieldStartedAt = ConcurrentHashMap<String, Long>()

    /** When a peer that was reading a sensor said it stopped; see [resolvePeerStandDownStart]. */
    private val peerOwnsFalseSinceMs = ConcurrentHashMap<String, Long>()

    /** Per-sensor clock for [DirectReadingStatus.watchAlert]; see [DirectReadingStatus.untimedSince]. */
    private val watchUntimedSinceMs = ConcurrentHashMap<String, Long>()

    private val _revision = MutableStateFlow(0L)

    /** Moves whenever there is something new to show about who reads what. */
    @JvmStatic
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun bumpRevision() {
        _revision.value = _revision.value + 1L
    }

    /**
     * Whether the last announcement we tried to deliver actually reached the
     * peer. Only sampled while automatic switching is on, because it is the only
     * mode that needs to notice the peer leaving faster than the silence
     * timeout — and because learning it costs a blocking send.
     *
     * On its own this was far too coarse: announcements are only sent when
     * ownership changes or the heartbeat falls due, so a watch that switched off
     * while the phone was already standing down produced no send to fail, and
     * the phone sat released for the whole handover window with capability
     * discovery reporting no watch at all. [MessageSender.peerUnreachable] is
     * the signal that decides; this one is kept for the log only.
     */
    @Volatile private var peerDeliverable = true

    /** Sensors already reported as having no local driver, so it is said once. */
    private val driverlessReported = java.util.Collections.newSetFromMap(
        ConcurrentHashMap<String, Boolean>(),
    )

    /** When discovery first came back empty; 0 while the peer is being found. */
    @Volatile private var peerUndiscoverableSince = 0L

    /**
     * Phone: the watch's charger state from its last report, and when that
     * arrived. Where alarms ring ([tk.glucodata.alerts.WatchAlarmReadiness]) reads it
     * through [peerChargingHeard]. Null until a report has said, and again once the
     * watch drops out of reach: it may have been put on its charger since.
     */
    private data class PeerCharging(val charging: Boolean?, val receivedAtMs: Long)
    @Volatile private var peerChargingReport: PeerCharging? = null

    /**
     * Watch: the charger state last put on the wire, and whether it is owed
     * again (at start, and when the phone comes back into reach) whatever it is.
     */
    @Volatile private var lastAnnouncedCharging: Boolean? = null
    @Volatile private var chargingAnnounceDue = true

    @Volatile private var started = false

    /**
     * One key per sensor, whichever of its names arrives — the phone's full
     * 5000012345678901, the alias 12345678901 both devices go by, or the
     * watch's listing "678901" — so a report, a release or a reading filed
     * under one name is found under the others. See [resolveOwnershipKey].
     */
    private fun key(serial: String): String {
        val raw = serial.trim()
        val now = System.currentTimeMillis()
        keyCache[raw]?.takeIf { now - it.atMs in 0L until KEY_CACHE_MS }?.let { return it.key }
        val computed = resolveOwnershipKey(
            raw,
            crossDeviceKey = { runCatching { SensorIdentity.crossDeviceKey(it) }.getOrNull() },
            localNames = ::nativeSensorNames,
        )
        if (keyCache.size >= KEY_CACHE_MAX_ENTRIES) keyCache.clear()
        keyCache[raw] = CachedKey(computed, now)
        return computed
    }

    /**
     * [key]'s answers, briefly. It is asked on every route to connectGatt and
     * for every synced reading, and a managed driver's identity check behind it
     * reads preferences; a record appearing is picked up within the half minute.
     */
    private class CachedKey(val key: String, val atMs: Long)
    private val keyCache = ConcurrentHashMap<String, CachedKey>()
    private const val KEY_CACHE_MS = 30_000L
    private const val KEY_CACHE_MAX_ENTRIES = 256

    /** Whether [a] and [b] are one sensor, however each device named it: by [key], or by [SensorIdentity.matches]. */
    private fun sameSensor(a: String?, b: String?): Boolean {
        val left = a?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        val right = b?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        return key(left) == key(right) || SensorIdentity.matches(left, right)
    }

    /**
     * The names this device holds sensors under: its drivers' serials, and
     * [nativeSensorNames].
     */
    private fun localSensorNames(): List<String?> {
        val names = ArrayList<String?>()
        runCatching { SensorBluetooth.mygatts()?.forEach { names.add(it.SerialNumber) } }
        names.addAll(nativeSensorNames())
        return names
    }

    /**
     * Each record native lists, by that listing and by the full name native
     * keeps it under. A watch lists a record named after a G7's alias by a
     * shorter name still ("678901" for 12345678901). Not the driver roster:
     * [key] runs inside the connect gate, under a callback's monitor, and the
     * roster lock is always taken before a callback's.
     */
    private fun nativeSensorNames(): List<String?> {
        val names = ArrayList<String?>()
        runCatching { Natives.activeSensors() }.getOrNull()?.forEach { listed ->
            names.add(listed)
            names.add(runCatching { SensorIdentity.canonicalSensorId(listed) }.getOrNull())
        }
        return names
    }

    /** Starts announcing and reconciling. Safe to call repeatedly. */
    @JvmStatic
    fun start() {
        synchronized(this) {
            if (started) return
            started = true
        }
        executor.scheduleWithFixedDelay(
            { runCatching { announceAndReconcile() }.onFailure { Log.stack(LOG_ID, "tick", it) } },
            5_000L,
            ANNOUNCE_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) {
            executor.execute {
                runCatching { recoverDisabledCompanionRouting() }
                    .onFailure { Log.stack(LOG_ID, "recover disabled companion routing", it) }
            }
        }
        Log.i(LOG_ID, "sensor ownership arbitration started")
    }

    /** A local driver accepted a reading — the evidence that we hold a sensor. */
    @JvmStatic
    fun noteLocalReading(serial: String?, timestampMs: Long) {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        val now = System.currentTimeMillis()
        val stamp = if (timestampMs > 0L) timestampMs else now
        val id = key(target)
        localReadings[id] = stamp
        val previousSeenAt = localReadingSeenAt.put(id, LocalReadingReceipt(stamp, now))?.arrivalTimeMs
        // First reading since a release, or after the proof had gone stale,
        // changes what we would announce, so say so now rather than at the tick.
        val wasStale = previousSeenAt == null || now - previousSeenAt > PER_READING_OWNERSHIP_FRESH_MS
        if (wasStale) executor.execute { runCatching { announceAndReconcile() } }
    }

    /** Wear's wire drops milliseconds; do not identify a different row in the same minute. */
    internal fun hasRecentLocalReadingAtWireTime(serial: String, sampleSec: Long, maxAgeMs: Long): Boolean {
        val receipt = localReadingSeenAt[key(serial)] ?: return false
        return receipt.sampleTimeMs / 1000L == sampleSec &&
            System.currentTimeMillis() - receipt.arrivalTimeMs in 0L..maxAgeMs
    }

    /** Receipt for the same reading, allowing Room's minute-aligned timestamp. */
    internal fun localReadingArrivalMs(serial: String?, sampleTimeMs: Long): Long? {
        val id = serial?.takeIf { it.isNotBlank() } ?: return null
        return localReadingSeenAt[key(id)]
            ?.takeIf { it.sampleTimeMs / 60_000L == sampleTimeMs / 60_000L }
            ?.arrivalTimeMs
    }

    /**
     * A reading taken at [sampleMs] arrived over a GATT this process connected
     * itself: not synced from the peer, not imported over Clone. Both screens
     * show it; see [directReadingView]. It counts at its own time, and only
     * when it is a new reading, not one this device already had from itself or
     * from the peer ([DirectReadingStatus.isNewDirectReading]).
     */
    @JvmStatic
    fun noteDirectReading(serial: String?, sampleMs: Long) {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        val now = System.currentTimeMillis()
        val atMs = DirectReadingStatus.directReadingTime(sampleMs, now)
        val isNew = DirectReadingStatus.isNewDirectReading(
            readingMs = atMs,
            nowMs = now,
            lastDirectMs = DirectSensorReadings.lastMs(target),
            lastSyncedMs = syncedReadings[key(target)] ?: 0L,
        )
        if (!isNew) return
        DirectSensorReadings.note(target, atMs)
        bumpRevision()
        // Tell the peer now rather than at the next tick, when it is due at all.
        if (started) executor.execute { runCatching { announce() }.onFailure { Log.stack(LOG_ID, "direct", it) } }
    }

    /**
     * The peer filled in readings of [serial] up to [newestMs]. Asked a moment
     * before its next measurement, the sensor may then serve this device the
     * newest of them, which is no fresh reading of its own.
     */
    @JvmStatic
    fun noteSyncedReading(serial: String?, newestMs: Long) {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        if (newestMs <= 0L) return
        syncedReadings.merge(key(target), newestMs, ::maxOf)
    }

    /** Per sensor, the newest reading the peer filled in; see [noteSyncedReading]. */
    private val syncedReadings = ConcurrentHashMap<String, Long>()

    /**
     * Who reads [serial] itself, for the screens: when each device last took a
     * reading straight from the sensor. The peer's comes from its reports, so
     * an older build that does not send it reads as unknown.
     *
     * Null for an unusable serial, or on a phone with the companion off.
     */
    @JvmStatic
    @JvmOverloads
    fun directReadingView(serial: String?, nowMs: Long = System.currentTimeMillis()): DirectReadingView? {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return null
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) return null
        val own = DirectReadingFact.at(DirectSensorReadings.lastMs(target))
        val peer = peerReportFor(target)?.directReading ?: DirectReadingFact.UNKNOWN
        val watch = if (Applic.isWearable) own else peer
        val directOn = directOnWatch(target)
        return DirectReadingView(
            phone = if (Applic.isWearable) peer else own,
            watch = watch,
            directOnWatch = directOn,
            readsAlongside = readsAlongside(target),
            watchUntimedSinceMs = trackWatchUntimed(target, directOn, watch, nowMs),
            nowMs = nowMs,
        )
    }

    /** "Direct sensor on watch" is on for [serial]: on a phone, assigned to a watch; on a watch, told to read it. */
    private fun directOnWatch(serial: String): Boolean =
        if (Applic.isWearable) WearSensorClaim.isDirectRequested() else assignedToWatch(serial)

    /**
     * Keeps [watchUntimedSinceMs] running while no screen is open, so a watch
     * that has said nothing for an hour shows as such the moment one opens.
     */
    private fun trackWatchUntimed(serial: String, nowMs: Long) {
        val watch = if (Applic.isWearable) {
            DirectReadingFact.at(DirectSensorReadings.lastMs(serial))
        } else {
            peerReportFor(serial)?.directReading ?: DirectReadingFact.UNKNOWN
        }
        trackWatchUntimed(serial, directOnWatch(serial), watch, nowMs)
    }

    private fun trackWatchUntimed(serial: String, directOn: Boolean, watch: DirectReadingFact, nowMs: Long): Long {
        val id = key(serial)
        val since = DirectReadingStatus.untimedSince(directOn, watch, watchUntimedSinceMs[id], nowMs)
        if (since == null) watchUntimedSinceMs.remove(id) else watchUntimedSinceMs.putIfAbsent(id, since)
        return watchUntimedSinceMs[id] ?: 0L
    }

    /**
     * Whether this device is the one reading [serial] right now. Readings that
     * arrive over the Data Layer for a sensor we hold ourselves cannot replace
     * local samples. WearSync2 may fill missing managed-watch history slots.
     */
    @JvmStatic
    fun readsLocally(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        if (releaseState.isReleased(target)) return false
        return holdsSensor(target)
    }

    /**
     * Whether both devices are reading [serial] right now, each over its own
     * channel: then neither needs the other's readings, except one it missed.
     */
    @JvmStatic
    fun bothRead(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        if (findGatt(target)?.readsAlongside() != true || !readsLocally(target)) return false
        return peerReadsCurrently(target)
    }

    /**
     * Whether both devices read [serial] at once, each over its own channel (a
     * G7): [SuperGattCallback.readsAlongside], or before this device has a
     * driver for it, what its record is ([resolveReadsAlongside]).
     */
    @JvmStatic
    fun readsAlongside(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        return resolveReadsAlongside(findGatt(target)?.readsAlongside()) { recordReadsAlongside(target) }
    }

    /**
     * Whether both devices are set to read a sensor this device has: one read
     * alongside ([readsAlongside]) with "Direct sensor on watch" on for it.
     * The watch then pushes the phone none of its readings, the phone pushes
     * the watch only those the watch has not said it read itself, and a device
     * that still misses one asks for it from its loss alarm.
     */
    @JvmStatic
    fun anySetToReadAlongside(): Boolean = runCatching {
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) return@runCatching false
        localSensorNames().filterNotNull().any { directOnWatch(it) && readsAlongside(it) }
    }.getOrDefault(false)

    /** A Dexcom record: its driver, DexGattCallback, is the one that reads alongside. */
    private fun recordReadsAlongside(serial: String): Boolean =
        runCatching { Natives.isDexcomRecord(serial) }.getOrDefault(false)

    /** Whether the peer reads any sensor itself, so it can be asked for a reading this device missed. */
    @JvmStatic
    fun peerReadsAny(): Boolean =
        peerSerials.values.any { serial -> peerReadsCurrently(serial) }

    private fun peerReadsCurrently(serial: String): Boolean {
        val peer = peerReportFor(serial) ?: return false
        return peer.owns && System.currentTimeMillis() - peer.receivedAtMs <= PEER_SILENT_AFTER_MS
    }

    /**
     * The peer's own newest reading of [serial], straight from the sensor, as
     * its last report put it; unknown before it has said. Holding a sensor is
     * not reading it: a watch whose G7 bond was lost still held it.
     */
    @JvmStatic
    fun peerDirectReading(serial: String?): DirectReadingFact {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return DirectReadingFact.UNKNOWN
        return peerReportFor(target)?.directReading ?: DirectReadingFact.UNKNOWN
    }

    /**
     * True when this device deliberately let a sensor go to the other one.
     *
     * Distinct from simply having no connection: a driver that briefly drops out
     * is still the authority on its own last reading, whereas one we stood down
     * from is holding a value that stopped being current the moment we released.
     */
    @JvmStatic
    fun hasStoodDown(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        return releaseState.isReleased(target)
    }

    /**
     * Hard gate consulted at every route to connectGatt: while the peer owns the
     * sensor, and on a watch for a sensor the phone reads alongside it unless the
     * watch was told to read it too ([resolveWatchStaysOffAlongside]): dialling
     * it costs the watch's battery and, the first time, a pairing prompt.
     *
     * Called under [callback]'s monitor, so it never looks the callback up in
     * the driver roster: that lock is taken before a callback's.
     */
    @JvmStatic
    fun blocksLocalConnection(callback: SuperGattCallback?): Boolean {
        val cb = callback ?: return false
        val target = cb.SerialNumber?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        if (releaseState.isReleased(target)) return true
        return resolveWatchStaysOffAlongside(
            isWearable = Applic.isWearable,
            directRequested = WearSensorClaim.isDirectRequested(),
            readsAlongside = cb.readsAlongside(),
            phoneReadsIt = phoneReadsByDriverSerial[target.lowercase(Locale.ROOT)] == true,
        )
    }

    /**
     * On a watch, per driver serial as spelled, whether the phone reports reading
     * that sensor now. [blocksLocalConnection] cannot match the phone's names for
     * a sensor itself, so every reconciliation records the answer here.
     */
    private val phoneReadsByDriverSerial = ConcurrentHashMap<String, Boolean>()

    private fun notePhoneReads(serial: String, reads: Boolean) {
        runCatching { SensorBluetooth.mygatts() }.getOrNull()?.forEach { gatt ->
            val name = gatt.SerialNumber?.trim() ?: return@forEach
            if (sameSensor(name, serial)) phoneReadsByDriverSerial[name.lowercase(Locale.ROOT)] = reads
        }
    }

    /** Phone UI state for the deliberate gap and the subsequent watch-owned stream. */
    @JvmStatic
    fun handoffUiState(serial: String?): SensorHandoffUiState {
        if (Applic.isWearable) return SensorHandoffUiState.NONE
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) }
            ?: return SensorHandoffUiState.NONE
        val companionEnabled = MessageSender.outgoingAllowed()
        if (!companionEnabled) return SensorHandoffUiState.NONE
        val peer = peerReportFor(target)
        val now = System.currentTimeMillis()
        val autoSwitch = autoSwitchEnabled()
        // A watch that discovery can no longer find is not streaming to us,
        // whatever its last report said; saying otherwise is what "it kept
        // trying to receive data from the watch" looked like on screen.
        val peerGone = peerGone(autoSwitch)
        val silentAfter = if (autoSwitch) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        return resolveSensorHandoffUiState(
            companionEnabled = companionEnabled,
            releasedLocally = releaseState.isReleased(target),
            peerOwns = peer?.owns == true,
            peerReportFresh = !peerGone && peer != null && now - peer.receivedAtMs <= silentAfter,
            peerHasReading = peer != null && peer.lastReadingMs > 0L,
        )
    }

    /**
     * The global companion switch is an ownership boundary, not only a transport
     * preference. When it goes off, stale routing and peer reports must not keep
     * the phone released from its sensor.
     */
    @JvmStatic
    fun onCompanionEnabledChanged(enabled: Boolean) {
        if (Applic.isWearable) return
        executor.execute {
            runCatching {
                if (!enabled) {
                    peerReports.clear()
                    peerSerials.clear()
                    peerOwnsFalseSinceMs.clear()
                    yieldStartedAt.clear()
                    watchUntimedSinceMs.clear()
                    // Switched on again, it greets the watch as after a start.
                    peerHeardSinceStart = false
                    peerChargingReport = null
                    resumeReleasedSensors("WearOS companion disabled")
                }
                reconcile()
                UiRefreshBus.requestStatusRefresh()
            }.onFailure { Log.stack(LOG_ID, "companion enabled=$enabled", it) }
        }
    }

    /** User explicitly revoked a handoff from the sensor card. */
    @JvmStatic
    fun requestPhoneOwnership(serial: String?) {
        if (Applic.isWearable) return
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return
        executor.execute {
            runCatching {
                forgetPeerReport(target)
                yieldStartedAt.remove(key(target))
                if (releaseState.isReleased(target)) {
                    resume(target, "requested on phone")
                } else if (!holdsSensor(target)) {
                    findGatt(target)?.let { gatt ->
                        gatt.setPause(false)
                        gatt.connectDevice(RESUME_DELAY_MS)
                    }
                }
                UiRefreshBus.requestStatusRefresh()
            }.onFailure { Log.stack(LOG_ID, "requestPhoneOwnership($target)", it) }
        }
    }

    /** The peer told us what it is holding. */
    @JvmStatic
    fun onPeerReport(data: ByteArray?) {
        if (!Applic.isWearable && !MessageSender.outgoingAllowed()) return
        val report = decodeReport(data) ?: return
        // Hearing from the peer is proof it is there, whatever the last send said.
        peerDeliverable = true
        val firstSinceStart = !peerHeardSinceStart
        peerHeardSinceStart = true
        val now = System.currentTimeMillis()
        // Filed under this device's key for the sensor, whichever name the peer
        // used: an older watch names a G7 by its six-character listing.
        val id = key(report.serial)
        // Before storing: the previous word may have come under another spelling.
        val previousOwns = peerReportFor(report.serial)?.owns
        val falseSince = resolvePeerStandDownStart(
            previousOwns = previousOwns,
            reportOwns = report.owns,
            currentFalseSinceMs = standDownSinceFor(report.serial),
            nowMs = now,
        )
        if (falseSince == null) forgetStandDown(report.serial) else peerOwnsFalseSinceMs[id] = falseSince
        peerSerials.merge(id, report.serial, ::fullerSpelling)
        peerReports[id] = SensorOwnershipPolicy.PeerReport(
            owns = report.owns,
            lastReadingMs = report.lastReadingMs,
            receivedAtMs = now,
            directReading = DirectReadingStatus.fromWire(report.directAgeMs, now),
        )
        if (!Applic.isWearable) {
            peerChargingReport = PeerCharging(decodeCharging(data), System.currentTimeMillis())
        }
        if (Log.doLog) {
            Log.i(
                LOG_ID,
                "peer holds ${report.serial}=${report.owns} newest=${report.lastReadingMs} " +
                    "direct age=${report.directAgeMs ?: "unsent"}${filedAs(report.serial, id)}",
            )
        }
        bumpRevision()
        executor.execute { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "reconcile", it) } }
        if (firstSinceStart) {
            executor.execute {
                runCatching { requestMissedWhileDown() }.onFailure { Log.stack(LOG_ID, "missed while down", it) }
            }
        }
        if (report.answerRequested && now - lastAnsweredAtMs >= ANSWER_MIN_INTERVAL_MS) {
            // The peer has just started and heard nothing from here yet.
            lastAnsweredAtMs = now
            Log.i(LOG_ID, "the other device has not heard from this one since it started: answering")
            executor.execute { runCatching { announce(answering = true) }.onFailure { Log.stack(LOG_ID, "answer", it) } }
        }
        if (falseSince != null) {
            // An unchanged owns=false is only repeated at the heartbeat, and the
            // tick is a minute: reconcile again when the confirmation window
            // closes, so a real hand-back waits the window and not the tick.
            runCatching {
                executor.schedule(
                    { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "stand-down reconcile", it) } },
                    PEER_STOOD_DOWN_CONFIRM_MS + 1_000L,
                    TimeUnit.MILLISECONDS,
                )
            }
        }
    }

    /** Whether a report from the peer has arrived since this process started. */
    @Volatile private var peerHeardSinceStart = false

    /** When this device last answered a report that asked for it; see [announce]. */
    @Volatile private var lastAnsweredAtMs = 0L

    /** A peer that just started sends one report per sensor; one answer covers them all. */
    private const val ANSWER_MIN_INTERVAL_MS = 30_000L

    /**
     * The first word from the peer since this process started. For a sensor
     * both read, a device that misses a reading asks for it from its loss
     * alarm: the watch pushes the phone none, and a push the phone sends a
     * watch that is down is lost. A reading missed while this
     * device was down (an install, a reboot) had no alarm left to ask for it,
     * so the watch showed "No value" until its app was opened, and the phone
     * waited for the sensor's own backfill. Ask once, now: only for what came
     * after this device's newest reading, and only the slots it lacks are
     * taken ([WearSync2.onChunk]).
     */
    private fun requestMissedWhileDown() {
        val alongside = sensors().firstOrNull { readsAlongside(it) } ?: return
        Log.i(LOG_ID, "first report from the other device since starting: asking it for what $alongside missed")
        WearSync2.requestSync()
    }

    /** The peer's name for a sensor to keep: the fuller of two names of it, else the newer. */
    private fun fullerSpelling(kept: String, arrived: String): String =
        if (kept.length > arrived.length && SensorIdentity.sameNativeSensor(kept, arrived)) kept else arrived

    /** For the log: the key a peer's name was filed under, when it is not that name. */
    private fun filedAs(serial: String, id: String): String =
        if (serial.trim().equals(id, ignoreCase = true)) "" else " (here $id)"

    /**
     * The peer's report for a sensor, matched by identity rather than by an
     * exact key.
     *
     * A device spells a sensor differently depending on what it knows about it —
     * the watch answered about "6CA04230E260" until it took the sensor, then
     * switched to the short alias "230E260". Keyed lookups missed from that
     * moment on, so the phone never heard that the handover had succeeded, gave
     * up and took the sensor back.
     */
    private fun peerReportFor(serial: String): SensorOwnershipPolicy.PeerReport? {
        peerReports[key(serial)]?.let { return it }
        return peerSerials.entries
            .asSequence()
            .filter { (_, spelling) -> sameSensor(spelling, serial) }
            .mapNotNull { (id, _) -> peerReports[id] }
            // Several spellings of one sensor: trust the most recent word.
            .maxByOrNull { it.receivedAtMs }
    }

    /**
     * [peerReportFor], with a peer that was reading the sensor and has just said
     * it let go still served as owning it until [PEER_STOOD_DOWN_CONFIRM_MS] has
     * passed; see [resolvePeerStandDownStart]. Its receivedAtMs and lastReadingMs
     * stay current, so the peer does not start looking silent from an older one.
     */
    private fun confirmedPeerReportFor(serial: String, nowMs: Long): SensorOwnershipPolicy.PeerReport? {
        val raw = peerReportFor(serial) ?: run {
            forgetStandDown(serial)
            return null
        }
        if (raw.owns) return raw
        val since = standDownSinceFor(serial)
        if (resolvePeerStandDownConfirmed(since, nowMs, PEER_STOOD_DOWN_CONFIRM_MS)) {
            if (since != null) forgetStandDown(serial)
            return raw
        }
        return raw.copy(owns = true)
    }

    /** The running stand-down window for any spelling of [serial]. */
    private fun standDownSinceFor(serial: String): Long? {
        peerOwnsFalseSinceMs[key(serial)]?.let { return it }
        return peerSerials.entries
            .asSequence()
            .filter { (_, spelling) -> sameSensor(spelling, serial) }
            .mapNotNull { (id, _) -> peerOwnsFalseSinceMs[id] }
            .maxOrNull()
    }

    private fun forgetStandDown(serial: String) {
        peerOwnsFalseSinceMs.remove(key(serial))
        peerSerials.entries
            .filter { (_, spelling) -> sameSensor(spelling, serial) }
            .forEach { (id, _) -> peerOwnsFalseSinceMs.remove(id) }
    }

    private fun announceAndReconcile() {
        announce()
        reconcile()
        if (!Applic.isWearable && MessageSender.outgoingAllowed()) {
            runCatching { ManagedSensorHandoff.followNewestDexcom() }
                .onFailure { Log.stack(LOG_ID, "follow newest G7", it) }
        }
    }

    /**
     * Announces ownership — but only when it has something new to say.
     *
     * This used to send a message per sensor every minute, from both devices,
     * for as long as either was running. Each one wakes the peer's
     * WearableListenerService, so a paired phone was pulled out of doze around
     * the clock whether or not anything had changed. Nothing in the protocol
     * needed that: the arbitration reacts to changes, and the peer-silence
     * timeout only needs a heartbeat slow enough not to matter.
     *
     * A change is sent immediately; an unchanged state is repeated at
     * [ANNOUNCE_HEARTBEAT_MS] so a peer that missed one still converges.
     * [answering] sends every sensor's state whatever changed: the peer asked.
     *
     * Until the peer has been heard from since this process started, every
     * report asks it to answer at once. Otherwise a device that has just
     * started hears nothing until the peer's next change or heartbeat, and it
     * cannot ask for the readings it missed while it was down
     * ([onPeerReport]).
     */
    private fun announce(answering: Boolean = false) {
        if (!MessageSender.outgoingAllowed()) return
        val now = System.currentTimeMillis()
        val autoSwitch = autoSwitchEnabled()
        val heartbeat = if (autoSwitch) AUTO_SWITCH_HEARTBEAT_MS else ANNOUNCE_HEARTBEAT_MS
        val askAnswer = !peerHeardSinceStart
        // At most one blocking send per pass: an unreachable peer costs the send
        // its full timeout, and doing that once per sensor would starve the tick
        // this runs on.
        var probed = false
        // Watch: its charger state rides along, for where the phone's alarms
        // ring. A change goes out at once, as an ownership change does.
        val charging = if (Applic.isWearable) localCharging() else null
        val chargingDue = Applic.isWearable && (chargingAnnounceDue || charging != lastAnnouncedCharging)
        var sent = false
        sensors().forEach { serial ->
            val owns = holdsSensor(serial, now)
            val newest = localReadings[key(serial)] ?: 0L
            val direct = DirectSensorReadings.lastMs(serial)
            val id = key(serial)
            // The reading time changes every minute by nature, so it is not part
            // of what counts as a change; only ownership is — except that while
            // the watch is told to read the sensor, the peer's screens need each
            // device's own newest reading to say which one is reading it.
            // The first accepted reading after a GATT-only report changes
            // what the peer can show, even when ownership itself is unchanged.
            val announced = owns to (newest > 0L)
            val previous = lastAnnounced[id]
            val lastAt = lastAnnouncedAt[id] ?: 0L
            val dueForHeartbeat = now - lastAt >= heartbeat
            val directNews = DirectReadingStatus.reportDue(
                directOnWatch = directOnWatch(serial),
                directReadingMs = direct,
                lastReportedDirectMs = lastAnnouncedDirect[id] ?: 0L,
                lastReportedAtMs = lastAt,
                nowMs = now,
            )
            if (!answering && previous == announced && !dueForHeartbeat && !directNews && !chargingDue) return@forEach
            sent = true
            val payload = encode(
                serial,
                owns,
                newest,
                DirectReadingStatus.wireAge(direct, now),
                charging,
                answerRequested = askAnswer,
            )
            if (autoSwitch && !probed) {
                probed = true
                val delivered = MessageSender.sendSyncMessageAwait(
                    WearMessagePath.SYNC2_OWN,
                    payload,
                    timeoutSeconds = PROBE_SEND_TIMEOUT_SECONDS,
                )
                if (delivered != peerDeliverable) {
                    Log.i(LOG_ID, "peer ${if (delivered) "reachable again" else "unreachable"}")
                    peerDeliverable = delivered
                }
            } else {
                MessageSender.sendSyncMessage(WearMessagePath.SYNC2_OWN, payload)
            }
            lastAnnounced[id] = announced
            lastAnnouncedAt[id] = now
            lastAnnouncedDirect[id] = direct
        }
        if (sent && Applic.isWearable) {
            lastAnnouncedCharging = charging
            chargingAnnounceDue = false
        }
    }

    /**
     * Phone: the charger state the watch's last ownership report carried, and when
     * it arrived; null with none since the watch was last in reach.
     */
    internal fun peerChargingHeard(): tk.glucodata.alerts.WatchAlarmReadiness.Charging? =
        peerChargingReport?.let { tk.glucodata.alerts.WatchAlarmReadiness.Charging(it.charging, it.receivedAtMs) }

    /** Watch: whether it is on its charger (plugged in, charging or full), or null if unreadable. */
    internal fun localCharging(): Boolean? = runCatching {
        val status = Applic.app?.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
        ) ?: return@runCatching null
        val plugged = status.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1)
        if (plugged < 0) null else plugged != 0
    }.getOrNull()

    private fun autoSwitchEnabled(): Boolean =
        runCatching { AutoSensorSwitch.isEnabled() }.getOrDefault(false)

    /**
     * How long discovery has reported no peer, or -1 while it is finding one.
     *
     * The grace period applied to this keeps a blip in capability discovery from
     * being read as the other device leaving: acting on it hands the sensor
     * over, and an assigned owner coming straight back opens a fresh stand-down
     * window. Half a minute is far below the timeouts this replaces and far
     * above any momentary gap.
     */
    private fun undiscoverableForMs(): Long {
        val unreachable = runCatching { MessageSender.peerUnreachable() }.getOrDefault(false)
        if (!unreachable) {
            peerUndiscoverableSince = 0L
            return -1L
        }
        val since = peerUndiscoverableSince
        if (since == 0L) {
            peerUndiscoverableSince = System.currentTimeMillis()
            return 0L
        }
        return System.currentTimeMillis() - since
    }

    private fun peerGone(autoSwitch: Boolean): Boolean = resolvePeerGone(
        autoSwitchEnabled = autoSwitch,
        undiscoverableForMs = undiscoverableForMs(),
        graceMs = PEER_UNDISCOVERABLE_GRACE_MS,
    )

    /**
     * Capability discovery found, or stopped finding, the other device. This is
     * the fastest honest word we get on it leaving — the phone otherwise sat
     * released from a sensor for the whole handover window while discovery had
     * been reporting no watch at all for a minute.
     */
    @JvmStatic
    fun onPeerReachabilityChanged(reachable: Boolean) {
        if (!started) return
        Log.i(LOG_ID, "peer ${if (reachable) "discovered" else "no longer discoverable"}")
        if (reachable) {
            peerDeliverable = true
            peerUndiscoverableSince = 0L
        } else if (peerUndiscoverableSince == 0L) {
            peerUndiscoverableSince = System.currentTimeMillis()
        }
        if (reachable && Applic.isWearable) {
            // The phone may have missed a charger change while it was away.
            chargingAnnounceDue = true
            executor.execute { runCatching { announce() }.onFailure { Log.stack(LOG_ID, "charging announce", it) } }
        } else if (!reachable) {
            // A watch out of reach may be put on its charger without a word.
            peerChargingReport = null
        }
        executor.execute {
            runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "reachability reconcile", it) }
        }
        if (reachable) return
        // Reconcile again once the grace has run out; nothing else is due to
        // happen until the minute tick, and the point is not to wait for it.
        runCatching {
            executor.schedule(
                { runCatching { reconcile() }.onFailure { Log.stack(LOG_ID, "grace reconcile", it) } },
                PEER_UNDISCOVERABLE_GRACE_MS + 1_000L,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /** What was last put on the wire per sensor, so a repeat stays silent. */
    private val lastAnnounced = ConcurrentHashMap<String, Pair<Boolean, Boolean>>()
    private val lastAnnouncedAt = ConcurrentHashMap<String, Long>()
    private val lastAnnouncedDirect = ConcurrentHashMap<String, Long>()

    private fun reconcile() {
        val now = System.currentTimeMillis()
        val companionEnabled = Applic.isWearable || MessageSender.outgoingAllowed()
        val autoSwitch = autoSwitchEnabled()
        // The watch can only take a sensor over with its radio armed, and the
        // native handshake disarms it every time the phone says it is reading.
        if (Applic.isWearable && autoSwitch) {
            // On the native slot, not this executor: setmynetinfo writes the
            // same flag there and is not re-entrant.
            MessageReceiver.runNativeOp("keep watch radio armed") {
                AutoSensorSwitch.keepWatchRadioArmed("reconcile")
            }
        }
        // Automatic switching is the one mode that acts on the peer being gone
        // rather than merely quiet, so an undeliverable announcement retires its
        // report at once instead of waiting out the silence timeout.
        val peerGone = peerGone(autoSwitch)
        val peerSilentAfterMs =
            if (autoSwitch) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        sensors().forEach { serial ->
            val id = key(serial)
            val peer = if (companionEnabled && !peerGone) confirmedPeerReportFor(serial, now) else null
            if (Applic.isWearable) notePhoneReads(serial, !peerGone && peerReadsCurrently(serial))
            val intent = intentFor(serial, companionEnabled)
            val holds = holdsSensor(serial, now)
            // Read alongside the peer over its own channel: neither device stands
            // down for the other, so there is nothing to hand over. Known from the
            // record too, before this device's driver for it exists.
            val shouldRead = if (readsAlongside(serial)) {
                intent != SensorOwnershipPolicy.Intent.NEVER
            } else SensorOwnershipPolicy.shouldReadLocally(
                isPhone = !Applic.isWearable,
                intent = intent,
                localHasConnection = holds,
                localLastReadingMs = localReadings[id] ?: 0L,
                peer = peer,
                nowMs = now,
                peerSilentAfterMs = peerSilentAfterMs,
                yieldUntilMs = yieldDeadline(id, intent, peer, now, peerGone),
            )
            val released = releaseState.isReleased(serial)
            when {
                !shouldRead && !released -> release(serial)
                shouldRead && released -> resume(serial)
                // Should be reading it, never stood down from it, and has no
                // connection. Reconnecting only ever happened on the way back
                // from a release, so a device that was armed while the sensor
                // was simply not its own sat here doing nothing at all.
                shouldRead && autoSwitch && !holds -> nudge(serial)
            }
            if (companionEnabled) {
                runCatching { trackWatchUntimed(serial, now) }
                    .onFailure { Log.stack(LOG_ID, "untimed($serial)", it) }
            }
        }
        // A watch told to read a sensor must still be reading it whatever was
        // rebuilt, toggled or received since: put the radio and the driver back.
        if (Applic.isWearable) {
            runCatching { WatchSensorRadio.keepReading(releaseState::isReleased) }
                .onFailure { Log.stack(LOG_ID, "keep reading", it) }
        }
    }

    /**
     * What this device should do with a sensor.
     *
     * The watch always takes what it can: with no assignment it only ends up
     * reading a sensor the phone has stopped reading, which is the automatic
     * "whichever device can reach it" behaviour. The phone stands aside only
     * where the user has actually assigned the sensor to the watch.
     */
    private fun intentFor(serial: String, companionEnabled: Boolean): SensorOwnershipPolicy.Intent =
        resolveSensorOwnershipIntent(
            isWearable = Applic.isWearable,
            companionEnabled = companionEnabled,
            directRequested = Applic.isWearable && WearSensorClaim.isDirectRequested(),
            assignedToWatch = !Applic.isWearable && assignedToWatch(serial),
        )

    /**
     * Until when this device stays off the sensor.
     *
     * The window opens when the handover starts and closes once it expires; if
     * the watch took the sensor in the meantime the ordinary rules keep the phone
     * off anyway. A handover that failed is retried periodically, so a watch that
     * was out of range gets another chance without the user touching anything.
     */
    private fun yieldDeadline(
        id: String,
        intent: SensorOwnershipPolicy.Intent,
        peer: SensorOwnershipPolicy.PeerReport?,
        now: Long,
        peerGone: Boolean = false,
    ): Long {
        val window = resolveYieldWindow(
            intent = intent,
            peerOwns = peer?.owns == true,
            peerGone = peerGone,
            startedAtMs = yieldStartedAt[id],
            nowMs = now,
            windowMs = YIELD_WINDOW_MS,
            retryIntervalMs = YIELD_RETRY_INTERVAL_MS,
        )
        if (window.startedAtMs == null) yieldStartedAt.remove(id) else yieldStartedAt[id] = window.startedAtMs
        window.logMessage?.let { Log.i(LOG_ID, it.replace("%s", id)) }
        return window.deadlineMs
    }

    /** Whether the user has assigned the sensor to the watch, read from prefs. */
    private fun assignedToWatch(serial: String): Boolean = runCatching {
        val prefs = Applic.app
            ?.getSharedPreferences("wear_routing_request", android.content.Context.MODE_PRIVATE)
            ?: return@runCatching false
        val requestedNodes = prefs.all
            .filter { (prefKey, value) -> prefKey.startsWith("direct.") && value == true }
            .keys
            .map { it.removePrefix("direct.") }
        requestedNodes.any { nodeId ->
            val assigned = prefs.getString("sensor.$nodeId", null)
            if (!assigned.isNullOrBlank()) {
                sameSensor(assigned, serial)
            } else {
                // Absence-only migration for requests saved by older builds:
                // they meant the sensor selected when direct mode was enabled,
                // not every sensor on the phone.
                sameSensor(SensorIdentity.resolveMainSensor(), serial)
            }
        }
    }.getOrDefault(false)

    /**
     * Upgrade recovery for builds that switched Wear off but left a direct
     * assignment and a paused driver behind. A stale direct request is the
     * evidence that this pause belonged to handoff; ordinary user-paused
     * sensors are left alone.
     */
    private fun recoverDisabledCompanionRouting() {
        if (Applic.isWearable || MessageSender.outgoingAllowed()) return
        val context = Applic.app ?: return
        val prefs = context.getSharedPreferences(
            "wear_routing_request",
            android.content.Context.MODE_PRIVATE,
        )
        val directNodes = prefs.all
            .filter { (prefKey, value) -> prefKey.startsWith("direct.") && value == true }
            .keys
            .map { it.removePrefix("direct.") }
            .filter { it.isNotBlank() }
        if (directNodes.isEmpty()) return

        val fallback = SensorIdentity.resolveMainSensor()
        val assignedSensors = directNodes.mapNotNull { nodeId ->
            prefs.getString("sensor.$nodeId", null)?.takeIf { it.isNotBlank() } ?: fallback
        }.distinctBy(::key)
        directNodes.forEach { nodeId -> MessageSender.sendDirectSensorStop(nodeId) }
        val editor = prefs.edit()
        directNodes.forEach { nodeId ->
            editor.putBoolean("direct.$nodeId", false)
            editor.remove("sensor.$nodeId")
        }
        editor.apply()

        peerReports.clear()
        peerSerials.clear()
        peerOwnsFalseSinceMs.clear()
        yieldStartedAt.clear()
        assignedSensors.forEach { serial ->
            releaseState.resume(serial)
            releasedGatts(serial).forEach { gatt ->
                gatt.setPause(false)
            }
        }
        Applic.setbluetooth(context, true)
        UiRefreshBus.requestStatusRefresh()
        Log.i(
            LOG_ID,
            "recovered ${assignedSensors.size} phone sensor(s) from stale disabled-Wear routing",
        )
    }

    private fun release(serial: String) {
        // Mark first. A callback may be created after this reconciliation; it
        // must still be unable to connect.
        releaseState.release(serial)
        // Readings from before the release prove nothing about holding it later.
        localReadingSeenAt.remove(key(serial))
        Log.i(LOG_ID, "standing down from $serial: the other device is reading it")
        // Every callback under any of the sensor's names, its GATT closed and not only
        // disconnected: a paused callback never reconnects or closes it itself.
        releasedGatts(serial).forEach { gatt ->
            runCatching {
                gatt.setPause(true)
                gatt.closeGattTransport()
            }.onFailure { Log.stack(LOG_ID, "release($serial)", it) }
        }
    }

    private fun releasedGatts(serial: String): List<SuperGattCallback> = runCatching {
        val id = key(serial)
        SensorBluetooth.mygatts()?.filter { gatt ->
            val name: String? = gatt.SerialNumber
            name != null && (key(name) == id || SensorIdentity.matches(name, serial))
        }
    }.getOrNull().orEmpty()

    private fun resume(serial: String, reason: String = "the other device is no longer reading it") {
        releaseState.resume(serial)
        // Every callback release() paused: one left paused never dials again.
        val gatts = releasedGatts(serial)
        if (gatts.isEmpty()) {
            // Nothing to reconnect: this device has no driver for the sensor, so
            // arbitration handing it over here achieves nothing. On a watch that
            // means Bluetooth was never brought up, or the sensor's record never
            // arrived — both of which look exactly like "it just stalled".
            Log.w(LOG_ID, "cannot take $serial back ($reason): no local driver for it")
            return
        }
        Log.i(LOG_ID, "taking $serial back: $reason")
        gatts.forEach { gatt ->
            runCatching {
                gatt.setPause(false)
                gatt.connectDevice(RESUME_DELAY_MS)
            }.onFailure { Log.stack(LOG_ID, "resume($serial)", it) }
        }
    }

    /**
     * Ask an idle driver to try the sensor again.
     *
     * SuperGattCallback.reconnect rate-limits itself — it does nothing while a
     * connection attempt is less than a minute old or a reading is still fresh —
     * so this is safe to call from every reconciliation.
     */
    private fun nudge(serial: String) {
        val gatt = findGatt(serial)
        if (gatt == null) {
            // Nothing here can read this sensor: on a watch that means Bluetooth
            // never came up or the sensor's record never arrived. Said once per
            // sensor — every reconciliation hits this for a sensor only the peer
            // has a driver for, and it filled a trace with 205 copies.
            if (driverlessReported.add(key(serial))) {
                Log.w(LOG_ID, "should be reading $serial but there is no local driver for it")
            }
            return
        }
        driverlessReported.remove(key(serial))
        // Paused, and not by us (a release goes through resume()): the user's
        // pause button, Clone, or a sensor being torn down. Automatic switching
        // used to clear that pause on its next pass and connect anyway.
        if (gatt.pauseRequested()) return
        // Already linked: reconnect() would only tear down a working connection.
        if (gatt.hasLocallyConnectedGatt()) return
        runCatching {
            gatt.reconnect(System.currentTimeMillis())
        }.onFailure { Log.stack(LOG_ID, "nudge($serial)", it) }
    }

    private fun resumeReleasedSensors(reason: String) {
        val releasedByKey = LinkedHashMap<String, String>()
        releaseState.releasedSerials().forEach { serial -> releasedByKey[key(serial)] = serial }
        sensors().forEach { serial ->
            if (releaseState.isReleased(serial)) releasedByKey[key(serial)] = serial
        }
        releasedByKey.values.forEach { resume(it, reason) }
    }

    private fun forgetPeerReport(serial: String) {
        val matchingKeys = peerSerials.entries
            .filter { (id, spelling) -> id == key(serial) || sameSensor(spelling, serial) }
            .map { it.key }
            .toMutableSet()
        matchingKeys.add(key(serial))
        matchingKeys.forEach { id ->
            peerReports.remove(id)
            peerSerials.remove(id)
            peerOwnsFalseSinceMs.remove(id)
        }
    }

    /**
     * Every sensor either device might be reading.
     *
     * Deriving this from local connections alone meant a device with no driver
     * for a sensor said nothing about it at all — and silence is what the other
     * side treats as "gone", so the peer could never learn the difference
     * between "I do not hold it" and "I am not here". Both ends therefore answer
     * about the union: what they hold, what the store knows, and whatever the
     * peer has mentioned.
     *
     * Each sensor once, however many names it came under, and by the name both
     * devices resolve ([SensorIdentity.crossDeviceName], from the fullest one
     * known): the reports go out under it, and every log line says it. A watch
     * holding a G7 as 12345678901 used to answer under its driver's name, the
     * listing "678901", which the phone filed as a sensor of its own.
     */
    private fun sensors(): List<String> {
        val names = localSensorNames() + peerSerials.values
        return SensorIdentity.distinctNativeSensors(names) { a, b -> sameSensor(a, b) }
            .map { SensorIdentity.crossDeviceName(it) ?: it }
            .distinctBy(::key)
    }

    private fun findGatt(serial: String): SuperGattCallback? = runCatching {
        SensorBluetooth.mygatts()?.firstOrNull { sameSensor(it.SerialNumber, serial) }
    }.getOrNull()

    /** Whether the peer currently says it is reading [serial]. */
    @JvmStatic
    fun peerReportsOwning(serial: String?): Boolean {
        val target = serial?.trim()?.takeIf { SensorIdentity.isUsableSensorId(it) } ?: return false
        val peer = peerReportFor(target) ?: return false
        val now = System.currentTimeMillis()
        val silentAfter = if (autoSwitchEnabled()) AUTO_SWITCH_PEER_SILENT_AFTER_MS else PEER_SILENT_AFTER_MS
        if (now - peer.receivedAtMs > silentAfter) return false
        // Inside the stand-down grace the peer still counts as reading it, the
        // same as arbitration treats it (read-only: no window is consumed here).
        return peer.owns ||
            !resolvePeerStandDownConfirmed(standDownSinceFor(target), now, PEER_STOOD_DOWN_CONFIRM_MS)
    }

    /** See [resolveLocalOwnershipProof]. */
    private fun holdsSensor(serial: String, nowMs: Long = System.currentTimeMillis()): Boolean = runCatching {
        val matching = SensorBluetooth.mygatts()
            ?.filter { sameSensor(it.SerialNumber, serial) }
            .orEmpty()
        if (matching.isEmpty()) return@runCatching false
        resolveLocalOwnershipProof(
            released = releaseState.isReleased(serial),
            gattConnected = matching.any { it.hasLocallyConnectedGatt() },
            connectsPerReading = matching.any { it.connectsPerReading() },
            lastLocalReadingSeenAtMs = localReadingSeenAt[key(serial)]?.arrivalTimeMs,
            nowMs = nowMs,
            perReadingFreshMs = PER_READING_OWNERSHIP_FRESH_MS,
            connectedStaleMs = CONNECTED_OWNERSHIP_STALE_MS,
        )
    }.getOrDefault(false)

    // ---------------------------------------------------------------- wire

    //   [u8 ver=1][u8 owns][u8 len][serial utf8][i64 lastReadingMs]
    //   [u8 status]        appended later:
    //                      bit 0 = on its charger (the watch),
    //                      bit 1 = answer this report (Report.answerRequested),
    //                      bit 2 = charger state unknown (bit 0 then means nothing)
    //   [i64 directAgeMs]  appended later; -1 = never read it itself
    //
    // The appended fields leave the version alone: every build reads the fields
    // it knows and ignores what follows them, and a report without one reads as
    // "unknown". A version bump would instead have made each side drop the
    // other's reports, and with them the arbitration. The status byte may come
    // alone; before directAgeMs it is always there, with bit 2 from a build
    // that has no charger state to give.

    private const val VERSION = 1

    /** Bits of the status byte. */
    private const val STATUS_CHARGING = 0x01
    private const val STATUS_ANSWER_REQUESTED = 0x02
    private const val STATUS_CHARGING_UNKNOWN = 0x04

    /** Where the status byte is: after the header, the serial and lastReadingMs. */
    private fun statusOffset(serialLength: Int) = 3 + serialLength + 8

    private fun status(charging: Boolean?, answerRequested: Boolean): Int =
        (if (charging == true) STATUS_CHARGING else 0) or
            (if (charging == null) STATUS_CHARGING_UNKNOWN else 0) or
            (if (answerRequested) STATUS_ANSWER_REQUESTED else 0)

    /**
     * The whole report: the status byte, with [charging] when known and
     * [answerRequested], then [directAgeMs]. [decodeReport] reads exactly its
     * own fields, so a build without them ignores them.
     */
    internal fun encode(
        serial: String,
        owns: Boolean,
        lastReadingMs: Long,
        directAgeMs: Long,
        charging: Boolean? = null,
        answerRequested: Boolean = false,
    ): ByteArray {
        val serialBytes = serial.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(statusOffset(serialBytes.size) + 1 + 8)
            .put(VERSION.toByte())
            .put(if (owns) 1 else 0)
            .put(serialBytes.size.toByte())
            .put(serialBytes)
            .putLong(lastReadingMs)
            .put(status(charging, answerRequested).toByte())
            .putLong(directAgeMs)
            .array()
    }

    /**
     * Without a direct-reading age, as a build that sends only the charger
     * state does: the status byte when [charging] is known, nothing after it.
     */
    internal fun encode(serial: String, owns: Boolean, lastReadingMs: Long, charging: Boolean? = null): ByteArray {
        val serialBytes = serial.toByteArray(StandardCharsets.UTF_8)
        val buffer = ByteBuffer.allocate(statusOffset(serialBytes.size) + if (charging == null) 0 else 1)
            .put(VERSION.toByte())
            .put(if (owns) 1 else 0)
            .put(serialBytes.size.toByte())
            .put(serialBytes)
            .putLong(lastReadingMs)
        if (charging != null) buffer.put(status(charging, answerRequested = false).toByte())
        return buffer.array()
    }

    /**
     * The status byte's charger state, or null when the report has no status
     * byte, says the state is unknown, or is not a report.
     */
    internal fun decodeCharging(data: ByteArray?): Boolean? {
        val bytes = data ?: return null
        if (decodeReport(bytes) == null) return null
        val statusAt = statusOffset(bytes[2].toInt() and 0xFF)
        if (bytes.size <= statusAt) return null
        val status = bytes[statusAt].toInt()
        if (status and STATUS_CHARGING_UNKNOWN != 0) return null
        return status and STATUS_CHARGING != 0
    }

    /** One ownership report as read off the wire. */
    internal data class Report(
        val serial: String,
        val owns: Boolean,
        val lastReadingMs: Long,
        /** Null when the sender did not include it (an older build); -1 for never. */
        val directAgeMs: Long?,
        /** The sender has heard nothing from this device since it started: answer now. */
        val answerRequested: Boolean = false,
    )

    /** [serial, owns, lastReadingMs], or null when malformed. */
    internal fun decode(data: ByteArray?): Triple<String, Boolean, Long>? =
        decodeReport(data)?.let { Triple(it.serial, it.owns, it.lastReadingMs) }

    internal fun decodeReport(data: ByteArray?): Report? {
        val bytes = data ?: return null
        if (bytes.size < 11) return null
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.get().toInt() != VERSION) return null
        val owns = buffer.get().toInt() != 0
        val length = buffer.get().toInt() and 0xFF
        if (length == 0 || buffer.remaining() < length + 8) return null
        val serialBytes = ByteArray(length)
        buffer.get(serialBytes)
        val serial = String(serialBytes, StandardCharsets.UTF_8)
        if (!SensorIdentity.isUsableSensorId(serial)) return null
        val lastReadingMs = buffer.long
        val status = if (buffer.remaining() >= 1) buffer.get().toInt() else 0
        val directAgeMs = if (buffer.remaining() >= 8) buffer.long else null
        return Report(serial, owns, lastReadingMs, directAgeMs, (status and STATUS_ANSWER_REQUESTED) != 0)
    }
}
