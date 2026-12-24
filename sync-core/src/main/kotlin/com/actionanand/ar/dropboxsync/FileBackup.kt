package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.InputStream

/**
 * Opt-in file codec. Snapshot, fingerprint, validation and transactional restore
 * follow the same contract as BackupDataAdapter. The file is private and borrowed
 * only for the duration of the call. Decoded values must not retain that file.
 * The host must bound allocations and decompression when decoding its format.
 */
interface FileBackupDataAdapter<T : Any> : BackupDataAdapter<T> {
    suspend fun encodeTo(data: T, destination: File)
    suspend fun decodeFrom(source: File): T
    override fun encode(data: T): ByteArray = throw SyncException(SyncError.CAPACITY_OR_ADAPTER)
    override fun decode(bytes: ByteArray): T = throw SyncException(SyncError.CAPACITY_OR_ADAPTER)
}

/** Provider extension for private, disk-backed payloads. */
interface FileBackupRemote : BackupRemote {
    fun temporaryBackup(): File
    suspend fun downloadTo(file: BackupFile, limit: Long, destination: File)
    suspend fun uploadNew(path: String, source: File): BackupFile
    suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile
}

interface RecoverableFileBackupRemote : FileBackupRemote {
    suspend fun uploadPending(pending: PendingBackup, source: File): BackupFile
    suspend fun resumePending(pending: PendingBackup): BackupFile?
    fun discardPending(pending: PendingBackup)
}

/** Verify the retained payload against a caller-supplied protection check before any transfer. */
interface ProtectedFileBackupRecovery : RecoverableFileBackupRemote {
    suspend fun resumeProtected(pending: PendingBackup, isEncrypted: (File) -> Boolean): BackupFile?
}

/** Optional staging of exact stored bytes before the engine journals an upload. No provider writes occur here. */
interface PreparedPayloadBackupRemote : ProtectedFileBackupRecovery {
    suspend fun retainPending(pending: PendingBackup, source: InputStream)
}

/** Optional durable host bookkeeping. The callbacks identify the exact logical snapshot sent. */
interface BackupUploadObserver {
    suspend fun onUploadStarted(fingerprint: String)
    suspend fun onUploadVerified(fingerprint: String, timestampMillis: Long)
    suspend fun onUploadAbandoned(fingerprint: String)
}
