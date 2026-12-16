package com.actionanand.ar.dropboxsync.compose

import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import java.time.ZonedDateTime
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sync
import android.text.format.Formatter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.actionanand.ar.dropboxsync.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class PasswordAction { SET, UPDATE, CHANGE, RESTORE, RESET }

/** Use this panel or assemble the individual components with host navigation and theming. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DropboxSyncPanel(
    sync: DropboxSync<*>,
    activity: Activity,
    modifier: Modifier = Modifier,
    label: @Composable (Int) -> String = { stringResource(it) },
    errorLabel: ((SyncError) -> String?)? = null,
    onRestore: (RestoreReport) -> Unit = {},
    showEnableControl: Boolean = true,
) {
    val hostContext = LocalContext.current
    val hostConfiguration = LocalConfiguration.current
    val config = sync.config
    val localized = remember(hostContext, hostConfiguration, config) {
        DropboxUiLocale.localizedContext(hostContext, config, hostConfiguration)
    }
    CompositionLocalProvider(
        // Dialogs and dropdown windows need the real host Context and its window services.
        LocalResources provides localized.resources,
        LocalConfiguration provides localized.resources.configuration,
        LocalLayoutDirection provides if (localized.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL)
            LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        DropboxSyncPanelContent(sync, activity, modifier, label, errorLabel, onRestore, showEnableControl)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DropboxSyncPanelContent(
    sync: DropboxSync<*>,
    activity: Activity,
    modifier: Modifier,
    label: @Composable (Int) -> String,
    errorLabel: ((SyncError) -> String?)?,
    onRestore: (RestoreReport) -> Unit,
    showEnableControl: Boolean,
) {
    val state by sync.state.collectAsStateWithLifecycle()
    val resetPending by sync.passwordResetPending.collectAsStateWithLifecycle()
    val transfer by sync.transferProgress.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var disconnect by remember { mutableStateOf(false) }
    var schedule by remember(state.connection, state.enabled) { mutableStateOf<BackupSchedule?>(null) }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var explicitSync by remember { mutableStateOf(false) }
    var visibleTicketId by remember { mutableStateOf<String?>(null) }
    var restoreNotice by remember { mutableStateOf<RestoreReport?>(null) }
    var pending by remember(resetPending) { mutableStateOf(false) }
    var keepLocal by remember(resetPending) { mutableStateOf<ConflictTicket?>(null) }
    var passwordAction by remember(state.connection, state.enabled) { mutableStateOf<PasswordAction?>(null) }
    var syncAfterUnlock by remember(state.connection, state.enabled) { mutableStateOf<Boolean?>(null) }
    var passwordSubmitting by remember { mutableStateOf(false) }
    var passwordFailure by remember(passwordAction) { mutableStateOf<SyncError?>(null) }
    var restoreInitialFailure by remember { mutableStateOf<SyncError?>(null) }
    var resetReview by remember(state.connection, state.enabled) { mutableStateOf<PasswordResetReview?>(null) }
    var confirmedReset by remember(state.connection, state.enabled) { mutableStateOf<PasswordResetReview?>(null) }
    var selected by remember(state.connection, state.enabled, resetPending) { mutableStateOf<BackupFile?>(null) }
    var advanced by remember { mutableStateOf(false) }
    var listed by remember(state.connection, state.enabled, resetPending) { mutableStateOf(false) }
    var pendingSelection by remember(state.connection, state.enabled, resetPending) { mutableStateOf<BackupFile?>(null) }

    suspend fun openPasswordPrompt(forceAfterUnlock: Boolean? = null) {
        sync.checkForChanges()
        passwordAction = when (sync.state.value.password) {
            PasswordStatus.NOT_CONFIGURED -> PasswordAction.SET
            PasswordStatus.REQUIRED -> PasswordAction.UPDATE
            else -> null
        }
        syncAfterUnlock = forceAfterUnlock.takeIf { passwordAction != null }
    }

    suspend fun prepareReview(file: BackupFile, verifiedPassword: CharArray? = null) {
        selected = file
        visibleTicketId = null
        val connection = sync.state.value.connection
        when (val result = sync.previewRestore(file, verifiedPassword)) {
            is SyncResult.Success -> if (selected == file && sync.state.value.connection == connection) visibleTicketId = result.value.id
            is SyncResult.Failure -> if (selected == file && sync.state.value.connection == connection &&
                result.error in restorePasswordErrors) {
                passwordAction = PasswordAction.RESTORE
                restoreInitialFailure = result.error.takeIf { it == SyncError.INCORRECT_PASSWORD_OR_TAMPERED }
            }
        }
    }

    fun inspect(file: BackupFile) {
        scope.launch { prepareReview(file) }
    }

    suspend fun presentSyncReview(check: ChangeCheck?, password: CharArray?) {
        if (check?.decision == SyncDecision.RESTORE_AVAILABLE || check?.decision == SyncDecision.CONFLICT) {
            check.remote?.let { file ->
                if (check.decision == SyncDecision.RESTORE_AVAILABLE) sync.claimAutomaticRestoreOffer(file)
                prepareReview(file, password)
            }
        }
    }

    suspend fun performExplicitSync(force: Boolean, allowPrompt: Boolean, previewPassword: CharArray? = null) {
        val result = if (force) sync.manualBackup() else sync.syncNow()
        if (result is SyncResult.Success) {
            presentSyncReview(result.value.check, previewPassword)
        } else if (allowPrompt && result is SyncResult.Failure && sync.config.passwordProtectionEnabled &&
            result.error in setOf(SyncError.SETUP_REQUIRED, SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED)) {
            openPasswordPrompt(force)
        }
    }

    fun requestSync(force: Boolean = false) {
        if (explicitSync || passwordSubmitting || passwordAction != null || resetPending ||
            sync.state.value.schedule.frequency == BackupFrequency.OFF) return
        explicitSync = true
        scope.launch {
            try {
                if (sync.config.passwordProtectionEnabled && sync.state.value.password in
                    setOf(PasswordStatus.NOT_CONFIGURED, PasswordStatus.REQUIRED)) {
                    openPasswordPrompt(force)
                    if (passwordAction != null) return@launch
                }
                performExplicitSync(force, allowPrompt = true)
            } finally { explicitSync = false }
        }
    }

    fun reviewReset() {
        passwordAction = null
        syncAfterUnlock = null
        scope.launch {
            val result = sync.reviewPasswordReset()
            if (result is SyncResult.Success) resetReview = result.value
        }
    }

    // On connection, discover existing backups without uploading, even in OFF mode.
    LaunchedEffect(state.enabled, state.connection.status, state.connection.accountName, resetPending) {
        if (state.enabled && state.connection.status == ConnectionStatus.VERIFIED && !resetPending) sync.checkForChanges()
    }
    val review = state.change?.takeIf { !resetPending &&
        (it.decision == SyncDecision.RESTORE_AVAILABLE || it.decision == SyncDecision.CONFLICT) }
    LaunchedEffect(review?.remote, review?.decision, state.busy, explicitSync, passwordAction, schedule, pendingSelection) {
        val file = review?.remote ?: return@LaunchedEffect
        if (review?.decision == SyncDecision.RESTORE_AVAILABLE && !explicitSync && !state.busy &&
            state.diagnostic == null && passwordAction == null && schedule == null && pendingSelection == null &&
            sync.claimAutomaticRestoreOffer(file)) {
            // Launch in the panel scope so the busy-state transition does not cancel the preview.
            inspect(file)
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showEnableControl && sync.config.enabled) {
            TextButton(onClick = { scope.launch { sync.setEnabled(!state.enabled) } }, enabled = !state.busy) {
                Text(label(if (state.enabled) R.string.ar_dropbox_enabled else R.string.ar_dropbox_enable))
            }
        } else if (!state.enabled) Text(label(R.string.ar_dropbox_disabled))

        if (state.enabled) {
            if (state.connection.status == ConnectionStatus.VERIFIED) {
                Text(label(R.string.ar_dropbox_account_connected) + " " +
                    (state.connection.accountName ?: label(R.string.ar_dropbox_unknown_account)))
            } else {
                DropboxConnectionControls(state.connection, state.busy, { scope.launch { sync.connect(activity) } },
                    { disconnect = true }, label)
            }

            if (state.busy) {
                val description = label(R.string.ar_dropbox_progress)
                val modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
                val activeTransfer = transfer
                if (activeTransfer != null && activeTransfer.totalBytes > 0) {
                    val fraction = (activeTransfer.bytesTransferred.toDouble() / activeTransfer.totalBytes)
                        .coerceIn(0.0, 1.0).toFloat()
                    LinearProgressIndicator(progress = { fraction }, modifier = modifier)
                    if (state.stage == SyncStage.UPLOADING || state.stage == SyncStage.DOWNLOADING) {
                        TextButton(sync::cancelActiveTransfer) { Text(label(R.string.ar_dropbox_cancel)) }
                    }
                } else if (resetPending) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        DropboxTwoRingLoader()
                        Text(label(state.stage.passwordProgress(reset = true)))
                    }
                } else LinearProgressIndicator(modifier)
            }

            if (state.connection.status == ConnectionStatus.VERIFIED) {
                val passwordNeeded = sync.config.passwordProtectionEnabled &&
                    state.password in setOf(PasswordStatus.NOT_CONFIGURED, PasswordStatus.REQUIRED)
                val status = when {
                    state.busy -> R.string.ar_dropbox_progress
                    resetPending -> R.string.ar_dropbox_reset_pending
                    passwordNeeded -> R.string.ar_dropbox_password_required_status
                    state.diagnostic?.stage == SyncStage.RETENTION && state.change?.decision == SyncDecision.CURRENT -> R.string.ar_dropbox_status_current
                    state.diagnostic != null -> R.string.ar_dropbox_status_failed
                    state.change?.decision == SyncDecision.CONFLICT -> R.string.ar_dropbox_conflict
                    state.change?.decision == SyncDecision.RESTORE_AVAILABLE -> R.string.ar_dropbox_restore_available
                    state.change?.decision == SyncDecision.CURRENT && state.change?.remote == null && !state.localDirty -> R.string.ar_dropbox_status_no_backup
                    state.change?.decision == SyncDecision.CURRENT && !state.localDirty -> R.string.ar_dropbox_status_current
                    state.localDirty -> R.string.ar_dropbox_local_changes
                    else -> R.string.ar_dropbox_status_unchecked
                }
                Text(label(status), style = MaterialTheme.typography.titleMedium)
                if (resetPending) {
                    TextButton({ scope.launch { sync.resumePasswordReset() } }, enabled = !state.busy) {
                        Text(label(R.string.ar_dropbox_reset_resume))
                    }
                    TextButton(::reviewReset, enabled = !state.busy) { Text(label(R.string.ar_dropbox_reset_review)) }
                } else if (passwordNeeded) {
                    val action = if (state.password == PasswordStatus.REQUIRED) PasswordAction.UPDATE else PasswordAction.SET
                    TextButton({ scope.launch { openPasswordPrompt() } }, enabled = !state.busy) {
                        Text(label(action.passwordTitle()))
                    }
                    if (action == PasswordAction.UPDATE) {
                        TextButton(::reviewReset, enabled = !state.busy) { Text(label(R.string.ar_dropbox_forgot_password)) }
                    }
                }
                review?.remote?.let { file ->
                    TextButton({ inspect(file) }, enabled = !state.busy) { Text(label(R.string.ar_dropbox_restore)) }
                    review.conflict?.let { conflict -> TextButton({ keepLocal = conflict }, enabled = !state.busy) { Text(label(R.string.ar_dropbox_keep_local)) } }
                }
                state.diagnostic?.takeUnless { passwordNeeded && it.error in setOf(SyncError.SETUP_REQUIRED, SyncError.PASSWORD_REQUIRED) }?.let {
                    val message = when {
                        resetPending && it.error == SyncError.REMOTE_CHANGED -> label(R.string.ar_dropbox_reset_changed)
                        resetPending && it.error == SyncError.NETWORK -> label(R.string.ar_dropbox_reset_failed)
                        !resetPending && it.stage == SyncStage.RETENTION -> label(R.string.ar_dropbox_retention_incomplete)
                        else -> errorLabel?.invoke(it.error) ?: label(it.error.resource())
                    }
                    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                val small = MaterialTheme.typography.bodySmall
                Text(label(R.string.ar_dropbox_last_success) + ": " +
                    (state.lastSuccessAt?.let { displayTime(it, locale) } ?: label(R.string.ar_dropbox_never)), style = small)
                state.lastAttemptAt?.let { Text(label(R.string.ar_dropbox_last_attempt) + ": " + displayTime(it, locale), style = small) }
                state.lastRestoredAt?.let { Text(label(R.string.ar_dropbox_last_restored) + ": " + displayTime(it, locale), style = small) }
                Text(label(R.string.ar_dropbox_backup_mode), fontWeight = FontWeight.SemiBold)
                val timeText = state.schedule.time.format(DateTimeFormatter.ofPattern("h:mm a", locale))
                val dayText = label(state.schedule.weekday.resource(short = false))
                val next = SyncPolicy.nextWindow(state.schedule, ZonedDateTime.now())
                Column(Modifier.selectableGroup()) {
                for (frequency in BackupFrequency.entries) {
                    val chosen = state.schedule.frequency == frequency
                    Row(Modifier.fillMaxWidth().selectable(selected = chosen, enabled = !state.busy,
                        role = Role.RadioButton, onClick = { scope.launch { sync.setSchedule(state.schedule.copy(frequency = frequency)) } }),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = chosen, onClick = null, enabled = !state.busy, modifier = Modifier.padding(end = 12.dp))
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text(label(frequency.resource()))
                            Text(when (frequency) {
                                BackupFrequency.OFF -> label(R.string.ar_dropbox_off_help)
                                BackupFrequency.MANUAL -> label(R.string.ar_dropbox_manual_help)
                                BackupFrequency.DAILY -> String.format(locale, label(R.string.ar_dropbox_daily_help), timeText)
                                BackupFrequency.WEEKLY -> String.format(locale, label(R.string.ar_dropbox_weekly_help), dayText, timeText)
                            }, style = small)
                            if (chosen && next != null) Text(label(R.string.ar_dropbox_next_backup) + ": " +
                                displayTime(next.toInstant().toEpochMilli(), locale), style = small)
                        }
                        if (frequency == BackupFrequency.DAILY || frequency == BackupFrequency.WEEKLY) {
                            val description = label(R.string.ar_dropbox_sync)
                            IconButton({ requestSync() },
                                enabled = !state.busy && !explicitSync && !resetPending && state.schedule.frequency != BackupFrequency.OFF,
                                modifier = Modifier.semantics { contentDescription = description }) {
                                if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Filled.Sync, contentDescription = null)
                            }
                        }
                    }
                    if (frequency == BackupFrequency.WEEKLY && chosen) {
                        Column(Modifier.padding(start = 32.dp, bottom = 6.dp)) {
                            Text(label(R.string.ar_dropbox_weekday), style = MaterialTheme.typography.labelMedium)
                            WeekdaySelector(state.schedule.weekday, locale, !state.busy, label) { day ->
                                scope.launch { sync.setSchedule(state.schedule.copy(weekday = day)) }
                            }
                        }
                    }
                }
                }
                if (next != null) Text(label(R.string.ar_dropbox_schedule_help), style = small)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ requestSync() },
                        enabled = !state.busy && !explicitSync && !resetPending && state.schedule.frequency != BackupFrequency.OFF) {
                        Text(label(R.string.ar_dropbox_sync))
                    }
                    OutlinedButton({ disconnect = true }, enabled = !state.busy) {
                        Text(label(R.string.ar_dropbox_disconnect))
                    }
                }
                // Require password setup/unlock before opening the advanced settings dialog.
                // Keep the saved schedule and the explicit Sync Now setup path available.
                TextButton({ schedule = state.schedule }, enabled = !state.busy && !passwordNeeded &&
                    !explicitSync && !resetPending && !passwordSubmitting && passwordAction == null) {
                    Text(label(R.string.ar_dropbox_schedule_settings))
                }
                BackupPreferenceControls(sync, state.busy, label)
                if (sync.config.passwordProtectionEnabled && !resetPending) {
                    if (state.password == PasswordStatus.READY) TextButton({ passwordAction = PasswordAction.CHANGE }, enabled = !state.busy) {
                        Text(label(PasswordAction.CHANGE.passwordTitle()))
                    }
                    if (state.password == PasswordStatus.ENCRYPTION_PENDING) Text(label(R.string.ar_dropbox_encryption_pending))
                    if (state.password == PasswordStatus.ROTATION_PENDING) Text(label(R.string.ar_dropbox_rotation_pending))
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!resetPending) {
                        TextButton({
                            listed = !listed
                            if (listed) scope.launch { sync.listBackups() }
                            else pendingSelection = null
                        }, enabled = listed || !state.busy) {
                            Text(label(if (listed) R.string.ar_dropbox_hide_backups else R.string.ar_dropbox_list))
                        }
                    }
                    TextButton({ advanced = !advanced }) {
                        Text(label(if (advanced) R.string.ar_dropbox_hide_advanced else R.string.ar_dropbox_advanced))
                    }
                }
                if (listed) {
                    if (state.backupListStale) {
                        Text(label(R.string.ar_dropbox_backup_list_stale), style = small,
                            color = MaterialTheme.colorScheme.error)
                        TextButton({ scope.launch { sync.listBackups() } }, enabled = !state.busy) {
                            Text(label(R.string.ar_dropbox_refresh_backups))
                        }
                    }
                    if (!state.backupListStale || state.backups.isNotEmpty()) {
                        DropboxBackupList(state.backups, state.busy || state.backupListStale,
                            { file -> pendingSelection = file }, label)
                    }
                }
                if (advanced) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!resetPending) {
                            OutlinedButton({ requestSync(force = true) },
                                enabled = !state.busy && !explicitSync && state.schedule.frequency != BackupFrequency.OFF) {
                                Text(label(R.string.ar_dropbox_backup))
                            }
                            TextButton({ scope.launch { sync.checkForChanges() } }, enabled = !state.busy) {
                                Text(label(R.string.ar_dropbox_check))
                            }
                        }
                        TextButton({ scope.launch { sync.connect(activity) } }, enabled = !state.busy) {
                            Text(label(R.string.ar_dropbox_switch))
                        }
                    }
                }
            }
        }
        state.diagnostic?.let {
            if (state.connection.status != ConnectionStatus.VERIFIED) Text(errorLabel?.invoke(it.error) ?: label(it.error.resource()), color = MaterialTheme.colorScheme.error)
            if (!resetPending && state.enabled && it.error == SyncError.PENDING_UPLOAD) {
                TextButton({ pending = true }) { Text(label(R.string.ar_dropbox_pending)) }
            } else if (!resetPending && state.enabled && it.error in setOf(SyncError.NETWORK, SyncError.RATE_LIMITED)) {
                TextButton({ scope.launch { sync.refreshConnection(); sync.syncNow() } }) {
                    Text(label(R.string.ar_dropbox_retry))
                }
            }
        }
    }

    pendingSelection?.let { file ->
        DropboxBackupSelectionDialog(file, { pendingSelection = null }, {
            pendingSelection = null
            if (!sync.state.value.busy && !sync.state.value.backupListStale &&
                file in sync.state.value.backups && sync.state.value.connection == state.connection) inspect(file)
        }, label, enabled = !state.busy && !state.backupListStale && file in state.backups)
    }
    if (disconnect) Confirm(label(R.string.ar_dropbox_disconnect_confirm), label(R.string.ar_dropbox_disconnect),
        { disconnect = false }, { disconnect = false; scope.launch { sync.disconnect() } }, label)
    if (pending) Confirm(label(R.string.ar_dropbox_pending_confirm), label(R.string.ar_dropbox_save),
        { pending = false }, { pending = false; scope.launch { sync.abandonPendingUpload() } }, label)
    keepLocal?.let { conflict ->
        Confirm(label(R.string.ar_dropbox_keep_local_confirm), label(R.string.ar_dropbox_keep_local),
            { keepLocal = null }, { keepLocal = null; scope.launch { sync.keepLocal(conflict) } }, label)
    }
    schedule?.let { initial -> DropboxScheduleDialog(initial, { schedule = null }, {
        schedule = null
        scope.launch { sync.setSchedule(it) }
    }, label) }
    val ticket = state.restore
    if (ticket != null && visibleTicketId == ticket.id && passwordAction == null && !resetPending) {
        DropboxRestoreDialog(ticket, {
            visibleTicketId = null
            scope.launch { sync.dismissRestore(ticket) }
        }, { mode ->
            visibleTicketId = null
            scope.launch {
                val result = sync.restore(ticket, mode)
                if (result is SyncResult.Success) { restoreNotice = result.value; onRestore(result.value) }
            }
        }, label, title = label(if (state.change?.decision == SyncDecision.RESTORE_AVAILABLE)
            R.string.ar_dropbox_restore_available else R.string.ar_dropbox_restore))
    }
    restoreNotice?.let { report ->
        AlertDialog(onDismissRequest = { restoreNotice = null }, title = { Text(label(R.string.ar_dropbox_restore_complete)) },
            text = { Column { Text(report.summary); if (report.syncBaselineRecorded == false) Text(label(R.string.ar_dropbox_restore_followup)) } },
            confirmButton = { TextButton({ restoreNotice = null }) { Text(label(R.string.ar_dropbox_ok)) } })
    }
    resetReview?.let { reviewed ->
        AlertDialog(
            onDismissRequest = { resetReview = null },
            title = { Text(label(R.string.ar_dropbox_reset_title)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(reviewed.accountName)
                    if (reviewed.files.isNotEmpty()) {
                        Text(label(R.string.ar_dropbox_reset_warning), color = MaterialTheme.colorScheme.error)
                    }
                    Text(label(when {
                        reviewed.files.isEmpty() && reviewed.willBackUpLocalData -> R.string.ar_dropbox_reset_no_files_backup
                        reviewed.files.isEmpty() -> R.string.ar_dropbox_reset_no_files_password
                        reviewed.willBackUpLocalData -> R.string.ar_dropbox_reset_keep_local
                        else -> R.string.ar_dropbox_reset_empty
                    }))
                    reviewed.files.forEach { Text(it.path.substringAfterLast('/')) }
                }
            },
            confirmButton = { TextButton({
                resetReview = null
                if (resetPending) scope.launch { sync.confirmPasswordReset(reviewed) }
                else {
                    confirmedReset = reviewed
                    passwordAction = PasswordAction.RESET
                }
            }, enabled = !state.busy) {
                Text(label(if (resetPending) R.string.ar_dropbox_reset_confirm else R.string.ar_dropbox_reset_continue))
            } },
            dismissButton = { TextButton({ resetReview = null }) { Text(label(R.string.ar_dropbox_cancel)) } },
        )
    }
    passwordAction?.let { action ->
        key(action) { DropboxPasswordDialogContent(
            title = label(action.passwordTitle()),
            confirmPassword = action in setOf(PasswordAction.SET, PasswordAction.CHANGE, PasswordAction.RESET),
            oldPassword = action == PasswordAction.CHANGE,
            onDismiss = {
                passwordAction = null; selected = null; restoreInitialFailure = null
                syncAfterUnlock = null; confirmedReset = null
            },
            onSubmit = { old, value, confirmation ->
                passwordSubmitting = true
                passwordFailure = null
                restoreInitialFailure = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val result = when (action) {
                            PasswordAction.SET -> sync.createBackupPassword(value, confirmation)
                            PasswordAction.UPDATE -> sync.unlockBackupPassword(value)
                            PasswordAction.CHANGE -> sync.changeBackupPassword(old, value, confirmation)
                            PasswordAction.RESET -> confirmedReset?.let { sync.confirmPasswordReset(it, value, confirmation) }
                            PasswordAction.RESTORE -> selected?.let { file ->
                                sync.previewRestore(file, value).also { if (it is SyncResult.Success) visibleTicketId = it.value.id }
                            }
                        }
                        if (action == PasswordAction.SET && result is SyncResult.Failure &&
                            result.error in setOf(SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED) &&
                            sync.state.value.password == PasswordStatus.REQUIRED) {
                            passwordAction = PasswordAction.UPDATE
                        } else if (action == PasswordAction.RESET && (result is SyncResult.Success || sync.passwordResetPending.value)) {
                            passwordAction = null
                            confirmedReset = null
                        } else if (result is SyncResult.Failure && !(action == PasswordAction.CHANGE &&
                                sync.state.value.password == PasswordStatus.ROTATION_PENDING) && !(action == PasswordAction.SET &&
                                sync.state.value.password == PasswordStatus.ENCRYPTION_PENDING)) {
                            if (action == PasswordAction.RESTORE && result.error !in restorePasswordErrors) {
                                passwordAction = null
                                selected = null
                            } else passwordFailure = result.error
                        } else {
                            val resume = syncAfterUnlock
                            syncAfterUnlock = null
                            // Password creation already runs the normal activation/sync path.
                            // Unlock only authenticates, so continue the exact requested operation once.
                            if (resume != null && result is SyncResult.Success &&
                                sync.state.value.schedule.frequency != BackupFrequency.OFF) {
                                when (action) {
                                    PasswordAction.UPDATE -> performExplicitSync(resume, allowPrompt = false, previewPassword = value)
                                    PasswordAction.SET -> presentSyncReview(sync.state.value.change, value)
                                    else -> Unit
                                }
                            }
                            if (passwordAction == action) passwordAction = null
                        }
                    } finally {
                        passwordSubmitting = false
                        old.fill('\u0000')
                        value.fill('\u0000')
                        confirmation.fill('\u0000')
                    }
                }
            },
            label = label,
            passwordPolicy = sync.passwordPolicy,
            weakPasswordTerms = sync.weakPasswordTerms,
            legacyMinimumLength = sync.config.minimumPasswordLength,
            submitting = state.busy || passwordSubmitting,
            submissionError = (passwordFailure ?: restoreInitialFailure.takeIf { action == PasswordAction.RESTORE })?.let {
                if (action == PasswordAction.RESET && it == SyncError.REMOTE_CHANGED) label(R.string.ar_dropbox_reset_changed)
                else errorLabel?.invoke(it) ?: label(it.resource())
            },
            progress = state.stage.passwordProgress(action == PasswordAction.RESET),
            onForgotPassword = if (sync.config.passwordProtectionEnabled &&
                action in setOf(PasswordAction.UPDATE, PasswordAction.RESTORE, PasswordAction.CHANGE)) ::reviewReset else null,
            reset = action == PasswordAction.RESET,
        ) }
    }
}

private val restorePasswordErrors = setOf(SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED)

private fun SyncStage.passwordProgress(reset: Boolean): Int = when (this) {
    SyncStage.UPLOADING -> R.string.ar_dropbox_password_uploading
    SyncStage.RETENTION -> if (reset) R.string.ar_dropbox_reset_removing else R.string.ar_dropbox_password_preparing
    SyncStage.VERIFYING -> R.string.ar_dropbox_password_preparing
    else -> R.string.ar_dropbox_password_validating
}

private fun PasswordAction.passwordTitle() = when (this) {
    PasswordAction.SET -> R.string.ar_dropbox_set_password
    PasswordAction.UPDATE -> R.string.ar_dropbox_unlock_password
    PasswordAction.CHANGE -> R.string.ar_dropbox_change_password
    PasswordAction.RESTORE -> R.string.ar_dropbox_restore_password
    PasswordAction.RESET -> R.string.ar_dropbox_reset_title
}

@Composable
fun DropboxConnectionControls(
    state: ConnectionState,
    busy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    val connected = state.status == ConnectionStatus.VERIFIED
    if (connected) Text(state.accountName ?: label(R.string.ar_dropbox_unknown_account))
    if (state.status == ConnectionStatus.AUTHORIZING) Text(label(R.string.ar_dropbox_authorizing))
    Button(onConnect, enabled = !busy && state.status != ConnectionStatus.AUTHORIZING) {
        Text(label(if (connected) R.string.ar_dropbox_switch else R.string.ar_dropbox_connect))
    }
    if (connected || state.status == ConnectionStatus.REAUTHORIZATION_REQUIRED) {
        TextButton(onDisconnect, enabled = !busy) { Text(label(R.string.ar_dropbox_disconnect)) }
    }
}

@Composable
fun DropboxBackupList(
    backups: List<BackupFile>,
    busy: Boolean,
    onSelect: (BackupFile) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val context = LocalContext.current
    val sorted = remember(backups) { backups.sortedByDescending { it.modifiedAtMillis } }
    var shown by remember(backups) { mutableIntStateOf(25) }
    if (sorted.isEmpty() && !busy) Text(label(R.string.ar_dropbox_no_backups))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (file in sorted.take(shown)) {
            val date = Instant.ofEpochMilli(file.modifiedAtMillis).atZone(ZoneId.systemDefault())
            OutlinedCard(onClick = { onSelect(file) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().testTag("ar-dropbox-backup-${file.id}")) {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(date.format(DateTimeFormatter.ofPattern("d MMM yyyy", locale)),
                            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(date.format(DateTimeFormatter.ofPattern("h:mm a", locale)),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(Formatter.formatShortFileSize(context, file.size),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (shown < sorted.size) {
            TextButton({ shown += 25 }) { Text(label(R.string.ar_dropbox_show_more)) }
        }
    }
}

/** Confirm selection before downloading or asking for the backup password. */
@Composable
fun DropboxBackupSelectionDialog(
    file: BackupFile,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
    enabled: Boolean = true,
) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_review_selected_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(displayTime(file.modifiedAtMillis, locale), fontWeight = FontWeight.Medium)
                Text(Formatter.formatShortFileSize(context, file.size))
                Text(label(R.string.ar_dropbox_review_selected_message))
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
        confirmButton = {
            TextButton(onConfirm, enabled = enabled) { Text(label(R.string.ar_dropbox_continue)) }
        },
    )
}

