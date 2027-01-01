package com.actionanand.ar.dropboxsync.compose

import android.app.Activity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import java.time.ZonedDateTime
import androidx.compose.ui.unit.dp
import android.text.format.Formatter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.saveable.rememberSaveable
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.R as NativeR
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class PasswordAction { SET, UPDATE, CHANGE, RESTORE, RESET }

private data class RestoreReview(
    val file: BackupFile, val requireCurrent: Boolean, val empty: Boolean, val automatic: Boolean,
)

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
) = LocalizedDropboxSyncPanel(sync, activity, modifier, label, errorLabel, onRestore, showEnableControl, null, null)

/** Opt in to native biometric password recovery with the host's current authorization. */
@Composable
fun DropboxSyncPanel(
    sync: DropboxSync<*>,
    activity: Activity,
    biometricPolicy: BiometricResetPolicy,
    hostAuthorization: () -> BackupAuthorization?,
    modifier: Modifier = Modifier,
    label: @Composable (Int) -> String = { stringResource(it) },
    errorLabel: ((SyncError) -> String?)? = null,
    onRestore: (RestoreReport) -> Unit = {},
    showEnableControl: Boolean = true,
) = LocalizedDropboxSyncPanel(sync, activity, modifier, label, errorLabel, onRestore, showEnableControl,
    biometricPolicy, hostAuthorization)

