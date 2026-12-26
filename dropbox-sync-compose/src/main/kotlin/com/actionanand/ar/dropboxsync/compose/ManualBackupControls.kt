package com.actionanand.ar.dropboxsync.compose

import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.actionanand.ar.dropboxsync.ManualBackupError
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager
import com.actionanand.ar.dropboxsync.ManualBackupPasswordState
import com.actionanand.ar.dropboxsync.ManualBackupRestoreResult
import com.actionanand.ar.dropboxsync.ManualBackupRestoreResult.PasswordPrompt
import com.actionanand.ar.dropboxsync.ManualBackupResult
import com.actionanand.ar.dropboxsync.AuthorizedBackupPasswordResult
import com.actionanand.ar.dropboxsync.BackupAuthorization
import com.actionanand.ar.dropboxsync.BackupAuthorizationRevoked
import com.actionanand.ar.dropboxsync.BiometricResetAuthentication
import com.actionanand.ar.dropboxsync.BiometricResetAuthorization
import com.actionanand.ar.dropboxsync.BiometricResetPolicy
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.IOException

private enum class ManualPasswordAction { SET, CHANGE, CONFIRM_RESET, RESET, RESTORE }

/**
 * Offline backup actions and password settings. Input callbacks transfer ownership of their arrays
 * to the controls. Output callbacks take ownership of verified bytes for saving or host restore
 * preview. Returning null from [readBackup] cancels selection. The host owns data validation and
 * restore confirmation. A host should use a document picker with a bounded read for [readBackup].
 */
@Composable
fun ManualBackupControls(
    manager: ManualBackupPasswordManager,
    createPayload: suspend () -> ByteArray,
    onBackupReady: (ByteArray) -> Unit,
    readBackup: suspend () -> ByteArray?,
    onRestoreDecoded: (ByteArray) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (Int) -> String = { stringResource(it) },
) = ManualBackupControlsContent(manager, createPayload, onBackupReady, readBackup, onRestoreDecoded, modifier, label)

@Composable
fun ManualBackupControls(
    manager: ManualBackupPasswordManager,
    activity: android.app.Activity,
    biometricPolicy: BiometricResetPolicy?,
    hostAuthorization: () -> BackupAuthorization?,
    createPayload: suspend () -> ByteArray,
    onBackupReady: (ByteArray) -> Unit,
    readBackup: suspend () -> ByteArray?,
    onRestoreDecoded: (ByteArray) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (Int) -> String = { stringResource(it) },
) = ManualBackupControlsContent(manager, createPayload, onBackupReady, readBackup, onRestoreDecoded,
    modifier, label, activity, biometricPolicy, hostAuthorization)

