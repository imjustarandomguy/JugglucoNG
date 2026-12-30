package tk.glucodata

import android.content.Context
import android.content.SharedPreferences

/**
 * Lightweight per-sensor ring buffer of Dexcom G7 sensor-side error frames
 * (e.g. Brief Sensor Issue / excess noise / temporary sensor issue outside warm-up).
 *
 * Stored in a dedicated SharedPreferences file with automatic cross-sensor pruning so
 * `tk.glucodata_preferences` never accumulates stale per-sensor keys.
 */
object DexcomSensorErrorRecorder {
    private const val PREFS_NAME = "dexcom_sensor_health"
    private const val KEY_PREFIX = "dexcom_sensor_errors_"
    internal const val RETENTION_MS = 48L * 60L * 60L * 1000L
    internal const val MAX_EVENTS_PER_SENSOR = 128
    private const val DEDUP_WINDOW_MS = 90_000L
    private const val DEXCOM_GLUCOSE_OPCODE = 0x4E
    private const val MIN_PACKET_LEN = 19
    private const val STATE_BYTE_INDEX = 14
    private const val INFO_BYTE_INDEX = 18
    private const val DISPLAY_ONLY_MASK = 0x10
    private val lock = Any()

    /**
     * Classifies a raw Dexcom G7 `0x4E` glucose response packet from its algorithm state byte
     * (byte 14, matching `Common/src/main/cpp/dexcom/java.cpp:113-130`).
     *
     * Returns `true` ONLY for genuine sensor-side error states (excess noise `0x03`, sensor
     * failure / temporary sensor issue states `0x08..0x0D`, `0x0F..0xFF`). Explicitly returns
     * `false` for usable measurement states (`0x06`, `0x07`, `0x0E` — including BLE-delayed
     * `>= maxbluetoothage` packets and valid extreme LOW/HIGH readings), unknown (`0x00`),
     * stopped/expired (`0x01`), warm-up (`0x02`), calibration requests (`0x04`/`0x05`), and
     * display-only fingerstick repeats (`info & 0x10`).
     */
    @JvmStatic
    fun isSensorErrorPacket(packet: ByteArray?): Boolean {
        if (packet == null || packet.size < MIN_PACKET_LEN) return false
        if ((packet[0].toInt() and 0xFF) != DEXCOM_GLUCOSE_OPCODE) return false
        if ((packet[INFO_BYTE_INDEX].toInt() and DISPLAY_ONLY_MASK) != 0) return false
        val state = packet[STATE_BYTE_INDEX].toInt() and 0xFF
        return when (state) {
            0x00, // unknown / omitted
            0x01, // stopped / expired
            0x02, // warm-up
            0x04, // calibration request
            0x05, // calibration request
            0x06, // OK
            0x07, // needs calibration (still usable measurement)
            0x0E, // outlier calibration request (still usable measurement)
            -> false
            else -> true
        }
    }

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
            val editor = prefs.edit()
            // Prune expired keys from previously worn sensors so storage stays bounded.
            for ((existingKey, value) in prefs.all) {
                if (!existingKey.startsWith(KEY_PREFIX) || existingKey == key) continue
                val kept = parseTimestamps(value as? String).filter { it >= cutoff }
                if (kept.isEmpty()) {
                    editor.remove(existingKey)
                }
            }
            val existing = parseTimestamps(prefs.getString(key, null))
                .filter { it >= cutoff && it <= timestampMillis + 60_000L }
                .toMutableList()
            val last = existing.lastOrNull()
            if (last != null && kotlin.math.abs(timestampMillis - last) < DEDUP_WINDOW_MS) {
                editor.apply()
                return
            }
            existing += timestampMillis
            val trimmed = if (existing.size > MAX_EVENTS_PER_SENSOR) {
                existing.takeLast(MAX_EVENTS_PER_SENSOR)
            } else {
                existing
            }
            editor.putString(key, trimmed.joinToString(",")).apply()
        }
    }

    @JvmStatic
    fun countBetween(context: Context?, serial: String?, startMillis: Long, endMillis: Long): Int {
        val cleanSerial = serial?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        val prefs = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) ?: return 0
        return countBetween(prefs, cleanSerial, startMillis, endMillis)
    }

    internal fun countBetween(
        prefs: SharedPreferences,
        serial: String,
        startMillis: Long,
        endMillis: Long,
    ): Int {
        if (serial.isBlank() || endMillis < startMillis) return 0
        val key = keyFor(serial)
        synchronized(lock) {
            return parseTimestamps(prefs.getString(key, null)).count { it in startMillis..endMillis }
        }
    }

    @JvmStatic
    fun countSince(context: Context?, serial: String?, sinceMillis: Long): Int =
        countBetween(context, serial, sinceMillis, Long.MAX_VALUE)

    internal fun countSince(prefs: SharedPreferences, serial: String, sinceMillis: Long): Int =
        countBetween(prefs, serial, sinceMillis, Long.MAX_VALUE)

    private fun keyFor(serial: String): String = KEY_PREFIX + serial.trim()

    private fun parseTimestamps(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.sorted()
    }
}
