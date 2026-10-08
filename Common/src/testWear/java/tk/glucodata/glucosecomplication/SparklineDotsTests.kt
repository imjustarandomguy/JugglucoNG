package tk.glucodata.glucosecomplication

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.GlucosePoint
import tk.glucodata.settings.KEY_CHART_DOTS
import tk.glucodata.settings.KEY_CHART_DOT_SCALE
import tk.glucodata.settings.SettingsRegistry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SparklineDotsTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SparklineDotsTests {
    class TestApplication : Applic() {
        override fun onCreate() {}
    }

    @Before
    fun setUp() {
        Applic.app = ApplicationProvider.getApplicationContext<TestApplication>()
    }

    /** Level readings at a tenth, three tenths ... of the width, so the trace is the middle row. */
    private fun draw(dots: Boolean): Bitmap {
        Applic.app.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_CHART_DOTS, dots).putFloat(KEY_CHART_DOT_SCALE, 2f).commit()
        val points = listOf(100L, 300L, 500L, 700L, 900L).map { GlucosePoint(it, 6f, 6f) }
        return Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).also {
            ComplicationRenderer.drawSparkline(Canvas(it), 200f, 100f, points, true, 0L, 1_000L)
        }
    }

    private fun Bitmap.traced(x: Int) = Color.alpha(getPixel(x, 50)) > 200

    @Test
    fun dotsReplaceTheTraceBetweenReadings() {
        val line = draw(dots = false)
        val dots = draw(dots = true)
        for (reading in listOf(20, 60, 100, 140)) {
            assertTrue(line.traced(reading))
            assertTrue(dots.traced(reading))
            assertTrue("the line runs on to the next reading", line.traced(reading + 20))
            assertTrue("nothing joins two dots", !dots.traced(reading + 20))
        }
    }
}
