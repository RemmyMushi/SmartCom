package com.smartcomm.app

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NUMBER = "extra_number"
        const val EXTRA_NAME = "extra_name"
    }

    private var contactNumber: String = ""
    private var contactName: String = ""
    private var quotedText: String? = null
    private var selectedImageUri: Uri? = null

    private lateinit var svMessages: ScrollView
    private lateinit var llContainer: LinearLayout
    private lateinit var etInput: EditText
    private lateinit var tvQuotedPreview: TextView
    private lateinit var tvImagePreview: TextView
    private lateinit var tvSimSelector: TextView

    private val imagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            selectedImageUri = uri
            tvImagePreview.text = "Photo attached — will auto-switch to MMS (Tap to remove)"
            tvImagePreview.visibility = View.VISIBLE
        }
    }

    private val liveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            renderMessages()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecurityVault.applyScreenProtection(this)
        setContentView(R.layout.activity_chat)

        contactNumber = intent.getStringExtra(EXTRA_NUMBER) ?: ""
        val passedName = intent.getStringExtra(EXTRA_NAME)
        contactName = if (!passedName.isNullOrBlank()) {
            passedName
        } else {
            ContactAndCallStore.resolveContactName(this, contactNumber)
        }

        svMessages = findViewById(R.id.svChatMessages)
        llContainer = findViewById(R.id.llChatContainer)
        etInput = findViewById(R.id.etChatInput)
        tvQuotedPreview = findViewById(R.id.tvChatQuotedPreview)
        tvImagePreview = findViewById(R.id.tvChatImagePreview)
        tvSimSelector = findViewById(R.id.tvChatSimSelector)

        findViewById<TextView>(R.id.btnChatBack).setOnClickListener { finish() }

        val tvAvatar = findViewById<TextView>(R.id.tvChatAvatar)
        tvAvatar.text = UiHelpers.initialFor(contactName)
        tvAvatar.background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(contactName))

        findViewById<TextView>(R.id.tvChatName).text = contactName
        findViewById<TextView>(R.id.tvChatNumber).text = contactNumber

        val openProfile: (View) -> Unit = {
            val i = Intent(this, CallerProfileActivity::class.java).apply {
                putExtra(CallerProfileActivity.EXTRA_NUMBER, contactNumber)
                putExtra(CallerProfileActivity.EXTRA_NAME, contactName)
            }
            startActivity(i)
        }
        tvAvatar.setOnClickListener(openProfile)
        findViewById<LinearLayout>(R.id.llChatContactInfo).setOnClickListener(openProfile)

        val btnCall = findViewById<TextView>(R.id.btnChatCall)
        btnCall.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 18)
        btnCall.setOnClickListener { UiHelpers.placeCall(this, contactNumber) }

        val btnAttach = findViewById<TextView>(R.id.btnChatAttach)
        btnAttach.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1E2530"), 21)
        btnAttach.setOnClickListener { imagePicker.launch("image/*") }

        etInput.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1A1E24"), 21)

        tvSimSelector.background = UiHelpers.makeRoundedDrawable(
            this,
            Color.parseColor("#1A2B44"),
            12,
            Color.parseColor("#2E4A75")
        )
        tvSimSelector.setOnClickListener {
            SimManager.showSmsSimPickerDialog(this) { chosen ->
                refreshSimSelector()
                Toast.makeText(this, "Default SMS line set to ${chosen.fullLabel}", Toast.LENGTH_SHORT).show()
            }
        }

        val btnSend = findViewById<TextView>(R.id.btnChatSend)
        btnSend.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 21)
        btnSend.setOnClickListener { sendCurrentMessage() }

        tvQuotedPreview.setOnClickListener {
            quotedText = null
            tvQuotedPreview.visibility = View.GONE
        }
        tvImagePreview.setOnClickListener {
            selectedImageUri = null
            tvImagePreview.visibility = View.GONE
        }

        refreshSimSelector()
        renderMessages()
    }

    override fun onResume() {
        super.onResume()
        SecurityVault.applyScreenProtection(this)
        ContextCompat.registerReceiver(
            this,
            liveReceiver,
            IntentFilter("com.smartcomm.app.NEW_MESSAGE"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshSimSelector()
        renderMessages()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(liveReceiver)
        } catch (_: Exception) {
        }
    }

    private fun refreshSimSelector() {
        if (SimManager.hasMultipleSims(this)) {
            val sim = SimManager.getSelectedSmsSim(this)
            tvSimSelector.text = "${sim?.shortLabel ?: "SIM 1"} ▾"
            tvSimSelector.visibility = View.VISIBLE
        } else {
            tvSimSelector.visibility = View.GONE
        }
    }

    private fun sendCurrentMessage() {
        val text = etInput.text.toString().trim()
        if (text.isBlank() && selectedImageUri == null) {
            Toast.makeText(this, "Type a message or attach a photo", Toast.LENGTH_SHORT).show()
            return
        }
        val subId = SimManager.getSelectedSmsSubId(this)
        SmartRouter.sendMessage(this, contactNumber, text, quotedText, selectedImageUri, null, subId)
        etInput.text.clear()
        quotedText = null
        selectedImageUri = null
        tvQuotedPreview.visibility = View.GONE
        tvImagePreview.visibility = View.GONE
        renderMessages()
    }

    private fun renderMessages() {
        llContainer.removeAllViews()
        val messages = MessageStore.getMessagesForContact(this, contactNumber)

        if (messages.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Conversation with $contactName ($contactNumber).\nAll messages here stay tagged exclusively to this contact."
                setTextColor(Color.parseColor("#8A94A6"))
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(
                    UiHelpers.dp(this@ChatActivity, 20),
                    UiHelpers.dp(this@ChatActivity, 32),
                    UiHelpers.dp(this@ChatActivity, 20),
                    0
                )
            }
            llContainer.addView(empty)
            return
        }

        val timeFmt = SimpleDateFormat("dd MMM  HH:mm", Locale.getDefault())
        for (msg in messages) {
            val outer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (msg.isIncoming) Gravity.START else Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, UiHelpers.dp(this@ChatActivity, 10))
                }
            }

            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bgColor = if (msg.isIncoming) Color.parseColor("#1A1F29") else Color.parseColor("#1546A6")
                background = UiHelpers.makeRoundedDrawable(this@ChatActivity, bgColor, 16)
                val hPad = UiHelpers.dp(this@ChatActivity, 14)
                val vPad = UiHelpers.dp(this@ChatActivity, 10)
                setPadding(hPad, vPad, hPad, vPad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val tvBody = TextView(this).apply {
                text = msg.body
                setTextColor(Color.WHITE)
                textSize = 15f
                maxWidth = UiHelpers.dp(this@ChatActivity, 265)
            }
            bubble.addView(tvBody)

            val metaRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@ChatActivity, 5)
                    gravity = Gravity.END
                }
            }

            val tvTime = TextView(this).apply {
                text = timeFmt.format(Date(msg.timestamp))
                setTextColor(Color.parseColor("#B0BEC5"))
                textSize = 11f
            }
            metaRow.addView(tvTime)

            if (!msg.isIncoming) {
                val ivTick = ImageView(this).apply {
                    setImageResource(UiHelpers.statusDrawableRes(msg.status))
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(this@ChatActivity, 18),
                        UiHelpers.dp(this@ChatActivity, 15)
                    ).apply {
                        marginStart = UiHelpers.dp(this@ChatActivity, 6)
                    }
                }
                if (msg.status == MessageStatus.QUEUED_RETRY) {
                    val spin = RotateAnimation(
                        0f,
                        360f,
                        Animation.RELATIVE_TO_SELF,
                        0.5f,
                        Animation.RELATIVE_TO_SELF,
                        0.5f
                    ).apply {
                        duration = 1400
                        repeatCount = Animation.INFINITE
                        interpolator = LinearInterpolator()
                    }
                    ivTick.startAnimation(spin)
                }
                metaRow.addView(ivTick)
            }

            bubble.addView(metaRow)

            if (!msg.isIncoming && msg.status == MessageStatus.QUEUED_RETRY) {
                val tvRetryHint = TextView(this).apply {
                    text = "No network • Retrying every 5 mins"
                    setTextColor(Color.parseColor("#FFD54F"))
                    textSize = 11f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = UiHelpers.dp(this@ChatActivity, 3)
                    }
                }
                bubble.addView(tvRetryHint)
            }

            bubble.setOnClickListener { showMessageActions(msg) }
            outer.addView(bubble)
            llContainer.addView(outer)
        }

        svMessages.post { svMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showMessageActions(msg: ChatMessage) {
        val options = mutableListOf("Quote & Reply", "Copy Message")
        if (!msg.isIncoming && msg.status == MessageStatus.QUEUED_RETRY) {
            options.add(0, "Retry Sending Now")
        }
        val title = if (msg.isIncoming) "Received Message" else "Status: ${UiHelpers.statusLabel(msg.status)}"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Retry Sending Now" -> {
                        SmartRouter.sendMessage(
                            this,
                            contactNumber,
                            msg.body,
                            null,
                            null,
                            msg.id,
                            msg.subscriptionId
                        )
                        Toast.makeText(this, "Retrying message...", Toast.LENGTH_SHORT).show()
                    }
                    "Quote & Reply" -> {
                        quotedText = msg.body
                        tvQuotedPreview.text = "Quoting: \"${msg.body.take(55)}\" (Tap to cancel)"
                        tvQuotedPreview.visibility = View.VISIBLE
                    }
                    "Copy Message" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SmartComm Message", msg.body))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }
}