package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.SmsManager
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class ChatMessage(
    val sender: String,
    val body: String,
    val isIncoming: Boolean,
    val timestamp: Long,
    val hasMedia: Boolean = false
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
    private val gson = Gson()

    fun saveMessage(context: Context, msg: ChatMessage) {
        val list = getMessages(context).toMutableList()
        list.add(0, msg)
        if (list.size > 200) list.removeAt(list.lastIndex)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("messages", gson.toJson(list)).apply()
    }

    fun getMessages(context: Context): List<ChatMessage> {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("messages", null) ?: return emptyList()
        val type = object : TypeToken<List<ChatMessage>>() {}.type
        return gson.fromJson(json, type) ?: emptyList()
    }

    fun saveGroups(context: Context, groups: List<SmsGroup>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("groups", gson.toJson(groups)).apply()
    }

    fun getGroups(context: Context): MutableList<SmsGroup> {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("groups", null) ?: return mutableListOf()
        val type = object : TypeToken<MutableList<SmsGroup>>() {}.type
        return gson.fromJson(json, type) ?: mutableListOf()
    }

    fun saveCallerApi(context: Context, url: String, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("caller_url", url.trim()).putString("caller_key", key.trim()).apply()
    }

    fun getCallerApiUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("caller_url", "") ?: ""

    fun getCallerApiKey(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("caller_key", "") ?: ""
}

object SmartRouter {
    fun sendMessage(
        context: Context,
        recipient: String,
        text: String,
        quotedText: String?,
        imageUri: Uri?
    ) {
        val formattedBody = if (!quotedText.isNullOrBlank()) {
            "Re: \"${quotedText.take(60)}\"\n$text"
        } else {
            text
        }

        if (imageUri != null) {
            val mmsIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra("address", recipient)
                putExtra("sms_body", formattedBody)
                putExtra(Intent.EXTRA_STREAM, imageUri)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(mmsIntent, "Send MMS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            MessageStore.saveMessage(
                context,
                ChatMessage(recipient, "[MMS Photo] $formattedBody", false, System.currentTimeMillis(), true)
            )
        } else {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = smsManager.divideMessage(formattedBody)
            smsManager.sendMultipartTextMessage(recipient, null, parts, null, null)
            MessageStore.saveMessage(
                context,
                ChatMessage(recipient, formattedBody, false, System.currentTimeMillis(), false)
            )
        }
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
    private const val CURRENT_VERSION = "2.0.0"
    private const val RELEASES_API = "https://api.github.com/repos/RemmyMushi/SmartCom/releases/latest"

    fun checkForForceUpdate(activity: Activity) {
        Thread {
            try {
                val conn = URL(RELEASES_API).openConnection() as HttpURLConnection
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                if (conn.responseCode != 200) return@Thread

                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val latestTag = json.optString("tag_name").removePrefix("v").trim()
                if (latestTag.isBlank() || latestTag == CURRENT_VERSION) return@Thread

                val assets = json.optJSONArray("assets") ?: return@Thread
                var apkUrl = ""
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name")
                    if (name.endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                if (apkUrl.isBlank()) return@Thread

                activity.runOnUiThread {
                    if (!activity.isFinishing) {
                        AlertDialog.Builder(activity)
                            .setTitle("Mandatory Update Available (v$latestTag)")
                            .setMessage("A new version of SmartComm is required to continue. Tap Update Now to download and install.")
                            .setCancelable(false)
                            .setPositiveButton("Update Now") { _, _ ->
                                downloadAndInstall(activity, apkUrl)
                            }
                            .show()
                    }
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private fun downloadAndInstall(activity: Activity, apkUrl: String) {
        Toast.makeText(activity, "Downloading SmartComm update...", Toast.LENGTH_LONG).show()
        Thread {
            try {
                val outFile = File(activity.externalCacheDir, "smartcomm-update.apk")
                URL(apkUrl).openStream().use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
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
                activity.runOnUiThread {
                    Toast.makeText(activity, "Update download failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }
}