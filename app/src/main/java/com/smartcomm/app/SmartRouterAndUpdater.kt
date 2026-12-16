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

        if (attachmentUri != null) {
            val resolvedMime = attachmentMime
                ?: context.contentResolver.getType(attachmentUri)
                ?: "*/*"
            val prefixTag = attachmentLabel ?: when {
                resolvedMime.startsWith("image/") -> "[Photo]"
                resolvedMime.startsWith("video/") -> "[Video]"
                resolvedMime.startsWith("audio/") -> "[Audio]"
                else -> "[Document]"
            }

            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = resolvedMime
                putExtra("address", recipient)
                putExtra("sms_body", rawFormatted)
                putExtra(Intent.EXTRA_TEXT, rawFormatted)
                putExtra(Intent.EXTRA_STREAM, attachmentUri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(sendIntent, "Send $prefixTag")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )

            val savedBody = if (rawFormatted.isBlank()) prefixTag else "$prefixTag $rawFormatted"
            MessageStore.saveMessage(
                context,
                ChatMessage(
                    sender = recipient,
                    body = savedBody,
                    isIncoming = false,
                    timestamp = timestamp,
                    hasMedia = true,
                    id = msgId,
                    status = MessageStatus.DISPATCHED,
                    quotedText = quotedText,
                    subscriptionId = effectiveSubId
                )
            )
            notifyUi(context)
            return
        }

        // SmartComm-to-SmartComm E2EE (SC2:): fail-closed, never falls back to plaintext
        val bodyToSend = if (!SmsCrypto.isEncryptedPayload(rawFormatted) &&
            SmsCrypto.isE2eeEnabled(context, recipient)
        ) {
            val passphrase = SmsCrypto.getPassphrase(context, recipient)
            val encryptedPayload = if (!passphrase.isNullOrBlank()) {
                SmsCrypto.encryptForSms(rawFormatted, passphrase, timestamp)
            } else {
                null
            }
            if (encryptedPayload == null) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(
                        context.applicationContext,
                        "E2EE encryption failed — message blocked (not sent in plaintext)",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return
            }
            encryptedPayload
        } else {
            rawFormatted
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
                    hasMedia = false,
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
                hasMedia = false,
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
        } catch (_: Exception) {
            MessageStore.updateMessageStatus(context, msgId, MessageStatus.QUEUED_RETRY)
            scheduleRetryInFiveMinutes(context)
            notifyUi(context)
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
            .any { !it.isIncoming && !it.hasMedia && it.status == MessageStatus.QUEUED_RETRY }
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
            .filter { !it.isIncoming && !it.hasMedia && it.status == MessageStatus.QUEUED_RETRY }
        if (pending.isEmpty()) {
            SmartRouter.cancelRetryIfNoPending(applicationContext)
            return Result.success()
        }

        for (msg in pending) {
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
    const val CURRENT_VERSION = "2.4.0"
    private const val RELEASES_API = "https://api.github.com/repos/RemmyMushi/SmartCom/releases/latest"

    fun checkForForceUpdate(activity: Activity, showUpToDateToast: Boolean = false) {
        Thread {
            try {
                val conn = URL(RELEASES_API).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                if (conn.responseCode != 200) return@Thread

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
                        "Release v$latestTag is missing its mandatory SHA-256 integrity file and was blocked for security."
                    )
                    return@Thread
                }

                activity.runOnUiThread {
                    if (!activity.isFinishing) {
                        AlertDialog.Builder(activity)
                            .setTitle("Mandatory Security Update (v$latestTag)")
                            .setMessage("A verified update for SmartComm is ready. Tap Update Now to verify its SHA-256 hash and release signature before installing.")
                            .setCancelable(false)
                            .setPositiveButton("Update Now") { _, _ ->
                                downloadVerifyAndInstall(activity, apkUrl, shaUrl)
                            }
                            .show()
                    }
                }
            } catch (_: Exception) {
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
        Toast.makeText(activity, "Downloading & verifying SmartComm update...", Toast.LENGTH_LONG).show()
        Thread {
            val outFile = File(activity.externalCacheDir, "smartcomm-update.apk")
            try {
                if (!isAllowedUpdateUrl(shaUrl)) {
                    showBlockedDialog(activity, "Mandatory SHA-256 verification URL missing or invalid. Update blocked.")
                    return@Thread
                }

                URL(apkUrl).openStream().use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }

                val expectedHash = URL(shaUrl).readText().trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                val actualHash = SecurityVault.sha256File(outFile)
                if (expectedHash.length != 64 || !expectedHash.equals(actualHash, ignoreCase = true)) {
                    outFile.delete()
                    showBlockedDialog(activity, "Mandatory SHA-256 integrity verification failed. The downloaded APK was deleted.")
                    return@Thread
                }

                if (!SecurityVault.verifyApkSignatureMatchesCurrent(activity, outFile)) {
                    outFile.delete()
                    showBlockedDialog(activity, "Keystore signature mismatch. This APK was not signed by your private release key and was blocked.")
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
            if (!activity.isFinishing) {
                AlertDialog.Builder(activity)
                    .setTitle("Security Alert: Update Blocked")
                    .setMessage(reason)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }
}