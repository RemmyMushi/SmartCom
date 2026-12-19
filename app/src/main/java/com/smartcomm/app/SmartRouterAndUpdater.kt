package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.workDataOf
import android.content.ContentValues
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
import java.util.concurrent.Executors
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
    private const val PREFS_DELETED_MSGS = "smartcomm_deleted_single_msgs"
    private const val PREFS_THREAD_META = "smartcomm_thread_meta"
    private val gson = Gson()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedMessages: List<ChatMessage>? = null

    @Volatile
    private var cachedGroups: List<SmsGroup>? = null

    @Volatile
    private var cachedDeletedMsgKeys: MutableSet<String>? = null

    @Volatile
    private var cachedCallerUrl: String? = null

    @Volatile
    private var cachedCallerKey: String? = null

    fun messageFingerprint(sender: String, timestamp: Long, body: String): String =
        "${ContactAndCallStore.normalizeNumber(sender)}_${timestamp / 3000}_${body.take(24)}"

    @Synchronized
    private fun getDeletedMsgKeys(context: Context): MutableSet<String> {
        cachedDeletedMsgKeys?.let { return it }
        val loaded = context.getSharedPreferences(PREFS_DELETED_MSGS, Context.MODE_PRIVATE)
            .getStringSet("keys", emptySet())
            ?.toMutableSet()
            ?: mutableSetOf()
        cachedDeletedMsgKeys = loaded
        return loaded
    }

    @Synchronized
    fun isMessageDeleted(context: Context, sender: String, timestamp: Long, body: String): Boolean {
        val fp = messageFingerprint(sender, timestamp, body)
        return getDeletedMsgKeys(context).contains(fp)
    }

    @Synchronized
    fun saveAllMessages(context: Context, list: List<ChatMessage>) {
        val snapshot = list.toList()
        cachedMessages = snapshot
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val encrypted = SecurityVault.encryptStrict(gson.toJson(snapshot)) ?: return@execute
            appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("messages", encrypted).apply()
        }
    }

    @Synchronized
    fun saveMessage(context: Context, msg: ChatMessage) {
        val list = getMessages(context).toMutableList()
        list.removeAll { it.id == msg.id }
        list.add(0, msg)
        list.sortByDescending { it.timestamp }
        saveAllMessages(context, list.take(1500))
    }

    @Synchronized
    fun getMessages(context: Context): List<ChatMessage> {
        cachedMessages?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("messages", null)
        if (raw == null) {
            cachedMessages = emptyList()
            return emptyList()
        }
        val json = SecurityVault.decrypt(raw)
        if (json.isBlank()) {
            cachedMessages = emptyList()
            return emptyList()
        }
        val parsed: List<ChatMessage> = try {
            val type = object : TypeToken<List<ChatMessage>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        cachedMessages = parsed
        return parsed
    }

    @Synchronized
    fun deleteSingleMessage(context: Context, msg: ChatMessage) {
        val remaining = getMessages(context).filter { it.id != msg.id }
        saveAllMessages(context, remaining)

        val keys = getDeletedMsgKeys(context)
        keys.add(messageFingerprint(msg.sender, msg.timestamp, msg.body))
        val trimmedKeys = if (keys.size > 500) {
            keys.toList().takeLast(500).toMutableSet()
        } else {
            keys
        }
        cachedDeletedMsgKeys = trimmedKeys
        val keysSnapshot = trimmedKeys.toSet()

        val appCtx = context.applicationContext
        val targetKey = ContactAndCallStore.normalizeNumber(msg.sender)
        ioExecutor.execute {
            appCtx.getSharedPreferences(PREFS_DELETED_MSGS, Context.MODE_PRIVATE)
                .edit().putStringSet("keys", keysSnapshot).apply()

            MediaRelayHelper.deleteCachedFilesForMessage(appCtx, msg.id)

            try {
                appCtx.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val addr = cursor.getString(1) ?: continue
                        val date = cursor.getLong(2)
                        val body = cursor.getString(3) ?: ""
                        if (ContactAndCallStore.normalizeNumber(addr) == targetKey &&
                            kotlin.math.abs(date - msg.timestamp) <= 15_000L &&
                            body == msg.body
                        ) {
                            appCtx.contentResolver.delete(
                                Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, id.toString()),
                                null,
                                null
                            )
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        SmartRouter.cancelRetryIfNoPending(context)
        SmartRouter.notifyUi(context)
    }

    @Synchronized
    fun deleteConversation(context: Context, number: String) {
        val targetKey = ContactAndCallStore.normalizeNumber(number)
        val allMsgs = getMessages(context)
        val toDeleteIds = allMsgs
            .filter { ContactAndCallStore.normalizeNumber(it.sender) == targetKey }
            .map { it.id }
        val remaining = allMsgs
            .filter { ContactAndCallStore.normalizeNumber(it.sender) != targetKey }
        saveAllMessages(context, remaining)

        context.getSharedPreferences(PREFS_DELETED, Context.MODE_PRIVATE)
            .edit().putLong("del_$targetKey", System.currentTimeMillis()).apply()

        val appCtx = context.applicationContext
        ioExecutor.execute {
            for (msgId in toDeleteIds) {
                MediaRelayHelper.deleteCachedFilesForMessage(appCtx, msgId)
            }
            try {
                appCtx.contentResolver.query(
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
                            appCtx.contentResolver.delete(
                                Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, id.toString()),
                                null,
                                null
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            }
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
        val snapshot = groups.map { it.copy(recipients = it.recipients.toMutableList()) }
        cachedGroups = snapshot
        val appCtx = context.applicationContext
        ioExecutor.execute {
            val encrypted = SecurityVault.encryptStrict(gson.toJson(snapshot)) ?: return@execute
            appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString("groups", encrypted).apply()
        }
    }

    @Synchronized
    fun getGroups(context: Context): MutableList<SmsGroup> {
        cachedGroups?.let { cached ->
            return cached.map { it.copy(recipients = it.recipients.toMutableList()) }.toMutableList()
        }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("groups", null)
        if (raw == null) {
            cachedGroups = emptyList()
            return mutableListOf()
        }
        val json = SecurityVault.decrypt(raw)
        if (json.isBlank()) {
            cachedGroups = emptyList()
            return mutableListOf()
        }
        val parsed: MutableList<SmsGroup> = try {
            val type = object : TypeToken<MutableList<SmsGroup>>() {}.type
            gson.fromJson(json, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
        cachedGroups = parsed.map { it.copy(recipients = it.recipients.toMutableList()) }
        return parsed
    }

    fun saveCallerApi(context: Context, url: String, key: String): Boolean {
        val cleanUrl = url.trim()
        val cleanKey = key.trim()
        val encUrl = SecurityVault.encryptStrict(cleanUrl) ?: return false
        val encKey = SecurityVault.encryptStrict(cleanKey) ?: return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("caller_url", encUrl)
            .putString("caller_key", encKey)
            .apply()
        cachedCallerUrl = cleanUrl
        cachedCallerKey = cleanKey
        return true
    }

    fun getCallerApiUrl(context: Context): String {
        cachedCallerUrl?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("caller_url", "") ?: ""
        val dec = SecurityVault.decrypt(raw)
        cachedCallerUrl = dec
        return dec
    }

    fun getCallerApiKey(context: Context): String {
        cachedCallerKey?.let { return it }
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("caller_key", "") ?: ""
        val dec = SecurityVault.decrypt(raw)
        cachedCallerKey = dec
        return dec
    }

    @Synchronized
    fun clearAllInMemoryCaches() {
        cachedMessages = null
        cachedGroups = null
        cachedDeletedMsgKeys = null
        cachedCallerUrl = null
        cachedCallerKey = null
    }

    // --- Read / Unread & Conversation Snooze State ---
    fun markThreadRead(context: Context, number: String) {
        val key = ContactAndCallStore.normalizeNumber(number)
        if (key.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
        val latestTs = getMessagesForContact(context, number).maxOfOrNull { it.timestamp } ?: System.currentTimeMillis()
        val readAt = maxOf(System.currentTimeMillis(), latestTs)
        prefs.edit()
            .putLong("read_at_$key", readAt)
            .putBoolean("force_unread_$key", false)
            .apply()
    }

    fun markThreadUnread(context: Context, number: String) {
        val key = ContactAndCallStore.normalizeNumber(number)
        if (key.isBlank()) return
        context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("force_unread_$key", true)
            .apply()
    }

    fun isThreadUnread(context: Context, thread: ContactThread): Boolean {
        val key = thread.normalizedKey
        val prefs = context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
        if (prefs.getBoolean("force_unread_$key", false)) return true
        val lastRead = prefs.getLong("read_at_$key", 0L)
        if (lastRead == 0L) {
            // Initialize baseline on first upgrade so old historical threads don't all flash unread at once;
            // only incoming messages newer than app session or explicitly marked unread show unread.
            return thread.lastMessage.isIncoming &&
                (System.currentTimeMillis() - thread.lastMessage.timestamp) < 24L * 60L * 60L * 1000L
        }
        return thread.lastMessage.isIncoming && thread.lastMessage.timestamp > lastRead
    }

    fun getUnreadIncomingCount(context: Context, thread: ContactThread): Int {
        val key = thread.normalizedKey
        val prefs = context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
        val forceUnread = prefs.getBoolean("force_unread_$key", false)
        val lastRead = prefs.getLong("read_at_$key", 0L)
        val newIncoming = if (lastRead > 0L) {
            getMessages(context).count {
                it.isIncoming &&
                    ContactAndCallStore.normalizeNumber(it.sender) == key &&
                    it.timestamp > lastRead
            }
        } else {
            if (isThreadUnread(context, thread)) 1 else 0
        }
        return when {
            newIncoming > 0 -> newIncoming
            forceUnread -> 1
            else -> 0
        }
    }

    fun getSnoozeUntil(context: Context, number: String): Long {
        val key = ContactAndCallStore.normalizeNumber(number)
        if (key.isBlank()) return 0L
        val prefs = context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
        val until = prefs.getLong("snooze_until_$key", 0L)
        return if (until > System.currentTimeMillis()) until else 0L
    }

    fun snoozeThread(context: Context, number: String, displayName: String, wakeAtMs: Long) {
        val key = ContactAndCallStore.normalizeNumber(number)
        if (key.isBlank()) return
        val delayMs = (wakeAtMs - System.currentTimeMillis()).coerceAtLeast(15_000L)
        context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
            .edit()
            .putLong("snooze_until_$key", wakeAtMs)
            .putBoolean("force_unread_$key", false)
            .putLong("read_at_$key", System.currentTimeMillis())
            .apply()

        val req = OneTimeWorkRequestBuilder<ConversationSnoozeWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf("number" to number, "name" to displayName))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "smartcomm_snooze_$key",
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun cancelSnooze(context: Context, number: String) {
        val key = ContactAndCallStore.normalizeNumber(number)
        if (key.isBlank()) return
        context.getSharedPreferences(PREFS_THREAD_META, Context.MODE_PRIVATE)
            .edit().remove("snooze_until_$key").apply()
        WorkManager.getInstance(context).cancelUniqueWork("smartcomm_snooze_$key")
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
                cachedFile = cachedFile,
                silent = false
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

    fun retryMediaMessage(context: Context, msg: ChatMessage, silent: Boolean = false) {
        val parsed = MediaRelayHelper.parsePayload(msg.body)
        if (parsed == null) {
            sendMessage(context, msg.sender, msg.body, null, null, msg.id, msg.subscriptionId)
            return
        }

        if (parsed.remoteUrl.startsWith("https://")) {
            dispatchSmsPayload(
                context = context,
                recipient = msg.sender,
                rawPayload = msg.body,
                quotedText = msg.quotedText,
                msgId = msg.id,
                timestamp = msg.timestamp,
                hasMedia = true,
                effectiveSubId = if (msg.subscriptionId > 0) msg.subscriptionId else SimManager.getSelectedSmsSubId(context)
            )
            return
        }

        val cachedFile = MediaRelayHelper.findCachedFile(context, msg.id, parsed.fileName)
        if (cachedFile == null) {
            if (!silent) {
                postToast(context, "Original attachment file is no longer in cache")
            }
            return
        }

        val mime = MediaRelayHelper.mimeForType(parsed.type, parsed.fileName)
        uploadAndDispatchMedia(
            context = context.applicationContext,
            recipient = msg.sender,
            msgId = msg.id,
            timestamp = msg.timestamp,
            quotedText = msg.quotedText,
            subId = if (msg.subscriptionId > 0) msg.subscriptionId else SimManager.getSelectedSmsSubId(context),
            mediaType = parsed.type,
            fileName = parsed.fileName,
            mimeType = mime,
            caption = parsed.caption,
            cachedFile = cachedFile,
            silent = silent
        )
    }

    private fun uploadAndDispatchMedia(
        context: Context,
        recipient: String,
        msgId: String,
        timestamp: Long,
        quotedText: String?,
        subId: Int,
        mediaType: String,
        fileName: String,
        mimeType: String,
        caption: String,
        cachedFile: File,
        silent: Boolean
    ) {
        Thread {
            if (!MediaRelayHelper.isRelayConfigured(context)) {
                if (!silent) {
                    postToast(context, "Attachment saved locally — waiting for media service.")
                }
                notifyUi(context)
                return@Thread
            }

            if (!MediaRelayHelper.isDataAvailable(context)) {
                scheduleRetryInFiveMinutes(context)
                if (!silent) {
                    postToast(context, "No internet data — queued to send automatically when data returns")
                }
                notifyUi(context)
                return@Thread
            }

            val remoteUrl = MediaRelayHelper.uploadFileOverData(context, cachedFile, mimeType, fileName)
            if (remoteUrl.isNullOrBlank()) {
                scheduleRetryInFiveMinutes(context)
                if (!silent) {
                    val detail = MediaRelayHelper.lastUploadError.ifBlank { "will retry automatically" }
                    postToast(context, "Upload paused ($detail)")
                }
                notifyUi(context)
                return@Thread
            }

            val remotePayload = MediaRelayHelper.encodePayload(mediaType, fileName, remoteUrl, caption)
            dispatchSmsPayload(
                context = context,
                recipient = recipient,
                rawPayload = remotePayload,
                quotedText = quotedText,
                msgId = msgId,
                timestamp = timestamp,
                hasMedia = true,
                effectiveSubId = subId
            )
        }.start()
    }

    private fun dispatchSmsPayload(
        context: Context,
        recipient: String,
        rawPayload: String,
        quotedText: String?,
        msgId: String,
        timestamp: Long,
        hasMedia: Boolean,
        effectiveSubId: Int
    ) {
        val bodyToSend = if (!SmsCrypto.isEncryptedPayload(rawPayload) &&
            SmsCrypto.isE2eeEnabled(context, recipient)
        ) {
            val passphrase = SmsCrypto.getPassphrase(context, recipient)
            val encryptedPayload = if (!passphrase.isNullOrBlank()) {
                SmsCrypto.encryptForSms(rawPayload, passphrase, timestamp)
            } else {
                null
            }
            if (encryptedPayload == null) {
                postToast(context, "E2EE encryption failed — message blocked (not sent in plaintext)")
                return
            }
            encryptedPayload
        } else {
            rawPayload
        }

        val airplaneOn = Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.AIRPLANE_MODE_ON,
            0
        ) != 0

        if (airplaneOn) {
            MessageStore.saveMessage(
                context,
                ChatMessage(
                    sender = recipient,
                    body = bodyToSend,
                    isIncoming = false,
                    timestamp = timestamp,
                    hasMedia = hasMedia,
                    id = msgId,
                    status = MessageStatus.QUEUED_RETRY,
                    quotedText = quotedText,
                    subscriptionId = effectiveSubId
                )
            )
            scheduleRetryInFiveMinutes(context)
            notifyUi(context)
            return
        }

        MessageStore.saveMessage(
            context,
            ChatMessage(
                sender = recipient,
                body = bodyToSend,
                isIncoming = false,
                timestamp = timestamp,
                hasMedia = hasMedia,
                id = msgId,
                status = MessageStatus.SENT_TO_CARRIER,
                quotedText = quotedText,
                subscriptionId = effectiveSubId
            )
        )
        notifyUi(context)

        try {
            val smsManager = SimManager.getSmsManagerForSubId(context, effectiveSubId)
            val parts = smsManager.divideMessage(bodyToSend)
            val sentIntents = ArrayList<PendingIntent>()
            val deliveryIntents = ArrayList<PendingIntent>()

            for (i in parts.indices) {
                val isLast = (i == parts.lastIndex)
                val sentIntent = Intent(context, SmsStatusReceiver::class.java).apply {
                    action = SmsStatusReceiver.ACTION_SMS_SENT
                    putExtra(SmsStatusReceiver.EXTRA_MSG_ID, msgId)
                    putExtra(SmsStatusReceiver.EXTRA_IS_LAST_PART, isLast)
                }
                val deliveryIntent = Intent(context, SmsStatusReceiver::class.java).apply {
                    action = SmsStatusReceiver.ACTION_SMS_DELIVERED
                    putExtra(SmsStatusReceiver.EXTRA_MSG_ID, msgId)
                    putExtra(SmsStatusReceiver.EXTRA_IS_LAST_PART, isLast)
                }
                val baseCode = (msgId.hashCode() and 0x0FFFFFFF) + i * 2
                sentIntents.add(
                    PendingIntent.getBroadcast(
                        context,
                        baseCode,
                        sentIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                deliveryIntents.add(
                    PendingIntent.getBroadcast(
                        context,
                        baseCode + 1,
                        deliveryIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }

            smsManager.sendMultipartTextMessage(
                recipient,
                null,
                parts,
                sentIntents,
                deliveryIntents
            )
            if (DeviceSetupGuard.isDefaultSmsApp(context)) {
                val appCtx = context.applicationContext
                Thread {
                    try {
                        val cv = ContentValues().apply {
                            put(Telephony.Sms.ADDRESS, recipient)
                            put(Telephony.Sms.BODY, bodyToSend)
                            put(Telephony.Sms.DATE, timestamp)
                            put(Telephony.Sms.READ, 1)
                            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                            if (effectiveSubId > 0) {
                                put(Telephony.Sms.SUBSCRIPTION_ID, effectiveSubId)
                            }
                        }
                        appCtx.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, cv)
                    } catch (_: Exception) {
                    }
                }.start()
            }
        } catch (_: Exception) {
            MessageStore.updateMessageStatus(context, msgId, MessageStatus.QUEUED_RETRY)
            scheduleRetryInFiveMinutes(context)
            notifyUi(context)
        }
    }

    private fun postToast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    fun scheduleRetryInFiveMinutes(context: Context) {
        val req = OneTimeWorkRequestBuilder<SmsRetryWorker>()
            .setInitialDelay(5, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            RETRY_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun cancelRetryIfNoPending(context: Context) {
        val hasPending = MessageStore.getMessages(context)
            .any {
                !it.isIncoming &&
                    it.status == MessageStatus.QUEUED_RETRY &&
                    (!it.hasMedia || MediaRelayHelper.isRelayConfigured(context))
            }
        if (!hasPending) {
            WorkManager.getInstance(context).cancelUniqueWork(RETRY_WORK_NAME)
        }
    }

    fun notifyUi(context: Context) {
        context.sendBroadcast(
            Intent("com.smartcomm.app.NEW_MESSAGE").setPackage(context.packageName)
        )
    }
}

class SmsRetryWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val pending = MessageStore.getMessages(applicationContext)
            .filter {
                !it.isIncoming &&
                    it.status == MessageStatus.QUEUED_RETRY &&
                    (!it.hasMedia || MediaRelayHelper.isRelayConfigured(applicationContext))
            }
        if (pending.isEmpty()) {
            SmartRouter.cancelRetryIfNoPending(applicationContext)
            return Result.success()
        }

        for (msg in pending) {
            if (msg.hasMedia) {
                SmartRouter.retryMediaMessage(applicationContext, msg, silent = true)
            } else {
                SmartRouter.sendMessage(
                    context = applicationContext,
                    recipient = msg.sender,
                    text = msg.body,
                    quotedText = null,
                    attachmentUri = null,
                    existingMsgId = msg.id,
                    subscriptionId = msg.subscriptionId
                )
            }
        }
        return Result.success()
    }
}

class GroupSchedulerWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val targetId = inputData.getString("group_id") ?: "ALL"
        val groups = MessageStore.getGroups(applicationContext)
        for (group in groups) {
            if (targetId == "ALL" && !group.monthlyEnabled) continue
            if (targetId != "ALL" && group.id != targetId) continue
            for (number in group.recipients) {
                try {
                    SmartRouter.sendMessage(applicationContext, number, group.messageTemplate, null, null)
                } catch (_: Exception) {
                }
            }
        }
        return Result.success()
    }
}

object ForceUpdater {
    const val CURRENT_VERSION = "2.5.5"
    private const val RELEASES_API = "https://api.github.com/repos/RemmyMushi/SmartCom/releases/latest"

    // Manual, optional update check — only runs when the user taps "Check for Updates"
    fun checkForForceUpdate(activity: Activity, showUpToDateToast: Boolean = false) {
        if (showUpToDateToast) {
            Toast.makeText(activity, "Checking for updates...", Toast.LENGTH_SHORT).show()
        }
        Thread {
            try {
                val conn = URL(RELEASES_API).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                if (conn.responseCode != 200) {
                    if (showUpToDateToast) {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "Could not check for updates right now", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@Thread
                }

                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val latestTag = json.optString("tag_name").removePrefix("v").trim()
                if (latestTag.isBlank() || !isNewerVersion(latestTag, CURRENT_VERSION)) {
                    if (showUpToDateToast) {
                        activity.runOnUiThread {
                            Toast.makeText(activity, "SmartComm v$CURRENT_VERSION is up to date", Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@Thread
                }

                val assets = json.optJSONArray("assets") ?: return@Thread
                var apkUrl = ""
                var shaUrl = ""
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name")
                    val dlUrl = asset.optString("browser_download_url")
                    if (name.endsWith(".apk")) apkUrl = dlUrl
                    if (name.endsWith(".sha256")) shaUrl = dlUrl
                }
                if (!isAllowedUpdateUrl(apkUrl)) return@Thread
                if (!isAllowedUpdateUrl(shaUrl)) {
                    showBlockedDialog(
                        activity,
                        "Update v$latestTag could not be verified and was blocked."
                    )
                    return@Thread
                }

                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AlertDialog.Builder(activity)
                            .setTitle("Update Available (v$latestTag)")
                            .setMessage("SmartComm v$latestTag is ready to install. You can update now or stay on v$CURRENT_VERSION.")
                            .setCancelable(true)
                            .setPositiveButton("Update Now") { _, _ ->
                                downloadVerifyAndInstall(activity, apkUrl, shaUrl)
                            }
                            .setNegativeButton("Later", null)
                            .show()
                    }
                }
            } catch (_: Exception) {
                if (showUpToDateToast) {
                    activity.runOnUiThread {
                        Toast.makeText(activity, "Check your internet connection and try again", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }.start()
    }

    private fun isNewerVersion(candidate: String, current: String): Boolean {
        val candParts = parseVersionParts(candidate)
        val currParts = parseVersionParts(current)
        if (candParts.isEmpty() || currParts.isEmpty()) return false
        val len = maxOf(candParts.size, currParts.size)
        for (i in 0 until len) {
            val c = candParts.getOrElse(i) { 0 }
            val cur = currParts.getOrElse(i) { 0 }
            if (c != cur) return c > cur
        }
        return false
    }

    private fun parseVersionParts(version: String): List<Int> {
        val clean = version.trim().removePrefix("v").substringBefore("-")
        val parts = clean.split(".")
        if (parts.isEmpty()) return emptyList()
        return parts.map { seg ->
            seg.takeWhile { it.isDigit() }.toIntOrNull() ?: return emptyList()
        }
    }

    private fun isAllowedUpdateUrl(url: String): Boolean {
        return url.startsWith("https://github.com/RemmyMushi/SmartCom/") ||
            url.startsWith("https://objects.githubusercontent.com/")
    }

    private fun downloadVerifyAndInstall(activity: Activity, apkUrl: String, shaUrl: String) {
        Toast.makeText(activity, "Downloading update...", Toast.LENGTH_LONG).show()
        Thread {
            val outFile = File(activity.externalCacheDir, "smartcomm-update.apk")
            try {
                if (!isAllowedUpdateUrl(shaUrl)) {
                    showBlockedDialog(activity, "Update integrity check unavailable. Update blocked.")
                    return@Thread
                }

                URL(apkUrl).openStream().use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }

                val expectedHash = URL(shaUrl).readText().trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                val actualHash = SecurityVault.sha256File(outFile)
                if (expectedHash.length != 64 || !expectedHash.equals(actualHash, ignoreCase = true)) {
                    outFile.delete()
                    showBlockedDialog(activity, "Update integrity verification failed. File deleted.")
                    return@Thread
                }

                if (!SecurityVault.verifyApkSignatureMatchesCurrent(activity, outFile)) {
                    outFile.delete()
                    showBlockedDialog(activity, "Signature mismatch. Update blocked.")
                    return@Thread
                }

                val apkUri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    outFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.runOnUiThread { activity.startActivity(installIntent) }
            } catch (e: Exception) {
                outFile.delete()
                activity.runOnUiThread {
                    Toast.makeText(activity, "Update failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun showBlockedDialog(activity: Activity, reason: String) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) {
                AlertDialog.Builder(activity)
                    .setTitle("Update Blocked")
                    .setMessage(reason)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }
}


class ConversationSnoozeWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val number = inputData.getString("number").orEmpty().trim()
        val name = inputData.getString("name").orEmpty().ifBlank { number }
        if (number.isBlank()) return Result.success()

        // Clear snooze & mark conversation Unread so it surfaces prominently in Messages
        MessageStore.cancelSnooze(applicationContext, number)
        MessageStore.markThreadUnread(applicationContext, number)
        SmartRouter.notifyUi(applicationContext)

        try {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val chId = "smartcomm_snooze_reminders"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "Snoozed Conversation Reminders", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val openChat = Intent(applicationContext, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_NUMBER, number)
                putExtra(ChatActivity.EXTRA_NAME, name)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = PendingIntent.getActivity(
                applicationContext,
                (number.hashCode() and 0x0FFFFFFF),
                openChat,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(applicationContext, chId)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("Reminder: $name")
                .setContentText("Your snoozed conversation is ready to review.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify((number.hashCode() and 0x0FFFFFFF) + 700, notif)
        } catch (_: Exception) {
        }
        return Result.success()
    }
}