@Composable
fun DropboxRestoreDialog(
    ticket: RestoreTicket,
    onDismiss: () -> Unit,
    onConfirm: (RestoreMode) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
    title: String? = null,
) {
    val preview = ticket.preview
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title ?: label(R.string.ar_dropbox_restore_available)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (preview.summary.isNotBlank()) Text(preview.summary)
                preview.details.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                if (preview.canMerge && preview.canReplace) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ onConfirm(RestoreMode.MERGE) }) { Text(label(R.string.ar_dropbox_merge_short)) }
                        TextButton({ onConfirm(RestoreMode.REPLACE) }) { Text(label(R.string.ar_dropbox_replace_short)) }
                    }
                    TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (preview.canMerge) TextButton({ onConfirm(RestoreMode.MERGE) }) { Text(label(R.string.ar_dropbox_merge_short)) }
                        if (preview.canReplace) TextButton({ onConfirm(RestoreMode.REPLACE) }) { Text(label(R.string.ar_dropbox_replace_short)) }
                        TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) }
                    }
                }
            }
        },
    )
}

@Composable
private fun Confirm(title: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit, label: @Composable (Int) -> String) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        confirmButton = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (action == label(R.string.ar_dropbox_save)) {
                    TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) }
                    TextButton(onConfirm) { Text(action) }
                } else {
                    TextButton(onConfirm) { Text(action) }
                    TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) }
                }
            }
        })
}

