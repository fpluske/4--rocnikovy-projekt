package cz.orbit.quest

import android.app.Service
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.IBinder
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import android.content.pm.PackageInstaller
import org.json.JSONObject

class CommandExecutionService : Service() {
    companion object {
        const val EXTRA_BASE_URL = "base_url"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_COMMAND = "command"
        const val ACTION_UPDATE_PROGRESS = "cz.orbit.quest.action.UPDATE_PROGRESS"
        const val EXTRA_UPDATE_COMMAND_ID = "update_command_id"
        const val EXTRA_UPDATE_VERSION = "update_version"
        const val EXTRA_UPDATE_PROGRESS = "update_progress"
        const val EXTRA_UPDATE_MESSAGE = "update_message"
        const val EXTRA_UPDATE_INDETERMINATE = "update_indeterminate"
        const val EXTRA_UPDATE_IN_PROGRESS = "update_in_progress"
        const val PREF_UPDATE_COMMAND_ID = "update_command_id"
        const val PREF_UPDATE_VERSION = "update_version"
        const val PREF_UPDATE_PROGRESS = "update_progress"
        const val PREF_UPDATE_MESSAGE = "update_message"
        const val PREF_UPDATE_INDETERMINATE = "update_indeterminate"
        const val PREF_UPDATE_IN_PROGRESS = "update_in_progress"
        const val PREF_UPDATE_BASE_URL = "update_base_url"
        const val PREF_UPDATE_DEVICE_ID = "update_device_id"
        const val PREF_UPDATE_REBOOT_REQUESTED = "update_reboot_requested"
        private const val PREFS = "orbit_quest"
        private val VERSION_PATTERN = Regex("[0-9]+(\\.[0-9]+){1,3}")
        private val CHECKSUM_PATTERN = Regex("[0-9a-fA-F]{64}")
        private val PROTECTED_PACKAGES = setOf(
            "com.oculus.vrshell",
            "com.meta.systemui",
            "com.oculus.systemux",
            "com.oculus.igvr",
            "com.oculus.home",
            "com.meta.home",
        )
        private val updateRebootLock = Any()

        internal fun reportStoredUpdateStatus(context: Context, status: String, errorMessage: String?): Boolean {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val baseUrl = preferences.getString(PREF_UPDATE_BASE_URL, null)
            val deviceId = preferences.getString(PREF_UPDATE_DEVICE_ID, null)
            val commandId = preferences.getString(PREF_UPDATE_COMMAND_ID, null)
            if (baseUrl.isNullOrBlank() || deviceId.isNullOrBlank() || commandId.isNullOrBlank()) {
                Log.w("OrbitQuest", "Uložené údaje aktualizačního příkazu nejsou dostupné.")
                return false
            }
            return patchCommand(context, baseUrl, deviceId, commandId, status, errorMessage)
        }

        internal fun publishStoredUpdateProgress(
            context: Context,
            progress: Int,
            message: String,
            indeterminate: Boolean,
        ) {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val commandId = preferences.getString(PREF_UPDATE_COMMAND_ID, null) ?: return
            val version = preferences.getString(PREF_UPDATE_VERSION, null) ?: return
            publishUpdateProgress(context, commandId, version, progress, message, indeterminate)
        }

        internal fun failStoredUpdate(context: Context, message: String) {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            preferences.edit()
                .putBoolean(PREF_UPDATE_IN_PROGRESS, false)
                .putBoolean(PREF_UPDATE_REBOOT_REQUESTED, false)
                .commit()
            publishStoredUpdateProgress(context, 0, message, false)
            if (!reportStoredUpdateStatus(context, "failed", message)) {
                Log.w("OrbitQuest", "Backend nepotvrdil selhání aktualizace.")
            }
        }

        internal fun finishInstalledUpdate(context: Context) {
            publishStoredUpdateProgress(
                context,
                100,
                "Aktualizace nainstalována. Restartuji headset…",
                false,
            )
            if (!reportStoredUpdateStatus(context, "completed", null)) {
                Log.w("OrbitQuest", "Backend nepotvrdil dokončení aktualizace; heartbeat stav opraví.")
            }
            if (!claimUpdateReboot(context)) return
            try {
                context.getSystemService(DevicePolicyManager::class.java).reboot(
                    ComponentName(context, OrbitDeviceAdminReceiver::class.java),
                )
            } catch (error: Exception) {
                releaseUpdateRebootClaim(context)
                val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                preferences.edit()
                    .putBoolean(PREF_UPDATE_IN_PROGRESS, false)
                    .commit()
                publishStoredUpdateProgress(
                    context,
                    0,
                    "Aktualizace nainstalována, ale restart headsetu selhal: ${error.message.orEmpty()}",
                    false,
                )
                Log.e("OrbitQuest", "Aktualizace nainstalována, ale restart headsetu selhal.", error)
            }
        }

        internal fun claimUpdateReboot(context: Context): Boolean = synchronized(updateRebootLock) {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (
                !preferences.getBoolean(PREF_UPDATE_IN_PROGRESS, false)
                || preferences.getBoolean(PREF_UPDATE_REBOOT_REQUESTED, false)
            ) {
                return@synchronized false
            }
            preferences.edit().putBoolean(PREF_UPDATE_REBOOT_REQUESTED, true).commit()
        }

        internal fun releaseUpdateRebootClaim(context: Context) = synchronized(updateRebootLock) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_UPDATE_REBOOT_REQUESTED, false)
                .commit()
        }

        private fun publishUpdateProgress(
            context: Context,
            commandId: String,
            version: String,
            progress: Int,
            message: String,
            indeterminate: Boolean,
        ) {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            preferences.edit()
                .putString(PREF_UPDATE_COMMAND_ID, commandId)
                .putString(PREF_UPDATE_VERSION, version)
                .putInt(PREF_UPDATE_PROGRESS, progress)
                .putString(PREF_UPDATE_MESSAGE, message)
                .putBoolean(PREF_UPDATE_INDETERMINATE, indeterminate)
                .apply()
            context.sendBroadcast(Intent(ACTION_UPDATE_PROGRESS).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_UPDATE_COMMAND_ID, commandId)
                putExtra(EXTRA_UPDATE_VERSION, version)
                putExtra(EXTRA_UPDATE_PROGRESS, progress)
                putExtra(EXTRA_UPDATE_MESSAGE, message)
                putExtra(EXTRA_UPDATE_INDETERMINATE, indeterminate)
                putExtra(
                    EXTRA_UPDATE_IN_PROGRESS,
                    preferences.getBoolean(PREF_UPDATE_IN_PROGRESS, false),
                )
            })
        }

        private fun patchCommand(
            context: Context,
            baseUrl: String,
            deviceId: String,
            commandId: String,
            commandStatus: String,
            errorMessage: String?,
        ): Boolean {
            return try {
                val connection = (URI("$baseUrl/api/devices/$deviceId/commands/$commandId")
                    .toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "PATCH"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                val payload = JSONObject().put("status", commandStatus).put("error_message", errorMessage).toString()
                connection.outputStream.use { it.write(payload.toByteArray()) }
                val successful = connection.responseCode in 200..299
                connection.disconnect()
                successful
            } catch (error: IOException) {
                Log.w("OrbitQuest", "Stav příkazu se nepodařilo uložit.", error)
                false
            }
        }

    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val baseUrl = intent?.getStringExtra(EXTRA_BASE_URL)
        val deviceId = intent?.getStringExtra(EXTRA_DEVICE_ID)
        val commandJson = intent?.getStringExtra(EXTRA_COMMAND)
        if (baseUrl == null || deviceId == null || commandJson == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        Thread {
            execute(baseUrl, deviceId, JSONObject(commandJson))
            stopSelf(startId)
        }.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun execute(baseUrl: String, deviceId: String, command: JSONObject) {
        val commandId = command.getString("id")
        try {
            if (!updateCommand(baseUrl, deviceId, commandId, "sent", null)) return
            when (command.getString("type")) {
                "restart" -> {
                    if (!updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) return
                    getSystemService(DevicePolicyManager::class.java).reboot(
                        ComponentName(this, OrbitDeviceAdminReceiver::class.java),
                    )
                }
                "lock" -> {
                    if (updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) {
                        dispatchKioskCommand(MainActivity.ACTION_LOCK, baseUrl, deviceId, commandId)
                    }
                }
                "unlock" -> {
                    if (updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) {
                        dispatchKioskCommand(MainActivity.ACTION_UNLOCK, baseUrl, deviceId, commandId)
                    }
                }
                "launch_app" -> launchApp(baseUrl, deviceId, commandId, command)
                "force_stop" -> forceStopCurrentApp(baseUrl, deviceId, commandId, command)
                "update" -> updateAgent(baseUrl, deviceId, commandId, command)
                "shutdown" -> updateCommand(
                    baseUrl, deviceId, commandId, "failed",
                    "Android neposkytuje aplikaci API pro vypnutí zařízení; použijte uzamčení.",
                )
                else -> updateCommand(baseUrl, deviceId, commandId, "failed", "Neznámý typ příkazu.")
            }

        } catch (error: Exception) {
            Log.w("OrbitQuest", "Příkaz se nepodařilo vykonat.", error)
            updateCommand(baseUrl, deviceId, commandId, "failed", error.message ?: "Neznámá chyba.")
        }
    }

    private fun updateAgent(baseUrl: String, deviceId: String, commandId: String, command: JSONObject) {
        val payload = command.optJSONObject("payload")
        val version = payload?.optString("version").orEmpty()
        val downloadPath = payload?.optString("download_url").orEmpty()
        val checksum = payload?.optString("checksum").orEmpty()
        if (!VERSION_PATTERN.matches(version) || downloadPath != "/api/updates/$version/download") {
            failUpdate(baseUrl, deviceId, commandId, version, "Aktualizace nemá platnou verzi nebo adresu.")
            return
        }
        if (!CHECKSUM_PATTERN.matches(checksum)) {
            failUpdate(baseUrl, deviceId, commandId, version, "Aktualizace nemá platný SHA-256 kontrolní součet.")
            return
        }
        val updateStateSaved = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_UPDATE_IN_PROGRESS, true)
            .putBoolean(PREF_UPDATE_REBOOT_REQUESTED, false)
            .putString(PREF_UPDATE_BASE_URL, baseUrl)
            .putString(PREF_UPDATE_DEVICE_ID, deviceId)
            .putString(PREF_UPDATE_COMMAND_ID, commandId)
            .putString(PREF_UPDATE_VERSION, version)
            .commit()
        if (!updateStateSaved) {
            failUpdate(baseUrl, deviceId, commandId, version, "Stav aktualizace se nepodařilo bezpečně uložit.")
            return
        }
        publishUpdateProgress(commandId, version, 0, "Připravuji aktualizaci…", true)
        launchUpdateProgress(commandId, version)
        if (!updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) {
            failUpdate(baseUrl, deviceId, commandId, version, "Backend nepotvrdil zahájení aktualizace.")
            return
        }
        val apkFile = File.createTempFile("orbit-agent-", ".apk", cacheDir)
        try {
            val downloadUrl = baseUrl.trimEnd('/') + downloadPath
            downloadApk(downloadUrl, apkFile) { progress, indeterminate ->
                publishUpdateProgress(
                    commandId,
                    version,
                    progress,
                    "Stahuji Orbit Agent $version…",
                    indeterminate,
                )
            }
            publishUpdateProgress(commandId, version, 72, "Ověřuji stažený balíček…", false)
            if (sha256(apkFile) != checksum.lowercase()) {
                throw IOException("Kontrolní součet APK nesouhlasí.")
            }
            installApk(apkFile, commandId, version)
        } catch (error: Exception) {
            Log.w("OrbitQuest", "Aktualizaci Orbit Agenta se nepodařilo nainstalovat.", error)
            failUpdate(baseUrl, deviceId, commandId, version, error.message ?: "Aktualizace selhala.")
        } finally {
            apkFile.delete()
        }
    }

    private fun launchUpdateProgress(commandId: String, version: String) {
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SHOW_UPDATE_PROGRESS
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_UPDATE_COMMAND_ID, commandId)
                putExtra(EXTRA_UPDATE_VERSION, version)
            })
        } catch (error: Exception) {
            Log.w("OrbitQuest", "Obrazovku průběhu aktualizace se nepodařilo otevřít.", error)
        }
    }

    private fun publishUpdateProgress(
        commandId: String,
        version: String,
        progress: Int,
        message: String,
        indeterminate: Boolean,
    ) {
        publishUpdateProgress(this, commandId, version, progress, message, indeterminate)
    }

    private fun failUpdate(
        baseUrl: String,
        deviceId: String,
        commandId: String,
        version: String,
        message: String,
    ) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_UPDATE_IN_PROGRESS, false)
            .putBoolean(PREF_UPDATE_REBOOT_REQUESTED, false)
            .commit()
        publishUpdateProgress(commandId, version, 0, message, false)
        updateCommand(baseUrl, deviceId, commandId, "failed", message)
    }

    private fun downloadApk(
        downloadUrl: String,
        destination: File,
        onProgress: (Int, Boolean) -> Unit,
    ) {
        val connection = (URI(downloadUrl).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            if (connection.responseCode !in 200..299) throw IOException("Stažení APK selhalo: HTTP ${connection.responseCode}")
            val expectedSize = connection.contentLengthLong
            var downloadedSize = 0L
            var lastReportedProgress = -1
            connection.inputStream.use { input ->
                destination.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var read = input.read(buffer)
                    while (read >= 0) {
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            downloadedSize += read
                            if (expectedSize > 0) {
                                val progress = (downloadedSize * 70 / expectedSize).toInt().coerceIn(0, 70)
                                if (progress != lastReportedProgress) {
                                    lastReportedProgress = progress
                                    onProgress(progress, false)
                                }
                            }
                        }
                        read = input.read(buffer)
                    }
                }
            }
            if (expectedSize > 0 && downloadedSize != expectedSize) {
                throw IOException("Stažení APK nebylo úplné.")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read = input.read(buffer)
            while (read >= 0) {
                if (read > 0) digest.update(buffer, 0, read)
                read = input.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun installApk(apkFile: File, commandId: String, version: String) {
        val packageInstaller = packageManager.packageInstaller
        val session = packageInstaller.openSession(
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(packageName)
                },
            ),
        )
        val action = "${packageName}.UPDATE_${UUID.randomUUID()}"
        try {
            session.openWrite("base.apk", 0, apkFile.length()).use { output ->
                val totalSize = apkFile.length()
                var copiedSize = 0L
                var lastReportedProgress = -1
                apkFile.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read = input.read(buffer)
                    while (read >= 0) {
                        if (read > 0) {
                            output.write(buffer, 0, read)
                            copiedSize += read
                            val progress = (72 + copiedSize * 16 / totalSize).toInt().coerceIn(72, 88)
                            if (progress != lastReportedProgress) {
                                lastReportedProgress = progress
                                publishUpdateProgress(commandId, version, progress, "Připravuji instalaci…", false)
                            }
                        }
                        read = input.read(buffer)
                    }
                }
                session.fsync(output)
            }
            publishUpdateProgress(commandId, version, 90, "Instaluji aktualizaci…", true)
            session.commit(
                PendingIntent.getBroadcast(
                    this,
                    0,
                    Intent(this, UpdateInstallStatusReceiver::class.java).setAction(action),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                ).intentSender,
            )
        } finally {
            session.close()
        }
    }

    private fun launchApp(baseUrl: String, deviceId: String, commandId: String, command: JSONObject) {
        val packageName = command.optJSONObject("payload")?.optString("package_name").orEmpty()
        if (packageName.isBlank()) {
            updateCommand(baseUrl, deviceId, commandId, "failed", "Příkaz neobsahuje package name aplikace.")
            return
        }
        val applicationInfo = packageManager.getApplicationInfo(packageName, 0)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0) {
            updateCommand(baseUrl, deviceId, commandId, "failed", "Systémovou aplikaci nelze spustit z tohoto tlačítka.")
            return
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: throw IllegalArgumentException("Aplikace nemá dostupnou launcher aktivitu.")
        if (!updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) return
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        startActivity(launchIntent)
        updateCommand(baseUrl, deviceId, commandId, "completed", null)
    }

    private fun forceStopCurrentApp(baseUrl: String, deviceId: String, commandId: String, command: JSONObject) {
        val requestedPackageName = command.optJSONObject("payload")?.optString("package_name").orEmpty()
        val packageName = requestedPackageName.ifBlank { readForegroundPackage().orEmpty() }
        if (packageName.isBlank() || packageName == applicationContext.packageName || packageName in PROTECTED_PACKAGES) {
            updateCommand(baseUrl, deviceId, commandId, "failed", "Aktivní aplikaci se nepodařilo zjistit.")
            return
        }
        if (!updateCommand(baseUrl, deviceId, commandId, "acknowledged", null)) return
        getSystemService(ActivityManager::class.java)?.killBackgroundProcesses(packageName)
        startActivity(Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
        updateCommand(baseUrl, deviceId, commandId, "completed", null)
    }

    private fun readForegroundPackage(): String? {
        return try {
            getSystemService(ActivityManager::class.java)
                ?.getRunningTasks(1)
                ?.firstOrNull()
                ?.topActivity
                ?.packageName
                ?: readForegroundPackageFromUsageStats()
        } catch (error: SecurityException) {
            Log.w("OrbitQuest", "Aktivní aplikaci nelze zjistit přes ActivityManager.", error)
            readForegroundPackageFromUsageStats()
        }
    }

    private fun readForegroundPackageFromUsageStats(): String? {
        val usageStatsManager = getSystemService(UsageStatsManager::class.java) ?: return null
        val endTime = System.currentTimeMillis()
        val events = usageStatsManager.queryEvents(endTime - 60_000L, endTime)
        val event = UsageEvents.Event()
        var foregroundPackage: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                foregroundPackage = event.packageName
            }
        }
        return foregroundPackage
    }

    private fun dispatchKioskCommand(action: String, baseUrl: String, deviceId: String, commandId: String) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            this.action = action
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_COMMAND_BASE_URL, baseUrl)
            putExtra(MainActivity.EXTRA_COMMAND_DEVICE_ID, deviceId)
            putExtra(MainActivity.EXTRA_COMMAND_ID, commandId)
        })
    }

    private fun updateCommand(
        baseUrl: String,
        deviceId: String,
        commandId: String,
        commandStatus: String,
        errorMessage: String?,
    ): Boolean = patchCommand(this, baseUrl, deviceId, commandId, commandStatus, errorMessage)
}