package tk.glucodata.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.WearAlertConfigSync

/**
 * "On the watch": what the watch plays over an alarm's own sound and vibration
 * settings, which alarms that covers, and how it reaches the watch.
 */
class WatchAlarmStyleTests {

    private val styles = WatchAlarmStyle.entries
    private val bools = listOf(true, false)

    // ------------------------------------------------------------ the decision

    /** The owner-approved table, written out rather than derived: (sound, vibrate). */
    private fun expected(style: WatchAlarmStyle, sound: Boolean, vibration: Boolean): Pair<Boolean, Boolean> =
        when (style) {
            WatchAlarmStyle.SAME_AS_PHONE -> sound to vibration
            WatchAlarmStyle.VIBRATE_ONLY -> false to true
            WatchAlarmStyle.SOUND_AND_VIBRATION -> true to true
            WatchAlarmStyle.SCREEN_ONLY -> false to false
        }

    @Test
    fun everyStyleOverEveryOwnSettingGivesTheApprovedEffects() {
        for (style in styles) for (sound in bools) for (vibration in bools) {
            val effects = WatchAlarmStyle.effective(style, sound, vibration)
            assertEquals(
                "$style over sound=$sound vibration=$vibration",
                expected(style, sound, vibration),
                effects.sound to effects.vibrate,
            )
        }
    }

    @Test
    fun sameAsPhoneKeepsEachAlertsOwnSettings() {
        for (sound in bools) for (vibration in bools) {
            assertEquals(
                WatchAlarmStyle.Effects(sound = sound, vibrate = vibration),
                WatchAlarmStyle.effective(WatchAlarmStyle.SAME_AS_PHONE, sound, vibration),
            )
        }
    }

    @Test
    fun vibrateOnlyVibratesSilentlyWhateverTheAlertSays() {
        // The owner's choice: the alert keeps its sound and vibration for the phone.
        val silentButBuzzing = WatchAlarmStyle.Effects(sound = false, vibrate = true)
        assertEquals(silentButBuzzing, WatchAlarmStyle.effective(WatchAlarmStyle.VIBRATE_ONLY, true, true))
        assertEquals(silentButBuzzing, WatchAlarmStyle.effective(WatchAlarmStyle.VIBRATE_ONLY, true, false))
        assertEquals(silentButBuzzing, WatchAlarmStyle.effective(WatchAlarmStyle.VIBRATE_ONLY, false, false))
    }

    @Test
    fun onlyStylesWithSoundSpeakTheAlarm() {
        assertTrue(WatchAlarmStyle.speaks(WatchAlarmStyle.SAME_AS_PHONE))
        assertTrue(WatchAlarmStyle.speaks(WatchAlarmStyle.SOUND_AND_VIBRATION))
        assertFalse(WatchAlarmStyle.speaks(WatchAlarmStyle.VIBRATE_ONLY))
        assertFalse(WatchAlarmStyle.speaks(WatchAlarmStyle.SCREEN_ONLY))
    }

    @Test
    fun theDefaultIsSameAsPhone() {
        assertEquals(WatchAlarmStyle.SAME_AS_PHONE, WearAlertConfigSync.Snapshot(sourceIsMmol = true, configs = emptyList()).watchAlarmStyle)
    }

    // ------------------------------------------------------- where it applies

    @Test
    fun itNeverAppliesOnThePhone() {
        for (type in AlertType.entries) {
            assertFalse(type.name, WatchAlarmStyle.appliesTo(onWatch = false, kind = type.id))
        }
    }

    @Test
    fun onTheWatchItAppliesToEveryAlarmWhereAlarmsRingRoutes() {
        for (type in AlertType.entries) {
            assertEquals(type.name, AlarmRouting.routes(type), WatchAlarmStyle.appliesTo(onWatch = true, kind = type.id))
        }
        listOf(
            AlertType.LOW, AlertType.HIGH, AlertType.VERY_LOW, AlertType.VERY_HIGH,
            AlertType.PRE_LOW, AlertType.PRE_HIGH, AlertType.FALLING_FAST, AlertType.RISING_FAST,
            AlertType.PERSISTENT_HIGH, AlertType.MISSED_READING, AlertType.LOSS,
        ).forEach { assertTrue(it.name, WatchAlarmStyle.appliesTo(onWatch = true, kind = it.id)) }
        // Not a glucose alarm, or a hidden legacy one: rings as before.
        listOf(AlertType.SENSOR_EXPIRY, AlertType.AVAILABLE, AlertType.AMOUNT)
            .forEach { assertFalse(it.name, WatchAlarmStyle.appliesTo(onWatch = true, kind = it.id)) }
    }

    @Test
    fun anAlarmThisBuildDoesNotKnowIsLeftAlone() {
        assertFalse(WatchAlarmStyle.appliesTo(onWatch = true, kind = 99))
        assertFalse(WatchAlarmStyle.appliesTo(onWatch = true, kind = -1))
    }

    // --------------------------------------------------- on its way to the watch

    private fun phone(style: WatchAlarmStyle, mode: AlarmRoutingMode = AlarmRoutingMode.BOTH) =
        WearAlertConfigSync.Snapshot(
            sourceIsMmol = true,
            configs = listOf(
                AlertDefaults.defaultConfig(AlertType.LOW, isMmol = true).copy(soundEnabled = true, vibrationEnabled = false),
            ),
            sameDirectionSuppressionMinutes = 17,
            alarmRouting = mode,
            watchAlarmStyle = style,
        )

    private fun wire(snapshot: WearAlertConfigSync.Snapshot): String =
        WearAlertConfigSync.encode(snapshot).toString(Charsets.UTF_8)

    private fun received(wire: String): WearAlertConfigSync.Snapshot =
        checkNotNull(WearAlertConfigSync.decode(wire.toByteArray(Charsets.UTF_8)))

    @Test
    fun everyStyleArrivesOnTheWatchWithTheOtherAlertSettings() {
        for (style in styles) for (mode in AlarmRoutingMode.entries) {
            // The alert's own sound and vibration arrive unchanged: the style is applied over them.
            assertEquals(phone(style, mode), received(wire(phone(style, mode))))
        }
    }

    @Test
    fun aMissingOrUnknownStyleIsSameAsPhone() {
        for (style in styles) {
            val lines = wire(phone(style, AlarmRoutingMode.PHONE_ONLY)).lines()
            val sameAsPhone = phone(WatchAlarmStyle.SAME_AS_PHONE, AlarmRoutingMode.PHONE_ONLY)
            val older = lines.filterNot { it.startsWith("g:watchAlarmStyle=") }
            assertEquals(lines.size - 1, older.size)
            assertEquals(sameAsPhone, received(older.joinToString("\n")))
            val newer = lines.map { if (it.startsWith("g:watchAlarmStyle=")) "g:watchAlarmStyle=BUZZ_TWICE" else it }
            assertEquals(sameAsPhone, received(newer.joinToString("\n")))
        }
    }
}
