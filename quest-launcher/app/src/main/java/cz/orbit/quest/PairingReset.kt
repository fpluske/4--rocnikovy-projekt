package cz.orbit.quest

import android.content.Context
import android.content.Intent

object PairingReset {
    const val ACTION_REMOTE_RESET = "cz.orbit.quest.action.REMOTE_RESET"

    fun clear(context: Context, serverRemoved: Boolean = false) {
        context.stopService(Intent(context, OrbitAgentService::class.java))
        context.stopService(Intent(context, ScreenCaptureForegroundService::class.java))
        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit()
            .remove("paired_backend_url")
            .remove("paired_device_id")
            .remove("security_pin_ciphertext")
            .remove("security_pin_iv")
            .remove("pending_backend_url")
            .remove("pending_pairing_id")
            .remove("pairing_pin")
            .remove("pairing_nonce")
            .apply()
        context.sendBroadcast(
            Intent(ACTION_REMOTE_RESET)
                .setPackage(context.packageName)
                .putExtra("server_removed", serverRemoved),
        )
        notifySetup(context, serverRemoved)
    }

    fun notifySetup(context: Context, serverRemoved: Boolean = false) {
        context.sendBroadcast(
            Intent("cz.orbit.setup.action.REMOTE_RESET").apply {
                setPackage("cz.orbit.setup")
                putExtra("server_removed", serverRemoved)
            },
            "cz.orbit.quest.permission.CONFIGURE_AGENT",
        )
    }
}
