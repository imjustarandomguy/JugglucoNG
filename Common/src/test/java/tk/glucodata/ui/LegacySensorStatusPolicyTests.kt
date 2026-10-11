package tk.glucodata.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class LegacySensorStatusPolicyTests {
    private val start = 1_790_352_742_000L

    @Test fun waitingForBluetoothIsNotPaused() {
        assertTrue(isSensorLocallyEnabled(streaming = false, paused = false))
        assertFalse(isSensorLocallyEnabled(streaming = true, paused = true))
        assertFalse(isSensorLocallyEnabled(streaming = false, paused = null))
        assertTrue(isSensorLocallyEnabled(streaming = true, paused = null))
    }

    @Test fun libre3NfcStartShowsWarmupBeforeBluetoothStatusArrives() {
        assertEquals(60, libre3WarmupMinutes(3, start, start, 60, ""))
        assertEquals(51, libre3WarmupMinutes(3, start, start + 9 * 60_000L, 60, ""))
        assertEquals(1, libre3WarmupMinutes(3, start, start + 3_599_999, 60, "Warming Up"))
        assertNull(libre3WarmupMinutes(3, start, start + 3_600_000, 60, ""))
    }

    @Test fun respectsNegotiatedDurationAndDoesNotHideErrors() {
        assertEquals(21, libre3WarmupMinutes(3, start, start + 9 * 60_000L, 30, ""))
        for (status in listOf("Sensor Error", "Sensor Ended", "Receiving old values: 12")) {
            assertNull(libre3WarmupMinutes(3, start, start + 60_000, 60, status))
        }
        assertNull(libre3WarmupMinutes(3, start, start - 1, 60, ""))
        assertNull(libre3WarmupMinutes(3, 0, start, 60, ""))
        assertNull(libre3WarmupMinutes(3, start, start, 0, ""))
        assertNull(libre3WarmupMinutes(2, start, start, 60, ""))
        assertNull(libre3WarmupMinutes(0x40, start, start, 60, ""))
    }

    @Test fun dexcomCountdownUsesTheSensorsWarmupLength() {
        assertEquals(30, dexcomWarmupRemainingMinutes(0x40, start, start, 0, ""))
        assertEquals(62, dexcomWarmupRemainingMinutes(0x40, start, start, 62, ""))
        assertEquals(32, dexcomWarmupRemainingMinutes(0x40, start, start + 30 * 60_000L, 62, "Warming Up"))
        assertEquals(1, dexcomWarmupRemainingMinutes(0x40, start, start + 61 * 60_000L + 1, 62, "Warming Up"))
        assertNull(dexcomWarmupRemainingMinutes(0x40, start, start + 62 * 60_000L, 62, "Warming Up"))
        assertNull(dexcomWarmupRemainingMinutes(0x40, start, start - 1, 62, ""))
        assertNull(dexcomWarmupRemainingMinutes(0x40, 0, start, 62, ""))
        assertNull(dexcomWarmupRemainingMinutes(3, start, start, 62, ""))
    }

    @Test fun dexcomCountdownPreservesNativeErrorsAndEndedStatus() {
        val now = start + 40 * 60_000L
        assertEquals(22, dexcomWarmupRemainingMinutes(0x40, start, now, 62, "Warming Up"))
        for (status in listOf("Sensor Error", "Replace Sensor?", "Sensor Ended")) {
            assertNull(dexcomWarmupRemainingMinutes(0x40, start, now, 62, status))
        }
    }

    private val minute = 60_000L

    private fun awaitsFirstReading(
        elapsedMs: Long,
        warmupMinutes: Int = 30,
        nativeStatus: String = "",
        heard: Boolean = true,
        lastReadingMs: Long = 0L,
        kind: Int = 0x40,
        startMs: Long = start,
    ) = dexcomAwaitsFirstReading(kind, startMs, start + elapsedMs, warmupMinutes, nativeStatus, heard, lastReadingMs)

    @Test fun dexcomWaitsForTheFirstReadingInsteadOfReportingALoss() {
        assertFalse("still warming up", awaitsFirstReading(30 * minute - 1))
        assertTrue(awaitsFirstReading(30 * minute))
        assertTrue(awaitsFirstReading(45 * minute - 1))
        // Past the grace period the silence is a real loss again.
        assertFalse(awaitsFirstReading(45 * minute))
        // A sensor never reached is left to the Bluetooth status after its warm-up.
        assertFalse(awaitsFirstReading(31 * minute, heard = false))
    }

    @Test fun dexcomFirstReadingWaitFollowsTheSensorsWarmupLength() {
        assertFalse(awaitsFirstReading(40 * minute, warmupMinutes = 62))
        assertTrue(awaitsFirstReading(62 * minute, warmupMinutes = 62))
        assertTrue(awaitsFirstReading(77 * minute - 1, warmupMinutes = 62))
        assertFalse(awaitsFirstReading(77 * minute, warmupMinutes = 62))
        // A record that carries no length has the 30 minutes of a 10-day sensor.
        assertTrue(awaitsFirstReading(30 * minute, warmupMinutes = 0))
        assertFalse(awaitsFirstReading(45 * minute, warmupMinutes = 0))
    }

    @Test fun dexcomFirstReadingWaitStartsWhereTheCountdownEnds() {
        for (warmup in listOf(30, 62)) for (elapsed in 0L until warmup * minute + 15 * minute step minute) {
            val counting = dexcomWarmupRemainingMinutes(0x40, start, start + elapsed, warmup, "") != null
            assertEquals("$warmup min, ${elapsed / minute} in", !counting, awaitsFirstReading(elapsed, warmup))
        }
    }

    @Test fun dexcomReadingEndsTheWaitAtOnce() {
        assertFalse(awaitsFirstReading(31 * minute, lastReadingMs = start + 31 * minute))
        assertFalse(awaitsFirstReading(35 * minute, lastReadingMs = start + 28 * minute))
    }

    @Test fun dexcomFirstReadingWaitPreservesNativeErrorsAndEndedStatus() {
        assertTrue(awaitsFirstReading(31 * minute, nativeStatus = "Warming Up"))
        for (status in listOf("Sensor Error", "Replace Sensor?", "Sensor Ended")) {
            assertFalse(awaitsFirstReading(31 * minute, nativeStatus = status))
        }
    }

    @Test fun firstReadingWaitNeedsADexcomWithAKnownStart() {
        assertFalse(awaitsFirstReading(31 * minute, startMs = 0L))
        assertFalse(awaitsFirstReading(-1L))
        assertFalse(awaitsFirstReading(31 * minute, kind = 3))
    }

    @Test fun everyLocaleWithTheWarmupStatusHasTheFirstReadingStatus() {
        val res = listOf("src/main/res", "Common/src/main/res").map(::File).first { it.isDirectory }
        val locales = res.listFiles { f -> f.isDirectory && f.name.startsWith("values") }!!
            .map { File(it, "strings.xml") }
            .filter { it.isFile && it.readText().contains("name=\"status_ready_in_minutes\"") }
        assertTrue("expected the default locale and the translations", locales.size >= 15)
        for (file in locales) {
            assertTrue(
                "${file.parentFile.name}: status_waiting_for_first_reading is missing",
                file.readText().contains("name=\"status_waiting_for_first_reading\""),
            )
        }
    }

    @Test fun nativeErrorLiteralsMapToCardStatuses() {
        assertEquals(LegacySensorStatusText.SensorError, classifyLegacySensorStatus("Sensor Error"))
        assertEquals(LegacySensorStatusText.ReplaceSensor, classifyLegacySensorStatus("Replace Sensor?"))
        assertEquals(LegacySensorStatusText.ScanSensor, classifyLegacySensorStatus("Scan Sensor"))
        assertEquals(LegacySensorStatusText.SensorEnded, classifyLegacySensorStatus("Sensor Ended"))
        assertEquals(LegacySensorStatusText.WarmingUp, classifyLegacySensorStatus("Warming Up"))
    }

    @Test fun otherNativeStatusTextIsPassedThrough() {
        assertEquals(LegacySensorStatusText.Other, classifyLegacySensorStatus("Receiving: 12"))
        assertEquals(LegacySensorStatusText.Other, classifyLegacySensorStatus(""))
    }
}
