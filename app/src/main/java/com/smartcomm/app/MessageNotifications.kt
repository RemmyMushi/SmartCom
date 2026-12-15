package com.smartcomm.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

object MessageNotifications {
    const val ALERT_NORMAL = 0
    const val ALERT_VIBRATE = 1
    const val ALERT_MUTE = 2

    private const val PREFS_ALERTS = "smartcomm_convo_alerts"
    private const val CHANNEL_NORMAL = "smartcomm_sms_normal_v3"
    private const val CHANNEL_VIBRATE = "smartcomm_sms_vibrate_v3"

    fun getAlertMode(context: Context, number: String): Int {
        val key = ContactAndCallStore.normalizeNumber(number)
        return context.getSharedPreferences(PREFS_ALERTS, Context.MODE_PRIVATE)
            .getInt("alert_$key", ALERT_NORMAL)
    }

    fun setAlertMode(context: Context, number: String, mode: Int) {
        val key = ContactAndCallStore.normalizeNumber(number)
        context.getSharedPreferences(PREFS_ALERTS, Context.MODE_PRIVATE)
            .edit().putInt("alert_$key", mode).apply()
    }

    fun alertBadge(mode: Int): String {
        return when (mode) {
            ALERT_MUTE -> "  [Muted]"
            ALERT_VIBRATE -> "  [Vibrate]"
            else -> ""
        }
    }

    fun notificationIdFor(number: String): Int {
        val key = ContactAndCallStore.normalizeNumber(number)
        return (key.hashCode() and 0x0FFFFFFF) + 4000
    }

