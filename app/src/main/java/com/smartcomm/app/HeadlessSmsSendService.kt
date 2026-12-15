package com.smartcomm.app

import android.app.Service
import android.content.Intent
import android.os.IBinder

class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE") {
            val recipient = intent.data?.schemeSpecificPart
            val message = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!recipient.isNullOrBlank() && !message.isNullOrBlank()) {
                SmartRouter.sendMessage(this, recipient, message, null, null)
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}