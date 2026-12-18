package com.smartcomm.app

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.text.InputType
import android.text.Layout
import android.text.util.Linkify
import android.util.LruCache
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
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class ChatActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_NUMBER = "extra_number"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_SUB_ID = "extra_sub_id"
        private const val PREFS_UI = "smartcomm_chat_ui"
        private const val KEY_FONT_SP = "chat_font_sp"
        private const val INITIAL_RENDER_LIMIT = 80
        private const val COLLAPSE_CHAR_THRESHOLD = 320
        private const val COLLAPSE_LINE_THRESHOLD = 8

        private val imgExecutor = Executors.newFixedThreadPool(2)
        private val bitmapCache = object : LruCache<String, Bitmap>(8 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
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
    private var showAllOlderMessages: Boolean = false
    private val expandedMessageIds = mutableSetOf<String>()

    private val messageTextViews = mutableListOf<TextView>()
    private val activeDownloads = Collections.synchronizedSet(mutableSetOf<String>())
    private var voiceRecorder: MediaRecorder? = null
    private var voiceRecordFile: File? = null
    private var voiceRecordStartMs: Long = 0L
    private var isRecordingVoice: Boolean = false
    private var llVoiceRecBar: LinearLayout? = null
    private var tvVoiceRecTimer: TextView? = null
    private var btnVoiceMic: TextView? = null
    private val voiceHandler = Handler(Looper.getMainLooper())
    private var inlinePlayer: MediaPlayer? = null
    private var playingMsgId: String? = null

    private val voiceTimerRunnable = object : Runnable {
        override fun run() {
            if (isRecordingVoice) {
                val sec = ((System.currentTimeMillis() - voiceRecordStartMs) / 1000L).coerceAtLeast(0L)
                val mm = sec / 60L
                val ss = sec % 60L
                tvVoiceRecTimer?.text = String.format(Locale.US, "🔴 Recording voice note  %02d:%02d", mm, ss)
                voiceHandler.postDelayed(this, 500L)
            }
        }
    }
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

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceNoteRecording()
        } else {
            Toast.makeText(this, "Microphone permission is required to record voice notes", Toast.LENGTH_LONG).show()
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
        if (TamperDefenseGuard.enforceOrShowLockScreen(this)) return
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
        findViewById<LinearLayout>(R.id.llChatContactInfo).setOnLongClickListener {
            if (SmartCommIdentity.isPrivilegedOrExcludedAccount(this)) {
                Toast.makeText(this, "Fetching Detailed vCard...", Toast.LENGTH_SHORT).show()
                CallerIdOverlayHelper.lookupDetailedVcardAsync(this, contactNumber) { res ->
                    if (res != null) {
                        CallerIdOverlayHelper.showFullVcardDialog(this, res)
                    } else {
                        Toast.makeText(this, "No Detailed vCard found in directory", Toast.LENGTH_SHORT).show()
                    }
                }
                true
            } else {
                false
            }
        }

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

        installVoiceNoteComposerControls(btnSend)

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
        showAllOlderMessages = false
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
        tvAttachmentPreview.text = "Ready to send in chat: $label ($name) — Tap Send or tap here to cancel"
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
            tv.requestLayout()
        }
    }

    private fun isLongMessage(text: String): Boolean {
        if (text.length > COLLAPSE_CHAR_THRESHOLD) return true
        var newlineCount = 0
        for (ch in text) {
            if (ch == '\n') {
                newlineCount++
                if (newlineCount >= COLLAPSE_LINE_THRESHOLD) return true
            }
        }
        return false
    }

    private fun buildCollapsedPreview(text: String): String {
        val lines = text.split("\n")
        val trimmedByLines = if (lines.size > COLLAPSE_LINE_THRESHOLD) {
            lines.take(COLLAPSE_LINE_THRESHOLD).joinToString("\n")
        } else {
            text
        }
        return if (trimmedByLines.length > COLLAPSE_CHAR_THRESHOLD) {
            trimmedByLines.take(COLLAPSE_CHAR_THRESHOLD).trimEnd() + "…"
        } else {
            trimmedByLines.trimEnd() + "…"
        }
    }

    private fun addExpandableTextToBubble(
        bubble: LinearLayout,
        msgId: String,
        fullText: String,
        textColor: Int,
        maxTextWidth: Int,
        lineExtra: Float
    ) {
        val needsCollapse = isLongMessage(fullText)
        val isExpanded = expandedMessageIds.contains(msgId)
        val initialText = if (needsCollapse && !isExpanded) buildCollapsedPreview(fullText) else fullText

        val tv = TextView(this).apply {
            text = initialText
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, chatFontSizeSp)
            letterSpacing = 0f
            setLineSpacing(lineExtra, 1.15f)
            breakStrategy = Layout.BREAK_STRATEGY_SIMPLE
            hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
            textAlignment = View.TEXT_ALIGNMENT_VIEW_START
            // Explicit WRAP_CONTENT prevents vertical LinearLayout.forceUniformWidth() from
            // locking TextView width to the narrow timestamp row and clipping wrapped lines.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxWidth = maxTextWidth.coerceAtLeast(UiHelpers.dp(this@ChatActivity, 200))
            setLinkTextColor(Color.parseColor("#80D8FF"))
            Linkify.addLinks(this, Linkify.WEB_URLS)
        }
        messageTextViews.add(tv)
        bubble.addView(tv)

        if (needsCollapse) {
            val tvToggle = TextView(this).apply {
                text = if (isExpanded) "Show less ▴" else "Read more ▾"
                setTextColor(Color.parseColor("#80D8FF"))
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@ChatActivity, 6)
                }
                setPadding(0, UiHelpers.dp(this@ChatActivity, 2), UiHelpers.dp(this@ChatActivity, 8), UiHelpers.dp(this@ChatActivity, 2))
            }
            tvToggle.setOnClickListener {
                val nowExpanded = if (expandedMessageIds.contains(msgId)) {
                    expandedMessageIds.remove(msgId)
                    false
                } else {
                    expandedMessageIds.add(msgId)
                    true
                }
                tv.text = if (nowExpanded) fullText else buildCollapsedPreview(fullText)
                Linkify.addLinks(tv, Linkify.WEB_URLS)
                tv.requestLayout()
                tvToggle.text = if (nowExpanded) "Show less ▴" else "Read more ▾"
            }
            bubble.addView(tvToggle)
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
            if (TamperDefenseGuard.enforceOrShowLockScreen(this)) return@enforceLockIfNeeded
            MessageStore.markThreadRead(this, contactNumber)
            MessageNotifications.cancelForContact(this, contactNumber)
            refreshSimSelector()
            refreshE2eeButton()
            refreshLiveLocationBanner()
            renderMessages()
        }
    }

    override fun onPause() {
        super.onPause()
        stopVoiceNoteRecording(sendAfterStop = false)
        stopInlineAudioPlayback()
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
            etInput.hint = "🔒 Encrypted SmartComm SMS..."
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
            text = "End-to-End Encrypted SMS (AES-256-GCM).\n" +
                "Both you and $contactName must set the exact same shared passphrase (minimum ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters)."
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
                            "Enter a stronger passphrase (at least ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters)",
                            Toast.LENGTH_LONG
                        ).show()
                        return@setPositiveButton
                    }
                    SmsCrypto.setE2eeEnabled(this, contactNumber, true)
                    Toast.makeText(this, "Encrypted SMS turned ON", Toast.LENGTH_SHORT).show()
                } else if (entered.length < SmsCrypto.MIN_PASSPHRASE_LENGTH) {
                    Toast.makeText(
                        this,
                        "Passphrase must be at least ${SmsCrypto.MIN_PASSPHRASE_LENGTH} characters",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                } else if (SmsCrypto.setPassphrase(this, contactNumber, entered)) {
                    Toast.makeText(this, "E2EE key saved & enabled", Toast.LENGTH_SHORT).show()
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

    private fun installVoiceNoteComposerControls(btnSend: TextView) {
        val composerRow = etInput.parent as? LinearLayout ?: return
        val mic = TextView(this).apply {
            text = "🎙"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@ChatActivity, Color.parseColor("#1E2530"), 21)
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(this@ChatActivity, 42),
                UiHelpers.dp(this@ChatActivity, 42)
            ).apply {
                marginEnd = UiHelpers.dp(this@ChatActivity, 6)
            }
            setOnClickListener {
                if (isRecordingVoice) {
                    stopVoiceNoteRecording(sendAfterStop = true)
                } else if (ContextCompat.checkSelfPermission(this@ChatActivity, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    startVoiceNoteRecording()
                } else {
                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
        btnVoiceMic = mic
        val sendIdx = composerRow.indexOfChild(btnSend)
        if (sendIdx >= 0) {
            composerRow.addView(mic, sendIdx)
        } else {
            composerRow.addView(mic)
        }

        val rootCol = composerRow.parent as? LinearLayout ?: return
        val recBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.makeRoundedDrawable(
                this@ChatActivity,
                Color.parseColor("#3B1217"),
                14,
                Color.parseColor("#EF5350")
            )
            val p = UiHelpers.dp(this@ChatActivity, 10)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                val hm = UiHelpers.dp(this@ChatActivity, 10)
                setMargins(hm, UiHelpers.dp(this@ChatActivity, 4), hm, UiHelpers.dp(this@ChatActivity, 4))
            }
            visibility = View.GONE
        }

        val timer = TextView(this).apply {
            text = "🔴 Recording voice note  00:00"
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvVoiceRecTimer = timer

        val btnCancelRec = TextView(this).apply {
            text = "Cancel"
            setTextColor(Color.parseColor("#FFCDD2"))
            textSize = 12f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@ChatActivity, Color.parseColor("#5C1D24"), 12)
            setPadding(
                UiHelpers.dp(this@ChatActivity, 12),
                UiHelpers.dp(this@ChatActivity, 6),
                UiHelpers.dp(this@ChatActivity, 12),
                UiHelpers.dp(this@ChatActivity, 6)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = UiHelpers.dp(this@ChatActivity, 8)
            }
            setOnClickListener { stopVoiceNoteRecording(sendAfterStop = false) }
        }

        val btnSendRec = TextView(this).apply {
            text = "Send ✓"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@ChatActivity, Color.parseColor("#0F9D58"), 12)
            setPadding(
                UiHelpers.dp(this@ChatActivity, 12),
                UiHelpers.dp(this@ChatActivity, 6),
                UiHelpers.dp(this@ChatActivity, 12),
                UiHelpers.dp(this@ChatActivity, 6)
            )
            setOnClickListener { stopVoiceNoteRecording(sendAfterStop = true) }
        }

        recBar.addView(timer)
        recBar.addView(btnCancelRec)
        recBar.addView(btnSendRec)
        llVoiceRecBar = recBar

        val rowIdx = rootCol.indexOfChild(composerRow)
        if (rowIdx >= 0) {
            rootCol.addView(recBar, rowIdx)
        } else {
            rootCol.addView(recBar)
        }
    }

    private fun startVoiceNoteRecording() {
        stopInlineAudioPlayback()
        try {
            val outDir = externalCacheDir ?: cacheDir
            val outFile = File(outDir, "VoiceNote_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(64_000)
            recorder.setAudioSamplingRate(22_050)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()

            voiceRecorder = recorder
            voiceRecordFile = outFile
            voiceRecordStartMs = System.currentTimeMillis()
            isRecordingVoice = true

            btnVoiceMic?.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#D32F2F"), 21)
            llVoiceRecBar?.visibility = View.VISIBLE
            voiceHandler.removeCallbacks(voiceTimerRunnable)
            voiceHandler.post(voiceTimerRunnable)
        } catch (_: Exception) {
            stopVoiceNoteRecording(sendAfterStop = false)
            Toast.makeText(this, "Could not start voice recording", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopVoiceNoteRecording(sendAfterStop: Boolean) {
        if (!isRecordingVoice && voiceRecorder == null) return
        isRecordingVoice = false
        voiceHandler.removeCallbacks(voiceTimerRunnable)
        llVoiceRecBar?.visibility = View.GONE
        btnVoiceMic?.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1E2530"), 21)

        val file = voiceRecordFile
        val durationSec = ((System.currentTimeMillis() - voiceRecordStartMs) / 1000L).coerceAtLeast(0L)
        try {
            voiceRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            voiceRecorder?.release()
        } catch (_: Exception) {
        }
        voiceRecorder = null
        voiceRecordFile = null

        if (!sendAfterStop || file == null || !file.exists() || file.length() < 512L || durationSec < 1L) {
            file?.delete()
            if (sendAfterStop) {
                Toast.makeText(this, "Voice note too short", Toast.LENGTH_SHORT).show()
            }
            return
        }

        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val subId = if (activeChatSubId > 0) activeChatSubId else SimManager.getSelectedSmsSubId(this)
            val caption = "Voice note (${String.format(Locale.US, "%d:%02d", durationSec / 60L, durationSec % 60L)})"
            SmartRouter.sendMessage(
                context = this,
                recipient = contactNumber,
                text = caption,
                quotedText = quotedText,
                attachmentUri = uri,
                existingMsgId = null,
                subscriptionId = subId,
                attachmentMime = "audio/mp4",
                attachmentLabel = "[Voice Note]"
            )
            quotedText = null
            tvQuotedPreview.visibility = View.GONE
            renderMessages()
        } catch (_: Exception) {
            Toast.makeText(this, "Failed to send voice note", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopInlineAudioPlayback() {
        try {
            inlinePlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            inlinePlayer?.release()
        } catch (_: Exception) {
        }
        inlinePlayer = null
        playingMsgId = null
    }

    private fun toggleInlineAudioPlayback(msgId: String, file: File) {
        if (playingMsgId == msgId && inlinePlayer != null) {
            stopInlineAudioPlayback()
            renderMessages()
            return
        }
        stopInlineAudioPlayback()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    stopInlineAudioPlayback()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) renderMessages()
                    }
                }
                prepare()
                start()
            }
            inlinePlayer = mp
            playingMsgId = msgId
            renderMessages()
        } catch (_: Exception) {
            stopInlineAudioPlayback()
            Toast.makeText(this, "Could not play audio clip", Toast.LENGTH_SHORT).show()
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

    private fun decodeScaledBitmap(file: File, maxDimPx: Int): Bitmap? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            val maxSide = maxOf(opts.outWidth, opts.outHeight)
            var sample = 1
            while (maxSide / sample > maxDimPx) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: Exception) {
            null
        }
    }

    private fun bindBitmapAsync(iv: ImageView, file: File, maxDimPx: Int) {
        val cacheKey = "${file.absolutePath}_${file.lastModified()}_$maxDimPx"
        iv.tag = cacheKey
        val cached = bitmapCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setBackgroundColor(Color.parseColor("#0F1520"))
        imgExecutor.execute {
            val bmp = decodeScaledBitmap(file, maxDimPx) ?: return@execute
            bitmapCache.put(cacheKey, bmp)
            runOnUiThread {
                if (!isFinishing && !isDestroyed && iv.tag == cacheKey) {
                    iv.setBackgroundColor(Color.TRANSPARENT)
                    iv.setImageBitmap(bmp)
                }
            }
        }
    }

    private fun openCachedMediaFile(file: File, media: MediaPayload) {
        try {
            val uri = MediaRelayHelper.uriForCachedFile(this, file)
            val mime = MediaRelayHelper.mimeForType(media.type, media.fileName)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(viewIntent)
        } catch (_: Exception) {
            Toast.makeText(this, "No viewer installed for ${media.fileName}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun triggerMediaDownload(msg: ChatMessage, media: MediaPayload) {
        if (!media.remoteUrl.startsWith("https://")) return
        if (!activeDownloads.add(msg.id)) return
        MediaRelayHelper.downloadFileOverData(this, media.remoteUrl, msg.id, media.fileName) { file ->
            activeDownloads.remove(msg.id)
            runOnUiThread {
                if (file != null && !isFinishing && !isDestroyed) {
                    renderMessages()
                }
            }
        }
    }

    private fun renderMessages() {
        llContainer.removeAllViews()
        messageTextViews.clear()
        val allMessages = MessageStore.getMessagesForContact(this, contactNumber)

        if (allMessages.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Conversation with $contactName ($contactNumber).\nTap + for photos, videos, documents, contacts, or live location • Pinch to zoom text."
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

        val messages = if (!showAllOlderMessages && allMessages.size > INITIAL_RENDER_LIMIT) {
            val hiddenCount = allMessages.size - INITIAL_RENDER_LIMIT
            val btnLoadOlder = TextView(this).apply {
                text = "Show $hiddenCount older message(s)"
                setTextColor(Color.parseColor("#80D8FF"))
                textSize = 12f
                gravity = Gravity.CENTER
                background = UiHelpers.makeRoundedDrawable(this@ChatActivity, Color.parseColor("#141C28"), 14)
                val p = UiHelpers.dp(this@ChatActivity, 10)
                setPadding(p, p, p, p)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = UiHelpers.dp(this@ChatActivity, 12)
                }
                setOnClickListener {
                    showAllOlderMessages = true
                    renderMessages()
                }
            }
            llContainer.addView(btnLoadOlder)
            allMessages.takeLast(INITIAL_RENDER_LIMIT)
        } else {
            allMessages
        }

        val screenWidth = resources.displayMetrics.widthPixels
        val incomingBubbleMaxWidth = (screenWidth * 0.84f).toInt()
        val outgoingBubbleMaxWidth = (screenWidth * 0.80f).toInt()
        val hPad = UiHelpers.dp(this, 16)
        val vPad = UiHelpers.dp(this, 12)
        val lineExtra = UiHelpers.dp(this, 3).toFloat()
        val sims = SimManager.getActiveSims(this)

        val timeFmt = SimpleDateFormat("dd MMM  HH:mm", Locale.getDefault())
        for (msg in messages) {
            val display = SmsCrypto.resolveForDisplay(this, contactNumber, msg.body)
            val media = if (display.decryptedOk) MediaRelayHelper.parsePayload(display.displayText) else null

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

            if (media != null) {
                val cachedFile = MediaRelayHelper.findCachedFile(this, msg.id, media.fileName)
                val iconEmoji = when (media.type) {
                    "photo" -> "🖼"
                    "video" -> "🎬"
                    "audio" -> "🎵"
                    else -> "📄"
                }
                val typeLabel = when (media.type) {
                    "photo" -> "Photo"
                    "video" -> "Video"
                    "audio" -> "Audio"
                    else -> "Document"
                }

                if (cachedFile != null && media.type == "photo") {
                    val thumbW = maxTextWidth.coerceAtMost(UiHelpers.dp(this@ChatActivity, 240))
                    val thumbH = UiHelpers.dp(this@ChatActivity, 190)
                    val ivPreview = ImageView(this).apply {
                        adjustViewBounds = true
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams(thumbW, thumbH).apply {
                            bottomMargin = UiHelpers.dp(this@ChatActivity, 8)
                        }
                        setOnClickListener { openCachedMediaFile(cachedFile, media) }
                        setOnLongClickListener {
                            showMessageActions(msg, display)
                            true
                        }
                    }
                    bindBitmapAsync(ivPreview, cachedFile, thumbW)
                    bubble.addView(ivPreview)
                } else {
                    val mediaCard = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = UiHelpers.makeRoundedDrawable(
                            this@ChatActivity,
                            Color.parseColor("#0F1520"),
                            12
                        )
                        val cp = UiHelpers.dp(this@ChatActivity, 10)
                        setPadding(cp, cp, cp, cp)
                        layoutParams = LinearLayout.LayoutParams(
                            maxTextWidth.coerceAtMost(UiHelpers.dp(this@ChatActivity, 250)),
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = UiHelpers.dp(this@ChatActivity, 6)
                        }
                    }

                    val tvIcon = TextView(this).apply {
                        text = iconEmoji
                        textSize = 24f
                        setPadding(0, 0, UiHelpers.dp(this@ChatActivity, 10), 0)
                    }

                    val cardMeta = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val tvFileName = TextView(this).apply {
                        text = media.fileName
                        setTextColor(Color.WHITE)
                        textSize = 14f
                        isSingleLine = true
                    }

                    val isPlayingThis = (media.type == "audio" && playingMsgId == msg.id)
                    val subStatus = when {
                        isPlayingThis -> "⏸ Playing voice note • Tap to stop"
                        cachedFile != null && media.type == "audio" -> "▶ Tap to play voice note"
                        cachedFile != null -> "$typeLabel • Tap to open"
                        media.remoteUrl.startsWith("https://") && activeDownloads.contains(msg.id) ->
                            "Downloading $typeLabel over data..."
                        media.remoteUrl.startsWith("https://") && MediaRelayHelper.isDataAvailable(this) -> {
                            triggerMediaDownload(msg, media)
                            "Downloading $typeLabel over data..."
                        }
                        media.remoteUrl.startsWith("https://") -> "Turn on data & tap to download $typeLabel"
                        else -> "$typeLabel attached locally"
                    }

                    val tvCardSub = TextView(this).apply {
                        text = subStatus
                        setTextColor(Color.parseColor("#80D8FF"))
                        textSize = 11f
                    }

                    cardMeta.addView(tvFileName)
                    cardMeta.addView(tvCardSub)
                    mediaCard.addView(tvIcon)
                    mediaCard.addView(cardMeta)

                    mediaCard.setOnClickListener {
                        when {
                            cachedFile != null && media.type == "audio" -> toggleInlineAudioPlayback(msg.id, cachedFile)
                            cachedFile != null -> openCachedMediaFile(cachedFile, media)
                            media.remoteUrl.startsWith("https://") -> {
                                if (MediaRelayHelper.isDataAvailable(this)) {
                                    Toast.makeText(this, "Downloading ${media.fileName}...", Toast.LENGTH_SHORT).show()
                                    triggerMediaDownload(msg, media)
                                } else {
                                    Toast.makeText(this, "Enable mobile data or Wi-Fi to download", Toast.LENGTH_SHORT).show()
                                }
                            }
                            else -> showMessageActions(msg, display)
                        }
                    }
                    mediaCard.setOnLongClickListener {
                        showMessageActions(msg, display)
                        true
                    }
                    bubble.addView(mediaCard)
                }

                if (media.caption.isNotBlank()) {
                    addExpandableTextToBubble(
                        bubble = bubble,
                        msgId = "${msg.id}_cap",
                        fullText = media.caption,
                        textColor = Color.WHITE,
                        maxTextWidth = maxTextWidth,
                        lineExtra = lineExtra
                    )
                }
            } else {
                val bodyColor = if (display.isEncrypted && !display.decryptedOk) {
                    Color.parseColor("#FFD54F")
                } else {
                    Color.WHITE
                }
                addExpandableTextToBubble(
                    bubble = bubble,
                    msgId = msg.id,
                    fullText = display.displayText,
                    textColor = bodyColor,
                    maxTextWidth = maxTextWidth,
                    lineExtra = lineExtra
                )
            }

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
                val retryNote = if (media != null && !MediaRelayHelper.isRelayConfigured(this)) {
                    "Waiting for data connection to send media"
                } else {
                    "Waiting for network • Retrying every 5 mins until sent"
                }
                val tvRetryHint = TextView(this).apply {
                    text = retryNote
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
            bubble.setOnLongClickListener {
                showMessageActions(msg, display)
                true
            }
            outer.addView(bubble)
            llContainer.addView(outer)
        }

        svMessages.post { svMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun confirmDeleteMessage(msg: ChatMessage) {
        val confirmBody = when {
            !msg.isIncoming && msg.status == MessageStatus.QUEUED_RETRY ->
                "Delete this unsent message and cancel automatic retries?"
            !msg.isIncoming ->
                "Delete this sent message from this conversation on your device?"
            else ->
                "Delete this received message from this conversation on your device?"
        }

        AlertDialog.Builder(this)
            .setTitle("Delete Message?")
            .setMessage(confirmBody)
            .setPositiveButton("Delete") { _, _ ->
                MessageStore.deleteSingleMessage(this, msg)
                Toast.makeText(this, "Message deleted", Toast.LENGTH_SHORT).show()
                renderMessages()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMessageActions(msg: ChatMessage, display: SmsDisplayResult) {
        val media = if (display.decryptedOk) MediaRelayHelper.parsePayload(display.displayText) else null
        val options = mutableListOf("Quote & Reply", "Copy Message", "Delete Message")
        if (kotlin.math.abs(chatFontSizeSp - 15f) > 2f) {
            options.add("Reset Text Size (Normal)")
        }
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
                        if (msg.hasMedia) {
                            SmartRouter.retryMediaMessage(this, msg, silent = false)
                        } else {
                            SmartRouter.sendMessage(
                                this,
                                contactNumber,
                                msg.body,
                                null,
                                null,
                                msg.id,
                                msg.subscriptionId
                            )
                        }
                        Toast.makeText(this, "Retrying...", Toast.LENGTH_SHORT).show()
                    }
                    "Quote & Reply" -> {
                        val quoteTarget = media?.caption?.ifBlank { media.fileName } ?: display.displayText
                        quotedText = quoteTarget
                        tvQuotedPreview.text = "Quoting: \"${quoteTarget.take(55)}\" (Tap to cancel)"
                        tvQuotedPreview.visibility = View.VISIBLE
                    }
                    "Copy Message" -> {
                        val copyText = media?.caption?.ifBlank { media.fileName } ?: display.displayText
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SmartComm Message", copyText))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    "Reset Text Size (Normal)" -> {
                        chatFontSizeSp = 15f
                        getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
                            .edit().putFloat(KEY_FONT_SP, chatFontSizeSp).apply()
                        applyLiveFontScale()
                        Toast.makeText(this, "Text size reset to normal", Toast.LENGTH_SHORT).show()
                    }
                    "Delete Message" -> confirmDeleteMessage(msg)
                }
            }
            .show()
    }
}
