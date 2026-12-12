package com.actionanand.ar.dropboxsync

/** Exact remote snapshot approved for a forgotten-password reset. Contains metadata only. */
data class PasswordResetState(
    val reviewed: List<BackupFile>,
    val candidates: List<BackupFile>,
    val recoveryPath: String,
    val emptyLocal: Boolean,
    val attempted: PendingBackup? = null,
    val recovery: BackupFile? = null,
    val deleting: BackupFile? = null,
)

data class PasswordResetOutcome(val recovery: BackupFile?)
