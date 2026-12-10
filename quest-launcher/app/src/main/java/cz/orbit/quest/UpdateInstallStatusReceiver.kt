package cz.orbit.quest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log

class UpdateInstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> launchConfirmation(context, intent)
            PackageInstaller.STATUS_SUCCESS -> runAsync {
                CommandExecutionService.finishInstalledUpdate(context)
            }
            else -> {
                val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    ?.takeIf { it.isNotBlank() }
                val message = if (statusMessage == null) {
                    "Android instalaci APK odmítl (PackageInstaller status $status)."
                } else {
                    "Android instalaci APK odmítl: ${statusMessage.take(400)}"
                }
                runAsync {
                    CommandExecutionService.failStoredUpdate(context, message)
                }
            }
        }
    }

    private fun launchConfirmation(context: Context, intent: Intent) {
        CommandExecutionService.publishStoredUpdateProgress(
            context,
            90,
            "Čeká se na potvrzení instalace…",
            true,
        )
        @Suppress("DEPRECATION")
        val confirmationIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        if (confirmationIntent == null) {
            runAsync {
                CommandExecutionService.failStoredUpdate(context, "Android požaduje potvrzení instalace, ale neposlal obrazovku potvrzení.")
            }
            return
        }
        try {
            confirmationIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(confirmationIntent)
        } catch (error: Exception) {
            Log.e("OrbitQuest", "Potvrzení instalace se nepodařilo otevřít.", error)
            runAsync {
                CommandExecutionService.failStoredUpdate(
                    context,
                    "Nelze otevřít potvrzení instalace: ${error.message.orEmpty()}",
                )
            }
        }
    }

    private fun runAsync(action: () -> Unit) {
        val pendingResult = goAsync()
        Thread {
            try {
                action()
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
