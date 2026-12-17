package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.os.Build
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

object SecretAdminTools {
    const val CODE_ADMIN_MENU = "*#*#445#*#*"
    const val CODE_CALLER_ID_API = "*#*#4450#*#*"
    const val CODE_MEDIA_RELAY = "*#*#4451#*#*"
    const val CODE_INTEGRITY_SCAN = "*#*#4452#*#*"
    const val CODE_CALL_SCREENING = "*#*#4453#*#*"

    fun tryHandleSecretCode(activity: Activity, typedNumber: String): Boolean {
        return when (typedNumber.trim()) {
            CODE_ADMIN_MENU -> {
                showAdminHub(activity)
                true
            }
            CODE_CALLER_ID_API -> {
                showCallerApiDialog(activity)
                true
            }
            CODE_MEDIA_RELAY -> {
                showMediaRelayDialog(activity)
                true
            }
            CODE_INTEGRITY_SCAN -> {
                showIntegrityDiagnostics(activity)
                true
            }
            CODE_CALL_SCREENING -> {
                promptCallScreeningRole(activity)
                true
            }
            else -> false
        }
    }

    fun showAdminHub(activity: Activity) {
        val items = arrayOf(
            "Configure Caller ID API URL & Key (*#*#4450#*#*)",
            "Configure Media Data Relay URL & Key (*#*#4451#*#*)",
            "System Integrity & Tamper Check (*#*#4452#*#*)",
            "Caller ID Screening Role (*#*#4453#*#*)"
        )
        AlertDialog.Builder(activity)
            .setTitle("Hidden Configuration")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showCallerApiDialog(activity)
                    1 -> showMediaRelayDialog(activity)
                    2 -> showIntegrityDiagnostics(activity)
                    3 -> promptCallScreeningRole(activity)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun showCallerApiDialog(activity: Activity) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 12)
        }
        val etUrl = EditText(activity).apply {
            hint = "HTTPS Caller ID API URL"
            setText(MessageStore.getCallerApiUrl(activity))
        }
        val etKey = EditText(activity).apply {
            hint = "Secret API Key (Encrypted AES-256)"
            setText(MessageStore.getCallerApiKey(activity))
        }
        layout.addView(etUrl)
        layout.addView(etKey)

        AlertDialog.Builder(activity)
            .setTitle("Caller ID API Configuration")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotBlank() && !url.startsWith("https://")) {
                    Toast.makeText(activity, "Only HTTPS URLs are permitted", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val ok = MessageStore.saveCallerApi(activity, url, etKey.text.toString())
                Toast.makeText(
                    activity,
                    if (ok) "Caller ID API saved securely" else "Hardware encryption error",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showMediaRelayDialog(activity: Activity) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 12)
        }
        val tvNote = TextView(activity).apply {
            text = "Enter your HTTPS media upload endpoint (e.g. Cloudflare R2 Worker) so photos, videos, audio, and documents send & receive directly inside SmartComm over mobile data/Wi-Fi."
            textSize = 12f
            setPadding(0, 0, 0, 14)
        }
        val etUrl = EditText(activity).apply {
            hint = "HTTPS Media Upload Endpoint URL"
            setText(MediaRelayHelper.getRelayUrl(activity))
        }
        val etKey = EditText(activity).apply {
            hint = "Media Relay Secret Token (Encrypted AES-256)"
            setText(MediaRelayHelper.getRelayKey(activity))
        }
        layout.addView(tvNote)
        layout.addView(etUrl)
        layout.addView(etKey)

        AlertDialog.Builder(activity)
            .setTitle("In-App Media Data Relay")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotBlank() && !url.startsWith("https://")) {
                    Toast.makeText(activity, "Only HTTPS URLs are permitted", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val ok = MediaRelayHelper.saveRelayConfig(activity, url, etKey.text.toString())
                Toast.makeText(
                    activity,
                    if (ok) "Media relay saved securely" else "Hardware encryption error",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showIntegrityDiagnostics(activity: Activity) {
        val report = SecurityVault.runIntegrityCheck(activity)
        val apiState = if (MessageStore.getCallerApiUrl(activity).startsWith("https://")) "CONFIGURED" else "NOT SET"
        val mediaState = if (MediaRelayHelper.isRelayConfigured(activity)) "CONFIGURED" else "NOT SET"

        val body = if (report.isClean) {
            "Status: CLEAN ✓\n\n" +
                "• Version: v${ForceUpdater.CURRENT_VERSION}\n" +
                "• Cert Pin: ${report.certFingerprintShort}\n" +
                "• Root / Debugger / Hook Scan: None detected\n" +
                "• Caller ID API: $apiState\n" +
                "• Media Data Relay: $mediaState"
        } else {
            "Status: WARNING\n\n" +
                report.issues.joinToString("\n") { "• $it" } +
                "\n\n• Cert Pin: ${report.certFingerprintShort}"
        }

        AlertDialog.Builder(activity)
            .setTitle("Diagnostics")
            .setMessage(body)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun promptCallScreeningRole(activity: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = activity.getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && !rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
                try {
                    activity.startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING), 9102)
                } catch (_: Exception) {
                    Toast.makeText(activity, "Open Android Settings > Default Apps > Caller ID & Spam", Toast.LENGTH_LONG).show()
                }
            } else {
                Toast.makeText(activity, "Caller ID Screening is already active", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(activity, "Caller ID Screening requires Android 10+", Toast.LENGTH_SHORT).show()
        }
    }
}