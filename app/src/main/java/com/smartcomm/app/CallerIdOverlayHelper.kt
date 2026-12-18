package com.smartcomm.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

data class CallerLookupResult(
    val name: String,
    val phone: String = "",
    val detail: String = "",
    val isSpam: Boolean = false,
    val privileged: Boolean = false,
    val emails: List<String> = emptyList(),
    val addresses: List<String> = emptyList(),
    val org: String = "",
    val title: String = "",
    val notes: List<String> = emptyList(),
    val vcard: String = "",
    val contributors: Int = 1
)

object CallerIdOverlayHelper {
    private const val PREFS = "smartcomm_caller_id_prefs"
    private const val KEY_ENABLED = "floating_caller_id_enabled"
    private val lookupExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeOverlayView: View? = null

    @Volatile
    private var activeOverlayNumber: String = ""

    private val autoDismissRunnable = Runnable {
        activeOverlayView?.context?.let { dismiss(it) }
    }

    fun canDrawOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun resolveCallerApiEndpoint(context: Context): Pair<String, String> {
        val customUrl = MessageStore.getCallerApiUrl(context).trim()
        if (customUrl.startsWith("https://")) {
            return Pair(customUrl, MessageStore.getCallerApiKey(context).trim())
        }
        val relayBase = MediaRelayHelper.getRelayUrl(context).trim().trimEnd('/')
        if (relayBase.startsWith("https://")) {
            return Pair("$relayBase/api/caller-id", MediaRelayHelper.getRelayKey(context).trim())
        }
        return Pair("", "")
    }

    fun lookupDetailedVcardAsync(
        context: Context,
        rawNumber: String,
        onResult: (CallerLookupResult?) -> Unit
    ) {
        val appCtx = context.applicationContext
        val number = rawNumber.trim()
        if (number.isBlank()) {
            mainHandler.post { onResult(null) }
            return
        }
        lookupExecutor.execute {
            val (url, key) = resolveCallerApiEndpoint(appCtx)
            val res = if (url.startsWith("https://")) {
                queryCallerApi(appCtx, url, key, number)
            } else {
                null
            }
            mainHandler.post { onResult(res) }
        }
    }

