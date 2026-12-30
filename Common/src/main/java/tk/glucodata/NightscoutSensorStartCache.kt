package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Remembers which "Sensor Start" treatment payloads Nightscout has already accepted (HTTP 200/201)
 * for a given endpoint URL.
 *
 * The native uploader iterates sensors started in the last 30 days on every device-status interval,
 * relying on Nightscout to deduplicate. Without a local accepted-payload cache, JugglucoNG re-POSTs
 * the exact same Sensor Start treatment every 15 minutes for weeks, causing unnecessary mobile
 * network wakeups and repeated Nightscout APIv3 identifier-mismatch log spam.
 *
 * Fingerprinting both [httpurl] and [postdata] ensures any URL/API change, sensor start-time
 * update, label change, or new sensor uploads automatically, while failed attempts are never
 * cached and continue to retry.
 */
internal object NightscoutSensorStartCache {
    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val PREF_KEY = "nightscout_sensor_start_accepted"
    internal const val MAX_ENTRIES = 32
    private val lock = Any()
    private val clearGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    @JvmStatic
    fun currentGeneration(): Long = clearGeneration.get()

    @JvmStatic
    fun isAccepted(context: Context?, httpurl: String?, postdata: ByteArray?): Boolean {
        if (context == null || httpurl.isNullOrBlank() || postdata == null || postdata.isEmpty()) return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return isAccepted(prefs, httpurl, postdata)
    }

    internal fun isAccepted(prefs: SharedPreferences, httpurl: String, postdata: ByteArray): Boolean {
        val fp = fingerprint(httpurl, postdata)
        synchronized(lock) {
            return parseEntries(prefs.getString(PREF_KEY, null)).containsKey(fp)
        }
    }

    @JvmStatic
    fun recordAccepted(context: Context?, httpurl: String?, postdata: ByteArray?, expectedGeneration: Long = clearGeneration.get()) {
        if (context == null || httpurl.isNullOrBlank() || postdata == null || postdata.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        recordAccepted(prefs, httpurl, postdata, System.currentTimeMillis(), expectedGeneration)
    }

    internal fun recordAccepted(
        prefs: SharedPreferences,
        httpurl: String,
        postdata: ByteArray,
        nowMillis: Long,
        expectedGeneration: Long = clearGeneration.get(),
    ) {
        val fp = fingerprint(httpurl, postdata)
        synchronized(lock) {
            if (clearGeneration.get() != expectedGeneration) return
            val entries = parseEntries(prefs.getString(PREF_KEY, null))
            entries[fp] = nowMillis
            val trimmed = if (entries.size > MAX_ENTRIES) {
                entries.entries
                    .sortedByDescending { it.value }
                    .take(MAX_ENTRIES)
                    .associate { it.key to it.value }
            } else {
                entries
            }
            prefs.edit().putString(PREF_KEY, encodeEntries(trimmed)).apply()
        }
    }

    @JvmStatic
    fun clear(context: Context?) {
        if (context == null) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        clear(prefs)
    }

    internal fun clear(prefs: SharedPreferences) {
        synchronized(lock) {
            clearGeneration.incrementAndGet()
            prefs.edit().remove(PREF_KEY).apply()
        }
    }

    internal fun fingerprint(httpurl: String, postdata: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(httpurl.trim().toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(postdata)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun parseEntries(raw: String?): LinkedHashMap<String, Long> {
        val result = LinkedHashMap<String, Long>()
        if (raw.isNullOrBlank()) return result
        raw.lineSequence().forEach { line ->
            val sep = line.indexOf('=')
            if (sep <= 0 || sep >= line.lastIndex) return@forEach
            val key = line.substring(0, sep)
            val ts = line.substring(sep + 1).toLongOrNull() ?: return@forEach
            result[key] = ts
        }
        return result
    }

    private fun encodeEntries(entries: Map<String, Long>): String =
        entries.entries.joinToString("\n") { "${it.key}=${it.value}" }
}
