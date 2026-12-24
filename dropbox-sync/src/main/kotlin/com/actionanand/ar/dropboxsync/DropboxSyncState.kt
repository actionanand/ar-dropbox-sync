package com.actionanand.ar.dropboxsync

enum class ConnectionStatus { DISCONNECTED, AUTHORIZING, VERIFIED, REAUTHORIZATION_REQUIRED, UNVERIFIED }
enum class PasswordStatus { NOT_CONFIGURED, READY, REQUIRED, ENCRYPTION_PENDING, ROTATION_PENDING }

data class ConnectionState(val status: ConnectionStatus = ConnectionStatus.DISCONNECTED, val accountName: String? = null)
data class SyncDiagnostic(val stage: SyncStage, val error: SyncError, val timeMillis: Long)
data class BackupTransferProgress(val stage: SyncStage, val bytesTransferred: Long, val totalBytes: Long)
data class DropboxSyncState(
    val enabled: Boolean,
    val schedule: BackupSchedule,
    val connection: ConnectionState = ConnectionState(),
    val stage: SyncStage = SyncStage.IDLE,
    val busy: Boolean = false,
    val backups: List<BackupFile> = emptyList(),
    val change: ChangeCheck? = null,
    val restore: RestoreTicket? = null,
    val lastRestore: RestoreReport? = null,
    val password: PasswordStatus = PasswordStatus.NOT_CONFIGURED,
    val localDirty: Boolean = false,
    val lastSuccessAt: Long? = null,
    val diagnostic: SyncDiagnostic? = null,
    val lastAttemptAt: Long? = null,
    val lastRestoredAt: Long? = null,
    /** True when the last metadata refresh failed; cached entries must not be presented as current. */
    val backupListStale: Boolean = false,
)