private fun displayTime(millis: Long, locale: Locale): String = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", locale)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

private fun SyncError.resource() = when (this) {
    SyncError.NETWORK, SyncError.RATE_LIMITED -> R.string.ar_dropbox_error_network
    SyncError.AUTHORIZATION_REQUIRED, SyncError.DISCONNECTED, SyncError.AUTHORIZATION_CANCELLED -> R.string.ar_dropbox_error_auth
    SyncError.PERMISSION -> R.string.ar_dropbox_error_permission
    SyncError.QUOTA -> R.string.ar_dropbox_error_quota
    SyncError.TOO_LARGE -> R.string.ar_dropbox_error_size
    SyncError.STORAGE -> R.string.ar_dropbox_error_storage
    SyncError.INVALID_BACKUP, SyncError.UNSUPPORTED_ENCRYPTION -> R.string.ar_dropbox_error_invalid
    SyncError.LOCAL_CHANGED, SyncError.REMOTE_CHANGED, SyncError.INVALID_SELECTION -> R.string.ar_dropbox_error_changed
    SyncError.PASSWORD_REQUIRED, SyncError.SETUP_REQUIRED -> R.string.ar_dropbox_error_password
    SyncError.PASSWORD_POLICY -> R.string.ar_dropbox_error_policy
    SyncError.INCORRECT_PASSWORD_OR_TAMPERED -> R.string.ar_dropbox_error_wrong_password
    SyncError.PENDING_UPLOAD -> R.string.ar_dropbox_error_pending
    else -> R.string.ar_dropbox_error_generic
}

internal fun BackupFrequency.resource() = when (this) {
    BackupFrequency.OFF -> R.string.ar_dropbox_frequency_off
    BackupFrequency.MANUAL -> R.string.ar_dropbox_frequency_manual
    BackupFrequency.DAILY -> R.string.ar_dropbox_frequency_daily
    BackupFrequency.WEEKLY -> R.string.ar_dropbox_frequency_weekly
}
