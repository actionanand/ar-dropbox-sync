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
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import java.time.ZonedDateTime
import java.time.format.TextStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.actionanand.ar.dropboxsync.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private enum class PasswordAction { SET, UPDATE, CHANGE, RESTORE }

/** Use this panel or assemble the individual components with host navigation and theming. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DropboxSyncPanel(
    sync: DropboxSync<*>,
    activity: Activity,
    modifier: Modifier = Modifier,
    label: @Composable (Int) -> String = { stringResource(it) },
    errorLabel: (SyncError) -> String = { it.name.lowercase(Locale.ROOT).replace('_', ' ') },
    onRestore: (RestoreReport) -> Unit = {},
    showEnableControl: Boolean = true,
) {
    val state by sync.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var disconnect by remember { mutableStateOf(false) }
    var schedule by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var keepLocal by remember { mutableStateOf<ConflictTicket?>(null) }
    var passwordAction by remember { mutableStateOf<PasswordAction?>(null) }
    var selected by remember { mutableStateOf<BackupFile?>(null) }
    var hiddenTicket by remember { mutableStateOf<String?>(null) }
    var advanced by remember { mutableStateOf(false) }
    var listed by remember(state.connection) { mutableStateOf(false) }

    LaunchedEffect(state.enabled, state.connection.status, state.password) {
        if (sync.config.passwordProtectionEnabled && state.enabled &&
            state.connection.status == ConnectionStatus.VERIFIED && state.password == PasswordStatus.NOT_CONFIGURED &&
            passwordAction == null) passwordAction = PasswordAction.SET
    }

    fun inspect(file: BackupFile) {
        selected = file
        scope.launch {
            val result = sync.previewRestore(file)
            if (result is SyncResult.Failure && result.error == SyncError.PASSWORD_REQUIRED) {
                passwordAction = PasswordAction.RESTORE
            }
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = description })
            }

            if (state.connection.status == ConnectionStatus.VERIFIED) {
                val status = when {
                    state.busy -> R.string.ar_dropbox_progress
                    state.diagnostic != null -> R.string.ar_dropbox_status_failed
                    state.change?.decision == SyncDecision.CONFLICT -> R.string.ar_dropbox_conflict
                    state.change?.decision == SyncDecision.RESTORE_AVAILABLE -> R.string.ar_dropbox_restore_available
                    state.change?.decision == SyncDecision.CURRENT && state.change?.remote == null && !state.localDirty -> R.string.ar_dropbox_status_no_backup
                    state.change?.decision == SyncDecision.CURRENT && !state.localDirty -> R.string.ar_dropbox_status_current
                    state.localDirty -> R.string.ar_dropbox_local_changes
                    else -> R.string.ar_dropbox_status_unchecked
                }
                Text(label(status), style = MaterialTheme.typography.titleMedium)
                val small = MaterialTheme.typography.bodySmall
                Text(label(R.string.ar_dropbox_last_success) + ": " +
                    (state.lastSuccessAt?.let(::displayTime) ?: label(R.string.ar_dropbox_never)), style = small)
                state.lastAttemptAt?.let { Text(label(R.string.ar_dropbox_last_attempt) + ": " + displayTime(it), style = small) }
                state.lastRestoredAt?.let { Text(label(R.string.ar_dropbox_last_restored) + ": " + displayTime(it), style = small) }
                Text(label(R.string.ar_dropbox_backup_mode), fontWeight = FontWeight.SemiBold)
                val timeText = state.schedule.time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
                val dayText = state.schedule.weekday.getDisplayName(TextStyle.FULL, Locale.getDefault())
                val next = SyncPolicy.nextWindow(state.schedule, ZonedDateTime.now())
                for (frequency in BackupFrequency.entries) {
                    val chosen = state.schedule.frequency == frequency
                    Row(Modifier.fillMaxWidth().selectable(selected = chosen, enabled = !state.busy,
                        role = Role.RadioButton, onClick = { scope.launch { sync.setSchedule(state.schedule.copy(frequency = frequency)) } }),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = chosen, onClick = null, enabled = !state.busy)
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text(label(frequency.resource()))
                            Text(when (frequency) {
                                BackupFrequency.OFF -> label(R.string.ar_dropbox_off_help)
                                BackupFrequency.MANUAL -> label(R.string.ar_dropbox_manual_help)
                                BackupFrequency.DAILY -> label(R.string.ar_dropbox_daily_help).format(timeText)
                                BackupFrequency.WEEKLY -> label(R.string.ar_dropbox_weekly_help).format(dayText, timeText)
                            }, style = small)
                            if (chosen && next != null) Text(label(R.string.ar_dropbox_next_backup) + ": " +
                                displayTime(next.toInstant().toEpochMilli()), style = small)
                        }
                    }
                }
                if (next != null) Text(label(R.string.ar_dropbox_schedule_help), style = small)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ scope.launch { sync.syncNow() } },
                        enabled = !state.busy && state.schedule.frequency != BackupFrequency.OFF) {
                        Text(label(R.string.ar_dropbox_sync))
                    }
                    OutlinedButton({ disconnect = true }, enabled = !state.busy) {
                        Text(label(R.string.ar_dropbox_disconnect))
                    }
                }
                TextButton({ schedule = true }, enabled = !state.busy) {
                    Text(label(R.string.ar_dropbox_schedule_settings))
                }
                if (sync.config.passwordProtectionEnabled) {
                    val action = when (state.password) {
                        PasswordStatus.NOT_CONFIGURED -> PasswordAction.SET
                        PasswordStatus.REQUIRED -> PasswordAction.UPDATE
                        PasswordStatus.READY -> PasswordAction.CHANGE
                        else -> null
                    }
                    if (action != null) TextButton({ passwordAction = action }, enabled = !state.busy) {
                        Text(label(action.passwordTitle()))
                    }
                    if (state.password == PasswordStatus.ENCRYPTION_PENDING) Text(label(R.string.ar_dropbox_encryption_pending))
                    if (state.password == PasswordStatus.ROTATION_PENDING) Text(label(R.string.ar_dropbox_rotation_pending))
                }
                TextButton({ listed = true; scope.launch { sync.listBackups() } }, enabled = !state.busy) {
                    Text(label(R.string.ar_dropbox_list))
                }
                if (listed) DropboxBackupList(state.backups, state.busy, ::inspect, label)
                TextButton({ advanced = !advanced }) {
                    Text(label(if (advanced) R.string.ar_dropbox_hide_advanced else R.string.ar_dropbox_advanced))
                }
                if (advanced) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton({ scope.launch { sync.manualBackup() } },
                            enabled = !state.busy && state.schedule.frequency != BackupFrequency.OFF) {
                            Text(label(R.string.ar_dropbox_backup))
                        }
                        TextButton({ scope.launch { sync.checkForChanges() } }, enabled = !state.busy) {
                            Text(label(R.string.ar_dropbox_check))
                        }
                        TextButton({ scope.launch { sync.connect(activity) } }, enabled = !state.busy) {
                            Text(label(R.string.ar_dropbox_switch))
                        }
                    }
                }
                state.change?.let { change ->
                    if (change.decision == SyncDecision.CONFLICT || change.decision == SyncDecision.RESTORE_AVAILABLE) {
                        Text(label(if (change.decision == SyncDecision.CONFLICT) R.string.ar_dropbox_conflict
                            else R.string.ar_dropbox_restore_available))
                        change.conflictDetails?.let { Text(it.summary) }
                        change.remote?.let { file ->
                            TextButton({ inspect(file) }, enabled = !state.busy) { Text(label(R.string.ar_dropbox_restore)) }
                            change.conflict?.let { conflict ->
                                TextButton({ keepLocal = conflict }, enabled = !state.busy) {
                                    Text(label(R.string.ar_dropbox_keep_local))
                                }
                            }
                        }
                    }
                }
                state.lastRestore?.let { Text(it.summary) }
            }
        }
        state.diagnostic?.let {
            Text(errorLabel(it.error), color = MaterialTheme.colorScheme.error)
            if (state.enabled && it.error == SyncError.PENDING_UPLOAD) {
                TextButton({ pending = true }) { Text(label(R.string.ar_dropbox_pending)) }
            } else if (state.enabled && it.error in setOf(SyncError.NETWORK, SyncError.RATE_LIMITED)) {
                TextButton({ scope.launch { sync.refreshConnection(); sync.syncNow() } }) {
                    Text(label(R.string.ar_dropbox_retry))
                }
            }
        }
    }

    if (disconnect) Confirm(label(R.string.ar_dropbox_disconnect_confirm), label(R.string.ar_dropbox_disconnect),
        { disconnect = false }, { disconnect = false; scope.launch { sync.disconnect() } }, label)
    if (pending) Confirm(label(R.string.ar_dropbox_pending_confirm), label(R.string.ar_dropbox_save),
        { pending = false }, { pending = false; scope.launch { sync.abandonPendingUpload() } }, label)
    keepLocal?.let { conflict ->
        Confirm(label(R.string.ar_dropbox_keep_local_confirm), label(R.string.ar_dropbox_keep_local),
            { keepLocal = null }, { keepLocal = null; scope.launch { sync.keepLocal(conflict) } }, label)
    }
    if (schedule) DropboxScheduleDialog(state.schedule, { schedule = false }, {
        schedule = false
        scope.launch { sync.setSchedule(it) }
    }, label)
    val ticket = state.restore
    if (ticket != null && hiddenTicket != ticket.id && passwordAction == null) {
        DropboxRestoreDialog(ticket, { hiddenTicket = ticket.id }, { mode ->
            hiddenTicket = ticket.id
            scope.launch {
                val result = sync.restore(ticket, mode)
                if (result is SyncResult.Success) onRestore(result.value)
            }
        }, label)
    }
    passwordAction?.let { action ->
        DropboxPasswordDialog(
            title = label(action.passwordTitle()),
            confirmPassword = action != PasswordAction.RESTORE,
            oldPassword = action == PasswordAction.CHANGE,
            onDismiss = { passwordAction = null },
            onSubmit = { old, value, confirmation ->
                passwordAction = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        when (action) {
                            PasswordAction.SET, PasswordAction.UPDATE -> sync.setBackupPassword(value, confirmation)
                            PasswordAction.CHANGE -> sync.changeBackupPassword(old, value, confirmation)
                            PasswordAction.RESTORE -> selected?.let { file ->
                                val result = sync.previewRestore(file, value)
                                if (result is SyncResult.Failure && result.error == SyncError.INCORRECT_PASSWORD_OR_TAMPERED) {
                                    passwordAction = PasswordAction.RESTORE
                                }
                            }
                        }
                    } finally {
                        old.fill('\u0000')
                        value.fill('\u0000')
                        confirmation.fill('\u0000')
                    }
                }
            },
            label = label,
            minimumPasswordLength = sync.config.minimumPasswordLength,
        )
    }
}

private fun PasswordAction.passwordTitle() = when (this) {
    PasswordAction.SET -> R.string.ar_dropbox_set_password
    PasswordAction.UPDATE -> R.string.ar_dropbox_update_password
    PasswordAction.CHANGE -> R.string.ar_dropbox_change_password
    PasswordAction.RESTORE -> R.string.ar_dropbox_restore_password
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
    var shown by remember(backups) { mutableIntStateOf(25) }
    if (backups.isEmpty()) Text(label(R.string.ar_dropbox_no_backups))
    for (file in backups.take(shown)) {
        TextButton({ onSelect(file) }, enabled = !busy) {
            Text(displayTime(file.modifiedAtMillis) + " · " + file.path.substringAfterLast('/'))
        }
    }
    if (shown < backups.size) {
        TextButton({ shown += 25 }) { Text(label(R.string.ar_dropbox_show_more)) }
    }
}

@Composable
fun DropboxRestoreDialog(
    ticket: RestoreTicket,
    onDismiss: () -> Unit,
    onConfirm: (RestoreMode) -> Unit,
    label: @Composable (Int) -> String = { stringResource(it) },
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_restore)) },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                Text(ticket.preview.summary)
                ticket.preview.details.forEach { Text(it) }
            }
        },
        confirmButton = {
            Column {
                if (ticket.preview.canMerge) TextButton({ onConfirm(RestoreMode.MERGE) }) { Text(label(R.string.ar_dropbox_merge)) }
                TextButton({ onConfirm(RestoreMode.REPLACE) }) { Text(label(R.string.ar_dropbox_replace)) }
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
    )
}

@Composable
private fun Confirm(title: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit, label: @Composable (Int) -> String) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        confirmButton = { TextButton(onConfirm) { Text(action) } },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } })
}

private fun displayTime(millis: Long): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

internal fun BackupFrequency.resource() = when (this) {
    BackupFrequency.OFF -> R.string.ar_dropbox_frequency_off
    BackupFrequency.MANUAL -> R.string.ar_dropbox_frequency_manual
    BackupFrequency.DAILY -> R.string.ar_dropbox_frequency_daily
    BackupFrequency.WEEKLY -> R.string.ar_dropbox_frequency_weekly
}
