package tk.glucodata

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.chart.HistoryChartModelBuilder
import tk.glucodata.chart.MainSensorOwnership
import tk.glucodata.settings.KEY_CHART_DOTS
import tk.glucodata.settings.KEY_CHART_DOT_SCALE
import tk.glucodata.settings.SettingsRegistry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChartReadingDotsTests {
    private val base: Context = ApplicationProvider.getApplicationContext()
    private fun device(name: String) = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(file: String, mode: Int): SharedPreferences =
            base.getSharedPreferences("$name-$file", mode)
    }

    private fun Context.store(dots: Boolean, scale: Float) =
        getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CHART_DOTS, dots).putFloat(KEY_CHART_DOT_SCALE, scale).commit()

    @Test fun theScaleIsZeroUntilDotsAreSwitchedOnAndStaysInItsRange() {
        val phone = device("phone")
        assertEquals(0f, ChartReadingDots.scale(phone), 0f)
        phone.store(dots = false, scale = 1.5f)
        assertEquals("a size alone draws no dots", 0f, ChartReadingDots.scale(phone), 0f)
        phone.store(dots = true, scale = 1.5f)
        assertEquals(1.5f, ChartReadingDots.scale(phone), 0f)
        phone.store(dots = true, scale = 40f)
        assertEquals(2f, ChartReadingDots.scale(phone), 0f)
    }

    @Test fun theWatchDrawsTheDotsThePhoneSentIt() {
        val phone = device("phone")
        val watch = device("watch")
        phone.store(dots = true, scale = 0.75f)
        WearPrefsSync.applyToPrefs(watch, WearPrefsSync.encode(phone)) { _, _, _ -> }
        assertEquals(0.75f, ChartReadingDots.scale(watch), 0f)

        phone.store(dots = false, scale = 0.75f)
        WearPrefsSync.applyToPrefs(watch, WearPrefsSync.encode(phone)) { _, _, _ -> }
        assertEquals(0f, ChartReadingDots.scale(watch), 0f)
    }

    @Test fun theNotificationChartDrawsReadingsApartInsteadOfALine() {
        base.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE).edit()
            .putBoolean("dashboard_predictive_simulation_enabled", false).commit()
        val now = System.currentTimeMillis()
        // Level, so the line is one unbroken stretch of its row.
        val points = (0..12).map { step ->
            GlucosePoint(now - (12 - step) * 10 * 60_000L, 6f, 5.8f).also { it.sensorSerial = "X-MAIN" }
        }
        val model = HistoryChartModelBuilder.build(
            listOf(HistoryChartModelBuilder.SeriesInput("X-MAIN", true, 0, Color.WHITE, points)),
            MainSensorOwnership.NONE, HistoryChartModelBuilder.Calibration { _, _, _, _ -> null })
        for (resolved in listOf(model, null)) {
            fun draw(dots: Boolean, scale: Float = 1f): Bitmap {
                base.store(dots, scale)
                return NotificationChartDrawer.drawChartWithPrediction(base, points, 480, 256,
                    true, 0, false, false, false, "X-MAIN", emptyList(), resolved, null)
            }
            val line = draw(dots = false)
            val dots = draw(dots = true)
            val wideDots = draw(dots = true, scale = 2f)
            assertTrue("a line joins the readings", line.longestInkRun() > 200)
            assertTrue("dots stand apart", dots.longestInkRun() < 20)
            assertTrue("dots grow with their size", wideDots.ink() > dots.ink())
        }
    }

    private fun Bitmap.isInk(x: Int, y: Int) = Color.alpha(getPixel(x, y)) > 128

    private fun Bitmap.ink(): Int = (0 until height).sumOf { y -> (0 until width).count { x -> isInk(x, y) } }

    private fun Bitmap.longestInkRun(): Int = (0 until height).maxOf { y ->
        var longest = 0
        var run = 0
        for (x in 0 until width) {
            run = if (isInk(x, y)) run + 1 else 0
            longest = maxOf(longest, run)
        }
        longest
    }
}
