package com.smartcomm.app

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

class NotificationReplyReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_QUICK_REPLY = "com.smartcomm.app.ACTION_QUICK_REPLY"
        const val KEY_TEXT_REPLY = "key_smartcomm_quick_reply"
        const val EXTRA_SENDER = "extra_sender"
        const val EXTRA_SUB_ID = "extra_sub_id"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_QUICK_REPLY) return

        val replyText = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_TEXT_REPLY)
            ?.toString()
            ?.trim()
            .orEmpty()

        val sender = intent.getStringExtra(EXTRA_SENDER).orEmpty()
        val receivedSubId = intent.getIntExtra(EXTRA_SUB_ID, -1)
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)

        if (sender.isNotBlank() && replyText.isNotBlank()) {
            SmartRouter.sendMessage(
                context = context,
                recipient = sender,
                text = replyText,
                quotedText = null,
                attachmentUri = null,
                existingMsgId = null,
                subscriptionId = receivedSubId
            )
        }

        if (notifId >= 0) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
        }
    }
}