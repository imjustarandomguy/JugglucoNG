package tk.glucodata.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import tk.glucodata.Applic
import tk.glucodata.GlucoseUpdateBroadcaster
import tk.glucodata.Notify
import tk.glucodata.WearPrefsSync
import tk.glucodata.settings.KEY_CHART_DOTS
import tk.glucodata.settings.KEY_CHART_DOT_SCALE
import tk.glucodata.settings.MAX_CHART_DOT_SCALE
import tk.glucodata.settings.MIN_CHART_DOT_SCALE
import tk.glucodata.settings.SettingsRegistry

internal object GlucoseChartDots {
    val scaleRange = MIN_CHART_DOT_SCALE..MAX_CHART_DOT_SCALE

    private val preferences by lazy {
        Applic.app.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)
    }
    private val state by lazy { mutableStateOf(SettingsRegistry.CHART_DOTS.readBool(preferences)) }
    private val scaleState by lazy {
        mutableStateOf(SettingsRegistry.CHART_DOT_SCALE.readFloatClamped(preferences))
    }
    val enabled: Boolean get() = state.value
    val scale: Float get() = scaleState.value

    fun set(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_CHART_DOTS, enabled).apply()
        state.value = enabled
        publish()
    }

    /** Called for every step of a drag; [publish] once it ends. */
    fun setScale(scale: Float) {
        val clamped = scale.coerceIn(scaleRange)
        preferences.edit().putFloat(KEY_CHART_DOT_SCALE, clamped).apply()
        scaleState.value = clamped
    }

    /**
     * Redraws the notification and the widgets, and sends the watch the setting. The always-on
     * display draws afresh each time it is shown.
     */
    fun publish() {
        Notify.showoldglucose()
        GlucoseUpdateBroadcaster.sendNow(Applic.app)
        WearPrefsSync.push()
    }
}