    fun showFullVcardDialog(activity: Activity, result: CallerLookupResult) {
        val summary = buildString {
            append("Name: ${result.name.ifBlank { "Unknown" }}\n")
            if (result.phone.isNotBlank()) append("Phone: ${result.phone}\n")
            if (result.org.isNotBlank()) append("Org: ${result.org}\n")
            if (result.title.isNotBlank()) append("Title: ${result.title}\n")
            if (result.emails.isNotEmpty()) append("Emails: ${result.emails.joinToString(", ")}\n")
            if (result.addresses.isNotEmpty()) append("Addresses: ${result.addresses.joinToString(" | ")}\n")
            if (result.notes.isNotEmpty()) append("Notes: ${result.notes.joinToString(" | ")}\n")
            append("Directory Reports: ${result.contributors}")
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("Detailed Caller vCard")
            .setMessage(summary)
            .setPositiveButton("Close", null)

        if (result.vcard.isNotBlank()) {
            builder.setNeutralButton("Copy VCF") { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SmartComm vCard", result.vcard))
                Toast.makeText(activity, "Detailed vCard copied", Toast.LENGTH_SHORT).show()
            }
            builder.setNegativeButton("Share VCF") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/x-vcard"
                    putExtra(Intent.EXTRA_SUBJECT, "${result.name}.vcf")
                    putExtra(Intent.EXTRA_TEXT, result.vcard)
                }
                activity.startActivity(Intent.createChooser(share, "Share Detailed vCard"))
            }
        }
        builder.show()
    }

    fun lookupAndShowForIncoming(context: Context, rawNumber: String) {
        val appCtx = context.applicationContext
        val number = rawNumber.trim()
        if (number.isBlank()) return
        if (!isEnabled(appCtx) || !canDrawOverlay(appCtx)) return
        if (ContactAndCallStore.isSavedInContacts(appCtx, number)) return

        val normalized = ContactAndCallStore.normalizeNumber(number)
        if (activeOverlayView != null && activeOverlayNumber == normalized) return
        activeOverlayNumber = normalized

        val (apiUrl, apiKey) = resolveCallerApiEndpoint(appCtx)

        showBannerOnMain(
            context = appCtx,
            title = if (apiUrl.startsWith("https://")) "Identifying caller..." else "Unknown Caller",
            subtitle = number,
            badgeText = "SmartComm Caller ID",
            extraVcardLine = "",
            isSpam = false
        )

        if (!apiUrl.startsWith("https://")) return

        lookupExecutor.execute {
            val result = queryCallerApi(appCtx, apiUrl, apiKey, number)
            if (result != null && activeOverlayNumber == normalized) {
                val isPriv = result.privileged && SmartCommIdentity.isPrivilegedOrExcludedAccount(appCtx)
                val extraDetails = if (isPriv) {
                    listOfNotNull(
                        result.org.takeIf { it.isNotBlank() },
                        result.emails.firstOrNull(),
                        result.addresses.firstOrNull(),
                        result.notes.firstOrNull()?.take(60)
                    ).joinToString(" • ")
                } else {
                    ""
                }

                showBannerOnMain(
                    context = appCtx,
                    title = result.name.ifBlank { "Unknown Caller" },
                    subtitle = buildString {
                        append(number)
                        if (!isPriv && result.detail.isNotBlank()) {
                            append("  •  ")
                            append(result.detail)
                        }
                    },
                    badgeText = when {
                        result.isSpam -> "⚠ Suspected Spam"
                        isPriv -> "SmartComm Caller ID • Detailed VCF"
                        else -> "SmartComm Caller ID"
                    },
                    extraVcardLine = extraDetails,
                    isSpam = result.isSpam
                )
            } else if (activeOverlayNumber == normalized) {
                showBannerOnMain(
                    context = appCtx,
                    title = "Unknown Caller",
                    subtitle = number,
                    badgeText = "No directory match",
                    extraVcardLine = "",
                    isSpam = false
                )
            }
        }
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    private fun queryCallerApi(
        context: Context,
        baseUrl: String,
        apiKey: String,
        number: String
    ): CallerLookupResult? {
        return try {
            val encoded = URLEncoder.encode(number, "UTF-8")
            val fullUrl = when {
                baseUrl.contains("{number}") -> baseUrl.replace("{number}", encoded)
                baseUrl.contains("?") -> "$baseUrl&number=$encoded"
                else -> "$baseUrl?number=$encoded"
            }
            val conn = URL(fullUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 4500
            conn.readTimeout = 4500
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("X-Device-Id", SmartCommIdentity.getOrCreateDeviceId(context))
            val emailHash = SmartCommIdentity.getLinkedGmailHash(context)
            if (emailHash.isNotBlank()) {
                conn.setRequestProperty("X-User-Email-Hash", emailHash)
            }
            if (apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("X-API-Key", apiKey)
            }
            if (conn.responseCode !in 200..299) return null

            val raw = conn.inputStream.bufferedReader().readText().trim()
            if (raw.isBlank()) return null

            if (raw.startsWith("{")) {
                val json = JSONObject(raw)
                if (json.has("found") && !json.optBoolean("found", false)) return null
                val name = listOf("name", "caller_name", "display_name", "callerName", "label")
                    .firstNotNullOfOrNull { key -> json.optString(key).trim().takeIf { it.isNotBlank() } }
                    .orEmpty()
                val detail = listOf("carrier", "location", "category", "type", "country")
                    .firstNotNullOfOrNull { key -> json.optString(key).trim().takeIf { it.isNotBlank() } }
                    .orEmpty()
                val spam = json.optBoolean("spam", false) ||
                    json.optBoolean("is_spam", false) ||
                    json.optString("risk", "").equals("high", ignoreCase = true)
                val privileged = json.optBoolean("privileged", false)
                val emails = jsonArrayToStrings(json.optJSONArray("emails"))
                val addresses = jsonArrayToStrings(json.optJSONArray("addresses"))
                val notes = jsonArrayToStrings(json.optJSONArray("notes"))
                val org = json.optString("org").trim()
                val title = json.optString("title").trim()
                val vcard = json.optString("vcard").trim()
                val contributors = json.optInt("contributors", 1)

                if (name.isBlank() && detail.isBlank() && !spam) null
                else CallerLookupResult(
                    name = name,
                    phone = json.optString("phone", number).trim(),
                    detail = detail,
                    isSpam = spam,
                    privileged = privileged,
                    emails = emails,
                    addresses = addresses,
                    org = org,
                    title = title,
                    notes = notes,
                    vcard = vcard,
                    contributors = contributors
                )
            } else {
                CallerLookupResult(name = raw.take(60), phone = number)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun showBannerOnMain(
        context: Context,
        title: String,
        subtitle: String,
        badgeText: String,
        extraVcardLine: String,
        isSpam: Boolean
    ) {
        mainHandler.post {
            try {
                if (!canDrawOverlay(context)) return@post
                removeCurrentOverlay(context)

                val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
                val cardBg = if (isSpam) Color.parseColor("#3B1217") else Color.parseColor("#111722")
                val stroke = if (isSpam) Color.parseColor("#EF5350") else Color.parseColor("#1D6BFF")

                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiHelpers.makeRoundedDrawable(context, cardBg, 18, stroke)
                    val p = UiHelpers.dp(context, 14)
                    setPadding(p, p, p, p)
                    elevation = UiHelpers.dp(context, 10).toFloat()
                }

                val avatar = TextView(context).apply {
                    text = if (isSpam) "!" else UiHelpers.initialFor(title)
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    background = UiHelpers.makeCircleDrawable(
                        if (isSpam) Color.parseColor("#D32F2F") else Color.parseColor("#1D6BFF")
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(context, 42),
                        UiHelpers.dp(context, 42)
                    )
                }

                val mid = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiHelpers.dp(context, 12)
                        marginEnd = UiHelpers.dp(context, 8)
                    }
                }

                val tvBadge = TextView(context).apply {
                    text = badgeText
                    textSize = 11f
                    setTextColor(if (isSpam) Color.parseColor("#FF8A80") else Color.parseColor("#80D8FF"))
                }

                val tvTitle = TextView(context).apply {
                    text = title
                    textSize = 16f
                    setTextColor(Color.WHITE)
                    isSingleLine = true
                }

                val tvSub = TextView(context).apply {
                    text = subtitle
                    textSize = 12f
                    setTextColor(Color.parseColor("#B0BEC5"))
                    isSingleLine = true
                }

                mid.addView(tvBadge)
                mid.addView(tvTitle)
                mid.addView(tvSub)

                if (extraVcardLine.isNotBlank()) {
                    val tvExtra = TextView(context).apply {
                        text = extraVcardLine
                        textSize = 11f
                        setTextColor(Color.parseColor("#A5D6A7"))
                        maxLines = 2
                        setPadding(0, UiHelpers.dp(context, 3), 0, 0)
                    }
                    mid.addView(tvExtra)
                }

                val btnClose = TextView(context).apply {
                    text = "✕"
                    textSize = 16f
                    setTextColor(Color.parseColor("#C5CEDB"))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(context, 32),
                        UiHelpers.dp(context, 32)
                    )
                    setOnClickListener { dismiss(context) }
                }

                card.addView(avatar)
                card.addView(mid)
                card.addView(btnClose)

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = UiHelpers.dp(context, 42)
                }

                val outer = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    val hm = UiHelpers.dp(context, 14)
                    setPadding(hm, 0, hm, 0)
                    addView(card)
                }

                wm.addView(outer, params)
                activeOverlayView = outer

                mainHandler.removeCallbacks(autoDismissRunnable)
                mainHandler.postDelayed(autoDismissRunnable, 24_000L)
            } catch (_: Exception) {
            }
        }
    }

    private fun removeCurrentOverlay(context: Context) {
        val view = activeOverlayView ?: return
        activeOverlayView = null
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            wm?.removeViewImmediate(view)
        } catch (_: Exception) {
        }
    }

    fun dismiss(context: Context) {
        activeOverlayNumber = ""
        mainHandler.removeCallbacks(autoDismissRunnable)
        mainHandler.post { removeCurrentOverlay(context.applicationContext) }
    }
}
