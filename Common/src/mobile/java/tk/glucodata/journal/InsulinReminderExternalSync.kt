package tk.glucodata.journal

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NightPost
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.journal.JournalTreatmentUploader
import tk.glucodata.data.journal.NightscoutJournalFollowerImporter
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry
import tk.glucodata.drivers.nightscout.NightscoutFollowerV3

/**
 * Performs a fast, genuinely cancellable Nightscout treatment fetch immediately before a basal
 * insulin reminder fires so doses entered from another client (e.g. desktop widget or another
 * device) are imported into Room before the reminder decides whether to notify.
 *
 * Designed to stay strictly within [BroadcastReceiver.goAsync]'s 10-second lifetime:
 * - Uses short socket timeouts (1.5s connect / 1.5s read) including V3 token exchange.
 * - Runs on a detached daemon thread wrapped in [suspendCancellableCoroutine] that actively
 *   disconnects the in-flight [HttpURLConnection] on timeout/cancellation.
 * - Respects [Natives.getuseuploader], Wi-Fi-only upload preference, Follow-only mode, and
 *   [JournalTreatmentUploader.passLock] so it never races an active own upload.
 */
internal object InsulinReminderExternalSync {
    private const val LOG_ID = "InsulinReminderSync"
    private const val PREFS_NAME = "tk.glucodata_preferences"
    private const val PREF_WIFI_ONLY = "nightscout_upload_wifi_only"
    private const val CONNECT_TIMEOUT_MS = 1_500
    private const val READ_TIMEOUT_MS = 1_500
    private const val FETCH_COUNT = 20

    private val syncExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "InsulinReminderSync").apply { isDaemon = true }
    }

    private data class Target(
        val normalizedBaseUrl: String,
        val secret: String,
        val useV3: Boolean,
        val isFollowerMode: Boolean,
    )

    suspend fun syncBeforeReminder(context: Context): Boolean {
        val target = resolveTarget(context) ?: return false
        if (!JournalTreatmentUploader.passLock.tryLock()) {
            Log.i(LOG_ID, "pre-fire sync skipped: Nightscout treatment pass already running")
            return false
        }
        try {
            return runCancellableSync(target)
        } finally {
            JournalTreatmentUploader.passLock.unlock()
        }
    }

    private fun resolveTarget(context: Context): Target? {
        val uploaderActive = runCatching { Natives.getuseuploader() }.getOrDefault(false)
        val receiveEnabled = runCatching { JournalTreatmentUploader.getReceiveTreatments() }.getOrDefault(false)
        if (uploaderActive && receiveEnabled) {
            if (!wifiGateAllows(context)) {
                Log.i(LOG_ID, "pre-fire sync skipped: Wi-Fi-only upload enabled on non-Wi-Fi network")
                return null
            }
            val baseUrl = runCatching { Natives.getnightuploadurl() }.getOrNull()?.trim().orEmpty()
            val normalized = NightscoutFollowerRegistry.normalizeUrl(baseUrl)
            if (normalized.isNotBlank()) {
                return Target(
                    normalizedBaseUrl = normalized,
                    secret = runCatching { Natives.getnightuploadsecret() }.getOrNull().orEmpty(),
                    useV3 = runCatching { Natives.getnightscoutV3() }.getOrDefault(false),
                    isFollowerMode = false,
                )
            }
        }
        val follower = runCatching { NightscoutFollowerRegistry.loadConfig(context) }.getOrNull()
        if (follower != null && follower.isUsable) {
            val normalized = NightscoutFollowerRegistry.normalizeUrl(follower.url)
            if (normalized.isNotBlank()) {
                return Target(
                    normalizedBaseUrl = normalized,
                    secret = follower.secret,
                    useV3 = follower.useV3,
                    isFollowerMode = true,
                )
            }
        }
        return null
    }

    private fun wifiGateAllows(context: Context): Boolean {
        val wifiOnly = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_WIFI_ONLY, false)
        if (!wifiOnly) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private suspend fun runCancellableSync(target: Target): Boolean =
        suspendCancellableCoroutine { cont ->
            val activeConnection = AtomicReference<HttpURLConnection?>(null)
            val future = syncExecutor.submit {
                val imported = try {
                    val body = fetchRecentTreatments(target, activeConnection)
                    if (body.isNullOrBlank() || body == "[]") {
                        0
                    } else {
                        val sensorId = NightscoutFollowerRegistry.deriveSensorId(target.normalizedBaseUrl)
                        NightscoutJournalFollowerImporter.importTreatments(sensorId, body).also { count ->
                            if (count > 0) {
                                UiRefreshBus.requestDataRefresh()
                                Log.i(LOG_ID, "pre-fire sync imported $count Nightscout treatment(s)")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.i(LOG_ID, "pre-fire treatment fetch skipped/failed: ${t.message}")
                    0
                }
                if (cont.isActive) {
                    cont.resume(imported > 0)
                }
            }
            cont.invokeOnCancellation {
                activeConnection.getAndSet(null)?.disconnect()
                future.cancel(true)
            }
        }

    private fun fetchRecentTreatments(
        target: Target,
        activeConnection: AtomicReference<HttpURLConnection?>,
    ): String? {
        val endpoint = JournalTreatmentUploader.treatmentFetchUrl(
            target.normalizedBaseUrl,
            target.useV3,
            FETCH_COUNT,
        )
        val v3Auth = if (target.useV3) {
            if (target.isFollowerMode) {
                NightscoutFollowerV3.authorizationHeader(
                    target.normalizedBaseUrl,
                    target.secret,
                    System.currentTimeMillis(),
                ).orEmpty()
            } else {
                NightPost.getV3AuthorizationHeader(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS).orEmpty()
            }
        } else {
            ""
        }
        // In v3 mode, never fall through to v1 api-secret auth if token exchange failed.
        if (target.useV3 && v3Auth.isEmpty()) return null

        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "JugglucoNG InsulinReminder pre-fire sync")
            if (v3Auth.isNotEmpty()) {
                setRequestProperty("Authorization", v3Auth)
            } else {
                NightscoutFollowerRegistry.applyAuth(this, target.secret)
            }
        }
        activeConnection.set(connection)
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED && v3Auth.isNotEmpty() && !target.isFollowerMode) {
                NightPost.dropRejectedV3AuthorizationHeader(v3Auth)
                return null
            }
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return "[]"
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            return JournalTreatmentUploader.treatmentsArrayBody(body, target.useV3)
        } finally {
            activeConnection.compareAndSet(connection, null)
            connection.disconnect()
        }
    }
}
