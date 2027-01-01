package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap

/** Save each state transition atomically. Treat malformed state as a storage error. */
interface SyncJournal {
    fun read(): JournalState
    fun write(state: JournalState)
}

data class JournalState(
    val baseline: String? = null,
    val lastSuccessAt: Long? = null,
    val owned: List<BackupFile> = emptyList(),
    val pending: PendingBackup? = null,
    val remoteToken: String? = null,
    val contestedUploads: Set<String> = emptySet(),
    val reviewedConflictToken: String? = null,
    val lastAttemptAt: Long? = null,
    val lastRestoredAt: Long? = null,
)

data class PendingBackup(
    val path: String,
    val hash: String,
    val size: Long,
    val fingerprint: String,
    val previous: List<BackupFile>,
    val receipt: BackupFile? = null,
    val rotation: Boolean = false,
    val verifiedRotation: Boolean = false,
)

interface BackupProtection {
    fun encrypted(bytes: ByteArray): Boolean
    fun decode(bytes: ByteArray, password: CharArray?): ByteArray
    fun encode(bytes: ByteArray, password: CharArray?): ByteArray
}

interface StreamingBackupProtection : BackupProtection {
    fun isStreaming(source: java.io.File): Boolean
    fun encryptFile(source: java.io.File, destination: java.io.File, password: CharArray, limit: Long, checkpoint: () -> Unit)
    fun decryptFile(source: java.io.File, destination: java.io.File, password: CharArray, limit: Long, checkpoint: () -> Unit)
}

