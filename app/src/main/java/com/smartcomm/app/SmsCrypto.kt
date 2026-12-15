package com.smartcomm.app

import android.content.Context
import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class SmsDisplayResult(
    val displayText: String,
    val isEncrypted: Boolean,
    val decryptedOk: Boolean
)

object SmsCrypto {
    const val PREFIX = "SC1:"
    private const val PREFS_E2EE = "smartcomm_e2ee_keys"
    private const val PBKDF2_ITERATIONS = 65536
    private const val SALT_LEN = 12
    private const val IV_LEN = 12

    fun isEncryptedPayload(body: String): Boolean = body.trim().startsWith(PREFIX)

    fun setPassphrase(context: Context, number: String, passphrase: String): Boolean {
        val clean = passphrase.trim()
        if (clean.length < 4) return false
        val encryptedPass = SecurityVault.encryptStrict(clean) ?: return false
        val key = ContactAndCallStore.normalizeNumber(number)
        context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
            .edit()
            .putString("pass_$key", encryptedPass)
            .putBoolean("enabled_$key", true)
            .apply()
        return true
    }

    fun getPassphrase(context: Context, number: String): String? {
        val key = ContactAndCallStore.normalizeNumber(number)
        val stored = context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
            .getString("pass_$key", null) ?: return null
        val plain = SecurityVault.decrypt(stored).trim()
        return plain.ifBlank { null }
    }

    fun isE2eeEnabled(context: Context, number: String): Boolean {
        val key = ContactAndCallStore.normalizeNumber(number)
        val prefs = context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
        return prefs.getBoolean("enabled_$key", false) && !getPassphrase(context, number).isNullOrBlank()
    }

    fun setE2eeEnabled(context: Context, number: String, enabled: Boolean) {
        val key = ContactAndCallStore.normalizeNumber(number)
        context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled_$key", enabled).apply()
    }

    fun clearE2ee(context: Context, number: String) {
        val key = ContactAndCallStore.normalizeNumber(number)
        context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
            .edit()
            .remove("pass_$key")
            .remove("enabled_$key")
            .apply()
    }

    fun encryptForSms(plainText: String, passphrase: String): String? {
        return try {
            val rng = SecureRandom()
            val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
            val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
            val secretKey = deriveKey(passphrase, salt)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

            val payload = ByteArray(SALT_LEN + IV_LEN + cipherBytes.size)
            System.arraycopy(salt, 0, payload, 0, SALT_LEN)
            System.arraycopy(iv, 0, payload, SALT_LEN, IV_LEN)
            System.arraycopy(cipherBytes, 0, payload, SALT_LEN + IV_LEN, cipherBytes.size)

            PREFIX + Base64.encodeToString(payload, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    fun decryptFromSms(payload: String, passphrase: String): String? {
        val trimmed = payload.trim()
        if (!trimmed.startsWith(PREFIX)) return null
        return try {
            val raw = Base64.decode(trimmed.removePrefix(PREFIX), Base64.NO_WRAP)
            if (raw.size <= SALT_LEN + IV_LEN + 16) return null

            val salt = raw.copyOfRange(0, SALT_LEN)
            val iv = raw.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
            val cipherBytes = raw.copyOfRange(SALT_LEN + IV_LEN, raw.size)
            val secretKey = deriveKey(passphrase, salt)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun resolveForDisplay(context: Context, contactNumber: String, rawBody: String): SmsDisplayResult {
        if (!isEncryptedPayload(rawBody)) {
            return SmsDisplayResult(rawBody, isEncrypted = false, decryptedOk = true)
        }
        val pass = getPassphrase(context, contactNumber)
        if (!pass.isNullOrBlank()) {
            val plain = decryptFromSms(rawBody, pass)
            if (plain != null) {
                return SmsDisplayResult(plain, isEncrypted = true, decryptedOk = true)
            }
        }
        return SmsDisplayResult(
            displayText = "Encrypted SmartComm message — tap E2EE in header to enter shared passphrase",
            isEncrypted = true,
            decryptedOk = false
        )
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        val bytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}