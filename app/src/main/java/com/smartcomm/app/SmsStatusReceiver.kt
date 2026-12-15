package com.smartcomm.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class SmsStatusReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SMS_SENT = "com.smartcomm.app.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "com.smartcomm.app.SMS_DELIVERED"
        const val EXTRA_MSG_ID = "msg_id"
        const val EXTRA_IS_LAST_PART = "is_last_part"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val msgId = intent.getStringExtra(EXTRA_MSG_ID) ?: return
        val isLastPart = intent.getBooleanExtra(EXTRA_IS_LAST_PART, true)

        when (intent.action) {
            ACTION_SMS_SENT -> {
                if (resultCode == Activity.RESULT_OK) {
                    if (isLastPart) {
                        MessageStore.updateMessageStatus(context, msgId, MessageStatus.DISPATCHED)
                        SmartRouter.cancelRetryIfNoPending(context)
                    }
                } else {
                    MessageStore.updateMessageStatus(context, msgId, MessageStatus.QUEUED_RETRY)
                    SmartRouter.scheduleRetryInFiveMinutes(context)
                }
                SmartRouter.notifyUi(context)
            }

            ACTION_SMS_DELIVERED -> {
                if (resultCode == Activity.RESULT_OK && isLastPart) {
                    MessageStore.updateMessageStatus(context, msgId, MessageStatus.DELIVERED)
                    SmartRouter.notifyUi(context)
                }
            }
        }
    }
}