package com.smartcomm.app

import android.content.Context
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
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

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

    fun lookupAndShowForIncoming(context: Context, rawNumber: String) {
        val appCtx = context.applicationContext
        val number = rawNumber.trim()
        if (number.isBlank()) return
        if (!isEnabled(appCtx) || !canDrawOverlay(appCtx)) return
        if (ContactAndCallStore.isSavedInContacts(appCtx, number)) return

        val normalized = ContactAndCallStore.normalizeNumber(number)
        if (activeOverlayView != null && activeOverlayNumber == normalized) return
        activeOverlayNumber = normalized

        val apiUrl = MessageStore.getCallerApiUrl(appCtx).trim()
        val apiKey = MessageStore.getCallerApiKey(appCtx).trim()

        // Show immediate placeholder card while API lookup runs (or standalone unknown caller card)
        showBannerOnMain(
            context = appCtx,
            title = if (apiUrl.startsWith("https://")) "Identifying caller..." else "Unknown Caller",
            subtitle = number,
            badgeText = "SmartComm Caller ID",
            isSpam = false
        )

        if (!apiUrl.startsWith("https://")) return

        lookupExecutor.execute {
            val result = queryCallerApi(apiUrl, apiKey, number)
            if (result != null && activeOverlayNumber == normalized) {
                showBannerOnMain(
                    context = appCtx,
                    title = result.name.ifBlank { "Unknown Caller" },
                    subtitle = buildString {
                        append(number)
                        if (result.detail.isNotBlank()) {
                            append("  •  ")
                            append(result.detail)
                        }
                    },
                    badgeText = if (result.isSpam) "⚠ Suspected Spam" else "SmartComm Caller ID",
                    isSpam = result.isSpam
                )
            } else if (activeOverlayNumber == normalized) {
                showBannerOnMain(
                    context = appCtx,
                    title = "Unknown Caller",
                    subtitle = number,
                    badgeText = "No online match",
                    isSpam = false
                )
            }
        }
    }

    private data class CallerLookupResult(
        val name: String,
        val detail: String,
        val isSpam: Boolean
    )

    private fun queryCallerApi(baseUrl: String, apiKey: String, number: String): CallerLookupResult? {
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
            if (apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiKey")
                conn.setRequestProperty("X-API-Key", apiKey)
            }
            if (conn.responseCode !in 200..299) return null

            val raw = conn.inputStream.bufferedReader().readText().trim()
            if (raw.isBlank()) return null

            if (raw.startsWith("{")) {
                val json = JSONObject(raw)
                val name = listOf("name", "caller_name", "display_name", "callerName", "label")
                    .firstNotNullOfOrNull { key -> json.optString(key).trim().takeIf { it.isNotBlank() } }
                    .orEmpty()
                val detail = listOf("carrier", "location", "category", "type", "country")
                    .firstNotNullOfOrNull { key -> json.optString(key).trim().takeIf { it.isNotBlank() } }
                    .orEmpty()
                val spam = json.optBoolean("spam", false) ||
                    json.optBoolean("is_spam", false) ||
                    json.optString("risk", "").equals("high", ignoreCase = true)
                if (name.isBlank() && detail.isBlank() && !spam) null
                else CallerLookupResult(name, detail, spam)
            } else {
                CallerLookupResult(raw.take(60), "", false)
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
                mainHandler.postDelayed(autoDismissRunnable, 22_000L)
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
