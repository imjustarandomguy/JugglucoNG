package tk.glucodata.journal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Delivers pre-bolus countdown completion and notification actions (+5 min, Cancel). */
class PreBolusTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PreBolusTimer.handleAction(context, intent.action)
    }
}
