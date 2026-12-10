package cz.orbit.quest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class OrbitUpdateReplacementReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        if (!preferences.getBoolean(CommandExecutionService.PREF_UPDATE_IN_PROGRESS, false)) return
        if (preferences.getBoolean(CommandExecutionService.PREF_UPDATE_REBOOT_REQUESTED, false)) return

        val expectedVersion = preferences.getString(CommandExecutionService.PREF_UPDATE_VERSION, null)
        val installedVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        if (expectedVersion.isNullOrBlank() || installedVersion.isNullOrBlank() ||
            !isAtLeastVersion(installedVersion, expectedVersion)
        ) {
            Log.w("OrbitQuest", "Po nahrazení aplikace nesouhlasí verze s cílem aktualizace.")
            return
        }

        val pendingResult = goAsync()
        Thread {
            try {
                CommandExecutionService.finishInstalledUpdate(context)
            } catch (error: Exception) {
                CommandExecutionService.releaseUpdateRebootClaim(context)
                Log.e("OrbitQuest", "Po nahrazení Orbit Agenta se nepodařilo restartovat headset.", error)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun isAtLeastVersion(installed: String, target: String): Boolean {
        val installedParts = installed.split(".").map { it.toIntOrNull() ?: return false }
        val targetParts = target.split(".").map { it.toIntOrNull() ?: return false }
        for (index in 0 until maxOf(installedParts.size, targetParts.size)) {
            val installedPart = installedParts.getOrElse(index) { 0 }
            val targetPart = targetParts.getOrElse(index) { 0 }
            if (installedPart != targetPart) return installedPart > targetPart
        }
        return true
    }
}
