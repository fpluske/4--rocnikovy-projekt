package cz.orbit.setup

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject

class SetupActivity : Activity() {
    private val preferences by lazy { getSharedPreferences("orbit_setup", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val pollInFlight = AtomicBoolean(false)
    private lateinit var backendUrl: EditText
    private lateinit var deviceName: EditText
    private lateinit var status: TextView
    private lateinit var pairingPin: TextView
    private lateinit var pairButton: Button
    private lateinit var resetButton: Button
    private var resetInFlight = false
    private var remoteResetReceiverRegistered = false

    private val remoteResetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != RemoteResetReceiver.ACTION_REMOTE_RESET) return
            preferences.edit()
                .putBoolean("paired", false)
                .remove("pairing_id")
                .remove("device_id")
                .remove("pairing_nonce")
                .remove("pairing_pin")
                .apply()
            handler.removeCallbacks(pollTask)
            pairingPin.text = "----"
            status.text = if (intent.getBooleanExtra("server_removed", false)) {
                "Zařízení bylo odebráno ze serveru a jeho připojení bylo resetováno."
            } else {
                "Připojení bylo resetováno."
            }
            updateControls()
        }
    }

    private val pollTask = object : Runnable {
        override fun run() {
            pollPairingStatus()
            handler.postDelayed(this, 3_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 32)
        }
        root.addView(TextView(this).apply {
            text = "ORBIT SETUP"
            textSize = 14f
        })
        root.addView(TextView(this).apply {
            text = "Konfigurace agentové aplikace"
            textSize = 30f
            setPadding(0, 12, 0, 24)
        })
        backendUrl = input("URL backendu", "http://192.168.1.100:8000")
        backendUrl.setText(preferences.getString("backend_url", backendUrl.text.toString()))
        deviceName = input("Název headsetu", "Quest")
        deviceName.setText(preferences.getString("device_name", deviceName.text.toString()))
        root.addView(backendUrl)
        root.addView(deviceName)
        root.addView(TextView(this).apply {
            text = "PIN PRO PÁROVÁNÍ"
            setPadding(0, 28, 0, 4)
        })
        pairingPin = TextView(this).apply {
            text = preferences.getString("pairing_pin", "----")
            textSize = 42f
            setTextColor(0xff218c83.toInt())
        }
        root.addView(pairingPin)
        pairButton = Button(this).apply {
            text = "Spustit párování"
            setOnClickListener { startPairing() }
        }
        root.addView(pairButton)
        resetButton = Button(this).apply {
            text = "Resetovat připojení"
            setOnClickListener { promptResetPairing() }
        }
        root.addView(resetButton)
        status = TextView(this).apply {
            text = ""
            setPadding(0, 24, 0, 0)
        }
        root.addView(status)
        setContentView(root)
        status.text = when {
            preferences.getBoolean("paired", false) -> "Headset je spárovaný a agent běží."
            pendingPairingId() != null -> "Čekám na potvrzení PINu ve webu."
            else -> "Agent se nastaví po potvrzení párování."
        }
        updateControls()
    }

    override fun onStart() {
        super.onStart()
        val resetFilter = IntentFilter(RemoteResetReceiver.ACTION_REMOTE_RESET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(
                remoteResetReceiver,
                resetFilter,
                "cz.orbit.quest.permission.CONFIGURE_AGENT",
                null,
                Context.RECEIVER_EXPORTED,
            )
        } else {
            registerReceiver(remoteResetReceiver, resetFilter, "cz.orbit.quest.permission.CONFIGURE_AGENT", null)
        }
        remoteResetReceiverRegistered = true
        reconfigureAgentIfPaired()
        if (pendingPairingId() != null) {
            handler.removeCallbacks(pollTask)
            handler.post(pollTask)
        }
    }

    override fun onStop() {
        handler.removeCallbacks(pollTask)
        if (remoteResetReceiverRegistered) {
            unregisterReceiver(remoteResetReceiver)
            remoteResetReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollTask)
        super.onDestroy()
    }

    private fun startPairing() {
        val url = backendUrl.text.toString().trim().trimEnd('/')
        val name = deviceName.text.toString().trim()
        if (url.isBlank() || name.isBlank()) {
            status.text = "Vyplňte URL backendu a název headsetu."
            return
        }
        if (!url.startsWith("https://", ignoreCase = true)) {
            status.text = "Pro bezpečné párování a stažení PINu použijte HTTPS."
            return
        }
        val pin = (1000..9999).random().toString()
        val nonce = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        preferences.edit()
            .putString("backend_url", url)
            .putString("device_name", name)
            .putString("pairing_pin", pin)
            .putString("pairing_nonce", nonce)
            .remove("pairing_id")
            .putBoolean("paired", false)
            .apply()
        pairingPin.text = pin
        status.text = "Odesílám žádost o párování..."
        updateControls()
        thread {
            try {
                val publicKey = sendAgentAction("cz.orbit.quest.action.GET_SECURITY_PUBLIC_KEY")
                val response = request(
                    "POST",
                    "$url/api/pairing/discover",
                    JSONObject()
                        .put("name", name)
                        .put("serial_number", android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: UUID.randomUUID().toString())
                        .put("model", "Meta Quest 2")
                        .put("nonce", nonce)
                        .put("pin", pin)
                        .put("device_public_key", publicKey)
                        .toString(),
                )
                preferences.edit().putString("pairing_id", JSONObject(response).getString("id")).apply()
                runOnUiThread {
                    status.text = "Čekám na potvrzení PINu ve webu."
                    updateControls()
                    handler.removeCallbacks(pollTask)
                    handler.post(pollTask)
                }
            } catch (error: Exception) {
                runOnUiThread {
                    status.text = "Párování selhalo: ${error.message ?: "neznámá chyba"}"
                    updateControls()
                }
            }
        }
    }

    private fun pollPairingStatus() {
        val url = preferences.getString("backend_url", null) ?: return
        val pairingId = pendingPairingId() ?: return
        if (!pollInFlight.compareAndSet(false, true)) return
        thread {
            try {
                val pairing = JSONObject(request("GET", "$url/api/pairing/$pairingId", null))
                when (pairing.getString("status")) {
                    "confirmed" -> {
                        val securePin = JSONObject(
                            request("GET", "$url/api/pairing/$pairingId/security-pin", null),
                        ).getString("encrypted_pin")
                        sendAgentAction(
                            "cz.orbit.quest.action.STORE_SECURITY_PIN",
                            mapOf("encrypted_pin" to securePin),
                        )
                        markPaired(pairing.optString("device_id"))
                    }
                    "expired", "rejected" -> runOnUiThread {
                        preferences.edit().remove("pairing_id").apply()
                        status.text = "Párování vypršelo nebo bylo odmítnuto."
                        updateControls()
                    }
                }
            } catch (error: Exception) {
                runOnUiThread { status.text = "Zabezpečené párování selhalo: ${error.message ?: "neznámá chyba"}" }
            } finally {
                pollInFlight.set(false)
            }
        }
    }

    private fun markPaired(deviceId: String) {
        if (deviceId.isBlank()) return
        val url = preferences.getString("backend_url", null) ?: return
        val name = preferences.getString("device_name", null) ?: return
        preferences.edit()
            .putBoolean("paired", true)
            .putString("device_id", deviceId)
            .remove("pairing_id")
            .remove("pairing_nonce")
            .apply()
        sendAgentConfiguration(url, name, deviceId)
        runOnUiThread {
            handler.removeCallbacks(pollTask)
            status.text = "Headset je spárovaný a agent běží."
            updateControls()
        }
    }

    private fun promptResetPairing() {
        if (!preferences.getBoolean("paired", false)) {
            resetPairing(null)
            return
        }
        val pinInput = EditText(this).apply {
            hint = "6 číslic"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Reset připojení")
            .setMessage("Zadejte bezpečnostní PIN nastavený administrátorem.")
            .setView(pinInput)
            .setNegativeButton("Zrušit", null)
            .setPositiveButton("Resetovat") { _, _ ->
                resetPairing(pinInput.text.toString())
            }
            .create()
        dialog.show()
        pinInput.requestFocus()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun resetPairing(securityPin: String?) {
        if (resetInFlight) return
        resetInFlight = true
        resetButton.isEnabled = false
        handler.removeCallbacks(pollTask)
        status.text = "Ověřuji bezpečnostní PIN..."
        thread {
            try {
                val extras = securityPin?.let { mapOf("security_pin" to it) } ?: emptyMap()
                sendAgentAction("cz.orbit.quest.action.RESET", extras)
                runOnUiThread {
                    preferences.edit()
                        .putBoolean("paired", false)
                        .remove("pairing_id")
                        .remove("device_id")
                        .apply()
                    resetInFlight = false
                    status.text = "Připojení bylo resetováno."
                    pairingPin.text = "----"
                    updateControls()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    resetInFlight = false
                    status.text = error.message ?: "Reset připojení se nepodařil."
                    updateControls()
                }
            }
        }
    }

    private fun sendAgentAction(action: String, extras: Map<String, String> = emptyMap()): String {
        val resultLatch = CountDownLatch(1)
        var resultCode = Activity.RESULT_CANCELED
        var resultData: String? = null
        val intent = Intent().apply {
            component = ComponentName("cz.orbit.quest", "cz.orbit.quest.AgentConfigurationReceiver")
            this.action = action
            extras.forEach { (key, value) -> putExtra(key, value) }
        }
        sendOrderedBroadcast(
            intent,
            null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    resultCode = this.resultCode
                    resultData = this.resultData
                    resultLatch.countDown()
                }
            },
            Handler(Looper.getMainLooper()),
            Activity.RESULT_CANCELED,
            null,
            null,
        )
        if (!resultLatch.await(10, TimeUnit.SECONDS)) {
            throw IOException("Orbit Agent neodpověděl na zabezpečený požadavek.")
        }
        if (resultCode != Activity.RESULT_OK) {
            throw IllegalStateException(resultData ?: "Orbit Agent požadavek odmítl.")
        }
        return resultData.orEmpty()
    }

    private fun sendAgentConfiguration(url: String, name: String, deviceId: String) {
        sendBroadcast(Intent().apply {
            component = ComponentName("cz.orbit.quest", "cz.orbit.quest.AgentConfigurationReceiver")
            action = "cz.orbit.quest.action.CONFIGURE"
            putExtra("backend_url", url)
            putExtra("device_name", name)
            putExtra("device_id", deviceId)
            putExtra("paired", true)
        })
    }

    private fun pendingPairingId() = preferences.getString("pairing_id", null)

    private fun reconfigureAgentIfPaired() {
        if (!preferences.getBoolean("paired", false)) return
        val url = preferences.getString("backend_url", null) ?: return
        val name = preferences.getString("device_name", null) ?: return
        val deviceId = preferences.getString("device_id", null) ?: return
        sendAgentConfiguration(url, name, deviceId)
    }

    private fun updateControls() {
        val paired = preferences.getBoolean("paired", false)
        val pending = pendingPairingId() != null
        backendUrl.isEnabled = !paired && !pending
        deviceName.isEnabled = !paired && !pending
        pairButton.isEnabled = !paired && !pending
        resetButton.isEnabled = !resetInFlight
    }

    private fun request(method: String, url: String, body: String?): String {
        val connection = (URI(url).toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            instanceFollowRedirects = false
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray()) }
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Backend vrátil HTTP $code.")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun input(hint: String, value: String) = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 16f
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 16, 0, 16)
    }
}