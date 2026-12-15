package com.smartcomm.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.CallLog
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

        val fmt = SimpleDateFormat("dd MMM yyyy  •  HH:mm", Locale.getDefault())
        for (rec in logs) {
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

            val (arrow, typeLabel, accentColor) = when (rec.type) {
                CallLog.Calls.OUTGOING_TYPE -> Triple("↗", "Outgoing Call", Color.parseColor("#4FC3F7"))
                CallLog.Calls.INCOMING_TYPE -> Triple("↙", "Incoming Call", Color.parseColor("#4CAF50"))
                CallLog.Calls.MISSED_TYPE -> Triple("↙", "Missed Call", Color.parseColor("#EF5350"))
                else -> Triple("•", "Declined / Other", Color.parseColor("#FFA726"))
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
                text = fmt.format(Date(rec.date))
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
            container.addView(row)
        }
    }
}