package tk.glucodata

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight per-sensor ring buffer of Dexcom G7 sensor-side invalid reading events
 * (e.g. Brief Sensor Issue outside warm-up).
 *
 * Stored in SharedPreferences so the Sensor Health scorecard can distinguish true
 * sensor-side errors from ordinary BLE out-of-range gaps across app restarts without
 * altering the Room database schema.
 */
object DexcomSensorErrorRecorder {
    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val KEY_PREFIX = "dexcom_sensor_errors_"
    internal const val RETENTION_MS = 48L * 60L * 60L * 1000L
    internal const val MAX_EVENTS_PER_SENSOR = 128
    private const val DEDUP_WINDOW_MS = 90_000L
    private val lock = Any()

    @JvmStatic
    fun recordError(context: Context?, serial: String?, timestampMillis: Long = System.currentTimeMillis()) {
        val cleanSerial = serial?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return
        recordError(prefs, cleanSerial, timestampMillis)
    }

    internal fun recordError(prefs: SharedPreferences, serial: String, timestampMillis: Long) {
        if (serial.isBlank() || timestampMillis <= 0L) return
        val key = keyFor(serial)
        val cutoff = timestampMillis - RETENTION_MS
        synchronized(lock) {
            val existing = parseTimestamps(prefs.getString(key, null))
                .filter { it >= cutoff && it <= timestampMillis + 60_000L }
                .toMutableList()
            val last = existing.lastOrNull()
            if (last != null && kotlin.math.abs(timestampMillis - last) < DEDUP_WINDOW_MS) {
                return
            }
            existing += timestampMillis
            val trimmed = if (existing.size > MAX_EVENTS_PER_SENSOR) {
                existing.takeLast(MAX_EVENTS_PER_SENSOR)
            } else {
                existing
            }
            prefs.edit().putString(key, trimmed.joinToString(",")).apply()
        }
    }

    @JvmStatic
    fun countSince(context: Context?, serial: String?, sinceMillis: Long): Int {
        val cleanSerial = serial?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return 0
        return countSince(prefs, cleanSerial, sinceMillis)
    }

    internal fun countSince(prefs: SharedPreferences, serial: String, sinceMillis: Long): Int {
        if (serial.isBlank()) return 0
        val key = keyFor(serial)
        synchronized(lock) {
            return parseTimestamps(prefs.getString(key, null)).count { it >= sinceMillis }
        }
    }

    private fun keyFor(serial: String): String = KEY_PREFIX + serial.trim()

    private fun parseTimestamps(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.sorted()
    }
}