/** One engine operation at a time per journal. Android facade supplies serialization and session checks. */
class BackupEngine<T : Any>(
    private val config: DropboxSyncConfig,
    private val adapter: BackupDataAdapter<T>,
    private val remote: BackupRemote,
    private val journal: SyncJournal,
    private val protection: BackupProtection,
    private val active: () -> Unit,
    private val stage: (SyncStage) -> Unit = {},
) {
    /** A host may pause retransmission while still allowing verification of a possible remote commit. */
    var mayResumePendingUpload: (PendingBackup) -> Boolean = { true }
    private data class Inspection<T>(
        val files: List<BackupFile>,
        val latest: BackupFile?,
        val incoming: T?,
        val local: T,
        val check: ChangeCheck,
        val reviewedConflict: Boolean,
    )

    class PreparedRestore<T : Any> internal constructor(
        val ticket: RestoreTicket,
        internal val localFingerprint: String,
        internal val files: List<BackupFile>,
        internal val incoming: T,
    )

    private object VerifiedEncryptedReviews {
        // PreparedRestore uses object identity. Weak keys release discarded reviews without retaining their data.
        private val reviews = Collections.synchronizedSet(
            Collections.newSetFromMap(WeakHashMap<PreparedRestore<*>, Boolean>()),
        )

        fun record(review: PreparedRestore<*>) {
            reviews.add(review)
        }

        operator fun contains(review: PreparedRestore<*>): Boolean = review in reviews
    }

    suspend fun list(): List<BackupFile> {
        checkpoint(SyncStage.LISTING)
        val files = remote.list()
        if (files.map { it.id }.toSet().size != files.size ||
            files.map { it.path }.toSet().size != files.size) fail(SyncError.REMOTE_CHANGED)
        return files.sortedWith(compareByDescending<BackupFile> { it.modifiedAtMillis }.thenByDescending { it.path })
    }

    suspend fun check(password: CharArray?): ChangeCheck = inspect(password).check

    /** Optional advisory stage callback. No payload data or estimates are emitted. */
    var onPayloadStage: (BackupPayloadStage) -> Unit = {}

    /** Reports the revision that requires a password after its public framing has been checked. */
    suspend fun check(password: CharArray?, onPasswordRequired: (BackupFile) -> Unit): ChangeCheck =
        inspect(password, onPasswordRequired).check

    suspend fun sync(
        password: CharArray?,
        chooseLocal: ConflictTicket? = null,
        force: Boolean = false,
        newPassword: CharArray? = null,
        pendingPassword: CharArray? = null,
        commitPassword: (() -> Unit)? = null,
    ): BackupOutcome {
        if (config.passwordProtectionEnabled && password == null) fail(SyncError.SETUP_REQUIRED)
        recover(password, pendingPassword, commitPassword)?.let { return it }
        val inspection = inspect(password)
        val check = inspection.check
        if (chooseLocal != null) {
            if (check.decision != SyncDecision.CONFLICT || chooseLocal.remote != inspection.latest ||
                chooseLocal.remoteToken != remoteToken(inspection.files)) fail(SyncError.REMOTE_CHANGED)
            if (chooseLocal.localFingerprint != fingerprint(inspection.local)) fail(SyncError.LOCAL_CHANGED)
        }
        val canForce = check.decision == SyncDecision.CURRENT || check.decision == SyncDecision.UPLOAD
        val activateEncryption = canForce && password != null && inspection.latest?.let {
            !isEncrypted(it)
        } == true
        val needsFixedName = config.singleBackupMode && inspection.latest != null &&
            !inspection.latest.path.equals(config.fixedBackupPath, ignoreCase = true)
        val shouldUpload = chooseLocal != null || check.decision == SyncDecision.UPLOAD ||
            ((force || activateEncryption || needsFixedName) && canForce)
        if (!shouldUpload) {
            if (check.decision == SyncDecision.CURRENT &&
                fingerprint(validated(adapter.snapshot())) != fingerprint(inspection.local)) {
                return BackupOutcome(check.copy(decision = SyncDecision.UPLOAD))
            }
            if (check.decision == SyncDecision.CURRENT && inspection.latest != null) {
                save(journal.read().copy(baseline = fingerprint(inspection.local), lastSuccessAt = System.currentTimeMillis(),
                    remoteToken = remoteToken(inspection.files)))
            }
            // A comparison is read-only on Dropbox. Retention may delete files only
            // after this operation has uploaded and verified a fresh recovery point.
            return BackupOutcome(check)
        }
        val targetPassword = newPassword ?: password
        val logical = fingerprint(inspection.local)
        checkpoint(SyncStage.VERIFYING)
        return withPayload(inspection.local, logical, targetPassword) { payload ->
            val name = if (config.singleBackupMode) config.fixedBackupName else
                "${config.backupFilePrefix}-${System.currentTimeMillis()}-${UUID.randomUUID()}.${config.backupFileExtension}"
            val path = "${config.dropboxDirectory}/$name"
            val replaced = if (config.singleBackupMode) inspection.files.singleOrNull {
                it.path.equals(path, ignoreCase = true)
            } else null
            // A fixed-name file other than the reviewed head must not be silently overwritten.
            if (replaced != null && replaced != inspection.latest) fail(SyncError.REMOTE_CHANGED)
            val pending = PendingBackup(path, payload.hash, payload.size, logical,
                inspection.files, rotation = newPassword != null)
            try {
                payload.retain?.invoke(pending)
                if (list() != inspection.files) fail(SyncError.REMOTE_CHANGED)
                if (fingerprint(adapter.snapshot()) != logical) fail(SyncError.LOCAL_CHANGED)
                (adapter as? BackupUploadObserver)?.onUploadStarted(logical)
                // Mark the transfer before a receipt can survive cancellation. From here
                // the host must pause any remaining pending bytes on deliberate cancellation.
                checkpoint(SyncStage.UPLOADING)
                save(journal.read().copy(pending = pending))
            } catch (error: Exception) {
                if (payload.retain != null) {
                    // A failed journal write can be ambiguous. Keep the bytes if the receipt survived it.
                    try {
                        if (journal.read().pending == null) (remote as PreparedPayloadBackupRemote).discardPending(pending)
                    } catch (cleanup: SyncException) {
                        error.addSuppressed(cleanup)
                    }
                }
                throw error
            }
            currentCoroutineContext().ensureActive()
            active()
            val uploaded = payload.upload(pending, replaced)
            requireReceipt(pending, uploaded)
            val withReceipt = pending.copy(receipt = uploaded)
            save(journal.read().copy(pending = withReceipt))
            val cleanupWarning = finish(withReceipt, uploaded, targetPassword, own = true,
                allowCleanup = newPassword == null && !inspection.reviewedConflict &&
                    (chooseLocal == null || (config.retentionScope == RetentionScope.MANAGED_DIRECTORY &&
                        (config.effectiveRetentionCount ?: 0) >= 2 && journal.read().contestedUploads.isEmpty())),
                commitPassword = commitPassword)
            val localChanged = try {
                fingerprint(validated(adapter.snapshot())) != logical
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                true
            }
            val decision = if (localChanged) SyncDecision.UPLOAD else SyncDecision.CURRENT
            BackupOutcome(ChangeCheck(decision, uploaded), uploaded, cleanupWarning)        }
    }

    private class UploadPayload(
        val size: Long,
        val hash: String,
        val retain: (suspend (PendingBackup) -> Unit)?,
        val upload: suspend (PendingBackup, BackupFile?) -> BackupFile,
    )

    private fun preparedPayload(
        size: Long, hash: String, resumable: Boolean, source: () -> java.io.InputStream,
        upload: suspend (PendingBackup, BackupFile?) -> BackupFile,
    ): UploadPayload {
        val recovery = (remote as? PreparedPayloadBackupRemote)?.takeIf { resumable }
            ?: return UploadPayload(size, hash, null, upload)
        return UploadPayload(size, hash, { pending -> source().use { recovery.retainPending(pending, it) } }) { pending, _ ->
            recovery.resumePending(pending) ?: fail(SyncError.PENDING_UPLOAD)
        }
    }

    private suspend fun <R> withPayload(
        snapshot: T, logical: String, password: CharArray?,
        resumable: Boolean = true,
        action: suspend (UploadPayload) -> R,
    ): R {
        onPayloadStage(BackupPayloadStage.PREPARING)
        val transport = remote as? FileBackupRemote
        if (adapter is FileBackupDataAdapter<T>) {
            if (transport == null) fail(SyncError.CAPACITY_OR_ADAPTER)
            return withTemporary(transport) { file ->
                adapter.encodeTo(snapshot, file)
                if (!config.compressionEnabled) validateSize(file.length())
                validateDecodedSize(file.length(), compressed = config.compressionEnabled)
                if (encryptedPrefix(file) || BackupCompression.recognizes(prefix(file)) ||
                    fingerprint(validated(adapter.decodeFrom(file))) != logical) fail(SyncError.INVALID_BACKUP)
                if (config.compressionEnabled) {
                    return@withTemporary withCompressedFile(transport, file, password, resumable, action)
                }
                if (password != null && file.length() > DropboxSyncConfig.MAX_BYTES - PasswordEnvelope.V1_OVERHEAD_BYTES) {
                    onPayloadStage(BackupPayloadStage.ENCRYPTING)
                    val streaming = protection as? StreamingBackupProtection ?: fail(SyncError.CAPACITY_OR_ADAPTER)
                    val coroutine = currentCoroutineContext()
                    return@withTemporary withTemporary(transport) { encrypted ->
                        streaming.encryptFile(file, encrypted, password, config.effectiveMaxBackupBytes) {
                            coroutine.ensureActive()
                            active()
                        }
                        submitFile(transport, encrypted, resumable, action)
                    }
                }
                if (password != null) {
                    onPayloadStage(BackupPayloadStage.ENCRYPTING)
                    val plaintext = file.readBytes()
                    val encrypted = try { protection.encode(plaintext, password) } finally { plaintext.fill(0) }
                    validateArraySize(encrypted.size.toLong())
                    file.writeBytes(encrypted)
                }
                submitFile(transport, file, resumable, action)
            }
        }
        val data = adapter.encode(snapshot)
        if (config.compressionEnabled) onPayloadStage(if (password == null) BackupPayloadStage.COMPRESSING else BackupPayloadStage.PROTECTING)
        else if (password != null) onPayloadStage(BackupPayloadStage.ENCRYPTING)
        if (!config.compressionEnabled) validateArraySize(data.size.toLong())
        validateDecodedSize(data.size.toLong(), compressed = config.compressionEnabled)
        val checkpoint = payloadCheckpoint()
        val payload = if (config.compressionEnabled) {
            if (BackupCompression.recognizes(data) || arrayEncrypted(data)) fail(SyncError.INVALID_BACKUP)
            val storedLimit = minOf(config.effectiveMaxBackupBytes, DropboxSyncConfig.MAX_BYTES)
            compression { if (password == null) BackupCompression.compress(data, storedLimit, checkpoint)
                else PasswordEnvelope.encrypt(data, password, storedLimit, true, decodedLimit(true), checkpoint) }
        } else {
            if (BackupCompression.recognizes(data)) fail(SyncError.INVALID_BACKUP)
            protection.encode(data, password)
        }
        validateArraySize(payload.size.toLong())
        if (fingerprint(validated(adapter.decode(data))) != logical) fail(SyncError.INVALID_BACKUP)
        val hash = DropboxContentHash.of(payload.inputStream(), checkpoint)
        return action(preparedPayload(payload.size.toLong(), hash, resumable, payload::inputStream) { pending, replaced ->
            if (replaced == null) remote.uploadNew(pending.path, payload) else remote.replaceIfCurrent(replaced, payload)
        })
    }

    private suspend fun <R> withCompressedFile(
        transport: FileBackupRemote, source: File, password: CharArray?, resumable: Boolean,
        action: suspend (UploadPayload) -> R,
    ): R {
        val checkpoint = payloadCheckpoint()
        val limit = config.effectiveMaxBackupBytes
        onPayloadStage(BackupPayloadStage.COMPRESSING)
        return withTemporary(transport) { frame ->
            compression {
                source.inputStream().use { input ->
                    frame.outputStream().use { BackupCompression.compress(input, source.length(), it, limit, checkpoint) }
                }
            }
            if (password == null) return@withTemporary submitFile(transport, frame, resumable, action)
            onPayloadStage(BackupPayloadStage.ENCRYPTING)
            withTemporary(transport) { encrypted ->
                compression {
                    frame.inputStream().use { input ->
                        encrypted.outputStream().use {
                            StreamingEnvelope.encryptCompressedPayload(input, frame.length(), it, password, limit, checkpoint)
                        }
                    }
                }
                submitFile(transport, encrypted, resumable, action)
            }
        }
    }

    private suspend fun <R> submitFile(transport: FileBackupRemote, file: java.io.File, resumable: Boolean,
        action: suspend (UploadPayload) -> R,
    ): R {
        validateSize(file.length())
        return action(preparedPayload(file.length(), hashFile(file), resumable, file::inputStream) { pending, replaced ->
            if (resumable && transport is RecoverableFileBackupRemote) transport.uploadPending(pending, file)
            else if (replaced == null) transport.uploadNew(pending.path, file) else transport.replaceIfCurrent(replaced, file)
        })
    }

    /** Review only exact revisions in the configured filename identity and retention scope. */
    suspend fun reviewPasswordReset(previous: PasswordResetState? = null): PasswordResetState {
        val history = journal.read()
        if (history.pending != null) fail(SyncError.PENDING_UPLOAD)
        val files = list()
        val found = previous?.let { reset -> files.singleOrNull { it.path.equals(reset.recoveryPath, ignoreCase = true) } }
        val recovery = found?.takeIf { file ->
            previous?.attempted?.let { attempt ->
                file.path.equals(attempt.path, ignoreCase = true) && file.size == attempt.size &&
                    file.contentHash == attempt.hash && (previous.recovery == null || previous.recovery == file)
            } == true
        }
        // If an upload completed after a lost response with a different receipt, or a verified
        // recovery revision changed, the renewed review needs a different recovery path.
        val reuseAttempt = previous != null && (recovery != null || (found == null && previous.recovery == null))
        val attempt = previous?.attempted.takeIf { reuseAttempt }
        val recoveryPath = previous?.recoveryPath.takeIf { reuseAttempt } ?:
            "${config.dropboxDirectory}/${config.backupFilePrefix}-${System.currentTimeMillis()}-${UUID.randomUUID()}" +
                ".${config.backupFileExtension}"
        val owned = history.owned.toSet()
        val candidates = files.filter { file ->
            file != recovery && config.isManagedBackupPath(file.path) &&
                (file in owned || (config.retentionScope == RetentionScope.MANAGED_DIRECTORY && recognizedResetBackup(file)))
        }
        if (files.isNotEmpty() && candidates.isEmpty() && previous == null) fail(SyncError.INVALID_SELECTION)
        val empty = recovery == null && adapter.isEmpty(validated(adapter.snapshot()))
        // A reset without a recovery copy cannot leave a protected head outside its deletion scope.
        if (empty && files.any { config.isManagedBackupPath(it.path) && it !in candidates })
            fail(SyncError.INVALID_SELECTION)
        return PasswordResetState(files, candidates, recoveryPath, empty, attempt, previous?.recovery.takeIf { reuseAttempt })
            .withVerifiedDeletions(previous?.verifiedDeletions.orEmpty())
    }

    private suspend fun recognizedResetBackup(file: BackupFile): Boolean = try {
        // Reset eligibility validates the format and ownership without restoring host data.
        decode(file, null, requireEncrypted = false)
        true
    } catch (error: SyncException) {
        when (error.error) {
            SyncError.PASSWORD_REQUIRED -> true
            SyncError.INVALID_BACKUP, SyncError.TOO_LARGE -> false
            else -> throw error
        }
    }

    /** Every mutation has an exact persisted intent before it is sent to the provider. */
    suspend fun resetPassword(
        initial: PasswordResetState, password: CharArray, persist: (PasswordResetState) -> Unit,
    ): PasswordResetOutcome {
        var state = initial
        fun record(next: PasswordResetState, removed: BackupFile? = null) {
            active()
            val recorded = next.withVerifiedDeletions(state.verifiedDeletions + listOfNotNull(removed))
            persist(recorded)
            state = recorded
        }
        var files = list()
        val recoveryOnRemote = files.singleOrNull { it.path.equals(state.recoveryPath, ignoreCase = true) }
        // Reconcile only the one persisted operation whose response may have been lost.
        if (!state.emptyLocal && state.recovery == null && recoveryOnRemote != null) {
            val attempt = state.attempted ?: fail(SyncError.REMOTE_CHANGED)
            requireReceipt(attempt, recoveryOnRemote)
            if (files.filterNot { it == recoveryOnRemote } != state.reviewed.filterNot { it == recoveryOnRemote })
                fail(SyncError.REMOTE_CHANGED)
            verifyPasswordResetRecovery(recoveryOnRemote, attempt, password)
            record(state.copy(reviewed = files, recovery = recoveryOnRemote))
        }
        val deleting = state.deleting
        if (deleting != null && files == state.reviewed - deleting) {
            record(state.copy(reviewed = files, candidates = state.candidates - deleting, deleting = null), deleting)
        }
        if (files != state.reviewed) fail(SyncError.REMOTE_CHANGED)
        if (state.emptyLocal) {
            if (!adapter.isEmpty(validated(adapter.snapshot()))) fail(SyncError.LOCAL_CHANGED)
        } else if (state.recovery == null) {
            val snapshot = validated(adapter.snapshot())
            if (adapter.isEmpty(snapshot)) fail(SyncError.LOCAL_CHANGED)
            val logical = fingerprint(snapshot)
            checkpoint(SyncStage.VERIFYING)
            withPayload(snapshot, logical, password, resumable = false) { payload ->
                if (list() != state.reviewed) fail(SyncError.REMOTE_CHANGED)
                if (fingerprint(validated(adapter.snapshot())) != logical) fail(SyncError.LOCAL_CHANGED)
                val attempt = PendingBackup(state.recoveryPath, payload.hash, payload.size, logical, emptyList())
                record(state.copy(attempted = attempt))
                checkpoint(SyncStage.UPLOADING)
                val receipt = payload.upload(attempt, null)
                requireReceipt(attempt, receipt)
                verifyPasswordResetRecovery(receipt, attempt, password)
                files = list()
                if (files.filterNot { it == receipt } != state.reviewed || receipt !in files)
                    fail(SyncError.REMOTE_CHANGED)
                record(state.copy(reviewed = files, recovery = receipt))
            }
        } else {
            verifyPasswordResetRecovery(requireNotNull(state.recovery), requireNotNull(state.attempted), password)
        }
        for (file in state.candidates.asReversed()) {
            if (file !in state.reviewed || !config.isManagedBackupPath(file.path) || file == state.recovery ||
                (config.retentionScope == RetentionScope.OWNED_ONLY && file !in journal.read().owned))
                fail(SyncError.INVALID_SELECTION)
            checkpoint(SyncStage.RETENTION)
            if (list() != state.reviewed) fail(SyncError.REMOTE_CHANGED)
            if (state.emptyLocal && !adapter.isEmpty(validated(adapter.snapshot()))) fail(SyncError.LOCAL_CHANGED)
            record(state.copy(deleting = file))
            remote.deleteIfCurrent(file)
            files = list()
            if (files != state.reviewed - file) fail(SyncError.REMOTE_CHANGED)
            record(state.copy(reviewed = files, candidates = state.candidates - file, deleting = null), file)
        }
        if (list() != state.reviewed) fail(SyncError.REMOTE_CHANGED)
        return PasswordResetOutcome(state.recovery)
    }

    private suspend fun verifyPasswordResetRecovery(file: BackupFile, attempt: PendingBackup, password: CharArray) {
        checkpoint(SyncStage.VERIFYING)
        if (!isEncrypted(file) || fingerprint(decode(file, password)) != attempt.fingerprint)
            fail(SyncError.INVALID_BACKUP)
    }

    /** Publish the new baseline only after the reset has finished its reviewed remote operations. */
    fun finishPasswordReset(state: PasswordResetState) {
        val recovery = state.recovery
        val history = journal.read()
        val resolved = state.verifiedDeletions.flatMap(::contestMarkers).toSet()
        val stillPresent = state.reviewed.flatMap(::contestMarkers).toSet()
        save(JournalState(
            baseline = recovery?.let { state.attempted?.fingerprint },
            lastSuccessAt = recovery?.let { System.currentTimeMillis() },
            owned = (history.owned.filter { it in state.reviewed } + listOfNotNull(recovery)).distinct(),
            remoteToken = remoteToken(state.reviewed),
            contestedUploads = history.contestedUploads - (resolved - stillPresent),
        ))
    }

    private fun contestMarkers(file: BackupFile) =
        listOf(file.id, "path:" + file.path.lowercase(java.util.Locale.ROOT))

    suspend fun preview(file: BackupFile, password: CharArray?): PreparedRestore<T> =
        prepareRestoreFromRemote(file, password = password)

    /** Look up an owned password only for an encrypted, verified file and clear it after decoding. */
    suspend fun previewWithSavedPassword(file: BackupFile, readPassword: () -> CharArray?): PreparedRestore<T> =
        prepareRestoreFromRemote(file, readPassword = readPassword)

    /** Prepare a comparison review only while the compared file remains the reviewable head. */
    suspend fun previewCurrent(file: BackupFile, readPassword: () -> CharArray?): PreparedRestore<T> =
        prepareRestoreFromRemote(file, requireCurrent = true, readPassword = readPassword)

    /** A temporary password can authenticate the compared head without changing saved credentials. */
    suspend fun previewCurrent(file: BackupFile, password: CharArray): PreparedRestore<T> =
        prepareRestoreFromRemote(file, password = password, requireCurrent = true, verifyRemoteAfterRead = true)

    private suspend fun prepareRestoreFromRemote(
        file: BackupFile,
        password: CharArray? = null,
        requireCurrent: Boolean = false,
        verifyRemoteAfterRead: Boolean = false,
        readPassword: (() -> CharArray?)? = null,
    ): PreparedRestore<T> {
        val requireEncrypted = config.requireEncryptedRestore
        val review = prepareRestore(file, requireCurrent, verifyRemoteAfterRead) {
            decode(file, password, requireEncrypted, readPassword)
        }
        if (requireEncrypted) VerifiedEncryptedReviews.record(review)
        return review
    }

    private suspend fun prepareRestore(
        file: BackupFile, requireCurrent: Boolean = false, verifyRemoteAfterRead: Boolean = false, read: suspend () -> T,
    ): PreparedRestore<T> {
        val files = list()
        if (file !in files) fail(SyncError.REMOTE_CHANGED)
        if (requireCurrent && reviewableHead(files, journal.read()) != file) fail(SyncError.REMOTE_CHANGED)
        val incoming = read()
        val local = validated(adapter.snapshot())
        val details = adapter.previewRestore(local, incoming)
        val localFingerprint = fingerprint(local)
        if (verifyRemoteAfterRead && (list() != files || reviewableHead(files, journal.read()) != file)) {
            fail(SyncError.REMOTE_CHANGED)
        }
        currentCoroutineContext().ensureActive()
        active()
        return PreparedRestore(RestoreTicket(UUID.randomUUID().toString(), file, details, adapter.isEmpty(local)),
            localFingerprint, files, incoming)
    }

    /** Apply a prepared review. A strict engine requires a review authenticated under the strict policy. */
    suspend fun restore(prepared: PreparedRestore<T>, mode: RestoreMode): RestoreReport {
        if (config.requireEncryptedRestore && prepared !in VerifiedEncryptedReviews) fail(SyncError.INVALID_BACKUP)
        if ((mode == RestoreMode.MERGE && !prepared.ticket.preview.canMerge) ||
            (mode == RestoreMode.REPLACE && !prepared.ticket.preview.canReplace)) fail(SyncError.INVALID_SELECTION)
        if (list() != prepared.files) fail(SyncError.REMOTE_CHANGED)
        checkpoint(SyncStage.RESTORING)
        val coroutine = currentCoroutineContext()
        val result = adapter.applyRestore(prepared.incoming, mode, RestoreGuard { current ->
            coroutine.ensureActive()
            active()
            if (current != prepared.localFingerprint) fail(SyncError.LOCAL_CHANGED)
        })
        // The host transaction already committed. A metadata failure must not be reported as a failed restore.
        val pendingChanges = try {
            fingerprint(validated(adapter.snapshot())) != fingerprint(prepared.incoming)
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (_: Exception) { true }
        val report = result.copy(localChangesPending = pendingChanges)
        // Record the restored timestamp after the host transaction commits, even for an older backup.
        return try {
            val state = journal.read()
            val newestReviewable = prepared.files.firstOrNull { !state.isContested(it) } ?: prepared.files.firstOrNull()
            if (prepared.ticket.file != newestReviewable) {
                save(state.copy(lastRestoredAt = System.currentTimeMillis()))
                return report.copy(localChangesPending = true)
            }
            val token = remoteToken(prepared.files)
            save(state.copy(baseline = fingerprint(prepared.incoming), remoteToken = token,
                lastRestoredAt = System.currentTimeMillis(),
                reviewedConflictToken = token.takeIf { state.contestedUploads.isNotEmpty() }))
            report.copy(syncBaselineRecorded = true)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            report.copy(syncBaselineRecorded = false, localChangesPending = true)
        }
    }

    private fun reviewableHead(files: List<BackupFile>, state: JournalState): BackupFile? =
        files.firstOrNull { !state.isContested(it) }
            ?: files.firstOrNull().takeIf { state.reviewedConflictToken == remoteToken(files) }

    private suspend fun inspect(password: CharArray?, onPasswordRequired: (BackupFile) -> Unit = {}): Inspection<T> {
        val state = journal.read()
        val files = list()
        val token = remoteToken(files)
        val reviewed = state.reviewedConflictToken == token
        val latest = reviewableHead(files, state)
        val unresolved = !reviewed && (state.contestedUploads.any { !it.startsWith("path:") } ||
            files.any { state.isContested(it) })
        if (latest == null && unresolved) fail(SyncError.REMOTE_CHANGED)
        val local = validated(adapter.snapshot())
        val incoming = latest?.let { file ->
            try {
                decode(file, password)
            } catch (failure: SyncException) {
                if (!unresolved && failure.error in setOf(SyncError.PASSWORD_REQUIRED, SyncError.INCORRECT_PASSWORD_OR_TAMPERED)) {
                    onPasswordRequired(file)
                }
                throw failure
            }
        }
        val remoteChanged = state.remoteToken != token ||
            state.owned.associateBy { it.id }.let { owned -> files.any { file -> owned[file.id]?.let { it != file } == true } }
        val localFingerprint = fingerprint(local)
        val comparison = if (unresolved) SyncDecision.CONFLICT else SyncPolicy.decide(
            localFingerprint, incoming?.let(::fingerprint), state.baseline, adapter.isEmpty(local),
            incoming?.let(adapter::isEmpty) ?: false, remoteChanged,
        )
        // Other devices cannot see our journal exclusions. Publish a new head after confirmed restore.
        val decision = if (reviewed && comparison == SyncDecision.CURRENT && latest != files.firstOrNull())
            SyncDecision.UPLOAD else comparison
        val details = if (incoming != null && decision in setOf(SyncDecision.CONFLICT, SyncDecision.RESTORE_AVAILABLE))
            adapter.previewRestore(local, incoming) else null
        val conflict = if (decision == SyncDecision.CONFLICT && latest != null)
            ConflictTicket(latest, localFingerprint, token) else null
        return Inspection(files, latest, incoming, local, ChangeCheck(decision, latest, details, conflict),
            reviewed && state.contestedUploads.isNotEmpty())
    }

    private suspend fun recover(password: CharArray?, pendingPassword: CharArray?, commitPassword: (() -> Unit)?): BackupOutcome? {
        val pending = journal.read().pending ?: return null
        if (pending.verifiedRotation) {
            if (pendingPassword == null) fail(SyncError.PASSWORD_REQUIRED)
            active()
            (commitPassword ?: fail(SyncError.STORAGE))()
            save(journal.read().copy(pending = null))
            return BackupOutcome(ChangeCheck(SyncDecision.UPLOAD, pending.receipt), pending.receipt)
        }
        val files = list()
        val existing = files.singleOrNull { it.path.equals(pending.path, ignoreCase = true) }
        val previous = pending.previous.singleOrNull { it.path.equals(pending.path, ignoreCase = true) }
        var persisted = pending
        val candidate = if (existing == previous && pending.receipt == null) {
            if (files != pending.previous) fail(SyncError.REMOTE_CHANGED)
            if (!mayResumePendingUpload(pending)) fail(SyncError.PENDING_UPLOAD)
            val recovery = remote as? RecoverableFileBackupRemote ?: fail(SyncError.PENDING_UPLOAD)
            if (fingerprint(validated(adapter.snapshot())) != pending.fingerprint) fail(SyncError.LOCAL_CHANGED)
            if (pending.rotation && pendingPassword == null) fail(SyncError.PASSWORD_REQUIRED)
            checkpoint(SyncStage.UPLOADING)
            val resumed = if (config.passwordProtectionEnabled) {
                val guarded = recovery as? ProtectedFileBackupRecovery ?: fail(SyncError.PENDING_UPLOAD)
                guarded.resumeProtected(pending, ::encryptedPrefix)
            } else recovery.resumePending(pending)
            if (resumed == null) fail(SyncError.PENDING_UPLOAD)
            requireReceipt(pending, resumed)
            persisted = pending.copy(receipt = resumed)
            save(journal.read().copy(pending = persisted))
            resumed
        } else existing ?: fail(SyncError.PENDING_UPLOAD)
        requireReceipt(pending, candidate)
        if (pending.receipt != null && pending.receipt != candidate) fail(SyncError.REMOTE_CHANGED)
        val verificationPassword = if (pending.rotation) pendingPassword ?: fail(SyncError.PASSWORD_REQUIRED) else password
        finish(persisted, candidate, verificationPassword, own = persisted.receipt != null, allowCleanup = false,
            commitPassword = commitPassword)
        return if (pending.rotation || persisted !== pending)
            BackupOutcome(ChangeCheck(SyncDecision.UPLOAD, candidate), candidate) else null
    }

    /** Explicitly abandon the receipt while retaining every remote file. The next sync re-evaluates remote data. */
    suspend fun abandonPendingUpload() {
        val state = journal.read()
        val pending = state.pending ?: return
        val found = list().firstOrNull { it.path.equals(pending.path, ignoreCase = true) }
        if (pending.verifiedRotation) fail(SyncError.PENDING_UPLOAD)
        (remote as? RecoverableFileBackupRemote)?.discardPending(pending)
        (adapter as? BackupUploadObserver)?.onUploadAbandoned(pending.fingerprint)
        // A failed conditional update that left the reviewed revision intact needs no contested marker.
        if (pending.receipt == null && found != null && found in pending.previous) {
            save(state.copy(pending = null))
            return
        }
        save(state.copy(pending = null, contestedUploads = state.contestedUploads +
            ("path:" + pending.path.lowercase(java.util.Locale.ROOT)) + listOfNotNull(found?.id),
            reviewedConflictToken = null))
    }

    private suspend fun finish(
        pending: PendingBackup,
        file: BackupFile,
        password: CharArray?,
        own: Boolean,
        allowCleanup: Boolean,
        commitPassword: (() -> Unit)?,
    ): SyncError? {
        checkpoint(SyncStage.VERIFYING)
        // Verify the exact upload even when write protection and restore policy differ.
        if (fingerprint(decode(file, password, requireEncrypted = false)) != pending.fingerprint)
            fail(SyncError.INVALID_BACKUP)
        val files = list()
        if (file !in files) fail(SyncError.REMOTE_CHANGED)
        val replaced = pending.previous.singleOrNull { it.path.equals(pending.path, ignoreCase = true) }
        val previousOthers = pending.previous.filterNot { it == replaced }
        val unchanged = files.firstOrNull() == file && files.filterNot { it.id == file.id } == previousOthers &&
            (replaced == null || (replaced.id == file.id && replaced.revision != file.revision))
        if (unchanged) (adapter as? BackupUploadObserver)?.onUploadVerified(pending.fingerprint, System.currentTimeMillis())
        else (adapter as? BackupUploadObserver)?.onUploadAbandoned(pending.fingerprint)
        (remote as? RecoverableFileBackupRemote)?.discardPending(pending)
        val state = journal.read()
        val owned = if (own && unchanged) (state.owned.filter(files.toHashSet()::contains) + file).distinct()
            else state.owned
        val remainingMarkers = state.contestedUploads.filter { marker ->
            marker.startsWith("path:") && files.none {
                marker == "path:" + it.path.lowercase(java.util.Locale.ROOT)
            }
        }.toSet()
        if (unchanged && pending.rotation) {
            save(state.copy(pending = pending.copy(receipt = file, verifiedRotation = true),
                baseline = pending.fingerprint, lastSuccessAt = System.currentTimeMillis(),
                owned = owned, remoteToken = remoteToken(files), contestedUploads = remainingMarkers,
                reviewedConflictToken = null))
            active()
            (commitPassword ?: fail(SyncError.STORAGE))()
            save(journal.read().copy(pending = null))
            return null
        }
        save(state.copy(
            baseline = if (unchanged) pending.fingerprint else state.baseline,
            lastSuccessAt = if (unchanged) System.currentTimeMillis() else state.lastSuccessAt,
            owned = owned,
            pending = null,
            remoteToken = if (unchanged) remoteToken(files) else state.remoteToken,
            contestedUploads = if (unchanged) remainingMarkers else state.contestedUploads + file.id,
            reviewedConflictToken = null,
        ))
        if (!unchanged) fail(SyncError.REMOTE_CHANGED)
        // Protect the full prior set during password rotation, including older passwords.
        if (!own || file != files.firstOrNull() || !allowCleanup) return null
        return try {
            prune(files, owned, password, file)
            null
        } catch (error: SyncException) {
            error.error
        }
    }

    private suspend fun prune(files: List<BackupFile>, owned: List<BackupFile>, password: CharArray?, uploaded: BackupFile) {
        val keep = config.effectiveRetentionCount ?: return
        var expected = files
        // The opt-in scope includes valid matching snapshots from other devices and prior installs,
        // but never files outside the dedicated directory. Keep the default receipt-only policy.
        val ownedFiles = owned.toHashSet()
        val eligible = files.filter {
            it in ownedFiles || (config.retentionScope == RetentionScope.MANAGED_DIRECTORY && config.isManagedBackupPath(it.path))
        }
        val retained = if (config.singleBackupMode) {
            files.firstOrNull { it.path.equals(config.fixedBackupPath, ignoreCase = true) }?.let { listOf(it) }
                ?: return
        } else {
            val cutoff = eligible.getOrNull(keep - 1)?.modifiedAtMillis ?: return
            // Provider timestamps may have only second precision. Keep every file
            // tied at the cutoff instead of deleting by arbitrary filename order.
            eligible.filter { it.modifiedAtMillis >= cutoff }
        }
        // Never prune unless the verified upload itself is among the retained files.
        if (uploaded !in retained) fail(SyncError.REMOTE_CHANGED)
        val candidates = eligible.filterNot { it in retained }
        if (candidates.isEmpty()) return
        // Verify every retained recovery point before removing any old one.
        // Unknown encryption/passwords, invalid payloads and concurrent edits fail closed.
        for (file in retained) {
            if (!canPrune(file, password)) fail(SyncError.INVALID_BACKUP)
        }
        // Delete oldest first; validate each candidate with the host codec and exact revision.
        var protected = false
        for (file in candidates.asReversed()) {
            val valid = try { canPrune(file, password) } catch (error: SyncException) {
                if (error.error !in setOf(SyncError.INVALID_BACKUP, SyncError.TOO_LARGE)) throw error
                false
            }
            if (!valid) { protected = true; continue }
            checkpoint(SyncStage.RETENTION)
            if (list() != expected) fail(SyncError.REMOTE_CHANGED)
            remote.deleteIfCurrent(file)
            expected = expected - file
            val state = journal.read()
            save(state.copy(owned = state.owned - file, remoteToken = remoteToken(expected)))
        }
        if (protected) fail(SyncError.INVALID_BACKUP)
    }

    private suspend fun readVerified(file: BackupFile): ByteArray {
        checkpoint(SyncStage.DOWNLOADING)
        validateArraySize(file.size)
        val bytes = remote.download(file, minOf(config.effectiveMaxBackupBytes, DropboxSyncConfig.MAX_BYTES))
        checkpoint(SyncStage.VERIFYING)
        if (bytes.size.toLong() != file.size || DropboxContentHash.of(bytes.inputStream(), payloadCheckpoint()) != file.contentHash) fail(SyncError.INVALID_BACKUP)
        return bytes
    }

    private suspend fun canPrune(file: BackupFile, password: CharArray?): Boolean {
        return try {
            if (adapter is FileBackupDataAdapter<T>) withVerifiedFile(file) { source ->
                onPayloadStage(BackupPayloadStage.VALIDATING)
                if (encryptedPrefix(source) != (password != null)) false else {
                    readDecodedFile(source, password)
                    true
                }
            } else {
                val bytes = readVerified(file)
                onPayloadStage(BackupPayloadStage.VALIDATING)
                // Preserve snapshots protected by a different password or protection mode.
                if (arrayEncrypted(bytes) != (password != null)) false else {
                    readDecodedArray(bytes, password)
                    true
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: SyncException) {
            if (error.error !in setOf(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, SyncError.INVALID_BACKUP,
                    SyncError.UNSUPPORTED_ENCRYPTION, SyncError.PASSWORD_REQUIRED)) throw error
            false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun decode(
        file: BackupFile,
        password: CharArray?,
        requireEncrypted: Boolean = config.requireEncryptedRestore,
        readPassword: (() -> CharArray?)? = null,
    ): T {
        var owned: CharArray? = null
        return try {
            if (adapter is FileBackupDataAdapter<T>) withVerifiedFile(file) { source ->
                if (requireEncrypted || (readPassword != null && encryptedPrefix(source))) {
                    val header = filePrefix(source, 45)
                    checkRestoreEnvelope(header, source.length(), requireEncrypted)
                    if (readPassword != null) owned = readPassword()
                }
                readDecodedFile(source, owned ?: password, requireEncrypted)
            } else {
                val bytes = readVerified(file)
                if (requireEncrypted || (readPassword != null && arrayEncrypted(bytes))) {
                    checkRestoreEnvelope(bytes, bytes.size.toLong(), requireEncrypted)
                    if (readPassword != null) owned = readPassword()
                }
                readDecodedArray(bytes, owned ?: password, requireEncrypted)
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: SyncException) {
            throw error
        } catch (_: Exception) {
            fail(SyncError.INVALID_BACKUP)
        } finally {
            owned?.fill('\u0000')
        }
    }

    private fun checkRestoreEnvelope(prefix: ByteArray, size: Long, requireEncrypted: Boolean) {
        if (!PasswordEnvelope.recognizes(prefix)) {
            if (requireEncrypted) fail(SyncError.INVALID_BACKUP)
            return
        }
        compression {
            PasswordEnvelope.validateStructure(prefix, size, config.effectiveMaxBackupBytes, decodedLimit(false))
        }
    }

    private suspend fun readDecodedArray(bytes: ByteArray, password: CharArray?, requireEncrypted: Boolean = false): T {
        val checkpoint = payloadCheckpoint()
        val decoded = when {
            requireEncrypted || StreamingEnvelope.recognizesCompressed(bytes) -> {
                if (password == null) fail(SyncError.PASSWORD_REQUIRED)
                compression { PasswordEnvelope.decrypt(bytes, password, bytes.size.toLong(), decodedLimit(true), checkpoint) }
            }
            BackupCompression.recognizes(bytes) -> compression { BackupCompression.decompress(bytes, decodedLimit(true), checkpoint) }
            else -> protection.decode(bytes, password)
        }
        validateDecodedSize(decoded.size.toLong())
        return validated(adapter.decode(decoded))
    }

    private suspend fun readDecodedFile(source: File, password: CharArray?, requireEncrypted: Boolean = false): T {
        val fileAdapter = adapter as? FileBackupDataAdapter<T> ?: fail(SyncError.CAPACITY_OR_ADAPTER)
        val header = prefix(source)
        if (BackupCompression.recognizes(header) || StreamingEnvelope.recognizesCompressed(header)) {
            val transport = remote as? FileBackupRemote ?: fail(SyncError.CAPACITY_OR_ADAPTER)
            val checkpoint = payloadCheckpoint()
            return withTemporary(transport) { plaintext ->
                if (StreamingEnvelope.recognizesCompressed(header)) {
                    if (password == null) fail(SyncError.PASSWORD_REQUIRED)
                    withTemporary(transport) { frame ->
                        compression {
                            source.inputStream().use { input ->
                                frame.outputStream().use {
                                    StreamingEnvelope.decryptCompressedPayload(input, source.length(), it,
                                        password, config.effectiveMaxBackupBytes, checkpoint)
                                }
                            }
                        }
                        decompressFile(frame, plaintext, checkpoint)
                    }
                } else decompressFile(source, plaintext, checkpoint)
                validated(fileAdapter.decodeFrom(plaintext))
            }
        }
        val strictStreaming = requireEncrypted && StreamingEnvelope.recognizes(header)
        val streaming = (protection as? StreamingBackupProtection)?.takeIf { !requireEncrypted && it.isStreaming(source) }
        if (!strictStreaming && streaming == null) {
            decodeFileEnvelope(source, password, requireEncrypted)
            validateDecodedSize(source.length())
            return validated(fileAdapter.decodeFrom(source))
        }
        if (password == null) fail(SyncError.PASSWORD_REQUIRED)
        val transport = remote as? FileBackupRemote ?: fail(SyncError.CAPACITY_OR_ADAPTER)
        val checkpoint = payloadCheckpoint()
        return withTemporary(transport) { plaintext ->
            if (strictStreaming) {
                if (source.length() > (plaintext.parentFile?.usableSpace ?: 0L)) fail(SyncError.STORAGE)
                compression {
                    source.inputStream().use { input ->
                        plaintext.outputStream().use { output ->
                            StreamingEnvelope.decrypt(input, source.length(), output, password,
                                config.effectiveMaxBackupBytes, checkpoint)
                        }
                    }
                }
            } else {
                checkNotNull(streaming).decryptFile(source, plaintext, password, config.effectiveMaxBackupBytes, checkpoint)
            }
            validateDecodedSize(plaintext.length())
            validated(fileAdapter.decodeFrom(plaintext))
        }
    }

    private fun decompressFile(frame: File, plaintext: File, checkpoint: () -> Unit) = compression {
        frame.inputStream().use { input ->
            plaintext.outputStream().use {
                BackupCompression.decompress(input, it, frame.length(), decodedLimit(true), checkpoint)
            }
        }
    }

    private suspend fun decodeFileEnvelope(source: File, password: CharArray?, requireEncrypted: Boolean) {
        if (!requireEncrypted && !encryptedPrefix(source)) return
        if (password == null) fail(SyncError.PASSWORD_REQUIRED)
        validateArraySize(source.length())
        val stored = source.readBytes()
        val plaintext = if (requireEncrypted) {
            val checkpoint = payloadCheckpoint()
            compression { PasswordEnvelope.decrypt(stored, password, source.length(), decodedLimit(true), checkpoint) }
        } else protection.decode(stored, password)
        try {
            source.writeBytes(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    private suspend fun isEncrypted(file: BackupFile): Boolean =
        if (adapter is FileBackupDataAdapter<T>) withVerifiedFile(file, ::encryptedPrefix)
        else arrayEncrypted(readVerified(file))

    private fun arrayEncrypted(bytes: ByteArray): Boolean =
        StreamingEnvelope.recognizesCompressed(bytes) || protection.encrypted(bytes)

    private fun encryptedPrefix(source: File): Boolean {
        val header = prefix(source)
        return header.size >= 8 && (StreamingEnvelope.recognizesCompressed(header) ||
            protection.encrypted(header.copyOf(8)))
    }

    private fun prefix(source: File): ByteArray = filePrefix(source, 9)

    private fun filePrefix(source: File, count: Long): ByteArray = ByteArray(minOf(source.length(), count).toInt()).also {
        DataInputStream(source.inputStream()).use { input -> input.readFully(it) }
    }

    private suspend fun <R> withVerifiedFile(file: BackupFile, action: suspend (java.io.File) -> R): R {
        val transport = remote as? FileBackupRemote ?: fail(SyncError.CAPACITY_OR_ADAPTER)
        checkpoint(SyncStage.DOWNLOADING)
        validateSize(file.size)
        return withTemporary(transport) {
            transport.downloadTo(file, config.effectiveMaxBackupBytes, it)
            checkpoint(SyncStage.VERIFYING)
            if (it.length() != file.size || hashFile(it) != file.contentHash) fail(SyncError.INVALID_BACKUP)
            action(it)
        }
    }

    private suspend fun hashFile(file: java.io.File): String {
        val checkpoint = payloadCheckpoint()
        return file.inputStream().use { DropboxContentHash.of(it, checkpoint) }
    }

    private suspend fun payloadCheckpoint(): () -> Unit {
        val coroutine = currentCoroutineContext()
        return { coroutine.ensureActive(); active() }
    }

    private fun decodedLimit(compressed: Boolean): Long {
        val limit = config.maxDecodedBackupBytes ?: if (compressed) {
            minOf(config.effectiveMaxBackupBytes, 1024L * 1024 * 1024)
        } else Long.MAX_VALUE
        return if (adapter is FileBackupDataAdapter<T>) limit else minOf(limit, DropboxSyncConfig.MAX_BYTES)
    }

    private fun validateDecodedSize(size: Long, compressed: Boolean = false) {
        if (adapter !is FileBackupDataAdapter<T> && size > DropboxSyncConfig.MAX_BYTES)
            fail(SyncError.CAPACITY_OR_ADAPTER)
        if (size > decodedLimit(compressed)) fail(SyncError.TOO_LARGE)
    }

    private inline fun <R> compression(action: () -> R): R = try {
        action()
    } catch (error: PasswordEnvelope.Failure) {
        fail(when (error.reason) {
            PasswordEnvelope.Reason.SIZE -> SyncError.TOO_LARGE
            PasswordEnvelope.Reason.PASSWORD -> SyncError.PASSWORD_POLICY
            PasswordEnvelope.Reason.AUTHENTICATION -> SyncError.INCORRECT_PASSWORD_OR_TAMPERED
            PasswordEnvelope.Reason.UNSUPPORTED -> SyncError.UNSUPPORTED_ENCRYPTION
            PasswordEnvelope.Reason.MALFORMED -> SyncError.INVALID_BACKUP
            PasswordEnvelope.Reason.CRYPTO -> SyncError.STORAGE
        })
    }

    private inline fun <R> withTemporary(transport: FileBackupRemote, action: (java.io.File) -> R): R {
        val file = transport.temporaryBackup()
        try {
            return action(file)
        } catch (_: java.io.IOException) {
            fail(SyncError.STORAGE)
        } finally {
            file.delete()
        }
    }

    private fun validateArraySize(size: Long) {
        validateSize(size)
        if (size > DropboxSyncConfig.MAX_BYTES) fail(SyncError.CAPACITY_OR_ADAPTER)
    }

    private fun remoteToken(files: List<BackupFile>): String {
        val text = buildString {
            for (file in files) {
                for (value in listOf(file.id, file.revision, file.path, file.size.toString(), file.contentHash)) {
                    append(value.length).append(':').append(value)
                }
            }
        }
        return DropboxContentHash.of(text.toByteArray(Charsets.UTF_8))
    }

    private fun requireReceipt(pending: PendingBackup, file: BackupFile) {
        if (!file.path.equals(pending.path, ignoreCase = true) ||
            file.contentHash != pending.hash || file.size != pending.size) fail(SyncError.REMOTE_CHANGED)
    }

    private fun validateSize(size: Long) {
        if (size < 0 || size > config.effectiveMaxBackupBytes) fail(SyncError.TOO_LARGE)
    }

    private fun validated(data: T): T = data.also(adapter::validate)
    private fun fingerprint(data: T): String = adapter.fingerprint(data).also {
        if (it.isBlank() || it.length > 512) fail(SyncError.CAPACITY_OR_ADAPTER)
    }

    private fun save(state: JournalState) {
        active()
        journal.write(state)
    }

    private suspend fun checkpoint(value: SyncStage) {
        currentCoroutineContext().ensureActive()
        active()
        stage(value)
    }

    private fun fail(error: SyncError): Nothing = throw SyncException(error)

    private fun JournalState.isContested(file: BackupFile): Boolean =
        file.id in contestedUploads || ("path:" + file.path.lowercase(java.util.Locale.ROOT)) in contestedUploads
}
