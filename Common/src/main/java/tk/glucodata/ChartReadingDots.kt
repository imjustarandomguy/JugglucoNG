package tk.glucodata

import android.content.Context
import tk.glucodata.settings.SettingsRegistry

/**
 * The dashboard's dots option, for the charts drawn outside the app's screens (notification,
 * always-on display, widget) and on the watch, which is sent the setting with the other
 * mirrored ones.
 */
object ChartReadingDots {
    /** A dot's diameter in widths of the line it replaces, or 0 while a line joins the readings. */
    @JvmStatic
    fun scale(context: Context?): Float {
        val prefs = SettingsRegistry.CHART_DOTS.prefs(context)
        if (!SettingsRegistry.CHART_DOTS.readBool(prefs)) return 0f
        return SettingsRegistry.CHART_DOT_SCALE.readFloatClamped(prefs)
    }
}
