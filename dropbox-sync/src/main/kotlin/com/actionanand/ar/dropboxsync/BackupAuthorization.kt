package com.actionanand.ar.dropboxsync

/**
 * The host calls [authorize] after unlocking its dataset and [revoke] on lock or replacement.
 * Use a separate coordinator per independently authorized dataset.
 */
class BackupAuthorizationCoordinator {
    private var current: BackupAuthorization? = null

    @Synchronized
    fun authorize(): BackupAuthorization = BackupAuthorization(this).also { current = it }

    @Synchronized
    fun revoke() { current = null }

    @Synchronized
    internal fun check(authorization: BackupAuthorization) {
        if (current !== authorization) throw BackupAuthorizationRevoked()
    }

    /** Acquire only after library credential locks. The action is a short local commit. */
    @Synchronized
    internal fun <T> commit(authorization: BackupAuthorization, action: () -> T): T {
        check(authorization)
        return action()
    }
}

/** The immutable native authorization generation captured at dispatch. */
class BackupAuthorization internal constructor(private val coordinator: BackupAuthorizationCoordinator) {
    /** Check the captured generation before handing off a result or starting another privileged step. */
    fun requireCurrent() = check()

    internal fun check() = coordinator.check(this)
    internal fun <T> commit(action: () -> T): T = coordinator.commit(this, action)
}

class BackupAuthorizationRevoked internal constructor() : IllegalStateException("Backup authorization expired")

/** Additive result for authorized credential mutations. */
sealed interface AuthorizedBackupPasswordResult {
    data object Committed : AuthorizedBackupPasswordResult
    data object AuthorizationRevoked : AuthorizedBackupPasswordResult
    data class Failure(val error: ManualBackupError) : AuthorizedBackupPasswordResult
}
