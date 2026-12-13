package com.actionanand.ar.dropboxsync

/** Review before explicitly authorizing the irreversible removal of these exact backup revisions. */
class PasswordResetReview internal constructor(
    val accountName: String,
    internal val generation: String,
    internal val state: PasswordResetState,
) {
    val files: List<BackupFile> = java.util.Collections.unmodifiableList(ArrayList(state.candidates))
    val willBackUpLocalData: Boolean get() = !state.emptyLocal
}
