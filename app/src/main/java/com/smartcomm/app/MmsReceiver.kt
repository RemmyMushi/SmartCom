package com.smartcomm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.sendBroadcast(
            Intent("com.smartcomm.app.NEW_MESSAGE").setPackage(context.packageName)
        )
    }
}