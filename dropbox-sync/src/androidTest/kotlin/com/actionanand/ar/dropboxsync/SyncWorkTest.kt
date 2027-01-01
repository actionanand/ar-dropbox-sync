package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

class SyncWorkTest {
    @Test fun reconciliationDoesNotMoveAValidPeriodicRetryBeforeItsBackoff() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = UUID.randomUUID().toString()
        val scheduler = SyncWork(context, scope)
        val manager = WorkManager.getInstance(context)
        val name = "ar-dropbox-sync-$scope-automatic"
        val request = PeriodicWorkRequestBuilder<WaitingNoticeFixtureWorker>(1, TimeUnit.HOURS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS).build()
        try {
            manager.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, request).await()
            val pending = withTimeout(20_000) {
                manager.getWorkInfoByIdFlow(request.id).first {
                    it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1
                }!!
            }
            val now = ZonedDateTime.now()
            scheduler.reconcile(BackupSchedule(BackupFrequency.DAILY), scope, now.toInstant().toEpochMilli(),
                now.minusHours(2).toInstant().toEpochMilli(), now.toInstant().toEpochMilli(),
                networkEligible = true, active = {})
            val after = manager.getWorkInfoByIdFlow(request.id).first()
            assertEquals(pending, after)
        } finally {
            manager.cancelWorkById(request.id).await()
        }
    }

    @Test fun firstWorkInfoSnapshotCanAlreadyShowAPeriodicAttemptReset() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = UUID.randomUUID().toString()
        val scheduler = SyncWork(context, scope)
        val manager = WorkManager.getInstance(context)
        val name = "ar-dropbox-sync-$scope-automatic"
        val now = ZonedDateTime.now()
        try {
            scheduler.configure(BackupSchedule(BackupFrequency.DAILY), scope,
                nextAttemptAt = now.plusHours(2).toInstant().toEpochMilli())
            val current = manager.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).single()
            assertEquals(WorkInfo.State.ENQUEUED, current.state)
            assertEquals(0, current.runAttemptCount)
            val wait = WaitingWork(current.id, 1, now.toInstant().toEpochMilli(), null, "revision")
            withTimeout(5_000) { scheduler.awaitWaitEnd(wait) }
        } finally {
            scheduler.cancelAll()
        }
    }

    @Test fun updatesPeriodicOverrideAndNetworkWithoutReplacingWorker() = runBlocking(Dispatchers.IO) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val scheduler = SyncWork(context, id)
        val manager = WorkManager.getInstance(context)
        val name = "ar-dropbox-sync-$id-automatic"
        fun active() = manager.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }
        val now = ZonedDateTime.now()
        val daily = BackupSchedule(BackupFrequency.DAILY, now.plusHours(2).toLocalTime())
        val firstAt = now.plusHours(2).toInstant().toEpochMilli()
        val secondAt = now.plusHours(3).toInstant().toEpochMilli()
        try {
            scheduler.configure(daily, id, nextAttemptAt = firstAt)
            val first = active().single()
            assertEquals(WorkInfo.State.ENQUEUED, first.state)
            assertEquals(firstAt, first.nextScheduleTimeMillis)
            scheduler.configure(daily.copy(network = BackupNetwork.UNMETERED), id, nextAttemptAt = secondAt)
            val updated = active().single()
            assertEquals(first.id, updated.id)
            assertEquals(secondAt, updated.nextScheduleTimeMillis)
            assertEquals(NetworkType.UNMETERED, updated.constraints.requiredNetworkType)
            scheduler.configure(daily.copy(frequency = BackupFrequency.MANUAL), id)
            assertTrue(active().isEmpty())
            scheduler.configure(daily, id, nextAttemptAt = firstAt)
            assertEquals(firstAt, active().single().nextScheduleTimeMillis)
            scheduler.configure(daily.copy(frequency = BackupFrequency.OFF), id)
            assertTrue(active().isEmpty())
        } finally {
            scheduler.cancelAll()
        }
    }
}
