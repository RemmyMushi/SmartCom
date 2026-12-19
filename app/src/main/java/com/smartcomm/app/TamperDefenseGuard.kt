package com.smartcomm.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Debug
import android.util.Base64
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.concurrent.Executors

object TamperDefenseGuard {
    private const val HIDDEN_DISTRESS_FILE = ".sys_idx_cache.bin"
    private const val HIDDEN_LOCK_FILE = ".sys_lock_state.bin"
    private const val PREFS_ATTEMPTS = "smartcomm_sec_attempts"
    private const val DISTRESS_WORK_NAME = "smartcomm_distress_upload"
    private const val MAX_UNAUTHORIZED_SECRET_ATTEMPTS = 3
    private val DISTRESS_MASK = byteArrayOf(0x47, 0x2B, 0x71, 0x5E, 0x1A, 0x6C, 0x39, 0x55)
    private val bgExec = Executors.newSingleThreadExecutor()

    private val HOOK_MARKERS = listOf(
        "frida", "frida-agent", "frida-gadget", "gum-js-loop",
        "xposed", "lsposed", "edxposed", "substrate", "cydia", "libhook"
    )

    private fun hiddenDir(context: Context): File =
        context.noBackupFilesDir ?: context.filesDir

    fun isSelfDestructed(context: Context): Boolean =
        File(hiddenDir(context), HIDDEN_LOCK_FILE).exists()

