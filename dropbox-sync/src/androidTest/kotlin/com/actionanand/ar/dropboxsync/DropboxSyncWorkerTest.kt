package com.actionanand.ar.dropboxsync

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.WorkInfo
import androidx.work.await
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import java.io.File
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class DropboxSyncWorkerTest {
    @Test fun recoveredWaitTracksActualWorkCancellation() = runBlocking {
        recoveredFixture { f ->
            val request = f.retryingRequest()
            val id = f.postOrphanWait(request, completedAttempts = 1)
            assertNull(f.sync.operationState.value)
            checkTerminal(f.notice(id, WAITING).notification, R.string.ar_transfer_network)
            f.manager.cancelWorkById(request).await()
            f.awaitNoNotice(id)
            assertEquals(0, f.remote.uploadCalls)
        }
    }

    @Test fun recoveredWaitRetiresAfterPeriodicAttemptCountResets() = runBlocking {
        recoveredFixture { f ->
            val schedule = f.setAutomaticSchedule(BackupFrequency.DAILY, ZonedDateTime.now().plusHours(1))
            val request = f.request(schedule)
            val window = requireNotNull(latestScheduleWindow(schedule))
            val deadline = requireNotNull(SyncPolicy.nextWindow(schedule, ZonedDateTime.now())).toInstant().toEpochMilli()
            // WorkManager retained the periodic UUID but reset the attempt count for the next period.
            val info = f.manager.getWorkInfoByIdFlow(request.id).first { it?.state == WorkInfo.State.ENQUEUED }
            assertEquals(0, info?.runAttemptCount)
            val id = f.postOrphanWait(request.id, MAX_RETRIES, window, deadline)
            assertNull(f.sync.operationState.value)
            f.awaitNoNotice(id)
            assertEquals(0, f.remote.uploadCalls)
        }
    }

    @Test fun recoveredWaitIsRetiredWhenOriginalWorkOrAccountIsMissing() = runBlocking {
        recoveredFixture { f ->
            val id = f.postOrphanWait(UUID.randomUUID(), 1)
            assertNull(f.sync.operationState.value)
            f.awaitNoNotice(id)
        }
        recoveredFixture { f ->
            val id = f.postOrphanWait(f.retryingRequest(), 1, generation = UUID.randomUUID().toString())
            assertNull(f.sync.operationState.value)
            f.awaitNoNotice(id)
        }
    }

    @Test fun obsoletePeriodicInvocationRetiresOnlyItsRecoveredAttempt() = runBlocking {
        recoveredFixture { f ->
            val schedule = f.setAutomaticSchedule(BackupFrequency.DAILY, ZonedDateTime.now().plusHours(1))
            val request = f.request(schedule)
            val window = requireNotNull(latestScheduleWindow(schedule))
            val deadline = requireNotNull(SyncPolicy.nextWindow(schedule, ZonedDateTime.now())).toInstant().toEpochMilli()
            val id = f.postOrphanWait(request.id, 1, window, deadline)
            val saved = requireNotNull(f.dataset.readSettings())
            f.dataset.writeSettings(saved.copy(window = window))
            assertNull(f.sync.operationState.value)
            assertEquals(Result.success(), f.run(request, attempt = 1))
            f.awaitNoNotice(id)
            assertEquals(0, f.remote.listCalls)
        }
    }

    @Test fun recoveredWaitIsRetiredByCurrentScheduleAndAuthorizationChanges() = runBlocking {
        for (retire in listOf<suspend (DropboxSync<String>) -> Unit>(
            { assertTrue(it.setSchedule(BackupSchedule(frequency = BackupFrequency.MANUAL)) is SyncResult.Success) },
            { assertTrue(it.setEnabled(false) is SyncResult.Success) },
            { assertTrue(it.disconnect() is SyncResult.Success) },
            { it.configureOperations(BackupOperationOptions(isAuthorized = { false })) },
            { it.interruptBackgroundOperation() },
        )) {
            recoveredFixture { f ->
                val id = f.postOrphanWait(f.retryingRequest(), 1)
                assertNull(f.sync.operationState.value)
                checkTerminal(f.notice(id, WAITING).notification, R.string.ar_transfer_network)
                retire(f.sync)
                f.awaitNoNotice(id)
                f.sync.configureOperations(BackupOperationOptions())
                assertEquals(0, f.remote.uploadCalls)
            }
        }
    }

    @Test fun scheduledUploadAndNoChangeHaveDistinctDismissibleResults() = runBlocking {
        fixture { f ->
            f.enableNotifications()
            val schedule = f.setAutomaticSchedule(BackupFrequency.DAILY, ZonedDateTime.now().plusHours(1))
            val request = f.request(schedule)
            val release = CompletableDeferred<Unit>()
            f.remote.listGate = release
            val worker = async { f.run(request) }
            lateinit var id: String
            try {
                f.awaitStatus(BackupOperationStatus.RUNNING)
                id = requireNotNull(f.sync.operationState.value).id
                val progress = f.notice(id, PROGRESS).notification
                assertTrue(progress.flags and Notification.FLAG_ONGOING_EVENT != 0)
                assertTrue(progress.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
                assertEquals(1, progress.actions.size)
            } finally { release.complete(Unit) }
            assertEquals(Result.success(), worker.await())
            checkTerminal(f.notice(id, TERMINAL).notification, R.string.ar_transfer_backup_completed)
            assertFalse(f.hasProgress(id))
            assertEquals(Result.success(), f.run(f.request()))
            val current = requireNotNull(f.sync.operationState.value).id
            assertNotEquals(id, current)
            checkTerminal(f.notice(current, TERMINAL).notification, R.string.ar_transfer_up_to_date)
            assertEquals(1, f.remote.uploadCalls)
        }
    }

    @Test fun cancellationAfterTheInitialMarkerCheckPreventsRetryClaim() = runBlocking {
        fixture { f -> assertCancellationAroundClaim(f, afterClaim = false) }
    }

    @Test fun cancellationImmediatelyAfterRetryClaimPreventsProviderAccess() = runBlocking {
        fixture { f -> assertCancellationAroundClaim(f, afterClaim = true) }
    }

    private suspend fun assertCancellationAroundClaim(f: Fixture, afterClaim: Boolean) = coroutineScope {
        f.enableNotifications()
        val request = f.request()
        f.remote.listBlocked = true
        assertEquals(Result.retry(), f.run(request))
        val id = f.sync.operationState.value!!.id
        val cancel = f.notificationAction(id).second
        val calls = f.remote.listCalls
        f.remote.listBlocked = false

        // The first authorization check is after the fast marker lookup. The
        // second runs on the claimed attempt before it reaches the provider.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val dispatching = AtomicBoolean()
        val checks = AtomicInteger()
        val checkpoint = if (afterClaim) 2 else 1
        val options = f.sync.operationOptions
        f.sync.configureOperations(BackupOperationOptions(isAuthorized = {
            if (dispatching.get() && checks.incrementAndGet() == checkpoint) {
                entered.complete(Unit)
                runBlocking { withTimeout(10_000) { release.await() } }
            }
            true
        }))
        // Configuration can check host authorization while retiring notices from startup.
        dispatching.set(true)
        val dispatch = async { f.run(request, attempt = 1) }
        try {
            withTimeout(10_000) { entered.await() }
            assertEquals(if (afterClaim) BackupOperationStatus.RUNNING else BackupOperationStatus.WAITING_FOR_NETWORK,
                f.sync.operationState.value!!.status)
            cancel.send()
            if (afterClaim) {
                withTimeout(10_000) { f.sync.operationState.first { it?.canCancel == false } }
            } else {
                f.awaitStatus(BackupOperationStatus.CANCELLED)
            }
        } finally {
            release.complete(Unit)
        }
        assertEquals(if (afterClaim) Result.failure() else Result.success(), dispatch.await())
        f.sync.configureOperations(options)
        f.awaitStatus(BackupOperationStatus.CANCELLED)
        assertEquals(Result.success(), f.run(request, attempt = 2))
        assertEquals(calls, f.remote.listCalls)
        assertEquals(0, f.remote.uploadCalls)
        assertEquals(Result.success(), f.run(f.request()))
        assertEquals(1, f.remote.uploadCalls)
    }

    @Test fun activeCancellationAtLostUploadReplySuppressesRetryButAllowsCommitVerification() = runBlocking {
        fixture { f ->
            val request = f.request()
            val failedReply = CompletableDeferred<Unit>()
            val releaseFailure = CompletableDeferred<Unit>()
            f.remote.loseUploadReply = true
            f.remote.onLostReply = {
                failedReply.complete(Unit)
                withTimeout(10_000) { releaseFailure.await() }
            }
            val dispatch = async { f.run(request) }
            try {
                withTimeout(10_000) { failedReply.await() }
                assertTrue(f.sync.cancelOperation(f.sync.operationState.value!!.id))
            } finally {
                releaseFailure.complete(Unit)
            }
            assertEquals(Result.failure(), dispatch.await())
            f.awaitStatus(BackupOperationStatus.RECOVERY_REQUIRED)
            val pending = f.dataset.journal(Fixture.ACCOUNT).read().pending!!
            val calls = f.remote.listCalls
            assertEquals(Result.success(), f.run(request, attempt = 1))
            assertEquals(calls, f.remote.listCalls)
            assertEquals(Result.failure(), f.run(f.request()))
            assertEquals(pending, f.dataset.journal(Fixture.ACCOUNT).read().pending)
            assertEquals(1, f.remote.uploadCalls)
            assertEquals(0, f.remote.resumeCalls)

            f.remote.exposeCommit()
            assertEquals(Result.success(), f.run(f.request()))
            assertNull(f.dataset.journal(Fixture.ACCOUNT).read().pending)
            assertEquals(1, f.remote.uploadCalls)
            assertEquals(0, f.remote.resumeCalls)
        }
    }

    @Test fun rejectedCancellationDuringVerificationDoesNotBlockTheSameRequest() = runBlocking {
        fixture { f ->
            val request = f.request()
            val verifying = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            f.remote.beforeDownload = {
                verifying.complete(Unit)
                withTimeout(10_000) { resume.await() }
                throw SyncException(SyncError.NETWORK)
            }
            val dispatch = async { f.run(request) }
            try {
                withTimeout(10_000) { verifying.await() }
                assertEquals(SyncStage.DOWNLOADING, f.sync.operationState.value!!.stage)
                assertNotNull(f.dataset.journal(Fixture.ACCOUNT).read().pending?.receipt)
                assertFalse(f.sync.cancelOperation(f.sync.operationState.value!!.id))
            } finally {
                resume.complete(Unit)
            }
            assertEquals(Result.retry(), dispatch.await())
            f.remote.beforeDownload = {}
            assertEquals(Result.success(), f.run(request, attempt = 1))
            assertNull(f.dataset.journal(Fixture.ACCOUNT).read().pending)
            assertEquals(1, f.remote.uploadCalls)
            assertEquals(0, f.remote.resumeCalls)
        }
    }

    @Test fun actualRequestIdsKeepRetriesTogetherAndSeparateQueuedBackups() = runBlocking {
        fixture { f ->
            f.enableNotifications()
            val a = f.request()
            f.remote.listBlocked = true
            assertEquals(Result.retry(), f.run(a))
            val waiting = f.sync.operationState.value!!
            assertEquals(BackupOperationStatus.WAITING_FOR_NETWORK, waiting.status)
            val expected = sha256("${a.id}/${f.generation}/0")
            assertEquals(expected, waiting.id)
            val actionA = f.notificationAction(expected)
            val notice = f.notice(expected, WAITING).notification
            assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(0, notice.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertEquals(1, notice.actions.size)
            assertEquals(1, notice.extras.waitingWork()?.completedAttempts)
            assertFalse(f.hasProgress(expected))
            assertEquals(Result.retry(), f.run(a, attempt = 1))
            assertEquals(expected, f.sync.operationState.value?.id)
            val next = f.notice(expected, WAITING, completedAttempts = 2).notification
            assertEquals(a.id, next.extras.waitingWork()?.requestId)
            assertEquals(actionA.first, f.notificationAction(expected).first)
            actionA.second.send()
            f.awaitStatus(BackupOperationStatus.CANCELLED)
            f.awaitNoNotice(expected)
            val calls = f.remote.listCalls
            assertEquals(Result.success(), f.run(a, attempt = 2))
            assertEquals(calls, f.remote.listCalls)

            val b = f.request()
            val release = CompletableDeferred<Unit>()
            f.remote.listBlocked = false
            f.remote.listGate = release
            val attempt = async { f.run(b) }
            try {
                f.awaitStatus(BackupOperationStatus.RUNNING)
                val bId = sha256("${b.id}/${f.generation}/0")
                assertEquals(bId, f.sync.operationState.value?.id)
                assertNotEquals(actionA.first, f.notificationAction(bId).first)
                actionA.second.send()
                assertFalse(f.sync.cancelOperation(expected))
            } finally {
                release.complete(Unit)
            }
            assertEquals(Result.success(), attempt.await())
            assertEquals(BackupOperationStatus.COMPLETED, f.sync.operationState.value?.status)
            assertEquals(1, f.remote.uploadCalls)
            assertNull(f.sync.connectionGeneration.value)
        }
    }

    @Test fun stoppedExhaustedAndRevokedRequestsReleaseTheirWait() = runBlocking {
        fixture { f ->
            f.remote.listBlocked = true
            val stopped = f.request()
            assertEquals(Result.retry(), f.run(stopped))
            f.manager.cancelWorkById(stopped.id).await()
            f.awaitStatus(BackupOperationStatus.INTERRUPTED)
            assertFalse(f.sync.operationState.value!!.canCancel)

            val exhausted = f.request()
            assertEquals(Result.retry(), f.run(exhausted, attempt = 5))
            assertEquals(Result.failure(), f.run(exhausted, attempt = 6))
            f.awaitStatus(BackupOperationStatus.INTERRUPTED)
            assertFalse(f.sync.operationState.value!!.canCancel)

            val superseded = f.request()
            assertEquals(Result.retry(), f.run(superseded))
            val priorId = f.sync.operationState.value!!.id
            val revoked = f.request()
            assertEquals(Result.retry(), f.run(revoked))
            assertNotEquals(priorId, f.sync.operationState.value?.id)
            assertFalse(f.sync.cancelOperation(priorId))
            val authorized = AtomicBoolean(false)
            f.sync.configureOperations(BackupOperationOptions(isAuthorized = authorized::get))
            assertTrue(f.sync.interruptBackgroundOperation())
            f.awaitStatus(BackupOperationStatus.INTERRUPTED)
            val calls = f.remote.listCalls
            assertEquals(Result.failure(), f.run(revoked, attempt = 1))
            assertEquals(calls, f.remote.listCalls)

            authorized.set(true)
            f.remote.listBlocked = false
            assertEquals(Result.success(), f.run(revoked, attempt = 2))
            assertEquals(Result.success(), f.run(f.request()))
            assertEquals(1, f.remote.uploadCalls)
        }
    }

    @Test fun dailyAndWeeklyRolloverExpiresTheWaitAndRunsTheNextWindow() = runBlocking {
        for (frequency in listOf(BackupFrequency.DAILY, BackupFrequency.WEEKLY)) {
            fixture { f ->
                // Test-controlled invocations share the real periodic UUID. The opposite
                // metering constraint keeps the platform from running it alongside the test.
                val next = ZonedDateTime.now().plusSeconds(12)
                val schedule = f.setAutomaticSchedule(frequency, next)
                val request = f.request(schedule)
                f.remote.listBlocked = true
                assertEquals(Result.retry(), f.run(request))
                val old = f.sync.operationState.value!!.id
                f.awaitStatus(BackupOperationStatus.INTERRUPTED, timeout = 20_000)
                assertEquals(old, f.sync.operationState.value?.id)
                assertFalse(f.sync.operationState.value!!.canCancel)

                f.remote.listBlocked = false
                assertEquals(Result.success(), f.run(request, attempt = 1))
                assertNotEquals(old, f.sync.operationState.value?.id)
                assertEquals(next.toInstant().toEpochMilli() / 1_000, f.dataset.readSettings()!!.window / 1_000)
                assertEquals(1, f.remote.uploadCalls)
            }
        }
    }

    @Test fun obsoletePeriodicInvocationReleasesTheWaitBeforeProviderAccess() = runBlocking {
        fixture { f ->
            val schedule = f.setAutomaticSchedule(BackupFrequency.DAILY, ZonedDateTime.now().plusHours(1))
            val request = f.request(schedule)
            f.remote.listBlocked = true
            assertEquals(Result.retry(), f.run(request))
            val calls = f.remote.listCalls
            val previous = f.dataset.readSettings()!!
            f.dataset.writeSettings(previous.copy(window = latestScheduleWindow(schedule)!!))
            assertEquals(Result.success(), f.run(request, attempt = 1))
            assertEquals(calls, f.remote.listCalls)
            f.awaitStatus(BackupOperationStatus.INTERRUPTED)
            assertFalse(f.sync.operationState.value!!.canCancel)

            f.dataset.writeSettings(previous.copy(window = 0))
            assertEquals(Result.retry(), f.run(request, attempt = 5))
            assertEquals(Result.success(), f.run(request, attempt = 6))
            f.awaitStatus(BackupOperationStatus.INTERRUPTED)
            val exhaustedWindow = f.dataset.readSettings()!!.window
            assertEquals(latestScheduleWindow(schedule), exhaustedWindow)
            val callsAfterExhaustion = f.remote.listCalls
            assertEquals(Result.success(), f.run(request))
            assertEquals(callsAfterExhaustion, f.remote.listCalls)

            f.remote.listBlocked = false
            assertEquals(Result.success(), f.run(f.request()))
            assertEquals(1, f.remote.uploadCalls)
        }
    }

    @Test fun cancelledPreparedUploadIsNeverRetransmittedAndItsRemoteCommitCanBeVerified() = runBlocking {
        fixture { f ->
            val a = f.request()
            f.remote.loseUploadReply = true
            assertEquals(Result.retry(), f.run(a))
            val pending = f.dataset.journal(Fixture.ACCOUNT).read().pending!!
            assertTrue(f.sync.cancelOperation(f.sync.operationState.value!!.id))
            f.awaitStatus(BackupOperationStatus.RECOVERY_REQUIRED)
            val b = f.request()
            assertEquals(Result.failure(), f.run(b))
            assertEquals(pending, f.dataset.journal(Fixture.ACCOUNT).read().pending)
            assertEquals(0, f.remote.resumeCalls)
            assertEquals(1, f.remote.uploadCalls)

            f.remote.exposeCommit()
            assertEquals(Result.success(), f.run(f.request()))
            assertEquals(0, f.remote.resumeCalls)
            assertEquals(1, f.remote.uploadCalls)
            assertNull(f.dataset.journal(Fixture.ACCOUNT).read().pending)
            assertEquals(BackupOperationStatus.COMPLETED, f.sync.operationState.value?.status)
        }
    }

    private suspend fun fixture(test: suspend (Fixture) -> Unit) {
        val fixture = Fixture(InstrumentationRegistry.getInstrumentation().targetContext)
        try { fixture.sync; test(fixture) } finally { fixture.close() }
    }

    private suspend fun recoveredFixture(test: suspend (Fixture) -> Unit) {
        val fixture = Fixture(InstrumentationRegistry.getInstrumentation().targetContext)
        try { fixture.enableNotifications(); test(fixture) } finally { fixture.close() }
    }

    private data class Request(val id: UUID, val input: Data, val tags: Set<String>)

    private class Fixture(private val context: Context) {
        val generation = UUID.randomUUID().toString()
        private val namespace = "worker-${UUID.randomUUID()}"
        private val namespacedApp = "${context.packageName}/$namespace/demo"
        private val identity = sha256(listOf("auth-v2", namespacedApp, "").joinToString("\u0000"))
        private val scopeId = sha256("work-v2/" + sha256(listOf(namespacedApp, "", "", "Backup", "backup").joinToString("\u0000")))
        val dataset = DeviceStore(context, sha256(listOf("dataset-v2", identity, "").joinToString("\u0000")))
        val remote = TestRemote()
        val manager = WorkManager.getInstance(context)
        private val requests = mutableListOf<UUID>()
        init {
            DeviceStore(context, identity).saveBinding(Binding(null, ACCOUNT, "Synthetic worker", generation))
        }

        val sync by lazy {
            DropboxSync.initializeInstance(context, DropboxSyncConfig("Worker boundary", storageNamespace = namespace),
                Adapter, demonstrationRemote = remote, startConnectionRefresh = false)
        }

        suspend fun retryingRequest(): UUID {
            val work = OneTimeWorkRequestBuilder<WaitingNoticeFixtureWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS).build()
            requests += work.id
            manager.enqueue(work).await()
            withTimeout(15_000) {
                manager.getWorkInfoByIdFlow(work.id).first { it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
            }
            return work.id
        }

        suspend fun postOrphanWait(request: UUID, completedAttempts: Int, window: Long? = null, deadline: Long? = null,
            generation: String = this.generation): String {
            val settings = dataset.readSettings() ?: SavedSettings(true, BackupSchedule()).also(dataset::writeSettings)
            val id = scheduledBackupOperationId(request.toString(), generation, window)
            val work = WaitingWork(request, completedAttempts, window, deadline, waitingScheduleRevision(id, settings.selectedAt))
            val item = RunningBackup(id, generation, BackupOperationOptions(), false, { true }, nextTransferNotificationId(),
                null, CompletableDeferred(), ScheduledRetry(request.toString(), deadline, null, work))
            val state = MutableStateFlow<BackupOperationState?>(BackupOperationState(id,
                BackupOperationType.SCHEDULED_BACKUP, BackupOperationStatus.WAITING_FOR_NETWORK, SyncStage.LISTING,
                null, canCancel = true, background = false, minimized = false))
            TransferServiceEntry(item, state, scopeId) { false }.postWaiting(context, work)
            assertNotNull(notice(id, WAITING).notification.actions?.singleOrNull())
            BackupTransferService.reconcileOrphans(context)
            withTimeout(10_000) {
                while (notices(id).none { it.notification.actions.isNullOrEmpty() }) delay(25)
            }
            return id
        }

        fun enableNotifications() {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(context.packageName, permission)
            }
        }

        fun setAutomaticSchedule(frequency: BackupFrequency, next: ZonedDateTime): BackupSchedule {
            val current = BackupConnectivityMonitor.get(context).current()
            val network = if (current.metered) BackupNetwork.UNMETERED else BackupNetwork.METERED
            val schedule = BackupSchedule(frequency, next.toLocalTime().withNano(0), next.dayOfWeek, network)
            dataset.writeSettings(SavedSettings(true, schedule, selectedAt = next.minusDays(8).toInstant().toEpochMilli()))
            return schedule
        }

        suspend fun request(schedule: BackupSchedule? = null): Request {
            val input = workDataOf("scope" to scopeId, "generation" to generation, "automatic" to (schedule != null))
            if (schedule == null) {
                val work = OneTimeWorkRequestBuilder<DropboxSyncWorker>().setInputData(input)
                    .setInitialDelay(1, TimeUnit.DAYS).build()
                requests += work.id
                manager.enqueue(work).await()
                return Request(work.id, input, work.tags)
            }
            val constraint = if (schedule.network == BackupNetwork.METERED) NetworkType.METERED else NetworkType.UNMETERED
            val work = PeriodicWorkRequestBuilder<DropboxSyncWorker>(1, TimeUnit.HOURS).setInputData(input)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(constraint).build())
                .setInitialDelay(1, TimeUnit.DAYS).build()
            requests += work.id
            manager.enqueueUniquePeriodicWork("ar-dropbox-sync-$scopeId-automatic", ExistingPeriodicWorkPolicy.KEEP, work).await()
            return Request(work.id, input, work.tags)
        }

        @SuppressLint("RestrictedApi") // Drive controlled attempts with the real WorkRequest UUID and inputs.
        suspend fun run(request: Request, attempt: Int = 0): Result {
            // A production WorkerWrapper persists this count before invoking doWork.
            // Mirror the dispatch bookkeeping while retaining the ineligible platform job.
            val database = (manager as WorkManagerImpl).workDatabase
            val requests = database.workSpecDao()
            val id = request.id.toString()
            database.runInTransaction {
                val current = requests.getWorkSpec(id)
                if (current != null && !current.state.isFinished) {
                    if (current.runAttemptCount > attempt + 1) requests.resetWorkSpecRunAttemptCount(id)
                    val previous = requests.getWorkSpec(id)!!.runAttemptCount
                    repeat(attempt + 1 - previous) { requests.incrementWorkSpecRunAttemptCount(id) }
                    requests.setState(WorkInfo.State.RUNNING, id)
                }
            }
            val executor = Executor { it.run() }
            val parameters = WorkerParameters(request.id, request.input, request.tags, WorkerParameters.RuntimeExtras(),
                attempt, 0, executor, Dispatchers.IO, WorkManagerTaskExecutor(executor), manager.configuration.workerFactory,
                { _, _, _ -> error("Unexpected WorkManager progress callback") },
                { _, _, _ -> error("Unexpected WorkManager foreground callback") })
            try {
                return DropboxSyncWorker(context, parameters).doWork()
            } finally {
                database.runInTransaction {
                    if (requests.getState(id) == WorkInfo.State.RUNNING) requests.setState(WorkInfo.State.ENQUEUED, id)
                }
            }
        }

        suspend fun notificationAction(operationId: String): Pair<Int, PendingIntent> =
            workerCancellationNotification(context, operationId)

        suspend fun notice(operationId: String, kind: String, completedAttempts: Int? = null) = withTimeout(15_000) {
            fun matches(notice: StatusBarNotification): Boolean {
                val extras = notice.notification.extras
                return extras.getString(TRANSFER_KIND) == kind &&
                    (completedAttempts == null || extras.waitingWork()?.completedAttempts == completedAttempts)
            }
            var found = notices(operationId).firstOrNull(::matches)
            while (found == null) {
                delay(50)
                found = notices(operationId).firstOrNull(::matches)
            }
            found
        }

        fun hasProgress(operationId: String) = notices(operationId).any { it.notification.extras.getString(TRANSFER_KIND) == PROGRESS }

        suspend fun awaitNoNotice(operationId: String) = withTimeout(15_000) {
            while (notices(operationId).isNotEmpty()) delay(50)
        }

        private fun notices(operationId: String): List<StatusBarNotification> =
            context.getSystemService(NotificationManager::class.java).activeNotifications.filter {
                it.notification.extras.getString(BackupTransferService.ID) == operationId
            }

        suspend fun awaitStatus(status: BackupOperationStatus, timeout: Long = 10_000) {
            withTimeout(timeout) { sync.operationState.first { it?.status == status } }
        }

        suspend fun close() {
            requests.forEach { manager.cancelWorkById(it).await() }
            sync.disconnect()
        }

        companion object { const val ACCOUNT = "fixture" }
    }

    private object Adapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "worker payload"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = error("Unexpected preview")
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) = error("Unexpected restore")
    }

    private class TestRemote : RecoverableFileBackupRemote {
        var listBlocked = false
        var listGate: CompletableDeferred<Unit>? = null
        var loseUploadReply = false
        var onLostReply: suspend () -> Unit = {}
        var beforeDownload: suspend () -> Unit = {}
        var listCalls = 0
        var uploadCalls = 0
        var resumeCalls = 0
        private var bytes = ByteArray(0)
        private var committed: BackupFile? = null
        private var visible = false

        fun exposeCommit() { visible = true }
        override suspend fun list(): List<BackupFile> {
            listCalls++
            listGate?.await()
            if (listBlocked) throw SyncException(SyncError.NETWORK)
            return if (visible) listOfNotNull(committed) else emptyList()
        }
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile {
            uploadCalls++
            this.bytes = bytes.copyOf()
            val receipt = BackupFile("fixture", "1", path, bytes.size.toLong(), DropboxContentHash.of(bytes), 1)
            committed = receipt
            if (loseUploadReply) {
                val failure = SyncException(SyncError.NETWORK)
                onLostReply()
                throw failure
            }
            exposeCommit()
            return receipt
        }
        override suspend fun resumePending(pending: PendingBackup): BackupFile? {
            resumeCalls++
            exposeCommit()
            return committed
        }
        override suspend fun download(file: BackupFile, limit: Long): ByteArray {
            beforeDownload()
            return bytes.copyOf()
        }
        override fun discardPending(pending: PendingBackup) = Unit
        override fun temporaryBackup(): File = error("Unexpected file staging")
        override suspend fun downloadTo(file: BackupFile, limit: Long, destination: File) = error("Unexpected file download")
        override suspend fun uploadNew(path: String, source: File) = error("Unexpected file upload")
        override suspend fun uploadPending(pending: PendingBackup, source: File) = error("Unexpected file upload")
        override suspend fun replaceIfCurrent(file: BackupFile, source: File) = error("Unexpected replacement")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected deletion")
    }
}

class WaitingNoticeFixtureWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val completion = completions[id] ?: return Result.retry()
        completion.await()
        return Result.success()
    }

    companion object {
        val completions = java.util.concurrent.ConcurrentHashMap<UUID, CompletableDeferred<Unit>>()
    }
}

internal suspend fun workerCancellationNotification(context: Context, operationId: String): Pair<Int, PendingIntent> =
    withTimeout(15_000) {
        val notifications = context.getSystemService(NotificationManager::class.java)
        var action: Pair<Int, PendingIntent>? = null
        while (action == null) {
            action = notifications.activeNotifications.firstNotNullOfOrNull { notice ->
                if (notice.notification.channelId != BackupTransferService.CHANNEL ||
                    notice.notification.extras.getString(BackupTransferService.ID) != operationId) null
                else notice.notification.actions?.singleOrNull()?.let { notice.id to it.actionIntent }
            }
            if (action == null) delay(50)
        }
        action
    }

internal fun checkTerminal(notification: Notification, text: Int) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals(context.getString(text), notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    assertEquals(0, notification.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE))
    assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
    assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    assertTrue(notification.actions.isNullOrEmpty())
}
