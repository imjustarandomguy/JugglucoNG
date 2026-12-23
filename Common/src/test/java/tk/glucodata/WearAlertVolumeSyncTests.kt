package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.alerts.AlertConfig
import tk.glucodata.alerts.AlertDefaults
import tk.glucodata.alerts.AlertSoundVolume
import tk.glucodata.alerts.AlertType
import tk.glucodata.alerts.HapticProfile

/**
 * Each alert's sound volume and vibration pattern are set on the phone and reach the watch.
 * A phone that does not send them (an older build) leaves the watch's own.
 */
class WearAlertVolumeSyncTests {

    private val onWatch = AlertDefaults.defaultConfig(AlertType.LOW, isMmol = true)
        .copy(soundVolumePercent = 65, hapticProfile = HapticProfile.STEADY)

    private fun wire(config: AlertConfig): String =
        WearAlertConfigSync.encode(WearAlertConfigSync.Snapshot(sourceIsMmol = true, configs = listOf(config)))
            .toString(Charsets.UTF_8)

    /** What the watch stores after [wire], as [WearAlertConfigSync.apply] resolves it. */
    private fun received(wire: String): AlertConfig {
        val snapshot = checkNotNull(WearAlertConfigSync.decode(wire.toByteArray(Charsets.UTF_8)))
        return WearAlertConfigSync.resolveForTarget(
            snapshot, snapshot.configs.single(), onWatch, targetIsMmol = true,
        )
    }

    private fun String.withoutField(field: String) =
        lines().filterNot { it.contains(":$field=") }.joinToString("\n")

    @Test
    fun everyVolumeAndPatternArrives() {
        for (haptic in HapticProfile.entries) for (volume in listOf(30, 55, 80, 100)) {
            val phone = onWatch.copy(soundVolumePercent = volume, hapticProfile = haptic)
            assertEquals(phone, received(wire(phone)))
        }
    }

    @Test
    fun anOlderPhoneLeavesTheWatchsOwn() {
        val phone = onWatch.copy(soundVolumePercent = 100, hapticProfile = HapticProfile.SOFT, defaultSnoozeMinutes = 25)
        val full = wire(phone)
        val older = full.withoutField("soundVol").withoutField("haptic")
        assertTrue(older.length < full.length)
        assertEquals(onWatch.copy(defaultSnoozeMinutes = 25), received(older))
        // Each field stands on its own.
        assertEquals(phone.copy(soundVolumePercent = 65), received(full.withoutField("soundVol")))
        assertEquals(phone.copy(hapticProfile = HapticProfile.STEADY), received(full.withoutField("haptic")))
    }

    @Test
    fun anUnreadableValueLeavesTheWatchsOwnAndAVolumeStaysInRange() {
        val full = wire(onWatch.copy(soundVolumePercent = 100, hapticProfile = HapticProfile.SOFT))
        val unknown = received(full.replace(":soundVol=100", ":soundVol=loud").replace(":haptic=SOFT", ":haptic=PULSING"))
        assertEquals(65, unknown.soundVolumePercent)
        assertEquals(HapticProfile.STEADY, unknown.hapticProfile)
        assertEquals(AlertSoundVolume.MAX_PERCENT, received(full.replace(":soundVol=100", ":soundVol=900")).soundVolumePercent)
        assertEquals(AlertSoundVolume.MIN_PERCENT, received(full.replace(":soundVol=100", ":soundVol=0")).soundVolumePercent)
    }

    @Test
    fun theRingtoneAndTheFlashStayPerDevice() {
        val phone = onWatch.copy(soundVolumePercent = 40, customSoundUri = "content://phone/ringtone/1", flashEnabled = true)
        assertEquals(onWatch.copy(soundVolumePercent = 40), received(wire(phone)))
    }
}
