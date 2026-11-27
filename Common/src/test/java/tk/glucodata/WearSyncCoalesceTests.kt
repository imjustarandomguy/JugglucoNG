package tk.glucodata

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Wear transport coalescing rules:
 * - Unchanged calibration payloads are skipped on routine tail pushes.
 * - Inactive historical sensors are not broadcast on every ownership heartbeat.
 * - Under automatic switching, only the active reader uses the short heartbeat,
 *   and live reading pushes piggyback that heartbeat onto the same wakeup.
 */
class WearSyncCoalesceTests {
    private val autoHeartbeatMs = 5L * 60_000L
    private val normalHeartbeatMs = 15L * 60_000L
    private val piggybackAfterMs = 3L * 60_000L

    @Test
    fun calibrationDedupSkipsUnchangedPayloadAndResendsOnChangeOrClear() {
        val dedup = WearCalibrationDedup()
        val first = byteArrayOf(4, 0, 3, 65, 66, 67, 1)
        val same = byteArrayOf(4, 0, 3, 65, 66, 67, 1)
        val changed = byteArrayOf(4, 0, 3, 65, 66, 67, 2)

        assertTrue(dedup.shouldSend("DXCM01", first))
        dedup.recordSent("DXCM01", first)
        // Mutating the caller's buffer must not corrupt the cached fingerprint.
        first[0] = 99
        assertFalse(dedup.shouldSend("dxcm01", same))
        assertTrue(dedup.shouldSend("DXCM01", changed))
        // Independent per sensor.
        assertTrue(dedup.shouldSend("DXCM02", same))
        // Clearing on peer reconnect forces a fresh send.
        dedup.clear()
        assertTrue(dedup.shouldSend("DXCM01", same))
    }

    @Test
    fun calibrationDedupRejectsStaleRecordAfterConcurrentClear() {
        val dedup = WearCalibrationDedup()
        val payload = byteArrayOf(4, 0, 3, 65, 66, 67, 1)

        val generationBeforeSend = dedup.currentGeneration()
        assertTrue(dedup.shouldSend("DXCM01", payload))
        // Peer set changes while sendSyncMessageAwait is in flight.
        dedup.clear()
        // Completing the in-flight send must not repopulate the cleared cache.
        assertFalse(dedup.recordSent("DXCM01", payload, generationBeforeSend))
        assertTrue(dedup.shouldSend("DXCM01", payload))

        val freshGeneration = dedup.currentGeneration()
        assertTrue(dedup.recordSent("DXCM01", payload, freshGeneration))
        assertFalse(dedup.shouldSend("DXCM01", payload))
    }

    @Test
    fun ownershipStateTransitionsAlwaysAnnounceImmediately() {
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = true,
                hasLocalDriver = false,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = 0L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = true,
                previousOwns = false,
                hasLocalDriver = true,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = 0L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
    }

    @Test
    fun deadHistoricalSensorsNeverTriggerOwnershipHeartbeats() {
        assertFalse(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = null,
                hasLocalDriver = false,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = normalHeartbeatMs * 10,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertFalse(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = false,
                hasLocalDriver = false,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = normalHeartbeatMs * 10,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
    }

    @Test
    fun idlePeerUsesNormalHeartbeatEvenUnderAutoSwitch() {
        // Watch does not own the sensor (phone owns it): no 5-minute wakeup.
        assertFalse(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = false,
                hasLocalDriver = true,
                peerOwns = true,
                autoSwitch = true,
                elapsedSinceLastMs = autoHeartbeatMs + 60_000L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        // Still converges at the normal 15-minute cadence.
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = false,
                hasLocalDriver = true,
                peerOwns = true,
                autoSwitch = true,
                elapsedSinceLastMs = normalHeartbeatMs,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
    }

    @Test
    fun activeReaderKeepsAutoSwitchHeartbeatWhenReadingsStop() {
        assertFalse(
            resolveOwnershipAnnounceDue(
                owns = true,
                previousOwns = true,
                hasLocalDriver = true,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = 4L * 60_000L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = true,
                previousOwns = true,
                hasLocalDriver = true,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = autoHeartbeatMs,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
    }

    @Test
    fun undeliveredOwnershipTransitionsAreNotSwallowed() {
        assertFalse(shouldRecordOwnershipAnnounce(previousOwns = true, owns = false, delivered = false))
        assertFalse(shouldRecordOwnershipAnnounce(previousOwns = false, owns = true, delivered = false))
        assertFalse(shouldRecordOwnershipAnnounce(previousOwns = null, owns = true, delivered = false))
        assertTrue(shouldRecordOwnershipAnnounce(previousOwns = null, owns = false, delivered = false))
        assertTrue(shouldRecordOwnershipAnnounce(previousOwns = true, owns = false, delivered = true))
        assertTrue(shouldRecordOwnershipAnnounce(previousOwns = true, owns = true, delivered = false))
    }

    @Test
    fun readingPushPiggybacksHeartbeatOnlyForActiveAutoSwitchReader() {
        // Not due yet on 1-minute sensors.
        assertFalse(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = true,
                owns = true,
                lastAnnouncedOwns = true,
                elapsedSinceLastMs = 2L * 60_000L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
        // Due at 3 minutes (and on every 5-minute G7 reading).
        assertTrue(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = true,
                owns = true,
                lastAnnouncedOwns = true,
                elapsedSinceLastMs = 5L * 60_000L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
        // First announcement while owning rides along immediately.
        assertTrue(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = true,
                owns = true,
                lastAnnouncedOwns = null,
                elapsedSinceLastMs = 0L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
        // Never piggybacks when auto-switch is off or this device is not the owner.
        assertFalse(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = false,
                owns = true,
                lastAnnouncedOwns = true,
                elapsedSinceLastMs = 10L * 60_000L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
        assertFalse(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = true,
                owns = false,
                lastAnnouncedOwns = false,
                elapsedSinceLastMs = 10L * 60_000L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
    }

    @Test
    fun backwardClockJumpMakesActiveAndIdleHeartbeatsDue() {
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = true,
                previousOwns = true,
                hasLocalDriver = true,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = -60_000L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertTrue(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = false,
                hasLocalDriver = true,
                peerOwns = true,
                autoSwitch = true,
                elapsedSinceLastMs = -60_000L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertFalse(
            resolveOwnershipAnnounceDue(
                owns = false,
                previousOwns = false,
                hasLocalDriver = false,
                peerOwns = false,
                autoSwitch = true,
                elapsedSinceLastMs = -60_000L,
                autoSwitchHeartbeatMs = autoHeartbeatMs,
                normalHeartbeatMs = normalHeartbeatMs,
            ),
        )
        assertTrue(
            shouldPiggybackOwnershipHeartbeat(
                autoSwitch = true,
                owns = true,
                lastAnnouncedOwns = true,
                elapsedSinceLastMs = -60_000L,
                piggybackAfterMs = piggybackAfterMs,
            ),
        )
    }
}
