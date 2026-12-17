package com.smartcomm.app

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.Call
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

class InCallActivity : AppCompatActivity() {

    private lateinit var tvName: TextView
    private lateinit var tvNumber: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvAvatar: TextView
    private lateinit var btnAnswer: TextView
    private lateinit var btnDecline: TextView
    private lateinit var btnMute: TextView
    private lateinit var btnSpeaker: TextView
    private lateinit var rowActiveControls: LinearLayout

    private val timerHandler = Handler(Looper.getMainLooper())
    private var callConnectedAtMs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (callConnectedAtMs > 0L) {
                val elapsedSec = ((System.currentTimeMillis() - callConnectedAtMs) / 1000L).coerceAtLeast(0L)
                val mins = elapsedSec / 60L
                val secs = elapsedSec % 60L
                tvStatus.text = String.format(Locale.US, "%02d:%02d", mins, secs)
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#090B0E"))
            val pad = UiHelpers.dp(this@InCallActivity, 28)
            setPadding(pad, UiHelpers.dp(this@InCallActivity, 64), pad, UiHelpers.dp(this@InCallActivity, 48))
        }

        tvAvatar = TextView(this).apply {
            text = "?"
            textSize = 42f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(this@InCallActivity, 104),
                UiHelpers.dp(this@InCallActivity, 104)
            ).apply {
                bottomMargin = UiHelpers.dp(this@InCallActivity, 20)
            }
        }

        tvName = TextView(this).apply {
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        tvNumber = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#8A94A6"))
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(this@InCallActivity, 6), 0, UiHelpers.dp(this@InCallActivity, 10))
        }

        tvStatus = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#4FC3F7"))
            gravity = Gravity.CENTER
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        rowActiveControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(this@InCallActivity, 24)
            }
        }

        btnMute = makeCircleBtn("Mute", "#1E2530") {
            val muted = SmartInCallService.toggleMute()
            btnMute.background = UiHelpers.makeRoundedDrawable(
                this,
                Color.parseColor(if (muted) "#1D6BFF" else "#1E2530"),
                28
            )
            btnMute.text = if (muted) "Muted" else "Mute"
        }

        btnSpeaker = makeCircleBtn("Speaker", "#1E2530") {
            val spk = SmartInCallService.toggleSpeaker()
            btnSpeaker.background = UiHelpers.makeRoundedDrawable(
                this,
                Color.parseColor(if (spk) "#1D6BFF" else "#1E2530"),
                28
            )
            btnSpeaker.text = if (spk) "Spkr ON" else "Speaker"
        }

        rowActiveControls.addView(btnMute)
        rowActiveControls.addView(btnSpeaker)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        btnAnswer = makeActionBtn("Answer", "#0F9D58") {
            SmartInCallService.answerCurrent()
            refreshUi()
        }

        btnDecline = makeActionBtn("End", "#E53935") {
            SmartInCallService.declineOrHangup()
            refreshUi()
        }

        bottomRow.addView(btnAnswer)
        bottomRow.addView(btnDecline)

        root.addView(tvAvatar)
        root.addView(tvName)
        root.addView(tvNumber)
        root.addView(tvStatus)
        root.addView(spacer)
        root.addView(rowActiveControls)
        root.addView(bottomRow)

        setContentView(root)
    }

    private fun makeCircleBtn(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@InCallActivity, Color.parseColor(colorHex), 28)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(this@InCallActivity, 120),
                UiHelpers.dp(this@InCallActivity, 52)
            ).apply {
                marginStart = UiHelpers.dp(this@InCallActivity, 10)
                marginEnd = UiHelpers.dp(this@InCallActivity, 10)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeActionBtn(label: String, colorHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@InCallActivity, Color.parseColor(colorHex), 32)
            layoutParams = LinearLayout.LayoutParams(
                0,
                UiHelpers.dp(this@InCallActivity, 60),
                1f
            ).apply {
                marginStart = UiHelpers.dp(this@InCallActivity, 10)
                marginEnd = UiHelpers.dp(this@InCallActivity, 10)
            }
            setOnClickListener { onClick() }
        }
    }

    override fun onResume() {
        super.onResume()
        SmartInCallService.onCallUpdated = { runOnUiThread { refreshUi() } }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        SmartInCallService.onCallUpdated = null
        timerHandler.removeCallbacks(timerRunnable)
    }

    private fun refreshUi() {
        val call = SmartInCallService.activeCall
        if (call == null) {
            finish()
            return
        }

        val number = call.details?.handle?.schemeSpecificPart.orEmpty().ifBlank { "Unknown" }
        val name = ContactAndCallStore.resolveContactName(this, number)
        tvName.text = name
        tvNumber.text = number
        tvAvatar.text = UiHelpers.initialFor(name)
        tvAvatar.background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(name))

        val state = SmartInCallService.getCallState(call)
        when (state) {
            Call.STATE_RINGING -> {
                tvStatus.text = "Incoming Call..."
                btnAnswer.visibility = View.VISIBLE
                btnDecline.text = "Decline"
                rowActiveControls.visibility = View.INVISIBLE
                callConnectedAtMs = 0L
                timerHandler.removeCallbacks(timerRunnable)
            }
            Call.STATE_DIALING, Call.STATE_CONNECTING -> {
                tvStatus.text = "Calling..."
                btnAnswer.visibility = View.GONE
                btnDecline.text = "End Call"
                rowActiveControls.visibility = View.VISIBLE
            }
            Call.STATE_ACTIVE -> {
                btnAnswer.visibility = View.GONE
                btnDecline.text = "End Call"
                rowActiveControls.visibility = View.VISIBLE
                if (callConnectedAtMs == 0L) {
                    val connectTime = call.details?.connectTimeMillis ?: 0L
                    callConnectedAtMs = if (connectTime > 0L) connectTime else System.currentTimeMillis()
                    timerHandler.removeCallbacks(timerRunnable)
                    timerHandler.post(timerRunnable)
                }
            }
            Call.STATE_HOLDING -> {
                tvStatus.text = "On Hold"
                btnAnswer.visibility = View.GONE
                rowActiveControls.visibility = View.VISIBLE
            }
            Call.STATE_DISCONNECTED -> {
                timerHandler.removeCallbacks(timerRunnable)
                tvStatus.text = "Call Ended"
                timerHandler.postDelayed({ finish() }, 600L)
            }
            else -> {
                btnAnswer.visibility = View.GONE
                rowActiveControls.visibility = View.VISIBLE
            }
        }
    }
}
