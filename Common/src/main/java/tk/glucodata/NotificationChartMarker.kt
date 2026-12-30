package tk.glucodata

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Flavor-agnostic treatment marker drawn on a compact notification or floating details chart.
 *
 * [accentColorArgb] is kept verbatim on the anchor dot; the pill chip uses a translucent fill
 * and a contrast-checked text tint derived from it so custom preset colors stay legible in both
 * light and dark themes.
 */
data class NotificationChartMarker(
    val timestamp: Long,
    val label: String,
    val accentColorArgb: Int,
)

/**
 * Lays out and draws compact treatment markers (anchor dot + vertical stem + pill chip) on
 * [NotificationChartDrawer] bitmaps. Layout and color-contrast math are kept pure so they can
 * be verified directly in JVM unit tests without an Android Canvas.
 */
internal object NotificationChartMarkerRenderer {
    private const val DARK_SURFACE_ARGB = 0xFF202124.toInt()
    private const val LIGHT_SURFACE_ARGB = 0xFFF6F4F1.toInt()
    private const val DARK_FALLBACK_INK_ARGB = 0xFFFFFFFF.toInt()
    private const val LIGHT_FALLBACK_INK_ARGB = 0xFF27231F.toInt()

    private const val MIN_CHIP_TEXT_CONTRAST = 4.5
    private const val DARK_CHIP_FILL_ALPHA = 0.24f
    private const val LIGHT_CHIP_FILL_ALPHA = 0.16f
    private const val DARK_CHIP_BORDER_ALPHA = 0.56f
    private const val LIGHT_CHIP_BORDER_ALPHA = 0.48f
    private const val STEM_ALPHA = 0.60f

    internal data class ChipColors(
        val dotArgb: Int,
        val haloArgb: Int,
        val stemArgb: Int,
        val fillArgb: Int,
        val borderArgb: Int,
        val textArgb: Int,
    )

    internal data class PlacedMarker(
        val marker: NotificationChartMarker,
        val anchorX: Float,
        val anchorY: Float,
        val chipLeft: Float,
        val chipTop: Float,
        val chipRight: Float,
        val chipBottom: Float,
        val stemTopX: Float,
        val row: Int,
    )

    internal fun chipColors(accentColorArgb: Int, isDark: Boolean): ChipColors {
        val opaqueAccent = (accentColorArgb and 0x00FFFFFF) or 0xFF000000.toInt()
        val surface = if (isDark) DARK_SURFACE_ARGB else LIGHT_SURFACE_ARGB
        val fillAlpha = if (isDark) DARK_CHIP_FILL_ALPHA else LIGHT_CHIP_FILL_ALPHA
        val borderAlpha = if (isDark) DARK_CHIP_BORDER_ALPHA else LIGHT_CHIP_BORDER_ALPHA
        val effectiveBg = alphaCompositeOverOpaque(opaqueAccent, fillAlpha, surface)
        val textColor = ensureContrast(
            foregroundArgb = opaqueAccent,
            backgroundArgb = effectiveBg,
            targetArgb = if (isDark) DARK_FALLBACK_INK_ARGB else LIGHT_FALLBACK_INK_ARGB,
            minRatio = MIN_CHIP_TEXT_CONTRAST,
        )
        return ChipColors(
            dotArgb = opaqueAccent,
            haloArgb = withAlpha(surface, 0.90f),
            stemArgb = withAlpha(opaqueAccent, STEM_ALPHA),
            fillArgb = withAlpha(effectiveBg, 0.92f),
            borderArgb = withAlpha(opaqueAccent, borderAlpha),
            textArgb = textColor,
        )
    }

