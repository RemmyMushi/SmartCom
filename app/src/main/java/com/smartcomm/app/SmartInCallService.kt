package com.smartcomm.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.util.concurrent.CopyOnWriteArrayList

data class ConferenceParticipant(
    val call: Call,
    val name: String,
    val number: String
)

class SmartInCallService : InCallService() {

    companion object {
        private const val CHANNEL_CALLS = "smartcomm_active_calls"
        private const val NOTIF_ID = 9901
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        var instance: SmartInCallService? = null

        val activeCalls = CopyOnWriteArrayList<Call>()

        @Volatile
        var currentAudioState: CallAudioState? = null

        var onCallUpdated: (() -> Unit)? = null

        val activeCall: Call?
            get() = getPrimaryCall()

        fun getCallState(call: Call?): Int {
            if (call == null) return Call.STATE_DISCONNECTED
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                call.details.state
            } else {
                @Suppress("DEPRECATION")
                call.state
            }
        }

        fun getTopLevelCalls(): List<Call> =
            activeCalls.filter { it.parent == null && getCallState(it) != Call.STATE_DISCONNECTED }

        fun getPrimaryCall(): Call? {
            val top = getTopLevelCalls()
            if (top.isEmpty()) return null
            return top.firstOrNull { getCallState(it) == Call.STATE_ACTIVE }
                ?: top.firstOrNull { getCallState(it) == Call.STATE_DIALING || getCallState(it) == Call.STATE_CONNECTING }
                ?: top.firstOrNull { getCallState(it) == Call.STATE_RINGING }
                ?: top.firstOrNull { getCallState(it) == Call.STATE_HOLDING }
                ?: top.firstOrNull()
        }

        fun getRingingWaitingCall(): Call? {
            val top = getTopLevelCalls()
            val primary = getPrimaryCall()
            return top.firstOrNull { it !== primary && getCallState(it) == Call.STATE_RINGING }
        }

        fun getSecondaryHeldCall(): Call? {
            val top = getTopLevelCalls()
            val primary = getPrimaryCall()
            return top.firstOrNull { it !== primary && getCallState(it) != Call.STATE_RINGING }
        }

        fun isConferenceCall(call: Call?): Boolean {
            if (call == null) return false
            return call.details?.hasProperty(Call.Details.PROPERTY_CONFERENCE) == true ||
                call.children.isNotEmpty()
        }

        fun getConferenceParticipants(context: Context, call: Call?): List<ConferenceParticipant> {
            if (call == null) return emptyList()
            return call.children.map { child ->
                val num = child.details?.handle?.schemeSpecificPart.orEmpty().ifBlank { "Participant" }
                val name = if (num != "Participant") ContactAndCallStore.resolveContactName(context, num) else "Participant"
                ConferenceParticipant(child, name, num)
            }
        }

        fun answerCall(call: Call? = getPrimaryCall()) {
            call?.answer(VideoProfile.STATE_AUDIO_ONLY)
        }

        fun answerWaitingCall() {
            val waiting = getRingingWaitingCall() ?: return
            val primary = getPrimaryCall()
            if (primary != null && getCallState(primary) == Call.STATE_ACTIVE) {
                try {
                    primary.hold()
                } catch (_: Exception) {
                }
            }
            waiting.answer(VideoProfile.STATE_AUDIO_ONLY)
        }

        fun declineOrHangup(call: Call? = getPrimaryCall()) {
            val target = call ?: return
            if (getCallState(target) == Call.STATE_RINGING) {
                target.reject(false, null)
            } else {
                target.disconnect()
            }
        }

        fun declineWithSms(context: Context, call: Call?, message: String) {
            val target = call ?: return
            val number = target.details?.handle?.schemeSpecificPart?.trim().orEmpty()
            try {
                if (getCallState(target) == Call.STATE_RINGING) {
                    target.reject(false, null)
                } else {
                    target.disconnect()
                }
            } catch (_: Exception) {
            }
            if (number.isNotBlank() && message.isNotBlank()) {
                SmartRouter.sendMessage(context.applicationContext, number, message, null, null)
                Toast.makeText(context, "Call declined • SMS sent", Toast.LENGTH_SHORT).show()
            }
        }

