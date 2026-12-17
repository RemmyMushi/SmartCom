package com.smartcomm.app

import android.Manifest
import android.content.ContentProviderOperation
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
    val durationSec: Long,
    val id: Long = -1L
)

data class ContactThread(
    val normalizedKey: String,
    val displayNumber: String,
    val displayName: String,
    val lastMessage: ChatMessage,
    val totalCount: Int
)

data class ContactEntry(
    val name: String,
    val number: String,
    val accountName: String?,
    val isStarred: Boolean = false
)

object ContactAndCallStore {
    private const val PREFS_ACCOUNT = "smartcomm_account_prefs"
    private const val PREFS_HIDDEN_CALLS = "smartcomm_hidden_calls"

    fun saveLinkedGmail(context: Context, email: String): Boolean {
        val encrypted = SecurityVault.encryptStrict(email.trim()) ?: return false
        context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .edit()
            .putString("linked_gmail", encrypted)
            .putBoolean("gmail_prompted_v220", true)
            .apply()
        return true
    }

    fun getLinkedGmail(context: Context): String {
        val raw = context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .getString("linked_gmail", "") ?: ""
        return SecurityVault.decrypt(raw).trim()
    }

    fun hasPromptedGmailSetup(context: Context): Boolean =
        context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .getBoolean("gmail_prompted_v220", false)

    fun markGmailPrompted(context: Context) {
        context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .edit().putBoolean("gmail_prompted_v220", true).apply()
    }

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

    fun isSavedInContacts(context: Context, rawNumber: String): Boolean {
        if (rawNumber.isBlank()) return false
        val resolved = resolveContactName(context, rawNumber)
        return resolved != rawNumber && resolved != "Unknown"
    }

    fun getAllContacts(
        context: Context,
        query: String = "",
        starredOnly: Boolean = false
    ): List<ContactEntry> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val linkedGmail = getLinkedGmail(context)
        val results = LinkedHashMap<String, ContactEntry>()

        fun runQuery(accountFilter: String?) {
            try {
                val projection = arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.RawContacts.ACCOUNT_NAME,
                    ContactsContract.CommonDataKinds.Phone.STARRED
                )
                val selParts = mutableListOf<String>()
                val selArgs = mutableListOf<String>()
                if (!accountFilter.isNullOrBlank()) {
                    selParts.add("${ContactsContract.RawContacts.ACCOUNT_NAME} = ?")
                    selArgs.add(accountFilter)
                }
                if (starredOnly) {
                    selParts.add("${ContactsContract.CommonDataKinds.Phone.STARRED} = 1")
                }
                val selection = if (selParts.isEmpty()) null else selParts.joinToString(" AND ")
                val selectionArgs = if (selArgs.isEmpty()) null else selArgs.toTypedArray()

                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC"
                )?.use { cursor ->
                    val q = query.trim()
                    val qDigits = q.filter { it.isDigit() }
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0)?.trim().orEmpty()
                        val number = cursor.getString(1)?.trim().orEmpty()
                        val account = cursor.getString(2)?.trim()
                        val starred = cursor.getInt(3) == 1
                        if (number.isBlank()) continue

                        val matches = q.isBlank() ||
                            name.contains(q, ignoreCase = true) ||
                            number.contains(q, ignoreCase = true) ||
                            (qDigits.isNotBlank() && number.filter { it.isDigit() }.contains(qDigits))

