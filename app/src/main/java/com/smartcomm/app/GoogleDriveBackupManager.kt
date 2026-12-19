package com.smartcomm.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.InputType
import android.util.Base64
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class BackupSummary(
    val file: File,
    val messageCount: Int,
    val callCount: Int,
    val groupCount: Int
)

data class RestoreSummary(
    val messagesRestored: Int,
    val callsRestored: Int,
    val groupsRestored: Int
)

object GoogleDriveBackupManager {
    private const val PREFS = "smartcomm_drive_backup_prefs"
    private const val PERIODIC_WORK_NAME = "smartcomm_gdrive_auto_backup"
    private const val PKG_GOOGLE_DRIVE = "com.google.android.apps.docs"
    private const val BACKUP_FORMAT_MAGIC = "SCBAK_V1"
    private const val PBKDF2_ITERATIONS = 120_000
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun getBackupPassphrase(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("backup_pass_enc", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
    }

    fun saveBackupPassphrase(context: Context, pass: String): Boolean {
        val clean = pass.trim()
        val enc = if (clean.isBlank()) "" else (SecurityVault.encryptStrict(clean) ?: return false)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("backup_pass_enc", enc).apply()
        return true
    }

    fun getEffectivePassphrase(context: Context): String {
        val custom = getBackupPassphrase(context)
        if (custom.isNotBlank()) return custom
        val gmail = ContactAndCallStore.getLinkedGmail(context).trim().lowercase()
        return if (gmail.isNotBlank()) "sc-gdrive:$gmail" else "sc-gdrive:smartcomm-default-key"
    }

    fun getWebhookUrl(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("gdrive_webhook_url_enc", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
    }

    fun getWebhookKey(context: Context): String {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("gdrive_webhook_key_enc", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
    }

    fun saveWebhookConfig(context: Context, url: String, key: String): Boolean {
        val cleanUrl = url.trim()
        val cleanKey = key.trim()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (cleanUrl.isBlank()) {
            prefs.edit().remove("gdrive_webhook_url_enc").remove("gdrive_webhook_key_enc").apply()
            setAutoScheduleHours(context, 0)
            return true
        }
        val encUrl = SecurityVault.encryptStrict(cleanUrl) ?: return false
        val encKey = SecurityVault.encryptStrict(cleanKey) ?: return false
        prefs.edit()
            .putString("gdrive_webhook_url_enc", encUrl)
            .putString("gdrive_webhook_key_enc", encKey)
            .apply()
        return true
    }

    fun getAutoScheduleHours(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("auto_hours", 0)

    fun setAutoScheduleHours(context: Context, hours: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt("auto_hours", hours).apply()
        scheduleAutoBackupIfConfigured(context)
    }

    fun getLastBackupTimeMs(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong("last_backup_ms", 0L)

    fun getLastBackupStatus(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("last_backup_status", "Never backed up")
            ?: "Never backed up"

    private fun recordBackupSuccess(context: Context, status: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong("last_backup_ms", System.currentTimeMillis())
            .putString("last_backup_status", status)
            .apply()
    }

    fun scheduleAutoBackupIfConfigured(context: Context) {
        val appCtx = context.applicationContext
        val hours = getAutoScheduleHours(appCtx)
        val url = getWebhookUrl(appCtx)
        if (hours <= 0 || !url.startsWith("https://")) {
            WorkManager.getInstance(appCtx).cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        val req = PeriodicWorkRequestBuilder<GoogleDriveBackupWorker>(hours.toLong(), TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            req
        )
    }

    private fun backupDir(context: Context): File {
        val base = context.externalCacheDir ?: context.cacheDir
        val dir = File(base, "smartcomm_backups")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        val keyBytes = factory.generateSecret(spec).encoded
        return SecretKeySpec(keyBytes, "AES")
    }

    private fun encryptBackupBytes(plainJson: String, passphrase: String): String {
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(plainJson.toByteArray(Charsets.UTF_8)) }
        val compressed = gzOut.toByteArray()

        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(compressed)

        val envelope = JSONObject().apply {
            put("magic", BACKUP_FORMAT_MAGIC)
            put("app", "SmartComm")
            put("version", ForceUpdater.CURRENT_VERSION)
            put("created_at", System.currentTimeMillis())
            put("iter", PBKDF2_ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(cipherBytes, Base64.NO_WRAP))
        }
        return envelope.toString()
    }

    private fun decryptBackupBytes(envelopeText: String, passphrase: String): String {
        val env = JSONObject(envelopeText)
        if (env.optString("magic") != BACKUP_FORMAT_MAGIC) {
            throw IllegalArgumentException("Not a valid SmartComm backup file")
        }
        val salt = Base64.decode(env.getString("salt"), Base64.DEFAULT)
        val iv = Base64.decode(env.getString("iv"), Base64.DEFAULT)
        val cipherBytes = Base64.decode(env.getString("data"), Base64.DEFAULT)

        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        val compressed = cipher.doFinal(cipherBytes)

        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(compressed)).use { gis ->
            gis.copyTo(out)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun collectAllMessagesForBackup(context: Context): List<ChatMessage> {
        val merged = LinkedHashMap<String, ChatMessage>()
        for (m in MessageStore.getMessages(context)) {
            val fp = MessageStore.messageFingerprint(m.sender, m.timestamp, m.body)
            merged[fp] = m
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
            == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val projection = arrayOf(
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.DATE,
                    Telephony.Sms.SUBSCRIPTION_ID
                )
                context.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${Telephony.Sms.DATE} DESC"
                )?.use { cursor ->
                    val subIdx = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                    var count = 0
                    while (cursor.moveToNext() && count < 3000) {
                        val addr = cursor.getString(0) ?: continue
                        val body = cursor.getString(1) ?: ""
                        val type = cursor.getInt(2)
                        val date = cursor.getLong(3)
                        val subId = if (subIdx >= 0) cursor.getInt(subIdx) else -1
                        val isIncoming = (type == Telephony.Sms.MESSAGE_TYPE_INBOX)
                        val fp = MessageStore.messageFingerprint(addr, date, body)
                        if (!merged.containsKey(fp)) {
                            merged[fp] = ChatMessage(
                                sender = addr,
                                body = body,
                                isIncoming = isIncoming,
                                timestamp = date,
                                hasMedia = MediaRelayHelper.isMediaMessage(body),
                                status = if (isIncoming) MessageStatus.READ else MessageStatus.DISPATCHED,
                                subscriptionId = subId
                            )
                        }
                        count++
                    }
                }
            } catch (_: Exception) {
            }
        }
        return merged.values.sortedByDescending { it.timestamp }
    }

    fun buildEncryptedBackupFileSync(context: Context): BackupSummary {
        val appCtx = context.applicationContext
        val messages = collectAllMessagesForBackup(appCtx)
        val calls = ContactAndCallStore.getCallLogsForBackup(appCtx, 3000)
        val groups = MessageStore.getGroups(appCtx)

        val msgArr = JSONArray()
        for (m in messages) {
            msgArr.put(JSONObject().apply {
                put("id", m.id)
                put("sender", m.sender)
                put("body", m.body)
                put("isIncoming", m.isIncoming)
                put("timestamp", m.timestamp)
                put("hasMedia", m.hasMedia)
                put("status", m.status)
                if (!m.quotedText.isNullOrBlank()) put("quotedText", m.quotedText)
                put("subscriptionId", m.subscriptionId)
            })
        }

        val callArr = JSONArray()
        for (c in calls) {
            callArr.put(JSONObject().apply {
                put("number", c.number)
                put("name", c.name)
                put("type", c.type)
                put("date", c.date)
                put("durationSec", c.durationSec)
            })
        }

        val groupArr = JSONArray()
        for (g in groups) {
            groupArr.put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("messageTemplate", g.messageTemplate)
                put("recipients", JSONArray(g.recipients))
                put("monthlyEnabled", g.monthlyEnabled)
            })
        }

        val rootJson = JSONObject().apply {
            put("app", "SmartComm")
            put("version", ForceUpdater.CURRENT_VERSION)
            put("created_at", System.currentTimeMillis())
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("linked_gmail", ContactAndCallStore.getLinkedGmail(appCtx))
            put("messages", msgArr)
            put("call_logs", callArr)
            put("groups", groupArr)
        }

        val pass = getEffectivePassphrase(appCtx)
        val encryptedEnvelope = encryptBackupBytes(rootJson.toString(), pass)

        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmm", Locale.US).format(Date())
        val outFile = File(backupDir(appCtx), "SmartComm_Backup_$stamp.scbak")
        outFile.writeText(encryptedEnvelope, Charsets.UTF_8)

        // Keep only the 5 newest local cache copies so storage stays clean
        backupDir(appCtx).listFiles()
            ?.filter { it.name.endsWith(".scbak") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(5)
            ?.forEach { it.delete() }

        return BackupSummary(outFile, messages.size, calls.size, groups.size)
    }

    fun uploadBackupToGoogleDriveWebhookSync(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val webhookUrl = getWebhookUrl(appCtx)
        val webhookKey = getWebhookKey(appCtx)
        if (!webhookUrl.startsWith("https://")) {
            return Pair(false, "Google Drive Auto-Backup URL is not configured")
        }
        if (!MediaRelayHelper.isDataAvailable(appCtx)) {
            return Pair(false, "No internet connection")
        }

        return try {
            val summary = buildEncryptedBackupFileSync(appCtx)
            val payload = JSONObject().apply {
                put("secret", webhookKey)
                put("filename", summary.file.name)
                put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                put("messages_count", summary.messageCount)
                put("calls_count", summary.callCount)
                put("groups_count", summary.groupCount)
                put("content", summary.file.readText(Charsets.UTF_8))
            }

            val conn = URL(webhookUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.instanceFollowRedirects = true
            conn.doOutput = true
            conn.connectTimeout = 20_000
            conn.readTimeout = 45_000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val respBody = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty().trim()
            } catch (_: Exception) {
                ""
            }
            if (code in 200..299 && !respBody.contains("\"ok\":false", ignoreCase = true)) {
                val msg = "Auto-saved to Google Drive (${summary.messageCount} chats, ${summary.callCount} calls)"
                recordBackupSuccess(appCtx, msg)
                Pair(true, msg)
            } else {
                Pair(false, "Drive upload returned HTTP $code")
            }
        } catch (e: Exception) {
            Pair(false, "Drive upload error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun exportAndSaveToGoogleDrive(activity: Activity) {
        Toast.makeText(activity, "Encrypting all chats & phone calls...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            try {
                val summary = buildEncryptedBackupFileSync(activity)
                val uri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    summary.file
                )
                recordBackupSuccess(
                    activity,
                    "Exported to Drive (${summary.messageCount} chats, ${summary.callCount} calls)"
                )

                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, summary.file.name)
                        putExtra(
                            Intent.EXTRA_TEXT,
                            "SmartComm Encrypted Backup (${summary.messageCount} messages, ${summary.callCount} calls, ${summary.groupCount} groups)"
                        )
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }

                    if (DeviceSetupGuard.isGoogleDriveInstalled(activity)) {
                        try {
                            shareIntent.setPackage(PKG_GOOGLE_DRIVE)
                            activity.startActivity(shareIntent)
                            Toast.makeText(
                                activity,
                                "Tap 'Save' in Google Drive (${summary.messageCount} messages, ${summary.callCount} calls)",
                                Toast.LENGTH_LONG
                            ).show()
                            return@post
                        } catch (_: Exception) {
                            shareIntent.setPackage(null)
                        }
                    }

                    activity.startActivity(Intent.createChooser(shareIntent, "Save SmartComm Backup to Google Drive"))
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(activity, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun restoreFromBackupUri(activity: Activity, uri: Uri, onDone: () -> Unit) {
        Toast.makeText(activity, "Reading backup from Google Drive...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            val rawText = try {
                activity.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw IllegalStateException("Could not open selected file")
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(activity, "Could not read file: ${e.message}", Toast.LENGTH_LONG).show()
                }
                return@execute
            }

            // Try default/saved passphrase first; if it doesn't match, prompt the user for the backup passphrase
            val defaultPass = getEffectivePassphrase(activity)
            val decrypted = try {
                decryptBackupBytes(rawText, defaultPass)
            } catch (_: Exception) {
                null
            }

            if (decrypted != null) {
                applyDecryptedRestore(activity, decrypted, onDone)
            } else {
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    promptPassphraseForRestore(activity, rawText, onDone)
                }
            }
        }
    }

    private fun promptPassphraseForRestore(activity: Activity, rawEnvelope: String, onDone: () -> Unit) {
        val etPass = EditText(activity).apply {
            hint = "Enter Backup Passphrase (or linked Gmail used)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 10)
            addView(etPass)
        }
        AlertDialog.Builder(activity)
            .setTitle("Unlock SmartComm Backup")
            .setMessage("Enter the passphrase that was set when this backup was created:")
            .setView(box)
            .setPositiveButton("Restore") { _, _ ->
                val entered = etPass.text.toString().trim()
                if (entered.isBlank()) return@setPositiveButton
                bgExecutor.execute {
                    val plain = try {
                        decryptBackupBytes(rawEnvelope, entered)
                    } catch (_: Exception) {
                        try {
                            decryptBackupBytes(rawEnvelope, "sc-gdrive:${entered.lowercase()}")
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (plain == null) {
                        mainHandler.post {
                            Toast.makeText(activity, "Wrong backup passphrase or corrupted file", Toast.LENGTH_LONG).show()
                        }
                    } else {
                        applyDecryptedRestore(activity, plain, onDone)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyDecryptedRestore(activity: Activity, plainJson: String, onDone: () -> Unit) {
        try {
            val root = JSONObject(plainJson)

            // 1. Merge Messages
            val existingMsgs = MessageStore.getMessages(activity).toMutableList()
            val existingMsgKeys = existingMsgs.map {
                MessageStore.messageFingerprint(it.sender, it.timestamp, it.body)
            }.toMutableSet()
            var addedMsgs = 0
            val msgArr = root.optJSONArray("messages")
            if (msgArr != null) {
                for (i in 0 until msgArr.length()) {
                    val o = msgArr.optJSONObject(i) ?: continue
                    val sender = o.optString("sender").trim()
                    if (sender.isBlank()) continue
                    val body = o.optString("body")
                    val ts = o.optLong("timestamp", 0L)
                    val fp = MessageStore.messageFingerprint(sender, ts, body)
                    if (existingMsgKeys.add(fp)) {
                        existingMsgs.add(
                            ChatMessage(
                                sender = sender,
                                body = body,
                                isIncoming = o.optBoolean("isIncoming", true),
                                timestamp = ts,
                                hasMedia = o.optBoolean("hasMedia", false),
                                id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
                                status = o.optInt("status", MessageStatus.DISPATCHED),
                                quotedText = o.optString("quotedText").takeIf { it.isNotBlank() },
                                subscriptionId = o.optInt("subscriptionId", -1)
                            )
                        )
                        addedMsgs++
                    }
                }
            }
            if (addedMsgs > 0) {
                existingMsgs.sortByDescending { it.timestamp }
                MessageStore.saveAllMessages(activity, existingMsgs.take(1500))
            }

            // 2. Merge Monthly SMS Groups
            val existingGroups = MessageStore.getGroups(activity)
            val existingGroupIds = existingGroups.map { it.id }.toMutableSet()
            var addedGroups = 0
            val groupArr = root.optJSONArray("groups")
            if (groupArr != null) {
                for (i in 0 until groupArr.length()) {
                    val o = groupArr.optJSONObject(i) ?: continue
                    val id = o.optString("id").ifBlank { java.util.UUID.randomUUID().toString() }
                    if (existingGroupIds.add(id)) {
                        val recips = mutableListOf<String>()
                        val rArr = o.optJSONArray("recipients")
                        if (rArr != null) {
                            for (j in 0 until rArr.length()) {
                                val r = rArr.optString(j).trim()
                                if (r.isNotBlank()) recips.add(r)
                            }
                        }
                        existingGroups.add(
                            SmsGroup(
                                id = id,
                                name = o.optString("name", "Restored Group"),
                                messageTemplate = o.optString("messageTemplate"),
                                recipients = recips,
                                monthlyEnabled = o.optBoolean("monthlyEnabled", true)
                            )
                        )
                        addedGroups++
                    }
                }
            }
            if (addedGroups > 0) {
                MessageStore.saveGroups(activity, existingGroups)
            }

            // 3. Restore Call Logs (system CallLog + local SmartComm fallback store)
            val restoredCalls = mutableListOf<CallRecord>()
            val callArr = root.optJSONArray("call_logs")
            if (callArr != null) {
                for (i in 0 until callArr.length()) {
                    val o = callArr.optJSONObject(i) ?: continue
                    val num = o.optString("number").trim()
                    if (num.isBlank()) continue
                    restoredCalls.add(
                        CallRecord(
                            number = num,
                            name = o.optString("name", num).ifBlank { num },
                            type = o.optInt("type", 1),
                            date = o.optLong("date", 0L),
                            durationSec = o.optLong("durationSec", 0L),
                            id = -1L
                        )
                    )
                }
            }
            val addedCalls = if (restoredCalls.isNotEmpty()) {
                ContactAndCallStore.restoreCallLogsFromBackup(activity, restoredCalls)
            } else {
                0
            }

            SmartRouter.notifyUi(activity)
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                AlertDialog.Builder(activity)
                    .setTitle("Google Drive Restore Complete")
                    .setMessage(
                        "Successfully restored:\n\n" +
                            "• $addedMsgs conversation messages\n" +
                            "• $addedCalls phone call records\n" +
                            "• $addedGroups scheduled SMS groups"
                    )
                    .setPositiveButton("OK") { _, _ -> onDone() }
                    .show()
            }
        } catch (e: Exception) {
            mainHandler.post {
                Toast.makeText(activity, "Restore failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun showBackupHubDialog(activity: Activity, onLaunchRestorePicker: () -> Unit) {
        val lastStatus = getLastBackupStatus(activity)
        val lastMs = getLastBackupTimeMs(activity)
        val lastTimeText = if (lastMs > 0L) {
            SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()).format(Date(lastMs))
        } else {
            "Never"
        }
        val autoHours = getAutoScheduleHours(activity)
        val autoLabel = when (autoHours) {
            24 -> "Daily (Active)"
            168 -> "Weekly (Active)"
            else -> "OFF"
        }
        val hasWebhook = getWebhookUrl(activity).startsWith("https://")
        val hasCustomPass = getBackupPassphrase(activity).isNotBlank()

        val items = mutableListOf(
            "☁ Back Up Chats & Calls to Google Drive Now",
            "📥 Restore Chats & Calls from Google Drive",
            "🔐 Backup Encryption Passphrase (${if (hasCustomPass) "Custom Set" else "Default Linked Gmail"})",
            "⚙ Automatic Drive Sync: $autoLabel (${if (hasWebhook) "Connected" else "Set Up"})"
        )
        if (hasWebhook) {
            items.add("⚡ Run Silent Auto-Upload to Drive Now")
        }

        AlertDialog.Builder(activity)
            .setTitle("Google Drive Backup ($lastTimeText)")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> exportAndSaveToGoogleDrive(activity)
                    1 -> onLaunchRestorePicker()
                    2 -> showPassphraseDialog(activity)
                    3 -> showAutoBackupSetupDialog(activity)
                    4 -> {
                        Toast.makeText(activity, "Uploading encrypted backup to Google Drive...", Toast.LENGTH_SHORT).show()
                        bgExecutor.execute {
                            val (ok, msg) = uploadBackupToGoogleDriveWebhookSync(activity)
                            mainHandler.post {
                                Toast.makeText(activity, if (ok) "✓ $msg" else "✗ $msg", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
            .setNeutralButton("Status") { _, _ ->
                Toast.makeText(activity, "Last backup: $lastStatus ($lastTimeText)", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showPassphraseDialog(activity: Activity) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 10)
        }
        val note = TextView(activity).apply {
            text = "All Google Drive backups are encrypted with AES-256-GCM. Set a custom passphrase you remember so you can restore onto any new phone. Leave blank to derive automatically from your linked Gmail."
            textSize = 12f
            setPadding(0, 0, 0, 12)
        }
        val etPass = EditText(activity).apply {
            hint = "Backup Passphrase (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(getBackupPassphrase(activity))
        }
        layout.addView(note)
        layout.addView(etPass)

        AlertDialog.Builder(activity)
            .setTitle("Backup Encryption Passphrase")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                saveBackupPassphrase(activity, etPass.text.toString())
                Toast.makeText(activity, "Backup encryption passphrase saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAutoBackupSetupDialog(activity: Activity) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 10)
        }
        val note = TextView(activity).apply {
            text = "Paste your personal Google Drive Apps Script Web App URL & Secret to automatically upload encrypted chats + call logs to your 'SmartComm Backups' folder in Google Drive every day."
            textSize = 12f
            setPadding(0, 0, 0, 12)
        }
        val etUrl = EditText(activity).apply {
            hint = "https://script.google.com/macros/s/.../exec"
            setText(getWebhookUrl(activity))
        }
        val etKey = EditText(activity).apply {
            hint = "Backup Secret Key"
            setText(getWebhookKey(activity))
        }
        layout.addView(note)
        layout.addView(etUrl)
        layout.addView(etKey)

        AlertDialog.Builder(activity)
            .setTitle("Automatic Google Drive Sync")
            .setView(layout)
            .setPositiveButton("Save & Daily Auto") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotBlank() && !url.startsWith("https://")) {
                    Toast.makeText(activity, "URL must start with https://", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                if (saveWebhookConfig(activity, url, etKey.text.toString())) {
                    setAutoScheduleHours(activity, if (url.isBlank()) 0 else 24)
                    Toast.makeText(
                        activity,
                        if (url.isBlank()) "Auto-backup turned OFF" else "Daily Google Drive auto-backup enabled!",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNeutralButton("Weekly Auto") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.startsWith("https://") && saveWebhookConfig(activity, url, etKey.text.toString())) {
                    setAutoScheduleHours(activity, 168)
                    Toast.makeText(activity, "Weekly Google Drive auto-backup enabled!", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

class GoogleDriveBackupWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (TamperDefenseGuard.isSelfDestructed(applicationContext)) return Result.success()
        val (ok, _) = GoogleDriveBackupManager.uploadBackupToGoogleDriveWebhookSync(applicationContext)
        return if (ok) Result.success() else Result.retry()
    }
}
