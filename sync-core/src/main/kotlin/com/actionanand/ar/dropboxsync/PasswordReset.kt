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
) {
    /** Reviewed revisions whose removal has been confirmed by a subsequent listing. */
    var verifiedDeletions: List<BackupFile> = emptyList()
        private set

    // Keep the existing constructor and generated copy ABI for core consumers.
    fun withVerifiedDeletions(files: List<BackupFile>): PasswordResetState = copy().also {
        it.verifiedDeletions = files.toList()
    }
}

data class PasswordResetOutcome(val recovery: BackupFile?)
