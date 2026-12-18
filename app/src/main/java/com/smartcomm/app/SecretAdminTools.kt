package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.os.Build
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import java.security.MessageDigest

object SecretAdminTools {
    // Secret codes are stored ONLY as salted SHA-256 digests — never in plaintext in the APK
    private const val DIAL_SALT = "sc-dial-guard-2026:"
    private const val HASH_ADMIN_MENU = "a7b1fb550dedc6474ff5aa02aa3075c8c6db6840dd163a94c9fdfecc4f15a9bb"
    private const val HASH_CALLER_ID_API = "ce63545a96532e6fab1f999a4b945933ec3b2a4b54ff01ffb8ae1a25209e7763"
    private const val HASH_MEDIA_RELAY = "50207d0b5f62a7a8063a7a6618ea5b3a618ab7edde6750bf8591b1e1f65aaf60"
    private const val HASH_INTEGRITY_SCAN = "eb86af4f2384553ed8278c1fad3a024eaf01808eb32266af3909f0f314e5ecfd"
    private const val HASH_CALL_SCREENING = "c8ddeca4059329acfd5bbe28702294d7328f34d0f2b6ced8e6730c9cb8e04d72"

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun isOwnerAuthorized(activity: Activity): Boolean {
        if (SmartCommIdentity.isPrivilegedOrExcludedAccount(activity)) return true
        val expectedHash = BuildConfig.OWNER_EMAIL_HASH.trim()
        if (expectedHash.isBlank()) return true
        val linkedGmail = ContactAndCallStore.getLinkedGmail(activity).trim().lowercase()
        if (linkedGmail.isBlank()) return false
        return sha256Hex(linkedGmail).equals(expectedHash, ignoreCase = true)
    }

    private fun runAuthorizedAction(activity: Activity, action: () -> Unit) {
        val fragActivity = activity as? FragmentActivity
        if (fragActivity != null && SecurityVault.canUseStrongAuth(activity)) {
            SecurityVault.promptBiometricUnlock(
                activity = fragActivity,
                onSuccess = { action() },
                onFailure = { }
            )
        } else {
            action()
        }
    }

    fun tryHandleSecretCode(activity: Activity, typedNumber: String): Boolean {
        val clean = typedNumber.trim()
        if (clean.length < 10 || !clean.startsWith("*#*#") || !clean.endsWith("#*#*")) {
            return false
        }

        val digest = sha256Hex(DIAL_SALT + clean)
        val matchedAction: (() -> Unit)? = when (digest) {
            HASH_ADMIN_MENU -> { -> showAdminHub(activity) }
            HASH_CALLER_ID_API -> { -> showCallerApiDialog(activity) }
            HASH_MEDIA_RELAY -> { -> showMediaRelayDialog(activity) }
            HASH_INTEGRITY_SCAN -> { -> showIntegrityDiagnostics(activity) }
            HASH_CALL_SCREENING -> { -> promptCallScreeningRole(activity) }
            else -> null
        }

        // Record unauthorized *#*#...#*#* probing attempts on non-owner devices (triggers Self-Destruct after 3 tries)
        if (!isOwnerAuthorized(activity)) {
            TamperDefenseGuard.recordUnauthorizedSecretAttempt(activity, clean)
            return false
        }

        if (matchedAction == null) return false

        runAuthorizedAction(activity, matchedAction)
        return true
    }

    fun showAdminHub(activity: Activity) {
        val items = arrayOf(
            "Lookup Full Detailed vCard (Directory)",
            "Caller ID API Configuration",
            "Media Data Relay Override",
            "System Integrity & Tamper Check",
            "Caller ID Screening Role"
        )
        AlertDialog.Builder(activity)
            .setTitle("Owner Configuration")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showDetailedVcardLookupDialog(activity)
                    1 -> showCallerApiDialog(activity)
                    2 -> showMediaRelayDialog(activity)
                    3 -> showIntegrityDiagnostics(activity)
                    4 -> promptCallScreeningRole(activity)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    fun showDetailedVcardLookupDialog(activity: Activity, prefillNumber: String = "") {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 12)
        }
        val etPhone = EditText(activity).apply {
            hint = "Phone number (e.g. 0712345678)"
            inputType = InputType.TYPE_CLASS_PHONE
            setText(prefillNumber)
        }
        layout.addView(etPhone)

        AlertDialog.Builder(activity)
            .setTitle("Detailed vCard Directory Lookup")
            .setView(layout)
            .setPositiveButton("Lookup") { _, _ ->
                val num = etPhone.text.toString().trim()
                if (num.isBlank()) return@setPositiveButton
                Toast.makeText(activity, "Searching directory...", Toast.LENGTH_SHORT).show()
                CallerIdOverlayHelper.lookupDetailedVcardAsync(activity, num) { res ->
                    if (res == null) {
                        Toast.makeText(activity, "No match found in SmartComm Directory", Toast.LENGTH_LONG).show()
                    } else {
                        CallerIdOverlayHelper.showFullVcardDialog(activity, res)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showCallerApiDialog(activity: Activity) {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 22, 44, 12)
        }
        val etUrl = EditText(activity).apply {
            hint = "Custom HTTPS Caller ID URL (blank = Built-in Directory)"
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
        val statusText = when {
            MediaRelayHelper.getCustomRelayUrl(activity).startsWith("https://") ->
                "Active mode: Custom device override. Leave both fields blank and tap Save to revert to the built-in global relay."
            MediaRelayHelper.hasBuiltInRelay() ->
                "Active mode: Built-in global relay (active for all users). Enter a custom URL/token only if you want to override it on this phone."
            else ->
                "Enter your HTTPS media upload endpoint and secret token, or set MEDIA_RELAY_URL / MEDIA_RELAY_KEY in GitHub Secrets to activate for all users."
        }
        val tvNote = TextView(activity).apply {
            text = statusText
            textSize = 12f
            setPadding(0, 0, 0, 14)
        }
        val etUrl = EditText(activity).apply {
            hint = "Custom HTTPS Media Endpoint (optional)"
            setText(MediaRelayHelper.getCustomRelayUrl(activity))
        }
        val etKey = EditText(activity).apply {
            hint = "Custom Relay Secret Token (optional)"
            setText(MediaRelayHelper.getCustomRelayKey(activity))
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
                val msg = when {
                    !ok -> "Hardware encryption error"
                    url.isBlank() -> "Reverted to built-in global relay"
                    else -> "Custom media relay saved securely"
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showIntegrityDiagnostics(activity: Activity) {
        val report = SecurityVault.runIntegrityCheck(activity)
        val apiState = if (MessageStore.getCallerApiUrl(activity).startsWith("https://")) "CUSTOM OVERRIDE" else "BUILT-IN DIRECTORY"
        val mediaState = when {
            MediaRelayHelper.getCustomRelayUrl(activity).startsWith("https://") -> "CUSTOM OVERRIDE"
            MediaRelayHelper.hasBuiltInRelay() -> "GLOBAL BUILT-IN"
            else -> "NOT SET"
        }
        val acctTier = if (SmartCommIdentity.isPrivilegedOrExcludedAccount(activity)) "PRIVILEGED (EXCLUDED FROM UPLOAD)" else "STANDARD"

        val body = if (report.isClean) {
            "Status: CLEAN ✓\n\n" +
                "• Version: v${ForceUpdater.CURRENT_VERSION}\n" +
                "• Cert Pin: ${report.certFingerprintShort}\n" +
                "• Account Tier: $acctTier\n" +
                "• Root / Debugger / Hook Scan: None detected\n" +
                "• Caller ID Directory: $apiState\n" +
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
