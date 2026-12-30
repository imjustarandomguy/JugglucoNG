package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationChartMarkerTests {
    private val hour = 60L * 60L * 1000L
    private val minute = 60L * 1000L
    private val start = 1_790_000_000_000L

    @Test
    fun chipTextMeetsContrastRatioWhilePreservingExactDotColor() {
        val trickyColors = listOf(
            0xFFF06292.toInt(), // pink-ish (e.g. Admelog)
            0xFF1A237E.toInt(), // very dark navy (hard to read on dark card)
            0xFFFFF176.toInt(), // bright pastel yellow (hard to read on light card)
            0xFF5F8B5D.toInt(), // carb muted green
            0xFF4F78A8.toInt(), // default insulin blue
        )
        for (color in trickyColors) {
            for (isDark in listOf(true, false)) {
                val chip = NotificationChartMarkerRenderer.chipColors(color, isDark)
                assertEquals("dot keeps exact user accent color", color, chip.dotArgb)
                val bgOpaque = (chip.fillArgb and 0x00FFFFFF) or 0xFF000000.toInt()
                val ratio = NotificationChartMarkerRenderer.contrastRatio(chip.textArgb, bgOpaque)
                assertTrue(
                    "contrast ratio $ratio < 4.5 for color=${Integer.toHexString(color)} dark=$isDark",
                    ratio >= 4.5,
                )
            }
        }
    }

    @Test
    fun layoutPositionsMarkersProportionallyAcrossExtendedPredictionWindow() {
        val durationWithPrediction = 3 * hour + 30 * minute
        val markers = listOf(
            NotificationChartMarker(start + 90 * minute, "4U", 0xFFF06292.toInt()),
            NotificationChartMarker(start + 3 * hour, "45g", 0xFF5F8B5D.toInt()),
        )
        val placed = NotificationChartMarkerRenderer.layoutMarkers(
            markers = markers,
            chipWidthsPx = floatArrayOf(44f, 52f),
            startTime = start,
            chartDuration = durationWithPrediction,
            chartLeft = 0f,
            chartRight = 420f,
            chartTop = 0f,
            chartBottom = 220f,
            isCollapsed = false,
            density = 2f,
        )

        assertEquals(2, placed.size)
        // 90m / 210m * 420 = 180px
        assertEquals(180f, placed[0].anchorX, 0.01f)
        // 180m / 210m * 420 = 360px (not pinned to right edge because prediction extends right)
        assertEquals(360f, placed[1].anchorX, 0.01f)
        // Expanded baseline stays above X-axis hour labels (220 - 18*2 = 184)
        assertEquals(184f, placed[0].anchorY, 0.01f)
    }

    @Test
    fun layoutStaggersOverlappingChipsVerticallyAndClampsToChartEdges() {
        val markers = listOf(
            NotificationChartMarker(start + 2 * minute, "4U", 0xFFF06292.toInt()),
            NotificationChartMarker(start + 4 * minute, "45g", 0xFF5F8B5D.toInt()),
            NotificationChartMarker(start + 2 * hour, "2U", 0xFFF06292.toInt()),
        )
        val placed = NotificationChartMarkerRenderer.layoutMarkers(
            markers = markers,
            chipWidthsPx = floatArrayOf(48f, 56f, 48f),
            startTime = start,
            chartDuration = 3 * hour,
            chartLeft = 0f,
            chartRight = 472f,
            chartTop = 0f,
            chartBottom = 220f,
            isCollapsed = false,
            density = 2f,
        )

        assertEquals(3, placed.size)
        // First chip near left edge is clamped cleanly inside chart bounds
        assertTrue(placed[0].chipLeft >= 4f)
        // Second overlapping chip moves to row 1 above row 0
        assertEquals(0, placed[0].row)
        assertEquals(1, placed[1].row)
        assertTrue(placed[1].chipBottom < placed[0].chipTop)
        // Distant third chip reuses row 0
        assertEquals(0, placed[2].row)
    }

    @Test
    fun layoutIgnoresOutOfWindowAndBlankMarkers() {
        val markers = listOf(
            NotificationChartMarker(start - minute, "2U", 0xFFF06292.toInt()),
            NotificationChartMarker(start + hour, "   ", 0xFFF06292.toInt()),
            NotificationChartMarker(start + 4 * hour, "3U", 0xFFF06292.toInt()),
            NotificationChartMarker(start + 2 * hour, "5U", 0xFFF06292.toInt()),
        )
        val placed = NotificationChartMarkerRenderer.layoutMarkers(
            markers = markers,
            chipWidthsPx = floatArrayOf(40f, 40f, 40f, 40f),
            startTime = start,
            chartDuration = 3 * hour,
            chartLeft = 0f,
            chartRight = 300f,
            chartTop = 0f,
            chartBottom = 200f,
            isCollapsed = false,
            density = 2f,
        )
        assertEquals(1, placed.size)
        assertEquals("5U", placed[0].marker.label)
    }

    @Test
    fun journalRevisionFlowIncrementsSynchronouslyOnChange() {
        val before = JournalSnapshotAccess.revisionFlow.value
        JournalSnapshotAccess.noteJournalChanged()
        assertEquals(before + 1L, JournalSnapshotAccess.revisionFlow.value)
        assertEquals(JournalSnapshotAccess.revisionFlow.value, JournalSnapshotAccess.revision)
    }
}
