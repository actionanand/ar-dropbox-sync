package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit

class SyncWorkTest {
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
