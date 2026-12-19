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
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private enum class ActiveTab { CALLS, MESSAGES, GROUPS, SECURITY }
    private enum class CallSubMode { HISTORY, CONTACTS, FAVORITES }

    private sealed class DirectoryRow {
        data class LetterHeader(val letter: String) : DirectoryRow()
        data class ContactItem(val entry: ContactEntry) : DirectoryRow()
    }

    private enum class MsgFilter { ALL, UNREAD, SNOOZED }

    private data class ThreadUiModel(
        val thread: ContactThread,
        val alertBadge: String,
        val e2eeOn: Boolean,
        val previewText: String,
        val isEncrypted: Boolean,
        val isUnread: Boolean,
        val unreadCount: Int,
        val snoozeUntilMs: Long
    )

    private var activeTab = ActiveTab.CALLS
    private var callSubMode = CallSubMode.HISTORY
    private var callFilter: Int? = null
    private var msgFilter = MsgFilter.ALL
    private var searchQuery: String = ""
    private var initialIntentHandled = false
    private var dismissedParallelBanner = false

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val renderGeneration = AtomicLong(0L)
    private var pendingSearchRunnable: Runnable? = null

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
            if (TamperDefenseGuard.enforceOrShowLockScreen(this)) return@registerForActivityResult
            ContactAndCallStore.invalidateCallLogCache()
            ContactAndCallStore.invalidateContactsCache()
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
                DirectoryAndAnalyticsSync.scheduleBackgroundSync(this)
        GoogleDriveBackupManager.scheduleAutoBackupIfConfigured(this)
                Toast.makeText(this, "Linked Gmail: $accountName", Toast.LENGTH_LONG).show()
                refreshCurrentTab()
            }
        }
    }

    private val restoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            GoogleDriveBackupManager.restoreFromBackupUri(this, uri) {
                ContactAndCallStore.invalidateCallLogCache()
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
        if (TamperDefenseGuard.enforceOrShowLockScreen(this)) return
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
                pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                val r = Runnable { refreshCurrentTab() }
                pendingSearchRunnable = r
                mainHandler.postDelayed(r, 140L)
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
        TamperDefenseGuard.runSilentStartupCheck(this)
        DirectoryAndAnalyticsSync.scheduleBackgroundSync(this)
        GoogleDriveBackupManager.scheduleAutoBackupIfConfigured(this)

        if (SecurityVault.isSessionLocked(this)) {
            findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        }
    }

    override fun onDestroy() {
        pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!SecurityVault.isSessionLocked(this)) {
            handleExternalIntent(intent)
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
            if (TamperDefenseGuard.enforceOrShowLockScreen(this)) return@enforceLockIfNeeded
            ContactAndCallStore.invalidateCallLogCache()
            ContactAndCallStore.syncSystemSmsIfNeeded(this)
            if (!initialIntentHandled) {
                initialIntentHandled = true
                handleExternalIntent(intent)
            }
            refreshCurrentTab()
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(newMessageReceiver)
        } catch (_: Exception) {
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

    private fun handleExternalIntent(inIntent: Intent?) {
        val action = inIntent?.action ?: return
        when (action) {
            Intent.ACTION_SENDTO, Intent.ACTION_SEND -> {
                val target = inIntent.data?.schemeSpecificPart?.trim().orEmpty()
                if (target.isNotBlank()) {
                    openChat(target, ContactAndCallStore.resolveContactName(this, target))
                }
            }
            Intent.ACTION_DIAL, Intent.ACTION_VIEW -> {
                if (inIntent.data?.scheme == "tel" || action == Intent.ACTION_DIAL) {
                    val num = inIntent.data?.schemeSpecificPart?.trim().orEmpty()
                    switchTab(ActiveTab.CALLS)
                    DialpadSheet.show(this, num) { refreshCurrentTab() }
                }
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
            Manifest.permission.WRITE_CALL_LOG,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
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
        val gen = renderGeneration.incrementAndGet()
        val querySnap = searchQuery
        val filterSnap = callFilter

        bgExecutor.execute {
            val allLogsUnfiltered = ContactAndCallStore.getCallLogs(applicationContext, null)
            val freq = ContactAndCallStore.getFrequentContactsFromLogs(allLogsUnfiltered, 8)
            val typeFiltered = if (filterSnap == null) {
                allLogsUnfiltered
            } else {
                allLogsUnfiltered.filter { it.type == filterSnap }
            }
            val filtered = if (querySnap.isBlank()) {
                typeFiltered.take(80)
            } else {
                typeFiltered.filter {
                    it.name.contains(querySnap, ignoreCase = true) ||
                        it.number.contains(querySnap, ignoreCase = true)
                }.take(80)
            }
            val matchedContacts = if (querySnap.isNotBlank()) {
                ContactAndCallStore.getAllContacts(applicationContext, querySnap).take(8)
            } else {
                emptyList()
            }

            mainHandler.post {
                if (isFinishing || isDestroyed || renderGeneration.get() != gen || activeTab != ActiveTab.CALLS) {
                    return@post
                }
                renderFrequentContacts(freq)
                llMainList.removeAllViews()
                addParallelModeBannerIfNeeded()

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

                if (filtered.isEmpty()) {
                    if (querySnap.isBlank()) {
                        addEmptyMessage(
                            "No call history shown yet.\nTap the Contacts icon below to browse your full contact list."
                        )
                    }
                    return@post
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
        }
    }

    private fun renderFullContactsDirectory(favoritesOnly: Boolean) {
        val gen = renderGeneration.incrementAndGet()
        val querySnap = searchQuery

        bgExecutor.execute {
            val contacts = ContactAndCallStore.getAllContacts(
                applicationContext,
                querySnap,
                starredOnly = favoritesOnly
            )
            val gmail = ContactAndCallStore.getLinkedGmail(applicationContext)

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

            mainHandler.post {
                if (isFinishing || isDestroyed || renderGeneration.get() != gen || activeTab != ActiveTab.CALLS) {
                    return@post
                }

                tvContactsCountHeader.text = when {
                    favoritesOnly -> "Favorite Contacts (${contacts.size})"
                    gmail.isNotBlank() -> "All Contacts (${contacts.size}) • $gmail"
                    else -> "All Contacts (${contacts.size})"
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
                    return@post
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
                                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                                    setTextColor(Color.parseColor("#4FC3F7"))
                                    textSize = 13f
                                    setPadding(
                                        UiHelpers.dp(this@MainActivity, 4),
                                        UiHelpers.dp(this@MainActivity, 12),
                                        0,
                                        UiHelpers.dp(this@MainActivity, 4)
                                    )
                                }
                                tv.text = item.letter
                                tv
                            }
                            is DirectoryRow.ContactItem -> createContactRowView(item.entry)
                        }
                    }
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

    private fun renderFrequentContacts(freq: List<Pair<String, String>>) {
        llFrequentContacts.removeAllViews()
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

    private fun formatThreadPreview(rawDisplayText: String): String {
        val media = MediaRelayHelper.parsePayload(rawDisplayText) ?: return rawDisplayText
        val tag = when (media.type) {
            "photo" -> "🖼 Photo"
            "video" -> "🎬 Video"
            "audio" -> "🎵 Audio"
            else -> "📄 ${media.fileName}"
        }
        return if (media.caption.isBlank()) tag else "$tag • ${media.caption}"
    }

    private fun formatSnoozeLabel(untilMs: Long): String {
        val calNow = Calendar.getInstance()
        val calTarget = Calendar.getInstance().apply { timeInMillis = untilMs }
        val sameDay = calNow.get(Calendar.YEAR) == calTarget.get(Calendar.YEAR) &&
            calNow.get(Calendar.DAY_OF_YEAR) == calTarget.get(Calendar.DAY_OF_YEAR)
        val fmt = if (sameDay) {
            SimpleDateFormat("HH:mm", Locale.getDefault())
        } else {
            SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
        }
        return "⏰ Snoozed until ${fmt.format(Date(untilMs))}"
    }

    private fun renderMessagesTab() {
        ContactAndCallStore.syncSystemSmsIfNeeded(this)
        val gen = renderGeneration.incrementAndGet()
        val querySnap = searchQuery
        val filterSnap = msgFilter

        bgExecutor.execute {
            val allThreads = MessageStore.getThreads(applicationContext)
            val allModels = ArrayList<ThreadUiModel>(allThreads.size)
            for (thread in allThreads) {
                val previewResolved = SmsCrypto.resolveForDisplay(
                    applicationContext,
                    thread.displayNumber,
                    thread.lastMessage.body
                )
                val friendlyPreview = formatThreadPreview(previewResolved.displayText)
                val alertMode = MessageNotifications.getAlertMode(applicationContext, thread.displayNumber)
                val badge = MessageNotifications.alertBadge(alertMode)
                val e2eeOn = SmsCrypto.isE2eeEnabled(applicationContext, thread.displayNumber)
                val isUnread = MessageStore.isThreadUnread(applicationContext, thread)
                val unreadCount = if (isUnread) MessageStore.getUnreadIncomingCount(applicationContext, thread) else 0
                val snoozeUntil = MessageStore.getSnoozeUntil(applicationContext, thread.displayNumber)
                val previewText = if (previewResolved.isEncrypted && previewResolved.decryptedOk) {
                    "🔒 $friendlyPreview"
                } else {
                    friendlyPreview
                }
                allModels.add(
                    ThreadUiModel(
                        thread = thread,
                        alertBadge = badge,
                        e2eeOn = e2eeOn,
                        previewText = previewText,
                        isEncrypted = previewResolved.isEncrypted,
                        isUnread = isUnread,
                        unreadCount = unreadCount,
                        snoozeUntilMs = snoozeUntil
                    )
                )
            }

            val totalUnread = allModels.count { it.isUnread }
            val totalSnoozed = allModels.count { it.snoozeUntilMs > 0L }

            val uiModels = allModels.filter { m ->
                val matchesFilter = when (filterSnap) {
                    MsgFilter.ALL -> true
                    MsgFilter.UNREAD -> m.isUnread
                    MsgFilter.SNOOZED -> m.snoozeUntilMs > 0L
                }
                if (!matchesFilter) return@filter false
                if (querySnap.isBlank()) return@filter true
                m.thread.displayName.contains(querySnap, ignoreCase = true) ||
                    m.thread.displayNumber.contains(querySnap, ignoreCase = true) ||
                    m.previewText.contains(querySnap, ignoreCase = true)
            }

            mainHandler.post {
                if (isFinishing || isDestroyed || renderGeneration.get() != gen || activeTab != ActiveTab.MESSAGES) {
                    return@post
                }
                llMainList.removeAllViews()
                addParallelModeBannerIfNeeded()

                // Message Filter Bar: All | Unread | Snoozed
                val filterRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = UiHelpers.dp(this@MainActivity, 10)
                    }
                }
                val pills = listOf(
                    Triple("All (${allModels.size})", MsgFilter.ALL, false),
                    Triple("Unread ($totalUnread)", MsgFilter.UNREAD, totalUnread > 0),
                    Triple("Snoozed ($totalSnoozed)", MsgFilter.SNOOZED, false)
                )
                for ((label, mode, highlight) in pills) {
                    val selected = (msgFilter == mode)
                    val bgHex = when {
                        selected -> "#1D6BFF"
                        highlight -> "#142642"
                        else -> "#1C212A"
                    }
                    val pill = TextView(this).apply {
                        text = label
                        textSize = 12f
                        setTextColor(if (selected || highlight) Color.WHITE else Color.parseColor("#C5CEDB"))
                        background = UiHelpers.makeRoundedDrawable(this@MainActivity, Color.parseColor(bgHex), 18)
                        setPadding(
                            UiHelpers.dp(this@MainActivity, 14),
                            UiHelpers.dp(this@MainActivity, 7),
                            UiHelpers.dp(this@MainActivity, 14),
                            UiHelpers.dp(this@MainActivity, 7)
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = UiHelpers.dp(this@MainActivity, 8)
                        }
                        setOnClickListener {
                            msgFilter = mode
                            renderMessagesTab()
                        }
                    }
                    filterRow.addView(pill)
                }
                llMainList.addView(filterRow)

                if (uiModels.isEmpty()) {
                    val emptyMsg = when (msgFilter) {
                        MsgFilter.UNREAD -> "All caught up — no unread conversations."
                        MsgFilter.SNOOZED -> "No snoozed conversations right now.\nHold any conversation to Snooze it for later."
                        MsgFilter.ALL -> "No conversations yet.\nTap the blue dialpad icon or + button to start a chat.\n(Hold any conversation to Mark Unread, Snooze, Mute, or Delete)"
                    }
                    addEmptyMessage(emptyMsg)
                    return@post
                }

                val tip = TextView(this).apply {
                    text = "Hold any conversation to Mark Unread, Snooze, Mute, or Delete"
                    setTextColor(Color.parseColor("#6E7A8A"))
                    textSize = 11f
                    setPadding(UiHelpers.dp(this@MainActivity, 4), 0, 0, UiHelpers.dp(this@MainActivity, 8))
                }
                llMainList.addView(tip)

                for (model in uiModels) {
                    val thread = model.thread
                    val lockPrefix = if (model.e2eeOn) "🔒 " else ""
                    val isUnread = model.isUnread
                    val isSnoozed = model.snoozeUntilMs > 0L

                    val cardBg = if (isUnread) Color.parseColor("#142033") else Color.parseColor("#11151C")
                    val cardStroke = when {
                        isUnread -> Color.parseColor("#1D6BFF")
                        isSnoozed -> Color.parseColor("#B45309")
                        else -> null
                    }

                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = UiHelpers.makeRoundedDrawable(this@MainActivity, cardBg, 14, cardStroke)
                        val pad = UiHelpers.dp(this@MainActivity, 12)
                        setPadding(pad, pad, pad, pad)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            setMargins(0, 0, 0, UiHelpers.dp(this@MainActivity, 10))
                        }
                        setOnClickListener {
                            MessageStore.markThreadRead(this@MainActivity, thread.displayNumber)
                            openChat(thread.displayNumber, thread.displayName)
                        }
                        setOnLongClickListener {
                            showConversationOptionsDialog(model)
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
                        text = "$lockPrefix${thread.displayName}${model.alertBadge}"
                        setTextColor(Color.WHITE)
                        textSize = 15f
                        setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
                        isSingleLine = true
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val tvTime = TextView(this).apply {
                        text = UiHelpers.formatTimeShort(thread.lastMessage.timestamp)
                        setTextColor(if (isUnread) Color.parseColor("#60A5FA") else Color.parseColor("#8A94A6"))
                        setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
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
                        text = model.previewText.replace("\n", " ")
                        setTextColor(
                            when {
                                isUnread -> Color.WHITE
                                model.isEncrypted -> Color.parseColor("#A5D6A7")
                                else -> Color.parseColor("#9AA4B2")
                            }
                        )
                        setTypeface(null, if (isUnread) Typeface.BOLD else Typeface.NORMAL)
                        textSize = 13f
                        isSingleLine = true
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    bottomLine.addView(tvPreview)

                    if (isUnread) {
                        val unreadBadge = TextView(this).apply {
                            text = if (model.unreadCount > 1) "${model.unreadCount}" else "NEW"
                            setTextColor(Color.WHITE)
                            textSize = 10f
                            setTypeface(null, Typeface.BOLD)
                            gravity = Gravity.CENTER
                            background = UiHelpers.makeRoundedDrawable(
                                this@MainActivity,
                                Color.parseColor("#1D6BFF"),
                                12
                            )
                            setPadding(
                                UiHelpers.dp(this@MainActivity, 7),
                                UiHelpers.dp(this@MainActivity, 2),
                                UiHelpers.dp(this@MainActivity, 7),
                                UiHelpers.dp(this@MainActivity, 2)
                            )
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                marginStart = UiHelpers.dp(this@MainActivity, 8)
                            }
                        }
                        bottomLine.addView(unreadBadge)
                    }

                    mid.addView(topLine)
                    mid.addView(bottomLine)

                    if (isSnoozed) {
                        val tvSnooze = TextView(this).apply {
                            text = formatSnoozeLabel(model.snoozeUntilMs)
                            setTextColor(Color.parseColor("#FBBF24"))
                            textSize = 11f
                            setPadding(0, UiHelpers.dp(this@MainActivity, 4), 0, 0)
                        }
                        mid.addView(tvSnooze)
                    }

                    row.addView(avatar)
                    row.addView(mid)
                    llMainList.addView(row)
                }
            }
        }
    }

    private fun showSnoozePickerDialog(thread: ContactThread) {
        val options = arrayOf(
            "Snooze for 15 minutes",
            "Snooze for 1 hour",
            "Snooze for 3 hours",
            "Snooze until Tomorrow 8:00 AM"
        )
        AlertDialog.Builder(this)
            .setTitle("Snooze ${thread.displayName}")
            .setItems(options) { _, which ->
                val now = System.currentTimeMillis()
                val wakeAt = when (which) {
                    0 -> now + 15L * 60L * 1000L
                    1 -> now + 60L * 60L * 1000L
                    2 -> now + 3L * 60L * 60L * 1000L
                    else -> {
                        Calendar.getInstance().apply {
                            add(Calendar.DAY_OF_YEAR, 1)
                            set(Calendar.HOUR_OF_DAY, 8)
                            set(Calendar.MINUTE, 0)
                            set(Calendar.SECOND, 0)
                            set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                    }
                }
                MessageStore.snoozeThread(this, thread.displayNumber, thread.displayName, wakeAt)
                Toast.makeText(this, "Conversation snoozed (${formatSnoozeLabel(wakeAt)})", Toast.LENGTH_LONG).show()
                renderMessagesTab()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showConversationOptionsDialog(model: ThreadUiModel) {
        val thread = model.thread
        val currentMode = MessageNotifications.getAlertMode(this, thread.displayNumber)
        val isUnread = model.isUnread
        val isSnoozed = model.snoozeUntilMs > 0L

        val options = mutableListOf(
            if (isUnread) "Mark as Read" else "Mark as Unread",
            if (isSnoozed) "Cancel Snooze" else "Snooze Conversation",
            "Delete Conversation",
            if (currentMode == MessageNotifications.ALERT_MUTE) "Mute Conversation ✓" else "Mute Conversation",
            if (currentMode == MessageNotifications.ALERT_VIBRATE) "Vibrate Only ✓" else "Vibrate Only",
            if (currentMode == MessageNotifications.ALERT_NORMAL) "Normal Alerts (Sound + Pop-up) ✓" else "Normal Alerts (Sound + Pop-up)"
        )

        AlertDialog.Builder(this)
            .setTitle(thread.displayName)
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        if (isUnread) {
                            MessageStore.markThreadRead(this, thread.displayNumber)
                            Toast.makeText(this, "Marked as Read", Toast.LENGTH_SHORT).show()
                        } else {
                            MessageStore.markThreadUnread(this, thread.displayNumber)
                            Toast.makeText(this, "Marked as Unread", Toast.LENGTH_SHORT).show()
                        }
                        renderMessagesTab()
                    }
                    1 -> {
                        if (isSnoozed) {
                            MessageStore.cancelSnooze(this, thread.displayNumber)
                            Toast.makeText(this, "Snooze cancelled", Toast.LENGTH_SHORT).show()
                            renderMessagesTab()
                        } else {
                            showSnoozePickerDialog(thread)
                        }
                    }
                    2 -> {
                        AlertDialog.Builder(this)
                            .setTitle("Delete Conversation?")
                            .setMessage("Permanently delete all messages with ${thread.displayName}?")
                            .setPositiveButton("Delete") { _, _ ->
                                MessageStore.cancelSnooze(this, thread.displayNumber)
                                MessageStore.deleteConversation(this, thread.displayNumber)
                                Toast.makeText(this, "Conversation deleted", Toast.LENGTH_SHORT).show()
                                renderMessagesTab()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    3 -> {
                        MessageNotifications.setAlertMode(this, thread.displayNumber, MessageNotifications.ALERT_MUTE)
                        Toast.makeText(this, "${thread.displayName} muted", Toast.LENGTH_SHORT).show()
                        renderMessagesTab()
                    }
                    4 -> {
                        MessageNotifications.setAlertMode(this, thread.displayNumber, MessageNotifications.ALERT_VIBRATE)
                        Toast.makeText(this, "${thread.displayName} set to Vibrate Only", Toast.LENGTH_SHORT).show()
                        renderMessagesTab()
                    }
                    5 -> {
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
        val lockEnabled = SecurityVault.isAppLockEnabled(this)

        // 1. Security App Lock
        llMainList.addView(
            createDarkButton(
                "Biometric / PIN App Lock: ${if (lockEnabled) "ON" else "OFF"}",
                if (lockEnabled) "#1B5E20" else "#1E2530"
            ) {
                if (!lockEnabled && !SecurityVault.canUseStrongAuth(this)) {
                    Toast.makeText(
                        this,
                        "Set a phone PIN, pattern, password, or fingerprint in Android Settings first",
                        Toast.LENGTH_LONG
                    ).show()
                    return@createDarkButton
                }
                SecurityVault.setAppLockEnabled(this, !lockEnabled)
                Toast.makeText(this, "App Lock ${if (!lockEnabled) "enabled" else "disabled"}", Toast.LENGTH_SHORT).show()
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

        // 2. Anti-Screenshot & Spy Block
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

        // 3. Gmail Sync
        llMainList.addView(
            createDarkButton(
                if (linkedGmail.isNotBlank()) "Gmail Sync: $linkedGmail (Tap to Change)"
                else "Link Gmail for Contacts Sync",
                if (linkedGmail.isNotBlank()) "#0F9D58" else "#1D6BFF"
            ) {
                launchGmailAccountPicker()
            }
        )

                // 3b. Floating Caller ID Banner
        val overlayPerm = CallerIdOverlayHelper.canDrawOverlay(this)
        val callerBannerOn = CallerIdOverlayHelper.isEnabled(this) && overlayPerm
        llMainList.addView(
            createDarkButton(
                "Floating Caller ID Banner: ${if (callerBannerOn) "ON" else "OFF"}",
                if (callerBannerOn) "#1B5E20" else "#1E2530"
            ) {
                if (!CallerIdOverlayHelper.canDrawOverlay(this)) {
                    CallerIdOverlayHelper.setEnabled(this, true)
                    try {
                        val i = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(i)
                        Toast.makeText(
                            this,
                            "Allow 'Display over other apps' for SmartComm to show Floating Caller ID",
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {
                        Toast.makeText(this, "Enable 'Display over other apps' in Android Settings", Toast.LENGTH_LONG).show()
                    }
                } else {
                    val next = !CallerIdOverlayHelper.isEnabled(this)
                    CallerIdOverlayHelper.setEnabled(this, next)
                    Toast.makeText(
                        this,
                        "Floating Caller ID Banner ${if (next) "enabled" else "disabled"}",
                        Toast.LENGTH_SHORT
                    ).show()
                    renderSecurityTab()
                }
            }
        )

        // 4. Pop-up Notifications & Bubbles
        llMainList.addView(
            createDarkButton("Notification Pop-ups & Floating Bubbles", "#1E2530") {
                openNotificationSettings()
            }
        )

        // 5. Default SMS Line
        val activeSims = SimManager.getActiveSims(this)
        val smsSimLabel = if (activeSims.isEmpty()) {
            "Default SMS Line: System Default"
        } else {
            val currentSmsSim = SimManager.getSelectedSmsSim(this)
            val lineCount = if (activeSims.size == 1) "1 line" else "${activeSims.size} lines"
            "Default SMS Line: ${currentSmsSim?.fullLabel ?: "SIM 1"} ($lineCount)"
        }
        llMainList.addView(
            createDarkButton(smsSimLabel, "#1E2530") {
                if (activeSims.isEmpty()) {
                    Toast.makeText(this, "No active SIM / eSIM lines detected", Toast.LENGTH_SHORT).show()
                } else {
                    SimManager.showSmsSimPickerDialog(this) { renderSecurityTab() }
                }
            }
        )

        // 5b. Google Drive Backup & Restore (All Chats, Groups & Phone Calls)
        val lastBakMs = GoogleDriveBackupManager.getLastBackupTimeMs(this)
        val bakSub = if (lastBakMs > 0L) {
            "Last: ${SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(lastBakMs))}"
        } else {
            "Chats & Calls"
        }
        llMainList.addView(
            createDarkButton("☁ Google Drive Backup & Restore ($bakSub)", "#0F5E4D") {
                GoogleDriveBackupManager.showBackupHubDialog(this) {
                    restoreBackupLauncher.launch(arrayOf("*/*"))
                }
            }
        )

        // 6. Default SMS App (Live Role Status)
        val smsDefaultActive = DeviceSetupGuard.isDefaultSmsApp(this)
        llMainList.addView(
            createDarkButton(
                if (smsDefaultActive) "Default SMS App: ACTIVE ✓" else "Set as Default SMS App (Parallel Mode!)",
                if (smsDefaultActive) "#1B5E20" else "#B45309"
            ) {
                requestDefaultSmsRole()
            }
        )

        // 7. Default Phone App (Live Role Status)
        val phoneDefaultActive = DeviceSetupGuard.isDefaultDialerApp(this)
        llMainList.addView(
            createDarkButton(
                if (phoneDefaultActive) "Default Phone App: ACTIVE ✓" else "Set as Default Phone App (Parallel Mode!)",
                if (phoneDefaultActive) "#1B5E20" else "#B45309"
            ) {
                requestDefaultDialerRole()
            }
        )

        // 7b. Fix Parallel Mode & Xiaomi MIUI / Battery Setup
        val parallelFixLabel = if (DeviceSetupGuard.isXiaomiDevice()) {
            "⚙ Fix Xiaomi / MIUI Parallel Mode & Permissions"
        } else {
            "⚙ Fix Parallel Mode & Battery Setup"
        }
        llMainList.addView(
            createDarkButton(
                parallelFixLabel,
                if (DeviceSetupGuard.isRunningInParallel(this) || !DeviceSetupGuard.isBatteryUnrestricted(this)) "#1D6BFF" else "#1E2530"
            ) {
                DeviceSetupGuard.showFixParallelModeDialog(
                    this,
                    onRequestSmsRole = { requestDefaultSmsRole() },
                    onRequestDialerRole = { requestDefaultDialerRole() }
                )
            }
        )

        // 8. Check for Updates (Manual, Optional)
        llMainList.addView(
            createDarkButton("Check for Updates (v${ForceUpdater.CURRENT_VERSION})", "#1E2530") {
                ForceUpdater.checkForForceUpdate(this, showUpToDateToast = true)
            }
        )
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

    private fun addParallelModeBannerIfNeeded() {
        if (dismissedParallelBanner) return
        if (!DeviceSetupGuard.isRunningInParallel(this)) return

        val missing = mutableListOf<String>()
        if (!DeviceSetupGuard.isDefaultDialerApp(this)) missing.add("Phone")
        if (!DeviceSetupGuard.isDefaultSmsApp(this)) missing.add("SMS")

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiHelpers.makeRoundedDrawable(
                this@MainActivity,
                Color.parseColor("#2E1E0A"),
                14,
                Color.parseColor("#F59E0B")
            )
            val p = UiHelpers.dp(this@MainActivity, 12)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiHelpers.dp(this@MainActivity, 10)
            }
            setOnClickListener {
                DeviceSetupGuard.showFixParallelModeDialog(
                    this@MainActivity,
                    onRequestSmsRole = { requestDefaultSmsRole() },
                    onRequestDialerRole = { requestDefaultDialerRole() }
                )
            }
        }

        val tv = TextView(this).apply {
            val deviceHint = if (DeviceSetupGuard.isXiaomiDevice()) " (Xiaomi / MIUI Fix)" else ""
            text = "⚠ Parallel mode: ${missing.joinToString(" & ")} not sole default$deviceHint — Tap to fix"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 14f
            setPadding(UiHelpers.dp(this@MainActivity, 10), 0, 0, 0)
            setOnClickListener {
                dismissedParallelBanner = true
                refreshCurrentTab()
            }
        }

        row.addView(tv)
        row.addView(closeBtn)
        llMainList.addView(row)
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
        val isPrivileged = SmartCommIdentity.isPrivilegedOrExcludedAccount(this)
        val items = mutableListOf(
            "Open Dialpad / New Message",
            "Save New Contact to Gmail",
            "Create Monthly SMS Group",
            "Google Drive Backup & Restore",
            "Check for Updates"
        )
        if (isPrivileged) {
            items.add("Lookup Detailed vCard (Directory)")
        }
        AlertDialog.Builder(this)
            .setTitle("Quick Actions")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> DialpadSheet.show(this) { refreshCurrentTab() }
                    1 -> DialpadSheet.showSaveContactDialog(this) { refreshCurrentTab() }
                    2 -> showCreateGroupDialog()
                    3 -> GoogleDriveBackupManager.showBackupHubDialog(this) {
                        restoreBackupLauncher.launch(arrayOf("*/*"))
                    }
                    4 -> ForceUpdater.checkForForceUpdate(this, showUpToDateToast = true)
                    5 -> SecretAdminTools.showDetailedVcardLookupDialog(this)
                }
            }
            .show()
    }

    private fun requestDefaultSmsRole() {
        if (DeviceSetupGuard.isDefaultSmsApp(this)) {
            Toast.makeText(this, "SmartComm is already your Default SMS app", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                    roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_SMS))
                    return
                }
            } else {
                val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                intent.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                roleLauncher.launch(intent)
                return
            }
        } catch (_: Exception) {
        }
        DeviceSetupGuard.openSystemDefaultApps(this)
    }

    private fun requestDefaultDialerRole() {
        if (DeviceSetupGuard.isDefaultDialerApp(this)) {
            Toast.makeText(this, "SmartComm is already your Default Phone app", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER))
                    return
                }
            } else {
                val intent = Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).apply {
                    putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName)
                }
                roleLauncher.launch(intent)
                return
            }
        } catch (_: Exception) {
        }
        DeviceSetupGuard.openSystemDefaultApps(this)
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
