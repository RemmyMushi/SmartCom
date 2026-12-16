package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.View
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class IntegrityReport(
    val isClean: Boolean,
    val issues: List<String>,
    val certFingerprintShort: String
)

object SecurityVault {
    private const val KEY_ALIAS = "SmartCommVaultKeyV2"
    private const val PREFS_SEC = "smartcomm_security_prefs"
    private const val KEY_PINNED_CERT = "pinned_cert_sha256"
    private const val ENC_PREFIX = "ENC1:"
    private const val RELOCK_TIMEOUT_MS = 10_000L

    @Volatile
    private var sessionUnlocked = false

    @Volatile
    private var backgroundedAtMs = 0L

    @Volatile
    private var authInProgress = false

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    // Fail-closed: returns null on keystore error and NEVER falls back to plaintext
    fun encryptStrict(plainText: String): String? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            ENC_PREFIX + Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    // Fail-closed wrapper for callers expecting a String (never returns plaintext)
    fun encrypt(plainText: String): String = encryptStrict(plainText) ?: ""

    fun decrypt(stored: String): String {
        if (stored.isBlank()) return ""
        if (!stored.startsWith(ENC_PREFIX)) return stored
        return try {
            val combined = Base64.decode(stored.removePrefix(ENC_PREFIX), Base64.NO_WRAP)
            if (combined.size <= 12) return ""
            val iv = combined.copyOfRange(0, 12)
            val cipherBytes = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun onAppMovedToBackground() {
        backgroundedAtMs = SystemClock.elapsedRealtime()
    }

    fun onAppReturnedToForeground() {
        if (backgroundedAtMs > 0L && (SystemClock.elapsedRealtime() - backgroundedAtMs) >= RELOCK_TIMEOUT_MS) {
            sessionUnlocked = false
            SmsCrypto.clearMemoryCache()
        }
        backgroundedAtMs = 0L
    }

    fun lockNow() {
        sessionUnlocked = false
        backgroundedAtMs = 0L
        SmsCrypto.clearMemoryCache()
    }

    fun markSessionUnlocked() {
        sessionUnlocked = true
        backgroundedAtMs = 0L
    }

    fun isSessionLocked(context: Context): Boolean =
        isAppLockEnabled(context) && !sessionUnlocked

    fun canUseStrongAuth(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bm = BiometricManager.from(context)
            bm.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            ) == BiometricManager.BIOMETRIC_SUCCESS
        } else {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isDeviceSecure == true
        }
    }

    fun enforceLockIfNeeded(
        activity: FragmentActivity,
        contentView: View?,
        onUnlocked: () -> Unit
    ) {
        if (!isSessionLocked(activity)) {
            contentView?.visibility = View.VISIBLE
            onUnlocked()
            return
        }

        contentView?.visibility = View.INVISIBLE
        if (authInProgress) return
        authInProgress = true

        promptBiometricUnlock(
            activity = activity,
            onSuccess = {
                authInProgress = false
                markSessionUnlocked()
                contentView?.visibility = View.VISIBLE
                onUnlocked()
            },
            onFailure = {
                authInProgress = false
                if (!activity.isFinishing) {
                    AlertDialog.Builder(activity)
                        .setTitle("SmartComm Locked")
                        .setMessage("Strong biometric or device PIN verification is required to access SmartComm.")
                        .setCancelable(false)
                        .setPositiveButton("Unlock") { _, _ ->
                            enforceLockIfNeeded(activity, contentView, onUnlocked)
                        }
                        .setNegativeButton("Close") { _, _ ->
                            activity.finish()
                        }
                        .show()
                }
            }
        )
    }

