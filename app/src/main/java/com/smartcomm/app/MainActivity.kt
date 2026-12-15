package com.smartcomm.app

import android.Manifest
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etRecipient: EditText
    private lateinit var etMessage: EditText
    private lateinit var tvQuotedPreview: TextView
    private lateinit var tvImagePreview: TextView
    private lateinit var llMessagesContainer: LinearLayout

    private var quotedText: String? = null
    private var selectedImageUri: Uri? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { }

    private val imagePickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            selectedImageUri = uri
            tvImagePreview.text = "Photo attached — will auto-switch to MMS (Tap to remove)"
            tvImagePreview.visibility = View.VISIBLE
        }
    }

    private val newMessageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshMessages()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etRecipient = findViewById(R.id.etRecipient)
        etMessage = findViewById(R.id.etMessage)
        tvQuotedPreview = findViewById(R.id.tvQuotedPreview)
        tvImagePreview = findViewById(R.id.tvImagePreview)
        llMessagesContainer = findViewById(R.id.llMessagesContainer)

        requestRequiredPermissions()
        scheduleMonthlyGroupsWorker()
        ForceUpdater.checkForForceUpdate(this)

        findViewById<Button>(R.id.btnDefaultSms).setOnClickListener { requestDefaultSmsRole() }
        findViewById<Button>(R.id.btnDefaultCallerId).setOnClickListener { requestCallScreeningRole() }
        findViewById<Button>(R.id.btnCallerApi).setOnClickListener { showCallerApiDialog() }
        findViewById<Button>(R.id.btnCall).setOnClickListener { placePhoneCall() }
        findViewById<Button>(R.id.btnAttachImage).setOnClickListener { imagePickerLauncher.launch("image/*") }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendSmartMessage() }
        findViewById<Button>(R.id.btnAddGroup).setOnClickListener { showCreateGroupDialog() }
        findViewById<Button>(R.id.btnManageGroups).setOnClickListener { showManageGroupsDialog() }

        tvQuotedPreview.setOnClickListener {
            quotedText = null
            tvQuotedPreview.visibility = View.GONE
        }

        tvImagePreview.setOnClickListener {
            selectedImageUri = null
            tvImagePreview.visibility = View.GONE
        }

        refreshMessages()
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this,
            newMessageReceiver,
            IntentFilter("com.smartcomm.app.NEW_MESSAGE"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshMessages()
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(newMessageReceiver)
        } catch (_: Exception) {
        }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun requestDefaultSmsRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_SMS) && !rm.isRoleHeld(RoleManager.ROLE_SMS)) {
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
            } else {
                Toast.makeText(this, "SmartComm is already your Default SMS app", Toast.LENGTH_SHORT).show()
            }
        } else {
            val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
            intent.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
            roleLauncher.launch(intent)
        }
    }

    private fun requestCallScreeningRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = getSystemService(RoleManager::class.java)
            if (rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING) && !rm.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
                roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING))
            } else {
                Toast.makeText(this, "Caller ID Screening is already active", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Caller ID Screening requires Android 10+", Toast.LENGTH_SHORT).show()
        }
    }

    private fun placePhoneCall() {
        val number = etRecipient.text.toString().trim()
        if (number.isBlank()) {
            Toast.makeText(this, "Enter a phone number first", Toast.LENGTH_SHORT).show()
            return
        }
        val hasCallPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        startActivity(Intent(action, Uri.parse("tel:$number")))
    }

    private fun sendSmartMessage() {
        val recipient = etRecipient.text.toString().trim()
        val text = etMessage.text.toString().trim()
        if (recipient.isBlank() || (text.isBlank() && selectedImageUri == null)) {
            Toast.makeText(this, "Enter a number and a message or photo", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            SmartRouter.sendMessage(this, recipient, text, quotedText, selectedImageUri)
            etMessage.text.clear()
            quotedText = null
            selectedImageUri = null
            tvQuotedPreview.visibility = View.GONE
            tvImagePreview.visibility = View.GONE
            Toast.makeText(this, "Message sent", Toast.LENGTH_SHORT).show()
            refreshMessages()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to send: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshMessages() {
        llMessagesContainer.removeAllViews()
        val messages = MessageStore.getMessages(this)
        if (messages.isEmpty()) {
            val empty = TextView(this).apply {
                text = "No messages yet. Incoming and sent texts will appear here."
                setTextColor(Color.DKGRAY)
                setPadding(12, 16, 12, 16)
            }
            llMessagesContainer.addView(empty)
            return
        }

        val fmt = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
        for (msg in messages) {
            val card = TextView(this).apply {
                val tag = if (msg.isIncoming) "From" else "To"
                text = "$tag ${msg.sender}  •  ${fmt.format(Date(msg.timestamp))}\n${msg.body}"
                setBackgroundColor(if (msg.isIncoming) Color.WHITE else Color.parseColor("#E3F2FD"))
                setTextColor(Color.parseColor("#212121"))
                setPadding(24, 20, 24, 20)
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.setMargins(0, 0, 0, 14)
                layoutParams = params
                setOnClickListener {
                    etRecipient.setText(msg.sender)
                    quotedText = msg.body
                    tvQuotedPreview.text = "Quoting: \"${msg.body.take(50)}\" (Tap to cancel)"
                    tvQuotedPreview.visibility = View.VISIBLE
                    Toast.makeText(this@MainActivity, "Quoted message attached", Toast.LENGTH_SHORT).show()
                }
            }
            llMessagesContainer.addView(card)
        }
    }

    private fun showCallerApiDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etUrl = EditText(this).apply {
            hint = "API Endpoint URL (e.g. https://api.example.com/lookup)"
            setText(MessageStore.getCallerApiUrl(this@MainActivity))
        }
        val etKey = EditText(this).apply {
            hint = "API Key (optional)"
            setText(MessageStore.getCallerApiKey(this@MainActivity))
        }
        layout.addView(etUrl)
        layout.addView(etKey)

        AlertDialog.Builder(this)
            .setTitle("Caller ID API Setup")
            .setView(layout)
            .setPositiveButton("Save") { _, _ ->
                MessageStore.saveCallerApi(this, etUrl.text.toString(), etKey.text.toString())
                Toast.makeText(this, "Caller ID API saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCreateGroupDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etName = EditText(this).apply { hint = "Group Name (e.g. Monthly Clients)" }
        val etNumbers = EditText(this).apply { hint = "Numbers separated by commas" }
        val etTemplate = EditText(this).apply { hint = "Monthly message text" }
        layout.addView(etName)
        layout.addView(etNumbers)
        layout.addView(etTemplate)

        AlertDialog.Builder(this)
            .setTitle("New Monthly SMS Group")
            .setView(layout)
            .setPositiveButton("Save Group") { _, _ ->
                val name = etName.text.toString().trim()
                val nums = etNumbers.text.toString().split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
                val template = etTemplate.text.toString().trim()
                if (name.isBlank() || nums.isEmpty() || template.isBlank()) {
                    Toast.makeText(this, "Fill in all fields", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val groups = MessageStore.getGroups(this)
                groups.add(SmsGroup(UUID.randomUUID().toString(), name, template, nums, true))
                MessageStore.saveGroups(this, groups)
                scheduleMonthlyGroupsWorker()
                Toast.makeText(this, "Group '$name' saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageGroupsDialog() {
        val groups = MessageStore.getGroups(this)
        if (groups.isEmpty()) {
            Toast.makeText(this, "No groups yet. Tap '+ New Group' first.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = groups.map { "${it.name} (${it.recipients.size} recipients)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select a Group")
            .setItems(labels) { _, index -> showGroupActionsDialog(groups, index) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showGroupActionsDialog(groups: MutableList<SmsGroup>, index: Int) {
        val group = groups[index]
        val actions = arrayOf("Send Group Message Now", "Edit Recipients", "Delete Group")
        AlertDialog.Builder(this)
            .setTitle(group.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        val req = OneTimeWorkRequestBuilder<GroupSchedulerWorker>()
                            .setInputData(workDataOf("group_id" to group.id))
                            .build()
                        WorkManager.getInstance(this).enqueue(req)
                        Toast.makeText(this, "Sending to ${group.recipients.size} recipients...", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val etNums = EditText(this).apply {
                            setText(group.recipients.joinToString(", "))
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Edit Recipients (comma-separated)")
                            .setView(etNums)
                            .setPositiveButton("Update") { _, _ ->
                                group.recipients.clear()
                                group.recipients.addAll(
                                    etNums.text.toString().split(",").map { it.trim() }.filter { it.isNotBlank() }
                                )
                                MessageStore.saveGroups(this, groups)
                                Toast.makeText(this, "Recipients updated", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    2 -> {
                        groups.removeAt(index)
                        MessageStore.saveGroups(this, groups)
                        Toast.makeText(this, "Group deleted", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun scheduleMonthlyGroupsWorker() {
        val work = PeriodicWorkRequestBuilder<GroupSchedulerWorker>(30, TimeUnit.DAYS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "smartcomm_monthly_groups",
            ExistingPeriodicWorkPolicy.KEEP,
            work
        )
    }
}