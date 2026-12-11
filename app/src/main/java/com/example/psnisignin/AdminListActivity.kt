package com.example.psnisignin

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Displays the selected one-month admin record table and record actions. */
class AdminListActivity : BaseHomeActivity() {
    companion object {
        /** Intent key carrying the selected inclusive end date in ISO yyyy-MM-dd form. */
        const val EXTRA_END_DATE = "end_date"
    }

    private lateinit var recordsTable: TableLayout
    private lateinit var rangeText: TextView
    private lateinit var messageText: TextView
    private lateinit var endDate: LocalDate
    private var teamsSignInDialog: AlertDialog? = null

    /**
     * Purpose: Initialize the admin table and recover the selected ending date from the Intent.
     * Inputs: savedInstanceState - Android lifecycle state.
     * Optional inputs: savedInstanceState may be null; missing/invalid end-date intent falls back to today.
     * Returns: Unit.
     * Error handling: Invalid date extras are logged and replaced with today's date so the screen remains usable.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_admin_list)
        bindHomeButton()

        recordsTable = findViewById(R.id.recordsTable)
        rangeText = findViewById(R.id.rangeText)
        messageText = findViewById(R.id.messageText)
        endDate = readEndDate()
        bindTabs()
        populateSettings()
        bindSettingsActions()
        showSection(if (app.databaseAvailable) R.id.visitorsSection else R.id.applicationSection)
        if (!app.databaseAvailable) {
            showSettingsMessage(R.id.applicationMessageText, getString(R.string.database_unavailable), isError = true)
        }
    }

    /**
     * Purpose: Refresh the table whenever this screen becomes visible, including after an admin edit returns.
     * Inputs: None; Android invokes this lifecycle callback.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: Table-loading errors are handled inside loadTable().
     */
    override fun onResume() {
        super.onResume()
        loadTable()
        updateTeamsAccountStatus()
    }

    override fun onDestroy() {
        teamsSignInDialog?.dismiss()
        super.onDestroy()
    }

    /**
     * Purpose: Parse the selected end date from the Intent.
     * Inputs: None; reads EXTRA_END_DATE.
     * Optional inputs: Missing extra is allowed and falls back to today.
     * Returns: Parsed LocalDate or today's date.
     * Error handling: Parsing exceptions are logged as a warning and use today's date instead.
     */
    private fun readEndDate(): LocalDate {
        val raw = intent.getStringExtra(EXTRA_END_DATE) ?: return TimeUtils.today()
        return try {
            LocalDate.parse(raw)
        } catch (e: Exception) {
            app.logger.error("ADMIN_DATE_INVALID", "Invalid admin end date '$raw'; using today", e)
            TimeUtils.today()
        }
    }

    /** Configure the four admin tabs in their requested left-to-right order. */
    private fun bindTabs() {
        findViewById<Button>(R.id.visitorsTab).setOnClickListener { showSection(R.id.visitorsSection) }
        findViewById<Button>(R.id.fileshareTab).setOnClickListener { showSection(R.id.fileshareSection) }
        findViewById<Button>(R.id.applicationTab).setOnClickListener { showSection(R.id.applicationSection) }
        findViewById<Button>(R.id.adminTab).setOnClickListener { showSection(R.id.adminSection) }
    }

