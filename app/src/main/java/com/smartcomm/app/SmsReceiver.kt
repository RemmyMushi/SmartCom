package com.smartcomm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.SMS_DELIVER_ACTION) {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            val receivedSubId = intent.getIntExtra(
                "android.telephony.extra.SUBSCRIPTION_INDEX",
                intent.getIntExtra("subscription", -1)
            )

            val grouped = mutableMapOf<String, StringBuilder>()
            for (msg in messages) {
                val sender = msg.originatingAddress ?: "Unknown"
                grouped.getOrPut(sender) { StringBuilder() }.append(msg.messageBody ?: "")
            }

            var acceptedAny = false
            for ((sender, body) in grouped) {
                val fullBody = body.toString()

                // Reject replayed SC2:/SC1: ciphertexts before saving or notifying
                if (SmsCrypto.isEncryptedPayload(fullBody) &&
                    SmsCrypto.checkAndRecordIncomingReplay(context, sender, fullBody)
                ) {
                    continue
                }

                MessageStore.saveMessage(
                    context,
                    ChatMessage(
                        sender = sender,
                        body = fullBody,
                        isIncoming = true,
                        timestamp = System.currentTimeMillis(),
                        status = MessageStatus.READ,
                        subscriptionId = receivedSubId
                    )
                )
                MessageStore.markOutgoingAsReadForContact(context, sender)
                MessageNotifications.showIncomingSms(context, sender, fullBody, receivedSubId)
                acceptedAny = true
            }
            if (acceptedAny) {
                SmartRouter.notifyUi(context)
            }
        }
    }
}