@Composable
private fun ManualBackupControlsContent(
    manager: ManualBackupPasswordManager, createPayload: suspend () -> ByteArray, onBackupReady: (ByteArray) -> Unit,
    readBackup: suspend () -> ByteArray?, onRestoreDecoded: (ByteArray) -> Unit, modifier: Modifier,
    label: @Composable (Int) -> String, activity: android.app.Activity? = null, biometricPolicy: BiometricResetPolicy? = null,
    hostAuthorization: (() -> BackupAuthorization?)? = null,
) = key(manager, activity, biometricPolicy) {
    val scope = rememberCoroutineScope()
    val payload by rememberUpdatedState(createPayload)
    val openBackup by rememberUpdatedState(readBackup)
    val backupReady by rememberUpdatedState(onBackupReady)
    val restoreDecoded by rememberUpdatedState(onRestoreDecoded)
    var status by remember { mutableStateOf<ManualBackupPasswordState?>(null) }
    var action by remember { mutableStateOf<ManualPasswordAction?>(null) }
    var error by remember { mutableStateOf<ManualBackupError?>(null) }
    var passwordPrompt by remember { mutableStateOf<PasswordPrompt?>(null) }
    var busy by remember { mutableStateOf(false) }
    var resumeCreation by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<ByteArray?>(null) }
    var restoreInUse by remember { mutableStateOf<ByteArray?>(null) }
    var biometric by remember { mutableStateOf<BiometricResetAuthorization?>(null) }
    var biometricMessage by remember { mutableStateOf<Int?>(null) }
    var passwordHost by remember { mutableStateOf<BackupAuthorization?>(null) }
    var authorizationExpired by remember { mutableStateOf(false) }
    var disposed by remember { mutableStateOf(false) }
    DisposableEffect(biometric) {
        val proof = biometric
        onDispose { proof?.close() }
    }

    fun clearRestore() {
        pendingRestore?.takeUnless { it === restoreInUse }?.fill(0)
        pendingRestore = null
        passwordPrompt = null
    }
    DisposableEffect(Unit) { onDispose { disposed = true; clearRestore() } }

    suspend fun checkRequest(host: BackupAuthorization?) {
        currentCoroutineContext().ensureActive()
        if (disposed) throw CancellationException("Manual backup controls disposed")
        host?.requireCurrent()
    }

    suspend fun deliver(bytes: ByteArray, host: BackupAuthorization?, callback: (ByteArray) -> Unit) {
        try {
            checkRequest(host)
        } catch (error: CancellationException) {
            bytes.fill(0)
            throw error
        } catch (error: BackupAuthorizationRevoked) {
            bytes.fill(0)
            throw error
        }
        callback(bytes)
    }

    suspend fun refreshPasswordState() {
        when (val result = manager.passwordState()) {
            is ManualBackupResult.Success -> status = result.value
            is ManualBackupResult.Failure -> { status = null; error = result.error }
        }
    }

    LaunchedEffect(manager) {
        if (manager.config.passwordProtectionEnabled && !busy && action == null) {
            busy = true
            try { refreshPasswordState() } finally { busy = false }
        }
    }

    fun openPasswordAction(requested: ManualPasswordAction, host: BackupAuthorization?): Boolean {
        if (hostAuthorization != null && host == null) {
            authorizationExpired = true
            return false
        }
        biometricMessage = null
        authorizationExpired = false
        passwordHost = host
        action = requested
        return true
    }

    suspend fun create(host: BackupAuthorization?) {
        checkRequest(host)
        if (manager.config.passwordProtectionEnabled) {
            refreshPasswordState()
            checkRequest(host)
            if (status == ManualBackupPasswordState.NOT_CONFIGURED) {
                resumeCreation = openPasswordAction(ManualPasswordAction.SET, host)
            }
            if (status != ManualBackupPasswordState.CONFIGURED) return
        }
        val original = payload()
        try {
            checkRequest(host)
            when (val result = if (host == null) manager.encode(original) else manager.encode(original, host)) {
                is ManualBackupResult.Success -> deliver(result.value, host, backupReady)
                is ManualBackupResult.Failure -> {
                    checkRequest(host)
                    if (result.error == ManualBackupError.SETUP_REQUIRED) {
                        resumeCreation = openPasswordAction(ManualPasswordAction.SET, host)
                    } else error = result.error
                }
            }
        } finally { original.fill(0) }
    }

    suspend fun restore(host: BackupAuthorization?, password: CharArray? = null) {
        checkRequest(host)
        val stored = pendingRestore ?: return
        restoreInUse = stored
        val decoded = try {
            if (host == null) manager.decodeForRestore(stored, password) else manager.decodeForRestore(stored, password, host)
        } finally {
            restoreInUse = null
            if (pendingRestore !== stored) stored.fill(0)
        }
        if (pendingRestore !== stored) {
            if (decoded is ManualBackupRestoreResult.Success) decoded.value.fill(0)
            return
        }
        when (decoded) {
            is ManualBackupRestoreResult.Success -> {
                action = null
                clearRestore()
                passwordHost = null
                deliver(decoded.value, host, restoreDecoded)
            }
            is ManualBackupRestoreResult.Failure -> {
                checkRequest(host)
                error = decoded.error
                action = null
                passwordHost = null
                clearRestore()
            }
            is PasswordPrompt -> {
                checkRequest(host)
                passwordPrompt = decoded
                action = ManualPasswordAction.RESTORE
            }
        }
    }

    fun dismiss() {
        biometric?.close()
        biometric = null
        passwordHost = null
        action = null
        error = null
        resumeCreation = false
        clearRestore()
    }

    suspend fun withBackupAccess(block: suspend () -> Unit) {
        try {
            block()
            return
        } catch (_: BackupAuthorizationRevoked) {
            checkRequest(null)
            dismiss()
            authorizationExpired = true
            return
        } catch (_: IOException) {
        } catch (_: SecurityException) {
        } catch (_: ActivityNotFoundException) {
        }
        checkRequest(null)
        error = ManualBackupError.STORAGE
    }

    fun runAction(block: suspend (BackupAuthorization?) -> Unit) {
        if (busy || action != null) return
        val host = hostAuthorization?.invoke()
        authorizationExpired = false
        error = null
        if (hostAuthorization != null && host == null) {
            authorizationExpired = true
            return
        }
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withBackupAccess {
                    checkRequest(host)
                    block(host)
                }
            } finally { busy = false }
        }
    }

    val available = !busy && action == null
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label(R.string.ar_manual_title), style = MaterialTheme.typography.titleMedium)
        TextButton({ runAction { create(it) } }, enabled = available) { Text(label(R.string.ar_manual_create)) }
        TextButton({
            runAction { host ->
                clearRestore()
                try {
                    val stored = openBackup() ?: return@runAction
                    try {
                        checkRequest(host)
                        pendingRestore = stored
                        passwordHost = host
                    } finally {
                        if (pendingRestore !== stored) stored.fill(0)
                    }
                    restore(host)
                } finally {
                    if (action != ManualPasswordAction.RESTORE) clearRestore()
                }
            }
        }, enabled = available) { Text(label(R.string.ar_manual_open)) }
        if (manager.config.passwordProtectionEnabled) {
            if (status != null) {
                val configured = status == ManualBackupPasswordState.CONFIGURED
                TextButton({
                    if (busy || action != null) return@TextButton
                    error = null
                    openPasswordAction(if (configured) ManualPasswordAction.CHANGE else ManualPasswordAction.SET,
                        hostAuthorization?.invoke())
                }, enabled = available) {
                    Text(label(if (configured) R.string.ar_manual_change else R.string.ar_manual_set))
                }
            }
            if (status != ManualBackupPasswordState.NOT_CONFIGURED) {
                TextButton({
                    if (busy || action != null) return@TextButton
                    error = null
                    openPasswordAction(ManualPasswordAction.CONFIRM_RESET, hostAuthorization?.invoke())
                }, enabled = available) {
                    Text(label(R.string.ar_manual_reset))
                }
            }
            if (activity != null && biometricPolicy != null) {
                val effective = resetAvailability(biometricPolicy, available) {
                    manager.biometricResetAvailability(activity, biometricPolicy)
                }
                val title = label(R.string.ar_biometric_verify)
                val cancel = label(R.string.ar_dropbox_cancel)
                BiometricResetAction(effective, {
                    runAction { host ->
                        biometricMessage = null
                        if (host == null) return@runAction
                        when (val result = manager.authenticateBiometricReset(activity, biometricPolicy, host, title, cancel)) {
                            is BiometricResetAuthentication.Verified -> {
                                var retained = false
                                try {
                                    checkRequest(host)
                                    biometric = result.authorization
                                    action = ManualPasswordAction.CONFIRM_RESET
                                    retained = true
                                } finally { if (!retained) result.authorization.close() }
                            }
                            else -> biometricMessage = result.message()
                        }
                    }
                }, label)
            }
        }
        if (action == null) error?.let { Text(label(it.manualResource()), color = MaterialTheme.colorScheme.error) }
        if (action == null && authorizationExpired)
            Text(label(R.string.ar_manual_authorization_expired), color = MaterialTheme.colorScheme.error)
        if (action == null) biometricMessage?.let { Text(label(it), color = MaterialTheme.colorScheme.error) }
    }

    val requested = action
    if (requested == ManualPasswordAction.CONFIRM_RESET) {
        AlertDialog(
            onDismissRequest = ::dismiss,
            title = { Text(label(R.string.ar_manual_reset)) },
            text = { Text(label(R.string.ar_manual_reset_warning)) },
            confirmButton = { TextButton({ action = ManualPasswordAction.RESET }) { Text(label(R.string.ar_dropbox_continue)) } },
            dismissButton = { TextButton(::dismiss) { Text(label(R.string.ar_dropbox_cancel)) } },
        )
    } else if (requested != null) key(requested) {
        PasswordDialogContent(
            title = label(when (requested) {
                ManualPasswordAction.SET -> R.string.ar_manual_set
                ManualPasswordAction.CHANGE -> R.string.ar_manual_change
                ManualPasswordAction.RESET -> R.string.ar_manual_reset
                else -> R.string.ar_manual_restore_password
            }),
            confirmPassword = requested != ManualPasswordAction.RESTORE,
            oldPassword = requested == ManualPasswordAction.CHANGE,
            onDismiss = ::dismiss,
            onSubmit = { current, next, confirmation ->
                if (busy || action != requested) {
                    current.fill('\u0000'); next.fill('\u0000'); confirmation.fill('\u0000')
                } else {
                    busy = true
                    error = null
                    passwordPrompt = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            withBackupAccess {
                                val host = passwordHost
                                if (requested == ManualPasswordAction.RESTORE) restore(host, next)
                                else {
                                    val proof = biometric
                                    val guarded = when {
                                        proof != null -> manager.resetPasswordWithBiometrics(next, confirmation, true, proof)
                                        host != null -> when (requested) {
                                            ManualPasswordAction.SET -> manager.setPassword(next, confirmation, host)
                                            ManualPasswordAction.CHANGE -> manager.changePassword(current, next, confirmation, host)
                                            ManualPasswordAction.RESET -> manager.resetPassword(next, confirmation, true, host)
                                            else -> kotlin.error("Unexpected password action")
                                        }
                                        hostAuthorization != null -> AuthorizedBackupPasswordResult.AuthorizationRevoked
                                        else -> null
                                    }
                                    val result = when (guarded) {
                                        AuthorizedBackupPasswordResult.Committed -> ManualBackupResult.Success(Unit)
                                        is AuthorizedBackupPasswordResult.Failure -> ManualBackupResult.Failure(guarded.error)
                                        AuthorizedBackupPasswordResult.AuthorizationRevoked -> {
                                            dismiss()
                                            if (proof != null) biometricMessage = R.string.ar_biometric_expired
                                            else authorizationExpired = true
                                            return@withBackupAccess
                                        }
                                        null -> when (requested) {
                                        ManualPasswordAction.SET -> manager.setPassword(next, confirmation)
                                        ManualPasswordAction.CHANGE -> manager.changePassword(current, next, confirmation)
                                        ManualPasswordAction.RESET -> manager.resetPassword(next, confirmation, confirmed = true)
                                        else -> kotlin.error("Unexpected password action")
                                        }
                                    }
                                    when (result) {
                                        is ManualBackupResult.Success -> {
                                            val resume = resumeCreation && requested == ManualPasswordAction.SET
                                            dismiss()
                                            status = ManualBackupPasswordState.CONFIGURED
                                            if (resume) create(host)
                                        }
                                        is ManualBackupResult.Failure -> error = result.error
                                    }
                                }
                            }
                        } finally {
                            current.fill('\u0000'); next.fill('\u0000'); confirmation.fill('\u0000')
                            busy = false
                        }
                    }
                }
            },
            passwordPolicy = manager.config.passwordPolicy,
            weakPasswordTerms = manager.config.weakPasswordTerms,
            submitting = busy,
            submissionError = (when (passwordPrompt) {
                PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE -> R.string.ar_manual_saved_password_unavailable
                PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED -> R.string.ar_dropbox_error_wrong_password
                else -> error?.manualResource()
            })?.let { label(it) },
            label = label,
            reset = requested == ManualPasswordAction.RESET,
            manualPassword = true,
        )
    }
}

