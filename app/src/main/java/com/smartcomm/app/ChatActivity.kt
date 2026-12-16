package com.smartcomm.app

import android.Manifest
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
import android.text.InputType
import android.text.Layout
import android.text.util.Linkify
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NUMBER = "extra_number"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_SUB_ID = "extra_sub_id"
        private const val PREFS_UI = "smartcomm_chat_ui"
        private const val KEY_FONT_SP = "chat_font_sp"
    }

    private var contactNumber: String = ""
    private var contactName: String = ""
    private var activeChatSubId: Int = -1
    private var quotedText: String? = null
    private var selectedAttachmentUri: Uri? = null
    private var selectedAttachmentMime: String? = null
    private var selectedAttachmentLabel: String? = null
    private var pendingCameraUri: Uri? = null
    private var pendingLocationAction: AttachmentAction? = null
    private var chatFontSizeSp: Float = 15f

    private val messageTextViews = mutableListOf<TextView>()
    private lateinit var scaleDetector: ScaleGestureDetector

    private lateinit var svMessages: ScrollView
    private lateinit var llContainer: LinearLayout
    private lateinit var etInput: EditText
    private lateinit var tvQuotedPreview: TextView
    private lateinit var tvAttachmentPreview: TextView
    private lateinit var tvLiveLocationBanner: TextView
    private lateinit var tvSimSelector: TextView
    private lateinit var tvAvatar: TextView
    private lateinit var tvChatName: TextView
    private lateinit var tvChatNumber: TextView
    private lateinit var btnChatE2ee: TextView

    private val imagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            attachFile(uri, "image/*", "[Photo]")
        }
    }

    private val videoPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            attachFile(uri, "video/*", "[Video]")
        }
    }

    private val audioPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            attachFile(uri, "audio/*", "[Audio]")
        }
    }

    private val documentPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            val mime = contentResolver.getType(uri) ?: "*/*"
            val fileName = AttachmentSheet.getDisplayName(this, uri)
            attachFile(uri, mime, "[Document: $fileName]")
        }
    }

    private val cameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUri
        if (success && uri != null) {
            attachFile(uri, "image/jpeg", "[Camera Photo]")
        }
        pendingCameraUri = null
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val action = pendingLocationAction
        pendingLocationAction = null
        if (LocationHelper.hasLocationPermission(this)) {
            if (action == AttachmentAction.CURRENT_LOCATION) {
                sendCurrentLocationPin()
            } else if (action == AttachmentAction.LIVE_LOCATION) {
                showLiveLocationDurationDialog()
            }
        } else {
            Toast.makeText(this, "Location permission is required to share GPS pins", Toast.LENGTH_LONG).show()
        }
    }

    private val liveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (SecurityVault.isSessionLocked(this@ChatActivity)) return
            val latestIncomingSub = MessageStore.getLastIncomingSubIdForContact(this@ChatActivity, contactNumber)
            if (latestIncomingSub > 0 && activeChatSubId <= 0) {
                activeChatSubId = latestIncomingSub
                refreshSimSelector()
            }
            refreshLiveLocationBanner()
            renderMessages()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecurityVault.applyScreenProtection(this)
        setContentView(R.layout.activity_chat)

        chatFontSizeSp = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
            .getFloat(KEY_FONT_SP, 15f)
            .coerceIn(12f, 28f)

        svMessages = findViewById(R.id.svChatMessages)
        llContainer = findViewById(R.id.llChatContainer)
        etInput = findViewById(R.id.etChatInput)
        tvQuotedPreview = findViewById(R.id.tvChatQuotedPreview)
        tvAttachmentPreview = findViewById(R.id.tvChatImagePreview)
        tvLiveLocationBanner = findViewById(R.id.tvLiveLocationBanner)
        tvSimSelector = findViewById(R.id.tvChatSimSelector)
        tvAvatar = findViewById(R.id.tvChatAvatar)
        tvChatName = findViewById(R.id.tvChatName)
        tvChatNumber = findViewById(R.id.tvChatNumber)
        btnChatE2ee = findViewById(R.id.btnChatE2ee)

        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = (chatFontSizeSp * detector.scaleFactor).coerceIn(12f, 28f)
                    if (kotlin.math.abs(next - chatFontSizeSp) >= 0.15f) {
                        chatFontSizeSp = next
                        applyLiveFontScale()
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
                        .edit().putFloat(KEY_FONT_SP, chatFontSizeSp).apply()
                }
            }
        )

        findViewById<TextView>(R.id.btnChatBack).setOnClickListener { finish() }

        val openProfile: (View) -> Unit = {
            val i = Intent(this, CallerProfileActivity::class.java).apply {
                putExtra(CallerProfileActivity.EXTRA_NUMBER, contactNumber)
                putExtra(CallerProfileActivity.EXTRA_NAME, contactName)
            }
            startActivity(i)
        }
        tvAvatar.setOnClickListener(openProfile)
        findViewById<LinearLayout>(R.id.llChatContactInfo).setOnClickListener(openProfile)

        btnChatE2ee.setOnClickListener { showE2eeSetupDialog() }

        tvLiveLocationBanner.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Stop Live Location?")
                .setMessage("Stop sharing automatic GPS updates with $contactName?")
                .setPositiveButton("Stop Sharing") { _, _ ->
                    LocationHelper.stopLiveLocation(this, contactNumber)
                    val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
                    SmartRouter.sendMessage(this, contactNumber, "Live Location sharing ended.", null, null, null, subId)
                    refreshLiveLocationBanner()
                    renderMessages()
                }
                .setNegativeButton("Keep Sharing", null)
                .show()
        }

        val btnCall = findViewById<TextView>(R.id.btnChatCall)
        btnCall.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 18)
        btnCall.setOnClickListener { UiHelpers.placeCall(this, contactNumber) }

        val btnAttach = findViewById<TextView>(R.id.btnChatAttach)
        btnAttach.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1E2530"), 21)
        btnAttach.setOnClickListener {
            AttachmentSheet.show(this) { action -> handleAttachmentAction(action) }
        }

        etInput.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1A1E24"), 21)

        tvSimSelector.background = UiHelpers.makeRoundedDrawable(
            this,
            Color.parseColor("#1A2B44"),
            12,
            Color.parseColor("#2E4A75")
        )
        tvSimSelector.setOnClickListener {
            SimManager.showSmsSimPickerDialog(this) { chosen ->
                activeChatSubId = chosen.subId
                refreshSimSelector()
                Toast.makeText(this, "Replying with ${chosen.fullLabel}", Toast.LENGTH_SHORT).show()
            }
        }

        val btnSend = findViewById<TextView>(R.id.btnChatSend)
        btnSend.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 21)
        btnSend.setOnClickListener { sendCurrentMessage() }

        tvQuotedPreview.setOnClickListener {
            quotedText = null
            tvQuotedPreview.visibility = View.GONE
        }
        tvAttachmentPreview.setOnClickListener {
            clearAttachment()
        }

        bindIntent(intent)
        if (SecurityVault.isSessionLocked(this)) {
            findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindIntent(intent)
    }

    private fun bindIntent(inIntent: Intent) {
        contactNumber = inIntent.getStringExtra(EXTRA_NUMBER) ?: ""
        val passedName = inIntent.getStringExtra(EXTRA_NAME)
        contactName = if (!passedName.isNullOrBlank()) {
            passedName
        } else {
            ContactAndCallStore.resolveContactName(this, contactNumber)
        }

        val passedSub = inIntent.getIntExtra(EXTRA_SUB_ID, -1)
        val lastIncomingSub = MessageStore.getLastIncomingSubIdForContact(this, contactNumber)
        val activeSims = SimManager.getActiveSims(this)

        activeChatSubId = when {
            passedSub > 0 && activeSims.any { it.subId == passedSub } -> passedSub
            lastIncomingSub > 0 && activeSims.any { it.subId == lastIncomingSub } -> lastIncomingSub
            else -> SimManager.getSelectedSmsSubId(this)
        }

        tvAvatar.text = UiHelpers.initialFor(contactName)
        tvAvatar.background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(contactName))
        tvChatName.text = contactName
        tvChatNumber.text = contactNumber
    }

    private fun handleAttachmentAction(action: AttachmentAction) {
        when (action) {
            AttachmentAction.GALLERY -> imagePicker.launch("image/*")
            AttachmentAction.VIDEO -> videoPicker.launch("video/*")
            AttachmentAction.AUDIO -> audioPicker.launch("audio/*")
            AttachmentAction.DOCUMENT -> documentPicker.launch(arrayOf("*/*"))
            AttachmentAction.CAMERA -> launchCameraCapture()
            AttachmentAction.CONTACT -> {
                ContactPickerSheet.showSingleSelect(this, "Attach Contact Card") { chosen ->
                    val cardText = "👤 Contact: ${chosen.name}\nPhone: ${chosen.number}"
                    AlertDialog.Builder(this)
                        .setTitle("Share Contact Card")
                        .setMessage(cardText)
                        .setPositiveButton("Send Now") { _, _ ->
                            val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
                            SmartRouter.sendMessage(this, contactNumber, cardText, quotedText, null, null, subId)
                            quotedText = null
                            tvQuotedPreview.visibility = View.GONE
                            renderMessages()
                        }
                        .setNeutralButton("Insert in Message") { _, _ ->
                            val existing = etInput.text.toString()
                            val combined = if (existing.isBlank()) cardText else "$existing\n$cardText"
                            etInput.setText(combined)
                            etInput.setSelection(combined.length)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            AttachmentAction.CURRENT_LOCATION -> {
                if (LocationHelper.hasLocationPermission(this)) {
                    sendCurrentLocationPin()
                } else {
                    pendingLocationAction = AttachmentAction.CURRENT_LOCATION
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
            AttachmentAction.LIVE_LOCATION -> {
                if (LocationHelper.hasLocationPermission(this)) {
                    showLiveLocationDurationDialog()
                } else {
                    pendingLocationAction = AttachmentAction.LIVE_LOCATION
                    locationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
        }
    }

    private fun launchCameraCapture() {
        try {
            val dir = externalCacheDir ?: cacheDir
            val photoFile = File(dir, "smartcomm_cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            pendingCameraUri = uri
            cameraLauncher.launch(uri)
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to open camera on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun attachFile(uri: Uri, mime: String, label: String) {
        selectedAttachmentUri = uri
        selectedAttachmentMime = mime
        selectedAttachmentLabel = label
        val name = AttachmentSheet.getDisplayName(this, uri)
        tvAttachmentPreview.text = "Attached $label ($name) — Tap Send to share or tap here to remove"
        tvAttachmentPreview.visibility = View.VISIBLE
    }

    private fun clearAttachment() {
        selectedAttachmentUri = null
        selectedAttachmentMime = null
        selectedAttachmentLabel = null
        tvAttachmentPreview.visibility = View.GONE
    }

    private fun sendCurrentLocationPin() {
        Toast.makeText(this, "Getting current GPS location...", Toast.LENGTH_SHORT).show()
        LocationHelper.fetchCurrentLocation(this) { loc ->
            if (loc == null) {
                Toast.makeText(this, "Turn on GPS / Location Services and try again", Toast.LENGTH_LONG).show()
                return@fetchCurrentLocation
            }
            val msg = LocationHelper.formatLocationSms(loc, isLive = false)
            val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
            SmartRouter.sendMessage(this, contactNumber, msg, quotedText, null, null, subId)
            quotedText = null
            tvQuotedPreview.visibility = View.GONE
            renderMessages()
        }
    }

    private fun showLiveLocationDurationDialog() {
        val choices = arrayOf(
            "15 minutes (updates every 5 mins)",
            "30 minutes (updates every 5 mins)",
            "60 minutes (updates every 5 mins)"
        )
        val durations = intArrayOf(15, 30, 60)
        AlertDialog.Builder(this)
            .setTitle("Share Live Location with $contactName")
            .setItems(choices) { _, which ->
                val mins = durations[which]
                val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
                Toast.makeText(this, "Starting Live Location ($mins min)...", Toast.LENGTH_SHORT).show()
                LocationHelper.startLiveLocation(this, contactNumber, subId, mins) { started ->
                    if (started) {
                        refreshLiveLocationBanner()
                        renderMessages()
                        Toast.makeText(this, "Live Location started for $mins minutes", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "Could not acquire GPS fix — enable Location Services", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshLiveLocationBanner() {
        if (LocationHelper.isLiveLocationActive(this, contactNumber)) {
            val mins = LocationHelper.remainingLiveMinutes(this, contactNumber)
            tvLiveLocationBanner.text = "🔴 Live Location active (~$mins min left) — Tap to STOP"
            tvLiveLocationBanner.visibility = View.VISIBLE
        } else {
            tvLiveLocationBanner.visibility = View.GONE
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        if (scaleDetector.isInProgress || ev.pointerCount >= 2) {
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applyLiveFontScale() {
        val lineExtra = UiHelpers.dp(this, 3).toFloat()
        for (tv in messageTextViews) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, chatFontSizeSp)
            tv.letterSpacing = 0f
            tv.setLineSpacing(lineExtra, 1.15f)
        }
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
        SecurityVault.enforceLockIfNeeded(this, findViewById(android.R.id.content)) {
            MessageNotifications.cancelForContact(this, contactNumber)
            refreshSimSelector()
            refreshE2eeButton()
            refreshLiveLocationBanner()
            renderMessages()
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(liveReceiver)
        } catch (_: Exception) {
        }
    }

    private fun refreshE2eeButton() {
        val active = SmsCrypto.isE2eeEnabled(this, contactNumber)
        if (active) {
            btnChatE2ee.text = "🔒 ON"
            btnChatE2ee.setTextColor(Color.WHITE)
            btnChatE2ee.background = UiHelpers.makeRoundedDrawable(
                this,
                Color.parseColor("#0F9D58"),
                18,
                Color.parseColor("#D4AF37")
            )
            etInput.hint = "🔒 Encrypted SmartComm SMS (SC2)..."
        } else {
            btnChatE2ee.text = "E2EE"
            btnChatE2ee.setTextColor(Color.parseColor("#C5CEDB"))
            btnChatE2ee.background = UiHelpers.makeRoundedDrawable(
                this,
                Color.parseColor("#1E2530"),
                18,
                Color.parseColor("#2E3A4D")
            )
            etInput.hint = "Message (tap + for files, contacts, location)"
        }
    }

    private fun showE2eeSetupDialog() {
        val existingPass = SmsCrypto.getPassphrase(this, contactNumber)
        val hasPass = !existingPass.isNullOrBlank()
        val isEnabled = SmsCrypto.isE2eeEnabled(this, contactNumber)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 24, 44, 12)
        }

        val tvInfo = TextView(this).apply {
            text = "Hardened SmartComm E2EE SMS (SC2: AES-256-GCM + 600k PBKDF2 + Anti-Replay).\n" +
                "Both you and $contactName must set the exact same shared passphrase (minimum ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters). Carriers only see scrambled SC2: ciphertext."
            setTextColor(Color.parseColor("#B0BEC5"))
            textSize = 12f
            setPadding(0, 0, 0, 16)
        }

        val etPass = EditText(this).apply {
            hint = if (hasPass) {
                "Enter new passphrase (min ${SmsCrypto.MIN_PASSPHRASE_LENGTH} chars) to replace"
            } else {
                "Shared passphrase (min ${SmsCrypto.MIN_PASSPHRASE_LENGTH} chars)"
            }
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        layout.addView(tvInfo)
        layout.addView(etPass)

        val builder = AlertDialog.Builder(this)
            .setTitle(if (isEnabled) "🔒 E2EE Active for $contactName" else "Enable Encrypted SMS (E2EE)")
            .setView(layout)
            .setPositiveButton(if (hasPass && !isEnabled) "Save & Enable" else "Save Passphrase") { _, _ ->
                val entered = etPass.text.toString().trim()
                if (entered.isBlank() && hasPass) {
                    if ((existingPass?.length ?: 0) < SmsCrypto.MIN_PASSPHRASE_LENGTH) {
                        Toast.makeText(
                            this,
                            "Upgrade required: enter a stronger passphrase (at least ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters)",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setPositiveButton
                    }
                    SmsCrypto.setE2eeEnabled(this, contactNumber, true)
                    Toast.makeText(this, "Encrypted SMS turned ON", Toast.LENGTH_SHORT).show()
                } else if (entered.length < SmsCrypto.MIN_PASSPHRASE_LENGTH) {
                    Toast.makeText(
                        this,
                        "Passphrase must be at least ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters for strong offline brute-force resistance",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                } else if (SmsCrypto.setPassphrase(this, contactNumber, entered)) {
                    Toast.makeText(this, "Hardened SC2 E2EE key saved & enabled", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Keystore encryption error — passphrase not saved", Toast.LENGTH_LONG).show()
                }
                refreshE2eeButton()
                renderMessages()
            }
            .setNegativeButton("Cancel", null)

        if (isEnabled) {
            builder.setNeutralButton("Pause E2EE") { _, _ ->
                SmsCrypto.setE2eeEnabled(this, contactNumber, false)
                Toast.makeText(this, "Paused E2EE (passphrase kept for reading old encrypted texts)", Toast.LENGTH_LONG).show()
                refreshE2eeButton()
            }
        } else if (hasPass) {
            builder.setNeutralButton("Remove Key") { _, _ ->
                SmsCrypto.clearE2ee(this, contactNumber)
                Toast.makeText(this, "E2EE key removed for $contactName", Toast.LENGTH_SHORT).show()
                refreshE2eeButton()
                renderMessages()
            }
        }

        builder.show()
    }

    private fun refreshSimSelector() {
        val sims = SimManager.getActiveSims(this)
        if (sims.size > 1) {
            val chosen = sims.firstOrNull { it.subId == activeChatSubId } ?: SimManager.getSelectedSmsSim(this)
            tvSimSelector.text = "${chosen?.shortLabel ?: "SIM 1"} ▾"
            tvSimSelector.visibility = View.VISIBLE
        } else {
            tvSimSelector.visibility = View.GONE
        }
    }

    private fun sendCurrentMessage() {
        val text = etInput.text.toString().trim()
        if (text.isBlank() && selectedAttachmentUri == null) {
            Toast.makeText(this, "Type a message or tap + to attach", Toast.LENGTH_SHORT).show()
            return
        }
        val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
        SmartRouter.sendMessage(
            context = this,
            recipient = contactNumber,
            text = text,
            quotedText = quotedText,
            attachmentUri = selectedAttachmentUri,
            existingMsgId = null,
            subscriptionId = subId,
            attachmentMime = selectedAttachmentMime,
            attachmentLabel = selectedAttachmentLabel
        )
        etInput.text.clear()
        quotedText = null
        tvQuotedPreview.visibility = View.GONE
        clearAttachment()
        renderMessages()
    }

    private fun renderMessages() {
        llContainer.removeAllViews()
        messageTextViews.clear()
        val messages = MessageStore.getMessagesForContact(this, contactNumber)

        if (messages.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Conversation with $contactName ($contactNumber).\nTap + for documents, contacts, or live location • Pinch to zoom text."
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

        val screenWidth = resources.displayMetrics.widthPixels
        val incomingBubbleMaxWidth = (screenWidth * 0.86f).toInt()
        val outgoingBubbleMaxWidth = (screenWidth * 0.78f).toInt()
        val hPad = UiHelpers.dp(this, 16)
        val vPad = UiHelpers.dp(this, 12)
        val lineExtra = UiHelpers.dp(this, 3).toFloat()
        val sims = SimManager.getActiveSims(this)

        val timeFmt = SimpleDateFormat("dd MMM  HH:mm", Locale.getDefault())
        for (msg in messages) {
            val display = SmsCrypto.resolveForDisplay(this, contactNumber, msg.body)

            val outer = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (msg.isIncoming) Gravity.START else Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, UiHelpers.dp(this@ChatActivity, 12))
                }
            }

            val bubble = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val bgColor = when {
                    display.isEncrypted && display.decryptedOk && !msg.isIncoming -> Color.parseColor("#0D4A36")
                    display.isEncrypted && display.decryptedOk && msg.isIncoming -> Color.parseColor("#132A24")
                    msg.isIncoming -> Color.parseColor("#1A1F29")
                    else -> Color.parseColor("#1546A6")
                }
                val stroke = if (display.isEncrypted) Color.parseColor("#0F9D58") else null
                background = UiHelpers.makeRoundedDrawable(this@ChatActivity, bgColor, 18, stroke)
                setPadding(hPad, vPad, hPad, vPad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (msg.isIncoming) {
                        marginEnd = UiHelpers.dp(this@ChatActivity, 16)
                    } else {
                        marginStart = UiHelpers.dp(this@ChatActivity, 32)
                    }
                }
            }

            val maxTextWidth = (if (msg.isIncoming) incomingBubbleMaxWidth else outgoingBubbleMaxWidth) - (hPad * 2)

            val tvBody = TextView(this).apply {
                text = display.displayText
                setTextColor(if (display.isEncrypted && !display.decryptedOk) Color.parseColor("#FFD54F") else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, chatFontSizeSp)
                letterSpacing = 0f
                setLineSpacing(lineExtra, 1.15f)
                breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
                hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                maxWidth = maxTextWidth.coerceAtLeast(UiHelpers.dp(this@ChatActivity, 200))
                setLinkTextColor(Color.parseColor("#80D8FF"))
                Linkify.addLinks(this, Linkify.WEB_URLS)
            }
            messageTextViews.add(tvBody)
            bubble.addView(tvBody)

            val metaRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@ChatActivity, 6)
                    gravity = Gravity.END
                }
            }

            val e2eeTag = if (display.isEncrypted) "🔒 E2EE • " else ""
            val simTag = if (sims.size > 1 && msg.subscriptionId > 0) {
                sims.firstOrNull { it.subId == msg.subscriptionId }?.shortLabel?.let { "$it • " } ?: ""
            } else {
                ""
            }

            val tvTime = TextView(this).apply {
                text = "$e2eeTag$simTag${timeFmt.format(Date(msg.timestamp))}"
                setTextColor(if (display.isEncrypted) Color.parseColor("#A5D6A7") else Color.parseColor("#B0BEC5"))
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
                    text = "No network • Retrying every 5 mins until sent"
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

            bubble.setOnClickListener { showMessageActions(msg, display) }
            outer.addView(bubble)
            llContainer.addView(outer)
        }

        svMessages.post { svMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun showMessageActions(msg: ChatMessage, display: SmsDisplayResult) {
        val options = mutableListOf("Quote & Reply", "Copy Message")
        if (display.isEncrypted && !display.decryptedOk) {
            options.add(0, "Enter Shared E2EE Passphrase")
        }
        if (!msg.isIncoming && msg.status == MessageStatus.QUEUED_RETRY) {
            options.add(0, "Retry Sending Now")
        }
        val title = if (msg.isIncoming) {
            if (display.isEncrypted) "🔒 Encrypted Message" else "Received Message"
        } else {
            "Status: ${UiHelpers.statusLabel(msg.status)}"
        }

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Enter Shared E2EE Passphrase" -> showE2eeSetupDialog()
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
                        quotedText = display.displayText
                        tvQuotedPreview.text = "Quoting: \"${display.displayText.take(55)}\" (Tap to cancel)"
                        tvQuotedPreview.visibility = View.VISIBLE
                    }
                    "Copy Message" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SmartComm Message", display.displayText))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }
}