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
import java.util.Collections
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
    private val activeDownloads = Collections.synchronizedSet(mutableSetOf<String>())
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
                    val cardText = "👤 Contact: ${chosen.name}\nPhone:${chosen.number}"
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
        Toast.makeText(this, "Getting current GPS location