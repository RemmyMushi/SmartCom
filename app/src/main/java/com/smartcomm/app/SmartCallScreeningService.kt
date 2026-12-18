package com.smartcomm.app

import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService

class SmartCallScreeningService : CallScreeningService() {
    override fun onScreenCall(callDetails: Call.Details) {
        val response = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)
            .setSkipCallLog(false)
            .setSkipNotification(false)
            .build()
        respondToCall(callDetails, response)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            callDetails.callDirection != Call.Details.DIRECTION_INCOMING
        ) {
            return
        }

        val number = callDetails.handle?.schemeSpecificPart?.trim().orEmpty()
        if (number.isNotBlank()) {
            CallerIdOverlayHelper.lookupAndShowForIncoming(applicationContext, number)
        }
    }
}
