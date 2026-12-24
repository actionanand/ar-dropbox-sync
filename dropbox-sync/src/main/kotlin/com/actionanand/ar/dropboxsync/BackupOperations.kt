package com.actionanand.ar.dropboxsync

import android.content.Context
import android.content.Intent
import android.app.NotificationManager
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class BackupOperationType { SYNC, FORCED_BACKUP, SCHEDULED_BACKUP, KEEP_LOCAL, PREVIEW, RESTORE, PASSWORD_SETUP, PASSWORD_ROTATION, PASSWORD_RESET }

enum class BackupOperationStatus {
    STARTING, RUNNING, REVIEW_REQUIRED, WAITING_FOR_NETWORK, RECOVERY_REQUIRED, COMPLETED, CANCELLED, FAILED,
}

/** Safe for custom UIs and bridges. Detailed, typed results are available on the originating handle. */
data class BackupOperationState(
    val id: String,
    val type: BackupOperationType,
    val status: BackupOperationStatus,
    val stage: SyncStage,
    val transfer: BackupTransferProgress?,
    val canCancel: Boolean,
    val background: Boolean,
    val minimized: Boolean,
    val error: SyncError? = null,
    val retryAfterMillis: Long? = null,
    val payloadStage: BackupPayloadStage? = null,
) {
    val active: Boolean get() = status == BackupOperationStatus.STARTING || status == BackupOperationStatus.RUNNING
}

class BackupOperationOptions(
    val foregroundWaitMillis: Long? = 60_000L,
    val notifyOnCompletion: Boolean = true,
    val notifyOnFailure: Boolean = true,
    val notificationIcon: Int = 0,
    /** Enable only if the adapter can authorize and commit a restore without an Activity. */
    val allowBackgroundRestore: Boolean = false,
    /** Thread-safe, nonblocking check. Read current host lock/session state, never capture an Activity. */
    val isAuthorized: () -> Boolean = { true },
) {
    init { require(foregroundWaitMillis == null || foregroundWaitMillis >= 0) }
}

class BackupOperationHandle<T> internal constructor(
    val id: String,
    private val result: CompletableDeferred<SyncResult<T>>,
) {
    /** Cancelling a waiter does not cancel the operation. Cancel explicitly by operation ID. */
    suspend fun await(): SyncResult<T> = result.await()
}

internal class RunningBackup(
    val id: String,
    val generation: String?,
    val options: BackupOperationOptions,
    val detached: Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RunningBackup>
    val foreground = CompletableDeferred<Boolean>()
    val startedAt = SystemClock.elapsedRealtime()
    var owner: Job? = null
    var interrupted = false
    @Volatile var cancellationRequested = false
    var uploadStarted = false
    var commitStarted = false
}

internal class BackupOperations(private val context: Context, private val scope: CoroutineScope) {
    @Volatile var options = BackupOperationOptions()
    private val mutable = MutableStateFlow<BackupOperationState?>(null)
    val state = mutable.asStateFlow()
    private var running: RunningBackup? = null
    private var pendingRestoreNotice: Pair<RunningBackup, RestoreReport>? = null

    @Synchronized
    fun claim(type: BackupOperationType, generation: String?, detached: Boolean): RunningBackup? {
        if (running != null) return null
        val item = RunningBackup(UUID.randomUUID().toString(), generation, options, detached)
        pendingRestoreNotice = null
        running = item
        mutable.value = BackupOperationState(item.id, type,
            if (detached) BackupOperationStatus.STARTING else BackupOperationStatus.RUNNING,
            SyncStage.IDLE, null, canCancel = detached || type == BackupOperationType.SCHEDULED_BACKUP,
            background = false, minimized = false)
        return item
    }

    @Synchronized
    fun blocks(item: RunningBackup?) = running != null && running !== item

    @Synchronized
    fun phase(item: RunningBackup?, stage: SyncStage, transfer: BackupTransferProgress? = null) {
        if (item == null || running !== item) return
        if (stage == SyncStage.UPLOADING) item.uploadStarted = true
        if (stage in setOf(SyncStage.RESTORING, SyncStage.RETENTION) ||
            item.uploadStarted && stage == SyncStage.VERIFYING) item.commitStarted = true
        mutable.value = requireNotNull(mutable.value).copy(stage = stage, transfer = transfer, payloadStage = null,
            canCancel = (item.detached || mutable.value?.type == BackupOperationType.SCHEDULED_BACKUP) &&
                !item.commitStarted && !item.cancellationRequested)
    }

    @Synchronized fun stage(stage: SyncStage) = phase(running, stage)
    @Synchronized fun progress(transfer: BackupTransferProgress) = phase(running, transfer.stage, transfer)
    @Synchronized fun payload(stage: BackupPayloadStage) {
        if (running != null) mutable.value = requireNotNull(mutable.value).copy(payloadStage = stage, transfer = null)
    }

    @Synchronized
    fun minimize(id: String, minimized: Boolean): Boolean {
        if (running?.id != id) return false
        mutable.value = requireNotNull(mutable.value).copy(minimized = minimized)
        return true
    }

    @Synchronized
    fun remainingWait(id: String): Long? {
        val item = running?.takeIf { it.id == id } ?: return null
        return item.options.foregroundWaitMillis?.let { (it - (SystemClock.elapsedRealtime() - item.startedAt)).coerceAtLeast(0L) }
    }

