package com.actionanand.ar.dropboxsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

internal class SyncWork(private val context: Context, private val id: String) {
    private val manager get() = WorkManager.getInstance(context)
    private val manual get() = "ar-dropbox-sync-$id-manual"
    private val automatic get() = "ar-dropbox-sync-$id-automatic"

    fun enqueue(schedule: BackupSchedule, generation: String) {
        val request = OneTimeWorkRequestBuilder<DropboxSyncWorker>()
            .setInputData(input(generation, false)).setConstraints(constraints(schedule))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()
        manager.enqueueUniqueWork(manual, ExistingWorkPolicy.KEEP, request)
    }

    suspend fun configure(
        schedule: BackupSchedule,
        generation: String,
        nextAttemptAt: Long? = null,
        retrying: Boolean = false,
    ) {
        val next = SyncPolicy.nextWindow(schedule, ZonedDateTime.now())
        if (next == null) {
            manager.cancelUniqueWork(automatic).await()
            if (schedule.frequency == BackupFrequency.OFF) manager.cancelUniqueWork(manual).await()
            return
        }
        val builder = PeriodicWorkRequestBuilder<DropboxSyncWorker>(1, TimeUnit.HOURS)
            .setInputData(input(generation, true)).setConstraints(constraints(schedule))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        if (retrying) builder.clearNextScheduleTimeOverride()
        else builder.setNextScheduleTimeOverride(nextAttemptAt ?: next.toInstant().toEpochMilli())
        // Schedule overrides require UPDATE; replacement policies reject the request.
        // Await the operation so callers observe scheduling failures instead of false success.
        manager.enqueueUniquePeriodicWork(automatic, ExistingPeriodicWorkPolicy.UPDATE, builder.build()).await()
    }

    fun cancelAll() {
        manager.cancelUniqueWork(manual)
        manager.cancelUniqueWork(automatic)
    }

    suspend fun awaitWorkEnd(requestId: UUID) {
        manager.getWorkInfoByIdFlow(requestId).first { it == null || it.state.isFinished }
    }

    suspend fun awaitLiveWaitEnd(wait: WaitingWork) {
        val tracker = LiveWaitTracker(wait.completedAttempts)
        manager.getWorkInfoByIdFlow(wait.requestId).first { info ->
            info == null || tracker.ended(info.runAttemptCount, wait.belongsTo(info), info.state.isFinished)
        }
    }

    suspend fun awaitRecoveredWaitEnd(wait: WaitingWork) {
        manager.getWorkInfoByIdFlow(wait.requestId).first { !wait.belongsTo(it) }
    }

    private fun input(generation: String, automatic: Boolean) =
        workDataOf("scope" to id, "generation" to generation, "automatic" to automatic)

    private fun constraints(schedule: BackupSchedule): Constraints = Constraints.Builder()
        .setRequiredNetworkType(when (schedule.network) {
            BackupNetwork.UNMETERED -> NetworkType.UNMETERED
            BackupNetwork.METERED -> NetworkType.METERED
            else -> NetworkType.CONNECTED
        })
        .build()
}

/** WorkManager reflects this public class. */
class DropboxSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val scopeId = inputData.getString("scope") ?: return Result.failure()
        val generation = inputData.getString("generation") ?: return Result.failure()
        val sync = DropboxSync.instances[scopeId]
        if (sync == null) {
            WorkManager.getInstance(applicationContext).cancelWorkById(this.id)
            return Result.failure()
        }
        val automatic = inputData.getBoolean("automatic", false)
        return when (val result = sync.performWork(generation, automatic, requestId = this.id.toString(),
            allowRetry = runAttemptCount < MAX_RETRIES, workManagerId = this.id, workAttempt = runAttemptCount)) {
            is SyncResult.Success -> Result.success()
            is SyncResult.Failure -> if ((result.error == SyncError.BUSY || result.error in DropboxSync.retryableErrors) && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else if (automatic) Result.success() else Result.failure()
        }
    }
}

internal const val MAX_RETRIES = 6

internal fun scheduledBackupOperationId(requestId: String, generation: String, window: Long?) =
    sha256("$requestId/$generation/${window ?: 0}")

internal fun waitingScheduleRevision(operationId: String, selectedAt: Long) = sha256("$operationId/$selectedAt")

// A live observer can subscribe before WorkManager publishes the running attempt.
// Once it has seen that attempt, a reset to zero (periodic work completed its
// period) is terminal for this wait even though the WorkRequest UUID persists.
internal class LiveWaitTracker(private val expectedAttempts: Int) {
    private var observed = false
    fun ended(attempts: Int, matches: Boolean, finished: Boolean): Boolean {
        if (finished) return true
        if (matches) {
            observed = true
            return false
        }
        return observed || attempts >= expectedAttempts
    }
}

internal data class WaitingWork(
    val requestId: UUID,
    val completedAttempts: Int,
    val window: Long?,
    val windowEndsAt: Long?,
    val scheduleRevision: String,
) {
    // WorkManager increments the persisted count when a run starts. Periodic
    // work resets it after completing the period, even though the UUID stays the same.
    fun belongsTo(info: WorkInfo?) = completedAttempts in 1..MAX_RETRIES && info != null && info.id == requestId &&
        (info.periodicityInfo != null) == (window != null) &&
        (info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING) &&
        info.runAttemptCount == completedAttempts

    fun matchesGeneration(operationId: String, generation: String) =
        operationId == scheduledBackupOperationId(requestId.toString(), generation, window)
}

class ScheduleClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIME_CHANGED && intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(7500) { DropboxSync.instances.values.forEach { it.clockChanged() } }
            } finally {
                pending.finish()
            }
        }
    }
}

internal fun latestScheduleWindow(schedule: BackupSchedule): Long? = latestScheduleWindow(schedule, ZonedDateTime.now())

internal fun latestScheduleWindow(schedule: BackupSchedule, now: ZonedDateTime): Long? {
    val next = SyncPolicy.nextWindow(schedule, now) ?: return null
    val previous = if (schedule.frequency == BackupFrequency.DAILY) next.toLocalDate().minusDays(1)
        else next.toLocalDate().minusWeeks(1)
    return previous.atTime(schedule.time).atZone(now.zone).toInstant().toEpochMilli()
}
