package com.actionanand.ar.dropboxsync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZonedDateTime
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

    fun allows(policy: BackupNetwork): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && when (policy) {
            BackupNetwork.CONNECTED -> true
            BackupNetwork.UNMETERED -> capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            BackupNetwork.WIFI -> capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }

    private fun input(generation: String, automatic: Boolean) =
        workDataOf("scope" to id, "generation" to generation, "automatic" to automatic)

    private fun constraints(schedule: BackupSchedule): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (schedule.network == BackupNetwork.UNMETERED) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()
}

/** WorkManager reflects this public class. */
class DropboxSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("scope") ?: return Result.failure()
        val generation = inputData.getString("generation") ?: return Result.failure()
        val sync = DropboxSync.instances[id]
        if (sync == null) {
            WorkManager.getInstance(applicationContext).cancelWorkById(this.id)
            return Result.failure()
        }
        val automatic = inputData.getBoolean("automatic", false)
        return when (val result = sync.performWork(generation, automatic)) {
            is SyncResult.Success -> Result.success()
            is SyncResult.Failure -> if ((result.error == SyncError.BUSY || result.error in DropboxSync.retryableErrors) && runAttemptCount < 6) {
                Result.retry()
            } else if (automatic) Result.success() else Result.failure()
        }
    }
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

internal fun latestScheduleWindow(schedule: BackupSchedule): Long? {
    val now = ZonedDateTime.now()
    val next = SyncPolicy.nextWindow(schedule, now) ?: return null
    val previous = if (schedule.frequency == BackupFrequency.DAILY) next.toLocalDate().minusDays(1)
        else next.toLocalDate().minusWeeks(1)
    return previous.atTime(schedule.time).atZone(now.zone).toInstant().toEpochMilli()
}
