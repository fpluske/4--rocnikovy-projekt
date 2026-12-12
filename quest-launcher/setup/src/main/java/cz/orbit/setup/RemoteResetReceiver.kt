package cz.orbit.setup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class RemoteResetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_REMOTE_RESET) return
        context.getSharedPreferences("orbit_setup", Context.MODE_PRIVATE).edit()
            .putBoolean("paired", false)
            .remove("pairing_id")
            .remove("device_id")
            .remove("pairing_nonce")
            .remove("pairing_pin")
            .apply()
    }

    companion object {
        const val ACTION_REMOTE_RESET = "cz.orbit.setup.action.REMOTE_RESET"
    }
}
