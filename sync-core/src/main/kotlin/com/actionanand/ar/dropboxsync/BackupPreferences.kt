package com.actionanand.ar.dropboxsync

/** The host opts in separately for each setting. Existing config values are the initial preferences. */
data class BackupPreferencePolicy(
    val allowSizeChanges: Boolean = false,
    val allowRetentionChanges: Boolean = false,
    val hardMaxBackupBytes: Long? = null,
    val hardMaxRetentionCount: Int? = null,
    val showSizeSettings: Boolean = allowSizeChanges,
    val showRetentionSettings: Boolean = allowRetentionChanges,
) {
    init {
        require(hardMaxBackupBytes == null || hardMaxBackupBytes > 0)
        require(hardMaxRetentionCount == null || hardMaxRetentionCount > 0)
    }
}

data class BackupPreferences(val maxBackupBytes: Long?, val retentionCount: Int?)
