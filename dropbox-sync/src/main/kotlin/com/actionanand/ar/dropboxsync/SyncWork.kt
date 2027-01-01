package com.actionanand.ar.dropboxsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.*
import kotlinx.coroutines.CancellationException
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
    private var nudged: Pair<UUID, Long>? = null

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
        waitingForPrerequisite: Boolean = false,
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
            .addTag(scheduleTag(schedule, generation))
        if (waitingForPrerequisite) builder.addTag(WAITING_FOR_PREREQUISITE)
        if (retrying) builder.clearNextScheduleTimeOverride()
        else builder.setNextScheduleTimeOverride(nextAttemptAt ?: next.toInstant().toEpochMilli())
        // Schedule overrides require UPDATE; replacement policies reject the request.
        // Await the operation so callers observe scheduling failures instead of false success.
        manager.enqueueUniquePeriodicWork(automatic, ExistingPeriodicWorkPolicy.UPDATE, builder.build()).await()
    }

    // Called under the dataset mutex. UPDATE keeps the UUID and the current period;
    // the worker remains the sole owner of automatic backup execution.
    suspend fun reconcile(
        schedule: BackupSchedule,
        generation: String,
        now: Long,
        overdueWindow: Long?,
        earliestAttemptAt: Long?,
        networkEligible: Boolean,
        active: () -> Unit,
        clockChanged: Boolean = false,
    ) {
        val existing = manager.getWorkInfosForUniqueWorkFlow(automatic).first()
            .firstOrNull { !it.state.isFinished }
        active()
        if (schedule.frequency in setOf(BackupFrequency.OFF, BackupFrequency.MANUAL)) {
            if (existing != null) configure(schedule, generation)
            return
        }
        if (existing == null) {
            configure(schedule, generation, earliestAttemptAt,
                waitingForPrerequisite = overdueWindow != null && earliestAttemptAt == null)
            return
        }
        val tag = scheduleTag(schedule, generation)
        val parked = WAITING_FOR_PREREQUISITE in existing.tags && tag in existing.tags
        if (parked && earliestAttemptAt != null && networkEligible &&
            (existing.state == WorkInfo.State.RUNNING ||
                existing.state == WorkInfo.State.ENQUEUED && existing.runAttemptCount == 0)) {
            // The previous run can still be returning to WorkManager after
            // parking its next period. UPDATE only advances that next period.
            configure(schedule, generation, earliestAttemptAt)
            return
        }
        // WorkManager owns the current attempt and its backoff, even if app
        // eligibility has changed. Only an idle period may be adjusted here.
        if (existing.state != WorkInfo.State.ENQUEUED || existing.runAttemptCount != 0) return
        val tagged = existing.tags.any { it.startsWith(SCHEDULE_TAG_PREFIX) }
        if (existing.periodicityInfo == null) {
            manager.cancelWorkById(existing.id).await()
            active()
            configure(schedule, generation, earliestAttemptAt,
                waitingForPrerequisite = overdueWindow != null && earliestAttemptAt == null)
        } else if (clockChanged || tagged && tag !in existing.tags) {
            configure(schedule, generation, earliestAttemptAt,
                waitingForPrerequisite = overdueWindow != null && earliestAttemptAt == null)
        } else if (networkEligible && earliestAttemptAt != null && overdueWindow != null &&
            existing.nextScheduleTimeMillis <= now && nudged != (existing.id to overdueWindow)) {
            configure(schedule, generation, earliestAttemptAt)
            nudged = existing.id to overdueWindow
        } else if (!tagged) {
            // Adopt a request from an older version without changing its deadline.
            configure(schedule, generation, existing.nextScheduleTimeMillis)
        }
    }

    fun cancelAll() {
        manager.cancelUniqueWork(manual)
        manager.cancelUniqueWork(automatic)
    }

    suspend fun awaitWorkEnd(requestId: UUID) {
        manager.getWorkInfoByIdFlow(requestId).first { it == null || it.state.isFinished }
    }

    suspend fun awaitWaitEnd(wait: WaitingWork) {
        // WorkManager persists the increment before invoking doWork. A wait
        // created inside doWork can therefore be reconciled with the first DB
        // snapshot, including a periodic reset to zero if emissions coalesced.
        manager.getWorkInfoByIdFlow(wait.requestId).first { !wait.belongsTo(it) }
    }

    private fun scheduleTag(schedule: BackupSchedule, generation: String) =
        SCHEDULE_TAG_PREFIX + sha256("$generation/$schedule")

    private companion object {
        const val SCHEDULE_TAG_PREFIX = "ar-backup-schedule:"
        const val WAITING_FOR_PREREQUISITE = "ar-backup-prerequisite"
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
        (info.runAttemptCount == completedAttempts ||
            // The next retry has entered WorkManager but may not have claimed
            // the operation yet. Keep its waiting cancellation action valid.
            info.state == WorkInfo.State.RUNNING && info.runAttemptCount == completedAttempts + 1)

    fun matchesGeneration(operationId: String, generation: String) =
        operationId == scheduledBackupOperationId(requestId.toString(), generation, window)
}

class ScheduleClockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIME_CHANGED && intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                withTimeoutOrNull(7500) {
                    DropboxSync.instances.values.forEach { sync ->
                        try {
                            sync.clockChanged()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Log.w("ARDropboxSync", "Clock-change reconciliation failed: ${error.javaClass.simpleName}")
                        }
                    }
                }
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
