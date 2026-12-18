package com.smartcomm.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Base64
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class MediaPayload(
    val type: String,      // photo, video, audio, doc
    val fileName: String,
    val remoteUrl: String, // https://... or "local"
    val caption: String
)

object MediaRelayHelper {
    const val PREFIX = "SCM1|"
    private const val PREFS = "smartcomm_prefs"
    private const val MAX_UPLOAD_BYTES = 15L * 1024L * 1024L // 15 MB cap per attachment
    private val BUILD_MASK = byteArrayOf(0x53, 0x6D, 0x32, 0x35, 0x7A, 0x4B, 0x19, 0x61)

    @Volatile
    var lastUploadError: String = ""

    @Volatile
    private var cachedCustomUrl: String? = null

    @Volatile
    private var cachedCustomKey: String? = null

    private fun decodeBuildConfigSecret(encoded: String): String {
        if (encoded.isBlank()) return ""
        return try {
            val raw = Base64.decode(encoded, Base64.DEFAULT)
            val out = ByteArray(raw.size)
            for (i in raw.indices) {
                out[i] = (raw[i].toInt() xor BUILD_MASK[i % BUILD_MASK.size].toInt()).toByte()
            }
            String(out, Charsets.UTF_8).trim()
        } catch (_: Exception) {
            ""
        }
    }

    private val builtInUrlCache: String by lazy { decodeBuildConfigSecret(BuildConfig.DEFAULT_RELAY_URL_ENC) }
    private val builtInKeyCache: String by lazy { decodeBuildConfigSecret(BuildConfig.DEFAULT_RELAY_KEY_ENC) }

    private fun builtInRelayUrl(): String = builtInUrlCache
    private fun builtInRelayKey(): String = builtInKeyCache

    fun hasBuiltInRelay(): Boolean = builtInRelayUrl().startsWith("https://")

    fun saveRelayConfig(context: Context, url: String, apiKey: String): Boolean {
        val cleanUrl = url.trim()
        val cleanKey = apiKey.trim()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (cleanUrl.isBlank() && cleanKey.isBlank()) {
            prefs.edit().remove("media_relay_url").remove("media_relay_key").apply()
            cachedCustomUrl = ""
            cachedCustomKey = ""
            return true
        }
        val encUrl = SecurityVault.encryptStrict(cleanUrl) ?: return false
        val encKey = SecurityVault.encryptStrict(cleanKey) ?: return false
        prefs.edit()
            .putString("media_relay_url", encUrl)
            .putString("media_relay_key", encKey)
            .apply()
        cachedCustomUrl = cleanUrl
        cachedCustomKey = cleanKey
        return true
    }

    fun getCustomRelayUrl(context: Context): String {
        cachedCustomUrl?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("media_relay_url", "") ?: ""
        val dec = SecurityVault.decrypt(raw).trim()
        cachedCustomUrl = dec
        return dec
    }

    fun getCustomRelayKey(context: Context): String {
        cachedCustomKey?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("media_relay_key", "") ?: ""
        val dec = SecurityVault.decrypt(raw).trim()
        cachedCustomKey = dec
        return dec
    }

    // Automatically falls back to the built-in global relay so all users can send media out of the box
    fun getRelayUrl(context: Context): String {
        val custom = getCustomRelayUrl(context)
        return if (custom.startsWith("https://")) custom else builtInRelayUrl()
    }

    fun getRelayKey(context: Context): String {
        val customUrl = getCustomRelayUrl(context)
        val customKey = getCustomRelayKey(context)
        return if (customUrl.startsWith("https://")) customKey else builtInRelayKey()
    }

    fun isRelayConfigured(context: Context): Boolean =
        getRelayUrl(context).startsWith("https://")

    fun isDataAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    fun isMediaMessage(body: String): Boolean = body.trim().startsWith(PREFIX)

    fun encodePayload(type: String, fileName: String, remoteUrl: String, caption: String): String {
        val safeName = fileName.replace("|", "_").replace("\n", " ").trim().ifBlank { "file" }
        val safeUrl = remoteUrl.replace("|", "").trim().ifBlank { "local" }
        val base = "$PREFIX$type|$safeName|$safeUrl"
        val cleanCaption = caption.trim()
        return if (cleanCaption.isBlank()) base else "$base\n$cleanCaption"
    }

    fun parsePayload(body: String): MediaPayload? {
        val trimmed = body.trim()
        if (!trimmed.startsWith(PREFIX)) return null
        val firstLine = trimmed.substringBefore("\n")
        val caption = if (trimmed.contains("\n")) trimmed.substringAfter("\n").trim() else ""
        val parts = firstLine.removePrefix(PREFIX).split("|")
        if (parts.size < 3) return null
        return MediaPayload(
            type = parts[0].trim().lowercase(),
            fileName = parts[1].trim(),
            remoteUrl = parts[2].trim(),
            caption = caption
        )
    }

