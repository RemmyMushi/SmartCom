package com.smartcomm.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.CallLog
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class CallerProfileActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NUMBER = "extra_number"
        const val EXTRA_NAME = "extra_name"
    }

    private var phoneNumber: String = ""
    private var displayName: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecurityVault.applyScreenProtection(this)
        setContentView(R.layout.activity_caller_profile)

        phoneNumber = intent.getStringExtra(EXTRA_NUMBER) ?: ""
        val rawName = intent.getStringExtra(EXTRA_NAME)
        displayName = if (!rawName.isNullOrBlank()) {
            rawName
        } else {
            ContactAndCallStore.resolveContactName(this, phoneNumber)
        }

        findViewById<TextView>(R.id.btnProfileBack).setOnClickListener { finish() }

        val hero = findViewById<LinearLayout>(R.id.llProfileHero)
        hero.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#141922"), 18)

        refreshHeader()

        val btnCall = findViewById<TextView>(R.id.btnProfileCall)
        val btnMsg = findViewById<TextView>(R.id.btnProfileMessage)
        val btnCopy = findViewById<TextView>(R.id.btnProfileCopy)

        btnCall.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 12)
        btnMsg.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1E2530"), 12)
        btnCopy.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1E2530"), 12)

        btnCall.setOnClickListener { UiHelpers.placeCall(this, phoneNumber) }
        btnMsg.setOnClickListener {
            val i = Intent(this, ChatActivity::class.java).apply {
                putExtra(ChatActivity.EXTRA_NUMBER, phoneNumber)
                putExtra(ChatActivity.EXTRA_NAME, displayName)
            }
            startActivity(i)
        }
        btnCopy.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Phone Number", phoneNumber))
            Toast.makeText(this, "Number copied", Toast.LENGTH_SHORT).show()
        }

        if (!ContactAndCallStore.isSavedInContacts(this, phoneNumber)) {
            val btnSaveGmail = TextView(this).apply {
                val gmail = ContactAndCallStore.getLinkedGmail(this@CallerProfileActivity)
                text = if (gmail.isNotBlank()) "Save Contact to $gmail" else "Save to Contacts"
                setTextColor(Color.parseColor("#90CAF9"))
                textSize = 13f
                gravity = Gravity.CENTER
                background = UiHelpers.makeRoundedDrawable(
                    this@CallerProfileActivity,
                    Color.parseColor("#142942"),
                    12
                )
                val pad = UiHelpers.dp(this@CallerProfileActivity, 10)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@CallerProfileActivity, 10)
                }
                setOnClickListener {
                    DialpadSheet.showSaveContactDialog(this@CallerProfileActivity, phoneNumber) {
                        displayName = ContactAndCallStore.resolveContactName(this@CallerProfileActivity, phoneNumber)
                        refreshHeader()
                        visibility = View.GONE
                    }
                }
            }
            hero.addView(btnSaveGmail)
        }

        if (SecurityVault.isSessionLocked(this)) {
            findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        SecurityVault.applyScreenProtection(this)
        SecurityVault.enforceLockIfNeeded(this, findViewById(android.R.id.content)) {
            renderCallHistory()
        }
    }

    private fun refreshHeader() {
        val avatar = findViewById<TextView>(R.id.tvProfileAvatar)
        avatar.text = UiHelpers.initialFor(displayName)
        avatar.background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(displayName))
        findViewById<TextView>(R.id.tvProfileName).text = displayName
        findViewById<TextView>(R.id.tvProfileNumber).text = phoneNumber
    }

    private fun renderCallHistory() {
        val container = findViewById<LinearLayout>(R.id.llProfileCallHistory)
        container.removeAllViews()

        val logs = ContactAndCallStore.getCallLogsForNumber(this, phoneNumber)
        val msgs = MessageStore.getMessagesForContact(this, phoneNumber)
        findViewById<TextView>(R.id.tvProfileStats).text =
            "${logs.size} call records  •  ${msgs.size} messages"

        if (logs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No call records found for this contact yet."
                setTextColor(Color.parseColor("#8A94A6"))
                textSize = 14f
                setPadding(
                    UiHelpers.dp(this@CallerProfileActivity, 12),
                    UiHelpers.dp(this@CallerProfileActivity, 16),
                    0,
                    0
                )
            }
            container.addView(empty)
            return
        }

        val hint = TextView(this).apply {
            text = "Swipe any call left or right to delete that single entry"
            setTextColor(Color.parseColor("#6E7A8A"))
            textSize = 11f
            setPadding(
                UiHelpers.dp(this@CallerProfileActivity, 4),
                0,
                0,
                UiHelpers.dp(this@CallerProfileActivity, 8)
            )
        }
        container.addView(hint)

        val fmt = SimpleDateFormat("dd MMM yyyy  •  HH:mm", Locale.getDefault())
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val swipeThresholdPx = UiHelpers.dp(this, 85).toFloat()

        for (rec in logs) {
            val (arrow, typeLabel, accentColor) = when (rec.type) {
                CallLog.Calls.OUTGOING_TYPE -> Triple("↗", "Outgoing Call", Color.parseColor("#4FC3F7"))
                CallLog.Calls.INCOMING_TYPE -> Triple("↙", "Incoming Call", Color.parseColor("#4CAF50"))
                CallLog.Calls.MISSED_TYPE -> Triple("↙", "Missed Call", Color.parseColor("#EF5350"))
                else -> Triple("•", "Declined / Other", Color.parseColor("#FFA726"))
            }

            val dateFormatted = fmt.format(Date(rec.date))

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.makeRoundedDrawable(
                    this@CallerProfileActivity,
                    Color.parseColor("#12161E"),
                    14
                )
                val pad = UiHelpers.dp(this@CallerProfileActivity, 14)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, UiHelpers.dp(this@CallerProfileActivity, 10))
                }
            }

            val tvArrow = TextView(this).apply {
                text = arrow
                textSize = 20f
                setTextColor(accentColor)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(this@CallerProfileActivity, 32),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val mid = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(this@CallerProfileActivity, 8)
                }
            }

            val tvType = TextView(this).apply {
                text = typeLabel
                setTextColor(Color.WHITE)
                textSize = 14f
            }
            val tvDate = TextView(this).apply {
                text = dateFormatted
                setTextColor(Color.parseColor("#8A94A6"))
                textSize = 12f
            }
            mid.addView(tvType)
            mid.addView(tvDate)

            val durLabel = if (rec.type == CallLog.Calls.MISSED_TYPE) {
                "Missed"
            } else {
                UiHelpers.formatDuration(rec.durationSec)
            }

            row.addView(tvArrow)
            row.addView(mid)
            if (durLabel.isNotBlank()) {
                val tvDur = TextView(this).apply {
                    text = durLabel
                    setTextColor(accentColor)
                    textSize = 13f
                }
                row.addView(tvDur)
            }

            // Attach smooth left/right swipe-to-delete on each individual call record
            var downX = 0f
            var downY = 0f
            var swiping = false

            row.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        swiping = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (!swiping && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                            swiping = true
                            v.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                        if (swiping) {
                            v.translationX = dx * 0.85f
                            val fade = (1f - (abs(dx) / (swipeThresholdPx * 3f))).coerceIn(0.35f, 1f)
                            v.alpha = fade
                            true
                        } else {
                            false
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        if (swiping) {
                            val dx = ev.rawX - downX
                            if (ev.actionMasked == MotionEvent.ACTION_UP && abs(dx) >= swipeThresholdPx) {
                                promptDeleteSingleCall(rec, typeLabel, dateFormatted, v)
                            } else {
                                v.animate().translationX(0f).alpha(1f).setDuration(180).start()
                            }
                            swiping = false
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }

            container.addView(row)
        }
    }

    private fun promptDeleteSingleCall(
        record: CallRecord,
        typeLabel: String,
        dateFormatted: String,
        rowView: View
    ) {
        AlertDialog.Builder(this)
            .setTitle("Delete Call Event?")
            .setMessage("Delete this single $typeLabel from $dateFormatted?\nAll other call history for $displayName will remain.")
            .setCancelable(true)
            .setOnCancelListener {
                rowView.animate().translationX(0f).alpha(1f).setDuration(180).start()
            }
            .setPositiveButton("Delete") { _, _ ->
                val deletedSystem = ContactAndCallStore.deleteSingleCallRecord(this, record)
                val toastMsg = if (deletedSystem) {
                    "Call record deleted"
                } else {
                    "Call record removed from SmartComm"
                }
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
                renderCallHistory()
            }
            .setNegativeButton("Cancel") { _, _ ->
                rowView.animate().translationX(0f).alpha(1f).setDuration(180).start()
            }
            .show()
    }
}