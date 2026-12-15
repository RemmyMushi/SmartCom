package com.smartcomm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            val grouped = mutableMapOf<String, StringBuilder>()
            for (msg in messages) {
                val sender = msg.originatingAddress ?: "Unknown"
                grouped.getOrPut(sender) { StringBuilder() }.append(msg.messageBody ?: "")
            }
            for ((sender, body) in grouped) {
                MessageStore.saveMessage(
                    context,
                    ChatMessage(
                        sender = sender,
                        body = body.toString(),
                        isIncoming = true,
                        timestamp = System.currentTimeMillis(),
                        status = MessageStatus.READ
                    )
                )
                MessageStore.markOutgoingAsReadForContact(context, sender)
            }
            SmartRouter.notifyUi(context)
        }
    }
}