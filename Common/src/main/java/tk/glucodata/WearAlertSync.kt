package tk.glucodata

import android.content.Context
import android.os.Handler
import android.os.Looper
import tk.glucodata.alerts.AlertActions
import tk.glucodata.alerts.AlertType

/** Two-way acknowledgements. Retain the newest action per kind across process death/reconnect. */
object WearAlertSync {
    const val EXTRA_PRESENTED_AT_MS = "alert_presented_at_ms"
    private val lock = Any()
    private val prefs get() = Applic.app?.getSharedPreferences("wear_alert_ack", Context.MODE_PRIVATE)

    private fun current(kind: Int): WearAlertAcknowledgement? {
        val at = prefs?.getLong("at_$kind", 0) ?: 0
        if (at == 0L) return null
        return WearAlertAcknowledgement(kind, prefs?.getBoolean("snoozed_$kind", false) ?: false, at,
            prefs?.getLong("until_$kind", 0) ?: 0)
    }

    private fun save(action: WearAlertAcknowledgement, adoptPending: Boolean = false) {
        prefs?.edit()?.putLong("at_${action.kind}", action.actedAtMs)
            ?.putLong("until_${action.kind}", action.untilMs)
            ?.putBoolean("snoozed_${action.kind}", action.snoozed)
            ?.putBoolean("adopt_pending_${action.kind}", adoptPending)?.apply()
    }

    fun nextActionTimeMillis(kind: Int): Long = synchronized(lock) {
        maxOf(System.currentTimeMillis(), (current(kind)?.actedAtMs ?: 0) + 1)
    }

    fun record(action: WearAlertAcknowledgement) {
        synchronized(lock) { save(action, adoptPending = false) }
        MessageSender.sendAlertAcknowledgement(null, action.encode())
    }

    /** Explicitly clearing a snooze must also clear its persisted Wear quiet deadline. */
    fun onSnoozeCleared(kind: Int) {
        current(kind)?.takeIf { it.snoozed }?.let {
            val now = nextActionTimeMillis(kind)
            // A zero-duration action is a valid, ordered cancellation tombstone.
            record(WearAlertAcknowledgement(kind, false, now, now))
        }
    }

    @JvmStatic
    fun isSuppressed(kind: Int): Boolean = current(kind)?.let {
        !it.isCancellation && it.untilMs > System.currentTimeMillis()
    } ?: false

    @JvmStatic
    fun shouldCloseAlarm(kind: Int, presentedAtMs: Long): Boolean = current(kind)?.let {
        !it.isCancellation && (it.untilMs > System.currentTimeMillis() ||
            (presentedAtMs > 0 && it.actedAtMs >= presentedAtMs))
    } ?: false

    /**
     * If a peer dismissed [kind] before this device entered the active episode,
     * returns the active suppression deadline once and consumes the pending adoption
     * so only the matching live episode is marked dismissed.
     */
    @JvmStatic
    fun consumeRemoteDismissAdoption(kind: Int): Long? = synchronized(lock) {
        val store = prefs ?: return@synchronized null
        if (!store.getBoolean("adopt_pending_$kind", false)) return@synchronized null
        val action = current(kind)
        val now = System.currentTimeMillis()
        store.edit().putBoolean("adopt_pending_$kind", false).apply()
        if (action == null || action.snoozed || action.isCancellation || action.untilMs <= now) {
            null
        } else {
            action.untilMs
        }
    }

    fun onMessage(data: ByteArray?) {
        val action = WearAlertAcknowledgement.decode(data, System.currentTimeMillis()) ?: return
        Handler(Looper.getMainLooper()).post {
            // Expired messages must not dismiss a fresh episode. Keep the timestamp as a
            // tombstone so an older, reordered message cannot replace this action either.
            val (accepted, previous, activeRemote) = synchronized(lock) {
                val prev = current(action.kind)
                if (!action.supersedes(prev)) {
                    Triple(false, prev, false)
                } else {
                    val active = !action.isCancellation && action.untilMs > System.currentTimeMillis()
                    val type = AlertType.fromId(action.kind)
                    val adoptPending = active && !action.snoozed && type != null &&
                        !tk.glucodata.alerts.AlertStateTracker.isEpisodeActive(type)
                    save(action, adoptPending = adoptPending)
                    Triple(true, prev, active)
                }
            }
            if (accepted) {
                if (activeRemote) AlertActions.applyRemote(action)
                else AlertActions.applyExpiredRemote(action, previous)
            }
        }
    }

    /** Discovery sends a snapshot, so an acknowledgement made while disconnected is not lost. */
    internal fun snapshot(): List<WearAlertAcknowledgement> =
        AlertType.settingsEntries.mapNotNull { current(it.id) }

    fun pushTo(nodeId: String) {
        snapshot().forEach { MessageSender.sendAlertAcknowledgement(nodeId, it.encode()) }
    }
}
