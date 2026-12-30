package com.actionanand.ar.dropboxsync

import android.database.SQLException
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal suspend fun observeNotificationLifetime(
    deadline: Long?,
    retryable: (Exception) -> Boolean = ::isTransientObservationFailure,
    observe: suspend (retrying: Boolean) -> Unit,
) {
    suspend fun retryObservation() {
        var backoff = 1_000L
        var retrying = false
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                observe(retrying)
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!retryable(error)) {
                    // Stop presenting an unobservable wait. The WorkRequest retains its own lifetime.
                    Log.w("ARBackupNotice", "Backup notification observation stopped: ${error.javaClass.simpleName}")
                    return
                }
            }
            delay(backoff)
            retrying = true
            backoff = (backoff * 2).coerceAtMost(60_000L)
        }
    }

    if (deadline == null) retryObservation()
    else withTimeoutOrNull((deadline - System.currentTimeMillis()).coerceAtLeast(0L)) { retryObservation() }
}

private fun isTransientObservationFailure(error: Exception): Boolean =
    error is IllegalStateException || error is SQLException || error is IOException ||
        (error is SyncException && error.error == SyncError.STORAGE)

internal class NotificationReconciliation {
    private val lock = Mutex()
    private val latest = MutableStateFlow(Pass(0, false))
    val passes = latest.asStateFlow()

    data class Pass(val number: Long, val complete: Boolean)

    suspend fun reconcile(scan: () -> Boolean) = lock.withLock {
        if (!latest.value.complete) observeNotificationLifetime(null, retryable = { it is RuntimeException }) {
            val complete = scan()
            latest.value = Pass(latest.value.number + 1, complete)
            check(complete)
        }
    }
}
