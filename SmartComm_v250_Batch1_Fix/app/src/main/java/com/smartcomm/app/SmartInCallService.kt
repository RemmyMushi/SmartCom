package com.smartcomm.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import androidx.core.app.NotificationCompat

class SmartInCallService : InCallService() {

    companion object {
        private const val CHANNEL_CALLS = "smartcomm_active_calls"
        private const val NOTIF_ID = 9901

        @Volatile
        var instance: SmartInCallService? = null

        @Volatile
        var activeCall: Call? = null

        var onCallUpdated: (() -> Unit)? = null

        fun getCallState(call: Call?): Int {
            if (call == null) return Call.STATE_DISCONNECTED
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                call.details.state
            } else {
                @Suppress("DEPRECATION")
                call.state
            }
        }

        fun answerCurrent() {
            activeCall?.answer(VideoProfile.STATE_AUDIO_ONLY)
        }

        fun declineOrHangup() {
            val call = activeCall ?: return
            if (getCallState(call) == Call.STATE_RINGING) {
                call.reject(false, null)
            } else {
                call.disconnect()
            }
        }

        fun toggleMute(): Boolean {
            val svc = instance ?: return false
            @Suppress("DEPRECATION")
            val nextMuted = !(svc.callAudioState?.isMuted ?: false)
            svc.setMuted(nextMuted)
            return nextMuted
        }

        fun toggleSpeaker(): Boolean {
            val svc = instance ?: return false
            @Suppress("DEPRECATION")
            val isSpeaker = (svc.callAudioState?.route == CallAudioState.ROUTE_SPEAKER)
            @Suppress("DEPRECATION")
            svc.setAudioRoute(
                if (isSpeaker) CallAudioState.ROUTE_EARPIECE else CallAudioState.ROUTE_SPEAKER
            )
            return !isSpeaker
        }
    }

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            onCallUpdated?.invoke()
            if (state == Call.STATE_DISCONNECTED) {
                cancelCallNotification()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        cancelCallNotification()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        activeCall = call
        call.registerCallback(callCallback)

        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        val name = if (number.isNotBlank()) ContactAndCallStore.resolveContactName(this, number) else "Caller"
        val isRinging = getCallState(call) == Call.STATE_RINGING

        showCallNotification(name, number, isRinging)

        val uiIntent = Intent(this, InCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        try {
            startActivity(uiIntent)
        } catch (_: Exception) {
        }
        onCallUpdated?.invoke()
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callCallback)
        if (activeCall === call) {
            activeCall = null
        }
        cancelCallNotification()
        onCallUpdated?.invoke()
    }

    private fun showCallNotification(name: String, number: String, isRinging: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_CALLS,
                    "Phone Calls",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }

        val fullIntent = Intent(this, InCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val fullPending = PendingIntent.getActivity(
            this,
            NOTIF_ID,
            fullIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_CALLS)
            .setSmallIcon(android.R.drawable.sym_action_call)
            .setContentTitle(name)
            .setContentText(if (isRinging) "Incoming call • $number" else "Ongoing call • $number")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(fullPending)
            .setFullScreenIntent(fullPending, isRinging)
            .build()

        nm.notify(NOTIF_ID, notif)
    }

    private fun cancelCallNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
    }
}
