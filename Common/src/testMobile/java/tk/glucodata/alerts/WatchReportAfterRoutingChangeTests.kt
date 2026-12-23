package tk.glucodata.alerts

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.WearAlertConfigSyncTests

/**
 * The phone holds an alarm on the watch's word that it can ring. After the setting
 * changes, that word may come from a watch still on the old one, "Phone only" say,
 * which would leave both silent: only a report made since counts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = WearAlertConfigSyncTests.TestApplication::class,
    shadows = [WearAlertConfigSyncTests.NativeAlarmSink::class],
)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WatchReportAfterRoutingChangeTests {

    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata.alerts", Context.MODE_PRIVATE)

    @Before
    fun setup() {
        Applic.app = ApplicationProvider.getApplicationContext<WearAlertConfigSyncTests.TestApplication>()
        Log.doLog = false
        prefs.edit().clear().commit()
        WatchAlarmReadiness.onRoutingChanged()
    }

    @After
    fun tearDown() {
        WatchAlarmReadiness.onRoutingChanged()
        prefs.edit().clear().commit()
    }

    private fun watchReports() = WatchAlarmReadiness.onWatchReport(
        WatchAlarmReadiness.encode(WatchAlarmReadiness.Report(System.currentTimeMillis(), charging = false))
    )

    /** With the watch app found by discovery. */
    private fun phoneRings() = AlarmRouting.shouldRing(
        onWatch = false,
        AlertRepository.loadAlarmRouting(),
        WatchAlarmReadiness.watchReachable(discovered = true),
        WatchAlarmReadiness.watchCharging(),
    )

    @Test
    fun aReportFromBeforeTheChangeNoLongerSilencesThePhone() {
        AlertRepository.saveAlarmRouting(AlarmRoutingMode.WATCH_WHEN_CONNECTED)
        assertEquals("no report yet", true, phoneRings())
        watchReports()
        assertEquals(false, phoneRings())

        // The watch hears of the first change and not of the second.
        AlertRepository.saveAlarmRouting(AlarmRoutingMode.PHONE_ONLY)
        AlertRepository.saveAlarmRouting(AlarmRoutingMode.WATCH_WHEN_CONNECTED)
        assertEquals(true, phoneRings())

        watchReports()
        assertEquals(false, phoneRings())
    }
}
