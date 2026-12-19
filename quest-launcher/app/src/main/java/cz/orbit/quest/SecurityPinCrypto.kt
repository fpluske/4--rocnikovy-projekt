package cz.orbit.quest

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

object SecurityPinCrypto {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val RSA_KEY_ALIAS = "orbit_security_pin_rsa_v2"
    private const val LEGACY_RSA_KEY_ALIAS = "orbit_security_pin_rsa"
    private const val AES_KEY_ALIAS = "orbit_security_pin_aes"
    private const val PIN_CIPHERTEXT = "security_pin_ciphertext"
    private const val PIN_IV = "security_pin_iv"
    private const val FAILED_ATTEMPTS = "security_pin_failed_attempts"
    private const val LOCKED_UNTIL = "security_pin_locked_until"
    private const val MAX_FAILED_ATTEMPTS = 5
    private const val LOCKOUT_DURATION_MS = 15 * 60 * 1000L

    fun publicKey(): String {
        val keyStore = keyStore()
        val publicKey = keyStore.getCertificate(RSA_KEY_ALIAS)?.publicKey ?: generateRsaKeyPair().public
        return Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
    }

    fun decryptChallenge(encryptedNonce: String): String {
        val nonce = decryptWithDeviceKey(Base64.decode(encryptedNonce, Base64.DEFAULT))
            .toString(Charsets.UTF_8)
        require(nonce.matches(Regex("[A-Za-z0-9_-]{32,64}"))) { "Server poslal neplatnou výzvu." }
        return nonce
    }

    fun hasPin(context: Context): Boolean {
        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        return preferences.contains(PIN_CIPHERTEXT) && preferences.contains(PIN_IV)
    }

    fun storeEncryptedPin(context: Context, encryptedPin: String) {
        val pin = decryptWithDeviceKey(Base64.decode(encryptedPin, Base64.DEFAULT)).toString(Charsets.UTF_8)
        require(pin.matches(Regex("\\d{6}"))) { "Server poslal neplatný bezpečnostní PIN." }
        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        if (preferences.contains(PIN_CIPHERTEXT) && readPin(context) == pin) return

        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
        aesCipher.init(Cipher.ENCRYPT_MODE, getOrCreateAesKey())
        preferences.edit()
            .putString(PIN_CIPHERTEXT, Base64.encodeToString(aesCipher.doFinal(pin.toByteArray()), Base64.NO_WRAP))
            .putString(PIN_IV, Base64.encodeToString(aesCipher.iv, Base64.NO_WRAP))
            .putInt(FAILED_ATTEMPTS, 0)
            .remove(LOCKED_UNTIL)
            .apply()
    }

    fun readPin(context: Context): String {
        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val ciphertext = preferences.getString(PIN_CIPHERTEXT, null)
            ?: throw IllegalStateException("Headset nemá uložený bezpečnostní PIN.")
        val iv = preferences.getString(PIN_IV, null)
            ?: throw IllegalStateException("Uložený bezpečnostní PIN není úplný.")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateAesKey(),
            GCMParameterSpec(128, Base64.decode(iv, Base64.DEFAULT)),
        )
        val pin = cipher.doFinal(Base64.decode(ciphertext, Base64.DEFAULT)).toString(Charsets.UTF_8)
        require(pin.matches(Regex("\\d{6}"))) { "Uložený bezpečnostní PIN nemá platný formát." }
        return pin
    }

    fun lockoutRemainingMs(context: Context, now: Long = System.currentTimeMillis()): Long {
        val lockedUntil = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
            .getLong(LOCKED_UNTIL, 0L)
        return (lockedUntil - now).coerceAtLeast(0L)
    }

    fun recordFailedAttempt(context: Context, now: Long = System.currentTimeMillis()) {
        val preferences = context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE)
        val attempts = preferences.getInt(FAILED_ATTEMPTS, 0) + 1
        val editor = preferences.edit().putInt(FAILED_ATTEMPTS, attempts)
        if (attempts >= MAX_FAILED_ATTEMPTS) {
            editor.putLong(LOCKED_UNTIL, now + LOCKOUT_DURATION_MS)
                .putInt(FAILED_ATTEMPTS, 0)
        }
        editor.apply()
    }

    fun clearFailedAttempts(context: Context) {
        context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).edit()
            .putInt(FAILED_ATTEMPTS, 0)
            .remove(LOCKED_UNTIL)
            .apply()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun decryptWithDeviceKey(ciphertext: ByteArray): ByteArray {
        val keyStore = keyStore()
        var decryptionError: GeneralSecurityException? = null
        // Some Android Keystore implementations support only SHA-1 for OAEP's MGF1 digest.
        return listOf(RSA_KEY_ALIAS, LEGACY_RSA_KEY_ALIAS).firstNotNullOfOrNull { alias ->
            val privateKey = keyStore.getKey(alias, null) as? PrivateKey ?: return@firstNotNullOfOrNull null
            listOf(MGF1ParameterSpec.SHA256, MGF1ParameterSpec.SHA1).firstNotNullOfOrNull { mgf1Digest ->
                try {
                    val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        privateKey,
                        OAEPParameterSpec(
                            "SHA-256",
                            "MGF1",
                            mgf1Digest,
                            PSource.PSpecified.DEFAULT,
                        ),
                    )
                    cipher.doFinal(ciphertext)
                } catch (error: GeneralSecurityException) {
                    decryptionError = error
                    null
                }
            }
        } ?: throw (decryptionError ?: IllegalStateException("Klíč headsetu pro dešifrování chybí."))
    }

    private fun generateRsaKeyPair(): java.security.KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA", KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(
                RSA_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(2048)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return generator.generateKeyPair()
    }

    private fun getOrCreateAesKey(): SecretKey {
        val keyStore = keyStore()
        (keyStore.getKey(AES_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                AES_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
