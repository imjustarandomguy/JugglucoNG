package tk.glucodata.alerts

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.WearAlertConfigSync

/**
 * "Where alarms ring": the decision each device takes when an alarm would
 * sound, which alarms follow it, and how it reaches the watch with the other
 * alert settings.
 */
class AlarmRoutingTests {

    private val modes = AlarmRoutingMode.entries
    private val unknownable = listOf(true, false, null)

    // ------------------------------------------------------------ the decision

    /** The owner-approved table, written out rather than derived. */
    private fun expected(onWatch: Boolean, mode: AlarmRoutingMode, reachable: Boolean?, charging: Boolean?): Boolean =
        when (mode) {
            AlarmRoutingMode.BOTH -> true
            AlarmRoutingMode.PHONE_ONLY -> !onWatch
            AlarmRoutingMode.WATCH_WHEN_CONNECTED -> when {
                onWatch -> true
                // The phone is silent in exactly one case.
                reachable == true && charging == false -> false
                else -> true
            }
        }

    @Test
    fun everyModeDeviceReachabilityAndChargingCombination() {
        var cases = 0
        for (mode in modes) for (onWatch in listOf(false, true)) for (reachable in unknownable) for (charging in unknownable) {
            assertEquals(
                "mode=$mode onWatch=$onWatch reachable=$reachable charging=$charging",
                expected(onWatch, mode, reachable, charging),
                AlarmRouting.shouldRing(onWatch, mode, reachable, charging),
            )
            cases++
        }
        assertEquals(3 * 2 * 3 * 3, cases)
    }

    @Test
    fun bothIsTodaysBehaviourWhateverTheLink() {
        for (onWatch in listOf(false, true)) for (reachable in unknownable) for (charging in unknownable) {
            assertTrue(AlarmRouting.shouldRing(onWatch, AlarmRoutingMode.BOTH, reachable, charging))
        }
    }

    @Test
    fun watchWhenConnectedSilencesThePhoneOnlyForAReachableWatchOffItsCharger() {
        val mode = AlarmRoutingMode.WATCH_WHEN_CONNECTED
        assertFalse(AlarmRouting.shouldRing(onWatch = false, mode, watchReachable = true, watchCharging = false))
        // Out of reach, on the charger: the phone takes over.
        assertTrue(AlarmRouting.shouldRing(false, mode, watchReachable = false, watchCharging = false))
        assertTrue(AlarmRouting.shouldRing(false, mode, watchReachable = true, watchCharging = true))
        assertTrue(AlarmRouting.shouldRing(false, mode, watchReachable = false, watchCharging = true))
    }

    @Test
    fun aPhoneThatCannotTellRings() {
        val mode = AlarmRoutingMode.WATCH_WHEN_CONNECTED
        assertTrue("reachability unknown", AlarmRouting.shouldRing(false, mode, watchReachable = null, watchCharging = false))
        assertTrue("charging unknown, e.g. an older watch", AlarmRouting.shouldRing(false, mode, watchReachable = true, watchCharging = null))
        assertTrue("nothing known", AlarmRouting.shouldRing(false, mode, watchReachable = null, watchCharging = null))
    }

    @Test
    fun theWatchRingsInWatchModeEvenOnItsChargerOrAlone() {
        // It is the preferred device: it never stands down for a phone that might not ring.
        for (reachable in unknownable) for (charging in unknownable) {
            assertTrue(AlarmRouting.shouldRing(onWatch = true, AlarmRoutingMode.WATCH_WHEN_CONNECTED, reachable, charging))
        }
    }

    @Test
    fun phoneOnlyNeverRingsTheWatchAndAlwaysRingsThePhone() {
        for (reachable in unknownable) for (charging in unknownable) {
            assertFalse(AlarmRouting.shouldRing(onWatch = true, AlarmRoutingMode.PHONE_ONLY, reachable, charging))
            assertTrue(AlarmRouting.shouldRing(onWatch = false, AlarmRoutingMode.PHONE_ONLY, reachable, charging))
        }
    }

    // ---------------------------------------------------- which alarms follow it

    @Test
    fun everyGlucoseAlarmFollowsTheSettingAndVeryLowIsNoException() {
        val glucose = listOf(
            AlertType.LOW, AlertType.VERY_LOW, AlertType.HIGH, AlertType.VERY_HIGH,
            AlertType.PRE_LOW, AlertType.PRE_HIGH, AlertType.FALLING_FAST, AlertType.RISING_FAST,
            AlertType.PERSISTENT_HIGH, AlertType.MISSED_READING, AlertType.LOSS,
        )
        glucose.forEach { assertTrue("$it", AlarmRouting.routes(it)) }
    }