    internal fun layoutMarkers(
        markers: List<NotificationChartMarker>,
        chipWidthsPx: FloatArray,
        startTime: Long,
        chartDuration: Long,
        chartLeft: Float,
        chartRight: Float,
        chartTop: Float,
        chartBottom: Float,
        isCollapsed: Boolean,
        density: Float,
    ): List<PlacedMarker> {
        if (markers.isEmpty() || chartDuration <= 0L || chartRight <= chartLeft) return emptyList()
        val chartWidth = chartRight - chartLeft
        val endTime = startTime + chartDuration

        // Keep anchor dots cleanly above X-axis hour labels (which sit at chartBottom - 3dp
        // with 12dp text height when !isCollapsed).
        val anchorY = if (isCollapsed) {
            chartBottom - 4f * density
        } else {
            chartBottom - 18f * density
        }.coerceIn(chartTop + 6f * density, chartBottom - 2f * density)

        val chipHeight = 15f * density
        val stemBaseGap = 6f * density
        val rowGap = 3f * density
        val rowStep = chipHeight + rowGap
        val horizontalGap = 3f * density
        val edgePad = 2f * density
        val radius = chipHeight / 2f

        val baseChipBottom = anchorY - stemBaseGap
        val usableVertical = max(0f, baseChipBottom - (chartTop + edgePad) - chipHeight)
        val maxRows = max(1, (usableVertical / rowStep).toInt() + 1)

        val indexed = markers.indices
            .filter { i ->
                val ts = markers[i].timestamp
                ts in startTime..endTime && markers[i].label.isNotBlank()
            }
            .sortedWith(compareBy<Int> { markers[it].timestamp }.thenBy { it })

        if (indexed.isEmpty()) return emptyList()

        // Track the rightmost occupied edge for each stagger row.
        val rowRightEdge = FloatArray(maxRows) { Float.NEGATIVE_INFINITY }
        val placed = ArrayList<PlacedMarker>(indexed.size)

        for (i in indexed) {
            val marker = markers[i]
            val rawWidth = if (i < chipWidthsPx.size) chipWidthsPx[i] else 20f * density
            val chipWidth = min(rawWidth, max(1f, chartWidth - 2f * edgePad))
            val fraction = (marker.timestamp - startTime).toFloat() / chartDuration.toFloat()
            val anchorX = (chartLeft + fraction * chartWidth).coerceIn(chartLeft, chartRight)

            val minLeft = chartLeft + edgePad
            val maxLeft = max(minLeft, chartRight - edgePad - chipWidth)
            val chipLeft = (anchorX - chipWidth / 2f).coerceIn(minLeft, maxLeft)
            val chipRight = chipLeft + chipWidth

            var chosenRow = -1
            for (row in 0 until maxRows) {
                if (chipLeft >= rowRightEdge[row] + horizontalGap) {
                    chosenRow = row
                    break
                }
            }
            if (chosenRow < 0) {
                // Every row overlaps horizontally: pick the row with the earliest right edge.
                chosenRow = rowRightEdge.indices.minByOrNull { rowRightEdge[it] } ?: 0
            }
            rowRightEdge[chosenRow] = chipRight

            val chipBottom = (baseChipBottom - chosenRow * rowStep).coerceAtLeast(chartTop + edgePad + chipHeight)
            val chipTop = chipBottom - chipHeight
            val stemTopX = anchorX.coerceIn(chipLeft + radius * 0.5f, chipRight - radius * 0.5f)

            placed += PlacedMarker(
                marker = marker,
                anchorX = anchorX,
                anchorY = anchorY,
                chipLeft = chipLeft,
                chipTop = chipTop,
                chipRight = chipRight,
                chipBottom = chipBottom,
                stemTopX = stemTopX,
                row = chosenRow,
            )
        }
        return placed
    }

    @JvmStatic
    fun drawMarkers(
        canvas: Canvas,
        markers: List<NotificationChartMarker>,
        startTime: Long,
        chartDuration: Long,
        chartLeft: Float,
        chartRight: Float,
        chartTop: Float,
        chartBottom: Float,
        isCollapsed: Boolean,
        isDark: Boolean,
        density: Float,
        baseTypeface: Typeface?,
    ) {
        if (markers.isEmpty() || chartDuration <= 0L || chartRight <= chartLeft) return

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 9.5f * density
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(baseTypeface ?: Typeface.DEFAULT, Typeface.BOLD)
            fontFeatureSettings = "tnum"
        }
        val horizontalPad = 4.5f * density
        val minChipWidth = 18f * density
        val widths = FloatArray(markers.size) { index ->
            val label = markers[index].label
            max(minChipWidth, textPaint.measureText(label) + 2f * horizontalPad)
        }

