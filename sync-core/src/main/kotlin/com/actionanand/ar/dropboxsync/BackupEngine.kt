package com.actionanand.ar.dropboxsync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID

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
)

data class PendingBackup(
    val path: String,
    val hash: String,
    val size: Long,
    val fingerprint: String,
    val previous: List<BackupFile>,
    val receipt: BackupFile? = null,
)

interface BackupProtection {
    fun encrypted(bytes: ByteArray): Boolean
    fun decode(bytes: ByteArray, password: CharArray?): ByteArray
    fun encode(bytes: ByteArray, password: CharArray?): ByteArray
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
    private data class Inspection<T>(
        val files: List<BackupFile>,
        val latest: BackupFile?,
        val incoming: T?,
        val local: T,
        val check: ChangeCheck,
    )

    class PreparedRestore<T : Any> internal constructor(
        val ticket: RestoreTicket,
        internal val localFingerprint: String,
        internal val files: List<BackupFile>,
        internal val incoming: T,
    )

    suspend fun list(): List<BackupFile> {
        checkpoint(SyncStage.LISTING)
        val files = remote.list()
        if (files.map { it.id }.toSet().size != files.size ||
            files.map { it.path }.toSet().size != files.size) fail(SyncError.REMOTE_CHANGED)
        return files.sortedWith(compareByDescending<BackupFile> { it.modifiedAtMillis }.thenByDescending { it.path })
    }

    suspend fun check(password: CharArray?): ChangeCheck = inspect(password).check

    suspend fun sync(
        password: CharArray?,
        chooseLocal: ConflictTicket? = null,
        force: Boolean = false,
        newPassword: CharArray? = null,
    ): BackupOutcome {
        recover(password)
        val inspection = inspect(password)
        val check = inspection.check
        if (chooseLocal != null) {
            if (check.decision != SyncDecision.CONFLICT || chooseLocal.remote != inspection.latest ||
                chooseLocal.remoteToken != remoteToken(inspection.files)) fail(SyncError.REMOTE_CHANGED)
            if (chooseLocal.localFingerprint != fingerprint(inspection.local)) fail(SyncError.LOCAL_CHANGED)
        }
        val canForce = check.decision == SyncDecision.CURRENT || check.decision == SyncDecision.UPLOAD
        val shouldUpload = chooseLocal != null || check.decision == SyncDecision.UPLOAD || (force && canForce)
        if (!shouldUpload) {
            if (check.decision == SyncDecision.CURRENT && inspection.latest != null) {
                save(journal.read().copy(baseline = fingerprint(inspection.local), lastSuccessAt = System.currentTimeMillis(),
                    remoteToken = remoteToken(inspection.files)))
            }
            return BackupOutcome(check)
        }
        val targetPassword = newPassword ?: password
        if (targetPassword == null && config.passwordProtectionEnabled) fail(SyncError.SETUP_REQUIRED)
        val logical = fingerprint(inspection.local)
        val data = adapter.encode(inspection.local)
        validateSize(data.size.toLong())
        val payload = protection.encode(data, targetPassword)
        validateSize(payload.size.toLong())
        if (fingerprint(validated(adapter.decode(data))) != logical) fail(SyncError.INVALID_BACKUP)
        val name = "${config.backupFilePrefix}-${System.currentTimeMillis()}-${UUID.randomUUID()}.${config.backupFileExtension}"
        val path = "${config.managedDirectory}/$name"
        if (list() != inspection.files) fail(SyncError.REMOTE_CHANGED)
        if (fingerprint(adapter.snapshot()) != logical) fail(SyncError.LOCAL_CHANGED)
        val pending = PendingBackup(path, DropboxContentHash.of(payload), payload.size.toLong(), logical, inspection.files)
        save(journal.read().copy(pending = pending))
        checkpoint(SyncStage.UPLOADING)
        val uploaded = remote.uploadNew(path, payload)
        requireReceipt(pending, uploaded)
        val withReceipt = pending.copy(receipt = uploaded)
        save(journal.read().copy(pending = withReceipt))
        val cleanupWarning = finish(withReceipt, uploaded, targetPassword, own = true,
            allowCleanup = newPassword == null && chooseLocal == null)
        val localChanged = try {
            fingerprint(validated(adapter.snapshot())) != logical
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            true
        }
        val decision = if (localChanged) SyncDecision.UPLOAD else SyncDecision.CURRENT
        return BackupOutcome(ChangeCheck(decision, uploaded), uploaded, cleanupWarning)
    }

    suspend fun preview(file: BackupFile, password: CharArray?): PreparedRestore<T> {
        val files = list()
        if (file !in files) fail(SyncError.REMOTE_CHANGED)
        val incoming = decode(file, password)
        val local = validated(adapter.snapshot())
        val details = adapter.previewRestore(local, incoming)
        return PreparedRestore(RestoreTicket(UUID.randomUUID().toString(), file, details), fingerprint(local), files, incoming)
    }