        fun toggleHold(): Boolean {
            val call = getPrimaryCall() ?: return false
            val state = getCallState(call)
            return if (state == Call.STATE_HOLDING) {
                call.unhold()
                false
            } else if (state == Call.STATE_ACTIVE) {
                call.hold()
                true
            } else {
                false
            }
        }

        fun swapCalls() {
            val secondary = getSecondaryHeldCall() ?: return
            val secState = getCallState(secondary)
            if (secState == Call.STATE_HOLDING) {
                secondary.unhold()
            } else {
                getPrimaryCall()?.hold()
            }
        }

        fun canMergeCalls(): Boolean {
            val top = getTopLevelCalls()
            if (top.size < 2) {
                val primary = getPrimaryCall() ?: return false
                val caps = primary.details?.callCapabilities ?: 0
                return (caps and Call.Details.CAPABILITY_MERGE_CONFERENCE) != 0
            }
            val primary = getPrimaryCall() ?: return false
            val secondary = getSecondaryHeldCall() ?: return false
            val s1 = getCallState(primary)
            val s2 = getCallState(secondary)
            val bothConnected = (s1 == Call.STATE_ACTIVE || s1 == Call.STATE_HOLDING) &&
                (s2 == Call.STATE_ACTIVE || s2 == Call.STATE_HOLDING)
            if (!bothConnected) return false
            val caps = primary.details?.callCapabilities ?: 0
            return primary.conferenceableCalls.isNotEmpty() ||
                secondary.conferenceableCalls.isNotEmpty() ||
                (caps and Call.Details.CAPABILITY_MERGE_CONFERENCE) != 0 ||
                bothConnected
        }

        fun mergeCalls(context: Context): Boolean {
            val primary = getPrimaryCall() ?: return false
            val secondary = getSecondaryHeldCall()

            try {
                val caps = primary.details?.callCapabilities ?: 0
                if ((caps and Call.Details.CAPABILITY_MERGE_CONFERENCE) != 0) {
                    primary.mergeConference()
                    Toast.makeText(context, "Merging into Group Call...", Toast.LENGTH_SHORT).show()
                    return true
                }

                val target = primary.conferenceableCalls.firstOrNull() ?: secondary
                if (target != null) {
                    primary.conference(target)
                    Toast.makeText(context, "Merging into Group Call...", Toast.LENGTH_SHORT).show()
                    return true
                }
            } catch (_: Exception) {
            }

            Toast.makeText(
                context,
                "Your mobile carrier or SIM does not allow merging these calls",
                Toast.LENGTH_LONG
            ).show()
            return false
        }

        fun splitParticipantFromConference(childCall: Call) {
            try {
                childCall.splitFromConference()
            } catch (_: Exception) {
            }
        }

        fun disconnectParticipant(childCall: Call) {
            try {
                childCall.disconnect()
            } catch (_: Exception) {
            }
        }

        fun playDtmf(digit: Char) {
            val call = getPrimaryCall() ?: return
            try {
                call.playDtmfTone(digit)
                mainHandler.postDelayed({
                    try {
                        call.stopDtmfTone()
                    } catch (_: Exception) {
                    }
                }, 220L)
            } catch (_: Exception) {
            }
        }

        fun isMuted(): Boolean {
            val audio = currentAudioState ?: run {
                @Suppress("DEPRECATION")
                instance?.callAudioState
            }
            return audio?.isMuted ?: false
        }

        fun toggleMute(): Boolean {
            val svc = instance ?: return false
            val nextMuted = !isMuted()
            svc.setMuted(nextMuted)
            return nextMuted
        }

        fun getAudioRoute(): Int {
            val audio = currentAudioState ?: run {
                @Suppress("DEPRECATION")
                instance?.callAudioState
            }
            return audio?.route ?: CallAudioState.ROUTE_EARPIECE
        }

        fun getSupportedAudioRoutes(): Int {
            val audio = currentAudioState ?: run {
                @Suppress("DEPRECATION")
                instance?.callAudioState
            }
            return audio?.supportedRouteMask ?: (CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER)
        }