    @Test
    fun onlySensorExpiryAndTheHiddenLegacyTypesStayAsTheyWere() {
        // Read from the enum, so a type added later is routed without an edit here.
        assertEquals(
            setOf(AlertType.SENSOR_EXPIRY, AlertType.AVAILABLE, AlertType.AMOUNT),
            AlertType.entries.filterNot(AlarmRouting::routes).toSet(),
        )
    }

    // -------------------------------------------------------- the episode spent

    private val held = AlertType.PRE_HIGH

    @After
    fun forgetHeldEpisode() {
        AlertStateTracker.consumeManualTestAction(held)
        AlertStateTracker.resetState(held)
    }

    @Test
    fun aHeldFiringSpendsTheEpisodeAndItsCooldownLikeADelivery() {
        AlertStateTracker.resetState(held)
        assertFalse(AlertStateTracker.isEpisodeActive(held))

        AlertStateTracker.onAlertHeld(held, AlertDefaults.defaultConfig(held, isMmol = true))

        assertTrue("the episode counts as fired", AlertStateTracker.isEpisodeActive(held))
        assertTrue("and waits out the rearm cooldown", AlertStateTracker.isWaitingForRearmCooldown(held))
    }

    @Test
    fun aHeldFiringRecordsNothingToAcknowledge() {
        // A delivered, dismissed firing stays the acknowledged one: holding
        // shows nothing, so it cannot turn into an unanswered alarm here.
        AlertStateTracker.resetState(held)
        assertTrue(AlertStateTracker.onAlertTriggered(held))
        assertTrue(AlertStateTracker.onAlertDismissed(held))
        AlertStateTracker.resetState(held)

        AlertStateTracker.onAlertHeld(held)

        assertTrue(AlertStateTracker.wasLastFiringAcknowledged(held))
        assertFalse("not dismissed: the new episode was not answered here", AlertStateTracker.isDismissed(held))
    }

    // --------------------------------------------------- on its way to the watch

    private fun phone(mode: AlarmRoutingMode) = WearAlertConfigSync.Snapshot(
        sourceIsMmol = true,
        configs = listOf(
            AlertDefaults.defaultConfig(AlertType.LOW, isMmol = true).copy(enabled = true, threshold = 4.1f),
            AlertDefaults.defaultConfig(AlertType.HIGH, isMmol = true).copy(soundEnabled = false),
        ),
        sameDirectionSuppressionMinutes = 17,
        acknowledgedHighCoverageEnabled = false,
        notificationDismissAction = AlertNotificationDismissAction.SNOOZE,
        alarmRouting = mode,
    )

    private fun wire(snapshot: WearAlertConfigSync.Snapshot): String =
        WearAlertConfigSync.encode(snapshot).toString(Charsets.UTF_8)

    private fun received(wire: String): WearAlertConfigSync.Snapshot =
        checkNotNull(WearAlertConfigSync.decode(wire.toByteArray(Charsets.UTF_8)))

    @Test
    fun everyModeArrivesOnTheWatchWithTheRestOfTheAlertSettings() {
        for (mode in modes) assertEquals(phone(mode), received(wire(phone(mode))))
    }

    @Test
    fun anUnsetPhoneSaysBoth() {
        val unset = WearAlertConfigSync.Snapshot(sourceIsMmol = true, configs = phone(AlarmRoutingMode.BOTH).configs)
        assertEquals(AlarmRoutingMode.BOTH, received(wire(unset)).alarmRouting)
    }

    @Test
    fun aPhoneWithoutTheSettingLeavesBothRinging() {
        // An older phone rings whatever the watch does, and has no way to change a
        // mode the watch kept from before: the watch rings too.
        for (mode in modes) {
            val older = wire(phone(mode)).lines().filterNot { it.startsWith("g:alarmRouting=") }.joinToString("\n")
            assertEquals(phone(AlarmRoutingMode.BOTH), received(older))
        }
    }

    @Test
    fun aModeThisBuildDoesNotKnowReadsAsBoth() {
        val newer = wire(phone(AlarmRoutingMode.PHONE_ONLY)).replace("=PHONE_ONLY\n", "=SOMEWHERE_NEW\n")
        assertTrue(newer.contains("g:alarmRouting=SOMEWHERE_NEW\n"))
        assertEquals(phone(AlarmRoutingMode.BOTH), received(newer))
    }

    @Test
    fun anOlderWatchIgnoresTheSettingAndReadsEverythingElse() {
        // Its decoder looks its own keys up by name, as this one does: what it meets
        // in alarmRouting, this one meets in a later phone's key.
        val sent = phone(AlarmRoutingMode.WATCH_WHEN_CONNECTED)
        val withALaterKey = wire(sent).replace("g:alarmRouting=", "g:aLaterSetting=ANYTHING\ng:alarmRouting=")
        assertEquals(sent, received(withALaterKey))
        // A bump would make it drop the whole message.
        assertTrue(wire(sent).startsWith("v:1\n"))
    }
}
