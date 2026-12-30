package tk.glucodata.journal

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.Log
import tk.glucodata.Natives
import tk.glucodata.NightPost
import tk.glucodata.UiRefreshBus
import tk.glucodata.data.journal.JournalTreatmentUploader
import tk.glucodata.data.journal.NightscoutJournalFollowerImporter
import tk.glucodata.drivers.nightscout.NightscoutFollowerRegistry

/**
 * Performs a fast, bounded Nightscout treatment fetch immediately before a basal insulin
 * reminder fires so doses entered from another client (e.g. a desktop widget or another device)
 * are imported into Room before the reminder decides whether to notify.
 */
internal object InsulinReminderExternalSync {
    private const val LOG_ID = "InsulinReminderSync"
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 3_000
    private const val FETCH_COUNT = 20

    suspend fun syncBeforeReminder(context: Context): Boolean = withContext(Dispatchers.IO) {
        val receiveEnabled = runCatching { JournalTreatmentUploader.getReceiveTreatments() }.getOrDefault(false)
        if (!receiveEnabled) return@withContext false
        val baseUrl = runCatching { Natives.getnightuploadurl() }.getOrNull()?.trim().orEmpty()
        if (baseUrl.isBlank()) return@withContext false
        val secret = runCatching { Natives.getnightuploadsecret() }.getOrNull().orEmpty()
        val useV3 = runCatching { Natives.getnightscoutV3() }.getOrDefault(false)
        val normalized = NightscoutFollowerRegistry.normalizeUrl(baseUrl)
        if (normalized.isBlank()) return@withContext false

        val body = runCatching { fetchRecentTreatments(normalized, secret, useV3) }
            .onFailure { Log.i(LOG_ID, "pre-fire treatment fetch skipped/failed: ${it.message}") }
            .getOrNull()
            ?: return@withContext false
        if (body.isBlank() || body == "[]") return@withContext false

        val sensorId = NightscoutFollowerRegistry.deriveSensorId(normalized)
        val imported = runCatching {
            NightscoutJournalFollowerImporter.importTreatments(sensorId, body)
        }.onFailure {
            Log.e(LOG_ID, "pre-fire treatment import failed: ${Log.stackline(it)}")
        }.getOrDefault(0)

        if (imported > 0) {
            UiRefreshBus.requestDataRefresh()
            Log.i(LOG_ID, "pre-fire sync imported $imported Nightscout treatment(s)")
        }
        imported > 0
    }

    private fun fetchRecentTreatments(
        normalizedBaseUrl: String,
        secret: String,
        useV3: Boolean,
        retryRejectedToken: Boolean = true,
    ): String {
        val endpoint = JournalTreatmentUploader.treatmentFetchUrl(normalizedBaseUrl, useV3, FETCH_COUNT)
        val v3Auth = if (useV3) NightPost.getV3AuthorizationHeader() else ""
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "JugglucoNG InsulinReminder pre-fire sync")
            if (v3Auth.isNotEmpty()) {
                setRequestProperty("Authorization", v3Auth)
            } else {
                NightscoutFollowerRegistry.applyAuth(this, secret)
            }
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED && retryRejectedToken && v3Auth.isNotEmpty()) {
                NightPost.dropRejectedV3AuthorizationHeader(v3Auth)
                connection.disconnect()
                return fetchRecentTreatments(normalizedBaseUrl, secret, useV3, retryRejectedToken = false)
            }
            val body = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()
                ?.use { it.readText() }
                .orEmpty()
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return "[]"
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            return JournalTreatmentUploader.treatmentsArrayBody(body, useV3)
        } finally {
            connection.disconnect()
        }
    }
}
