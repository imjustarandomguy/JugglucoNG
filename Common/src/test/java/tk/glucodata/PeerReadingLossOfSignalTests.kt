package tk.glucodata

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.alerts.AlertRuntimeManager
import tk.glucodata.ui.DisplayValues

/**
 * A watch that leaves a G7 to the phone shows the phone's readings and has no link of its
 * own. The check that looks for one every minute reported that as "Loss of signal (No new
 * value since ...)" in the watch's notification, each time within a minute of a reading,
 * while the watch face and the app showed the value. The real outage must still show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PeerReadingLossOfSignalTests.TestApplication::class, shadows = [
    PeerReadingLossOfSignalTests.NativeSource::class,
    PeerReadingLossOfSignalTests.DisplaySource::class,
    PeerReadingLossOfSignalTests.NotificationSink::class,
])
@ConscryptMode(ConscryptMode.Mode.OFF)
class PeerReadingLossOfSignalTests {
    class TestApplication : Applic() { override fun onCreate() = Unit }

    /** A G7 whose link never comes up here. */
    private class IdleLink(serial: String) : SuperGattCallback(serial, 0L, 0) {
        override fun readsAlongside() = true
        override fun connectDevice(delayMillis: Long) = false
        fun localReading(timeMs: Long) { charcha[0] = timeMs }
    }

    private lateinit var link: IdleLink
    private val extraLinks = mutableListOf<IdleLink>()
    private val now = System.currentTimeMillis()

    @Before fun prepare() {
        Applic.app = RuntimeEnvironment.getApplication() as TestApplication
        Notify.pureglucoseformat = "%.0f"
        assertTrue(AlertRuntimeManager.resetForTests())
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun handlealarm() = Unit
            override fun setLossAlarm() = Unit
            override fun setagealarm(numsec: Long, showtime: Long) = Unit
        }
        // Its own sensor per test: the order of accepted readings is process-wide.
        NativeSource.sensor = "7BF0009%07d".format(++sensors) + "AB"
        NativeSource.active = emptyArray()
        NativeSource.newest = 0L
        NotificationSink.losses.clear()
        extraLinks.clear()
        link = IdleLink(NativeSource.sensor)
        SensorBluetooth.gattcallbacks.add(link)
    }

    @After fun cleanup() {
        SuperGattCallback.glucosealarms = null
        SensorBluetooth.gattcallbacks.remove(link)
        SensorBluetooth.gattcallbacks.removeAll(extraLinks)
        extraLinks.clear()
        assertTrue(AlertRuntimeManager.resetForTests())
    }

    private fun addSecondarySensor(): IdleLink {
        val secondarySerial = "7BF0009%07d".format(++sensors) + "AB"
        val secondary = IdleLink(secondarySerial)
        extraLinks.add(secondary)
        SensorBluetooth.gattcallbacks.add(secondary)
        NativeSource.active = arrayOf(NativeSource.sensor, secondarySerial)
        return secondary
    }

    private fun phoneSends(timeMs: Long) {
        NativeSource.newest = timeMs
        SuperGattCallback.processPeerReading(NativeSource.sensor, timeMs, 125f, 125f)
        assertEquals("the reading was not accepted", timeMs, SuperGattCallback.previousglucose?.time)
    }

    @Test fun anIdleLinkIsNoLossWhileThePhoneSendsReadings() {
        phoneSends(now - 55_000L)
        link.reconnect(now)
        assertEquals(emptyList<Long>(), NotificationSink.losses)
        assertNotEquals("Loss of signal", link.constatstatusstr)
    }

    @Test fun itIsALossOnceThePhonesReadingsStop() {
        val last = now - Notify.glucosetimeout - 60_000L
        // Days ago this watch read the sensor itself: not when the readings stopped.
        link.localReading(now - 3 * 24 * 3_600_000L)
        phoneSends(last)
        link.reconnect(now)
        assertEquals(listOf(last), NotificationSink.losses)
        assertEquals("Loss of signal", link.constatstatusstr)
        // Told once, not at every check.
        link.reconnect(now)
        assertEquals(1, NotificationSink.losses.size)
    }

    @Test fun aRestartedAppGoesByTheStoredReading() {
        NativeSource.newest = now - 120_000L
        link.reconnect(now)
        assertEquals(emptyList<Long>(), NotificationSink.losses)

        NativeSource.newest = now - Notify.glucosetimeout - 60_000L
        link.reconnect(now)
        assertEquals(listOf(NativeSource.newest), NotificationSink.losses)
    }

    @Test fun aSensorReadHereIsLostAsBefore() {
        val last = now - 60_000L
        NativeSource.newest = last
        link.localReading(last)
        SuperGattCallback.dowithglucose(NativeSource.sensor, 125, 125f, 0f, 0, last, 0L, 330_000L, 0)
        link.reconnect(now)
        assertEquals(listOf(last), NotificationSink.losses)
    }

    @Test fun peerDuplicateOfLocalReadingDoesNotHideLocalLoss() {
        val last = now - 60_000L
        NativeSource.newest = last
        link.localReading(last)
        SuperGattCallback.dowithglucose(NativeSource.sensor, 125, 125f, 0f, 0, last, 0L, 330_000L, 0)
        // Phone pushes the same reading with slight clock skew ahead of this device.
        SuperGattCallback.processPeerReading(NativeSource.sensor, last + 1_000L, 125f, 125f)
        link.reconnect(now)
        assertEquals(listOf(last + 1_000L), NotificationSink.losses)
    }

    @Test fun secondaryOverlappingSensorIsNoLossWhilePhoneSendsItsReadings() {
        val secondary = addSecondarySensor()
        phoneSends(now - 55_000L)
        SuperGattCallback.processPeerReading(secondary.SerialNumber, now - 50_000L, 118f, 118f)

        secondary.reconnect(now)
        assertNotEquals("Loss of signal", secondary.constatstatusstr)
        assertEquals(emptyList<Long>(), NotificationSink.losses)

        // Switching main to the secondary sensor must not repost a false outage.
        NativeSource.sensor = secondary.SerialNumber
        SuperGattCallback.repostLossForSelectedSensor(secondary.SerialNumber)
        assertEquals(emptyList<Long>(), NotificationSink.losses)
    }

    @Test fun secondarySensorRealOutageRepostsWithPeerTimestampAndClearsOnRecovery() {
        val secondary = addSecondarySensor()
        val stalePeer = now - Notify.glucosetimeout - 60_000L
        secondary.localReading(now - 3 * 24 * 3_600_000L)
        SuperGattCallback.processPeerReading(secondary.SerialNumber, stalePeer, 118f, 118f)

        // Stale secondary marks its own status without hijacking main's notification.
        secondary.reconnect(now)
        assertEquals("Loss of signal", secondary.constatstatusstr)
        assertEquals(emptyList<Long>(), NotificationSink.losses)

        // Selecting that out-of-range sensor reposts the real outage with its last peer time.
        NativeSource.sensor = secondary.SerialNumber
        SuperGattCallback.repostLossForSelectedSensor(secondary.SerialNumber)
        assertEquals(listOf(stalePeer), NotificationSink.losses)

        // Switch back to main, let the phone deliver a fresh reading for secondary, and verify recovery.
        NativeSource.sensor = link.SerialNumber
        NotificationSink.losses.clear()
        SuperGattCallback.processPeerReading(secondary.SerialNumber, now - 30_000L, 120f, 120f)
        assertNotEquals("Loss of signal", secondary.constatstatusstr)
        NativeSource.sensor = secondary.SerialNumber
        SuperGattCallback.repostLossForSelectedSensor(secondary.SerialNumber)
        assertEquals(emptyList<Long>(), NotificationSink.losses)
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSource {
        companion object {
            var sensor = ""
            var active = emptyArray<String>()
            var newest = 0L
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun lastsensorname() = sensor
            @JvmStatic @Implementation fun activeSensors() =
                if (active.isNotEmpty()) active else arrayOf(sensor)
            @JvmStatic @Implementation fun lastglucosetime() = newest
        }
    }

    @Implements(CurrentDisplaySource::class)
    class DisplaySource {
        companion object {
            @JvmStatic @Implementation
            fun resolveCurrent(maxAge: Long, sensor: String?, window: Long): CurrentDisplaySource.Snapshot? = null

            @JvmStatic @Implementation
            fun resolveIncomingReading(reading: LiveReadingLanes, rate: Float, time: Long, sensor: String?,
                generation: Int, index: Int, source: String, window: Long, preferIncoming: Boolean) =
                CurrentDisplaySource.Snapshot(
                    time, 0f, sensor ?: NativeSource.sensor, 0, 0, 0, source, 125f, Float.NaN, 125f, 125, false,
                    DisplayValues(125f, primaryStr = "125", fullFormatted = "125 mg/dL"),
                )
        }
    }

    @Implements(Notify::class)
    class NotificationSink {
        companion object {
            val losses = mutableListOf<Long>()
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
            @JvmStatic @Implementation fun clearSignalLoss() = Unit
            @JvmStatic @Implementation fun notifySignalLoss(lastReading: Long) { losses.add(lastReading) }
            @JvmStatic @Implementation fun cancelRetrySession(kind: Int, reason: String) = Unit
        }
    }

    private companion object { var sensors = 0 }
}