private fun ManualBackupError.manualResource(): Int = when (this) {
    ManualBackupError.SETUP_REQUIRED -> R.string.ar_manual_set
    ManualBackupError.ALREADY_CONFIGURED -> R.string.ar_manual_already_configured
    ManualBackupError.PASSWORD_POLICY -> R.string.ar_dropbox_error_policy
    ManualBackupError.CONFIRMATION_MISMATCH -> R.string.ar_dropbox_password_mismatch
    ManualBackupError.CURRENT_PASSWORD_INCORRECT -> R.string.ar_manual_wrong_current
    ManualBackupError.RESET_CONFIRMATION_REQUIRED -> R.string.ar_manual_reset_warning
    ManualBackupError.PASSWORD_REQUIRED -> R.string.ar_manual_restore_password
    ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED -> R.string.ar_dropbox_error_wrong_password
    ManualBackupError.INVALID_BACKUP -> R.string.ar_dropbox_error_invalid
    ManualBackupError.UNSUPPORTED_FORMAT -> R.string.ar_manual_unsupported
    ManualBackupError.TOO_LARGE -> R.string.ar_dropbox_error_size
    ManualBackupError.STORAGE -> R.string.ar_dropbox_error_storage
    ManualBackupError.CRYPTO -> R.string.ar_manual_crypto
}
