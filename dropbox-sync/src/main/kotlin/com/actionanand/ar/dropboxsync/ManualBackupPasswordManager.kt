package com.actionanand.ar.dropboxsync

import android.content.Context
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Creating a manager opts this application dataset into manual password persistence. */
@ConsistentCopyVisibility
data class ManualBackupPasswordConfig private constructor(
    val datasetNamespace: String,
    val maxStoredBytes: Long,
    val maxDecodedBytes: Long,
    val passwordProtectionEnabled: Boolean,
    val compressionEnabled: Boolean,
    val passwordPolicy: PasswordPolicy,
    val weakPasswordTerms: Set<String>,
    /** Accept only authenticated ARDS restores. Independent of the write protection option. */
    val requireEncryptedRestore: Boolean,
) {
    // Keep the published constructor available to both Kotlin and Java callers.
    constructor(
        datasetNamespace: String,
        maxStoredBytes: Long,
        maxDecodedBytes: Long,
        passwordProtectionEnabled: Boolean = true,
        compressionEnabled: Boolean = true,
        passwordPolicy: PasswordPolicy = PasswordPolicy(),
        weakPasswordTerms: Set<String> = emptySet(),
    ) : this(
        datasetNamespace, maxStoredBytes, maxDecodedBytes, passwordProtectionEnabled, compressionEnabled,
        passwordPolicy, weakPasswordTerms,
        requireEncryptedRestore = false,
    )

    /** Copy the existing settings while keeping the restore policy. */
    fun copy(
        datasetNamespace: String = this.datasetNamespace,
        maxStoredBytes: Long = this.maxStoredBytes,
        maxDecodedBytes: Long = this.maxDecodedBytes,
        passwordProtectionEnabled: Boolean = this.passwordProtectionEnabled,
        compressionEnabled: Boolean = this.compressionEnabled,
        passwordPolicy: PasswordPolicy = this.passwordPolicy,
        weakPasswordTerms: Set<String> = this.weakPasswordTerms,
    ): ManualBackupPasswordConfig = copy(
        datasetNamespace, maxStoredBytes, maxDecodedBytes, passwordProtectionEnabled, compressionEnabled,
        passwordPolicy, weakPasswordTerms,
        requireEncryptedRestore = requireEncryptedRestore,
    )

    /** Return these settings with the supplied restore policy. */
    fun withEncryptedRestoreRequired(required: Boolean = true): ManualBackupPasswordConfig =
        copy(requireEncryptedRestore = required)

    init {
        require(datasetNamespace.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(maxStoredBytes > 0 && maxDecodedBytes > 0)
    }

    companion object {
        /** Create settings with an explicit restore policy. */
        operator fun invoke(
            datasetNamespace: String,
            maxStoredBytes: Long,
            maxDecodedBytes: Long,
            passwordProtectionEnabled: Boolean = true,
            compressionEnabled: Boolean = true,
            passwordPolicy: PasswordPolicy = PasswordPolicy(),
            weakPasswordTerms: Set<String> = emptySet(),
            requireEncryptedRestore: Boolean,
        ): ManualBackupPasswordConfig = ManualBackupPasswordConfig(
            datasetNamespace, maxStoredBytes, maxDecodedBytes, passwordProtectionEnabled, compressionEnabled,
            passwordPolicy, weakPasswordTerms, requireEncryptedRestore,
        )
    }
}

enum class ManualBackupPasswordState { NOT_CONFIGURED, CONFIGURED }

enum class ManualBackupError {
    SETUP_REQUIRED, ALREADY_CONFIGURED, PASSWORD_POLICY, CONFIRMATION_MISMATCH,
    CURRENT_PASSWORD_INCORRECT, RESET_CONFIRMATION_REQUIRED, PASSWORD_REQUIRED,
    INCORRECT_PASSWORD_OR_TAMPERED, INVALID_BACKUP, UNSUPPORTED_FORMAT, TOO_LARGE, STORAGE, CRYPTO,
}

sealed interface ManualBackupResult<out T> {
    data class Success<T>(val value: T) : ManualBackupResult<T>
    data class Failure(val error: ManualBackupError) : ManualBackupResult<Nothing>
}

/** Result of a manual restore read. Only [Success] contains verified application bytes. */
sealed interface ManualBackupRestoreResult {
    data class Success(val value: ByteArray) : ManualBackupRestoreResult
    data class Failure(val error: ManualBackupError) : ManualBackupRestoreResult

    /** Retry the same selected file with its original password. The retry does not access the vault. */
    enum class PasswordPrompt : ManualBackupRestoreResult {
        MISSING_PASSWORD,
        INCORRECT_PASSWORD_OR_TAMPERED,
        SAVED_PASSWORD_UNAVAILABLE,
    }
}

/**
 * Offline, Keystore-backed password reuse. Each call leaves caller buffers intact. On success, the
 * caller owns the returned bytes and must validate the application schema before offering a restore.
 * Keep input buffers available until the suspend call completes.
 */
class ManualBackupPasswordManager internal constructor(
    context: Context, config: ManualBackupPasswordConfig,
    private val onStaged: (() -> Unit)?, private val onCommitted: (() -> Unit)?,
) {
    constructor(context: Context, config: ManualBackupPasswordConfig) : this(context, config, null, null)
    val config = config.copy(weakPasswordTerms = java.util.Collections.unmodifiableSet(config.weakPasswordTerms.toSet()))
    private val scope = manualPasswordScope(context.packageName, config.datasetNamespace)
    private val store = DeviceStore(context.applicationContext, scope)
    private val mutex = locks[(scope.hashCode() and Int.MAX_VALUE) % locks.size]
    private val fileDirectory = File(context.applicationContext.cacheDir, "ar-manual-files-$scope")
    private val appDataDirectory = context.applicationContext.dataDir

    suspend fun passwordState(): ManualBackupResult<ManualBackupPasswordState> = operation {
        locked {
            withSavedPassword {
                if (it == null) ManualBackupPasswordState.NOT_CONFIGURED else ManualBackupPasswordState.CONFIGURED
            }
        }
    }

    suspend fun setPassword(password: CharArray, confirmation: CharArray): ManualBackupResult<Unit> =
        mutatePassword(password, confirmation)

    suspend fun changePassword(current: CharArray, password: CharArray, confirmation: CharArray): ManualBackupResult<Unit> =
        mutatePassword(password, confirmation, current = current)

    /** Call only after explicit consent. Existing backup files retain their original passwords. */
    suspend fun resetPassword(password: CharArray, confirmation: CharArray, confirmed: Boolean): ManualBackupResult<Unit> =
        mutatePassword(password, confirmation, reset = confirmed)

    suspend fun setPassword(password: CharArray, confirmation: CharArray, authorization: BackupAuthorization):
        AuthorizedBackupPasswordResult = authorizedMutation { mutatePassword(password, confirmation, authorization = authorization) }

    suspend fun changePassword(current: CharArray, password: CharArray, confirmation: CharArray,
        authorization: BackupAuthorization): AuthorizedBackupPasswordResult =
        authorizedMutation { mutatePassword(password, confirmation, current = current, authorization = authorization) }

    suspend fun resetPassword(password: CharArray, confirmation: CharArray, confirmed: Boolean,
        authorization: BackupAuthorization): AuthorizedBackupPasswordResult =
        authorizedMutation { mutatePassword(password, confirmation, reset = confirmed, authorization = authorization) }

    fun biometricResetAvailability(activity: android.app.Activity, policy: BiometricResetPolicy?): BiometricResetAvailability =
        BackupBiometrics.availability(activity, policy, BiometricBackupScope.MANUAL,
            config.passwordProtectionEnabled && store.hasManualPasswordRecord(), mutex.isLocked)

    suspend fun authenticateBiometricReset(activity: android.app.Activity, policy: BiometricResetPolicy,
        host: BackupAuthorization, title: String, cancelLabel: String): BiometricResetAuthentication {
        val revision = store.manualPasswordRevision()
        return BackupBiometrics.authenticate(activity, policy, BiometricBackupScope.MANUAL, host, this, null,
            config.passwordProtectionEnabled && revision != null, mutex.isLocked, title, cancelLabel) {
            revision != null && store.manualPasswordRevision() == revision
        }
    }

    suspend fun resetPasswordWithBiometrics(password: CharArray, confirmation: CharArray, confirmed: Boolean,
        authorization: BiometricResetAuthorization): AuthorizedBackupPasswordResult =
        authorizedMutation {
            authorization.check(this, null)
            mutatePassword(password, confirmation, reset = confirmed, authorization = authorization.host,
                commitReset = { replace -> authorization.consume(this, null, replace) })
        }

    private suspend fun authorizedMutation(action: suspend () -> ManualBackupResult<Unit>): AuthorizedBackupPasswordResult =
        try {
            when (val result = action()) {
                is ManualBackupResult.Success -> AuthorizedBackupPasswordResult.Committed
                is ManualBackupResult.Failure -> AuthorizedBackupPasswordResult.Failure(result.error)
            }
        } catch (_: BackupAuthorizationRevoked) {
            AuthorizedBackupPasswordResult.AuthorizationRevoked
        }

    private suspend fun mutatePassword(
        password: CharArray, confirmation: CharArray, current: CharArray? = null, reset: Boolean? = null,
        authorization: BackupAuthorization? = null, commitReset: ((() -> Unit) -> Unit)? = null,
    ): ManualBackupResult<Unit> {
        var committed = false
        try {
            return operation { check ->
                authorization?.check()
                if (reset == false) fail(ManualBackupError.RESET_CONFIRMATION_REQUIRED)
                validateNewPassword(password, confirmation)
                locked {
                    authorization?.check()
                    if (reset == null) withSavedPassword { saved ->
                        if (current == null) {
                            if (saved != null) fail(ManualBackupError.ALREADY_CONFIGURED)
                        } else {
                            if (saved == null) fail(ManualBackupError.SETUP_REQUIRED)
                            if (!passwordsEqual(saved, current)) fail(ManualBackupError.CURRENT_PASSWORD_INCORRECT)
                        }
                    }
                    check()
                    store.saveManualPassword(password, reset = reset == true) { staged, authoritative ->
                        onStaged?.invoke()
                        val replace = {
                            check()
                            android.system.Os.rename(staged.path, authoritative.path)
                            committed = true
                        }
                        when {
                            commitReset != null -> commitReset(replace)
                            authorization != null -> authorization.commit(replace)
                            else -> replace()
                        }
                        onCommitted?.invoke()
                    }
                }
            }
        } catch (error: CancellationException) {
            if (committed) return ManualBackupResult.Success(Unit)
            throw error
        }
    }

    suspend fun encode(payload: ByteArray): ManualBackupResult<ByteArray> = encodePayload(payload, null)

    /** Encode under the original host generation. Throws [BackupAuthorizationRevoked] on revocation. */
    suspend fun encode(payload: ByteArray, authorization: BackupAuthorization): ManualBackupResult<ByteArray> =
        encodePayload(payload, authorization)

    private suspend fun encodePayload(payload: ByteArray, authorization: BackupAuthorization?): ManualBackupResult<ByteArray> =
        bytePayload(authorization) { check ->
            if (payload.size.toLong() > config.maxDecodedBytes) fail(ManualBackupError.TOO_LARGE)
            if (!config.passwordProtectionEnabled && (BackupCompression.recognizes(payload) || PasswordEnvelope.recognizes(payload)))
                fail(ManualBackupError.INVALID_BACKUP)
            when {
                config.passwordProtectionEnabled -> locked {
                    check()
                    withSavedPassword { password ->
                        if (password == null) fail(ManualBackupError.SETUP_REQUIRED)
                        PasswordEnvelope.encrypt(payload, password, config.maxStoredBytes, config.compressionEnabled,
                            config.maxDecodedBytes, check)
                    }
                }
                config.compressionEnabled -> BackupCompression.compress(payload, config.maxStoredBytes, check)
                else -> {
                    if (payload.size.toLong() > config.maxStoredBytes) fail(ManualBackupError.TOO_LARGE)
                    payload.copyOf()
                }
            }
        }

    /** An explicit password is used only for this call. Unencrypted input never opens the vault. */
    suspend fun decode(stored: ByteArray, password: CharArray? = null): ManualBackupResult<ByteArray> =
        decodePayload(stored, password) {}

    /**
     * Read the selected file and classify password prompts after public framing and size checks.
     * An explicit password bypasses saved credentials and is never persisted.
     */
    suspend fun decodeForRestore(stored: ByteArray, password: CharArray? = null): ManualBackupRestoreResult =
        restorePayload(stored, password, null)

    /** Decode under the original host generation, including retries with a historical password. */
    suspend fun decodeForRestore(stored: ByteArray, password: CharArray?, authorization: BackupAuthorization): ManualBackupRestoreResult =
        restorePayload(stored, password, authorization)

    private suspend fun restorePayload(stored: ByteArray, password: CharArray?, authorization: BackupAuthorization?): ManualBackupRestoreResult {
        var accessingSavedPassword = false
        return when (val result = decodePayload(stored, password, authorization) { accessingSavedPassword = it }) {
            is ManualBackupResult.Success -> ManualBackupRestoreResult.Success(result.value)
            is ManualBackupResult.Failure -> when {
                result.error == ManualBackupError.PASSWORD_REQUIRED ->
                    ManualBackupRestoreResult.PasswordPrompt.MISSING_PASSWORD
                result.error == ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED ->
                    ManualBackupRestoreResult.PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED
                result.error == ManualBackupError.STORAGE && accessingSavedPassword ->
                    ManualBackupRestoreResult.PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE
                else -> ManualBackupRestoreResult.Failure(result.error)
            }
        }
    }

    /** Prepare a verified private file from a stable, caller-owned local snapshot. Close the result after save/share. */
    suspend fun encodeFile(source: File, authorization: BackupAuthorization? = null,
        inputProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
        progress: (BackupPayloadStage) -> Unit = {}): ManualBackupFileResult =
        processFile(authorization, inputProgress, progress) { files, check, output, _ ->
            val input = files.snapshot(source, config.maxDecodedBytes)
            val fingerprint = input.inputStream().use { DropboxContentHash.of(it, check) }
            val saved = if (config.passwordProtectionEnabled) {
                locked {
                    check()
                    store.manualPassword() ?: fail(ManualBackupError.SETUP_REQUIRED)
                }
            } else null
            try {
                files.encode(input, output, saved)
                progress(BackupPayloadStage.VALIDATING)
                val verified = if (!config.passwordProtectionEnabled && !config.compressionEnabled) output else {
                    File(output.parentFile, "verify").also {
                        val header = files.prefix(output)
                        try { files.decode(output, header, it, saved) } finally { header.fill(0) }
                    }
                }
                if (verified.inputStream().use { DropboxContentHash.of(it, check) } != fingerprint)
                    fail(ManualBackupError.INVALID_BACKUP)
            } finally { saved?.fill('\u0000') }
        }

    /** Stage, authenticate and decode a selected file without applying the host's data. */
    suspend fun decodeFileForRestore(source: File, password: CharArray? = null, authorization: BackupAuthorization? = null,
        inputProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
        progress: (BackupPayloadStage) -> Unit = {}): ManualBackupFileResult =
        processFile(authorization, inputProgress, progress) { files, check, output, readingVault ->
            val input = files.snapshot(source, config.maxStoredBytes)
            val header = files.prefix(input)
            try {
                val encrypted = isEncryptedRestore(header)
                if (encrypted) files.validateEncrypted(header, input.length())
                val saved = if (encrypted && password == null) {
                    readingVault(true)
                    val secret = locked {
                        check()
                        store.manualPassword()
                    }
                    readingVault(false)
                    secret
                } else null
                try {
                    val secret = password ?: saved
                    if (encrypted && secret == null) fail(ManualBackupError.PASSWORD_REQUIRED)
                    progress(BackupPayloadStage.VALIDATING)
                    files.decode(input, header, output, secret)
                } finally { saved?.fill('\u0000') }
            } finally { header.fill(0) }
        }

    private suspend fun processFile(
        authorization: BackupAuthorization?, inputProgress: (copied: Long, total: Long) -> Unit,
        progress: (BackupPayloadStage) -> Unit,
        action: suspend (ManualBackupFiles, () -> Unit, File, (Boolean) -> Unit) -> Unit,
    ): ManualBackupFileResult {
        var workspace: File? = null
        var published = false
        var readingVault = false
        try {
            val result = operation { ensureActive ->
                val check = { ensureActive(); authorization?.check(); Unit }
                check()
                val root = fileDirectory.canonicalFile
                val directory = Files.createTempDirectory(ManualBackupWorkspace.open(root).toPath(), "operation-").toFile()
                workspace = directory
                val output = File(directory, "verified")
                action(ManualBackupFiles(config, directory, check, progress, root, appDataDirectory, inputProgress),
                    check, output) { readingVault = it }
                for (file in directory.listFiles().orEmpty()) if (file != output) Files.delete(file.toPath())
                check()
                PreparedManualBackup(output, authorization)
            }
            currentCoroutineContext().ensureActive()
            authorization?.check()
            return when (result) {
                is ManualBackupResult.Success -> ManualBackupFileResult.Success(result.value).also { published = true }
                is ManualBackupResult.Failure -> when {
                    result.error == ManualBackupError.PASSWORD_REQUIRED ->
                        ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.MISSING_PASSWORD)
                    result.error == ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED ->
                        ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED)
                    result.error == ManualBackupError.STORAGE && readingVault ->
                        ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE)
                    else -> ManualBackupFileResult.Failure(result.error)
                }
            }
        } catch (_: BackupAuthorizationRevoked) {
            return ManualBackupFileResult.AuthorizationRevoked
        } finally {
            if (!published) workspace?.let { directory ->
                try { removeManualWorkspace(directory) } catch (_: java.io.IOException) {
                    // A dead process's lease lets the next process retry cleanup.
                }
            }
        }
    }

    private suspend fun decodePayload(stored: ByteArray, password: CharArray?, authorization: BackupAuthorization? = null,
        accessingSavedPassword: (Boolean) -> Unit,
    ): ManualBackupResult<ByteArray> = bytePayload(authorization) { check ->
        if (stored.size.toLong() > config.maxStoredBytes) fail(ManualBackupError.TOO_LARGE)
        when {
            isEncryptedRestore(stored) -> {
                PasswordEnvelope.validateStructure(stored, stored.size.toLong(),
                    config.maxStoredBytes, config.maxDecodedBytes)
                fun decodeWith(secret: CharArray?) = PasswordEnvelope.decrypt(stored,
                    secret ?: fail(ManualBackupError.PASSWORD_REQUIRED),
                    config.maxStoredBytes, config.maxDecodedBytes, check)
                if (password != null) decodeWith(password) else {
                    accessingSavedPassword(true)
                    locked {
                        check()
                        withSavedPassword {
                            // Scope recoverable STORAGE to entering the vault and reading its secret.
                            accessingSavedPassword(false)
                            decodeWith(it)
                        }
                    }
                }
            }
            BackupCompression.recognizes(stored) -> BackupCompression.decompress(stored, config.maxDecodedBytes, check)
            else -> {
                if (stored.size.toLong() > config.maxDecodedBytes) fail(ManualBackupError.TOO_LARGE)
                stored.copyOf()
            }
        }
    }

    private fun isEncryptedRestore(prefix: ByteArray): Boolean =
        PasswordEnvelope.recognizes(prefix).also { encrypted ->
            if (!encrypted && config.requireEncryptedRestore) fail(ManualBackupError.INVALID_BACKUP)
        }

    private suspend fun bytePayload(
        authorization: BackupAuthorization?,
        transform: suspend (check: () -> Unit) -> ByteArray,
    ): ManualBackupResult<ByteArray> {
        var output: ByteArray? = null
        var delivered = false
        try {
            val result = operation { ensureActive ->
                val check = { ensureActive(); authorization?.check(); Unit }
                check()
                transform(check).also {
                    output = it
                    check()
                }
            }
            currentCoroutineContext().ensureActive()
            authorization?.check()
            delivered = true
            return result
        } finally {
            if (!delivered) output?.fill(0)
        }
    }

    private fun validateNewPassword(password: CharArray, confirmation: CharArray) {
        if (!config.passwordPolicy.validate(password, weakPasswordTerms = config.weakPasswordTerms).isValid)
            fail(ManualBackupError.PASSWORD_POLICY)
        if (!passwordsEqual(password, confirmation)) fail(ManualBackupError.CONFIRMATION_MISMATCH)
    }

    private suspend fun <T> locked(action: () -> T): T {
        val coroutine = currentCoroutineContext()
        return mutex.withLock { store.withManualLock { coroutine.ensureActive(); action() } }
    }

    private inline fun <T> withSavedPassword(action: (CharArray?) -> T): T {
        val saved = store.manualPassword()
        try { return action(saved) } finally { saved?.fill('\u0000') }
    }

    private suspend fun <T> operation(action: suspend (() -> Unit) -> T): ManualBackupResult<T> = withContext(Dispatchers.IO) {
        val coroutine = currentCoroutineContext()
        try {
            ManualBackupResult.Success(action { coroutine.ensureActive() })
        } catch (error: ManualFailure) {
            ManualBackupResult.Failure(error.error)
        } catch (error: SyncException) {
            ManualBackupResult.Failure(ManualBackupError.STORAGE)
        } catch (error: java.io.IOException) {
            ManualBackupResult.Failure(ManualBackupError.STORAGE)
        } catch (error: android.system.ErrnoException) {
            ManualBackupResult.Failure(ManualBackupError.STORAGE)
        } catch (error: SecurityException) {
            ManualBackupResult.Failure(ManualBackupError.STORAGE)
        } catch (error: PasswordEnvelope.Failure) {
            ManualBackupResult.Failure(when (error.reason) {
                PasswordEnvelope.Reason.MALFORMED -> ManualBackupError.INVALID_BACKUP
                PasswordEnvelope.Reason.UNSUPPORTED -> ManualBackupError.UNSUPPORTED_FORMAT
                PasswordEnvelope.Reason.AUTHENTICATION -> ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED
                PasswordEnvelope.Reason.SIZE -> ManualBackupError.TOO_LARGE
                PasswordEnvelope.Reason.PASSWORD -> ManualBackupError.PASSWORD_POLICY
                PasswordEnvelope.Reason.CRYPTO -> ManualBackupError.CRYPTO
            })
        }
    }

    private class ManualFailure(val error: ManualBackupError) : Exception()
    private fun fail(error: ManualBackupError): Nothing = throw ManualFailure(error)

    private companion object { val locks = Array(32) { Mutex() } }
}

internal fun manualPasswordScope(applicationId: String, datasetNamespace: String): String =
    sha256("manual-password-v1\u0000$applicationId\u0000$datasetNamespace")

internal fun passwordsEqual(first: CharArray, second: CharArray): Boolean {
    var difference = first.size xor second.size
    for (index in first.indices) difference = difference or (first[index].code xor (second.getOrNull(index)?.code ?: 0))
    return difference == 0
}