                        if (matches) {
                            val dedupeKey = normalizeNumber(number)
                            val existing = results[dedupeKey]
                            if (existing == null) {
                                results[dedupeKey] = ContactEntry(
                                    name = name.ifBlank { number },
                                    number = number,
                                    accountName = account,
                                    isStarred = starred
                                )
                            } else if (starred && !existing.isStarred) {
                                results[dedupeKey] = existing.copy(isStarred = true)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (linkedGmail.isNotBlank()) {
            runQuery(linkedGmail)
        }
        runQuery(null)

        return results.values.sortedBy { it.name.lowercase() }
    }

    fun getSyncedContacts(
        context: Context,
        query: String = "",
        preferLinkedGmailOnly: Boolean = false
    ): List<ContactEntry> {
        val all = getAllContacts(context, query, starredOnly = false)
        if (!preferLinkedGmailOnly) return all
        val gmail = getLinkedGmail(context)
        return if (gmail.isBlank()) all else all.filter { it.accountName.equals(gmail, ignoreCase = true) }
    }

    fun saveContactToGmail(context: Context, name: String, number: String): Boolean {
        if (name.isBlank() || number.isBlank()) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        val linkedGmail = getLinkedGmail(context)
        return try {
            val ops = ArrayList<ContentProviderOperation>()
            val rawBuilder = ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
            if (linkedGmail.isNotBlank()) {
                rawBuilder
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, "com.google")
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, linkedGmail)
            } else {
                rawBuilder
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
            }
            ops.add(rawBuilder.build())

            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                    )
                    .withValue(
                        ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                        name.trim()
                    )
                    .build()
            )

            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                    )
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number.trim())
                    .withValue(
                        ContactsContract.CommonDataKinds.Phone.TYPE,
                        ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                    )
                    .build()
            )

            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun callHiddenKey(rec: CallRecord): String =
        "${rec.id}_${normalizeNumber(rec.number)}_${rec.date}_${rec.type}"

    private fun getHiddenCallKeys(context: Context): MutableSet<String> {
        val raw = context.getSharedPreferences(PREFS_HIDDEN_CALLS, Context.MODE_PRIVATE)
            .getStringSet("hidden", emptySet()) ?: emptySet()
        return raw.toMutableSet()
    }

    // Deletes a single call event by system _ID; also records a local hide key if WRITE_CALL_LOG is unavailable
    fun deleteSingleCallRecord(context: Context, record: CallRecord): Boolean {
        var systemDeleted = false
        if (record.id > 0L &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALL_LOG)
            == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val rows = context.contentResolver.delete(
                    CallLog.Calls.CONTENT_URI,
                    "${CallLog.Calls._ID} = ?",
                    arrayOf(record.id.toString())
                )
                systemDeleted = rows > 0
            } catch (_: Exception) {
                systemDeleted = false
            }
        }

        if (!systemDeleted) {
            val hidden = getHiddenCallKeys(context)
            hidden.add(callHiddenKey(record))
            context.getSharedPreferences(PREFS_HIDDEN_CALLS, Context.MODE_PRIVATE)
                .edit().putStringSet("hidden", hidden).apply()
        }
        return systemDeleted
    }

    fun getCallLogs(context: Context, filterType: Int? = null): List<CallRecord> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        val hiddenKeys = getHiddenCallKeys(context)
        val list = mutableListOf<CallRecord>()
        try {
            val projection = arrayOf(
                CallLog.Calls._ID,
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
                while (cursor.moveToNext() && count < 200) {
                    val id = cursor.getLong(0)
                    val num = cursor.getString(1) ?: continue
                    val cached = cursor.getString(2)
                    val type = cursor.getInt(3)
                    val date = cursor.getLong(4)
                    val dur = cursor.getLong(5)
                    if (filterType != null && type != filterType) continue
                    val resolved = if (!cached.isNullOrBlank()) cached else resolveContactName(context, num)
                    val record = CallRecord(num, resolved, type, date, dur, id)
                    if (hiddenKeys.contains(callHiddenKey(record))) continue
                    list.add(record)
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
                val subColIdx = cursor.getColumnIndex(Telephony.Sms.SUBSCRIPTION_ID)
                var count = 0
                while (cursor.moveToNext() && count < 100) {
                    val address = cursor.getString(0) ?: continue
                    val body = cursor.getString(1) ?: ""
                    val type = cursor.getInt(2)
                    val date = cursor.getLong(3)
                    val subId = if (subColIdx >= 0) cursor.getInt(subColIdx) else -1

                    val deletedAt = MessageStore.getDeletedTimestamp(context, address)
                    if (deletedAt > 0L && date <= deletedAt) {
                        count++
                        continue
                    }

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
                                status = if (isIncoming) MessageStatus.READ else MessageStatus.DISPATCHED,
                                subscriptionId = subId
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