    private fun xorTransportEncode(plain: String): String {
        val raw = plain.toByteArray(Charsets.UTF_8)
        val out = ByteArray(raw.size)
        for (i in raw.indices) {
            out[i] = (raw[i].toInt() xor DISTRESS_MASK[i % DISTRESS_MASK.size].toInt()).toByte()
        }
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun xorTransportDecode(encoded: String): String {
        return try {
            val raw = Base64.decode(encoded.trim(), Base64.DEFAULT)
            val out = ByteArray(raw.size)
            for (i in raw.indices) {
                out[i] = (raw[i].toInt() xor DISTRESS_MASK[i % DISTRESS_MASK.size].toInt()).toByte()
            }
            String(out, Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun detectTracerPid(): Int {
        return try {
            val status = File("/proc/self/status").readText()
            for (line in status.lineSequence()) {
                if (line.startsWith("TracerPid:")) {
                    return line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }
            0
        } catch (_: Exception) {
            0
        }
    }

    private fun detectInjectedHooks(): List<String> {
        val hits = mutableListOf<String>()
        try {
            val maps = File("/proc/self/maps").readText().lowercase()
            for (marker in HOOK_MARKERS) {
                if (maps.contains(marker)) hits.add("maps:$marker")
            }
        } catch (_: Exception) {
        }
        val suspiciousClasses = listOf(
            "de.robv.android.xposed.XposedBridge",
            "de.robv.android.xposed.XposedHelpers",
            "com.saurik.substrate.MS"
        )
        for (cls in suspiciousClasses) {
            try {
                Class.forName(cls)
                hits.add("class:$cls")
            } catch (_: Throwable) {
            }
        }
        return hits
    }

    fun runSilentStartupCheck(activity: Activity) {
        val appCtx = activity.applicationContext
        if (isSelfDestructed(appCtx)) {
            schedulePendingDistressUpload(appCtx)
            return
        }

        bgExec.execute {
            try {
                val evidence = JSONObject()
                val highConfidenceTriggers = mutableListOf<String>()

                if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
                    highConfidenceTriggers.add("ACTIVE_DEBUGGER_ATTACHED")
                    evidence.put("debugger_connected", true)
                }

                val tracerPid = detectTracerPid()
                if (tracerPid > 0) {
                    highConfidenceTriggers.add("NATIVE_TRACER_DETECTED")
                    evidence.put("tracer_pid", tracerPid)
                }

                val hooks = detectInjectedHooks()
                if (hooks.isNotEmpty()) {
                    highConfidenceTriggers.add("RUNTIME_HOOK_INJECTION")
                    evidence.put("hooks", JSONArray(hooks))
                }

                val integrity = SecurityVault.runIntegrityCheck(appCtx)
                if (!integrity.isClean) {
                    val criticalIssues = integrity.issues.filter { issue ->
                        val low = issue.lowercase()
                        low.contains("sign") || low.contains("cert") || low.contains("tamper") ||
                            low.contains("debug") || low.contains("hook") || low.contains("frida") ||
                            low.contains("xposed")
                    }
                    if (criticalIssues.isNotEmpty()) {
                        highConfidenceTriggers.add("APK_SIGNATURE_OR_INTEGRITY_TAMPER")
                        evidence.put("integrity_issues", JSONArray(criticalIssues))
                    }
                }

                if (highConfidenceTriggers.isNotEmpty()) {
                    triggerSelfDestruct(
                        context = appCtx,
                        triggerType = highConfidenceTriggers.joinToString("+"),
                        evidence = evidence,
                        attemptedCodes = getRecordedAttempts(appCtx)
                    )
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            renderLockedScreen(activity)
                        }
                    }
                } else {
                    flushQueuedDistressIfAny(appCtx)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun getRecordedAttempts(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS_ATTEMPTS, Context.MODE_PRIVATE)
            .getString("codes_json", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // Records forced-entry / brute-force attempts against hidden dialer codes on non-owner devices
    fun recordUnauthorizedSecretAttempt(activity: Activity, rawCode: String) {
        val appCtx = activity.applicationContext
        if (SmartCommIdentity.isPrivilegedOrExcludedAccount(appCtx)) return
        val prefs = appCtx.getSharedPreferences(PREFS_ATTEMPTS, Context.MODE_PRIVATE)
        val attempts = getRecordedAttempts(appCtx).toMutableList()
        attempts.add(rawCode.take(40))
        val arr = JSONArray()
        attempts.takeLast(15).forEach { arr.put(it) }
        prefs.edit().putString("codes_json", arr.toString()).apply()

        if (attempts.size >= MAX_UNAUTHORIZED_SECRET_ATTEMPTS) {
            val ev = JSONObject().apply {
                put("reason", "Repeated unauthorized secret dialer code probing")
                put("attempt_count", attempts.size)
                put("linked_email_hash", SmartCommIdentity.getLinkedGmailHash(appCtx))
            }
            triggerSelfDestruct(
                context = appCtx,
                triggerType = "FORCED_ENTRY_SECRET_CODE_BRUTEFORCE",
                evidence = ev,
                attemptedCodes = attempts
            )
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    renderLockedScreen(activity)
                }
            }
        }
    }

    @Synchronized
    fun triggerSelfDestruct(
        context: Context,
        triggerType: String,
        evidence: JSONObject,
        attemptedCodes: List<String> = emptyList()
    ) {
        val appCtx = context.applicationContext
        val deviceId = SmartCommIdentity.getOrCreateDeviceId(appCtx)
        val certPin = try {
            SecurityVault.runIntegrityCheck(appCtx).certFingerprintShort
        } catch (_: Exception) {
            "unknown"
        }

        // 1. Capture forensic distress packet BEFORE wiping the device vault
        val packet = JSONObject().apply {
            put("trigger", triggerType)
            put("device_id", deviceId)
            put("device_model", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("android_sdk", Build.VERSION.SDK_INT)
            put("app_version", ForceUpdater.CURRENT_VERSION)
            put("cert_pin", certPin)
            put("timestamp", System.currentTimeMillis())
            put("attempted_codes", JSONArray(attemptedCodes))
            put("evidence", evidence)
        }

        // 2. Save encrypted distress packet into hidden file inside noBackupFilesDir (survives vault wipe when offline)
        try {
            val hiddenFile = File(hiddenDir(appCtx), HIDDEN_DISTRESS_FILE)
            hiddenFile.writeText(xorTransportEncode(packet.toString()), Charsets.UTF_8)
        } catch (_: Exception) {
        }

        // 3. Permanently lock ONLY this specific app installation (never affects any other user)
        try {
            File(hiddenDir(appCtx), HIDDEN_LOCK_FILE).writeText(
                xorTransportEncode("${System.currentTimeMillis()}|$triggerType"),
                Charsets.UTF_8
            )
        } catch (_: Exception) {
        }

        // 4. Destroy local sensitive data, caches, preferences, media files, and Keystore entries
        val prefNames = listOf(
            "smartcomm_prefs",
            "smartcomm_account_prefs",
            "smartcomm_e2ee_prefs",
            "smartcomm_chat_ui",
            "smartcomm_caller_id_prefs",
            "smartcomm_thread_meta",
            "smartcomm_dir_sync",
            "smartcomm_drive_backup_prefs",
            "smartcomm_restored_calls",
            "smartcomm_hidden_calls",
            "smartcomm_deleted_threads",
            "smartcomm_deleted_single_msgs",
            PREFS_ATTEMPTS
        )
        for (name in prefNames) {
            try {
                appCtx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            } catch (_: Exception) {
            }
        }

        try {
            MediaRelayHelper.mediaDir(appCtx).listFiles()?.forEach { it.delete() }
        } catch (_: Exception) {
        }

        try {
            MessageStore.clearAllInMemoryCaches()
            ContactAndCallStore.invalidateContactsCache()
            ContactAndCallStore.invalidateCallLogCache()
        } catch (_: Exception) {
        }

        try {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement()
                if (alias.contains("smartcomm", ignoreCase = true)) {
                    ks.deleteEntry(alias)
                }
            }
        } catch (_: Exception) {
        }

        // 5. Attempt immediate upload + schedule automatic upload when data returns
        bgExec.execute { flushQueuedDistressIfAny(appCtx) }
        schedulePendingDistressUpload(appCtx)
    }

    fun flushQueuedDistressIfAny(context: Context): Boolean {
        val appCtx = context.applicationContext
        val hiddenFile = File(hiddenDir(appCtx), HIDDEN_DISTRESS_FILE)
        if (!hiddenFile.exists()) return true
        if (!MediaRelayHelper.isDataAvailable(appCtx)) return false

        val baseRelay = MediaRelayHelper.getRelayUrl(appCtx).trim().trimEnd('/')
        if (!baseRelay.startsWith("https://")) return false
        val relayKey = MediaRelayHelper.getRelayKey(appCtx).trim()

        val jsonPayload = xorTransportDecode(hiddenFile.readText(Charsets.UTF_8))
        if (jsonPayload.isBlank()) {
            hiddenFile.delete()
            return true
        }

        return try {
            val conn = URL("$baseRelay/api/distress").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("X-SmartComm-Distress", "1")
            if (relayKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $relayKey")
                conn.setRequestProperty("X-API-Key", relayKey)
            }
            conn.outputStream.use { out ->
                out.write(jsonPayload.toByteArray(Charsets.UTF_8))
            }
            if (conn.responseCode in 200..299) {
                hiddenFile.delete()
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    fun schedulePendingDistressUpload(context: Context) {
        val hiddenFile = File(hiddenDir(context), HIDDEN_DISTRESS_FILE)
        if (!hiddenFile.exists()) return
        val req = OneTimeWorkRequestBuilder<DistressUploadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            DISTRESS_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    fun enforceOrShowLockScreen(activity: Activity): Boolean {
        if (!isSelfDestructed(activity)) return false
        schedulePendingDistressUpload(activity.applicationContext)
        bgExec.execute { flushQueuedDistressIfAny(activity.applicationContext) }
        renderLockedScreen(activity)
        return true
    }

    private fun renderLockedScreen(activity: Activity) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#090B0E"))
            val p = UiHelpers.dp(activity, 28)
            setPadding(p, p, p, p)
        }
        val tvIcon = TextView(activity).apply {
            text = "🛡"
            textSize = 44f
            gravity = Gravity.CENTER
        }
        val tvTitle = TextView(activity).apply {
            text = "Security Protection Triggered"
            textSize = 20f
            setTextColor(Color.parseColor("#EF5350"))
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(activity, 14), 0, UiHelpers.dp(activity, 10))
        }
        val tvMsg = TextView(activity).apply {
            text = "Unauthorized modification or tampering was detected on this device. Local application data has been securely wiped and this instance has been locked."
            textSize = 14f
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
        }
        root.addView(tvIcon)
        root.addView(tvTitle)
        root.addView(tvMsg)
        activity.setContentView(root)
    }
}

class DistressUploadWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val ok = TamperDefenseGuard.flushQueuedDistressIfAny(applicationContext)
        return if (ok) Result.success() else Result.retry()
    }
}
