package cz.orbit.quest

import android.content.Context
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.security.GeneralSecurityException
import org.json.JSONException
import org.json.JSONObject

object DeviceDeregistration {
    fun request(context: Context): Boolean {
        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val backendUrl = preferences.getString("paired_backend_url", null)?.trimEnd('/').orEmpty()
        val deviceId = preferences.getString("paired_device_id", null).orEmpty()
        if (backendUrl.isBlank() || deviceId.isBlank()) return false
        if (!backendUrl.startsWith("https://", ignoreCase = true)) {
            Log.w("OrbitQuest", "Odebrání headsetu ze serveru vyžaduje HTTPS.")
            return false
        }

        return try {
            val challengeConnection = (URI(
                "$backendUrl/api/devices/$deviceId/deregistration-challenge",
            ).toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 3_000
                instanceFollowRedirects = false
            }
            val challengeResponse = try {
                val responseCode = challengeConnection.responseCode
                if (responseCode !in 200..299) {
                    Log.w("OrbitQuest", "Server odmítl výzvu k odebrání headsetu (HTTP $responseCode).")
                    return false
                }
                JSONObject(challengeConnection.inputStream.bufferedReader().use { it.readText() })
            } finally {
                challengeConnection.disconnect()
            }
            val challengeToken = challengeResponse.getString("challenge_token")
            val nonce = SecurityPinCrypto.decryptChallenge(challengeResponse.getString("encrypted_nonce"))
            val connection = (URI("$backendUrl/api/devices/$deviceId/deregister").toURL()
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3_000
                readTimeout = 3_000
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            val payload = JSONObject()
                .put("challenge_token", challengeToken)
                .put("nonce", nonce)
            val responseCode = try {
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                connection.responseCode
            } finally {
                connection.disconnect()
            }
            if (responseCode in 200..299 || responseCode == 404) {
                true
            } else {
                Log.w("OrbitQuest", "Backend odmítl odebrání headsetu (HTTP $responseCode).")
                false
            }
        } catch (error: URISyntaxException) {
            Log.w("OrbitQuest", "URL backendu pro odebrání headsetu není platná.", error)
            false
        } catch (error: IOException) {
            Log.w("OrbitQuest", "Žádost o odebrání headsetu se nepodařilo odeslat.", error)
            false
        } catch (error: GeneralSecurityException) {
            Log.w("OrbitQuest", "Výzvu k odebrání headsetu nelze dešifrovat.", error)
            false
        } catch (error: JSONException) {
            Log.w("OrbitQuest", "Žádost o odebrání headsetu nelze sestavit.", error)
            false
        } catch (error: IllegalArgumentException) {
            Log.w("OrbitQuest", "Žádost o odebrání headsetu obsahuje neplatná data.", error)
            false
        } catch (error: IllegalStateException) {
            Log.w("OrbitQuest", "Připojení k backendu pro odebrání headsetu není připravené.", error)
            false
        } catch (error: SecurityException) {
            Log.w("OrbitQuest", "Přístup k serverové žádosti o odebrání headsetu byl odmítnut.", error)
            false
        }
    }
}
