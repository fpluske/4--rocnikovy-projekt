package cz.orbit.quest

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.security.GeneralSecurityException
import java.security.MessageDigest

class AgentConfigurationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val preferences = context.getSharedPreferences("orbit_quest", Context.MODE_PRIVATE)
        when (action) {
            "cz.orbit.quest.action.CONFIGURE" -> {
                val backendUrl = intent.getStringExtra("backend_url")?.trim()?.trimEnd('/') ?: return
                val deviceName = intent.getStringExtra("device_name")?.trim() ?: return
                if (backendUrl.isBlank() || deviceName.isBlank()) return
                val editor = preferences.edit().putString("device_name", deviceName)
                if (intent.getBooleanExtra("paired", false)) {
                    val deviceId = intent.getStringExtra("device_id")?.trim() ?: return
                    if (deviceId.isBlank()) return
                    editor.putString("paired_backend_url", backendUrl)
                        .putString("paired_device_id", deviceId)
                        .remove("pending_backend_url")
                        .remove("pending_pairing_id")
                } else {
                    editor.putString("pending_backend_url", backendUrl)
                }
                editor.apply()
                if (intent.getBooleanExtra("paired", false)) {
                    val serviceIntent = Intent(context, OrbitAgentService::class.java)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                }
            }
            "cz.orbit.quest.action.GET_SECURITY_PUBLIC_KEY" -> {
                try {
                    setResultCode(Activity.RESULT_OK)
                    setResultData(SecurityPinCrypto.publicKey())
                } catch (error: GeneralSecurityException) {
                    Log.e("OrbitQuest", "Klíč pro bezpečnostní PIN se nepodařilo načíst.", error)
                    setResultData("Klíč headsetu není dostupný.")
                }
            }
            "cz.orbit.quest.action.STORE_SECURITY_PIN" -> {
                val encryptedPin = intent.getStringExtra("encrypted_pin")
                if (encryptedPin.isNullOrBlank()) {
                    setResultData("Zašifrovaný PIN chybí.")
                    return
                }
                try {
                    SecurityPinCrypto.storeEncryptedPin(context, encryptedPin)
                    setResultCode(Activity.RESULT_OK)
                } catch (error: GeneralSecurityException) {
                    Log.e("OrbitQuest", "Bezpečnostní PIN nelze dešifrovat.", error)
                    setResultData("Bezpečnostní PIN nelze dešifrovat.")
                } catch (error: IllegalStateException) {
                    Log.e("OrbitQuest", "Bezpečnostní PIN nelze bezpečně uložit.", error)
                    setResultData(error.message)
                } catch (error: IllegalArgumentException) {
                    Log.e("OrbitQuest", "Odpověď s bezpečnostním PINem není platná.", error)
                    setResultData("Odpověď s bezpečnostním PINem není platná.")
                }
            }
            "cz.orbit.quest.action.RESET" -> {
                val paired = !preferences.getString("paired_backend_url", null).isNullOrBlank()
                if (paired) {
                    val remainingLockoutMs = SecurityPinCrypto.lockoutRemainingMs(context)
                    if (remainingLockoutMs > 0) {
                        setResultData("Další pokus bude možný za ${remainingLockoutMs / 60_000 + 1} min.")
                        return
                    }
                    val enteredPin = intent.getStringExtra("security_pin").orEmpty()
                    val configuredPin = try {
                        SecurityPinCrypto.readPin(context)
                    } catch (error: GeneralSecurityException) {
                        Log.e("OrbitQuest", "Uložený bezpečnostní PIN nelze přečíst.", error)
                        setResultData("Uložený bezpečnostní PIN nelze přečíst.")
                        return
                    } catch (error: IllegalStateException) {
                        setResultData("Headset nemá aktivní bezpečnostní PIN. Nejprve jej aktivujte v Orbit Agentu.")
                        return
                    } catch (error: IllegalArgumentException) {
                        Log.e("OrbitQuest", "Uložený bezpečnostní PIN nemá platný formát.", error)
                        setResultData("Uložený bezpečnostní PIN nemá platný formát.")
                        return
                    }
                    if (!MessageDigest.isEqual(enteredPin.toByteArray(), configuredPin.toByteArray())) {
                        SecurityPinCrypto.recordFailedAttempt(context)
                        setResultData(
                            if (SecurityPinCrypto.lockoutRemainingMs(context) > 0) {
                                "PIN není správný. Další pokus bude možný za 15 minut."
                            } else {
                                "PIN není správný."
                            },
                        )
                        return
                    }
                    SecurityPinCrypto.clearFailedAttempts(context)
                }
                context.stopService(Intent(context, OrbitAgentService::class.java))
                context.stopService(Intent(context, ScreenCaptureForegroundService::class.java))
                preferences.edit()
                    .remove("paired_backend_url")
                    .remove("paired_device_id")
                    .remove("security_pin_ciphertext")
                    .remove("security_pin_iv")
                    .remove("pending_backend_url")
                    .remove("pending_pairing_id")
                    .apply()
                setResultCode(Activity.RESULT_OK)
            }
        }
    }
}