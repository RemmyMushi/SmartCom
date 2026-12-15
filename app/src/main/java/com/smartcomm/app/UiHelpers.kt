package com.smartcomm.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

object UiHelpers {

    private val avatarPalette = intArrayOf(
        Color.parseColor("#134E4A"),
        Color.parseColor("#1E3A5F"),
        Color.parseColor("#3B2667"),
        Color.parseColor("#1B4332"),
        Color.parseColor("#4A2545"),
        Color.parseColor("#2C3E50")
    )

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun avatarColorFor(seed: String): Int {
        val idx = abs(seed.hashCode()) % avatarPalette.size
        return avatarPalette[idx]
    }

    fun initialFor(nameOrNumber: String): String {
        val clean = nameOrNumber.trim()
        val letter = clean.firstOrNull { it.isLetterOrDigit() } ?: '?'
        return letter.uppercaseChar().toString()
    }

    fun makeCircleDrawable(fillColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
        }
    }

    fun makeRoundedDrawable(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fillColor)
            if (strokeColor != null) {
                setStroke(dp(context, 1), strokeColor)
            }
        }
    }

    fun statusDrawableRes(status: Int): Int {
        return when (status) {
            MessageStatus.QUEUED_RETRY -> R.drawable.ic_status_loading
            MessageStatus.SENT_TO_CARRIER -> R.drawable.ic_status_tick1_half
            MessageStatus.DISPATCHED -> R.drawable.ic_status_tick1_full
            MessageStatus.DELIVERED -> R.drawable.ic_status_tick2_half
            MessageStatus.READ -> R.drawable.ic_status_tick2_full
            else -> R.drawable.ic_status_tick1_full
        }
    }

    fun statusLabel(status: Int): String {
        return when (status) {
            MessageStatus.QUEUED_RETRY -> "Low/no network — retrying every 5 mins"
            MessageStatus.SENT_TO_CARRIER -> "Sent to carrier"
            MessageStatus.DISPATCHED -> "Dispatched to recipient"
            MessageStatus.DELIVERED -> "Delivered to handset"
            MessageStatus.READ -> "Read by recipient"
            else -> "Sent"
        }
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0L) return "0s"
        val mins = seconds / 60
        val secs = seconds % 60
        return if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
    }

    fun formatTimeShort(ts: Long): String {
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        return if (now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        ) {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ts))
        } else {
            SimpleDateFormat("dd MMM", Locale.getDefault()).format(Date(ts))
        }
    }

    fun dayGroupHeader(ts: Long): String {
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val sameYear = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR)
        val dayDiff = now.get(Calendar.DAY_OF_YEAR) - cal.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> "Today"
            sameYear && dayDiff == 1 -> "Yesterday"
            else -> "Earlier"
        }
    }

    fun placeCall(context: Context, number: String) {
        if (number.isBlank()) return
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (hasPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(number)}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}