package com.smartcomm.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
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

    fun saveRelayConfig(context: Context, url: String, apiKey: String): Boolean {
        val encUrl = SecurityVault.encryptStrict(url.trim()) ?: return false
        val encKey = SecurityVault.encryptStrict(apiKey.trim()) ?: return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("media_relay_url", encUrl)
            .putString("media_relay_key", encKey)
            .apply()
        return true
    }

    fun getRelayUrl(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("media_relay_url", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
    }

    fun getRelayKey(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("media_relay_key", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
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
        if (!relayUrl.startsWith("https://") || !isDataAvailable(context)) return null
        if (!file.exists() || file.length() <= 0L || file.length() > MAX_UPLOAD_BYTES) return null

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

            if (conn.responseCode !in 200..299) return null
            val responseText = conn.inputStream.bufferedReader().readText().trim()
            val returnedUrl = if (responseText.startsWith("{")) {
                val json = JSONObject(responseText)
                json.optString("url").ifBlank { json.optString("download_url") }.trim()
            } else {
                responseText
            }
            if (returnedUrl.startsWith("https://")) returnedUrl else null
        } catch (_: Exception) {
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