package com.smartcomm.app

import android.content.Context
import android.util.Base64
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.Mac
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
    const val PREFIX_V1 = "SC1:"
    const val PREFIX_V2 = "SC2:"
    const val PREFIX = PREFIX_V2
    const val MIN_PASSPHRASE_LENGTH = 10

    private const val PREFS_E2EE = "smartcomm_e2ee_keys"
    private const val KEY_SEEN_REPLAYS = "seen_e2ee_replays"
    private const val MAX_SEEN_REPLAYS = 500

    private const val V1_ITERATIONS = 65_536
    private const val V2_ITERATIONS = 600_000
    private const val SALT_LEN = 12
    private const val IV_LEN = 12
    private const val V2_HEADER_LEN = 4 + 8 + SALT_LEN + IV_LEN // magic(4) + tsSec(8) + salt(12) + iv(12)

    private val V2_MAGIC = byteArrayOf('S'.code.toByte(), 'C'.code.toByte(), '2'.code.toByte(), 0)
    private val V2_MASTER_SALT = "SmartComm-SC2-MasterKDF-v2".toByteArray(Charsets.UTF_8)
    private val V2_MSG_INFO = "SmartComm-SC2-MsgKey".toByteArray(Charsets.UTF_8)

    // RAM-only caches wiped immediately whenever SmartComm locks
    private val masterKeyCache = ConcurrentHashMap<String, ByteArray>()
    private val decryptedCache = ConcurrentHashMap<String, SmsDisplayResult>()

    fun isEncryptedPayload(body: String): Boolean {
        val t = body.trim()
        return t.startsWith(PREFIX_V2) || t.startsWith(PREFIX_V1)
    }

    fun clearMemoryCache() {
        for (keyBytes in masterKeyCache.values) {
            keyBytes.fill(0)
        }
        masterKeyCache.clear()
        decryptedCache.clear()
    }

    fun setPassphrase(context: Context, number: String, passphrase: String): Boolean {
        val clean = passphrase.trim()
        if (clean.length < MIN_PASSPHRASE_LENGTH) return false
        val encryptedPass = SecurityVault.encryptStrict(clean) ?: return false
        val key = ContactAndCallStore.normalizeNumber(number)
        context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
            .edit()
            .putString("pass_$key", encryptedPass)
            .putBoolean("enabled_$key", true)
            .apply()
        clearMemoryCache()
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
        clearMemoryCache()
    }

    // Encrypts outgoing SMS as SC2: with 600k PBKDF2 master key, per-message HKDF key, and GCM AAD header
    fun encryptForSms(
        plainText: String,
        passphrase: String,
        timestampMs: Long = System.currentTimeMillis()
    ): String? {
        return try {
            val rng = SecureRandom()
            val msgSalt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
            val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
            val tsSec = timestampMs / 1000L

            val header = ByteBuffer.allocate(V2_HEADER_LEN)
                .put(V2_MAGIC)
                .putLong(tsSec)
                .put(msgSalt)
                .put(iv)
                .array()

            val masterKey = getOrDeriveMasterKeyV2(passphrase)
            val msgKey = deriveMessageKeyV2(masterKey, msgSalt)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, msgKey, GCMParameterSpec(128, iv))
            cipher.updateAAD(header)
            val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

            val payload = ByteArray(V2_HEADER_LEN + cipherBytes.size)
            System.arraycopy(header, 0, payload, 0, V2_HEADER_LEN)
            System.arraycopy(cipherBytes, 0, payload, V2_HEADER_LEN, cipherBytes.size)

            PREFIX_V2 + Base64.encodeToString(payload, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    // Supports SC2: (GCM AAD + 600k PBKDF2) and legacy SC1: (backward compatible)
    fun decryptFromSms(payload: String, passphrase: String): String? {
        val trimmed = payload.trim()
        return when {
            trimmed.startsWith(PREFIX_V2) -> decryptV2(trimmed, passphrase)
            trimmed.startsWith(PREFIX_V1) -> decryptV1(trimmed, passphrase)
            else -> null
        }
    }

    // Blocks duplicate incoming encrypted SMS replays using encrypted seen-digest storage
    @Synchronized
    fun checkAndRecordIncomingReplay(context: Context, sender: String, rawBody: String): Boolean {
        val trimmed = rawBody.trim()
        if (!isEncryptedPayload(trimmed)) return false

        val senderKey = ContactAndCallStore.normalizeNumber(sender)
        val digest = sha256Hex("$senderKey:$trimmed").take(32)

        val prefs = context.getSharedPreferences(PREFS_E2EE, Context.MODE_PRIVATE)
        val existingRaw = prefs.getString(KEY_SEEN_REPLAYS, null)
        val decrypted = if (!existingRaw.isNullOrBlank()) SecurityVault.decrypt(existingRaw) else ""
        val seen = if (decrypted.isBlank()) {
            mutableListOf()
        } else {
            decrypted.split("\n").filter { it.isNotBlank() }.toMutableList()
        }

        if (seen.contains(digest)) {
            return true
        }

        seen.add(digest)
        val trimmedList = if (seen.size > MAX_SEEN_REPLAYS) {
            seen.takeLast(MAX_SEEN_REPLAYS)
        } else {
            seen
        }
        SecurityVault.encryptStrict(trimmedList.joinToString("\n"))?.let { enc ->
            prefs.edit().putString(KEY_SEEN_REPLAYS, enc).apply()
        }
        return false
    }

    fun resolveForDisplay(context: Context, contactNumber: String, rawBody: String): SmsDisplayResult {
        if (!isEncryptedPayload(rawBody)) {
            return SmsDisplayResult(rawBody, isEncrypted = false, decryptedOk = true)
        }

        val cacheKey = "${ContactAndCallStore.normalizeNumber(contactNumber)}|${rawBody.trim()}"
        decryptedCache[cacheKey]?.let { return it }

        val pass = getPassphrase(context, contactNumber)
        if (!pass.isNullOrBlank()) {
            val plain = decryptFromSms(rawBody, pass)
            if (plain != null) {
                val res = SmsDisplayResult(plain, isEncrypted = true, decryptedOk = true)
                decryptedCache[cacheKey] = res
                return res
            }
        }

        return SmsDisplayResult(
            displayText = "Encrypted SmartComm message — tap E2EE in header to enter shared passphrase",
            isEncrypted = true,
            decryptedOk = false
        )
    }

    private fun decryptV2(trimmed: String, passphrase: String): String? {
        return try {
            val raw = Base64.decode(trimmed.removePrefix(PREFIX_V2), Base64.NO_WRAP)
            if (raw.size <= V2_HEADER_LEN + 16) return null

            for (i in V2_MAGIC.indices) {
                if (raw[i] != V2_MAGIC[i]) return null
            }

            val header = raw.copyOfRange(0, V2_HEADER_LEN)
            val msgSalt = raw.copyOfRange(12, 12 + SALT_LEN)
            val iv = raw.copyOfRange(12 + SALT_LEN, V2_HEADER_LEN)
            val cipherBytes = raw.copyOfRange(V2_HEADER_LEN, raw.size)

            val masterKey = getOrDeriveMasterKeyV2(passphrase)
            val msgKey = deriveMessageKeyV2(masterKey, msgSalt)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, msgKey, GCMParameterSpec(128, iv))
            cipher.updateAAD(header)
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptV1(trimmed: String, passphrase: String): String? {
        return try {
            val raw = Base64.decode(trimmed.removePrefix(PREFIX_V1), Base64.NO_WRAP)
            if (raw.size <= SALT_LEN + IV_LEN + 16) return null

            val salt = raw.copyOfRange(0, SALT_LEN)
            val iv = raw.copyOfRange(SALT_LEN, SALT_LEN + IV_LEN)
            val cipherBytes = raw.copyOfRange(SALT_LEN + IV_LEN, raw.size)

            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = PBEKeySpec(passphrase.toCharArray(), salt, V1_ITERATIONS, 256)
            val secretKey = SecretKeySpec(factory.generateSecret(spec).encoded, "AES")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrDeriveMasterKeyV2(passphrase: String): ByteArray {
        val passId = sha256Hex("kdf:$passphrase")
        masterKeyCache[passId]?.let { return it }

        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), V2_MASTER_SALT, V2_ITERATIONS, 256)
        val derived = factory.generateSecret(spec).encoded
        masterKeyCache[passId] = derived
        return derived
    }

    private fun deriveMessageKeyV2(masterKey: ByteArray, msgSalt: ByteArray): SecretKeySpec {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(masterKey, "HmacSHA256"))
        mac.update(msgSalt)
        mac.update(V2_MSG_INFO)
        return SecretKeySpec(mac.doFinal(), "AES")
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}