        val placed = layoutMarkers(
            markers = markers,
            chipWidthsPx = widths,
            startTime = startTime,
            chartDuration = chartDuration,
            chartLeft = chartLeft,
            chartRight = chartRight,
            chartTop = chartTop,
            chartBottom = chartBottom,
            isCollapsed = isCollapsed,
            density = density,
        )
        if (placed.isEmpty()) return

        val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * density
            strokeCap = Paint.Cap.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        val dotRadius = 2.8f * density
        val haloRadius = dotRadius + 1f * density
        val pillRect = RectF()
        val fontMetrics = textPaint.fontMetrics

        // Draw stems and anchor dots first so chips always sit cleanly on top.
        for (item in placed) {
            val colors = chipColors(item.marker.accentColorArgb, isDark)
            stemPaint.color = colors.stemArgb
            canvas.drawLine(item.anchorX, item.anchorY, item.stemTopX, item.chipBottom, stemPaint)

            fillPaint.color = colors.haloArgb
            canvas.drawCircle(item.anchorX, item.anchorY, haloRadius, fillPaint)
            fillPaint.color = colors.dotArgb
            canvas.drawCircle(item.anchorX, item.anchorY, dotRadius, fillPaint)
        }

        for (item in placed) {
            val colors = chipColors(item.marker.accentColorArgb, isDark)
            pillRect.set(item.chipLeft, item.chipTop, item.chipRight, item.chipBottom)
            val cornerRadius = (item.chipBottom - item.chipTop) / 2f

            fillPaint.color = colors.fillArgb
            canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, fillPaint)

            borderPaint.color = colors.borderArgb
            canvas.drawRoundRect(pillRect, cornerRadius, cornerRadius, borderPaint)

            textPaint.color = colors.textArgb
            val baseline = pillRect.centerY() - (fontMetrics.ascent + fontMetrics.descent) / 2f
            canvas.drawText(item.marker.label, pillRect.centerX(), baseline, textPaint)
        }
    }

    internal fun contrastRatio(foregroundArgb: Int, backgroundArgb: Int): Double {
        val l1 = relativeLuminance(foregroundArgb)
        val l2 = relativeLuminance(backgroundArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun ensureContrast(
        foregroundArgb: Int,
        backgroundArgb: Int,
        targetArgb: Int,
        minRatio: Double,
    ): Int {
        if (contrastRatio(foregroundArgb, backgroundArgb) >= minRatio) {
            return foregroundArgb
        }
        var low = 0f
        var high = 1f
        var best = targetArgb
        repeat(12) {
            val mid = (low + high) * 0.5f
            val candidate = blendOpaque(foregroundArgb, targetArgb, mid)
            if (contrastRatio(candidate, backgroundArgb) >= minRatio) {
                best = candidate
                high = mid
            } else {
                low = mid
            }
        }
        return best
    }

    private fun relativeLuminance(argb: Int): Double {
        val r = linearizeChannel(((argb ushr 16) and 0xFF) / 255.0)
        val g = linearizeChannel(((argb ushr 8) and 0xFF) / 255.0)
        val b = linearizeChannel((argb and 0xFF) / 255.0)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun linearizeChannel(channel: Double): Double =
        if (channel <= 0.03928) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun alphaCompositeOverOpaque(fgArgb: Int, alpha: Float, bgArgb: Int): Int =
        blendOpaque(bgArgb, fgArgb, alpha.coerceIn(0f, 1f))

    private fun blendOpaque(fromArgb: Int, toArgb: Int, fraction: Float): Int {
        val t = fraction.coerceIn(0f, 1f)
        val r = (((fromArgb ushr 16) and 0xFF) * (1f - t) + ((toArgb ushr 16) and 0xFF) * t).roundToInt().coerceIn(0, 255)
        val g = (((fromArgb ushr 8) and 0xFF) * (1f - t) + ((toArgb ushr 8) and 0xFF) * t).roundToInt().coerceIn(0, 255)
        val b = ((fromArgb and 0xFF) * (1f - t) + (toArgb and 0xFF) * t).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun withAlpha(argb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (argb and 0x00FFFFFF)
    }
}
