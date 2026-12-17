package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.TimeUnit

object MessageStatus {
    const val QUEUED_RETRY = 0     // Loading cycle (retrying every 5 min)
    const val SENT_TO_CARRIER = 1  // First-half tick (submitted to carrier)
    const val DISPATCHED = 2       // First-full tick (dispatched to recipient)
    const val DELIVERED = 3        // Second-half tick (delivered to handset)
    const val READ = 4             // Second-full tick (read / replied)
}

data class ChatMessage(
    val sender: String,
    val body: String,
    val isIncoming: Boolean,
    val timestamp: Long,
    val hasMedia: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val status: Int = MessageStatus.DISPATCHED,
    val quotedText: String? = null,
    val subscriptionId: Int = -1
)

data class SmsGroup(
    val id: String,
    val name: String,
    val messageTemplate: String,
    val recipients: MutableList<String>,
    val monthlyEnabled: Boolean = true
)

object MessageStore {
    private const val PREFS = "smartcomm_prefs"
    private const val PREFS_DELETED = "smartcomm_deleted_threads"
    private val gson = Gson()

    @Synchronized
    fun saveAllMessages(context: Context, list: List<ChatMessage>) {
        val encrypted = SecurityVault.encryptStrict(gson.toJson(list)) ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("messages", encrypted).apply()
    }

    @Synchronized
    fun saveMessage(context: Context, msg: ChatMessage) {
        val list = getMessages(context).toMutableList()
        list.removeAll { it.id == msg.id }
        list.add(0, msg)
        list.sortByDescending { it.timestamp }
        saveAllMessages(context, list.take(400))
    }

    @Synchronized
    fun getMessages(context: Context): List<ChatMessage> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("messages", null) ?: return emptyList()
        val json = SecurityVault.decrypt(raw)
        if (json.isBlank()) return emptyList()
        return try {
            val type = object : TypeToken<List<ChatMessage>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun deleteConversation(context: Context, number: String) {
        val targetKey = ContactAndCallStore.normalizeNumber(number)
        val remaining = getMessages(context)
            .filter { ContactAndCallStore.normalizeNumber(it.sender) != targetKey }
        saveAllMessages(context, remaining)

        context.getSharedPreferences(PREFS_DELETED, Context.MODE_PRIVATE)
            .edit().putLong("del_$targetKey", System.currentTimeMillis()).apply()

        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS),
                null,
                null,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val addr = cursor.getString(1) ?: continue
                    if (ContactAndCallStore.normalizeNumber(addr) == targetKey) {
                        context.contentResolver.delete(
                            Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, id.toString()),
                            null,
                            null
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }

        MessageNotifications.cancelForContact(context, number)
        LocationHelper.stopLiveLocation(context, number)
        SmartRouter.cancelRetryIfNoPending(context)
        SmartRouter.notifyUi(context)
    }

    fun getDeletedTimestamp(context: Context, number: String): Long {
        val key = ContactAndCallStore.normalizeNumber(number)
        return context.getSharedPreferences(PREFS_DELETED, Context.MODE_PRIVATE)
            .getLong("del_$key", 0L)
    }

    fun getLastIncomingSubIdForContact(context: Context, number: String): Int {
        val key = ContactAndCallStore.normalizeNumber(number)
        return getMessages(context)
            .firstOrNull {
                it.isIncoming &&
                    ContactAndCallStore.normalizeNumber(it.sender) == key &&
                    it.subscriptionId > 0
            }?.subscriptionId ?: -1
    }

    @Synchronized
    fun updateMessageStatus(context: Context, msgId: String, newStatus: Int) {
        val list = getMessages(context).toMutableList()
        val idx = list.indexOfFirst { it.id == msgId }
        if (idx >= 0) {
            val current = list[idx]
            if (newStatus == MessageStatus.QUEUED_RETRY || newStatus > current.status) {
                list[idx] = current.copy(status = newStatus)
                saveAllMessages(context, list)
            }
        }
    }

    @Synchronized
    fun markOutgoingAsReadForContact(context: Context, senderNumber: String) {
        val targetKey = ContactAndCallStore.normalizeNumber(senderNumber)
        val list = getMessages(context).toMutableList()
        var updated = false
        for (i in list.indices) {
            val m = list[i]
            if (!m.isIncoming &&
                ContactAndCallStore.normalizeNumber(m.sender) == targetKey &&
                m.status >= MessageStatus.DISPATCHED &&
                m.status < MessageStatus.READ
            ) {
                list[i] = m.copy(status = MessageStatus.READ)
                updated = true
            }
        }
        if (updated) saveAllMessages(context, list)
    }

    fun getThreads(context: Context): List<ContactThread> {
        val all = getMessages(context)
        val grouped = LinkedHashMap<String, MutableList<ChatMessage>>()
        for (msg in all) {
            val key = ContactAndCallStore.normalizeNumber(msg.sender)
            grouped.getOrPut(key) { mutableListOf() }.add(msg)
        }
        return grouped.map { (key, msgs) ->
            val latest = msgs.maxByOrNull { it.timestamp } ?: msgs.first()
            val displayName = ContactAndCallStore.resolveContactName(context, latest.sender)
            ContactThread(key, latest.sender, displayName, latest, msgs.size)
        }.sortedByDescending { it.lastMessage.timestamp }
    }

