package tk.glucodata.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import tk.glucodata.WearAlertConfigSync

/**
 * Phone and watch each evaluate Persistent low, so the watch needs every setting
 * the decision reads: without "hold while rising" it would ring while the phone holds.
 */
class PersistentLowWatchSyncTests {

    private val phone = AlertDefaults.defaultConfig(AlertType.PERSISTENT_LOW, isMmol = true).copy(
        enabled = true,
        threshold = 4.2f,
        durationMinutes = 20,
        rearmMargin = 0.4f,
        riseRateSuppress = 1.5f,
    )

    /** The configuration a watch with nothing but its defaults ends up with. */
    private fun onWatch(config: AlertConfig, watchIsMmol: Boolean = true): AlertConfig {
        val snapshot = WearAlertConfigSync.Snapshot(sourceIsMmol = true, configs = listOf(config))
        val decoded = WearAlertConfigSync.decode(WearAlertConfigSync.encode(snapshot))
        assertNotNull(decoded)
        assertEquals(listOf(config), decoded!!.configs)
        return WearAlertConfigSync.resolveForTarget(
            incoming = decoded.configs.single(),
            existingLocal = AlertDefaults.defaultConfig(AlertType.PERSISTENT_LOW, watchIsMmol),
            sourceIsMmol = true,
            targetIsMmol = watchIsMmol,
        )
    }

    /** A low that has lasted its duration, at the current [rate] in mg/dL per minute. */
    private fun dueLow(config: AlertConfig, rate: Float, isMmol: Boolean = true) = PersistentLowPolicy.decide(
        state = PersistentLowState(startedAtMs = 1_000L),
        config = config,
        isMmol = isMmol,
        activeNow = true,
        value = if (isMmol) 3.5f else 63f,
        readingTimeMs = 1_000L + 30 * 60_000L,
        rate = rate,
        veryLowActive = false,
        snoozed = false,
    ).action

    @Test
    fun theWatchHoldsAndRingsWhenThePhoneDoes() {
        for (hold in listOf(null, 0f, 1f, 1.5f)) for (rate in listOf(-1f, 0f, 1f, 1.4f, 1.5f, 3f)) {
            val config = phone.copy(riseRateSuppress = hold)
            assertEquals("hold=$hold rate=$rate", dueLow(config, rate), dueLow(onWatch(config), rate))
        }
        assertEquals(PersistentLowAction.HOLD, dueLow(onWatch(phone), rate = 2f))
        assertEquals(PersistentLowAction.FIRE, dueLow(onWatch(phone), rate = 0f))
    }

    @Test
    fun theRateIsMgdlPerMinuteWhateverUnitTheWatchShows() {
        val watch = onWatch(phone, watchIsMmol = false)
        assertEquals(1.5f, watch.riseRateSuppress)
        assertEquals(PersistentLowAction.HOLD, dueLow(watch, rate = 1.5f, isMmol = false))
        assertEquals(PersistentLowAction.FIRE, dueLow(watch, rate = 1.4f, isMmol = false))
    }
}