    suspend fun restore(prepared: PreparedRestore<T>, mode: RestoreMode): RestoreReport {
        if (mode == RestoreMode.MERGE && !prepared.ticket.preview.canMerge) fail(SyncError.INVALID_SELECTION)
        if (list() != prepared.files) fail(SyncError.REMOTE_CHANGED)
        checkpoint(SyncStage.RESTORING)
        val coroutine = currentCoroutineContext()
        val result = adapter.applyRestore(prepared.incoming, mode, RestoreGuard { current ->
            coroutine.ensureActive()
            active()
            if (current != prepared.localFingerprint) fail(SyncError.LOCAL_CHANGED)
        })
        if (prepared.ticket.file != prepared.files.firstOrNull()) return result
        // Record the reviewed cloud state after the host transaction commits.
        return try {
            save(journal.read().copy(baseline = fingerprint(prepared.incoming), remoteToken = remoteToken(prepared.files)))
            result.copy(syncBaselineRecorded = true)
        } catch (_: SyncException) {
            result.copy(syncBaselineRecorded = false)
        }
    }

    private suspend fun inspect(password: CharArray?): Inspection<T> {
        val state = journal.read()
        val files = list()
        val latest = files.firstOrNull()
        val local = validated(adapter.snapshot())
        val incoming = latest?.let { decode(it, password) }
        val remoteChanged = state.remoteToken != remoteToken(files) ||
            files.any { file -> state.owned.any { it.id == file.id && it != file } }
        val localFingerprint = fingerprint(local)
        val decision = SyncPolicy.decide(
            localFingerprint, incoming?.let(::fingerprint), state.baseline, adapter.isEmpty(local),
            incoming?.let(adapter::isEmpty) ?: false, remoteChanged,
        )
        val details = if (incoming != null && decision in setOf(SyncDecision.CONFLICT, SyncDecision.RESTORE_AVAILABLE))
            adapter.previewRestore(local, incoming) else null
        val conflict = if (decision == SyncDecision.CONFLICT && latest != null)
            ConflictTicket(latest, localFingerprint, remoteToken(files)) else null
        return Inspection(files, latest, incoming, local, ChangeCheck(decision, latest, details, conflict))
    }

    private suspend fun recover(password: CharArray?) {
        val pending = journal.read().pending ?: return
        val files = list()
        val candidate = files.singleOrNull { it.path.equals(pending.path, ignoreCase = true) }
            ?: fail(SyncError.PENDING_UPLOAD)
        requireReceipt(pending, candidate)
        if (pending.receipt != null && pending.receipt != candidate) fail(SyncError.REMOTE_CHANGED)
        finish(pending, candidate, password, own = pending.receipt != null, allowCleanup = false)
    }

    /** Explicitly abandon the receipt while retaining every remote file. The next sync re-evaluates remote data. */
    fun abandonPendingUpload() {
        val state = journal.read()
        if (state.pending != null) save(state.copy(pending = null))
    }

    private suspend fun finish(
        pending: PendingBackup,
        file: BackupFile,
        password: CharArray?,
        own: Boolean,
        allowCleanup: Boolean,
    ): SyncError? {
        checkpoint(SyncStage.VERIFYING)
        if (fingerprint(decode(file, password)) != pending.fingerprint) fail(SyncError.INVALID_BACKUP)
        val files = list()
        if (file !in files) fail(SyncError.REMOTE_CHANGED)
        val unchanged = files.firstOrNull() == file && files.filterNot { it.id == file.id } == pending.previous
        val state = journal.read()
        val owned = if (own) (state.owned.filter { old -> files.any { it == old } } + file).distinct() else state.owned
        save(state.copy(
            baseline = if (unchanged) pending.fingerprint else state.baseline,
            lastSuccessAt = if (unchanged) System.currentTimeMillis() else state.lastSuccessAt,
            owned = owned,
            pending = null,
            remoteToken = if (unchanged) remoteToken(files) else state.remoteToken,
        ))
        if (!unchanged) fail(SyncError.REMOTE_CHANGED)
        // Protect the full prior set during password rotation, including older passwords.
        if (!own || file != files.firstOrNull() || !allowCleanup) return null
        return try {
            prune(files, owned, password)
            null
        } catch (error: SyncException) {
            error.error
        }
    }

    private suspend fun prune(files: List<BackupFile>, owned: List<BackupFile>, password: CharArray?) {
        val keep = config.effectiveRetentionCount ?: return
        var expected = files
        for (file in files.filter { it in owned }.drop(keep).take(10)) {
            if (!canPrune(file, password)) continue
            checkpoint(SyncStage.RETENTION)
            if (list() != expected) return
            remote.deleteIfCurrent(file)
            expected = expected - file
            val state = journal.read()
            save(state.copy(owned = state.owned - file, remoteToken = remoteToken(expected)))
        }
    }

    private suspend fun readVerified(file: BackupFile): ByteArray {
        checkpoint(SyncStage.DOWNLOADING)
        validateSize(file.size)
        val bytes = remote.download(file, config.effectiveMaxBackupBytes)
        if (bytes.size.toLong() != file.size || DropboxContentHash.of(bytes) != file.contentHash) fail(SyncError.INVALID_BACKUP)
        return bytes
    }

    private suspend fun canPrune(file: BackupFile, password: CharArray?): Boolean {
        val bytes = readVerified(file)
        val encrypted = protection.encrypted(bytes)
        if (password == null || !encrypted) return password == null && !encrypted
        return try {
            protection.decode(bytes, password)
            true
        } catch (error: SyncException) {
            if (error.error != SyncError.INCORRECT_PASSWORD_OR_TAMPERED) throw error
            false
        }
    }

    private suspend fun decode(file: BackupFile, password: CharArray?): T {
        val payload = protection.decode(readVerified(file), password)
        return try {
            validated(adapter.decode(payload))
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: SyncException) {
            throw error
        } catch (_: Exception) {
            fail(SyncError.INVALID_BACKUP)
        }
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
}
