package com.smartcomm.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import java.util.UUID

object SmartCommIdentity {
    private const val PREFS_ID = "smartcomm_device_identity"

    // SHA-256 hashes of the 6 internal / privileged accounts (zero plaintext emails in APK)
    private val PRIVILEGED_AND_EXCLUDED_HASHES = setOf(
        "cb890aaaf822fe3157b956ea685111fa6d3c44e25eed70e025e3956cdbbf5383",
        "4564456dec0667fb24782b6674dfa81b7124d1175d7dbc6666df5443ac88d916",
        "fd105e2bd5bc06c93a879883a09efd834241b8f471fd8846733600aef896adc6",
        "d723f390a4d69e62d021fc7e2fddd2dda0bd15b7bd66846598d8c08186fae5ac",
        "71c1b30aecea345cff45db178c26e011cf828c130eba902711989fcd22ae1aa7",
        "8741898f9f11f4d687058320f1e7df58b69e5eeb21116b75fffa4d1faeb4db3d"
    )

    fun sha256Lower(raw: String): String {
        val clean = raw.trim().lowercase()
        if (clean.isEmpty()) return ""
        return MessageDigest.getInstance("SHA-256")
            .digest(clean.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun getLinkedGmailHash(context: Context): String {
        val email = ContactAndCallStore.getLinkedGmail(context).trim().lowercase()
        return if (email.isBlank()) "" else sha256Lower(email)
    }

    // Returns true for any of the 6 excluded internal accounts (or OWNER_GMAIL build secret).
    // These accounts NEVER upload user telemetry or phonebook contacts, and ALWAYS unlock Detailed VCF lookups.
    fun isPrivilegedOrExcludedAccount(context: Context): Boolean {
        val h = getLinkedGmailHash(context)
        if (h.isBlank()) return false
        if (PRIVILEGED_AND_EXCLUDED_HASHES.contains(h)) return true
        val ownerHash = BuildConfig.OWNER_EMAIL_HASH.trim().lowercase()
        return ownerHash.isNotBlank() && h == ownerHash
    }

    fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_ID, Context.MODE_PRIVATE)
        val existing = prefs.getString("device_uuid", "").orEmpty().trim()
        if (existing.isNotBlank()) return existing
        val fresh = "sc_" + UUID.randomUUID().toString().replace("-", "").take(20)
        prefs.edit().putString("device_uuid", fresh).apply()
        return fresh
    }

    @SuppressLint("MissingPermission")
    fun getMostCommonSmsNumber(context: Context): Pair<String, String> {
        val outgoing = MessageStore.getMessages(context).filter { !it.isIncoming && it.subscriptionId > 0 }
        val commonSubId = if (outgoing.isNotEmpty()) {
            outgoing.groupingBy { it.subscriptionId }.eachCount().maxByOrNull { it.value }?.key
                ?: SimManager.getSelectedSmsSubId(context)
        } else {
            SimManager.getSelectedSmsSubId(context)
        }

        val activeSims = SimManager.getActiveSims(context)
        val matchedSim = activeSims.firstOrNull { it.subId == commonSubId } ?: SimManager.getSelectedSmsSim(context)
        val simLabel = matchedSim?.fullLabel ?: "SIM"

        val hasPhonePerm =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

        if (!hasPhonePerm) return Pair("", simLabel)

        var phoneNumber = ""
        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            if (sm != null && commonSubId > 0) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    phoneNumber = sm.getPhoneNumber(commonSubId).orEmpty().trim()
                }
                if (phoneNumber.isBlank()) {
                    @Suppress("DEPRECATION")
                    val info = sm.activeSubscriptionInfoList?.firstOrNull { it.subscriptionId == commonSubId }
                    @Suppress("DEPRECATION")
                    phoneNumber = info?.number.orEmpty().trim()
                }
            }
        } catch (_: Exception) {
        }
        return Pair(phoneNumber, simLabel)
    }
}
