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
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.saveable.rememberSaveable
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
    errorLabel: ((SyncError) -> String?)? = null,
    onRestore: (RestoreReport) -> Unit = {},
    showEnableControl: Boolean = true,
) {
    val hostContext = LocalContext.current
    val hostConfiguration = LocalConfiguration.current
    val primaryLocale = hostConfiguration.locales[0] ?: Locale.getDefault()
    val config = sync.config
    var fallback by remember(hostContext.applicationContext, config.storageNamespace) {
        mutableStateOf(DropboxUiLocale.savedFallback(hostContext, config))
    }
    val supportedHost = DropboxLanguage.fromTag(primaryLocale.toLanguageTag()) != null
    val localized = remember(hostContext, hostConfiguration, config, fallback) {
        DropboxUiLocale.localizedContext(hostContext, config, fallback)
    }
    val effective = config.resolveLanguage(primaryLocale.toLanguageTag(), fallback)
    CompositionLocalProvider(
        LocalContext provides localized,
        LocalConfiguration provides localized.resources.configuration,
        LocalLayoutDirection provides if (localized.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL)
            LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        DropboxSyncPanelContent(sync, activity, modifier, label, errorLabel, onRestore, showEnableControl,
            fallbackLanguage = effective.takeIf { !supportedHost && config.allowFallbackLanguageSelection },
            onFallbackLanguage = { selected ->
                DropboxUiLocale.setFallback(hostContext, config, selected)
                fallback = selected
            })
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
    fallbackLanguage: DropboxLanguage?,
    onFallbackLanguage: (DropboxLanguage?) -> Unit,
) {
    val state by sync.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var languageDialog by remember { mutableStateOf(false) }
    var disconnect by remember { mutableStateOf(false) }
    var schedule by remember { mutableStateOf<BackupSchedule?>(null) }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var reviewRequest by remember { mutableIntStateOf(0) }
    var offered by rememberSaveable(state.connection.accountName) { mutableStateOf("") }
    var restoreNotice by remember { mutableStateOf<RestoreReport?>(null) }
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

    // On connection, discover existing backups without uploading, even in OFF mode.
    LaunchedEffect(state.enabled, state.connection.status, state.connection.accountName) {
        if (state.enabled && state.connection.status == ConnectionStatus.VERIFIED) sync.checkForChanges()
    }
    val review = state.change?.takeIf { it.decision == SyncDecision.RESTORE_AVAILABLE || it.decision == SyncDecision.CONFLICT }
    LaunchedEffect(review?.remote, review?.decision, state.busy, reviewRequest, passwordAction, schedule) {
        val file = review?.remote ?: return@LaunchedEffect
        val key = file.id + ":" + file.revision + ":" + reviewRequest
        if (!state.busy && state.diagnostic == null && passwordAction == null && schedule == null && offered != key) {
            offered = key
            inspect(file)
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fallbackLanguage != null) {
            TextButton({ languageDialog = true }, enabled = !state.busy) {
                Text(label(R.string.ar_dropbox_language) + ": " + fallbackLanguage.nativeName)
            }
        }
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
                review?.remote?.let { file ->
                    TextButton({ inspect(file) }, enabled = !state.busy) { Text(label(R.string.ar_dropbox_restore)) }
                    review.conflict?.let { conflict -> TextButton({ keepLocal = conflict }, enabled = !state.busy) { Text(label(R.string.ar_dropbox_keep_local)) } }
                }
                state.diagnostic?.let { Text(errorLabel?.invoke(it.error) ?: label(it.error.resource()), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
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
                            IconButton({ scope.launch { sync.syncNow(); reviewRequest++ } },
                                enabled = !state.busy && state.schedule.frequency != BackupFrequency.OFF,
                                modifier = Modifier.semantics { contentDescription = description }) {
                                if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                else ScheduleIcon()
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
                    Button({ scope.launch { sync.syncNow(); reviewRequest++ } },
                        enabled = !state.busy && state.schedule.frequency != BackupFrequency.OFF) {
                        Text(label(R.string.ar_dropbox_sync))
                    }
                    OutlinedButton({ disconnect = true }, enabled = !state.busy) {
                        Text(label(R.string.ar_dropbox_disconnect))
                    }
                }
                TextButton({ schedule = state.schedule }, enabled = !state.busy) {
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
            }
        }
        state.diagnostic?.let {
            if (state.connection.status != ConnectionStatus.VERIFIED) Text(errorLabel?.invoke(it.error) ?: label(it.error.resource()), color = MaterialTheme.colorScheme.error)
            if (state.enabled && it.error == SyncError.PENDING_UPLOAD) {
                TextButton({ pending = true }) { Text(label(R.string.ar_dropbox_pending)) }
            } else if (state.enabled && it.error in setOf(SyncError.NETWORK, SyncError.RATE_LIMITED)) {
                TextButton({ scope.launch { sync.refreshConnection(); sync.syncNow() } }) {
                    Text(label(R.string.ar_dropbox_retry))
                }
            }
        }
    }

    if (languageDialog && fallbackLanguage != null) {
        var chosen by remember(fallbackLanguage) { mutableStateOf(fallbackLanguage) }
        AlertDialog(onDismissRequest = { languageDialog = false },
            title = { Text(label(R.string.ar_dropbox_language)) },
            text = {
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(label(R.string.ar_dropbox_language_fallback), style = MaterialTheme.typography.bodySmall)
                    for (language in DropboxLanguage.entries) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(
                            selected = chosen == language, role = Role.RadioButton, onClick = { chosen = language }),
                            verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = chosen == language, onClick = null)
                            Text(language.nativeName, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    TextButton({ onFallbackLanguage(null); languageDialog = false }) {
                        Text(label(R.string.ar_dropbox_language_reset))
                    }
                }
            },
            confirmButton = { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton({ onFallbackLanguage(chosen); languageDialog = false }) { Text(label(R.string.ar_dropbox_save)) }
                TextButton({ languageDialog = false }) { Text(label(R.string.ar_dropbox_cancel)) }
            } })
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
    if (ticket != null && hiddenTicket != ticket.id && passwordAction == null) {
        DropboxRestoreDialog(ticket, { hiddenTicket = ticket.id }, { mode ->
            hiddenTicket = ticket.id
            scope.launch {
                val result = sync.restore(ticket, mode)
                if (result is SyncResult.Success) { restoreNotice = result.value; onRestore(result.value) }
            }
        }, label)
    }
    restoreNotice?.let { report ->
        AlertDialog(onDismissRequest = { restoreNotice = null }, title = { Text(label(R.string.ar_dropbox_restore_complete)) },
            text = { Column { Text(report.summary); if (report.syncBaselineRecorded == false) Text(label(R.string.ar_dropbox_restore_followup)) } },
            confirmButton = { TextButton({ restoreNotice = null }) { Text(label(R.string.ar_dropbox_ok)) } })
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
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var shown by remember(backups) { mutableIntStateOf(25) }
    if (backups.isEmpty()) Text(label(R.string.ar_dropbox_no_backups))
    for (file in backups.take(shown)) {
        TextButton({ onSelect(file) }, enabled = !busy) {
            Text(displayTime(file.modifiedAtMillis, locale) + " · " + file.path.substringAfterLast('/'))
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
    val preview = ticket.preview
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_restore_available)) },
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
        confirmButton = { TextButton(onConfirm) { Text(action) } },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_cancel)) } })
}

private fun displayTime(millis: Long, locale: Locale): String = DateTimeFormatter.ofPattern("d MMM yyyy, h:mm a", locale)
    .withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(millis))

@Composable
private fun ScheduleIcon() {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(24.dp)) {
        val stroke = 2.dp.toPx()
        val pad = size.width * .19f
        val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
        drawArc(color, 210f, 145f, false, Offset(pad, pad), arcSize, style = Stroke(stroke))
        drawArc(color, 30f, 145f, false, Offset(pad, pad), arcSize, style = Stroke(stroke))
        drawLine(color, Offset(size.width*.48f, size.height*.05f), Offset(size.width*.68f, size.height*.19f), stroke)
        drawLine(color, Offset(size.width*.68f, size.height*.19f), Offset(size.width*.48f, size.height*.32f), stroke)
        drawLine(color, Offset(size.width*.52f, size.height*.95f), Offset(size.width*.32f, size.height*.81f), stroke)
        drawLine(color, Offset(size.width*.32f, size.height*.81f), Offset(size.width*.52f, size.height*.68f), stroke)
    }
}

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