    fun getMessagesForContact(context: Context, number: String): List<ChatMessage> {
        val key = ContactAndCallStore.normalizeNumber(number)
        return getMessages(context)
            .filter { ContactAndCallStore.normalizeNumber(it.sender) == key }
            .sortedBy { it.timestamp }
    }

    @Synchronized
    fun saveGroups(context: Context, groups: List<SmsGroup>) {
        val encrypted = SecurityVault.encryptStrict(gson.toJson(groups)) ?: return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("groups", encrypted).apply()
    }

    @Synchronized
    fun getGroups(context: Context): MutableList<SmsGroup> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("groups", null) ?: return mutableListOf()
        val json = SecurityVault.decrypt(raw)
        if (json.isBlank()) return mutableListOf()
        return try {
            val type = object : TypeToken<MutableList<SmsGroup>>() {}.type
            gson.fromJson(json, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveCallerApi(context: Context, url: String, key: String): Boolean {
        val encUrl = SecurityVault.encryptStrict(url.trim()) ?: return false
        val encKey = SecurityVault.encryptStrict(key.trim()) ?: return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("caller_url", encUrl)
            .putString("caller_key", encKey)
            .apply()
        return true
    }

    fun getCallerApiUrl(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("caller_url", "") ?: ""
        return SecurityVault.decrypt(raw)
    }

    fun getCallerApiKey(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("caller_key", "") ?: ""
        return SecurityVault.decrypt(raw)
    }
}

object SmartRouter {
    private const val RETRY_WORK_NAME = "smartcomm_sms_retry_5m"

    fun sendMessage(
        context: Context,
        recipient: String,
        text: String,
        quotedText: String?,
        attachmentUri: Uri?,
        existingMsgId: String? = null,
        subscriptionId: Int = -1,
        attachmentMime: String? = null,
        attachmentLabel: String? = null
    ) {
        val effectiveSubId = if (subscriptionId > 0) {
            subscriptionId
        } else {
            SimManager.getSelectedSmsSubId(context)
        }

        val rawFormatted = if (!quotedText.isNullOrBlank()) {
            "Re: \"${quotedText.take(60)}\"\n$text"
        } else {
            text
        }

        val msgId = existingMsgId ?: UUID.randomUUID().toString()
        val timestamp = if (existingMsgId != null) {
            MessageStore.getMessages(context).firstOrNull { it.id == existingMsgId }?.timestamp
                ?: System.currentTimeMillis()
        } else {
            System.currentTimeMillis()
        }

        // In-app attachment handling over mobile data / Wi-Fi (never redirects to external apps)
        if (attachmentUri != null) {
            val resolvedMime = attachmentMime
                ?: context.contentResolver.getType(attachmentUri)
                ?: "*/*"
            val mediaType = when {
                resolvedMime.startsWith("image/") -> "photo"
                resolvedMime.startsWith("video/") -> "video"
                resolvedMime.startsWith("audio/") -> "audio"
                else -> "doc"
            }
            val fileName = AttachmentSheet.getDisplayName(context, attachmentUri)
            val cachedFile = MediaRelayHelper.cacheLocalCopy(context, attachmentUri, msgId, fileName)
            if (cachedFile == null) {
                postToast(context, "Could not read selected file")
                return
            }

            val localPayload = MediaRelayHelper.encodePayload(mediaType, fileName, "local", rawFormatted)
            MessageStore.saveMessage(
                context,
                ChatMessage(
                    sender = recipient,
                    body = localPayload,
                    isIncoming = false,
                    timestamp = timestamp,
                    hasMedia = true,
                    id = msgId,
                    status = MessageStatus.QUEUED_RETRY,
                    quotedText = quotedText,
                    subscriptionId = effectiveSubId
                )
            )
            notifyUi(context)

            uploadAndDispatchMedia(
                context = context.applicationContext,
                recipient = recipient,
                msgId = msgId,
                timestamp = timestamp,
                quotedText = quotedText,
                subId = effectiveSubId,
                mediaType = mediaType,
                fileName = fileName,
                mimeType = resolvedMime,
                caption = rawFormatted,
                cachedFile = cachedFile
            )
            return
        }

        dispatchSmsPayload(
            context = context,
            recipient = recipient,
            rawPayload = rawFormatted,
            quotedText = quotedText,
            msgId = msgId,
            timestamp = timestamp,
            hasMedia = MediaRelayHelper.isMediaMessage(rawFormatted),
            effectiveSubId = effectiveSubId
        )
    }

    fun retryMediaMessage(context: Context, msg: ChatMessage) {
        val parsed = MediaRelayHelper.parsePayload(msg.body)
        if (parsed == null) {