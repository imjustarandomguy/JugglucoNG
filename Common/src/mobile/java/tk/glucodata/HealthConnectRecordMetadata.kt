package tk.glucodata

import androidx.health.connect.client.records.metadata.Metadata
import tk.glucodata.drivers.ManagedSensorUiFamily

/**
 * Idempotent replay. Libre 3 and Ottai have one client record per native minute slot. The other
 * sensors have one per reading, named by its time: a corrected start or a Dexcom slot repair
 * gives a reading another slot.
 */
object HealthConnectRecordMetadata {
    private const val BY_TIME = "ng:"

    /** Pairing removal keeps native history, so it must also keep that history's client IDs. */
    internal fun prefixForSensor(sensorPtr: Long, sensorName: String, startSeconds: Long): String =
        when (Natives.getSensorManagedFamilyFromSensorptr(sensorPtr)) {
            ManagedSensorUiFamily.LIBRE3.nativeCode -> "libre3:$sensorName:$startSeconds:"
            ManagedSensorUiFamily.OTTAI.nativeCode -> "ottai:$sensorName:"
            else -> "$BY_TIME$sensorName:"
        }

    // Replayed slots must supersede the prior version even after a clock rollback or restart.
    @Synchronized
    internal fun exportVersion(prefix: String?): Long {
        val now = System.currentTimeMillis()
        if (prefix?.startsWith("ottai:") != true) return now
        val prefs = checkNotNull(Applic.app).getSharedPreferences("health_export", android.content.Context.MODE_PRIVATE)
        val version = maxOf(now, prefs.getLong("ottai_version", 0L) + 1L)
        check(prefs.edit().putLong("ottai_version", version).commit())
        return version
    }

    @JvmStatic
    fun forReading(base: Metadata, prefix: String?, startSeconds: Long, timeSeconds: Long, version: Long): Metadata {
        if (prefix == null) return base
        val record = if (prefix.startsWith(BY_TIME)) timeSeconds else (timeSeconds - startSeconds) / 60L
        return forSlot(base, prefix, record, version)
    }

    @JvmStatic
    fun forSlot(base: Metadata, prefix: String, slot: Long, version: Long): Metadata {
        return Metadata.unknownRecordingMethod(
            device = base.device,
            clientRecordId = prefix + slot,
            clientRecordVersion = version,
        )
    }
}
