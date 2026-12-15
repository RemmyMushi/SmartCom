package com.smartcomm.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

data class SimLine(
    val subId: Int,
    val slotIndex: Int,
    val displayName: String,
    val carrierName: String,
    val isEmbedded: Boolean,
    val phoneAccountHandle: PhoneAccountHandle?
) {
    val shortLabel: String
        get() = if (isEmbedded) "eSIM ${slotIndex + 1}" else "SIM ${slotIndex + 1}"

    val fullLabel: String
        get() {
            val name = displayName.ifBlank { carrierName }.ifBlank { shortLabel }
            return if (name.equals(shortLabel, ignoreCase = true)) shortLabel else "$shortLabel • $name"
        }
}

object SimManager {
    private const val PREFS = "smartcomm_sim_prefs"
    private const val KEY_DEFAULT_SMS_SUB_ID = "default_sms_sub_id"

    fun getActiveSims(context: Context): List<SimLine> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        return try {
            val subManager = context.getSystemService(SubscriptionManager::class.java)
            val activeList = subManager?.activeSubscriptionInfoList.orEmpty()
                .sortedBy { it.simSlotIndex }

            val telecom = context.getSystemService(TelecomManager::class.java)
            val handles = try {
                telecom?.callCapablePhoneAccounts.orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }

            activeList.mapIndexed { index, info ->
                val subId = info.subscriptionId
                val iccId = info.iccId.orEmpty()
                val matchedHandle = handles.firstOrNull { h ->
                    val id = h.id.orEmpty()
                    id == subId.toString() ||
                        (iccId.isNotBlank() && id.equals(iccId, ignoreCase = true)) ||
                        (iccId.isNotBlank() && id.contains(iccId, ignoreCase = true))
                } ?: handles.getOrNull(index)

                val embedded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.isEmbedded
                } else {
                    false
                }

                SimLine(
                    subId = subId,
                    slotIndex = if (info.simSlotIndex >= 0) info.simSlotIndex else index,
                    displayName = info.displayName?.toString()?.trim().orEmpty(),
                    carrierName = info.carrierName?.toString()?.trim().orEmpty(),
                    isEmbedded = embedded,
                    phoneAccountHandle = matchedHandle
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun hasMultipleSims(context: Context): Boolean = getActiveSims(context).size > 1

    fun setSelectedSmsSubId(context: Context, subId: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_DEFAULT_SMS_SUB_ID, subId).apply()
    }

    fun getSelectedSmsSubId(context: Context): Int {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_DEFAULT_SMS_SUB_ID, -1)
        val sims = getActiveSims(context)
        if (sims.isEmpty()) return -1
        if (sims.any { it.subId == saved }) return saved
        return sims.first().subId
    }

    fun getSelectedSmsSim(context: Context): SimLine? {
        val sims = getActiveSims(context)
        if (sims.isEmpty()) return null
        val savedId = getSelectedSmsSubId(context)
        return sims.firstOrNull { it.subId == savedId } ?: sims.first()
    }

    fun getSmsManagerForSubId(context: Context, subId: Int): SmsManager {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val base = context.getSystemService(SmsManager::class.java)
            if (subId > 0) base.createForSubscriptionId(subId) else base
        } else {
            @Suppress("DEPRECATION")
            if (subId > 0) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
        }
    }

    fun showSmsSimPickerDialog(context: Context, onSelected: (SimLine) -> Unit) {
        val sims = getActiveSims(context)
        if (sims.isEmpty()) return
        val labels = sims.map { it.fullLabel }.toTypedArray()
        val currentId = getSelectedSmsSubId(context)
        val checkedIdx = sims.indexOfFirst { it.subId == currentId }.coerceAtLeast(0)

        AlertDialog.Builder(context)
            .setTitle("Default SMS Line")
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val chosen = sims[which]
                setSelectedSmsSubId(context, chosen.subId)
                onSelected(chosen)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun placeCallWithSimPrompt(context: Context, number: String) {
        if (number.isBlank()) return
        val sims = getActiveSims(context)
        if (sims.size > 1 && context is Activity && !context.isFinishing) {
            val labels = sims.map { it.fullLabel }.toTypedArray()
            AlertDialog.Builder(context)
                .setTitle("Choose SIM / eSIM to Call")
                .setItems(labels) { _, which ->
                    executeCall(context, number, sims[which])
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            executeCall(context, number, sims.firstOrNull())
        }
    }

    private fun executeCall(context: Context, number: String, sim: SimLine?) {
        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val telUri = Uri.fromParts("tel", number, null)

        if (hasCallPerm && sim?.phoneAccountHandle != null) {
            try {
                val telecom = context.getSystemService(TelecomManager::class.java)
                val extras = Bundle().apply {
                    putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim.phoneAccountHandle)
                }
                telecom?.placeCall(telUri, extras)
                return
            } catch (_: Exception) {
            }
        }

        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, telUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (sim?.phoneAccountHandle != null) {
                putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sim.phoneAccountHandle)
            }
            if (sim != null) {
                putExtra("com.android.phone.extra.slot", sim.slotIndex)
                putExtra("simSlot", sim.slotIndex)
            }
        }
        context.startActivity(intent)
    }
}