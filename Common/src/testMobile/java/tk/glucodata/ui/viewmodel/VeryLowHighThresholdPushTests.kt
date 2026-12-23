package tk.glucodata.ui.viewmodel

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The range sliders move the very low and very high alarm thresholds natively, past
 * AlertRepository.saveConfig and the push it makes, so they have to push themselves.
 */
class VeryLowHighThresholdPushTests {

    @Test
    fun theWatchIsSentTheThresholdsOnceTheyAreWritten() {
        val path = "src/mobile/java/tk/glucodata/ui/viewmodel/DashboardViewModel.kt"
        val body = listOf(File(path), File("Common", path)).first { it.isFile }.readText()
            .substringAfter("fun setVeryLowHighThresholds(")
            .substringBefore("\n    fun ")
        val written = body.indexOf("Natives.setAdvancedAlarms(")
        val pushed = body.indexOf("WearAlertConfigSync.push()")
        assertTrue("thresholds are not written natively any more", written >= 0)
        assertTrue("the watch is not sent the new thresholds", pushed > written)
    }
}
