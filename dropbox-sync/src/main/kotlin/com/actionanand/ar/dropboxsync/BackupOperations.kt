package com.actionanand.ar.dropboxsync

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class BackupOperationType { SYNC, FORCED_BACKUP, SCHEDULED_BACKUP, KEEP_LOCAL, PREVIEW, RESTORE, PASSWORD_SETUP, PASSWORD_ROTATION, PASSWORD_RESET, DISCOVERY }

enum class BackupOperationStatus {
    STARTING, RUNNING, REVIEW_REQUIRED, WAITING_FOR_NETWORK, RECOVERY_REQUIRED, COMPLETED, CANCELLED, FAILED,
    INTERRUPTED,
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
    val manageNotificationPermission: Boolean = false,
    val notificationPermissionTitle: String? = null,
    val notificationPermissionDescription: String? = null,
) {
    @Deprecated("Retains the original JVM constructor", level = DeprecationLevel.HIDDEN)
    constructor(
        foregroundWaitMillis: Long? = 60_000L,
        notifyOnCompletion: Boolean = true,
        notifyOnFailure: Boolean = true,
        notificationIcon: Int = 0,
        allowBackgroundRestore: Boolean = false,
        isAuthorized: () -> Boolean = { true },
    ) : this(foregroundWaitMillis, notifyOnCompletion, notifyOnFailure, notificationIcon, allowBackgroundRestore,
        isAuthorized, false, null, null)

    init { require(foregroundWaitMillis == null || foregroundWaitMillis >= 0) }

    companion object {
        const val NOTIFICATION_CHANNEL_ID = "ar.backup.transfers"
    }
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
    val authorized: () -> Boolean,
    val notificationId: Int,
    val recordCancellation: ((waiting: Boolean) -> Unit)?,
    val terminal: CompletableDeferred<BackupOperationState?>,
    val scheduledRetry: ScheduledRetry? = null,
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

internal data class ScheduledRetry(
    val requestId: String,
    val windowEndsAt: Long?,
    val awaitWorkEnd: (suspend () -> Unit)?,
    val work: WaitingWork? = null,
)

internal class BackupOperations(private val context: Context, private val scope: CoroutineScope,
    private val noticeScope: String? = null) {
    @Volatile var options = BackupOperationOptions()
    private val mutable = MutableStateFlow<BackupOperationState?>(null)
    val state = mutable.asStateFlow()
    private var running: RunningBackup? = null
    private var waiting: RunningBackup? = null
    private var waitingLifetime: Job? = null
    private val pendingRestoreNotices = linkedMapOf<String, Pair<String?, RestoreReport>>()
    private val restoreNoticeIds = MutableStateFlow<List<String>>(emptyList())
    val unconsumedRestoreIds = restoreNoticeIds.asStateFlow()

    @Synchronized
    fun claim(type: BackupOperationType, generation: String?, detached: Boolean,
        authorized: () -> Boolean = { true }, retryId: String? = null,
        recordCancellation: ((waiting: Boolean) -> Unit)? = null, scheduledRetry: ScheduledRetry? = null,
        mayClaim: () -> Boolean = { true }): RunningBackup? {
        if (running != null || !mayClaim()) return null
        val previous = waiting?.takeIf { it.id == retryId }
        waiting?.takeIf { it !== previous }?.let {
            if (scheduledRetry == null) return null
            // An eligible worker may supersede an older retry or start a new schedule window.
            endWaiting(it, cancelled = false)
        }
        clearWaiting()
        val item = RunningBackup(retryId ?: UUID.randomUUID().toString(), generation, options, detached, authorized,
            previous?.notificationId ?: nextTransferNotificationId(), recordCancellation,
            previous?.terminal ?: CompletableDeferred(), scheduledRetry)
        if (previous != null) item.uploadStarted = previous.uploadStarted
        running = item
        mutable.value = BackupOperationState(item.id, type,
            if (detached) BackupOperationStatus.STARTING else BackupOperationStatus.RUNNING,
            SyncStage.IDLE, null, canCancel = detached || type == BackupOperationType.SCHEDULED_BACKUP,
            background = false, minimized = previous != null)
        return item
    }

    @Synchronized
    fun blocks(item: RunningBackup?, worker: Boolean = false) =
        running != null && running !== item || !worker && waiting != null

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

    @Synchronized fun payload(item: RunningBackup?, stage: BackupPayloadStage) {
        if (item != null && running === item) mutable.value = requireNotNull(mutable.value).copy(payloadStage = stage, transfer = null)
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
    fun requestCancellation(id: String, interrupted: Boolean = false): Boolean {
        waiting?.takeIf { it.id == id && it.authorized() }?.let {
            cancelWaiting(it, interrupted)
            return true
        }
        val item = running?.takeIf {
            it.id == id && (interrupted || it.authorized()) && (it.detached || mutable.value?.type == BackupOperationType.SCHEDULED_BACKUP)
        } ?: return false
        return cancel(item, interrupted)
    }

    @Synchronized
    fun invalidate(): Boolean {
        clearRestoreNotices()
        BackupTransferService.retireRecoveredWait(context, noticeScope)
        waiting?.let { cancelWaiting(it, interrupted = true); return true }
        return running?.let { cancel(it, interrupted = true) } ?: false
    }

    @Synchronized
    fun clearRestoreNotices() {
        pendingRestoreNotices.clear()
        restoreNoticeIds.value = emptyList()
    }

    private fun cancelWaiting(item: RunningBackup, interrupted: Boolean) {
        if (!interrupted) item.recordCancellation?.invoke(true)
        item.interrupted = interrupted
        item.cancellationRequested = true
        endWaiting(item, cancelled = !interrupted, showTerminal = true)
    }

    @Synchronized
    fun retireWaiting(requestId: String, generation: String, workAttempt: Int? = null, window: Long? = null) {
        BackupTransferService.retireRecoveredWait(context, noticeScope) { notice ->
            val work = notice.work
            work != null && work.requestId.toString() == requestId && work.completedAttempts == workAttempt &&
                work.window == window && work.matchesGeneration(notice.operationId, generation)
        }
        waiting?.takeIf { it.scheduledRetry?.requestId == requestId && it.generation == generation }
            ?.let { endWaiting(it, cancelled = false) }
    }

    @Synchronized
    fun retireWaiting() {
        BackupTransferService.retireRecoveredWait(context, noticeScope)
        waiting?.let { endWaiting(it, cancelled = false) }
    }

    @Synchronized
    fun retireObsoleteScheduleWindow(window: Long?, now: Long) {
        BackupTransferService.retireRecoveredWait(context, noticeScope) { notice ->
            notice.work?.window?.let { it != window } == true
        }
        waiting?.takeIf { item ->
            val retry = item.scheduledRetry
            retry?.work?.window?.let { it != window } ?: (retry?.windowEndsAt?.let { it <= now } == true)
        }?.let { endWaiting(it, cancelled = false) }
    }

    fun retireInvalidRecoveredWaits(generation: String?) {
        if (generation == null) BackupTransferService.retireRecoveredWait(context, noticeScope)
        else BackupTransferService.retireRecoveredWait(context, noticeScope) { notice ->
            notice.work?.matchesGeneration(notice.operationId, generation) == false
        }
    }

    fun retireUnauthorizedRecoveredWaits() {
        // Retire the namespace even before the startup scan has discovered its old notices.
        if (noticeScope != null && !options.isAuthorized()) {
            retireInvalidRecoveredWaits(null)
        }
    }

    fun reconcileRecoveredWaits(isCurrent: (String, WaitingWork) -> Boolean, awaitWorkEnd: suspend (WaitingWork) -> Unit) {
        val namespace = noticeScope ?: return
        scope.launch {
            launch { BackupTransferService.reconcile(context) }
            BackupTransferService.reconciliationPasses.first { pass ->
                BackupTransferService.watchRecoveredWaits(context, namespace, scope) { notice ->
                    val work = requireNotNull(notice.work)
                    if (isCurrent(notice.operationId, work)) awaitWorkEnd(work)
                }
                pass.complete
            }
        }
    }

    private fun clearWaiting() {
        waitingLifetime?.cancel()
        waitingLifetime = null
        waiting = null
    }

    private fun endWaiting(item: RunningBackup, cancelled: Boolean, showTerminal: Boolean = false) {
        clearWaiting()
        mutable.value = requireNotNull(mutable.value).copy(
            status = when {
                item.uploadStarted -> BackupOperationStatus.RECOVERY_REQUIRED
                cancelled -> BackupOperationStatus.CANCELLED
                else -> BackupOperationStatus.INTERRUPTED
            },
            canCancel = false,
            error = null,
            retryAfterMillis = null,
        )
        // A scheduler retirement removes the notification without announcing a user cancellation.
        finishNotice(item, mutable.value.takeIf { showTerminal })
    }

    private fun cancel(item: RunningBackup, interrupted: Boolean): Boolean {
        if (item.cancellationRequested || !interrupted && item.commitStarted) return false
        if (!interrupted) item.recordCancellation?.invoke(false)
        item.interrupted = interrupted
        item.cancellationRequested = true
        mutable.value = requireNotNull(mutable.value).copy(canCancel = false)
        // Complete the platform start handshake even if the user cancels the
        // starting dialog. No engine work may start for that operation.
        if (item.foreground.isCompleted) item.owner?.cancel()
        return true
    }

    @Synchronized
    fun finish(item: RunningBackup, result: SyncResult<*>?, review: Boolean = false, scheduledRetry: Boolean = false) {
        if (running !== item) return
        val failure = result as? SyncResult.Failure
        val status = when {
            item.interrupted && result !is SyncResult.Success -> if (item.uploadStarted || item.commitStarted)
                BackupOperationStatus.RECOVERY_REQUIRED else BackupOperationStatus.INTERRUPTED
            item.cancellationRequested && (item.uploadStarted || item.commitStarted) &&
                result !is SyncResult.Success -> BackupOperationStatus.RECOVERY_REQUIRED
            item.cancellationRequested && result !is SyncResult.Success -> BackupOperationStatus.CANCELLED
            result == null && (item.uploadStarted || item.commitStarted) -> BackupOperationStatus.RECOVERY_REQUIRED
            result == null && mutable.value?.type == BackupOperationType.SCHEDULED_BACKUP -> BackupOperationStatus.INTERRUPTED
            result == null -> BackupOperationStatus.CANCELLED
            failure?.error == SyncError.PENDING_UPLOAD -> BackupOperationStatus.RECOVERY_REQUIRED
            failure?.error == SyncError.NETWORK || failure?.error == SyncError.RATE_LIMITED -> when {
                scheduledRetry || item.scheduledRetry?.awaitWorkEnd == null -> BackupOperationStatus.WAITING_FOR_NETWORK
                item.uploadStarted -> BackupOperationStatus.RECOVERY_REQUIRED
                else -> BackupOperationStatus.INTERRUPTED
            }
            failure != null -> BackupOperationStatus.FAILED
            review -> BackupOperationStatus.REVIEW_REQUIRED
            else -> BackupOperationStatus.COMPLETED
        }
        if (scheduledRetry && status == BackupOperationStatus.WAITING_FOR_NETWORK) waiting = item
        mutable.value = requireNotNull(mutable.value).copy(status = status, canCancel = waiting === item,
            transfer = if (status == BackupOperationStatus.WAITING_FOR_NETWORK) null else mutable.value?.transfer,
            error = failure?.error, retryAfterMillis = failure?.retryAfterMillis)
        if (item.detached && !item.interrupted && item.authorized()) ((result as? SyncResult.Success)?.value as? RestoreReport)?.let {
            pendingRestoreNotices[item.id] = item.generation to it
            restoreNoticeIds.value = pendingRestoreNotices.keys.toList()
        }
        running = null
        if (waiting === item) {
            BackupTransferService.publishWaiting(context, item)
            watchWaiting(item)
        }
        else finishNotice(item, requireNotNull(mutable.value), (result as? SyncResult.Success)?.value as? BackupOutcome)
    }

    private fun finishNotice(item: RunningBackup, final: BackupOperationState?, backup: BackupOutcome? = null) {
        try { BackupTransferService.finish(context, item, final, backup) }
        finally { item.terminal.complete(final) }
    }

    private fun watchWaiting(item: RunningBackup) {
        val retry = item.scheduledRetry ?: return
        val awaitWorkEnd = retry.awaitWorkEnd
        if (awaitWorkEnd == null && retry.windowEndsAt == null) return
        val watcher = scope.launch(start = CoroutineStart.LAZY) {
            observeNotificationLifetime(retry.windowEndsAt) {
                if (awaitWorkEnd != null) awaitWorkEnd() else awaitCancellation()
            }
            currentCoroutineContext().ensureActive()
            synchronized(this@BackupOperations) {
                if (waiting === item) endWaiting(item, cancelled = false)
            }
        }
        waitingLifetime = watcher
        watcher.start()
    }

    @Synchronized
    fun consumeRestoreNotice(id: String, generation: String?): RestoreReport? {
        val notice = pendingRestoreNotices[id]?.takeIf { it.first == generation } ?: return null
        pendingRestoreNotices.remove(id)
        restoreNoticeIds.value = pendingRestoreNotices.keys.toList()
        return notice.second
    }

    fun observeScheduled(item: RunningBackup, cancel: (Boolean) -> Boolean) {
        val entry = TransferServiceEntry(item, state, noticeScope, cancel)
        if (!BackupTransferService.register(context, entry)) return
        val observer = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // Renew only while this process can execute. If Android suspends or
                // kills it, the system expires the last scheduled progress notice.
                kotlinx.coroutines.coroutineScope {
                    launch {
                        while (true) {
                            delay(SCHEDULED_PROGRESS_LEASE_MILLIS / 3)
                            entry.postProgress(context)
                        }
                    }
                    state.collect {
                        entry.postProgress(context)
                        delay(500)
                    }
                }
            } finally {
                entry.stopProgress(context)
            }
        }
        entry.observe(observer)
        observer.start()
    }

    fun <T> launch(
        item: RunningBackup, cancel: (Boolean) -> Boolean,
        release: () -> Unit,
        action: suspend () -> SyncResult<T>,
    ): BackupOperationHandle<T> {
        val result = CompletableDeferred<SyncResult<T>>()
        val entry = TransferServiceEntry(item, state, noticeScope, cancel)
        BackupTransferService.register(context, entry)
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
            try { release() } finally {
                finish(item, null)
                if (!result.isCompleted) result.cancel()
            }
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
