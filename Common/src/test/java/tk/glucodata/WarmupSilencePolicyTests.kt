package tk.glucodata

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A new Dexcom stays silent for most of its warmup (30 minutes, 62 for a 15-day G7). Every
 * reading of another sensor runs SensorBluetooth.othersworking, which reconnects a sensor whose
 * last frame is two showtimes (12 minutes for a Dexcom) old, so a warming sensor is reconnected
 * long before its warmup ends.
 * That reconnect must not be recorded as "Loss of signal": the sensor is doing what it should, and
 * the status line and the error history would say otherwise.
 */
class WarmupSilencePolicyTests {
    private val start = 1_700_000_000_000L
    private val minute = 60_000L
    private val warmup = 30 * minute

    @Test
    fun aSessionWithoutReadingIsWarmingUpUntilItsFirstSlotsAfterWarmup() {
        assertTrue(WarmupSilencePolicy.awaitingFirstReading(start, warmup, 0L, start))
        assertTrue(WarmupSilencePolicy.awaitingFirstReading(start, warmup, 0L, start + 14 * minute))
        assertTrue(WarmupSilencePolicy.awaitingFirstReading(start, warmup, 0L, start + 45 * minute - 1))
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, warmup, 0L, start + 45 * minute))
    }

    @Test
    fun aFifteenDaySensorWaitsOutItsLongerWarmup() {
        val fifteenDay = 62 * minute
        // Past a 10-day sensor's warmup and its grace, this one has not finished warming up.
        assertTrue(WarmupSilencePolicy.awaitingFirstReading(start, fifteenDay, 0L, start + 46 * minute))
        assertTrue(WarmupSilencePolicy.awaitingFirstReading(start, fifteenDay, 0L, start + 77 * minute - 1))
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, fifteenDay, 0L, start + 77 * minute))
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, fifteenDay, start + 63 * minute, start + 64 * minute))
    }

    @Test
    fun aReadingEndsTheWarmupAtOnce() {
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, warmup, start + 28 * minute, start + 40 * minute))
    }

    @Test
    fun anUnknownOrFutureStartIsNotAWarmup() {
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(0L, warmup, 0L, start))
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, warmup, 0L, start - 1))
        assertFalse(WarmupSilencePolicy.awaitingFirstReading(start, 0L, 0L, start))
    }

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val file = File(dir, "Common/$relative").takeIf { it.isFile } ?: File(dir, relative)
            if (file.isFile) return file.readText().replace(Regex("\\s+"), " ")
            dir = dir.parentFile
        }
        throw AssertionError("$relative not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun reconnectRecordsALossOnlyOutsideTheWarmup() {
        val text = source("src/main/java/tk/glucodata/SuperGattCallback.java")
        val reconnect = text.substring(text.indexOf("public boolean reconnect(long now)"), text.indexOf("void setConStatus("))
        assertTrue(
            "reconnect must not record a warming sensor's silence as a loss",
            reconnect.contains("if (!awaitingFirstReading(System.currentTimeMillis())) { noteLossOfSignal(now); }"),
        )
        assertTrue("a warming sensor is still reconnected", reconnect.contains("return connectDevice(0);"))
    }

    @Test
    fun dexcomAnswersFromItsWarmupAndFirstReading() {
        val text = source("src/dex/java/tk/glucodata/DexGattCallback.java")
        val override = text.substring(text.indexOf("protected synchronized boolean awaitingFirstReading(long nowMs)"))
        assertTrue(
            "Dexcom must take its warmup from the session start and its own readings",
            override.substring(0, override.indexOf('}')).contains(
                "return WarmupSilencePolicy.awaitingFirstReading(sensorstartmsec, warmupMsec(), charcha[0], nowMs);"
            ),
        )
    }
}