    fun isAppLockEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)
            .getBoolean("app_lock_enabled", false)

    fun setAppLockEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)
            .edit().putBoolean("app_lock_enabled", enabled).apply()
        if (enabled) {
            markSessionUnlocked()
        }
    }

    fun isAntiScreenshotEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)
            .getBoolean("anti_screenshot_enabled", true)

    fun setAntiScreenshotEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)
            .edit().putBoolean("anti_screenshot_enabled", enabled).apply()
    }

    fun applyScreenProtection(activity: Activity) {
        if (isAntiScreenshotEnabled(activity)) {
            activity.window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun promptBiometricUnlock(
        activity: FragmentActivity,
        onSuccess: () -> Unit,
        onFailure: () -> Unit
    ) {
        if (!canUseStrongAuth(activity)) {
            onFailure()
            return
        }

        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onFailure()
                }
            }
        )

        val builder = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock SmartComm")
            .setSubtitle("Verify your fingerprint or phone PIN to continue")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }

        try {
            prompt.authenticate(builder.build())
        } catch (_: Exception) {
            // Fail-closed: never unlock SmartComm if BiometricPrompt throws an error
            onFailure()
        }
    }

    fun runIntegrityCheck(context: Context): IntegrityReport {
        val issues = mutableListOf<String>()

        if (isDeviceRooted(context)) {
            issues.add("Root / Superuser environment detected")
        }
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
            issues.add("Active debugger attached to SmartComm")
        }
        if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            issues.add("App build is marked debuggable (possible tampered repackage)")
        }
        if (isHookFrameworkDetected()) {
            issues.add("Runtime hooking framework (Frida / Xposed / LSPosed) detected")
        }
        if (context.packageName != "com.smartcomm.app") {
            issues.add("Package name altered (${context.packageName})")
        }

        val currentCert = getInstalledCertSha256(context)
        if (currentCert.isNullOrBlank()) {
            issues.add("Unable to verify APK signing certificate")
        } else {
            val prefs = context.getSharedPreferences(PREFS_SEC, Context.MODE_PRIVATE)
            val storedRaw = prefs.getString(KEY_PINNED_CERT, null)
            if (storedRaw.isNullOrBlank()) {
                encryptStrict(currentCert)?.let { enc ->
                    prefs.edit().putString(KEY_PINNED_CERT, enc).apply()
                }
            } else {
                val pinned = decrypt(storedRaw)
                if (pinned.isNotBlank() && !pinned.equals(currentCert, ignoreCase = true)) {
                    issues.add("APK signing certificate changed since installation")
                }
            }
        }

        val shortFp = if (!currentCert.isNullOrBlank() && currentCert.length >= 16) {
            "${currentCert.take(8)}...${currentCert.takeLast(8)}".uppercase()
        } else {
            "UNVERIFIED"
        }

        return IntegrityReport(
            isClean = issues.isEmpty(),
            issues = issues,
            certFingerprintShort = shortFp
        )
    }

    private fun isDeviceRooted(context: Context): Boolean {
        val tags = Build.TAGS
        if (tags != null && tags.contains("test-keys")) return true

        val rootPaths = arrayOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/local/su",
            "/data/local/bin/su",
            "/data/local/xbin/su",
            "/system/app/Superuser.apk",
            "/sbin/.magisk",
            "/data/adb/magisk",
            "/data/adb/ksu"
        )
        if (rootPaths.any { File(it).exists() }) return true

        val pathEnv = System.getenv("PATH") ?: ""
        if (pathEnv.split(":").any { dir -> dir.isNotBlank() && File(dir, "su").exists() }) {
            return true
        }

        val rootPackages = arrayOf(
            "com.topjohnwu.magisk",
            "eu.chainfire.supersu",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
            "com.noshufou.android.su"
        )
        val pm = context.packageManager
        for (pkg in rootPackages) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun isHookFrameworkDetected(): Boolean {
        try {
            Class.forName("de.robv.android.xposed.XposedBridge")
            return true
        } catch (_: Throwable) {
        }

        return try {
            val maps = File("/proc/self/maps")
            if (!maps.canRead()) return false
            maps.useLines { lines ->
                lines.any { line ->
                    val lower = line.lowercase()
                    lower.contains("frida") ||
                        lower.contains("xposed") ||
                        lower.contains("lsposed") ||
                        lower.contains("substrate")
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var read = input.read(buf)
            while (read > 0) {
                md.update(buf, 0, read)
                read = input.read(buf)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifyApkSignatureMatchesCurrent(context: Context, apkFile: File): Boolean {
        val current = getInstalledCertSha256(context) ?: return false
        val candidate = getApkCertSha256(context, apkFile) ?: return false
        return current.equals(candidate, ignoreCase = true)
    }

    private fun getInstalledCertSha256(context: Context): String? {
        return try {
            val pm = context.packageManager
            val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val info = pm.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
                info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                info.signatures?.firstOrNull()?.toByteArray()
            }
            bytes?.let { sha256Bytes(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun getApkCertSha256(context: Context, apkFile: File): String? {
        return try {
            val pm = context.packageManager
            val bytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val info = pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
                )
                info?.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                val info = pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNING_CERTIFICATES
                )
                info?.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val info = pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.GET_SIGNATURES
                )
                @Suppress("DEPRECATION")
                info?.signatures?.firstOrNull()?.toByteArray()
            }
            bytes?.let { sha256Bytes(it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}