package tk.glucodata

import android.content.SharedPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightscoutSensorStartCacheTests {
    private val v3Url = "https://example.test/api/v3/treatments"
    private val v1Url = "https://example.test/api/v1/treatments"
    private val payloadA = """{"eventType":"Sensor Start","identifier":"sensorstart-1885796375767453","date":1796651586000}""".toByteArray()
    private val payloadB = """{"eventType":"Sensor Start","identifier":"sensorstart-MXXMH0115R3P2984","date":1795311187000}""".toByteArray()

    @Test
    fun acceptedPayloadSkipsReuploadForSameUrlAndPayloadOnly() {
        val prefs = InMemoryPrefs()
        assertFalse(NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadA))

        NightscoutSensorStartCache.recordAccepted(prefs, v3Url, payloadA, nowMillis = 1_000L)

        assertTrue(NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadA))
        assertFalse("different sensor must still upload", NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadB))
        assertFalse("switching v3 to v1 URL must re-upload", NightscoutSensorStartCache.isAccepted(prefs, v1Url, payloadA))
    }

    @Test
    fun clearAllowsResendAfterUploaderResetAndIgnoresStaleInFlightRecord() {
        val prefs = InMemoryPrefs()
        val generationBeforeClear = NightscoutSensorStartCache.currentGeneration()
        NightscoutSensorStartCache.recordAccepted(prefs, v3Url, payloadA, nowMillis = 1_000L, expectedGeneration = generationBeforeClear)
        assertTrue(NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadA))

        NightscoutSensorStartCache.clear(prefs)
        assertFalse(NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadA))

        // Simulated in-flight HTTP 200 completing after reset must not repopulate the cache.
        NightscoutSensorStartCache.recordAccepted(prefs, v3Url, payloadA, nowMillis = 2_000L, expectedGeneration = generationBeforeClear)
        assertFalse(NightscoutSensorStartCache.isAccepted(prefs, v3Url, payloadA))
    }

    @Test
    fun cacheEvictsOldestEntriesBeyondLimit() {
        val prefs = InMemoryPrefs()
        val total = NightscoutSensorStartCache.MAX_ENTRIES + 8
        for (i in 0 until total) {
            NightscoutSensorStartCache.recordAccepted(
                prefs,
                v3Url,
                "sensor-$i".toByteArray(),
                nowMillis = 1_000L + i,
            )
        }
        assertFalse("oldest entry should be evicted", NightscoutSensorStartCache.isAccepted(prefs, v3Url, "sensor-0".toByteArray()))
        assertTrue("newest entry should remain", NightscoutSensorStartCache.isAccepted(prefs, v3Url, "sensor-${total - 1}".toByteArray()))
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
