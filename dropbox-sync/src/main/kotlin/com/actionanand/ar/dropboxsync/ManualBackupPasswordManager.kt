package com.actionanand.ar.dropboxsync

import android.content.Context
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Creating a manager opts this application dataset into manual password persistence. */
data class ManualBackupPasswordConfig(
    val datasetNamespace: String,
    val maxStoredBytes: Long,
    val maxDecodedBytes: Long,
    val passwordProtectionEnabled: Boolean = true,
    val compressionEnabled: Boolean = false,
    val passwordPolicy: PasswordPolicy = PasswordPolicy(),
    val weakPasswordTerms: Set<String> = emptySet(),
) {
    init {
        require(datasetNamespace.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(maxStoredBytes > 0 && maxDecodedBytes > 0)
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
class ManualBackupPasswordManager(context: Context, config: ManualBackupPasswordConfig) {
    val config = config.copy(weakPasswordTerms = java.util.Collections.unmodifiableSet(config.weakPasswordTerms.toSet()))
    private val scope = manualPasswordScope(context.packageName, config.datasetNamespace)
    private val store = DeviceStore(context.applicationContext, scope)
    private val mutex = locks[(scope.hashCode() and Int.MAX_VALUE) % locks.size]

    suspend fun passwordState(): ManualBackupResult<ManualBackupPasswordState> = operation {
        locked {
            withSavedPassword {
                if (it == null) ManualBackupPasswordState.NOT_CONFIGURED else ManualBackupPasswordState.CONFIGURED
            }
        }
    }

    suspend fun setPassword(password: CharArray, confirmation: CharArray): ManualBackupResult<Unit> = operation { check ->
        validateNewPassword(password, confirmation)
        locked {
            withSavedPassword { if (it != null) fail(ManualBackupError.ALREADY_CONFIGURED) }
            check()
            store.saveManualPassword(password, reset = false)
        }
    }

    suspend fun changePassword(current: CharArray, password: CharArray, confirmation: CharArray): ManualBackupResult<Unit> =
        operation { check ->
            validateNewPassword(password, confirmation)
            locked {
                withSavedPassword { saved ->
                    if (saved == null) fail(ManualBackupError.SETUP_REQUIRED)
                    if (!passwordsEqual(saved, current)) fail(ManualBackupError.CURRENT_PASSWORD_INCORRECT)
                }
                check()
                store.saveManualPassword(password, reset = false)
            }
        }

    /** Call only after explicit consent. Existing backup files retain their original passwords. */
    suspend fun resetPassword(password: CharArray, confirmation: CharArray, confirmed: Boolean): ManualBackupResult<Unit> =
        operation { check ->
            if (!confirmed) fail(ManualBackupError.RESET_CONFIRMATION_REQUIRED)
            validateNewPassword(password, confirmation)
            locked {
                check()
                store.saveManualPassword(password, reset = true)
            }
        }

    suspend fun encode(payload: ByteArray): ManualBackupResult<ByteArray> = operation { check ->
        if (payload.size.toLong() > config.maxDecodedBytes) fail(ManualBackupError.TOO_LARGE)
        if (!config.passwordProtectionEnabled && (BackupCompression.recognizes(payload) || PasswordEnvelope.recognizes(payload)))
            fail(ManualBackupError.INVALID_BACKUP)
        when {
            config.passwordProtectionEnabled -> locked {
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

    /** An explicit password is used only for this call. Plaintext and ARGZ never open the vault. */
    suspend fun decode(stored: ByteArray, password: CharArray? = null): ManualBackupResult<ByteArray> =
        decodePayload(stored, password) {}

    /**
     * Read the selected file and classify password prompts after public framing and size checks.
     * An explicit password bypasses saved credentials and is never persisted.
     */
    suspend fun decodeForRestore(stored: ByteArray, password: CharArray? = null): ManualBackupRestoreResult {
        var accessingSavedPassword = false
        return when (val result = decodePayload(stored, password) { accessingSavedPassword = it }) {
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

    private suspend fun decodePayload(stored: ByteArray, password: CharArray?,
        accessingSavedPassword: (Boolean) -> Unit,
    ): ManualBackupResult<ByteArray> {
        var decoded: ByteArray? = null
        try {
            return operation { check ->
                if (stored.size.toLong() > config.maxStoredBytes) fail(ManualBackupError.TOO_LARGE)
                when {
                    PasswordEnvelope.recognizes(stored) -> {
                        PasswordEnvelope.validateStructure(stored, stored.size.toLong(),
                            config.maxStoredBytes, config.maxDecodedBytes)
                        fun decodeWith(secret: CharArray?) = PasswordEnvelope.decrypt(stored,
                            secret ?: fail(ManualBackupError.PASSWORD_REQUIRED),
                            config.maxStoredBytes, config.maxDecodedBytes, check)
                        if (password != null) decodeWith(password) else {
                            accessingSavedPassword(true)
                            locked {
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
                }.also { decoded = it }
            }
        } catch (cancelled: CancellationException) {
            // withContext can discard the result at the dispatch back to the caller.
            decoded?.fill(0)
            throw cancelled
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
