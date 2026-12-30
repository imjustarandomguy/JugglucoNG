package tk.glucodata

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

class DexcomSensorErrorRecorderTests {
    private val minute = 60_000L
    private val hour = 60L * minute
    private val now = 1_797_000_000_000L

    @Test
    fun recordsDeduplicatesWithinBurstAndPrunesPast48Hours() {
        val prefs = InMemoryPrefs()
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 50 * hour)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 10 * hour)
        // Within 90s dedup window -> ignored
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 10 * hour + 30_000L)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now - 2 * hour)
        DexcomSensorErrorRecorder.recordError(prefs, "96375767453", now)

        assertEquals(3, DexcomSensorErrorRecorder.countSince(prefs, "96375767453", now - 24 * hour))
        assertEquals(2, DexcomSensorErrorRecorder.countSince(prefs, "96375767453", now - 3 * hour))
        assertEquals(0, DexcomSensorErrorRecorder.countSince(prefs, "OTHER", now - 24 * hour))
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
