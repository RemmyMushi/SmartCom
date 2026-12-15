package com.smartcomm.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat

data class CallRecord(
    val number: String,
    val name: String,
    val type: Int,
    val date: Long,
    val durationSec: Long
)

data class ContactThread(
    val normalizedKey: String,
    val displayNumber: String,
    val displayName: String,
    val lastMessage: ChatMessage,
    val totalCount: Int
)

object ContactAndCallStore {

    fun normalizeNumber(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length >= 9 -> digits.takeLast(9)
            digits.isNotEmpty() -> digits
            else -> raw.trim().lowercase()
        }
    }

    fun resolveContactName(context: Context, rawNumber: String): String {
        if (rawNumber.isBlank()) return "Unknown"
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return rawNumber
        }
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(rawNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: rawNumber
                } else {
                    rawNumber
                }
            } ?: rawNumber
        } catch (_: Exception) {
            rawNumber
        }
    }

    fun getCallLogs(context: Context, filterType: Int? = null): List<CallRecord> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val list = mutableListOf<CallRecord>()
        try {
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < 150) {
                    val num = cursor.getString(0) ?: continue
                    val cached = cursor.getString(1)
                    val type = cursor.getInt(2)
                    val date = cursor.getLong(3)
                    val dur = cursor.getLong(4)
                    if (filterType != null && type != filterType) continue
                    val resolved = if (!cached.isNullOrBlank()) cached else resolveContactName(context, num)
                    list.add(CallRecord(num, resolved, type, date, dur))
                    count++
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun getCallLogsForNumber(context: Context, number: String): List<CallRecord> {
        val targetKey = normalizeNumber(number)
        return getCallLogs(context).filter { normalizeNumber(it.number) == targetKey }
    }

    fun getFrequentContacts(context: Context, limit: Int = 8): List<Pair<String, String>> {
        val logs = getCallLogs(context)
        val seen = LinkedHashMap<String, Pair<String, String>>()
        for (rec in logs) {
            val key = normalizeNumber(rec.number)
            if (!seen.containsKey(key)) {
                seen[key] = Pair(rec.name, rec.number)
                if (seen.size >= limit) break
            }
        }
        return seen.values.toList()
    }

    fun syncSystemSmsIfNeeded(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            val existing = MessageStore.getMessages(context).toMutableList()
            val existingKeys = existing.map {
                "${normalizeNumber(it.sender)}_${it.timestamp / 3000}_${it.body.take(24)}"
            }.toMutableSet()

            var changed = false
            val projection = arrayOf(
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.TYPE,
                Telephony.Sms.DATE
            )
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                null,
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < 100) {
                    val address = cursor.getString(0) ?: continue
                    val body = cursor.getString(1) ?: ""
                    val type = cursor.getInt(2)
                    val date = cursor.getLong(3)
                    val isIncoming = (type == Telephony.Sms.MESSAGE_TYPE_INBOX)
                    val key = "${normalizeNumber(address)}_${date / 3000}_${body.take(24)}"
                    if (!existingKeys.contains(key)) {
                        existingKeys.add(key)
                        existing.add(
                            ChatMessage(
                                sender = address,
                                body = body,
                                isIncoming = isIncoming,
                                timestamp = date,
                                hasMedia = false,
                                status = if (isIncoming) MessageStatus.READ else MessageStatus.DISPATCHED
                            )
                        )
                        changed = true
                    }
                    count++
                }
            }
            if (changed) {
                existing.sortByDescending { it.timestamp }
                MessageStore.saveAllMessages(context, existing.take(400))
            }
        } catch (_: Exception) {
        }
    }
}