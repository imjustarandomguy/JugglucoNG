package tk.glucodata.ui.util

import android.content.Context
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.SensorBluetooth
import tk.glucodata.SuperGattCallback
import tk.glucodata.ui.DEXCOM_DEFAULT_WARMUP_MINUTES
import tk.glucodata.ui.dexcomAwaitsFirstReading
import tk.glucodata.ui.dexcomWarmupRemainingMinutes
import tk.glucodata.ui.libre3WarmupMinutes

fun getLegacyWarmupStatus(
    context: Context,
    sensorKind: Int,
    startMs: Long,
    nativeStatus: String,
    warmupMinutes: Int = 60,
    dexcomWarmupMinutes: Int = DEXCOM_DEFAULT_WARMUP_MINUTES,
    gatt: SuperGattCallback? = null,
): String? {
    val nowMs = System.currentTimeMillis()
    libre3WarmupMinutes(sensorKind, startMs, nowMs, warmupMinutes, nativeStatus)?.let {
        return context.getString(R.string.status_ready_in_minutes, it)
    }
    // While it lasts, the warm-up frame's native status is contact too, also for a
    // sensor this process holds no callback for.
    val awaitsFirstReading = dexcomAwaitsFirstReading(
        sensorKind,
        startMs,
        nowMs,
        dexcomWarmupMinutes,
        nativeStatus,
        heardFromSensor = nativeStatus.isNotBlank() || SensorBluetooth.heardFromSensor(gatt),
        lastReadingMs = SensorBluetooth.lastReadingAt(gatt),
    )
    if (awaitsFirstReading) {
        return context.getString(R.string.status_waiting_for_first_reading)
    }
    val remainingMinutes = dexcomWarmupRemainingMinutes(
        sensorKind,
        startMs,
        nowMs,
        dexcomWarmupMinutes,
        nativeStatus,
    ) ?: return null
    if (nativeStatus.isBlank()) {
        return context.getString(R.string.status_waiting_for_connection)
    }
    return context.getString(R.string.status_ready_in_minutes, remainingMinutes)
}

fun getLegacyWarmupStatus(context: Context, gatt: SuperGattCallback, nativeStatus: String): String? {
    val dataptr = gatt.dataptr
    if (dataptr == 0L) {
        return null
    }
    val sensorKind = runCatching { Natives.getLibreVersion(dataptr) }.getOrDefault(-1)
    val startMs = runCatching { Natives.getSensorStartmsec(dataptr) }.getOrDefault(0L)
    val warmupMinutes = runCatching { Natives.getSensorWarmupMinutes(dataptr) }.getOrDefault(0)
    return getLegacyWarmupStatus(context, sensorKind, startMs, nativeStatus, warmupMinutes, warmupMinutes, gatt)
}