        fun isBluetoothAvailable(): Boolean =
            (getSupportedAudioRoutes() and CallAudioState.ROUTE_BLUETOOTH) != 0

        fun isWiredHeadsetAvailable(): Boolean =
            (getSupportedAudioRoutes() and CallAudioState.ROUTE_WIRED_HEADSET) != 0

        fun getActiveBluetoothName(): String {
            return try {
                val audio = currentAudioState ?: run {
                    @Suppress("DEPRECATION")
                    instance?.callAudioState
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    @Suppress("DEPRECATION")
                    audio?.activeBluetoothDevice?.name?.takeIf { it.isNotBlank() } ?: "Bluetooth"
                } else {
                    "Bluetooth"
                }
            } catch (_: SecurityException) {
                "Bluetooth"
            } catch (_: Exception) {
                "Bluetooth"
            }
        }

        fun setAudioRouteExplicit(route: Int) {
            val svc = instance ?: return
            try {
                @Suppress("DEPRECATION")
                svc.setAudioRoute(route)
            } catch (_: Exception) {
            }
        }

        fun toggleSpeaker(): Boolean {
            val isSpeaker = getAudioRoute() == CallAudioState.ROUTE_SPEAKER
            val fallback = if (isWiredHeadsetAvailable()) {
                CallAudioState.ROUTE_WIRED_HEADSET
            } else {
                CallAudioState.ROUTE_EARPIECE
            }
            setAudioRouteExplicit(if (isSpeaker) fallback else CallAudioState.ROUTE_SPEAKER)
            return !isSpeaker
        }
    }

    private val callCallback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            if (state == Call.STATE_ACTIVE || state == Call.STATE_DISCONNECTED) {
                CallerIdOverlayHelper.dismiss(applicationContext)
            }
            updateCallNotification()
            onCallUpdated?.invoke()
        }

        override fun onDetailsChanged(call: Call, details: Call.Details) {
            updateCallNotification()
            onCallUpdated?.invoke()
        }

        override fun onChildrenChanged(call: Call, children: MutableList<Call>) {
            updateCallNotification()
            onCallUpdated?.invoke()
        }

        override fun onConferenceableCallsChanged(call: Call, conferenceableCalls: MutableList<Call>) {
            onCallUpdated?.invoke()
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        cancelCallNotification()
        CallerIdOverlayHelper.dismiss(applicationContext)
        activeCalls.clear()
        if (instance === this) instance = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        currentAudioState = audioState
        onCallUpdated?.invoke()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (!activeCalls.contains(call)) {
            activeCalls.add(call)
        }
        call.registerCallback(callCallback)

        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        val isRinging = getCallState(call) == Call.STATE_RINGING

        if (isRinging && number.isNotBlank()) {
            CallerIdOverlayHelper.lookupAndShowForIncoming(applicationContext, number)
        }

        updateCallNotification()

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
        activeCalls.remove(call)
        if (getTopLevelCalls().isEmpty()) {
            cancelCallNotification()
            CallerIdOverlayHelper.dismiss(applicationContext)
        } else {
            updateCallNotification()
        }
        onCallUpdated?.invoke()
    }

    private fun updateCallNotification() {
        val top = getTopLevelCalls()
        val primary = getPrimaryCall()
        if (top.isEmpty() || primary == null) {
            cancelCallNotification()
            return
        }

        val isConf = isConferenceCall(primary)
        val number = primary.details?.handle?.schemeSpecificPart.orEmpty()
        val name = when {
            isConf -> "Group Call (${primary.children.size.coerceAtLeast(2)} participants)"
            number.isNotBlank() -> ContactAndCallStore.resolveContactName(this, number)
            else -> "Caller"
        }
        val isRinging = getCallState(primary) == Call.STATE_RINGING || getRingingWaitingCall() != null
        val subText = when {
            getRingingWaitingCall() != null -> "Incoming call waiting..."
            isConf -> "Active group conference call"
            top.size > 1 -> "$name (+1 call on hold)"
            isRinging -> "Incoming call • $number"
            else -> "Ongoing call • $number"
        }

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
            .setContentText(subText)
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