    /** Display one tab body and visually identify its selected tab. */
    private fun showSection(sectionId: Int) {
        val sections = listOf(R.id.visitorsSection, R.id.fileshareSection, R.id.applicationSection, R.id.adminSection)
        val tabs = listOf(R.id.visitorsTab, R.id.fileshareTab, R.id.applicationTab, R.id.adminTab)
        sections.forEach { findViewById<View>(it).visibility = if (it == sectionId) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { index, tabId ->
            findViewById<Button>(tabId).apply {
                alpha = if (sections[index] == sectionId) 1f else 0.65f
                setTypeface(typeface, if (sections[index] == sectionId) Typeface.BOLD else Typeface.NORMAL)
            }
        }
    }

    /** Fill every setting control with its persisted value or AppConfig default. */
    private fun populateSettings() {
        findViewById<CheckBox>(R.id.smbExportEnabledInput).isChecked = AppConfig.SMB_EXPORT_ENABLED
        setInput(R.id.smbHostInput, AppConfig.SMB_HOST)
        setInput(R.id.smbDomainInput, AppConfig.SMB_DOMAIN)
        setInput(R.id.smbUsernameInput, AppConfig.SMB_USERNAME)
        setInput(R.id.smbPasswordInput, AppConfig.SMB_PASSWORD)
        setInput(R.id.smbShareNameInput, AppConfig.SMB_SHARE_NAME)
        setInput(R.id.databasePathInput, AppConfig.DATABASE_PATH)
        setInput(R.id.auditLogPathInput, AppConfig.AUDIT_LOG_PATH)
        setInput(R.id.errorLogPathInput, AppConfig.ERROR_LOG_PATH)
        setInput(R.id.timestampPatternInput, AppConfig.TIMESTAMP_PATTERN)
        setInput(R.id.adminPasscodeInput, AppConfig.ADMIN_PASSCODE)
        updateDefaultPasscodeWarning()
        findViewById<CheckBox>(R.id.slackNotificationsEnabledInput).isChecked = AppConfig.SLACK_NOTIFICATIONS_ENABLED
        setInput(R.id.slackChannelInput, AppConfig.SLACK_CHANNEL)
        setInput(R.id.slackBotTokenInput, AppConfig.SLACK_BOT_TOKEN)
        setInput(R.id.slackUserGroupInput, AppConfig.SLACK_USER_GROUP)
        setupSpinner(R.id.slackNotificationTargetInput, listOf("Channel", "Individuals"), AppConfig.SLACK_NOTIFICATION_TARGET)

        val teams = AppConfig.teamsSettings
        findViewById<CheckBox>(R.id.teamsNotificationsEnabledInput).isChecked = teams.enabled
        setInput(R.id.teamsTenantInput, teams.connection.tenantId)
        setInput(R.id.teamsClientInput, teams.connection.clientId)
        setInput(R.id.teamsHostTeamInput, teams.hostTeamId)
        setInput(R.id.teamsChannelTeamInput, teams.channelTeamId)
        setInput(R.id.teamsChannelInput, teams.channelId)
        setupSpinner(R.id.teamsNotificationTargetInput, listOf("Channel", "Individuals"), teams.target)
        onSpinnerChange(R.id.teamsNotificationTargetInput) {
            findViewById<View>(R.id.teamsChannelSettings).visibility =
                if (selectedTarget(R.id.teamsNotificationTargetInput) == "Channel") View.VISIBLE else View.GONE
        }
        setupSpinner(R.id.notificationProviderInput, NotificationProvider.entries, AppConfig.notificationProvider)
        onSpinnerChange(R.id.notificationProviderInput) {
            val teamsSelected = selectedProvider() == NotificationProvider.TEAMS
            findViewById<View>(R.id.slackSettings).visibility = if (teamsSelected) View.GONE else View.VISIBLE
            findViewById<View>(R.id.teamsSettings).visibility = if (teamsSelected) View.VISIBLE else View.GONE
            findViewById<View>(R.id.adminMessageText).visibility = View.GONE
            updateTeamsAccountStatus()
        }
    }

    private fun <T> setupSpinner(id: Int, values: List<T>, selected: T) {
        findViewById<Spinner>(id).apply {
            adapter = ArrayAdapter(this@AdminListActivity, android.R.layout.simple_spinner_item, values).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(values.indexOf(selected).coerceAtLeast(0))
        }
    }

    private fun onSpinnerChange(id: Int, action: () -> Unit) {
        findViewById<Spinner>(id).onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = action()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        action()
    }

    /** Attach save, passcode-change, and manual-export actions. */
    private fun bindSettingsActions() {
        findViewById<Button>(R.id.saveFileshareButton).setOnClickListener { saveFileshareSettings() }
        findViewById<Button>(R.id.exportCsvButton).setOnClickListener { buttonView ->
            if (!app.databaseAvailable) {
                showSettingsMessage(R.id.fileshareMessageText, "Restore database access in Application settings before exporting.", isError = true)
                return@setOnClickListener
            }
            if (saveFileshareSettings(showConfirmation = false)) {
                if (AppConfig.SMB_EXPORT_ENABLED) {
                    val button = buttonView as Button
                    button.isEnabled = false
                    showSettingsMessage(R.id.fileshareMessageText, "Exporting CSV...")
                    app.csvExporter.copyCurrentYearSnapshotAsync { success, message ->
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                button.isEnabled = true
                                showSettingsMessage(R.id.fileshareMessageText, message, isError = !success)
                            }
                        }
                    }
                } else {
                    showSettingsMessage(R.id.fileshareMessageText, "Enable SMB export before exporting.", isError = true)
                }
            }
        }
        findViewById<Button>(R.id.saveApplicationButton).setOnClickListener { saveApplicationSettings() }
        findViewById<Button>(R.id.openKioskSettingsButton).setOnClickListener {
            openKioskTarget(
                R.string.kiosk_settings_unavailable,
                Intent(Settings.ACTION_SECURITY_SETTINGS),
                Intent(Settings.ACTION_SETTINGS)
            )
        }
        findViewById<Button>(R.id.kioskGuidesButton).setOnClickListener { showKioskGuides() }
        findViewById<Button>(R.id.viewAuditLogButton).setOnClickListener {
            viewLog("audit", R.id.auditLogPathInput, AppConfig.AUDIT_LOG_PATH)
        }
        findViewById<Button>(R.id.viewErrorLogButton).setOnClickListener {
            viewLog("error", R.id.errorLogPathInput, AppConfig.ERROR_LOG_PATH)
        }
        findViewById<Button>(R.id.changePasscodeButton).setOnClickListener { changePasscode() }
        findViewById<Button>(R.id.saveAdminButton).setOnClickListener { saveAdminSettings() }
        findViewById<Button>(R.id.connectTeamsButton).setOnClickListener { connectTeams() }
        findViewById<Button>(R.id.disconnectTeamsButton).setOnClickListener { disconnectTeams() }
        val accountStatusWatcher = object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = updateTeamsAccountStatus()
            override fun afterTextChanged(text: Editable?) = Unit
        }
        findViewById<EditText>(R.id.teamsTenantInput).addTextChangedListener(accountStatusWatcher)
        findViewById<EditText>(R.id.teamsClientInput).addTextChangedListener(accountStatusWatcher)
    }

    private fun showKioskGuides() {
        val guides = listOf(
            R.string.kiosk_guide_android_navigation to "https://support.google.com/android/answer/9455138?hl=en",
            R.string.kiosk_guide_samsung to "https://www.samsung.com/us/support/answer/ANS10004865/",
            R.string.kiosk_guide_managed to "https://developer.android.com/work/dpc/dedicated-devices/lock-task-mode"
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.kiosk_guides)
            .setItems(guides.map { getText(it.first) }.toTypedArray()) { _, index ->
                openKioskTarget(
                    R.string.kiosk_browser_unavailable,
                    Intent(Intent.ACTION_VIEW, Uri.parse(guides[index].second))
                )
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openKioskTarget(unavailableMessage: Int, vararg intents: Intent) {
        val status = findViewById<TextView>(R.id.kioskMessageText)
        status.visibility = View.GONE
        val activityManager = getSystemService(ActivityManager::class.java)
        if (activityManager?.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_PINNED) {
            showSettingsMessage(R.id.kioskMessageText, getString(R.string.kiosk_unpin_first), isError = true)
            return
        }
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // A manufacturer build may omit this intent handler.
            } catch (_: SecurityException) {
                // A managed tablet may restrict this screen.
            }
        }
        showSettingsMessage(R.id.kioskMessageText, getString(unavailableMessage), isError = true)
    }

    /** Open a configured log with Android's default text viewer and temporary read access. */
    private fun viewLog(logName: String, inputId: Int, configuredPath: String) {
        if (inputText(inputId).trim() != configuredPath) {
            showSettingsMessage(R.id.applicationMessageText, "Save the log path before viewing it.", isError = true)
            return
        }
        try {
            val file = app.logger.resolveLocalPath(configuredPath)
            if (!file.isFile || !file.canRead()) {
                showSettingsMessage(R.id.applicationMessageText, "The $logName log does not exist yet or cannot be read.", isError = true)
                return
            }
            val uri = Uri.Builder().scheme("content").authority("$packageName.logs")
                .appendPath(logName).appendPath(file.canonicalPath).build()
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                clipData = ClipData.newRawUri("$logName log", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
            findViewById<View>(R.id.applicationMessageText).visibility = View.GONE
        } catch (_: ActivityNotFoundException) {
            showSettingsMessage(R.id.applicationMessageText, "No application is installed to view text logs.", isError = true)
        } catch (e: Exception) {
            app.logger.error("ADMIN_LOG_VIEW_FAILED", "Could not open $logName log", e)
            showSettingsMessage(R.id.applicationMessageText, "Could not open the $logName log.", isError = true)
        }
    }

    /** Validate and persist the file-share controls. */
    private fun saveFileshareSettings(showConfirmation: Boolean = true): Boolean {
        val enabled = findViewById<CheckBox>(R.id.smbExportEnabledInput).isChecked
        val host = inputText(R.id.smbHostInput).trim()
        val domain = inputText(R.id.smbDomainInput).trim()
        val username = inputText(R.id.smbUsernameInput).trim()
        val password = inputText(R.id.smbPasswordInput)
        val shareName = inputText(R.id.smbShareNameInput).trim()
        if (enabled && (host.isBlank() || username.isBlank() || shareName.isBlank())) {
            showSettingsMessage(R.id.fileshareMessageText, "Host, username, and share name are required when SMB export is enabled.", isError = true)
            return false
        }
        AppConfig.saveFileshare(enabled, host, domain, username, password, shareName)
        if (showConfirmation) showSettingsMessage(R.id.fileshareMessageText, "Fileshare settings saved.")
        return true
    }

    /** Validate and persist application paths and the timestamp format. */
    private fun saveApplicationSettings() {
        val databasePath = inputText(R.id.databasePathInput).trim()
        val auditLogPath = inputText(R.id.auditLogPathInput).trim()
        val errorLogPath = inputText(R.id.errorLogPathInput).trim()
        val timestampPattern = inputText(R.id.timestampPatternInput).trim()
        if (databasePath.isBlank() || auditLogPath.isBlank() || errorLogPath.isBlank() || timestampPattern.isBlank()) {
            showSettingsMessage(R.id.applicationMessageText, "All application settings are required.", isError = true)
            return
        }
        try {
            val formatter = DateTimeFormatter.ofPattern(timestampPattern)
            LocalDateTime.parse(LocalDateTime.now().format(formatter), formatter)
        } catch (_: Exception) {
            showSettingsMessage(R.id.applicationMessageText, "Enter a valid pattern containing a complete date and time.", isError = true)
            return
        }
        AppConfig.saveApplication(databasePath, auditLogPath, errorLogPath, timestampPattern)
        if (!app.databaseAvailable) {
            val recovered = app.initializeDatabase()
            showSettingsMessage(
                R.id.applicationMessageText,
                if (recovered) "Settings saved. Database access restored. Return Home to check in or out."
                else "Settings saved, but the database could not be opened. Check that DATABASE_PATH points to a writable file location and try again.",
                isError = !recovered
            )
        } else {
            showSettingsMessage(R.id.applicationMessageText, "Application settings saved. Restart the app to use a new database path.")
        }
    }

    /** Show the warning until the saved passcode differs from the factory default. */
    private fun updateDefaultPasscodeWarning() {
        findViewById<View>(R.id.defaultPasscodeWarning).visibility =
            if (AppConfig.ADMIN_PASSCODE == "1234") View.VISIBLE else View.GONE
    }

    /** Enable passcode editing, then save four digits other than the factory default. */
    private fun changePasscode() {
        val input = findViewById<EditText>(R.id.adminPasscodeInput)
        val button = findViewById<Button>(R.id.changePasscodeButton)
        if (!input.isEnabled) {
            input.isEnabled = true
            input.requestFocus()
            input.selectAll()
            button.text = "Save"
            showSettingsMessage(R.id.adminMessageText, "Enter a new four-digit passcode. 1234 is not allowed.")
            return
        }
        val passcode = input.text.toString()
        if (!passcode.matches(Regex("\\d{4}"))) {
            showSettingsMessage(R.id.adminMessageText, "The admin passcode must contain exactly four digits.", isError = true)
            return
        }
        if (passcode == "1234") {
            showSettingsMessage(R.id.adminMessageText, getString(R.string.default_admin_passcode_not_allowed), isError = true)
            return
        }
        AppConfig.ADMIN_PASSCODE = passcode
        updateDefaultPasscodeWarning()
        input.isEnabled = false
        button.text = "Change"
        showSettingsMessage(R.id.adminMessageText, "Admin passcode changed.")
    }

    /** Save and activate the selected provider. */
    private fun saveAdminSettings() {
        if (selectedProvider() == NotificationProvider.TEAMS) {
            val settings = TeamsSettings(
                findViewById<CheckBox>(R.id.teamsNotificationsEnabledInput).isChecked,
                selectedTarget(R.id.teamsNotificationTargetInput),
                teamsConnection(),
                inputText(R.id.teamsHostTeamInput).trim().lowercase(),
                inputText(R.id.teamsChannelTeamInput).trim().lowercase(),
                Uri.decode(inputText(R.id.teamsChannelInput).trim())
            )
            val problem = settings.validationError()
            val identity = app.notifications.teams.account.identity(settings.connection)
            if (problem != null) {
                showSettingsMessage(R.id.adminMessageText, problem, isError = true)
                return
            }
            if (settings.enabled && (identity == null || identity.reconnectRequired)) {
                showSettingsMessage(R.id.adminMessageText, "Connect a Microsoft Teams account before enabling notifications.", isError = true)
                return
            }
            AppConfig.saveTeamsSettings(settings)
        } else if (!saveSlackSettings()) return

        refreshNotificationRecipients()
        showSettingsMessage(R.id.adminMessageText, "Admin settings saved.")
    }

    private fun saveSlackSettings(): Boolean {
        val notificationsEnabled = findViewById<CheckBox>(R.id.slackNotificationsEnabledInput).isChecked
        val channel = inputText(R.id.slackChannelInput).trim().removePrefix("#")
        val botToken = inputText(R.id.slackBotTokenInput).trim()
        val userGroup = inputText(R.id.slackUserGroupInput).trim()
        val target = selectedTarget(R.id.slackNotificationTargetInput)
        if (notificationsEnabled && botToken.isBlank()) {
            showSettingsMessage(R.id.adminMessageText, "Slack bot token is required when notifications are enabled.", isError = true)
            return false
        }
        if (notificationsEnabled && target == "Individuals" && userGroup.isBlank()) {
            showSettingsMessage(R.id.adminMessageText, "Slack user group is required for individual notifications.", isError = true)
            return false
        }
        if (notificationsEnabled && target == "Channel" && channel.isBlank()) {
            showSettingsMessage(R.id.adminMessageText, "Slack channel is required for channel notifications.", isError = true)
            return false
        }
        AppConfig.saveAdmin(
            slackNotificationsEnabled = notificationsEnabled,
            slackChannel = channel,
            slackBotToken = botToken,
            slackUserGroup = userGroup,
            slackNotificationTarget = target
        )
        return true
    }

    private fun selectedProvider(): NotificationProvider =
        findViewById<Spinner>(R.id.notificationProviderInput).selectedItem as NotificationProvider

    private fun selectedTarget(id: Int): String = findViewById<Spinner>(id).selectedItem.toString()

    private fun teamsConnection() = TeamsConnection(
        inputText(R.id.teamsTenantInput).trim().lowercase(),
        inputText(R.id.teamsClientInput).trim().lowercase()
    )

    private fun updateTeamsAccountStatus() {
        val identity = app.notifications.teams.account.identity(teamsConnection())
        findViewById<TextView>(R.id.teamsAccountStatus).text = when {
            identity == null -> "Microsoft Teams account is disconnected."
            identity.reconnectRequired -> "Microsoft Teams account needs to be reconnected."
            identity.displayName.isNotBlank() -> "Connected as ${identity.displayName}"
            else -> "Microsoft Teams account is connected."
        }
        findViewById<Button>(R.id.connectTeamsButton).text = if (identity == null) "Connect Teams" else "Reconnect Teams"
        findViewById<Button>(R.id.disconnectTeamsButton).isEnabled = identity != null
    }

    private fun connectTeams() {
        val connection = teamsConnection()
        val problem = connection.validationError()
        if (problem != null) {
            showSettingsMessage(R.id.adminMessageText, problem, isError = true)
            return
        }
        val account = app.notifications.teams.account
        var verificationUrl: String? = null
        val dialog = AlertDialog.Builder(this)
            .setTitle("Connect Microsoft Teams")
            .setMessage("Requesting a Microsoft sign-in code…")
            .setPositiveButton("Open sign-in page", null)
            .setNegativeButton("Cancel", null)
            .create()
        teamsSignInDialog = dialog
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            isEnabled = false
            setOnClickListener {
                val uri = verificationUrl?.let(Uri::parse) ?: return@setOnClickListener
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: ActivityNotFoundException) {
                    // The displayed URL and code can still be used on another device.
                    isEnabled = false
                }
            }
        }
        val worker = Thread({
            val result = runCatching {
                account.authorize(connection) { url, code ->
                    runOnUiThread {
                        if (dialog.isShowing && !isDestroyed) {
                            dialog.setMessage("Open $url and enter $code. Use the work or school account that will send Teams notifications.")
                            verificationUrl = url
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        }
                    }
                }
            }
            runOnUiThread {
                if (dialog.isShowing && !isFinishing && !isDestroyed) {
                    dialog.dismiss()
                    runCatching { account.link(result.getOrThrow()) }.fold(
                        onSuccess = {
                            updateTeamsAccountStatus()
                            refreshNotificationRecipients()
                            showSettingsMessage(R.id.adminMessageText, "Teams account connected. Save Admin Settings to apply your provider and delivery settings.")
                        },
                        onFailure = {
                            app.logger.error("TEAMS_CONNECT_FAILED", "Could not connect Microsoft Teams", it)
                            val detail = if (it is IOException) it.message else null
                            showSettingsMessage(R.id.adminMessageText, detail ?: "Could not connect Microsoft Teams.", isError = true)
                        }
                    )
                }
            }
        }, "teams-sign-in")
        dialog.setOnDismissListener {
            teamsSignInDialog = null
            worker.interrupt()
        }
        worker.start()
    }

    private fun disconnectTeams() {
        try {
            app.notifications.teams.account.disconnect()
            updateTeamsAccountStatus()
            refreshNotificationRecipients()
            showSettingsMessage(R.id.adminMessageText, "Teams account disconnected.")
        } catch (e: Exception) {
            app.logger.error("TEAMS_DISCONNECT_FAILED", "Could not disconnect Microsoft Teams", e)
            showSettingsMessage(R.id.adminMessageText, "Could not disconnect Microsoft Teams.", isError = true)
        }
    }

    private fun refreshNotificationRecipients() {
        if (app.databaseAvailable) app.notifications.refreshUsersAsync(app.database, app.logger)
    }

    private fun setInput(id: Int, value: String) {
        findViewById<EditText>(id).setText(value)
    }

    private fun inputText(id: Int): String = findViewById<EditText>(id).text.toString()

    /** Show success or validation feedback within the active settings tab. */
    private fun showSettingsMessage(id: Int, message: String, isError: Boolean = false) {
        findViewById<TextView>(id).apply {
            text = message
            setTextColor(getColor(if (isError) R.color.red_message else R.color.standard_text))
            visibility = View.VISIBLE
        }
    }

    /**
     * Purpose: Query the database and render the last-one-month table ending on the selected date.
     * Inputs: None; uses this Activity's endDate.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: Database errors are logged and shown as a red message instead of crashing.
     */
    private fun loadTable() {
        recordsTable.removeAllViews()
        messageText.visibility = View.GONE
        if (!app.databaseAvailable) {
            rangeText.text = "Visitors unavailable"
            showMessage("Restore database access in Application settings to view visits.")
            return
        }
        val startDate = endDate.minusMonths(1)
        rangeText.text = "All visitors: $startDate through $endDate"
        addHeaderRow()

        try {
            val records = app.database.getRecordsBetween(startDate, endDate)
            if (records.isEmpty()) {
                val row = TableRow(this)
                row.addView(createCell("No visits found.", bold = false))
                recordsTable.addView(row)
                return
            }
            records.forEach { addRecordRow(it) }
        } catch (e: Exception) {
            app.logger.error("ADMIN_LIST_UI_FAILED", "Could not load admin visit table", e)
            showMessage("Could not load visits.")
        }
    }

    /**
     * Purpose: Add the column headings requested for the admin table.
     * Inputs: None.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: No expected recoverable errors.
     */
    private fun addHeaderRow() {
        val header = TableRow(this)
        header.addView(createCell("Sign-In Date/Time", bold = true))
        header.addView(createCell("Sign-Out Date/Time", bold = true))
        header.addView(createCell("First Name", bold = true))
        header.addView(createCell("Last Name", bold = true))
        header.addView(createCell("Edit", bold = true))
        header.addView(createCell("Sign Out", bold = true))
        recordsTable.addView(header)
    }

    /**
     * Purpose: Add one database record and its Edit/Sign Out actions to the table.
     * Inputs: record - database row to display.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: Button actions delegate their own error handling to openEdit() and adminSignOut().
     */
    private fun addRecordRow(record: SignInRecord) {
        val row = TableRow(this).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(createCell(record.signInDateTime))
        row.addView(createCell(record.signOutDateTime ?: ""))
        row.addView(createCell(if (record.firstName.length > 10) "${record.firstName.take(10)}..." else record.firstName))
        row.addView(createCell(if (record.lastName.length > 10) "${record.lastName.take(10)}..." else record.lastName))
        val buttonHeight = (36 * resources.displayMetrics.density).toInt()

        val editButton = Button(this).apply {
            text = "Edit"
            layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.WRAP_CONTENT, buttonHeight).apply {
                setMargins(1, 3, 3, 3)
            }
            setOnClickListener { openEdit(record.id) }
        }
        val signOutButton = Button(this).apply {
            text = "Sign Out"
            layoutParams = TableRow.LayoutParams(TableRow.LayoutParams.WRAP_CONTENT, buttonHeight).apply {
                setMargins(1, 3, 3, 3)
            }
            isEnabled = record.signOutDateTime.isNullOrBlank()
            setOnClickListener { adminSignOut(record.id, this) }
        }
        row.addView(editButton)
        row.addView(signOutButton)
        recordsTable.addView(row)
    }

    /**
     * Purpose: Build a consistently padded text cell for the dynamic TableLayout.
     * Inputs: text - cell contents.
     * Optional inputs: bold - true for header text, false by default.
     * Returns: Configured TextView ready to add to a TableRow.
     * Error handling: No expected errors.
     */
    private fun createCell(text: String, bold: Boolean = false): TextView = TextView(this).apply {
        this.text = text
        textSize = if (bold) 17f else 16f
        setPadding(16, 14, 16, 14)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    /**
     * Purpose: Open the timestamp editor for one record.
     * Inputs: recordId - SQLite primary key.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: Internal Activity launch failures are not expected because the target is declared in the manifest.
     */
    private fun openEdit(recordId: Long) {
        startActivity(Intent(this, AdminEditActivity::class.java).apply {
            putExtra(AdminEditActivity.EXTRA_RECORD_ID, recordId)
        })
    }

    /**
     * Purpose: Perform the admin-list Sign Out action by overwriting the row's sign-out time with the current time.
     * Inputs: recordId - SQLite key; button - pressed button used to prevent double taps.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: Database failures are logged/shown; successful updates queue SMB export and refresh after four seconds.
     */
    private fun adminSignOut(recordId: Long, button: Button) {
        button.isEnabled = false
        try {
            val changed = app.database.signOut(recordId, TimeUtils.nowTimestamp(), auditType = "sign-out")
            if (!changed) {
                showMessage("Record not found.")
                button.isEnabled = true
                return
            }
            app.csvExporter.exportCurrentYearAsync()
            showMessage("Successfully signed out.")
            Handler(Looper.getMainLooper()).postDelayed({
                if (!isFinishing && !isDestroyed) loadTable()
            }, 4000L)
        } catch (e: Exception) {
            app.logger.error("ADMIN_SIGN_OUT_UI_FAILED", "Admin sign-out failed for id=$recordId", e)
            showMessage("Sign out failed.")
            button.isEnabled = true
        }
    }

    /**
     * Purpose: Show a red status/error message above the admin table.
     * Inputs: message - text to display.
     * Optional inputs: None.
     * Returns: Unit.
     * Error handling: No expected errors.
     */
    private fun showMessage(message: String) {
        messageText.text = message
        messageText.visibility = View.VISIBLE
    }
}