@Composable
private fun LocalizedDropboxSyncPanel(
    sync: DropboxSync<*>, activity: Activity, modifier: Modifier, label: @Composable (Int) -> String,
    errorLabel: ((SyncError) -> String?)?, onRestore: (RestoreReport) -> Unit, showEnableControl: Boolean,
    biometricPolicy: BiometricResetPolicy?, hostAuthorization: (() -> BackupAuthorization?)?,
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
        // Saved restore review state belongs to the sync session across Activity recreation.
        key(sync) {
            DropboxSyncPanelContent(sync, activity, modifier, label, errorLabel, onRestore, showEnableControl,
                biometricPolicy, hostAuthorization)
        }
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
    biometricPolicy: BiometricResetPolicy?,
    hostAuthorization: (() -> BackupAuthorization?)?,
) {
    val state by sync.state.collectAsStateWithLifecycle()
    val resetPending by sync.passwordResetPending.collectAsStateWithLifecycle()
    val transfer by sync.transferProgress.collectAsStateWithLifecycle()
    val operation by sync.operationState.collectAsStateWithLifecycle()
    val generation by sync.connectionGeneration.collectAsStateWithLifecycle()
    val networkEligible by sync.networkEligible.collectAsStateWithLifecycle()
    val restoreResults by sync.unconsumedRestoreOperationIds.collectAsStateWithLifecycle()
    val cloudBusy = state.busy || operation?.active == true || operation?.canCancel == true
    val cloudReady = !cloudBusy && networkEligible
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var disconnect by remember { mutableStateOf(false) }
    var schedule by remember(generation, state.connection, state.enabled) { mutableStateOf<BackupSchedule?>(null) }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    var explicitSync by remember(generation) { mutableStateOf(false) }
    var visibleTicketId by rememberSaveable(generation) { mutableStateOf<String?>(null) }
    var emptyReviewId by rememberSaveable(generation) { mutableStateOf<String?>(null) }
    var restoreNotice by remember(generation) { mutableStateOf<RestoreReport?>(null) }
    var pending by remember(generation, resetPending) { mutableStateOf(false) }
    var keepLocal by remember(generation, resetPending) { mutableStateOf<ConflictTicket?>(null) }
    var passwordAction by remember(generation, state.connection, state.enabled, biometricPolicy) { mutableStateOf<PasswordAction?>(null) }
    var syncAfterUnlock by remember(generation, state.connection, state.enabled) { mutableStateOf<Boolean?>(null) }
    var unlockRevision by remember(generation) { mutableStateOf<BackupFile?>(null) }
    var discovering by remember(generation) { mutableStateOf(false) }
    var preparingReview by remember(generation) { mutableStateOf(false) }
    var discoveryFailure by remember(generation) { mutableStateOf<SyncDiagnostic?>(null) }
    var passwordSubmitting by remember(generation) { mutableStateOf(false) }
    var passwordFailure by remember(passwordAction) { mutableStateOf<SyncError?>(null) }
    var restoreInitialFailure by remember { mutableStateOf<SyncError?>(null) }
    var resetReview by remember(generation, state.connection, state.enabled, biometricPolicy) { mutableStateOf<PasswordResetReview?>(null) }
    var confirmedReset by remember(generation, state.connection, state.enabled, biometricPolicy) { mutableStateOf<PasswordResetReview?>(null) }
    val activeBiometricPolicy by rememberUpdatedState(biometricPolicy)
    var biometricHost by remember(generation, biometricPolicy) { mutableStateOf<BackupAuthorization?>(null) }
    var biometricProof by remember(generation, biometricPolicy) { mutableStateOf<BiometricResetAuthorization?>(null) }
    var biometricBusy by remember(generation, biometricPolicy) { mutableStateOf(false) }
    var biometricMessage by remember(generation, biometricPolicy) { mutableStateOf<Int?>(null) }
    DisposableEffect(biometricProof) {
        val proof = biometricProof
        onDispose { proof?.close() }
    }
    var passwordReview by remember(generation, state.connection, state.enabled, resetPending) { mutableStateOf<RestoreReview?>(null) }
    var advanced by remember { mutableStateOf(false) }
    var listed by remember(generation, state.connection, state.enabled, resetPending) { mutableStateOf(false) }
    var pendingSelection by remember(generation, state.connection, state.enabled, resetPending) { mutableStateOf<BackupFile?>(null) }

    LaunchedEffect(state.restore?.id, visibleTicketId) {
        if (visibleTicketId != null && sync.state.value.restore?.id != visibleTicketId) visibleTicketId = null
    }

    LaunchedEffect(restoreResults, generation) {
        if (generation != null && sync.connectionGeneration.value == generation) {
            restoreResults.forEach { id ->
                sync.consumeOperationRestoreReport(id)?.let { report ->
                    restoreNotice = report
                    onRestore(report)
                }
            }
        }
    }

    LaunchedEffect(operation?.id, operation?.status, generation) {
        val finished = operation?.takeIf { it.background && !it.active } ?: return@LaunchedEffect
        if (generation == null || sync.connectionGeneration.value != generation) return@LaunchedEffect

        if (finished.type == BackupOperationType.PREVIEW && finished.status == BackupOperationStatus.REVIEW_REQUIRED &&
            !preparingReview && !passwordSubmitting && !biometricBusy && passwordAction == null) {
            sync.state.value.restore?.let { visibleTicketId = it.id }
        }
    }

    fun currentConnection(expected: String?): Boolean = expected != null &&
        sync.connectionGeneration.value == expected && sync.state.value.enabled &&
        sync.state.value.connection.status == ConnectionStatus.VERIFIED && !sync.passwordResetPending.value

    fun recordDiscoveryResult(result: SyncResult<*>) {
        // A later synchronization can publish the same error at the same stage.
        discoveryFailure = (result as? SyncResult.Failure)?.let { failure ->
            sync.state.value.diagnostic?.takeIf { it.error == failure.error }
        }
    }

    fun showReview(review: RestoreReview, ticket: RestoreTicket) {
        val newlyOffered = review.requireCurrent && sync.claimConnectionReview(review.file)
        if (!review.automatic || newlyOffered) {
            visibleTicketId = ticket.id
            emptyReviewId = ticket.id.takeIf { review.empty && ticket.localWasEmpty }
        }
    }

    suspend fun openPasswordPrompt(forceAfterUnlock: Boolean? = null) {
        val expected = sync.connectionGeneration.value
        val result = sync.checkForChanges()
        if (!currentConnection(expected)) return
        unlockRevision = sync.backupRequiringPassword.value
        passwordAction = when {
            unlockRevision != null && result is SyncResult.Failure && result.error in restorePasswordErrors -> PasswordAction.UPDATE
            result is SyncResult.Success && sync.state.value.password == PasswordStatus.NOT_CONFIGURED -> PasswordAction.SET
            else -> null
        }
        syncAfterUnlock = forceAfterUnlock.takeIf { passwordAction != null }
    }

    suspend fun prepareReview(
        file: BackupFile, automatic: Boolean = false,
        empty: Boolean = false, requireCurrent: Boolean = false, background: Boolean = false,
    ) {
        val expected = sync.connectionGeneration.value
        if (preparingReview || !currentConnection(expected) ||
            (automatic && sync.hasOfferedConnectionReview(file))) return
        preparingReview = true
        val review = RestoreReview(file, requireCurrent, empty, automatic)
        visibleTicketId = null
        emptyReviewId = null
        try {
            val result = if (background) sync.startRestorePreview(file, requireCurrent).awaitOperation()
                else if (requireCurrent) sync.previewCurrentRestore(file) else sync.previewRestore(file)
            if (!currentConnection(expected)) return
            if (requireCurrent) recordDiscoveryResult(result)
            when (result) {
                is SyncResult.Success -> showReview(review, result.value)
                is SyncResult.Failure -> if (result.error in restorePasswordErrors) {
                    passwordReview = review
                    passwordAction = PasswordAction.RESTORE
                    restoreInitialFailure = result.error.takeIf { it == SyncError.INCORRECT_PASSWORD_OR_TAMPERED }
                }
            }
        } finally {
            preparingReview = false
        }
    }

    fun inspect(file: BackupFile) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { prepareReview(file, background = true) }
    }

    suspend fun presentSyncReview(check: ChangeCheck?) {
        if (check?.decision == SyncDecision.RESTORE_AVAILABLE || check?.decision == SyncDecision.CONFLICT) {
            check.remote?.let { file ->
                prepareReview(file, empty = check.decision == SyncDecision.RESTORE_AVAILABLE, requireCurrent = true)
            }
        }
    }

    suspend fun performExplicitSync(force: Boolean, allowPrompt: Boolean) {
        val result = sync.startSync(force).awaitOperation()
        if (result is SyncResult.Success) {
            presentSyncReview(result.value.check)
        } else if (allowPrompt && result is SyncResult.Failure && sync.config.passwordProtectionEnabled &&
            result.error in setOf(SyncError.SETUP_REQUIRED, SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED)) {
            openPasswordPrompt(force)
        }
    }

    fun requestSync(force: Boolean = false) {
        if (sync.operationState.value?.active == true || explicitSync || discovering || preparingReview ||
            visibleTicketId != null || passwordSubmitting || passwordAction != null || resetPending ||
            sync.state.value.schedule.frequency == BackupFrequency.OFF) return
        discoveryFailure = null
        explicitSync = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (sync.config.passwordProtectionEnabled && sync.state.value.password in
                    setOf(PasswordStatus.NOT_CONFIGURED, PasswordStatus.REQUIRED)) {
                    openPasswordPrompt(force)
                    if (passwordAction != null || sync.state.value.diagnostic != null) return@launch
                }
                performExplicitSync(force, allowPrompt = true)
            } finally { explicitSync = false }
        }
    }

    fun dismissPassword() {
        // Interruption leaves the unresolved prompt recoverable on the next active composition.
        if (passwordAction == PasswordAction.UPDATE) unlockRevision?.let(sync::claimConnectionUnlock)
        passwordAction = null
        passwordReview = null
        unlockRevision = null
        restoreInitialFailure = null
        syncAfterUnlock = null
        confirmedReset = null
        biometricHost = null
        biometricProof = null
    }

    fun reviewReset() {
        dismissPassword()
        scope.launch {
            val result = sync.reviewPasswordReset()
            if (result is SyncResult.Success) resetReview = result.value
        }
    }

    fun reviewBiometricReset() {
        dismissPassword()
        biometricMessage = null
        val host = hostAuthorization?.invoke()
        if (host == null) {
            biometricMessage = R.string.ar_biometric_expired
            return
        }
        val expected = generation
        biometricBusy = true
        scope.launch {
            try {
                val result = sync.reviewPasswordReset()
                if (result is SyncResult.Success && currentConnection(expected) && activeBiometricPolicy === biometricPolicy) {
                    biometricHost = host
                    resetReview = result.value
                }
            } finally {
                biometricBusy = false
            }
        }
    }

    suspend fun discover(automatic: Boolean = true) {
        val expected = sync.connectionGeneration.value
        if (!sync.isNetworkEligible(sync.state.value.schedule.network) || !currentConnection(expected) || discovering || explicitSync || preparingReview ||
            visibleTicketId != null || passwordAction != null || passwordSubmitting || biometricBusy || restoreNotice != null ||
            schedule != null || pendingSelection != null || resetReview != null || keepLocal != null ||
            sync.state.value.password in setOf(PasswordStatus.ROTATION_PENDING, PasswordStatus.ENCRYPTION_PENDING)) return
        discovering = true
        try {
            val result = if (automatic) sync.checkForChanges() else sync.startDiscovery().awaitOperation()
            if (!currentConnection(expected)) return
            recordDiscoveryResult(result)
            when (result) {
                is SyncResult.Success -> {
                    val check = result.value
                    if (check.decision in setOf(SyncDecision.RESTORE_AVAILABLE, SyncDecision.CONFLICT)) {
                        check.remote?.let {
                            prepareReview(it, automatic = automatic, empty = check.decision == SyncDecision.RESTORE_AVAILABLE,
                                requireCurrent = true)
                        }
                    }
                }
                is SyncResult.Failure -> {
                    val file = sync.backupRequiringPassword.value
                    if (sync.config.passwordProtectionEnabled && file != null && result.error in restorePasswordErrors &&
                        (!automatic || !sync.hasOfferedConnectionUnlock(file))) {
                        unlockRevision = file
                        passwordAction = PasswordAction.UPDATE
                    }
                }
            }
        } finally {
            discovering = false
        }
    }

    // Connection state and its generation are collected separately. Start from
    // the coherent pair so the second emission cannot cancel its own discovery.
    val discoveryGeneration = generation.takeIf {
        state.enabled && state.connection.status == ConnectionStatus.VERIFIED && !resetPending && networkEligible
    }
    LaunchedEffect(discoveryGeneration, lifecycle) {
        if (discoveryGeneration != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (currentConnection(discoveryGeneration)) discover()
        }
    }
    val review = state.change?.takeIf { !resetPending &&
        (it.decision == SyncDecision.RESTORE_AVAILABLE || it.decision == SyncDecision.CONFLICT) }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        operation?.takeIf { it.background || it.active || it.status == BackupOperationStatus.RECOVERY_REQUIRED ||
            it.status == BackupOperationStatus.WAITING_FOR_NETWORK || it.status == BackupOperationStatus.INTERRUPTED }?.let {
            BackupOperationControls(sync, it, label)
        }
        if (showEnableControl && sync.config.enabled) {
            TextButton(onClick = { scope.launch { sync.setEnabled(!state.enabled) } }, enabled = state.enabled || !cloudBusy) {
                Text(label(if (state.enabled) R.string.ar_dropbox_enabled else R.string.ar_dropbox_enable))
            }
        } else if (!state.enabled) Text(label(R.string.ar_dropbox_disabled))

        if (state.enabled) {
            BackupNotificationControls(activity, sync.operationOptions, label)
            if (!networkEligible) Text(label(R.string.ar_dropbox_network_unavailable))
            if (state.connection.status == ConnectionStatus.VERIFIED) {
                Text(label(R.string.ar_dropbox_account_connected) + " " +
                    (state.connection.accountName ?: label(R.string.ar_dropbox_unknown_account)))
            } else {
                DropboxConnectionControls(state.connection, !cloudReady, { scope.launch { sync.connect(activity) } },
                    { disconnect = true }, label)
            }

            if (state.busy && operation?.active != true) {
                val description = label(R.string.ar_dropbox_progress)
                val modifier = Modifier.fillMaxWidth().semantics { contentDescription = description }
                val activeTransfer = transfer
                if (activeTransfer != null && activeTransfer.totalBytes > 0) {
                    if (activeTransfer.bytesTransferred >= activeTransfer.totalBytes) {
                        LinearProgressIndicator(modifier)
                        when (state.stage) {
                            SyncStage.UPLOADING -> Text(label(NativeR.string.ar_transfer_finishing_upload))
                            SyncStage.DOWNLOADING -> Text(label(NativeR.string.ar_transfer_finishing_download))
                            else -> Unit
                        }
                    } else {
                        val fraction = (activeTransfer.bytesTransferred.toDouble() / activeTransfer.totalBytes)
                            .coerceIn(0.0, 1.0).toFloat()
                        LinearProgressIndicator(progress = { fraction }, modifier = modifier)
                    }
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
                    TextButton({ sync.startResumePasswordReset() }, enabled = cloudReady && operation?.active != true) {
                        Text(label(R.string.ar_dropbox_reset_resume))
                    }
                    TextButton(::reviewReset, enabled = cloudReady) { Text(label(R.string.ar_dropbox_reset_review)) }
                } else if (passwordNeeded) {
                    val action = if (state.password == PasswordStatus.REQUIRED) PasswordAction.UPDATE else PasswordAction.SET
                    TextButton({
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            if (discovering || passwordAction != null) return@launch
                            discovering = true
                            try { openPasswordPrompt() } finally { discovering = false }
                        }
                    }, enabled = cloudReady && !discovering && !passwordSubmitting) {
                        Text(label(action.passwordTitle()))
                    }
                    if (action == PasswordAction.UPDATE) {
                        TextButton(::reviewReset, enabled = cloudReady) { Text(label(R.string.ar_dropbox_forgot_password)) }
                    }
                }
                if (!resetPending && biometricPolicy != null) {
                    val availability = resetAvailability(biometricPolicy, cloudReady && !biometricBusy) {
                        sync.biometricResetAvailability(activity, biometricPolicy)
                    }
                    BiometricResetAction(availability,
                        ::reviewBiometricReset, label)
                    biometricMessage?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
                }
                review?.remote?.let { file ->
                    TextButton({ scope.launch { discover(automatic = false) } }, enabled = cloudReady && !discovering) {
                        Text(label(R.string.ar_dropbox_restore))
                    }
                    review.conflict?.let { conflict -> TextButton({ keepLocal = conflict }, enabled = cloudReady) { Text(label(R.string.ar_dropbox_keep_local)) } }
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
                val frequency = state.schedule.frequency
                Choice("ar-dropbox-panel-mode", null, frequency, BackupFrequency.entries, !cloudBusy,
                    { scope.launch { sync.setSchedule(state.schedule.copy(frequency = it)) } }) { label(it.resource()) }
                Text(when (frequency) {
                    BackupFrequency.OFF -> label(R.string.ar_dropbox_off_help)
                    BackupFrequency.MANUAL -> label(R.string.ar_dropbox_manual_help)
                    BackupFrequency.DAILY -> String.format(locale, label(R.string.ar_dropbox_daily_help), timeText)
                    BackupFrequency.WEEKLY -> String.format(locale, label(R.string.ar_dropbox_weekly_help), dayText, timeText)
                }, style = small)
                if (next != null) Text(label(R.string.ar_dropbox_next_backup) + ": " +
                    displayTime(next.toInstant().toEpochMilli(), locale), style = small)
                if (frequency == BackupFrequency.WEEKLY) {
                    Text(label(R.string.ar_dropbox_weekday), style = MaterialTheme.typography.labelMedium)
                    WeekdaySelector(state.schedule.weekday, locale, !cloudBusy, label) { day ->
                        scope.launch { sync.setSchedule(state.schedule.copy(weekday = day)) }
                    }
                }
                if (next != null) Text(label(R.string.ar_dropbox_schedule_help), style = small)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ requestSync() },
                        enabled = cloudReady && operation?.active != true && !explicitSync && !resetPending && state.schedule.frequency != BackupFrequency.OFF) {
                        Text(label(R.string.ar_dropbox_sync))
                    }
                    OutlinedButton({ disconnect = true }) {
                        Text(label(R.string.ar_dropbox_disconnect))
                    }
                }
                // Require password setup/unlock before opening the advanced settings dialog.
                // Keep the saved schedule and the explicit Sync Now setup path available.
                TextButton({ schedule = state.schedule }, enabled = !cloudBusy && !passwordNeeded &&
                    !explicitSync && !resetPending && !passwordSubmitting && passwordAction == null) {
                    Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(label(R.string.ar_dropbox_schedule_settings))
                }
                BackupPreferenceControls(sync, cloudBusy, label)
                if (sync.config.passwordProtectionEnabled && !resetPending) {
                    if (state.password == PasswordStatus.READY) TextButton({ passwordAction = PasswordAction.CHANGE }, enabled = cloudReady) {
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
                        }, enabled = listed || cloudReady) {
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
                        TextButton({ scope.launch { sync.listBackups() } }, enabled = cloudReady) {
                            Text(label(R.string.ar_dropbox_refresh_backups))
                        }
                    }
                    if (!state.backupListStale || state.backups.isNotEmpty()) {
                        DropboxBackupList(state.backups, !cloudReady || state.backupListStale,
                            { file -> pendingSelection = file }, label)
                    }
                }
                if (advanced) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!resetPending) {
                            OutlinedButton({ requestSync(force = true) },
                                enabled = cloudReady && !explicitSync && state.schedule.frequency != BackupFrequency.OFF) {
                                Text(label(R.string.ar_dropbox_backup))
                            }
                            TextButton({ scope.launch { discover(automatic = false) } }, enabled = cloudReady && !discovering) {
                                Text(label(R.string.ar_dropbox_check))
                            }
                        }
                        TextButton({ scope.launch { sync.connect(activity) } }, enabled = cloudReady) {
                            Text(label(R.string.ar_dropbox_switch))
                        }
                    }
                }
            }
        }
        state.diagnostic?.let {
            val retryDiscovery = it === discoveryFailure
            if (state.connection.status != ConnectionStatus.VERIFIED) Text(errorLabel?.invoke(it.error) ?: label(it.error.resource()), color = MaterialTheme.colorScheme.error)
            if (!resetPending && state.enabled && it.error == SyncError.PENDING_UPLOAD) {
                TextButton({ pending = true }, enabled = cloudReady) { Text(label(R.string.ar_dropbox_pending)) }
            } else if (!resetPending && state.enabled &&
                (it.error in setOf(SyncError.NETWORK, SyncError.RATE_LIMITED) || retryDiscovery && it.error == SyncError.REMOTE_CHANGED)) {
                TextButton({
                    if (sync.state.value.diagnostic === it) {
                        if (retryDiscovery) scope.launch { discover(automatic = false) } else requestSync()
                    }
                }, enabled = cloudReady && !discovering) {
                    Text(label(R.string.ar_dropbox_retry))
                }
            }
        }
    }

    pendingSelection?.let { file ->
        DropboxBackupSelectionDialog(file, { pendingSelection = null }, {
            pendingSelection = null
            if (cloudReady && !sync.state.value.backupListStale &&
                file in sync.state.value.backups && sync.state.value.connection == state.connection) inspect(file)
        }, label, enabled = cloudReady && !state.backupListStale && file in state.backups)
    }
    if (disconnect) Confirm(label(R.string.ar_dropbox_disconnect_confirm), label(R.string.ar_dropbox_disconnect),
        { disconnect = false }, { disconnect = false; scope.launch { sync.disconnect() } }, label)
    if (pending && cloudReady) Confirm(label(R.string.ar_dropbox_pending_confirm), label(R.string.ar_dropbox_save),
        { pending = false }, { pending = false; scope.launch { sync.abandonPendingUpload() } }, label)
    keepLocal?.takeIf { cloudReady }?.let { conflict ->
        Confirm(label(R.string.ar_dropbox_keep_local_confirm), label(R.string.ar_dropbox_keep_local),
            { keepLocal = null }, { keepLocal = null; sync.startKeepLocal(conflict) }, label)
    }
    schedule?.let { initial -> DropboxScheduleDialog(initial, { schedule = null }, {
        schedule = null
        scope.launch { sync.setSchedule(it) }
    }, label) }
    val ticket = state.restore
    if (ticket != null && visibleTicketId == ticket.id && passwordAction == null && !resetPending && networkEligible) {
        val dismiss = {
            if (visibleTicketId == ticket.id) {
                visibleTicketId = null
                scope.launch { sync.dismissRestore(ticket) }
            }
            Unit
        }
        val confirm: (RestoreMode) -> Unit = { mode ->
            if (visibleTicketId == ticket.id && cloudReady && currentConnection(generation)) {
                visibleTicketId = null
                val expected = generation
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    val detached = sync.backgroundRestoreAllowed
                    val result = if (detached) sync.startRestore(ticket, mode).awaitOperation() else sync.restore(ticket, mode)
                    if (!detached && result is SyncResult.Success && currentConnection(expected)) {
                        restoreNotice = result.value
                        onRestore(result.value)
                    }
                }
            }
        }
        if (emptyReviewId == ticket.id) EmptyDropboxRestoreDialog(ticket, locale, dismiss, confirm, label)
        else DropboxRestoreDialog(ticket, dismiss, confirm, label, title = label(R.string.ar_dropbox_restore))
    }
    restoreNotice?.let { report ->
        AlertDialog(onDismissRequest = { restoreNotice = null }, title = { Text(label(R.string.ar_dropbox_restore_complete)) },
            text = { Column {
                Text(report.summary)
                if (report.localChangesPending) Text(label(R.string.ar_dropbox_restore_followup))
            } },
            confirmButton = { TextButton({ restoreNotice = null }) { Text(label(R.string.ar_dropbox_ok)) } })
    }
    resetReview?.let { reviewed ->
        val biometricTitle = label(R.string.ar_biometric_verify)
        val cancelLabel = label(R.string.ar_dropbox_cancel)
        val dismiss = { resetReview = null; biometricHost = null }
        AlertDialog(
            onDismissRequest = dismiss,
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
                val host = biometricHost
                if (host != null && biometricPolicy != null && !resetPending) {
                    val expected = generation
                    biometricBusy = true
                    scope.launch {
                        try {
                            val result = sync.authenticateBiometricReset(activity, biometricPolicy, host, reviewed,
                                biometricTitle, cancelLabel)
                            if (result is BiometricResetAuthentication.Verified) {
                                    if (currentConnection(expected) && activeBiometricPolicy === biometricPolicy) {
                                    biometricProof = result.authorization
                                    confirmedReset = reviewed
                                    passwordAction = PasswordAction.RESET
                                } else result.authorization.close()
                            } else {
                                biometricHost = null
                                biometricMessage = result.message()
                            }
                        } finally {
                            biometricBusy = false
                        }
                    }
                } else if (resetPending) sync.startPasswordReset(reviewed)
                else {
                    confirmedReset = reviewed
                    passwordAction = PasswordAction.RESET
                }
            }, enabled = cloudReady) {
                Text(label(if (resetPending) R.string.ar_dropbox_reset_confirm else R.string.ar_dropbox_reset_continue))
            } },
            dismissButton = { TextButton(dismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
        )
    }
    passwordAction?.takeUnless { passwordSubmitting && operation?.active == true }?.let { action ->
        key(action) { DropboxPasswordDialogContent(
            title = label(action.passwordTitle()),
            confirmPassword = action in setOf(PasswordAction.SET, PasswordAction.CHANGE, PasswordAction.RESET),
            oldPassword = action == PasswordAction.CHANGE,
            onDismiss = ::dismissPassword,
            onSubmit = { old, value, confirmation ->
                val expected = generation
                if (!sync.isNetworkEligible(sync.state.value.schedule.network)) {
                    passwordFailure = SyncError.NETWORK
                    old.fill('\u0000'); value.fill('\u0000'); confirmation.fill('\u0000')
                    return@DropboxPasswordDialogContent
                }
                if (passwordSubmitting || !currentConnection(expected) && action != PasswordAction.RESET) {
                    old.fill('\u0000'); value.fill('\u0000'); confirmation.fill('\u0000')
                    return@DropboxPasswordDialogContent
                }
                passwordSubmitting = true
                passwordFailure = null
                restoreInitialFailure = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val result = when (action) {
                            PasswordAction.SET -> sync.startPasswordSetup(value, confirmation).awaitOperation()
                            PasswordAction.UPDATE -> sync.startPasswordUnlock(value, unlockRevision).awaitOperation()
                            PasswordAction.CHANGE -> sync.startPasswordRotation(old, value, confirmation).awaitOperation()
                            PasswordAction.RESET -> confirmedReset?.let { reviewed ->
                                val proof = biometricProof
                                if (proof != null) sync.startPasswordResetWithBiometrics(reviewed, value, confirmation,
                                    confirmed = true, authorization = proof).awaitOperation()
                                else if (biometricHost == null) sync.startPasswordReset(reviewed, value, confirmation).awaitOperation()
                                else SyncResult.Failure(SyncError.INVALID_SELECTION)
                            }
                            PasswordAction.RESTORE -> passwordReview?.let { review ->
                                val preview = sync.startRestorePreview(review.file, value, review.requireCurrent).awaitOperation()
                                if (currentConnection(expected) && passwordReview == review) {
                                    if (review.requireCurrent) recordDiscoveryResult(preview)
                                    if (preview is SyncResult.Success) showReview(review, preview.value)
                                }
                                preview
                            }
                        }
                        if (!currentConnection(expected) && action != PasswordAction.RESET) return@launch
                        if (action == PasswordAction.SET && result is SyncResult.Failure &&
                            result.error in setOf(SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED) &&
                            sync.state.value.password == PasswordStatus.REQUIRED) {
                            unlockRevision = null
                            passwordAction = PasswordAction.UPDATE
                        } else if (action == PasswordAction.UPDATE && result is SyncResult.Failure &&
                            result.error == SyncError.REMOTE_CHANGED) {
                            passwordAction = null
                            unlockRevision = null
                            syncAfterUnlock = null
                            recordDiscoveryResult(result)
                        } else if (action == PasswordAction.RESET && (result is SyncResult.Success || sync.passwordResetPending.value)) {
                            dismissPassword()
                        } else if (action == PasswordAction.RESET && biometricHost != null &&
                            result is SyncResult.Failure && result.error != SyncError.PASSWORD_POLICY) {
                            dismissPassword()
                            biometricMessage = result.error.resource()
                        } else if (result is SyncResult.Failure && !(action == PasswordAction.CHANGE &&
                                sync.state.value.password == PasswordStatus.ROTATION_PENDING) && !(action == PasswordAction.SET &&
                                sync.state.value.password == PasswordStatus.ENCRYPTION_PENDING)) {
                            if (action == PasswordAction.RESTORE && result.error !in restorePasswordErrors) {
                                passwordAction = null
                                passwordReview = null
                            } else passwordFailure = result.error
                        } else {
                            val resume = syncAfterUnlock
                            syncAfterUnlock = null
                            if (action == PasswordAction.RESTORE) passwordReview = null
                            if (passwordAction == action) passwordAction = null
                            if (result is SyncResult.Success) when (action) {
                                PasswordAction.UPDATE -> {
                                    val uploadsEnabled = sync.state.value.schedule.frequency != BackupFrequency.OFF
                                    if (resume == false && uploadsEnabled) {
                                        discoveryFailure = null
                                        performExplicitSync(false, allowPrompt = false)
                                    } else {
                                        val comparison = sync.checkForChanges()
                                        if (!currentConnection(expected)) return@launch
                                        recordDiscoveryResult(comparison)
                                        if (comparison is SyncResult.Success) {
                                            val check = comparison.value
                                            if (check.decision in setOf(SyncDecision.RESTORE_AVAILABLE, SyncDecision.CONFLICT)) {
                                                presentSyncReview(check)
                                            } else if (resume == true && uploadsEnabled) {
                                                performExplicitSync(true, allowPrompt = false)
                                            }
                                        }
                                    }
                                }
                                PasswordAction.SET -> {
                                    if (resume != null) presentSyncReview(sync.state.value.change)
                                }
                                else -> Unit
                            }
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

@Composable
private fun EmptyDropboxRestoreDialog(
    ticket: RestoreTicket,
    locale: Locale,
    onDismiss: () -> Unit,
    onConfirm: (RestoreMode) -> Unit,
    label: @Composable (Int) -> String,
) {
    val preview = ticket.preview
    val mode = when {
        preview.canReplace -> RestoreMode.REPLACE
        preview.canMerge -> RestoreMode.MERGE
        else -> null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(label(R.string.ar_dropbox_backup_found)) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label(R.string.ar_dropbox_backup_found_help))
                Text(displayTime(ticket.file.modifiedAtMillis, locale), style = MaterialTheme.typography.bodySmall)
                if (preview.summary.isNotBlank()) Text(preview.summary)
                preview.details.forEach { Text(it) }
            }
        },
        confirmButton = {
            if (mode != null) TextButton({ onConfirm(mode) }) { Text(label(R.string.ar_dropbox_sync_restore)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(label(R.string.ar_dropbox_restore_later)) } },
    )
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
    if (state.status == ConnectionStatus.UNVERIFIED) Text(label(R.string.ar_dropbox_unverified))
    Button(onConnect, enabled = !busy && state.status != ConnectionStatus.AUTHORIZING) {
        Text(label(if (connected) R.string.ar_dropbox_switch else R.string.ar_dropbox_connect))
    }
    if (connected || state.status in setOf(ConnectionStatus.UNVERIFIED, ConnectionStatus.REAUTHORIZATION_REQUIRED)) {
        TextButton(onDisconnect) { Text(label(R.string.ar_dropbox_disconnect)) }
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
