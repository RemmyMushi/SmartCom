package com.smartcomm.app

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    private const val PREFS_RESTORED_CALLS = "smartcomm_restored_calls"

    private const val CONTACTS_CACHE_TTL_MS = 60_000L
    private const val CALL_LOGS_CACHE_TTL_MS = 15_000L
    private const val SMS_SYNC_MIN_INTERVAL_MS = 10_000L

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val smsSyncRunning = AtomicBoolean(false)
    private val contactNameCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var cachedLinkedGmail: String? = null

    @Volatile
    private var cachedContacts: List<ContactEntry>? = null

    @Volatile
    private var cachedContactsAtMs: Long = 0L

    @Volatile
    private var cachedCallLogs: List<CallRecord>? = null

    @Volatile
    private var cachedCallLogsAtMs: Long = 0L

    @Volatile
    private var lastSmsSyncAtMs: Long = 0L

    fun invalidateCallLogCache() {
        cachedCallLogs = null
        cachedCallLogsAtMs = 0L
    }

    fun invalidateContactsCache() {
        cachedContacts = null
        cachedContactsAtMs = 0L
        contactNameCache.clear()
    }

    fun saveLinkedGmail(context: Context, email: String): Boolean {
        val clean = email.trim()
        val encrypted = SecurityVault.encryptStrict(clean) ?: return false
        context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .edit()
            .putString("linked_gmail", encrypted)
            .putBoolean("gmail_prompted_v220", true)
            .apply()
        cachedLinkedGmail = clean
        invalidateContactsCache()
        return true
    }

    fun getLinkedGmail(context: Context): String {
        cachedLinkedGmail?.let { return it }
        val raw = context.getSharedPreferences(PREFS_ACCOUNT, Context.MODE_PRIVATE)
            .getString("linked_gmail", "") ?: ""
        val dec = SecurityVault.decrypt(raw).trim()
        cachedLinkedGmail = dec
        return dec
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
        val key = normalizeNumber(rawNumber)
        contactNameCache[key]?.let { cached ->
            return if (cached.isNotEmpty()) cached else rawNumber
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return rawNumber
        }
        val resolved = try {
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
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: ""
                } else {
                    ""
                }
            } ?: ""
        } catch (_: Exception) {
            ""
        }
        contactNameCache[key] = resolved
        return if (resolved.isNotEmpty()) resolved else rawNumber
    }

    fun isSavedInContacts(context: Context, rawNumber: String): Boolean {
        if (rawNumber.isBlank()) return false
        val resolved = resolveContactName(context, rawNumber)
        return resolved != rawNumber && resolved != "Unknown"
    }

    private fun loadAllContactsUncached(context: Context): List<ContactEntry> {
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
                val selection = if (!accountFilter.isNullOrBlank()) {
                    "${ContactsContract.RawContacts.ACCOUNT_NAME} = ?"
                } else {
                    null
                }
                val selectionArgs = if (!accountFilter.isNullOrBlank()) {
                    arrayOf(accountFilter)
                } else {
                    null
                }

                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC"
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(0)?.trim().orEmpty()
                        val number = cursor.getString(1)?.trim().orEmpty()
                        val account = cursor.getString(2)?.trim()
                        val starred = cursor.getInt(3) == 1
                        if (number.isBlank()) continue

                        val dedupeKey = normalizeNumber(number)
                        val display = name.ifBlank { number }
                        if (name.isNotBlank()) {
                            contactNameCache[dedupeKey] = name
                        }
                        val existing = results[dedupeKey]
                        if (existing == null) {
                            results[dedupeKey] = ContactEntry(
                                name = display,
                                number = number,
                                accountName = account,
                                isStarred = starred
                            )
                        } else if (starred && !existing.isStarred) {
                            results[dedupeKey] = existing.copy(isStarred = true)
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

        val sorted = results.values.sortedBy { it.name.lowercase() }
        cachedContacts = sorted
        cachedContactsAtMs = System.currentTimeMillis()
        return sorted
    }

    fun getAllContacts(
        context: Context,
        query: String = "",
        starredOnly: Boolean = false
    ): List<ContactEntry> {
        val now = System.currentTimeMillis()
        val base = cachedContacts?.takeIf { now - cachedContactsAtMs < CONTACTS_CACHE_TTL_MS }
            ?: loadAllContactsUncached(context)

        val q = query.trim()
        val qDigits = q.filter { it.isDigit() }
        if (q.isEmpty() && !starredOnly) return base

        return base.filter { entry ->
            if (starredOnly && !entry.isStarred) return@filter false
            if (q.isEmpty()) return@filter true
            entry.name.contains(q, ignoreCase = true) ||
                entry.number.contains(q, ignoreCase = true) ||
                (qDigits.isNotEmpty() && entry.number.filter { it.isDigit() }.contains(qDigits))
        }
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
            invalidateContactsCache()
            contactNameCache[normalizeNumber(number)] = name.trim()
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
        invalidateCallLogCache()
        return systemDeleted
    }

    private fun loadCallLogsUncached(context: Context): List<CallRecord> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }
        // Warm contact name cache once if empty so resolving names avoids N+1 ContentResolver IPCs
        if (contactNameCache.isEmpty()) {
            getAllContacts(context)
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
                while (cursor.moveToNext() && count < 150) {
                    val id = cursor.getLong(0)
                    val num = cursor.getString(1) ?: continue
                    val cached = cursor.getString(2)
                    val type = cursor.getInt(3)
                    val date = cursor.getLong(4)
                    val dur = cursor.getLong(5)
                    val resolved = if (!cached.isNullOrBlank()) {
                        contactNameCache.putIfAbsent(normalizeNumber(num), cached)
                        cached
                    } else {
                        resolveContactName(context, num)
                    }
                    val record = CallRecord(num, resolved, type, date, dur, id)
                    if (hiddenKeys.contains(callHiddenKey(record))) continue
                    list.add(record)
                    count++
                }
            }
        } catch (_: Exception) {
        }
        val restored = loadLocallyRestoredCalls(context)
        if (restored.isNotEmpty()) {
            val existingKeys = list.map { "${normalizeNumber(it.number)}_${it.date / 2000L}_${it.type}" }.toMutableSet()
            for (r in restored) {
                val k = "${normalizeNumber(r.number)}_${r.date / 2000L}_${r.type}"
                if (!hiddenKeys.contains(callHiddenKey(r)) && existingKeys.add(k)) {
                    list.add(r)
                }
            }
            list.sortByDescending { it.date }
        }
        cachedCallLogs = list
        cachedCallLogsAtMs = System.currentTimeMillis()
        return list
    }

    fun getCallLogs(context: Context, filterType: Int? = null): List<CallRecord> {
        val now = System.currentTimeMillis()
        val all = cachedCallLogs?.takeIf { now - cachedCallLogsAtMs < CALL_LOGS_CACHE_TTL_MS }
            ?: loadCallLogsUncached(context)
        return if (filterType == null) all else all.filter { it.type == filterType }
    }

    fun getCallLogsForNumber(context: Context, number: String): List<CallRecord> {
        val targetKey = normalizeNumber(number)
        return getCallLogs(context).filter { normalizeNumber(it.number) == targetKey }
    }

    private fun loadLocallyRestoredCalls(context: Context): List<CallRecord> {
        val raw = context.getSharedPreferences(PREFS_RESTORED_CALLS, Context.MODE_PRIVATE)
            .getString("calls_enc", "") ?: ""
        if (raw.isBlank()) return emptyList()
        val json = SecurityVault.decrypt(raw)
        if (json.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(json)
            val out = mutableListOf<CallRecord>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val num = o.optString("number").trim()
                if (num.isBlank()) continue
                out.add(
                    CallRecord(
                        number = num,
                        name = o.optString("name", num).ifBlank { num },
                        type = o.optInt("type", CallLog.Calls.INCOMING_TYPE),
                        date = o.optLong("date", 0L),
                        durationSec = o.optLong("durationSec", 0L),
                        id = -1L
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getCallLogsForBackup(context: Context, maxCount: Int = 3000): List<CallRecord> {
        val merged = LinkedHashMap<String, CallRecord>()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG)
            == PackageManager.PERMISSION_GRANTED
        ) {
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
                    while (cursor.moveToNext() && count < maxCount) {
                        val id = cursor.getLong(0)
                        val num = cursor.getString(1) ?: continue
                        val cached = cursor.getString(2)
                        val type = cursor.getInt(3)
                        val date = cursor.getLong(4)
                        val dur = cursor.getLong(5)
                        val name = if (!cached.isNullOrBlank()) cached else resolveContactName(context, num)
                        val key = "${normalizeNumber(num)}_${date / 2000L}_$type"
                        if (!merged.containsKey(key)) {
                            merged[key] = CallRecord(num, name, type, date, dur, id)
                        }
                        count++
                    }
                }
            } catch (_: Exception) {
            }
        }
        for (r in loadLocallyRestoredCalls(context)) {
            val key = "${normalizeNumber(r.number)}_${r.date / 2000L}_${r.type}"
            if (!merged.containsKey(key)) merged[key] = r
        }
        return merged.values.sortedByDescending { it.date }.take(maxCount)
    }

    fun restoreCallLogsFromBackup(context: Context, incoming: List<CallRecord>): Int {
        val existingKeys = getCallLogsForBackup(context, 3000)
            .map { "${normalizeNumber(it.number)}_${it.date / 2000L}_${it.type}" }
            .toMutableSet()

        val canWriteSystem = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

        val localMerged = loadLocallyRestoredCalls(context).toMutableList()
        var restoredCount = 0

        for (rec in incoming) {
            val key = "${normalizeNumber(rec.number)}_${rec.date / 2000L}_${rec.type}"
            if (!existingKeys.add(key)) continue

            var wroteToSystem = false
            if (canWriteSystem) {
                try {
                    val values = ContentValues().apply {
                        put(CallLog.Calls.NUMBER, rec.number)
                        put(CallLog.Calls.CACHED_NAME, rec.name)
                        put(CallLog.Calls.TYPE, rec.type)
                        put(CallLog.Calls.DATE, rec.date)
                        put(CallLog.Calls.DURATION, rec.durationSec)
                        put(CallLog.Calls.NEW, 0)
                    }
                    wroteToSystem = context.contentResolver.insert(CallLog.Calls.CONTENT_URI, values) != null
                } catch (_: Exception) {
                    wroteToSystem = false
                }
            }
            if (!wroteToSystem) {
                localMerged.add(rec)
            }
            restoredCount++
        }

        if (localMerged.isNotEmpty()) {
            val arr = JSONArray()
            localMerged.sortedByDescending { it.date }.take(1000).forEach { r ->
                arr.put(JSONObject().apply {
                    put("number", r.number)
                    put("name", r.name)
                    put("type", r.type)
                    put("date", r.date)
                    put("durationSec", r.durationSec)
                })
            }
            val enc = SecurityVault.encryptStrict(arr.toString())
            if (enc != null) {
                context.getSharedPreferences(PREFS_RESTORED_CALLS, Context.MODE_PRIVATE)
                    .edit().putString("calls_enc", enc).apply()
            }
        }
        invalidateCallLogCache()
        return restoredCount
    }

    fun getFrequentContactsFromLogs(logs: List<CallRecord>, limit: Int = 8): List<Pair<String, String>> {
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

    fun getFrequentContacts(context: Context, limit: Int = 8): List<Pair<String, String>> =
        getFrequentContactsFromLogs(getCallLogs(context), limit)

    // Runs non-blocking on a background thread and throttles to avoid UI freezes on tab switches
    fun syncSystemSmsIfNeeded(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSmsSyncAtMs < SMS_SYNC_MIN_INTERVAL_MS) return
        if (!smsSyncRunning.compareAndSet(false, true)) return

        val appCtx = context.applicationContext
        bgExecutor.execute {
            try {
                lastSmsSyncAtMs = System.currentTimeMillis()
                val existing = MessageStore.getMessages(appCtx).toMutableList()
                val existingKeys = existing.map {
                    MessageStore.messageFingerprint(it.sender, it.timestamp, it.body)
                }.toMutableSet()

                var changed = false
                val projection = arrayOf(
                    Telephony.Sms.ADDRESS,
                    Telephony.Sms.BODY,
                    Telephony.Sms.TYPE,
                    Telephony.Sms.DATE,
                    Telephony.Sms.SUBSCRIPTION_ID
                )
                appCtx.contentResolver.query(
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

                        val deletedAt = MessageStore.getDeletedTimestamp(appCtx, address)
                        if (deletedAt > 0L && date <= deletedAt) {
                            count++
                            continue
                        }

                        if (MessageStore.isMessageDeleted(appCtx, address, date, body)) {
                            count++
                            continue
                        }

                        val isIncoming = (type == Telephony.Sms.MESSAGE_TYPE_INBOX)
                        val key = MessageStore.messageFingerprint(address, date, body)
                        if (!existingKeys.contains(key)) {
                            existingKeys.add(key)
                            existing.add(
                                ChatMessage(
                                    sender = address,
                                    body = body,
                                    isIncoming = isIncoming,
                                    timestamp = date,
                                    hasMedia = MediaRelayHelper.isMediaMessage(body),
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
                    MessageStore.saveAllMessages(appCtx, existing.take(400))
                    SmartRouter.notifyUi(appCtx)
                }
            } catch (_: Exception) {
            } finally {
                smsSyncRunning.set(false)
            }
        }
    }
}