    fun mediaDir(context: Context): File {
        val base = context.externalCacheDir ?: context.cacheDir
        val dir = File(base, "smartcomm_media")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun cacheLocalCopy(context: Context, uri: Uri, msgId: String, fileName: String): File? {
        return try {
            val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(48).ifBlank { "attachment.bin" }
            val outFile = File(mediaDir(context), "${msgId}_$safe")
            context.contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: return null
            outFile
        } catch (_: Exception) {
            null
        }
    }

    fun findCachedFile(context: Context, msgId: String, fileName: String): File? {
        val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(48).ifBlank { "attachment.bin" }
        val exact = File(mediaDir(context), "${msgId}_$safe")
        if (exact.exists() && exact.length() > 0L) return exact
        val prefixMatch = mediaDir(context).listFiles()?.firstOrNull { it.name.startsWith("${msgId}_") }
        return if (prefixMatch != null && prefixMatch.length() > 0L) prefixMatch else null
    }

    fun deleteCachedFilesForMessage(context: Context, msgId: String) {
        try {
            mediaDir(context).listFiles()
                ?.filter { it.name.startsWith("${msgId}_") }
                ?.forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    fun uriForCachedFile(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun mimeForType(type: String, fileName: String): String {
        val lower = fileName.lowercase()
        return when (type) {
            "photo" -> if (lower.endsWith(".png")) "image/png" else "image/jpeg"
            "video" -> "video/*"
            "audio" -> "audio/*"
            else -> when {
                lower.endsWith(".pdf") -> "application/pdf"
                lower.endsWith(".doc") || lower.endsWith(".docx") -> "application/msword"
                lower.endsWith(".xls") || lower.endsWith(".xlsx") -> "application/vnd.ms-excel"
                lower.endsWith(".txt") -> "text/plain"
                else -> "*/*"
            }
        }
    }

    fun uploadFileOverData(
        context: Context,
        file: File,
        mimeType: String,
        fileName: String
    ): String? {
        val relayUrl = getRelayUrl(context)
        val relayKey = getRelayKey(context)
        if (!relayUrl.startsWith("https://")) {
            lastUploadError = "Media service not configured"
            return null
        }
        if (!isDataAvailable(context)) {
            lastUploadError = "No internet connection"
            return null
        }
        if (!file.exists() || file.length() <= 0L) {
            lastUploadError = "Attachment file unavailable"
            return null
        }
        if (file.length() > MAX_UPLOAD_BYTES) {
            lastUploadError = "File exceeds 15 MB limit"
            return null
        }

        return try {
            val conn = URL(relayUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Content-Type", mimeType)
            conn.setRequestProperty("X-File-Name", fileName)
            conn.setRequestProperty("X-Media-Id", UUID.randomUUID().toString())
            if (relayKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $relayKey")
                conn.setRequestProperty("X-API-Key", relayKey)
            }

            file.inputStream().use { input ->
                conn.outputStream.use { output ->
                    input.copyTo(output)
                }
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                lastUploadError = when (code) {
                    401, 403 -> "Server rejected key (HTTP $code)"
                    413 -> "File too large (HTTP 413)"
                    in 500..599 -> "Media server error (HTTP $code)"
                    else -> "Upload error (HTTP $code)"
                }
                return null
            }
            val responseText = conn.inputStream.bufferedReader().readText().trim()
            val returnedUrl = if (responseText.startsWith("{")) {
                val json = JSONObject(responseText)
                json.optString("url").ifBlank { json.optString("download_url") }.trim()
            } else {
                responseText
            }
            if (returnedUrl.startsWith("https://")) {
                lastUploadError = ""
                returnedUrl
            } else {
                lastUploadError = "Invalid server response"
                null
            }
        } catch (e: Exception) {
            lastUploadError = e.javaClass.simpleName
            null
        }
    }

    fun downloadFileOverData(
        context: Context,
        remoteUrl: String,
        msgId: String,
        fileName: String,
        onComplete: (File?) -> Unit
    ) {
        if (!remoteUrl.startsWith("https://") || !isDataAvailable(context)) {
            onComplete(null)
            return
        }

        val existing = findCachedFile(context, msgId, fileName)
        if (existing != null) {
            onComplete(existing)
            return
        }

        val relayKey = getRelayKey(context)
        Thread {
            val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(48).ifBlank { "attachment.bin" }
            val outFile = File(mediaDir(context), "${msgId}_$safe")
            try {
                val conn = URL(remoteUrl).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 12_000
                conn.readTimeout = 25_000
                if (relayKey.isNotBlank()) {
                    conn.setRequestProperty("Authorization", "Bearer $relayKey")
                    conn.setRequestProperty("X-API-Key", relayKey)
                }
                if (conn.responseCode !in 200..299) {
                    outFile.delete()
                    onComplete(null)
                    return@Thread
                }
                conn.inputStream.use { input ->
                    outFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                onComplete(if (outFile.length() > 0L) outFile else null)
            } catch (_: Exception) {
                outFile.delete()
                onComplete(null)
            }
        }.start()
    }
}
