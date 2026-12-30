package tk.glucodata

import android.util.Log
import java.util.TreeMap
import tk.glucodata.ui.util.GlucoseFormatter

object NotificationHistorySource {
    private const val TAG = "NotifyHistory"

    @JvmStatic
    fun resolveSensorSerial(preferredSerial: String? = null): String? {
        val preferred = SensorIdentity.resolveAppSensorId(preferredSerial) ?: preferredSerial
        if (!preferred.isNullOrBlank()) {
            return preferred
        }
        SensorIdentity.resolveMainSensor()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return Natives.activeSensors()
            ?.mapNotNull { SensorIdentity.resolveAppSensorId(it) ?: it }
            ?.firstOrNull { !it.isNullOrBlank() }
    }

    @JvmStatic
    fun getDisplayHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, isMmol, sensorSerial)
    }

    @JvmStatic
    fun getRawHistory(startTimeMs: Long, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, false, sensorSerial)
    }

    private fun loadHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {
        val roomHistory = loadRoomHistory(startTimeMs, isMmol, sensorSerial)?.takeIf { it.isNotEmpty() }
        if (roomHistory != null) {
            // On the phone Room is authoritative. On the companion it only ever
            // holds what arrived live while the app was running, so returning it
            // hid the WearSync2 backfill sitting in native storage — the watch
            // showed a few hours of a full day. Merge instead of shadowing.
            if (!Applic.isWearable) return roomHistory
            val nativeHistory = loadNativeHistory(startTimeMs, isMmol, sensorSerial)
            if (nativeHistory.isEmpty()) return roomHistory
            // Key by minute: the two sources timestamp the same reading
            // differently (native is minute-aligned, Room keeps the arrival
            // millisecond), which listed one reading two or three times.
            val merged = TreeMap<Long, GlucosePoint>()
            fun minuteOf(timestamp: Long) = timestamp / 60_000L
            nativeHistory.forEach { merged[minuteOf(it.timestamp)] = it }
            roomHistory.forEach { point ->
                val key = minuteOf(point.timestamp)
                val existing = merged[key]
                if (existing == null || shouldReplace(existing, point)) merged[key] = point
            }
            return merged.values.sortedBy { it.timestamp }
        }
        return loadNativeHistory(startTimeMs, isMmol, sensorSerial)
    }

    private fun loadNativeHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {

        val startSec = startTimeMs / 1000L
        val resolvedSerial = resolveSensorSerial(sensorSerial)
        if (resolvedSerial.isNullOrBlank()) {
            return emptyList()
        }
        if (!SensorIdentity.shouldUseNativeHistorySync(resolvedSerial)) {
            return emptyList()
        }
        // Keep the preferred record authoritative when it has data. A migrated
        // managed id can instead point at an empty shell while its registered
        // legacy alias still holds the readings. Do not invent suffix aliases
        // or combine competing records with different algorithm revisions.
        val names = sequence {
            yield(resolvedSerial)
            yieldAll(SensorIdentity.resolveNativeHistorySensorNames(resolvedSerial).filter { it != resolvedSerial })
        }
        for (name in names) {
            val history = try {
                Natives.getGlucoseHistoryForSensor(name, startSec)
            } catch (t: Throwable) {
                Log.w(TAG, "loadHistory($name, $startSec) failed", t)
                null
            } ?: continue
            val points = nativePoints(history, isMmol, resolvedSerial, Applic.isWearable)
            if (points.isNotEmpty()) return points
        }
        return emptyList()
    }

    /**
     * Native `[time_sec, auto_mgdl*10, raw_mgdl*10, ...]` triples as display points.
     *
     * Converted exactly like the phone's Room rows ([GlucoseFormatter.displayFromMgDl]),
     * so a companion device shows the phone's number: 100 mg/dL is 5.6, where
     * dividing by 18.0182 would give 5.5.
     */
    internal fun pointsFromNativeHistory(
        history: LongArray,
        isMmol: Boolean,
        wearSealedSerial: String? = null
    ): List<GlucosePoint> = nativePoints(
        history = history,
        isMmol = isMmol,
        sensorId = wearSealedSerial ?: "",
        wear = wearSealedSerial != null
    )

    internal fun nativePoints(
        history: LongArray, isMmol: Boolean, sensorId: String, wear: Boolean,
    ): List<GlucosePoint> {
        val orderedPoints = TreeMap<Long, GlucosePoint>()
        for (i in history.indices step 3) {
            if (i + 2 >= history.size) break

            val timestamp = history[i] * 1000L
            val valueMgdl = history[i + 1] / 10f
            val rawValueMgdl = history[i + 2] / 10f
            if (valueMgdl <= 0f && rawValueMgdl <= 0f) continue

            val value = GlucoseFormatter.displayFromMgDl(valueMgdl, isMmol)
            val rawValue = GlucoseFormatter.displayFromMgDl(rawValueMgdl, isMmol)

            val candidate = GlucosePoint(timestamp, value, rawValue)
            // The JNI array is per sensor. Keep that identity when the chart
            // appends a live sample, or the filter sees a false sensor change.
            candidate.sensorSerial = sensorId
            if (wear) {
                WearSealedDisplayStore.lookup(sensorId, timestamp)?.let { sealed ->
                    candidate.sealedDisplayValue = GlucoseFormatter.displayFromMgDl(sealed.displayMgdl, isMmol)
                    candidate.sealedDisplayViewMode = sealed.viewMode
                }
            }
            val existing = orderedPoints[timestamp]
            if (existing == null || shouldReplace(existing, candidate)) {
                orderedPoints[timestamp] = candidate
            }
        }
        return ArrayList(orderedPoints.values)
    }

    private fun loadRoomHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint>? {
        val resolvedSerial = resolveSensorSerial(sensorSerial) ?: return null
        return HistoryRepositoryAccess.getHistoryForSensor(resolvedSerial, startTimeMs, isMmol)
    }

    private fun shouldReplace(existing: GlucosePoint, candidate: GlucosePoint): Boolean {
        val existingScore = score(existing)
        val candidateScore = score(candidate)
        if (candidateScore != existingScore) {
            return candidateScore > existingScore
        }
        return candidate.value >= existing.value
    }

    private fun score(point: GlucosePoint): Int {
        var score = 0
        if (point.value > 0f) score += 1
        if (point.rawValue > 0f) score += 2
        return score
    }
}
