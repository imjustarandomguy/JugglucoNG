package tk.glucodata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.data.DexcomSensorHealthAnalyzer.GapCause
import tk.glucodata.data.DexcomSensorHealthAnalyzer.JitterLevel
import tk.glucodata.data.DexcomSensorHealthAnalyzer.Sample
import tk.glucodata.data.DexcomSensorHealthAnalyzer.Verdict

class DexcomSensorHealthTests {
    private val minute = 60_000L
    private val hour = 60L * minute
    private val now = 1_797_000_000_000L

    @Test
    fun smoothSensorWithComplete5MinuteCadenceIsHealthyAndSteady() {
        val sensorStart = now - 48 * hour
        // Smooth physiological climb (+3 mg/dL per 5 min -> second difference = 0)
        val samples = (0..288).map { i ->
            Sample(
                timestamp = now - 24 * hour + i * 5 * minute,
                valueMgDl = 100f + (i % 30) * 3f,
            )
        }
        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStart,
            sensorEndMs = sensorStart + 10 * 24 * hour + 12 * hour,
            nowMs = now,
            sensorErrors24h = 0,
            isMmol = true,
        )

        assertEquals(Verdict.HEALTHY, report.verdict)
        assertEquals(100, report.capture24hPercent)
        assertEquals(0, report.gapCount24h)
        assertEquals(GapCause.NONE, report.gapCause)
        assertEquals(JitterLevel.STEADY, report.jitterLevel)
    }

    @Test
    fun bleOutOfRangeGapWithoutSensorErrorsReportsConnectionGapsAndWatch() {
        val sensorStart = now - 48 * hour
        val windowStart = now - 24 * hour
        // Drop 4 hours of BLE readings (48 slots -> ~83% capture) with 0 sensor-side errors
        val samples = (0..288)
            .filter { it !in 100..147 }
            .map { i -> Sample(windowStart + i * 5 * minute, 120f) }

        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStart,
            sensorEndMs = 0L,
            nowMs = now,
            sensorErrors24h = 0,
            isMmol = false,
        )

        assertEquals(Verdict.WATCH, report.verdict)
        assertEquals(GapCause.CONNECTION_GAPS, report.gapCause)
        assertEquals(1, report.gapCount24h)
        assertTrue(report.longestGapMinutes24h >= 240)
    }

    @Test
    fun noisyFilamentWithSensorErrorsTriggersConsiderReplacement() {
        val sensorStart = now - 72 * hour
        val windowStart = now - 24 * hour
        // Sawtooth +/- 25 mg/dL jumps every 5 min -> huge second difference (~50 mg/dL)
        val samples = (0..288)
            .filter { it % 4 != 0 }
            .map { i ->
                val jitter = if (i % 2 == 0) 25f else -25f
                Sample(windowStart + i * 5 * minute, 140f + jitter)
            }

        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStart,
            sensorEndMs = 0L,
            nowMs = now,
            sensorErrors24h = 9,
            isMmol = true,
        )

        assertEquals(Verdict.CHECK_REPLACEMENT, report.verdict)
        assertEquals(GapCause.SENSOR_ERRORS, report.gapCause)
        assertEquals(JitterLevel.NOISY, report.jitterLevel)
        assertEquals(9, report.sensorErrors24h)
    }

    @Test
    fun newlyStartedSensorInWarmupReturnsCollectingWithoutFabricatedScores() {
        val sensorStart = now - 20 * minute
        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = emptyList(),
            sensorStartMs = sensorStart,
            sensorEndMs = 0L,
            nowMs = now,
            sensorErrors24h = 0,
            isMmol = true,
        )

        assertEquals(Verdict.COLLECTING, report.verdict)
        assertNull(report.capture24hPercent)
        assertEquals(JitterLevel.UNKNOWN, report.jitterLevel)
    }

    @Test
    fun fifteenDaySensor62MinuteWarmupAndShortPostWarmupWindowStayHealthy() {
        val warmupMs = 62 * minute
        val sensorStart = now - 92 * minute // 30 minutes past 62-min warmup = 6 expected slots
        val postWarmup = sensorStart + warmupMs
        val samples = (1..6).map { i -> Sample(postWarmup + i * 5 * minute, 115f) }

        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStart,
            sensorEndMs = sensorStart + 15 * 24 * hour + 12 * hour,
            nowMs = now,
            sensorErrors24h = 0,
            isMmol = true,
            warmupDurationMs = warmupMs,
        )

        assertEquals(Verdict.HEALTHY, report.verdict)
        assertEquals(100, report.capture24hPercent)
        assertEquals(0, report.gapCount24h)
    }

    @Test
    fun singleMissedSlotNeverRoundsUpTo100PercentFor24hOrLifetime() {
        val sensorStart = now - 5 * 24 * hour - 30 * minute
        val postWarmup = sensorStart + 30 * minute
        val totalSlots = 5 * 288 // 1,440 slots across 5 full days
        // Miss exactly 1 slot inside the last 24h: 287/288 (99.65%) and 1439/1440 (99.93%)
        val samples = (1..totalSlots)
            .filter { it != totalSlots - 10 }
            .map { i -> Sample(postWarmup + i * 5 * minute, 115f) }

        val report = DexcomSensorHealthAnalyzer.analyze(
            samples = samples,
            sensorStartMs = sensorStart,
            sensorEndMs = sensorStart + 10 * 24 * hour + 12 * hour,
            nowMs = now,
            sensorErrors24h = 0,
            isMmol = true,
        )

        assertEquals(Verdict.HEALTHY, report.verdict)
        assertEquals(99, report.capture24hPercent)
        assertEquals(99, report.captureLifetimePercent)
        assertEquals(1, report.gapCount24h)
    }
}
