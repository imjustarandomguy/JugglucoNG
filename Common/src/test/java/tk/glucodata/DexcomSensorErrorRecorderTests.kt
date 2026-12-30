package tk.glucodata

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexcomSensorErrorRecorderTests {
    private val minute = 60_000L
    private val hour = 60L * minute
    private val now = 1_797_000_000_000L

    private fun packet(state: Int, info: Int = 0, opcode: Int = 0x4E): ByteArray = ByteArray(19).apply {
        this[0] = opcode.toByte()
        this[14] = state.toByte()
        this[18] = info.toByte()
    }

    @Test
    fun packetClassifierDistinguishesRealSensorErrorsFromBleDelaysWarmupExpiryAndDisplayOnly() {
        // Real sensor-side error states
        assertTrue("0x03 excess noise / Brief Sensor Issue", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x03)))
        assertTrue("0x09 sensor failed", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x09)))
        assertTrue("0x10 temporary sensor issue", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x10)))
        assertTrue("0x12 sensor error", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x12)))

        // Non-error states must NEVER be counted as sensor errors
        assertFalse("0x00 unknown", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x00)))
        assertFalse("0x01 stopped/expired", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x01)))
        assertFalse("0x02 warmup", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x02)))
        assertFalse("0x04 cal request", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x04)))
        assertFalse("0x05 cal request", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x05)))
        assertFalse("0x06 OK (even if BLE-delayed or LOW/HIGH)", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x06)))
        assertFalse("0x07 needs cal", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x07)))
        assertFalse("0x0E outlier cal", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x0E)))
        assertFalse("display-only repeat", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x03, info = 0x10)))
        assertFalse("short packet", DexcomSensorErrorRecorder.isSensorErrorPacket(ByteArray(10)))
        assertFalse("wrong opcode", DexcomSensorErrorRecorder.isSensorErrorPacket(packet(0x03, opcode = 0x59)))
    }

    @Test
    fun recordsDeduplicatesPrunesExpiredSensorsAndSupportsBoundedWindows() {
        val prefs = InMemoryPrefs()
        // Old sensor that expired > 48h ago should be pruned when a new sensor logs.
        DexcomSensorErrorRecorder.recordError(prefs, "OLD_SENSOR", now - 60 * hour)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 50 * hour)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 10 * hour)
        // Within 90s dedup window -> ignored
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 10 * hour + 30_000L)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 2 * hour)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now)

        assertEquals(3, DexcomSensorErrorRecorder.countSince(prefs, "96375767453", now - 24 * hour))
        assertEquals(1, DexcomSensorErrorRecorder.countBetween(prefs, "96375767453", now - 12 * hour, now - 4 * hour))
        assertEquals(0, DexcomSensorErrorRecorder.countSince(prefs, "OLD_SENSOR", 0L))
        assertFalse("expired sensor key pruned", prefs.contains("dexcom_sensor_errors_OLD_SENSOR"))
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { map.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
    }
}