    @Synchronized
    fun cancel(id: String, generation: String?, interrupted: Boolean = false): Boolean {
        val item = running?.takeIf {
            it.id == id && it.generation == generation && (it.detached || mutable.value?.type == BackupOperationType.SCHEDULED_BACKUP)
        } ?: return false
        if (item.cancellationRequested || !interrupted && item.commitStarted) return false
        item.cancellationRequested = true
        item.interrupted = interrupted
        mutable.value = requireNotNull(mutable.value).copy(canCancel = false)
        // Complete the platform start handshake even if the user cancels the
        // starting dialog. No engine work may start for that operation.
        if (item.foreground.isCompleted) item.owner?.cancel()
        return true
    }

    @Synchronized
    fun finish(item: RunningBackup, result: SyncResult<*>?, review: Boolean = false) {
        if (running !== item) return
        val failure = result as? SyncResult.Failure
        val status = when {
            item.interrupted && result !is SyncResult.Success -> BackupOperationStatus.RECOVERY_REQUIRED
            item.cancellationRequested && (item.uploadStarted || item.commitStarted) &&
                result !is SyncResult.Success -> BackupOperationStatus.RECOVERY_REQUIRED
            item.cancellationRequested && result !is SyncResult.Success -> BackupOperationStatus.CANCELLED
            result == null && (item.uploadStarted || item.commitStarted) -> BackupOperationStatus.RECOVERY_REQUIRED
            result == null -> BackupOperationStatus.CANCELLED
            failure?.error == SyncError.PENDING_UPLOAD -> BackupOperationStatus.RECOVERY_REQUIRED
            failure?.error == SyncError.NETWORK || failure?.error == SyncError.RATE_LIMITED -> BackupOperationStatus.WAITING_FOR_NETWORK
            failure != null -> BackupOperationStatus.FAILED
            review -> BackupOperationStatus.REVIEW_REQUIRED
            else -> BackupOperationStatus.COMPLETED
        }
        mutable.value = requireNotNull(mutable.value).copy(status = status, canCancel = false,
            error = failure?.error, retryAfterMillis = failure?.retryAfterMillis)
        if (item.detached) ((result as? SyncResult.Success)?.value as? RestoreReport)?.let {
            pendingRestoreNotice = item to it
        }
        running = null
    }

    @Synchronized
    fun consumeRestoreNotice(id: String, generation: String?): RestoreReport? =
        pendingRestoreNotice?.takeIf { it.first.id == id && it.first.generation == generation }
            ?.also { pendingRestoreNotice = null }?.second

    fun observeScheduled(item: RunningBackup, cancel: (Boolean) -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val entry = TransferServiceEntry(item, state, cancel)
        BackupTransferService.register(entry)
        scope.launch {
            try {
                if (manager.areNotificationsEnabled()) ensureTransferChannel(context, manager)
                val terminal = state.first { current ->
                    if (current?.id != item.id || !current.active) true
                    else {
                        if (manager.areNotificationsEnabled()) postTransfer(context, manager, entry, current)
                        delay(500)
                        false
                    }
                }
                finishTransferNotification(context, manager, entry, terminal?.takeIf { it.id == item.id })
            } finally {
                BackupTransferService.unregister(item.id)
            }
        }
    }

    fun <T> launch(
        item: RunningBackup, cancel: (Boolean) -> Boolean,
        release: () -> Unit,
        action: suspend () -> SyncResult<T>,
    ): BackupOperationHandle<T> {
        val result = CompletableDeferred<SyncResult<T>>()
        val entry = TransferServiceEntry(item, state, cancel)
        BackupTransferService.register(entry)
        val owner = scope.launch(item, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var outcome: SyncResult<T>? = null
            try {
                val granted = withTimeoutOrNull(8_000) { item.foreground.await() } == true
                if (granted && !item.cancellationRequested) {
                    synchronized(this@BackupOperations) {
                        mutable.value = requireNotNull(mutable.value).copy(status = BackupOperationStatus.RUNNING, background = true)
                    }
                    outcome = action()
                } else if (!item.cancellationRequested) {
                    item.interrupted = true
                    outcome = SyncResult.Failure(SyncError.PERMISSION)
                }
            } finally {
                finish(item, outcome, (outcome as? SyncResult.Success)?.value.let {
                    it is RestoreTicket || it is BackupOutcome && it.check.decision in
                        setOf(SyncDecision.RESTORE_AVAILABLE, SyncDecision.CONFLICT)
                })
                if (outcome == null) result.cancel() else result.complete(outcome)
            }
        }
        synchronized(this) {
            item.owner = owner
            if (item.cancellationRequested && item.foreground.isCompleted) owner.cancel()
        }
        owner.invokeOnCompletion {
            release()
            finish(item, null)
            if (!result.isCompleted) result.cancel()
            BackupTransferService.unregister(item.id)
        }
        // Request execution before returning from the user gesture.
        try {
            context.startForegroundService(Intent(context, BackupTransferService::class.java).putExtra(BackupTransferService.ID, item.id))
        } catch (_: IllegalStateException) {
            item.foreground.complete(false)
        } catch (_: SecurityException) {
            item.foreground.complete(false)
        }
        owner.start()
        return BackupOperationHandle(item.id, result)
    }
}