    fun cancelForContact(context: Context, number: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(notificationIdFor(number))
    }

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        val normal = NotificationChannel(
            CHANNEL_NORMAL,
            "SmartComm Messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Heads-up pop-up alerts and floating bubbles for incoming messages"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 220, 120, 220)
            setSound(soundUri, audioAttrs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setAllowBubbles(true)
            }
        }

        val vibrate = NotificationChannel(
            CHANNEL_VIBRATE,
            "SmartComm Vibrate Only",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Silent vibration-only pop-up alerts for selected conversations"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 260, 120, 260)
            setSound(null, null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setAllowBubbles(true)
            }
        }

        nm.createNotificationChannel(normal)
        nm.createNotificationChannel(vibrate)
    }

    fun showIncomingSms(context: Context, sender: String, body: String, subId: Int) {
        val alertMode = getAlertMode(context, sender)
        if (alertMode == ALERT_MUTE) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        ensureChannels(context)

        val key = ContactAndCallStore.normalizeNumber(sender)
        val displayName = ContactAndCallStore.resolveContactName(context, sender)
        val simLabel = SimManager.getActiveSims(context)
            .firstOrNull { it.subId == subId }?.shortLabel
        val notifId = notificationIdFor(sender)
        val shortcutId = "smartcomm_chat_$key"

        val appLocked = SecurityVault.isAppLockEnabled(context)
        val resolvedLatest = SmsCrypto.resolveForDisplay(context, sender, body)
        val visibleBody = when {
            appLocked -> "New protected message — unlock SmartComm to read"
            resolvedLatest.isEncrypted && resolvedLatest.decryptedOk -> "🔒 ${resolvedLatest.displayText}"
            resolvedLatest.isEncrypted -> "🔒 Encrypted SmartComm message"
            else -> resolvedLatest.displayText
        }

        val avatarBitmap = createAvatarBitmap(displayName)
        val avatarIcon = IconCompat.createWithAdaptiveBitmap(avatarBitmap)

        val senderPerson = Person.Builder()
            .setKey(key)
            .setName(displayName)
            .setIcon(avatarIcon)
            .setImportant(true)
            .build()

        val mePerson = Person.Builder()
            .setKey("smartcomm_me")
            .setName("You")
            .build()

        val chatIntent = Intent(context, ChatActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(ChatActivity.EXTRA_NUMBER, sender)
            putExtra(ChatActivity.EXTRA_NAME, displayName)
            putExtra(ChatActivity.EXTRA_SUB_ID, subId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(displayName)
            .setLongLabel(displayName)
            .setIcon(avatarIcon)
            .setPerson(senderPerson)
            .setLongLived(true)
            .setIntent(chatIntent)
            .build()
        try {
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        } catch (_: Exception) {
        }

        val mutableFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val immutableFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        val openPendingIntent = PendingIntent.getActivity(
            context,
            notifId,
            chatIntent,
            immutableFlags
        )

        val bubblePendingIntent = PendingIntent.getActivity(
            context,
            notifId + 101,
            chatIntent,
            mutableFlags
        )

        val bubbleMetadata = NotificationCompat.BubbleMetadata.Builder(
            bubblePendingIntent,
            avatarIcon
        )
            .setDesiredHeight(580)
            .setAutoExpandBubble(false)
            .setSuppressNotification(false)
            .build()

        val style = NotificationCompat.MessagingStyle(mePerson)
        if (appLocked) {
            style.addMessage(visibleBody, System.currentTimeMillis(), senderPerson)
        } else {
            val recent = MessageStore.getMessagesForContact(context, sender).takeLast(4)
            if (recent.isEmpty()) {
                style.addMessage(visibleBody, System.currentTimeMillis(), senderPerson)
            } else {
                for (m in recent) {
                    val who = if (m.isIncoming) senderPerson else null
                    val dec = SmsCrypto.resolveForDisplay(context, sender, m.body)
                    val textLine = if (dec.isEncrypted && dec.decryptedOk) "🔒 ${dec.displayText}" else dec.displayText
                    style.addMessage(textLine, m.timestamp, who)
                }
            }
        }

        val channelId = if (alertMode == ALERT_VIBRATE) CHANNEL_VIBRATE else CHANNEL_NORMAL
        val subText = if (!simLabel.isNullOrBlank()) "Received on $simLabel • IGL" else "SmartComm • IGL"

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setLargeIcon(avatarBitmap)
            .setContentTitle(displayName)
            .setContentText(visibleBody)
            .setSubText(subText)
            .setStyle(style)
            .setShortcutId(shortcutId)
            .setBubbleMetadata(bubbleMetadata)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openPendingIntent)
            .setAutoCancel(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        // Allow inline same-SIM reply when App Lock is off so locked devices never leak replies
        if (!appLocked) {
            val replyLabel = if (!simLabel.isNullOrBlank()) "Reply via $simLabel" else "Reply"
            val remoteInput = RemoteInput.Builder(NotificationReplyReceiver.KEY_TEXT_REPLY)
                .setLabel(replyLabel)
                .build()

            val replyIntent = Intent(context, NotificationReplyReceiver::class.java).apply {
                action = NotificationReplyReceiver.ACTION_QUICK_REPLY
                putExtra(NotificationReplyReceiver.EXTRA_SENDER, sender)
                putExtra(NotificationReplyReceiver.EXTRA_SUB_ID, subId)
                putExtra(NotificationReplyReceiver.EXTRA_NOTIF_ID, notifId)
            }
            val replyPendingIntent = PendingIntent.getBroadcast(
                context,
                notifId + 202,
                replyIntent,
                mutableFlags
            )
            val replyAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                replyLabel,
                replyPendingIntent
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(true)
                .setShowsUserInterface(false)
                .build()
            builder.addAction(replyAction)
        }

        if (alertMode == ALERT_VIBRATE) {
            builder.setSilent(false)
            builder.setSound(null)
            builder.setVibrate(longArrayOf(0, 260, 120, 260))
        } else {
            builder.setDefaults(NotificationCompat.DEFAULT_ALL)
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, builder.build())
    }

    private fun createAvatarBitmap(name: String): Bitmap {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiHelpers.avatarColorFor(name)
            style = Paint.Style.FILL
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 76f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val letter = UiHelpers.initialFor(name)
        val yPos = (size / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
        canvas.drawText(letter, size / 2f, yPos, textPaint)
        return bmp
    }
}