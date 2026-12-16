package com.smartcomm.app

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.CallLog
import android.provider.Settings
import android.provider.Telephony
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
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
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private enum class ActiveTab { CALLS, MESSAGES, GROUPS, SECURITY }
    private enum class CallSubMode { HISTORY, CONTACTS, FAVORITES }

    private sealed class DirectoryRow {
        data class LetterHeader(val letter: String) : DirectoryRow()
        data class ContactItem(val entry: ContactEntry) : DirectoryRow()
    }

    private var activeTab = ActiveTab.CALLS
    private var callSubMode = CallSubMode.HISTORY
    private var callFilter: Int? = null
    private var searchQuery: String = ""
    private var initialIntentHandled = false
    private var integrityWarningShown = false

    private lateinit var etSearch: EditText
    private lateinit var btnQuickAction: TextView
    private lateinit var hsvFilters: HorizontalScrollView
    private lateinit var llFilterBar: LinearLayout
    private lateinit var hsvFrequent: HorizontalScrollView
    private lateinit var llFrequentContacts: LinearLayout
    private lateinit var svMainContent: ScrollView
    private lateinit var llMainList: LinearLayout

    private lateinit var llContactsDirectoryContainer: LinearLayout
    private lateinit var tvContactsCountHeader: TextView
    private lateinit var btnAddNewContactInline: TextView
    private lateinit var lvContactsDirectory: ListView

    private lateinit var llFloatingBottomBar: LinearLayout
    private lateinit var llCallModePill: LinearLayout
    private lateinit var btnModeHistory: ImageView
    private lateinit var btnModeContacts: ImageView
    private lateinit var btnModeFavorites: ImageView
    private lateinit var btnDialpadFab: ImageView

    private lateinit var tabCalls: TextView
    private lateinit var tabMessages: TextView
    private lateinit var tabGroups: TextView
    private lateinit var tabSecurity: TextView

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (!SecurityVault.isSessionLocked(this)) {
            ContactAndCallStore.syncSystemSmsIfNeeded(this)
            refreshCurrentTab()
            promptGmailLinkOnFirstLaunchIfNeeded()
        }
    }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ContactAndCallStore.syncSystemSmsIfNeeded(this)
        refreshCurrentTab()
    }

    private val gmailAccountLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val accountName = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)?.trim()
            if (!accountName.isNullOrBlank()) {
                ContactAndCallStore.saveLinkedGmail(this, accountName)
                Toast.makeText(this, "Linked Gmail: $accountName", Toast.LENGTH_LONG).show()
                refreshCurrentTab()
            }
        }
    }

    private val newMessageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!SecurityVault.isSessionLocked(this@MainActivity) && activeTab == ActiveTab.MESSAGES) {
                renderMessagesTab()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecurityVault.applyScreenProtection(this)
        setContentView(R.layout.activity_main)

        MessageNotifications.ensureChannels(this)

        etSearch = findViewById(R.id.etSearch)
        btnQuickAction = findViewById(R.id.btnQuickAction)
        hsvFilters = findViewById(R.id.hsvFilters)
        llFilterBar = findViewById(R.id.llFilterBar)
        hsvFrequent = findViewById(R.id.hsvFrequent)
        llFrequentContacts = findViewById(R.id.llFrequentContacts)
        svMainContent = findViewById(R.id.svMainContent)
        llMainList = findViewById(R.id.llMainList)

        llContactsDirectoryContainer = findViewById(R.id.llContactsDirectoryContainer)
        tvContactsCountHeader = findViewById(R.id.tvContactsCountHeader)
        btnAddNewContactInline = findViewById(R.id.btnAddNewContactInline)
        lvContactsDirectory = findViewById(R.id.lvContactsDirectory)

        llFloatingBottomBar = findViewById(R.id.llFloatingBottomBar)
        llCallModePill = findViewById(R.id.llCallModePill)
        btnModeHistory = findViewById(R.id.btnModeHistory)
        btnModeContacts = findViewById(R.id.btnModeContacts)
        btnModeFavorites = findViewById(R.id.btnModeFavorites)
        btnDialpadFab = findViewById(R.id.btnDialpadFab)

        tabCalls = findViewById(R.id.tabCalls)
        tabMessages = findViewById(R.id.tabMessages)
        tabGroups = findViewById(R.id.tabGroups)
        tabSecurity = findViewById(R.id.tabSecurity)

        etSearch.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1A1E24"), 23)
        btnQuickAction.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 14)
        btnDialpadFab.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1D6BFF"), 18)
        llCallModePill.background = UiHelpers.makeRoundedDrawable(
            this,
            Color.parseColor("#1A1F29"),
            28,
            Color.parseColor("#2A3242")
        )
        btnAddNewContactInline.background = UiHelpers.makeRoundedDrawable(this, Color.parseColor("#1A2B44"), 16)

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshCurrentTab()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnQuickAction.setOnClickListener { showQuickActionMenu() }
        btnDialpadFab.setOnClickListener {
            DialpadSheet.show(this) { refreshCurrentTab() }
        }
        btnAddNewContactInline.setOnClickListener {
            DialpadSheet.showSaveContactDialog(this) { refreshCurrentTab() }
        }

        btnModeHistory.setOnClickListener {
            callSubMode = CallSubMode.HISTORY
            renderCallsTab()
        }
        btnModeContacts.setOnClickListener {
            callSubMode = CallSubMode.CONTACTS
            renderCallsTab()
        }
        btnModeFavorites.setOnClickListener {
            callSubMode = CallSubMode.FAVORITES
            renderCallsTab()
        }

        tabCalls.setOnClickListener { switchTab(ActiveTab.CALLS) }
        tabMessages.setOnClickListener { switchTab(ActiveTab.MESSAGES) }
        tabGroups.setOnClickListener { switchTab(ActiveTab.GROUPS) }
        tabSecurity.setOnClickListener { switchTab(ActiveTab.SECURITY) }

        requestRequiredPermissions()
        scheduleMonthlyGroupsWorker()
        ForceUpdater.checkForForceUpdate(this)

        if (SecurityVault.isSessionLocked(this)) {
            findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        }
    }

    override fun onResume() {
        super.onResume()
        SecurityVault.applyScreenProtection(this)
        ContextCompat.registerReceiver(
            this,
            newMessageReceiver,
            IntentFilter("com.smartcomm.app.NEW_MESSAGE"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        SecurityVault.enforceLockIfNeeded(this, findViewById(android.R.id.content)) {
            ContactAndCallStore.syncSystemSmsIfNeeded(this)
            if (!initialIntentHandled) {
                initialIntentHandled = true
                handleExternalSmsIntent(intent)
            }
            refreshCurrentTab()
            checkDeviceIntegrityOnStartup()
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(newMessageReceiver)
        } catch (_: Exception) {
        }
    }

    private fun checkDeviceIntegrityOnStartup() {
        if (integrityWarningShown) return
        val report = SecurityVault.runIntegrityCheck(this)
        if (!report.isClean && !isFinishing) {
            integrityWarningShown = true
            AlertDialog.Builder(this)
                .setTitle("Security Integrity Warning")
                .setMessage(
                    "SmartComm detected potential tampering or an elevated-risk environment:\n\n" +
                        report.issues.joinToString("\n") { "• $it" } +
                        "\n\nReview the Security tab for details."
                )
                .setPositiveButton("Open Security Tab") { _, _ -> switchTab(ActiveTab.SECURITY) }
                .setNegativeButton("Dismiss", null)
                .show()
        }
    }

    private fun promptGmailLinkOnFirstLaunchIfNeeded() {
        if (ContactAndCallStore.hasPromptedGmailSetup(this)) return
        if (ContactAndCallStore.getLinkedGmail(this).isNotBlank()) return
        if (isFinishing) return

        ContactAndCallStore.markGmailPrompted(this)
        AlertDialog.Builder(this)
            .setTitle("Link Your Gmail Account")
            .setMessage(
                "Choose your Gmail account so SmartComm can show your online synced Google Contacts and automatically save every new contact to that email."
            )
            .setPositiveButton("Select Gmail") { _, _ -> launchGmailAccountPicker() }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun launchGmailAccountPicker() {
        try {
            val intent = AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                "Choose your Gmail account for SmartComm contacts",
                null,
                null,
                null
            )
            gmailAccountLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No Google Account picker found on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun handleExternalSmsIntent(inIntent: Intent?) {
        val action = inIntent?.action ?: return
        if (action == Intent.ACTION_SENDTO || action == Intent.ACTION_SEND) {
            val target = inIntent.data?.schemeSpecificPart?.trim().orEmpty()
            if (target.isNotBlank()) {
                openChat(target, ContactAndCallStore.resolveContactName(this, target))
            }
        }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun switchTab(tab: ActiveTab) {
        activeTab = tab
        val activeColor = Color.parseColor("#1D6BFF")
        val inactiveColor = Color.parseColor("#8A94A6")

        tabCalls.setTextColor(if (tab == ActiveTab.CALLS) activeColor else inactiveColor)
        tabMessages.setTextColor(if (tab == ActiveTab.MESSAGES) activeColor else inactiveColor)
        tabGroups.setTextColor(if (tab == ActiveTab.GROUPS) activeColor else inactiveColor)
        tabSecurity.setTextColor(if (tab == ActiveTab.SECURITY) activeColor else inactiveColor)

        llFloatingBottomBar.visibility =
            if (tab == ActiveTab.CALLS || tab == ActiveTab.MESSAGES) View.VISIBLE else View.GONE
        llCallModePill.visibility = if (tab == ActiveTab.CALLS) View.VISIBLE else View.GONE

        if (tab != ActiveTab.CALLS) {
            hsvFilters.visibility = View.GONE
            hsvFrequent.visibility = View.GONE
            llContactsDirectoryContainer.visibility = View.GONE
            svMainContent.visibility = View.VISIBLE
        }

        refreshCurrentTab()
    }

    private fun refreshCurrentTab() {
        when (activeTab) {
            ActiveTab.CALLS -> renderCallsTab()
            ActiveTab.MESSAGES -> renderMessagesTab()
            ActiveTab.GROUPS -> renderGroupsTab()
            ActiveTab.SECURITY -> renderSecurityTab()
        }
    }

    private fun updateCallModePillHighlight() {
        fun styleBtn(btn: ImageView, active: Boolean) {
            btn.background = if (active) {
                UiHelpers.makeRoundedDrawable(this, Color.parseColor("#2B3548"), 21)
            } else {
                null
            }
            btn.setColorFilter(if (active) Color.WHITE else Color.parseColor("#8A94A6"))
        }
        styleBtn(btnModeHistory, callSubMode == CallSubMode.HISTORY)
        styleBtn(btnModeContacts, callSubMode == CallSubMode.CONTACTS)
        styleBtn(btnModeFavorites, callSubMode == CallSubMode.FAVORITES)
    }

    private fun renderCallsTab() {
        updateCallModePillHighlight()

        if (callSubMode == CallSubMode.CONTACTS || callSubMode == CallSubMode.FAVORITES) {
            hsvFilters.visibility = View.GONE
            hsvFrequent.visibility = View.GONE
            svMainContent.visibility = View.GONE
            llContactsDirectoryContainer.visibility = View.VISIBLE
            renderFullContactsDirectory(favoritesOnly = (callSubMode == CallSubMode.FAVORITES))
            return
        }

        llContactsDirectoryContainer.visibility = View.GONE
        svMainContent.visibility = View.VISIBLE
        hsvFilters.visibility = View.VISIBLE

        renderCallFilters()
        renderFrequentContacts()
        llMainList.removeAllViews()

        val allLogs = ContactAndCallStore.getCallLogs(this, callFilter)
        val filtered = if (searchQuery.isBlank()) {
            allLogs
        } else {
            allLogs.filter {
                it.name.contains(searchQuery, ignoreCase = true) ||
                    it.number.contains(searchQuery, ignoreCase = true)
            }
        }

        if (searchQuery.isNotBlank()) {
            val matchedContacts = ContactAndCallStore.getAllContacts(this, searchQuery).take(8)
            if (matchedContacts.isNotEmpty()) {
                val tvHeader = TextView(this).apply {
                    text = "Matching Contacts"
                    setTextColor(Color.parseColor("#4FC3F7"))
                    textSize = 13f
                    setPadding(0, UiHelpers.dp(this@MainActivity, 6), 0, UiHelpers.dp(this@MainActivity, 8))
                }
                llMainList.addView(tvHeader)
                for (entry in matchedContacts) {
                    llMainList.addView(createContactRowView(entry))
                }
            }
        }

        if (filtered.isEmpty()) {
            if (searchQuery.isBlank()) {
                addEmptyMessage(
                    "No call history shown yet.\nTap the Contacts icon below to browse your full contact list."
                )
            }
            return
        }

        var currentHeader = ""
        for (rec in filtered) {
            val header = UiHelpers.dayGroupHeader(rec.date)
            if (header != currentHeader) {
                currentHeader = header
                val tvHeader = TextView(this).apply {
                    text = header
                    setTextColor(Color.parseColor("#8A94A6"))
                    textSize = 13f
                    setPadding(0, UiHelpers.dp(this@MainActivity, 12), 0, UiHelpers.dp(this@MainActivity, 8))
                }
                llMainList.addView(tvHeader)
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val vPad = UiHelpers.dp(this@MainActivity, 10)
                setPadding(0, vPad, 0, vPad)
                setOnClickListener { openCallerProfile(rec.number, rec.name) }
            }

            val avatar = TextView(this).apply {
                text = UiHelpers.initialFor(rec.name)
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(rec.name))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(this@MainActivity, 46),
                    UiHelpers.dp(this@MainActivity, 46)
                )
            }

            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(this@MainActivity, 12)
                    marginEnd = UiHelpers.dp(this@MainActivity, 8)
                }
            }

            val tvName = TextView(this).apply {
                text = rec.name
                setTextColor(Color.WHITE)
                textSize = 15f
                isSingleLine = true
            }

            val (arrow, arrowColor) = when (rec.type) {
                CallLog.Calls.OUTGOING_TYPE -> Pair("↗", Color.parseColor("#4FC3F7"))
                CallLog.Calls.INCOMING_TYPE -> Pair("↙", Color.parseColor("#4CAF50"))
                CallLog.Calls.MISSED_TYPE -> Pair("↙", Color.parseColor("#EF5350"))
                else -> Pair("•", Color.parseColor("#FFA726"))
            }
            val durText = if (rec.type == CallLog.Calls.MISSED_TYPE) {
                "Missed"
            } else {
                UiHelpers.formatDuration(rec.durationSec)
            }
            val timeText = UiHelpers.formatTimeShort(rec.date)
            val tvSub = TextView(this).apply {
                text = if (durText.isNotBlank()) "$arrow  $timeText  •  $durText" else "$arrow  $timeText"
                setTextColor(arrowColor)
                textSize = 12f
            }

            info.addView(tvName)
            info.addView(tvSub)

            val btnCallRow = TextView(this).apply {
                text = "Call"
                setTextColor(Color.WHITE)
                textSize = 12f
                gravity = Gravity.CENTER
                background = UiHelpers.makeRoundedDrawable(
                    this@MainActivity,
                    Color.parseColor("#1A2230"),
                    16,
                    Color.parseColor("#2A3548")
                )
                setPadding(
                    UiHelpers.dp(this@MainActivity, 12),
                    UiHelpers.dp(this@MainActivity, 7),
                    UiHelpers.dp(this@MainActivity, 12),
                    UiHelpers.dp(this@MainActivity, 7)
                )
                setOnClickListener { UiHelpers.placeCall(this@MainActivity, rec.number) }
            }

            row.addView(avatar)
            row.addView(info)
            row.addView(btnCallRow)
            llMainList.addView(row)
        }
    }

    private fun renderFullContactsDirectory(favoritesOnly: Boolean) {
        val contacts = ContactAndCallStore.getAllContacts(this, searchQuery, starredOnly = favoritesOnly)
        val gmail = ContactAndCallStore.getLinkedGmail(this)

        tvContactsCountHeader.text = when {
            favoritesOnly -> "Favorite Contacts (${contacts.size})"
            gmail.isNotBlank() -> "All Contacts (${contacts.size}) • $gmail"
            else -> "All Contacts (${contacts.size})"
        }

        val rows = mutableListOf<DirectoryRow>()
        var lastLetter = ""
        for (entry in contacts) {
            val firstChar = entry.name.trim().firstOrNull()?.uppercaseChar()
            val letter = if (firstChar != null && firstChar.isLetter()) firstChar.toString() else "#"
            if (letter != lastLetter) {
                lastLetter = letter
                rows.add(DirectoryRow.LetterHeader(letter))
            }
            rows.add(DirectoryRow.ContactItem(entry))
        }

        if (rows.isEmpty()) {
            lvContactsDirectory.adapter = object : BaseAdapter() {
                override fun getCount(): Int = 1
                override fun getItem(position: Int): Any = ""
                override fun getItemId(position: Int): Long = 0L
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return TextView(this@MainActivity).apply {
                        text = if (favoritesOnly) {
                            "No starred favorite contacts yet.\nStar a contact in Google Contacts or tap the middle Contacts icon to view all contacts."
                        } else {
                            "No contacts found.\nTap '+ New Contact' above to save one directly to your Gmail."
                        }
                        setTextColor(Color.parseColor("#8A94A6"))
                        textSize = 14f
                        gravity = Gravity.CENTER
                        setPadding(
                            UiHelpers.dp(this@MainActivity, 20),
                            UiHelpers.dp(this@MainActivity, 44),
                            UiHelpers.dp(this@MainActivity, 20),
                            0
                        )
                    }
                }
            }
            return
        }

        lvContactsDirectory.adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): DirectoryRow = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int =
                if (rows[position] is DirectoryRow.LetterHeader) 0 else 1

            override fun isEnabled(position: Int): Boolean = rows[position] is DirectoryRow.ContactItem

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return when (val item = rows[position]) {
                    is DirectoryRow.LetterHeader -> {
                        TextView(this@MainActivity).apply {
                            text = item.letter
                            setTextColor(Color.parseColor("#4FC3F7"))
                            textSize = 13f
                            setPadding(
                                UiHelpers.dp(this@MainActivity, 4),
                                UiHelpers.dp(this@MainActivity, 12),
                                0,
                                UiHelpers.dp(this@MainActivity, 4)
                            )
                        }
                    }
                    is DirectoryRow.ContactItem -> createContactRowView(item.entry)
                }
            }
        }
    }

    private fun createContactRowView(entry: ContactEntry): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val vPad = UiHelpers.dp(this@MainActivity, 10)
            setPadding(0, vPad, 0, vPad)
            setOnClickListener { openCallerProfile(entry.number, entry.name) }
        }

        val avatar = TextView(this).apply {
            text = UiHelpers.initialFor(entry.name)
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(entry.name))
            layoutParams = LinearLayout.LayoutParams(
                UiHelpers.dp(this@MainActivity, 44),
                UiHelpers.dp(this@MainActivity, 44)
            )
        }

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiHelpers.dp(this@MainActivity, 12)
                marginEnd = UiHelpers.dp(this@MainActivity, 8)
            }
        }

        val tvName = TextView(this).apply {
            text = if (entry.isStarred) "${entry.name} ★" else entry.name
            setTextColor(Color.WHITE)
            textSize = 15f
            isSingleLine = true
        }
        val tvSub = TextView(this).apply {
            text = entry.number
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 12f
            isSingleLine = true
        }
        info.addView(tvName)
        info.addView(tvSub)

        val btnMsg = TextView(this).apply {
            text = "Msg"
            setTextColor(Color.parseColor("#90CAF9"))
            textSize = 12f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(
                this@MainActivity,
                Color.parseColor("#142236"),
                16,
                Color.parseColor("#243A59")
            )
            setPadding(
                UiHelpers.dp(this@MainActivity, 11),
                UiHelpers.dp(this@MainActivity, 7),
                UiHelpers.dp(this@MainActivity, 11),
                UiHelpers.dp(this@MainActivity, 7)
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = UiHelpers.dp(this@MainActivity, 6)
            }
            setOnClickListener { openChat(entry.number, entry.name) }
        }

        val btnCall = TextView(this).apply {
            text = "Call"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(
                this@MainActivity,
                Color.parseColor("#1A2230"),
                16,
                Color.parseColor("#2A3548")
            )
            setPadding(
                UiHelpers.dp(this@MainActivity, 12),
                UiHelpers.dp(this@MainActivity, 7),
                UiHelpers.dp(this@MainActivity, 12),
                UiHelpers.dp(this@MainActivity, 7)
            )
            setOnClickListener { UiHelpers.placeCall(this@MainActivity, entry.number) }
        }

        row.addView(avatar)
        row.addView(info)
        row.addView(btnMsg)
        row.addView(btnCall)
        return row
    }

    private fun renderCallFilters() {
        llFilterBar.removeAllViews()
        val pills = listOf(
            Pair("All", null),
            Pair("Missed", CallLog.Calls.MISSED_TYPE),
            Pair("Incoming", CallLog.Calls.INCOMING_TYPE),
            Pair("Outgoing", CallLog.Calls.OUTGOING_TYPE)
        )
        for ((label, filterVal) in pills) {
            val selected = (callFilter == filterVal)
            val pill = TextView(this).apply {
                text = label
                textSize = 13f
                setTextColor(if (selected) Color.WHITE else Color.parseColor("#C5CEDB"))
                background = UiHelpers.makeRoundedDrawable(
                    this@MainActivity,
                    if (selected) Color.parseColor("#1D6BFF") else Color.parseColor("#1C212A"),
                    20
                )
                setPadding(
                    UiHelpers.dp(this@MainActivity, 16),
                    UiHelpers.dp(this@MainActivity, 8),
                    UiHelpers.dp(this@MainActivity, 16),
                    UiHelpers.dp(this@MainActivity, 8)
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = UiHelpers.dp(this@MainActivity, 8)
                }
                setOnClickListener {
                    callFilter = filterVal
                    renderCallsTab()
                }
            }
            llFilterBar.addView(pill)
        }
    }

    private fun renderFrequentContacts() {
        llFrequentContacts.removeAllViews()
        val freq = ContactAndCallStore.getFrequentContacts(this, 8)
        if (freq.isEmpty()) {
            hsvFrequent.visibility = View.GONE
            return
        }
        hsvFrequent.visibility = View.VISIBLE
        for ((name, number) in freq) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(this@MainActivity, 76),
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = UiHelpers.dp(this@MainActivity, 6)
                }
                setOnClickListener { openCallerProfile(number, name) }
            }

            val circle = TextView(this).apply {
                text = UiHelpers.initialFor(name)
                setTextColor(Color.WHITE)
                textSize = 24f
                gravity = Gravity.CENTER
                background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(name))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(this@MainActivity, 60),
                    UiHelpers.dp(this@MainActivity, 60)
                )
            }

            val tvName = TextView(this).apply {
                text = name.split(" ").firstOrNull() ?: name
                setTextColor(Color.WHITE)
                textSize = 12f
                isSingleLine = true
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@MainActivity, 6)
                }
            }

            val tvLabel = TextView(this).apply {
                text = "Mobile"
                setTextColor(Color.parseColor("#8A94A6"))
                textSize = 10f
                gravity = Gravity.CENTER
            }

            item.addView(circle)
            item.addView(tvName)
            item.addView(tvLabel)
            llFrequentContacts.addView(item)
        }
    }

    private fun renderMessagesTab() {
        llMainList.removeAllViews()
        ContactAndCallStore.syncSystemSmsIfNeeded(this)
        val allThreads = MessageStore.getThreads(this)
        val filtered = if (searchQuery.isBlank()) {
            allThreads
        } else {
            allThreads.filter {
                val preview = SmsCrypto.resolveForDisplay(this, it.displayNumber, it.lastMessage.body).displayText
                it.displayName.contains(searchQuery, ignoreCase = true) ||
                    it.displayNumber.contains(searchQuery, ignoreCase = true) ||
                    preview.contains(searchQuery, ignoreCase = true)
            }
        }

        if (filtered.isEmpty()) {
            addEmptyMessage("No conversations yet.\nTap the blue dialpad icon or + button to start a SmartComm chat.\n(Hold any conversation to Delete, Mute, or set Vibrate Only)")
            return
        }

        val tip = TextView(this).apply {
            text = "Hold any conversation to Delete, Mute, or Vibrate Only"
            setTextColor(Color.parseColor("#6E7A8A"))
            textSize = 11f
            setPadding(UiHelpers.dp(this@MainActivity, 4), 0, 0, UiHelpers.dp(this@MainActivity, 8))
        }
        llMainList.addView(tip)

        for (thread in filtered) {
            val alertMode = MessageNotifications.getAlertMode(this, thread.displayNumber)
            val badge = MessageNotifications.alertBadge(alertMode)
            val e2eeOn = SmsCrypto.isE2eeEnabled(this, thread.displayNumber)
            val lockPrefix = if (e2eeOn) "🔒 " else ""
            val previewResolved = SmsCrypto.resolveForDisplay(this, thread.displayNumber, thread.lastMessage.body)
            val previewText = if (previewResolved.isEncrypted && previewResolved.decryptedOk) {
                "🔒 ${previewResolved.displayText}"
            } else {
                previewResolved.displayText
            }

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor("#11151C"), 14)
                val pad = UiHelpers.dp(this@MainActivity, 12)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, 0, UiHelpers.dp(this@MainActivity, 10))
                }
                setOnClickListener { openChat(thread.displayNumber, thread.displayName) }
                setOnLongClickListener {
                    showConversationOptionsDialog(thread)
                    true
                }
            }

            val avatar = TextView(this).apply {
                text = UiHelpers.initialFor(thread.displayName)
                setTextColor(Color.WHITE)
                textSize = 18f
                gravity = Gravity.CENTER
                background = UiHelpers.makeCircleDrawable(UiHelpers.avatarColorFor(thread.displayName))
                layoutParams = LinearLayout.LayoutParams(
                    UiHelpers.dp(this@MainActivity, 46),
                    UiHelpers.dp(this@MainActivity, 46)
                )
                setOnClickListener { openCallerProfile(thread.displayNumber, thread.displayName) }
            }

            val mid = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(this@MainActivity, 12)
                }
            }

            val topLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val tvName = TextView(this).apply {
                text = "$lockPrefix${thread.displayName}$badge"
                setTextColor(Color.WHITE)
                textSize = 15f
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvTime = TextView(this).apply {
                text = UiHelpers.formatTimeShort(thread.lastMessage.timestamp)
                setTextColor(Color.parseColor("#8A94A6"))
                textSize = 11f
            }
            topLine.addView(tvName)
            topLine.addView(tvTime)

            val bottomLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = UiHelpers.dp(this@MainActivity, 4)
                }
            }

            if (!thread.lastMessage.isIncoming) {
                val ivTick = ImageView(this).apply {
                    setImageResource(UiHelpers.statusDrawableRes(thread.lastMessage.status))
                    layoutParams = LinearLayout.LayoutParams(
                        UiHelpers.dp(this@MainActivity, 17),
                        UiHelpers.dp(this@MainActivity, 14)
                    ).apply {
                        marginEnd = UiHelpers.dp(this@MainActivity, 5)
                    }
                }
                bottomLine.addView(ivTick)
            }

            val tvPreview = TextView(this).apply {
                text = previewText.replace("\n", " ")
                setTextColor(if (previewResolved.isEncrypted) Color.parseColor("#A5D6A7") else Color.parseColor("#9AA4B2"))
                textSize = 13f
                isSingleLine = true
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            bottomLine.addView(tvPreview)

            mid.addView(topLine)
            mid.addView(bottomLine)
            row.addView(avatar)
            row.addView(mid)
            llMainList.addView(row)
        }
    }

    private fun showConversationOptionsDialog(thread: ContactThread) {
        val currentMode = MessageNotifications.getAlertMode(this, thread.displayNumber)
        val options = arrayOf(
            "Delete Conversation",
            if (currentMode == MessageNotifications.ALERT_MUTE) "Mute Conversation ✓" else "Mute Conversation",
            if (currentMode == MessageNotifications.ALERT_VIBRATE) "Vibrate Only ✓" else "Vibrate Only",
            if (currentMode == MessageNotifications.ALERT_NORMAL) "Normal Alerts (Sound + Pop-up) ✓" else "Normal Alerts (Sound + Pop-up)"
        )

        AlertDialog.Builder(this)
            .setTitle(thread.displayName)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Delete Conversation?")
                            .setMessage("Permanently delete all messages with ${thread.displayName}?")
                            .setPositiveButton("Delete") { _, _ ->
                                MessageStore.deleteConversation(this, thread.displayNumber)
                                Toast.makeText(this, "Conversation deleted", Toast.LENGTH_SHORT).show()
                                renderMessagesTab()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    1 -> {
                        MessageNotifications.setAlertMode(this, thread.displayNumber, MessageNotifications.ALERT_MUTE)
                        Toast.makeText(this, "${thread.displayName} muted", Toast.LENGTH_SHORT).show()
                        renderMessagesTab()
                    }
                    2 -> {
                        MessageNotifications.setAlertMode(this, thread.displayNumber, MessageNotifications.ALERT_VIBRATE)
                        Toast.makeText(this, "${thread.displayName} set to Vibrate Only", Toast.LENGTH_SHORT).show()
                        renderMessagesTab()
                    }
                    3 -> {
                        MessageNotifications.setAlertMode(this, thread.displayNumber, MessageNotifications.ALERT_NORMAL)
                        Toast.makeText(this, "${thread.displayName} alerts restored to Normal", Toast.LENGTH_SHORT).show()
                        renderMessagesTab()
                    }
                }
            }
            .show()
    }

    private fun renderGroupsTab() {
        llMainList.removeAllViews()

        val btnNewGroup = createDarkButton("+ Create Monthly SMS Group", "#1D6BFF") {
            showCreateGroupDialog()
        }
        llMainList.addView(btnNewGroup)

        val groups = MessageStore.getGroups(this)
        if (groups.isEmpty()) {
            addEmptyMessage("No monthly scheduled groups yet.\nTap the button above to create a group and tick contacts directly from your contact list.")
            return
        }

        groups.forEachIndexed { idx, group ->
            if (searchQuery.isNotBlank() &&
                !group.name.contains(searchQuery, ignoreCase = true) &&
                !group.messageTemplate.contains(searchQuery, ignoreCase = true)
            ) {
                return@forEachIndexed
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor("#141922"), 16)
                val pad = UiHelpers.dp(this@MainActivity, 16)
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, UiHelpers.dp(this@MainActivity, 10), 0, 0)
                }
                setOnClickListener { showGroupActionsDialog(groups, idx) }
            }

            val tvTitle = TextView(this).apply {
                text = "${group.name}  (${group.recipients.size} contacts)"
                setTextColor(Color.WHITE)
                textSize = 16f
            }
            val memberPreview = group.recipients.take(4)
                .joinToString(", ") { ContactAndCallStore.resolveContactName(this, it) }
            val extra = if (group.recipients.size > 4) " +${group.recipients.size - 4} more" else ""
            val tvMembers = TextView(this).apply {
                text = "$memberPreview$extra"
                setTextColor(Color.parseColor("#4FC3F7"))
                textSize = 12f
                setPadding(0, UiHelpers.dp(this@MainActivity, 4), 0, 0)
            }
            val tvBody = TextView(this).apply {
                text = group.messageTemplate
                setTextColor(Color.parseColor("#9AA4B2"))
                textSize = 13f
                setPadding(0, UiHelpers.dp(this@MainActivity, 6), 0, UiHelpers.dp(this@MainActivity, 6))
            }
            val tvHint = TextView(this).apply {
                text = "Auto-sends monthly  •  Tap to Send Now, Add/Remove Contacts, Edit, or Delete"
                setTextColor(Color.parseColor("#8A94A6"))
                textSize = 11f
            }

            card.addView(tvTitle)
            card.addView(tvMembers)
            card.addView(tvBody)
            card.addView(tvHint)
            llMainList.addView(card)
        }
    }

    private fun showCreateGroupDialog() {
        val selectedNumbers = mutableListOf<String>()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = UiHelpers.dp(this@MainActivity, 18)
            setPadding(pad, pad, pad, UiHelpers.dp(this@MainActivity, 8))
        }

        val etName = EditText(this).apply {
            hint = "Group Name (e.g. Monthly Clients)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A94A6"))
            background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor("#1A1F29"), 12)
            val p = UiHelpers.dp(this@MainActivity, 12)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(this@MainActivity, 12)
            }
        }

        val btnPickContacts = TextView(this).apply {
            text = "+ Add Contacts from List (0 selected)"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(
                this@MainActivity,
                Color.parseColor("#142942"),
                12,
                Color.parseColor("#1D6BFF")
            )
            val p = UiHelpers.dp(this@MainActivity, 12)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(this@MainActivity, 6)
            }
        }

        val tvSelectedSummary = TextView(this).apply {
            text = "Tap above to open your full contact list, search, and tick contacts one by one."
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(this@MainActivity, 12)
            }
        }

        val etTemplate = EditText(this).apply {
            hint = "Monthly message text"
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8A94A6"))
            background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor("#1A1F29"), 12)
            val p = UiHelpers.dp(this@MainActivity, 12)
            setPadding(p, p, p, p)
        }

        btnPickContacts.setOnClickListener {
            ContactPickerSheet.showMultiSelect(
                activity = this,
                title = "Add Contacts to Group",
                preselectedNumbers = selectedNumbers
            ) { picked ->
                selectedNumbers.clear()
                selectedNumbers.addAll(picked)
                btnPickContacts.text = "Edit Selected Contacts (${selectedNumbers.size} selected)"
                val names = selectedNumbers.take(5).joinToString(", ") {
                    ContactAndCallStore.resolveContactName(this, it)
                }
                val more = if (selectedNumbers.size > 5) " +${selectedNumbers.size - 5} more" else ""
                tvSelectedSummary.text = "Selected: $names$more"
                tvSelectedSummary.setTextColor(Color.parseColor("#4FC3F7"))
            }
        }

        layout.addView(etName)
        layout.addView(btnPickContacts)
        layout.addView(tvSelectedSummary)
        layout.addView(etTemplate)

        AlertDialog.Builder(this)
            .setTitle("New Monthly SMS Group")
            .setView(layout)
            .setPositiveButton("Save Group") { _, _ ->
                val name = etName.text.toString().trim()
                val template = etTemplate.text.toString().trim()
                if (name.isBlank() || selectedNumbers.isEmpty() || template.isBlank()) {
                    Toast.makeText(
                        this,
                        "Enter a group name, select at least 1 contact, and write the message",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val groups = MessageStore.getGroups(this)
                groups.add(
                    SmsGroup(
                        id = UUID.randomUUID().toString(),
                        name = name,
                        messageTemplate = template,
                        recipients = selectedNumbers.toMutableList(),
                        monthlyEnabled = true
                    )
                )
                MessageStore.saveGroups(this, groups)
                scheduleMonthlyGroupsWorker()
                Toast.makeText(this, "Group '$name' saved (${selectedNumbers.size} contacts)", Toast.LENGTH_SHORT).show()
                if (activeTab == ActiveTab.GROUPS) renderGroupsTab()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showGroupActionsDialog(groups: MutableList<SmsGroup>, index: Int) {
        val group = groups[index]
        val actions = arrayOf(
            "Send Group Message Now",
            "Add / Remove Contacts (Checklist)",
            "Edit Message Text",
            "Delete Group"
        )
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
                        ContactPickerSheet.showMultiSelect(
                            activity = this,
                            title = "Contacts in ${group.name}",
                            preselectedNumbers = group.recipients
                        ) { picked ->
                            group.recipients.clear()
                            group.recipients.addAll(picked)
                            MessageStore.saveGroups(this, groups)
                            Toast.makeText(this, "Updated ${group.name} (${picked.size} contacts)", Toast.LENGTH_SHORT).show()
                            renderGroupsTab()
                        }
                    }
                    2 -> {
                        val etMsg = EditText(this).apply { setText(group.messageTemplate) }
                        AlertDialog.Builder(this)
                            .setTitle("Edit Monthly Message")
                            .setView(etMsg)
                            .setPositiveButton("Update") { _, _ ->
                                groups[index] = group.copy(messageTemplate = etMsg.text.toString().trim())
                                MessageStore.saveGroups(this, groups)
                                renderGroupsTab()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    3 -> {
                        groups.removeAt(index)
                        MessageStore.saveGroups(this, groups)
                        renderGroupsTab()
                        Toast.makeText(this, "Group deleted", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .show()
    }

    private fun renderSecurityTab() {
        llMainList.removeAllViews()

        val linkedGmail = ContactAndCallStore.getLinkedGmail(this)
        val apiConfigured = MessageStore.getCallerApiUrl(this).startsWith("https://")
        val integrity = SecurityVault.runIntegrityCheck(this)

        val shieldCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiHelpers.makeRoundedDrawable(
                this@MainActivity,
                if (integrity.isClean) Color.parseColor("#0F294A") else Color.parseColor("#3B1218"),
                16,
                if (integrity.isClean) Color.parseColor("#D4AF37") else Color.parseColor("#EF5350")
            )
            val pad = UiHelpers.dp(this@MainActivity, 16)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, UiHelpers.dp(this@MainActivity, 14))
            }
        }

        val tvShieldTitle = TextView(this).apply {
            text = "SmartComm Shield v${ForceUpdater.CURRENT_VERSION}  •  IGL"
            setTextColor(if (integrity.isClean) Color.parseColor("#D4AF37") else Color.parseColor("#FF8A80"))
            textSize = 17f
        }

        val integrityLine = if (integrity.isClean) {
            "• Root, Debugger, Hook & Tamper Scan: CLEAN ✓"
        } else {
            "• INTEGRITY ALERTS:\n" + integrity.issues.joinToString("\n") { "   ⚠ $it" }
        }

        val tvShieldDetails = TextView(this).apply {
            text = "$integrityLine\n" +
                "• Release Cert Pin: ${integrity.certFingerprintShort}\n" +
                "• Hardened R8 Anti-Reverse-Engineering: ACTIVE\n" +
                "• Fail-Closed Strong Biometric & AES-256 Vault: ACTIVE\n" +
                "• Mandatory SHA-256 + Semantic-Version OTA Gate: ACTIVE\n" +
                "• SC2 E2EE SMS (600k PBKDF2 + Anti-Replay): READY\n" +
                "• Caller ID API: ${if (apiConfigured) "CONFIGURED" else "NOT SET"}\n" +
                "• Contact Sync Gmail: ${if (linkedGmail.isNotBlank()) linkedGmail else "NOT LINKED"}"
            setTextColor(Color.parseColor("#E3F2FD"))
            textSize = 12f
            setPadding(0, UiHelpers.dp(this@MainActivity, 8), 0, 0)
        }
        shieldCard.addView(tvShieldTitle)
        shieldCard.addView(tvShieldDetails)
        llMainList.addView(shieldCard)

        llMainList.addView(
            createDarkButton("Run Root & Anti-Tamper Integrity Scan", "#142942") {
                val fresh = SecurityVault.runIntegrityCheck(this)
                val msg = if (fresh.isClean) {
                    "All checks passed.\n\nNo root binaries, debuggers, Frida/Xposed hooks, or certificate tampering detected.\nCert Pin: ${fresh.certFingerprintShort}"
                } else {
                    "Detected risks:\n\n" + fresh.issues.joinToString("\n") { "• $it" }
                }
                AlertDialog.Builder(this)
                    .setTitle(if (fresh.isClean) "Integrity Check: CLEAN ✓" else "Integrity Check: ALERT")
                    .setMessage(msg)
                    .setPositiveButton("OK", null)
                    .show()
                renderSecurityTab()
            }
        )

        val lockEnabled = SecurityVault.isAppLockEnabled(this)
        llMainList.addView(
            createDarkButton(
                "Strong Biometric / PIN Lock (Auto-Relock 10s): ${if (lockEnabled) "ON" else "OFF"}",
                if (lockEnabled) "#1B5E20" else "#1E2530"
            ) {
                if (!lockEnabled && !SecurityVault.canUseStrongAuth(this)) {
                    Toast.makeText(
                        this,
                        "Set a phone PIN, pattern, password, or strong fingerprint in Android Settings first",
                        Toast.LENGTH_LONG
                    ).show()
                    return@createDarkButton
                }
                SecurityVault.setAppLockEnabled(this, !lockEnabled)
                Toast.makeText(this, "Strong App Lock ${if (!lockEnabled) "enabled" else "disabled"}", Toast.LENGTH_SHORT).show()
                renderSecurityTab()
            }
        )

        if (lockEnabled) {
            llMainList.addView(
                createDarkButton("Lock SmartComm Now", "#5C1D24") {
                    SecurityVault.lockNow()
                    SecurityVault.enforceLockIfNeeded(this, findViewById(android.R.id.content)) {
                        renderSecurityTab()
                    }
                }
            )
        }

        val screenProtected = SecurityVault.isAntiScreenshotEnabled(this)
        llMainList.addView(
            createDarkButton(
                "Anti-Screenshot & Spy Block: ${if (screenProtected) "ON" else "OFF"}",
                if (screenProtected) "#1B5E20" else "#1E2530"
            ) {
                SecurityVault.setAntiScreenshotEnabled(this, !screenProtected)
                SecurityVault.applyScreenProtection(this)
                Toast.makeText(this, "Screenshot block ${if (!screenProtected) "enabled" else "disabled"}", Toast.LENGTH_SHORT).show()
                renderSecurityTab()
            }
        )

        llMainList.addView(
            createDarkButton(
                if (linkedGmail.isNotBlank()) "Gmail Sync: $linkedGmail (Tap to Change)"
                else "Sign In / Link Gmail for Online Contacts",
                if (linkedGmail.isNotBlank()) "#0F9D58" else "#1D6BFF"
            ) {
                launchGmailAccountPicker()
            }
        )

        llMainList.addView(
            createDarkButton("Notification Pop-ups & Floating Edge Bubbles", "#1E2530") {
                openNotificationSettings()
            }
        )

        if (SimManager.hasMultipleSims(this)) {
            val currentSmsSim = SimManager.getSelectedSmsSim(this)
            llMainList.addView(
                createDarkButton(
                    "Default SMS Line: ${currentSmsSim?.fullLabel ?: "SIM 1"}",
                    "#1E2530"
                ) {
                    SimManager.showSmsSimPickerDialog(this) { renderSecurityTab() }
                }
            )
        }

        llMainList.addView(createDarkButton("Set as Default SMS App", "#1D6BFF") { requestDefaultSmsRole() })
        llMainList.addView(createDarkButton("Enable Caller ID Call Screening", "#1E2530") { requestCallScreeningRole() })
        llMainList.addView(createDarkButton("Configure Caller ID API URL & Key (Encrypted)", "#1E2530") { showCallerApiDialog() })
        llMainList.addView(createDarkButton("Check for Verified GitHub Update", "#1E2530") {
            ForceUpdater.checkForForceUpdate(this, showUpToDateToast = true)
        })

        val tvBrandFooter = TextView(this).apply {
            text = "IGL  •  Imperial Goodlife Limited"
            setTextColor(Color.parseColor("#D4AF37"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(this@MainActivity, 14), 0, UiHelpers.dp(this@MainActivity, 10))
        }
        llMainList.addView(tvBrandFooter)
    }

    private fun openNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
            startActivity(intent)
            Toast.makeText(this, "Enable Bubbles -> All conversations can bubble", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Open Android Settings > Apps > SmartComm > Notifications", Toast.LENGTH_LONG).show()
        }
    }

    private fun createDarkButton(label: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor(hexColor), 14)
            val pad = UiHelpers.dp(this@MainActivity, 14)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, UiHelpers.dp(this@MainActivity, 10))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun addEmptyMessage(msg: String) {
        val tv = TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor("#8A94A6"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(
                UiHelpers.dp(this@MainActivity, 20),
                UiHelpers.dp(this@MainActivity, 40),
                UiHelpers.dp(this@MainActivity, 20),
                0
            )
        }
        llMainList.addView(tv)
    }

    private fun openChat(number: String, name: String) {
        val i = Intent(this, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_NUMBER, number)
            putExtra(ChatActivity.EXTRA_NAME, name)
        }
        startActivity(i)
    }

    private fun openCallerProfile(number: String, name: String) {
        val i = Intent(this, CallerProfileActivity::class.java).apply {
            putExtra(CallerProfileActivity.EXTRA_NUMBER, number)
            putExtra(CallerProfileActivity.EXTRA_NAME, name)
        }
        startActivity(i)
    }

    private fun showQuickActionMenu() {
        val items = arrayOf(
            "Open Dialpad / New Message",
            "Save New Contact to Gmail",
            "Create Monthly SMS Group",
            "Check for Verified Update"
        )
        AlertDialog.Builder(this)
            .setTitle("SmartComm by IGL")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> DialpadSheet.show(this) { refreshCurrentTab() }
                    1 -> DialpadSheet.showSaveContactDialog(this) { refreshCurrentTab() }
                    2 -> showCreateGroupDialog()
                    3 -> ForceUpdater.checkForForceUpdate(this, showUpToDateToast = true)
                }
            }
            .show()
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

    private fun showCallerApiDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }
        val etUrl = EditText(this).apply {
            hint = "Paste your HTTPS Apps Script Web App URL"
            setText(MessageStore.getCallerApiUrl(this@MainActivity))
        }
        val etKey = EditText(this).apply {
            hint = "Secret API Key (stored with AES-256)"
            setText(MessageStore.getCallerApiKey(this@MainActivity))
        }
        layout.addView(etUrl)
        layout.addView(etKey)

        AlertDialog.Builder(this)
            .setTitle("Caller ID API Setup")
            .setView(layout)
            .setPositiveButton("Save Encrypted") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isNotBlank() && !url.startsWith("https://")) {
                    Toast.makeText(this, "Blocked: Only secure HTTPS URLs are permitted", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val saved = MessageStore.saveCallerApi(this, url, etKey.text.toString())
                if (saved) {
                    Toast.makeText(this, "Caller ID API saved securely", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Hardware encryption failed — API key not saved", Toast.LENGTH_LONG).show()
                }
                if (activeTab == ActiveTab.SECURITY) renderSecurityTab()
            }
            .setNegativeButton("Cancel", null)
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