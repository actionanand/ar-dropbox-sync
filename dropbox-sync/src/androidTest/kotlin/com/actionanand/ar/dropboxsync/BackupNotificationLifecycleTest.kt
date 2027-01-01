package com.actionanand.ar.dropboxsync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.BackoffPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class BackupNotificationLifecycleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before fun grantTestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ensureTransferChannel(context, manager)
    }

    @Test fun completionDoesNotWaitForASlowProgressObserver() = runBlocking {
        val callbacks = LinkedBlockingQueue<Runnable>()
        val scope = CoroutineScope(SupervisorJob() + object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { callbacks.add(block) }
        })
        val operations = BackupOperations(context, scope)
        val item = requireNotNull(operations.claim(BackupOperationType.SCHEDULED_BACKUP, null, detached = false))
        try {
            operations.observeScheduled(item) { false }
            operations.phase(item, SyncStage.LISTING)
            assertFalse(callbacks.isEmpty())
            operations.finish(item, SyncResult.Success(Unit))
            awaitNotice(item.id, TERMINAL)
            while (true) (callbacks.poll() ?: break).run()
            checkTerminal(awaitNotice(item.id, TERMINAL), R.string.ar_transfer_completed)
            assertFalse(notices(item.id).any { it.extras.getString(TRANSFER_KIND) == PROGRESS })
        } finally {
            scope.cancel()
            clear(item.notificationId)
        }
    }

    @Test fun allBytesReceivedIsNotCompletionAndScheduledProgressHasAnExpiry() = runBlocking {
        val (entry, state) = transfer()
        try {
            state.value = state.value!!.copy(stage = SyncStage.DOWNLOADING,
                transfer = BackupTransferProgress(SyncStage.DOWNLOADING, 754, 754))
            entry.postProgress(context)
            val progress = awaitNotice(entry.operation.id, PROGRESS)
            assertEquals(context.getString(R.string.ar_transfer_finishing_download),
                progress.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertTrue(progress.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            assertEquals(SCHEDULED_PROGRESS_LEASE_MILLIS, progress.timeoutAfter)
            assertTrue(progress.flags and Notification.FLAG_ONGOING_EVENT != 0)
            state.value = state.value!!.copy(stage = SyncStage.VERIFYING, transfer = null)
            assertEquals(R.string.ar_transfer_verifying, backupOperationStatusResource(state.value!!))
            entry.finish(context, state.value!!.copy(status = BackupOperationStatus.COMPLETED, canCancel = false), null)
            val terminal = awaitNotice(entry.operation.id, TERMINAL)
            assertEquals(0L, terminal.timeoutAfter)
            checkTerminal(terminal, R.string.ar_transfer_completed)
            assertFalse(notices(entry.operation.id).any { it.extras.getString(TRANSFER_KIND) == PROGRESS })
        } finally { clear(entry.notificationId) }
    }

    @Test fun scheduledProgressRenewsWhileRunningAndStopsAfterInterruption() = runBlocking {
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val operations = BackupOperations(context, owner)
        val item = requireNotNull(operations.claim(BackupOperationType.SCHEDULED_BACKUP, null, detached = false))
        try {
            operations.observeScheduled(item) { operations.requestCancellation(item.id, it) }
            operations.phase(item, SyncStage.DOWNLOADING, BackupTransferProgress(SyncStage.DOWNLOADING, 20, 40))
            clock.runCurrent()
            awaitNotice(item.id, PROGRESS)
            val original = manager.activeNotifications.single { it.id == item.notificationId }
            assertEquals(SCHEDULED_PROGRESS_LEASE_MILLIS, original.notification.timeoutAfter)

            // Remove the displayed notice so renewal is observable even when Android coalesces
            // identical updates or preserves the timestamp for the original key.
            manager.cancel(original.tag, original.id)
            awaitRemoved(original)
            clock.advanceTimeBy(SCHEDULED_PROGRESS_LEASE_MILLIS / 3 - 1)
            clock.runCurrent()
            assertFalse(isPresent(original))
            clock.advanceTimeBy(1)
            clock.runCurrent()
            val renewed = awaitNotice(item.id, PROGRESS)
            assertEquals(SCHEDULED_PROGRESS_LEASE_MILLIS, renewed.timeoutAfter)
            assertTrue(isPresent(original))

            assertTrue(operations.requestCancellation(item.id, interrupted = true))
            operations.finish(item, null)
            clock.advanceTimeBy(SCHEDULED_PROGRESS_LEASE_MILLIS)
            clock.runCurrent()
            checkTerminal(awaitNotice(item.id, TERMINAL), R.string.ar_transfer_interrupted)
            awaitRemoved(original)
            assertFalse(notices(item.id).any { it.extras.getString(TRANSFER_KIND) == PROGRESS })
            assertFalse(requireNotNull(operations.state.value).active)
        } finally {
            operations.finish(item, null)
            owner.cancel()
            clock.runCurrent()
            clear(item.notificationId)
        }
    }

    @Test fun lateProgressAndFailedTerminalPostingCannotLeaveAnOngoingNotification() = runBlocking {
        val complete = BackupOperationStatus.COMPLETED
        val failed = BackupOperationStatus.FAILED
        val cases = listOf(
            Triple(BackupOperationOptions(), complete, R.string.ar_transfer_completed),
            Triple(BackupOperationOptions(), failed, R.string.ar_transfer_failed),
            Triple(BackupOperationOptions(), BackupOperationStatus.CANCELLED, null),
            Triple(BackupOperationOptions(notifyOnFailure = false), failed, null),
            Triple(BackupOperationOptions(notifyOnCompletion = false), complete, null),
            Triple(BackupOperationOptions(isAuthorized = {
                // Model the host losing permission just as the terminal update is attempted.
                throw SecurityException("Fixture permission loss")
            }), complete, null),
        )
        for ((options, status, text) in cases) {
            val (entry, state) = transfer(options)
            try {
                entry.postProgress(context)
                awaitNotice(entry.operation.id, PROGRESS)
                entry.finish(context, state.value!!.copy(status = status, canCancel = false), null)
                // A collector resumes with an earlier state after finish returned.
                entry.postProgress(context)
                if (text != null) checkTerminal(awaitNotice(entry.operation.id, TERMINAL), text)
                else withTimeout(10_000) { while (notices(entry.operation.id).isNotEmpty()) delay(25) }
                assertFalse(notices(entry.operation.id).any { it.extras.getString(TRANSFER_KIND) == PROGRESS })
            } finally { clear(entry.notificationId) }
        }
    }

    @Test fun restartClearsOnlyOrphanProgressAndRetiresExpiredCancelActions() = runBlocking {
        val (active, _) = transfer()
        val (orphan, progress) = transfer()
        val (waiting, waitState) = transfer()
        val (terminal, terminalState) = transfer()
        val hostChannel = "fixture-journey"
        val hostId = nextTransferNotificationId()
        val legacyId = nextTransferNotificationId()
        try {
            assertTrue(BackupTransferService.register(context, active))
            active.postProgress(context)
            orphan.postProgress(context)
            waitState.value = waitState.value!!.copy(status = BackupOperationStatus.WAITING_FOR_NETWORK)
            waiting.postWaiting(context, null)
            terminal.finish(context, terminalState.value!!.copy(status = BackupOperationStatus.FAILED, canCancel = false), null)
            manager.createNotificationChannel(NotificationChannel(hostChannel, "Fixture Journey", NotificationManager.IMPORTANCE_LOW))
            manager.notify(hostId, Notification.Builder(context, hostChannel).setContentTitle("Fixture Journey")
                .setSmallIcon(R.drawable.ar_backup_notification).setOngoing(true).setProgress(100, 5, false).build())
            manager.notify(legacyId, Notification.Builder(context, BackupTransferService.CHANNEL).setContentTitle("Legacy backup")
                .setSmallIcon(R.drawable.ar_backup_notification).setOngoing(true).setProgress(100, 0, true).build())
            awaitNotice(progress.value!!.id, PROGRESS)
            awaitNotice(waitState.value!!.id, WAITING)
            assertTrue("The legacy progress fixture was not posted", withTimeoutOrNull(10_000) {
                while (manager.activeNotifications.none { it.id == legacyId }) delay(25)
                true
            } == true)

            BackupTransferService.reconcileOrphans(context)
            val retired = withTimeoutOrNull(10_000) {
                while (notices(orphan.operation.id).isNotEmpty() || manager.activeNotifications.any { it.id == legacyId } ||
                    notices(waiting.operation.id).any { !it.actions.isNullOrEmpty() }) delay(25)
                true
            }
            assertEquals("Remaining orphan progress=${notices(orphan.operation.id).size}, " +
                "legacy progress=${manager.activeNotifications.any { it.id == legacyId }}, " +
                "waiting actions=${notices(waiting.operation.id).map { it.actions?.size }}", true, retired)
            assertTrue(awaitNotice(active.operation.id, PROGRESS).flags and Notification.FLAG_ONGOING_EVENT != 0)
            checkTerminal(awaitNotice(waiting.operation.id, WAITING), R.string.ar_transfer_network)
            checkTerminal(awaitNotice(terminal.operation.id, TERMINAL), R.string.ar_transfer_failed)
            assertTrue(manager.activeNotifications.any { it.id == hostId && it.notification.channelId == hostChannel })
        } finally {
            BackupTransferService.finish(context, active.operation, null, null)
            listOf(active, orphan, waiting, terminal).forEach { clear(it.notificationId) }
            manager.cancel(hostId)
            manager.cancel(legacyId)
            manager.deleteNotificationChannel(hostChannel)
        }
    }

    @Test fun cancelTokenCannotRetargetTheSameRetryIdentityAfterRestart() = runBlocking {
        val (old, _) = transfer()
        var cancelled = false
        val entry = TransferServiceEntry(old.operation, old.state) { cancelled = true; true }
        assertTrue(BackupTransferService.register(context, entry))
        try {
            BackupTransferService.cancel(old.operation.id, old.token)
            assertFalse(cancelled)
            BackupTransferService.cancel(entry.operation.id, entry.token)
            assertTrue(cancelled)
        } finally { BackupTransferService.finish(context, entry.operation, null, null) }
    }

    @Test fun recoveredWaitExpiresEvenWhenItsWorkStillExists() = runBlocking {
        val namespace = UUID.randomUUID().toString()
        val request = UUID.randomUUID()
        val generation = UUID.randomUUID().toString()
        val deadline = System.currentTimeMillis() + 4_000
        val entry = orphanedWait(namespace, request, generation, 1, deadline - 60_000, deadline)
        try {
            BackupTransferService.reconcileOrphans(context)
            val operations = BackupOperations(context, this, namespace)
            val workObserved = CompletableDeferred<Unit>()
            operations.reconcileRecoveredWaits({ _, _ -> true }) {
                workObserved.complete(Unit)
                awaitCancellation()
            }
            withTimeout(10_000) { workObserved.await() }
            withTimeout(10_000) { while (notices(entry.operation.id).isNotEmpty()) delay(25) }
        } finally {
            BackupTransferService.retireRecoveredWait(context, namespace)
            clear(entry.notificationId)
        }
    }

    @Test fun recoveredManualWaitRetriesTransientFailuresAtCappedIntervals() = runBlocking {
        recoveredObserverFixture { advance, namespace, operations, notice ->
            val errors = listOf(IllegalStateException(), SyncException(SyncError.STORAGE), SQLiteException(),
                IllegalStateException(), SyncException(SyncError.STORAGE), SQLiteException(), IllegalStateException(),
                SyncException(SyncError.STORAGE))
            val checks = mutableListOf<Long>()
            val observed = CompletableDeferred<Unit>()
            repeat(4) {
                operations.reconcileRecoveredWaits({ _, work ->
                    assertNull(work.windowEndsAt)
                    val attempt = checks.size
                    checks += advance.currentTime
                    if (attempt < errors.size) throw errors[attempt]
                    true
                }) { observed.await() }
            }
            advance.runCurrent()
            for (interval in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L)) {
                val count = checks.size
                advance.advanceTimeBy(interval - 1)
                assertEquals(count, checks.size)
                assertTrue(BackupTransferService.hasRecoveredWaits(namespace))
                assertTrue(isPresent(notice))
                advance.advanceTimeBy(1)
                advance.runCurrent()
                assertEquals(count + 1, checks.size)
            }
            assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 63_000L, 123_000L, 183_000L), checks)
            observed.complete(Unit)
            advance.runCurrent()
            awaitRemoved(notice)
        }
    }

    @Test fun liveWaitingObserverRetriesTransientFailuresUntilWorkEnds() = runBlocking {
        var attempts = 0
        val workFinished = CompletableDeferred<Unit>()
        liveObserverFixture(observe = {
            when (++attempts) {
                1 -> throw IllegalStateException()
                2 -> throw SyncException(SyncError.STORAGE)
                3 -> throw SQLiteException()
                else -> workFinished.await()
            }
        }) { clock, operations, item ->
            clock.runCurrent()
            assertEquals(1, attempts)
            clock.advanceTimeBy(6_999)
            assertEquals(3, attempts)
            assertEquals(BackupOperationStatus.WAITING_FOR_NETWORK, operations.state.value?.status)
            assertEquals(1, awaitNotice(item.id, WAITING).actions.size)
            clock.advanceTimeBy(1)
            clock.runCurrent()
            assertEquals(4, attempts)
            workFinished.complete(Unit)
            clock.runCurrent()
            assertEquals(BackupOperationStatus.INTERRUPTED, operations.state.value?.status)
            assertTrue(item.terminal.isCompleted)
            withTimeout(10_000) { while (notices(item.id).isNotEmpty()) delay(25) }
        }
    }

    @Test fun liveWaitingCancellationDuringBackoffDoesNotRetireTheNewOperation() = runBlocking {
        var attempts = 0
        liveObserverFixture(observe = {
            attempts++
            throw IllegalStateException()
        }) { clock, operations, item ->
            clock.runCurrent()
            assertTrue(operations.requestCancellation(item.id))
            val next = requireNotNull(operations.claim(BackupOperationType.SCHEDULED_BACKUP, item.generation, detached = false))
            try {
                clock.advanceTimeBy(120_000)
                assertEquals(1, attempts)
                assertEquals(next.id, operations.state.value?.id)
                assertTrue(operations.state.value?.active == true)
            } finally { operations.finish(next, null) }
        }
    }

    @Test fun liveWaitingDeadlineExpiresDuringBackoff() = runBlocking {
        var attempts = 0
        liveObserverFixture(deadline = System.currentTimeMillis() + 60_000, observe = {
            attempts++
            throw IllegalStateException()
        }) { clock, operations, item ->
            clock.advanceTimeBy(61_000)
            clock.runCurrent()
            assertEquals(6, attempts)
            assertEquals(BackupOperationStatus.INTERRUPTED, operations.state.value?.status)
            assertTrue(item.terminal.isCompleted)
        }
    }

    @Test fun unexpectedObserverFailureRetiresLiveAndRecoveredPresentation() = runBlocking {
        liveObserverFixture(observe = { throw IllegalArgumentException() }) { clock, operations, item ->
            clock.advanceTimeBy(120_000)
            assertEquals(BackupOperationStatus.INTERRUPTED, operations.state.value?.status)
            assertFalse(requireNotNull(operations.state.value).canCancel)
            assertTrue(item.terminal.isCompleted)
        }
        val manager = androidx.work.WorkManager.getInstance(context)
        val request = OneTimeWorkRequestBuilder<WaitingNoticeFixtureWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS).build()
        try {
            manager.enqueue(request).await()
            withTimeout(15_000) {
                manager.getWorkInfoByIdFlow(request.id).first { it?.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
            }
            recoveredObserverFixture(request = request.id) { clock, namespace, operations, notice ->
                var attempts = 0
                operations.reconcileRecoveredWaits({ _, _ -> true }) {
                    attempts++
                    throw IllegalArgumentException()
                }
                clock.advanceTimeBy(120_000)
                assertEquals(1, attempts)
                assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
                awaitRemoved(notice)
                assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoByIdFlow(request.id).first()?.state)
            }
        } finally { manager.cancelWorkById(request.id).await() }
    }

    @Test fun startupRetriesPartialCleanupAndReusesTheReplacementKey() = runBlocking {
        val namespace = UUID.randomUUID().toString()
        val wait = orphanedWait(namespace, UUID.randomUUID(), UUID.randomUUID().toString(), 1, null, null)
        val (progress, _) = transfer()
        val hostChannel = "fixture-startup-journey"
        val hostId = nextTransferNotificationId()
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        try {
            progress.postProgress(context)
            awaitNotice(progress.operation.id, PROGRESS)
            manager.createNotificationChannel(NotificationChannel(hostChannel, "Fixture Journey", NotificationManager.IMPORTANCE_LOW))
            manager.notify(hostId, Notification.Builder(context, hostChannel).setContentTitle("Fixture Journey")
                .setSmallIcon(R.drawable.ar_backup_notification).setOngoing(true).build())
            withTimeout(10_000) { while (manager.activeNotifications.none { it.id == hostId }) delay(25) }
            val original = manager.activeNotifications.single { it.id == wait.notificationId }
            val reconciler = NotificationReconciliation()
            val publishedTags = mutableListOf<String?>()
            val knownIds = setOf(wait.notificationId, progress.notificationId, hostId)
            var scans = 0
            val calls = List(4) {
                owner.async {
                    reconciler.reconcile {
                        scans++
                        BackupTransferService.reconcileOrphans(context, active = {
                            if (scans == 1) throw IllegalStateException()
                            manager.activeNotifications.filter { it.id in knownIds }.toTypedArray()
                        }, cancel = { tag, id ->
                            if (scans == 2 && id == progress.notificationId) throw IllegalStateException()
                            manager.cancel(tag, id)
                        }, post = { tag, id, notification ->
                            publishedTags += tag
                            if (scans == 2) throw IllegalStateException()
                            manager.notify(tag, id, notification)
                        })
                    }
                }
            }
            clock.runCurrent()
            assertEquals(1, scans)
            clock.advanceTimeBy(1_000)
            clock.runCurrent()
            assertEquals(2, scans)
            assertTrue(notices(progress.operation.id).isNotEmpty())
            awaitRemoved(original)
            assertTrue(notices(wait.operation.id).isEmpty())
            clock.advanceTimeBy(2_000)
            clock.runCurrent()
            calls.forEach { it.await() }
            assertEquals(3, scans)
            assertEquals(2, publishedTags.size)
            assertEquals(publishedTags.first(), publishedTags.last())
            val replacement = awaitPassiveNotice(wait.notificationId)
            checkTerminal(replacement.notification, R.string.ar_transfer_network)
            assertTrue(BackupTransferService.reconcileOrphans(context))
            assertEquals(1, notices(wait.operation.id).size)
            assertEquals(replacement.tag, awaitPassiveNotice(wait.notificationId).tag)
            assertTrue(manager.activeNotifications.any { it.id == hostId && it.notification.channelId == hostChannel })
        } finally {
            owner.cancel()
            clock.runCurrent()
            BackupTransferService.retireRecoveredWait(context, namespace)
            clear(wait.notificationId)
            clear(progress.notificationId)
            manager.cancel(hostId)
            manager.deleteNotificationChannel(hostChannel)
        }
    }

    @Test fun authorizationDeniedBeforeStartupRetiresUndiscoveredLegacyWaitsAndKeepsNewWork() = runBlocking {
        val namespace = UUID.randomUUID().toString()
        val otherNamespace = UUID.randomUUID().toString()
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val operations = BackupOperations(context, owner, namespace)
        var authorized = false
        var authorizationChecks = 0
        operations.options = BackupOperationOptions(isAuthorized = {
            authorizationChecks++
            authorized
        })
        val hostChannel = "fixture-authorization-journey"
        manager.createNotificationChannel(NotificationChannel(hostChannel, "Fixture Journey", NotificationManager.IMPORTANCE_LOW))
        val old = scopedLegacyWait(namespace)
        val other = scopedLegacyWait(otherNamespace)
        // Reuse the legacy ID on a separate channel/tag to verify exact notification ownership.
        val hostTag = "fixture-journey"
        var newItem: RunningBackup? = null
        try {
            manager.notify(hostTag, old.id, Notification.Builder(context, hostChannel).setContentTitle("Fixture Journey")
                .setSmallIcon(R.drawable.ar_backup_notification).setOngoing(true).build())
            withTimeout(10_000) {
                while (manager.activeNotifications.none { it.id == old.id && it.tag == hostTag }) delay(25)
            }
            val host = manager.activeNotifications.single { it.id == old.id && it.tag == hostTag }
            withStartupCompletion(false) {
                assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
                operations.retireUnauthorizedRecoveredWaits()
                val reposted = mutableListOf<Int>()
                assertTrue(BackupTransferService.reconcileOrphans(context,
                    active = { arrayOf(old, other, host) },
                    post = { tag, id, notification ->
                        reposted += id
                        manager.notify(tag, id, notification)
                    }))
                assertEquals(listOf(other.id), reposted)
                assertEquals(1, authorizationChecks)
                awaitRemoved(old)
                val surviving = awaitPassiveNotice(other.id)
                assertTrue(BackupTransferService.hasRecoveredWaits(otherNamespace))

                authorized = true
                operations.retireUnauthorizedRecoveredWaits()
                val item = requireNotNull(operations.claim(BackupOperationType.SCHEDULED_BACKUP, null,
                    detached = false, authorized = { authorized })).also { newItem = it }
                operations.observeScheduled(item) { false }
                clock.runCurrent()
                awaitNotice(item.id, PROGRESS)
                assertTrue(BackupTransferService.reconcileOrphans(context, active = {
                    manager.activeNotifications.filter { it.id in setOf(old.id, other.id, item.notificationId) }.toTypedArray()
                }))
                assertTrue(notices(item.id).any { it.extras.getString(TRANSFER_KIND) == PROGRESS })
                operations.finish(item, SyncResult.Success(Unit))
                checkTerminal(awaitNotice(item.id, TERMINAL), R.string.ar_transfer_completed)
                assertTrue(isPresent(surviving))
                assertTrue(manager.activeNotifications.any { it.id == old.id && it.tag == hostTag && it.notification.channelId == hostChannel })
            }
        } finally {
            newItem?.let {
                operations.finish(it, null)
                clear(it.notificationId)
            }
            owner.cancel()
            clock.runCurrent()
            BackupTransferService.retireRecoveredWait(context, namespace) { true }
            BackupTransferService.retireRecoveredWait(context, otherNamespace) { true }
            clear(old.id)
            clear(other.id)
            manager.deleteNotificationChannel(hostChannel)
        }
    }

    @Test fun authorizationDeniedBetweenStartupPassesDiscardsPendingReplacement() = runBlocking {
        val namespace = UUID.randomUUID().toString()
        val old = scopedLegacyWait(namespace)
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val operations = BackupOperations(context, owner, namespace)
        val reconciler = NotificationReconciliation()
        var scans = 0
        var postAttempts = 0
        try {
            withStartupCompletion(false) {
                val startup = owner.async {
                    reconciler.reconcile {
                        scans++
                        BackupTransferService.reconcileOrphans(context,
                            active = { manager.activeNotifications.filter { it.id == old.id }.toTypedArray() },
                            post = { tag, id, notification ->
                                postAttempts++
                                if (scans == 1) throw IllegalStateException("Fixture notification service unavailable")
                                manager.notify(tag, id, notification)
                            })
                    }
                }
                clock.runCurrent()
                assertFalse(startup.isCompleted)
                assertEquals(1, postAttempts)
                assertTrue(BackupTransferService.hasRecoveredWaits(namespace))
                awaitRemoved(old)
                operations.options = BackupOperationOptions(isAuthorized = { false })
                operations.retireUnauthorizedRecoveredWaits()
                clock.advanceTimeBy(1_000)
                clock.runCurrent()
                startup.await()
                assertEquals(2, scans)
                assertEquals(1, postAttempts)
                assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
                assertFalse(manager.activeNotifications.any { it.id == old.id })
            }
        } finally {
            owner.cancel()
            clock.runCurrent()
            BackupTransferService.retireRecoveredWait(context, namespace) { true }
            clear(old.id)
        }
    }

    @Test fun authorizationDeniedAfterStartupRetiresPassiveLegacyWait() = runBlocking {
        val namespace = UUID.randomUUID().toString()
        val old = scopedLegacyWait(namespace)
        try {
            assertTrue(BackupTransferService.reconcileOrphans(context,
                active = { manager.activeNotifications.filter { it.id == old.id }.toTypedArray() }))
            val passive = awaitPassiveNotice(old.id)
            withStartupCompletion(true) {
                val operations = BackupOperations(context, this, namespace)
                operations.options = BackupOperationOptions(isAuthorized = { false })
                operations.retireUnauthorizedRecoveredWaits()
                awaitRemoved(passive)
                assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
            }
        } finally {
            BackupTransferService.retireRecoveredWait(context, namespace) { true }
            clear(old.id)
        }
    }

    private suspend fun scopedLegacyWait(namespace: String): StatusBarNotification {
        val (entry, state) = transfer(namespace = namespace)
        state.value = requireNotNull(state.value).copy(status = BackupOperationStatus.WAITING_FOR_NETWORK)
        entry.postWaiting(context, null)
        awaitNotice(entry.operation.id, WAITING)
        return manager.activeNotifications.single { it.id == entry.notificationId }
    }

    private suspend fun withStartupCompletion(complete: Boolean, verify: suspend () -> Unit) {
        // Tests share the process-wide service. Set the startup phase independently of execution order.
        val field = BackupTransferService::class.java.getDeclaredField("reconciled").apply { isAccessible = true }
        val previous = synchronized(BackupTransferService) {
            field.getBoolean(null).also { field.setBoolean(null, complete) }
        }
        try { verify() } finally { synchronized(BackupTransferService) { field.setBoolean(null, previous) } }
    }

    private suspend fun liveObserverFixture(deadline: Long? = null, observe: suspend () -> Unit,
        verify: suspend (TestCoroutineScheduler, BackupOperations, RunningBackup) -> Unit) {
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val operations = BackupOperations(context, owner)
        val requestId = UUID.randomUUID().toString()
        val item = requireNotNull(operations.claim(BackupOperationType.SCHEDULED_BACKUP, null, detached = false,
            retryId = requestId, scheduledRetry = ScheduledRetry(requestId, deadline, observe)))
        try {
            operations.observeScheduled(item) { operations.requestCancellation(item.id, it) }
            operations.finish(item, SyncResult.Failure(SyncError.NETWORK), scheduledRetry = true)
            awaitNotice(item.id, WAITING)
            verify(clock, operations, item)
        } finally {
            operations.retireWaiting()
            owner.cancel()
            clock.runCurrent()
            clear(item.notificationId)
        }
    }

    @Test fun recoveredWindowExpiresDuringObserverBackoff() = runBlocking {
        recoveredObserverFixture(deadline = System.currentTimeMillis() + 60_000) { advance, namespace, operations, notice ->
            var checks = 0
            operations.reconcileRecoveredWaits({ _, _ ->
                ++checks
                throw IllegalStateException()
            }) { error("Unverified work must not be observed") }
            advance.runCurrent()
            advance.advanceTimeBy(61_000)
            advance.runCurrent()
            assertEquals(6, checks)
            assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
            awaitRemoved(notice)
        }
    }

    @Test fun explicitRetirementCancelsObserverBackoff() = runBlocking {
        recoveredObserverFixture { advance, namespace, operations, notice ->
            var checks = 0
            operations.reconcileRecoveredWaits({ _, _ ->
                ++checks
                throw SyncException(SyncError.STORAGE)
            }) {
                error("Unverified work must not be observed")
            }
            advance.runCurrent()
            operations.retireWaiting()
            advance.advanceTimeBy(61_000)
            assertEquals(1, checks)
            assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
            awaitRemoved(notice)
        }
    }

    @Test fun cancelledObserverCanRestartAfterRepeatedReconciliation() = runBlocking {
        recoveredObserverFixture { advance, namespace, operations, notice ->
            var checks = 0
            operations.reconcileRecoveredWaits({ _, _ -> ++checks; true }) { throw CancellationException() }
            advance.runCurrent()
            assertEquals(1, checks)
            assertTrue(isPresent(notice))
            // A passive notice survives another reconciliation under its exact key.
            BackupTransferService.reconcileOrphans(context)
            assertEquals(notice.tag, awaitPassiveNotice(notice.id).tag)
            operations.reconcileRecoveredWaits({ _, _ -> ++checks; true }) { }
            advance.runCurrent()
            assertEquals(2, checks)
            assertFalse(BackupTransferService.hasRecoveredWaits(namespace))
            awaitRemoved(notice)
        }
    }

    @Test fun dismissalCancelsObservationAndLateCompletionLeavesNewNoticeIntact() = runBlocking {
        val generation = UUID.randomUUID().toString()
        recoveredObserverFixture(generation = generation) { advance, namespace, operations, notice ->
            val oldResult = CompletableDeferred<Unit>()
            var observed = false
            operations.reconcileRecoveredWaits({ _, _ -> true }) {
                observed = true
                withContext(NonCancellable) { oldResult.await() }
            }
            advance.runCurrent()
            try {
                assertTrue(observed)
                // Android removes the entry before dispatching its delete intent.
                manager.cancel(notice.tag, notice.id)
                requireNotNull(notice.notification.deleteIntent).send()
                withTimeout(10_000) { while (BackupTransferService.hasRecoveredWaits(namespace)) delay(25) }
                advance.runCurrent()
                awaitRemoved(notice)

                val work = requireNotNull(notice.notification.extras.waitingWork())
                val next = orphanedWait(namespace, work.requestId, generation, work.completedAttempts + 1, null, null)
                try {
                    BackupTransferService.reconcileOrphans(context)
                    val replacement = awaitPassiveNotice(next.notificationId)
                    operations.reconcileRecoveredWaits({ _, _ -> true }) { awaitCancellation() }
                    advance.runCurrent()
                    oldResult.complete(Unit)
                    advance.runCurrent()
                    assertTrue(isPresent(replacement))
                    assertFalse(isPresent(notice))
                } finally { clear(next.notificationId) }
            } finally { oldResult.complete(Unit) }
        }
    }

    @Test fun workCancellationRemovalAndCompletionAreObservedAfterBackoff() = runBlocking {
        val workManager = WorkManager.getInstance(context)
        val statuses = listOf(WorkInfo.State.CANCELLED, null, WorkInfo.State.SUCCEEDED)
        for (expected in statuses) {
            val request = OneTimeWorkRequestBuilder<WaitingNoticeFixtureWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.HOURS).build()
            val completion = CompletableDeferred<Unit>()
            if (expected == WorkInfo.State.SUCCEEDED) WaitingNoticeFixtureWorker.completions[request.id] = completion
            try {
                workManager.enqueue(request).await()
                val initial = if (expected == WorkInfo.State.SUCCEEDED) WorkInfo.State.RUNNING else WorkInfo.State.ENQUEUED
                withTimeout(15_000) {
                    workManager.getWorkInfoByIdFlow(request.id).first { it?.state == initial && it.runAttemptCount == 1 }
                }
                recoveredObserverFixture(request = request.id) { advance, namespace, operations, notice ->
                    var checks = 0
                    val scheduler = SyncWork(context, namespace)
                    operations.reconcileRecoveredWaits({ _, _ ->
                        if (++checks == 1) throw IllegalStateException()
                        true
                    }, scheduler::awaitWaitEnd)
                    advance.runCurrent()
                    if (expected == WorkInfo.State.SUCCEEDED) completion.complete(Unit) else workManager.cancelWorkById(request.id).await()
                    if (expected == null) workManager.pruneWork().await()
                    withTimeout(15_000) { workManager.getWorkInfoByIdFlow(request.id).first { it?.state == expected } }
                    assertEquals(1, checks)
                    assertTrue(isPresent(notice))
                    advance.advanceTimeBy(1_000)
                    withTimeout(10_000) {
                        while (isPresent(notice)) {
                            advance.runCurrent()
                            delay(25)
                        }
                    }
                    assertEquals(2, checks)
                }
            } finally {
                completion.complete(Unit)
                WaitingNoticeFixtureWorker.completions.remove(request.id)
                workManager.cancelWorkById(request.id).await()
            }
        }
    }

    private suspend fun recoveredObserverFixture(deadline: Long? = null, request: UUID = UUID.randomUUID(),
        generation: String = UUID.randomUUID().toString(),
        verify: suspend (TestCoroutineScheduler, String, BackupOperations, StatusBarNotification) -> Unit) {
        val namespace = UUID.randomUUID().toString()
        val clock = TestCoroutineScheduler()
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val entry = orphanedWait(namespace, request, generation, 1,
            deadline?.minus(120_000), deadline)
        try {
            BackupTransferService.reconcileOrphans(context)
            val notice = awaitPassiveNotice(entry.notificationId)
            checkTerminal(notice.notification, R.string.ar_transfer_network)
            verify(clock, namespace, BackupOperations(context, owner, namespace), notice)
        } finally {
            BackupTransferService.retireRecoveredWait(context, namespace)
            clear(entry.notificationId)
            owner.cancel()
            clock.runCurrent()
        }
    }

    private fun isPresent(notice: StatusBarNotification) =
        manager.activeNotifications.any { it.tag == notice.tag && it.id == notice.id }

    private suspend fun awaitRemoved(notice: StatusBarNotification) = withTimeout(10_000) {
        while (isPresent(notice)) delay(25)
    }

    private suspend fun awaitPassiveNotice(id: Int): StatusBarNotification = withTimeout(10_000) {
        var notice = manager.activeNotifications.firstOrNull { it.id == id && it.notification.actions.isNullOrEmpty() }
        while (notice == null) {
            delay(25)
            notice = manager.activeNotifications.firstOrNull { it.id == id && it.notification.actions.isNullOrEmpty() }
        }
        notice
    }

    @Test fun staleRetirementKeepsNewAttemptsOtherNamespacesAndUnscopedLegacyWaits() = runBlocking {
        val scope = UUID.randomUUID().toString()
        val otherScope = UUID.randomUUID().toString()
        val request = UUID.randomUUID()
        val generation = UUID.randomUUID().toString()
        val oldWindow = System.currentTimeMillis() - 20_000
        val nextWindow = oldWindow + 10_000
        val end = nextWindow + 60_000
        val old = orphanedWait(scope, request, generation, 1, oldWindow, end)
        val current = orphanedWait(scope, request, generation, 2, nextWindow, end)
        val other = orphanedWait(otherScope, request, generation, 1, oldWindow, end)
        val (legacy, legacyState) = transfer()
        fun hasNotice(entry: TransferServiceEntry) = manager.activeNotifications.any { it.id == entry.notificationId }
        try {
            legacyState.value = legacyState.value!!.copy(status = BackupOperationStatus.WAITING_FOR_NETWORK)
            legacy.postWaiting(context, null)
            awaitNotice(legacy.operation.id, WAITING)
            BackupTransferService.reconcileOrphans(context)
            // Android applies cancel and repost asynchronously during startup reconciliation.
            awaitPassiveNotice(old.notificationId)
            awaitPassiveNotice(current.notificationId)
            awaitPassiveNotice(other.notificationId)
            val operations = BackupOperations(context, this, scope)
            // Neither an outdated attempt nor the same request from another account can retire current.
            operations.retireWaiting(request.toString(), generation, 1, nextWindow)
            operations.retireWaiting(request.toString(), UUID.randomUUID().toString(), 2, nextWindow)
            operations.retireWaiting(request.toString(), generation, 1, oldWindow)
            withTimeout(10_000) { while (hasNotice(old)) delay(25) }
            assertTrue(hasNotice(current))
            assertTrue(hasNotice(other))
            operations.retireObsoleteScheduleWindow(nextWindow + 1, nextWindow + 1)
            withTimeout(10_000) { while (hasNotice(current)) delay(25) }
            assertTrue(hasNotice(other))
            val passive = withTimeout(10_000) {
                var notice = notices(legacy.operation.id).firstOrNull { it.actions.isNullOrEmpty() }
                while (notice == null) {
                    delay(25)
                    notice = notices(legacy.operation.id).firstOrNull { it.actions.isNullOrEmpty() }
                }
                notice
            }
            checkTerminal(passive, R.string.ar_transfer_network)
        } finally {
            BackupTransferService.retireRecoveredWait(context, scope)
            BackupTransferService.retireRecoveredWait(context, otherScope)
            listOf(old, current, other, legacy).forEach { clear(it.notificationId) }
        }
    }

    private suspend fun orphanedWait(namespace: String, request: UUID, generation: String, attempts: Int,
        window: Long?, deadline: Long?): TransferServiceEntry {
        val id = scheduledBackupOperationId(request.toString(), generation, window)
        val work = WaitingWork(request, attempts, window, deadline, waitingScheduleRevision(id, window ?: 0))
        val item = RunningBackup(id, generation, BackupOperationOptions(), false, { true }, nextTransferNotificationId(),
            null, CompletableDeferred(), ScheduledRetry(request.toString(), deadline, null, work))
        val state = MutableStateFlow<BackupOperationState?>(BackupOperationState(id, BackupOperationType.SCHEDULED_BACKUP,
            BackupOperationStatus.WAITING_FOR_NETWORK, SyncStage.LISTING, null, canCancel = true, background = false, minimized = false))
        return TransferServiceEntry(item, state, namespace) { false }.also {
            it.postWaiting(context, work)
            withTimeout(10_000) { while (manager.activeNotifications.none { notice -> notice.id == item.notificationId }) delay(25) }
        }
    }

    @Test fun uploadStillNeededIsNotAnnouncedAsSuccess() = runBlocking {
        val (entry, state) = transfer()
        try {
            entry.finish(context, state.value!!.copy(status = BackupOperationStatus.COMPLETED, canCancel = false),
                BackupOutcome(ChangeCheck(SyncDecision.UPLOAD, null)))
            checkTerminal(awaitNotice(entry.operation.id, TERMINAL), R.string.ar_transfer_backup_needed)
        } finally { clear(entry.notificationId) }
    }

    @Test fun revokingNotificationVisibilityDuringTransferDoesNotLeaveProgressOrPostSuccess() = runBlocking {
        val (entry, state) = transfer()
        fun setPostingMode(mode: String) {
            val command = "cmd appops set ${context.packageName} POST_NOTIFICATION $mode"
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
                .bufferedReader().use { it.readText() }
        }
        try {
            entry.postProgress(context)
            awaitNotice(entry.operation.id, PROGRESS)
            setPostingMode("ignore")
            assumeTrue("The emulator could not change notification visibility without killing the test process",
                withTimeoutOrNull(3_000) {
                    while (manager.areNotificationsEnabled()) delay(25)
                    true
                } == true)
            entry.finish(context, state.value!!.copy(status = BackupOperationStatus.COMPLETED, canCancel = false), null)
            entry.postProgress(context)
            withTimeout(10_000) { while (notices(entry.operation.id).isNotEmpty()) delay(25) }
        } finally {
            setPostingMode("default")
            clear(entry.notificationId)
        }
    }

    private fun transfer(options: BackupOperationOptions = BackupOperationOptions(), namespace: String? = null):
        Pair<TransferServiceEntry, MutableStateFlow<BackupOperationState?>> {
        val id = UUID.randomUUID().toString()
        val item = RunningBackup(id, null, options, false, { true }, nextTransferNotificationId(), null, CompletableDeferred())
        val state = MutableStateFlow<BackupOperationState?>(BackupOperationState(id, BackupOperationType.SCHEDULED_BACKUP,
            BackupOperationStatus.RUNNING, SyncStage.LISTING, null, canCancel = true, background = false, minimized = false))
        return TransferServiceEntry(item, state, namespace) { false } to state
    }

    private fun notices(operationId: String) = manager.activeNotifications.filter {
        it.notification.extras.getString(BackupTransferService.ID) == operationId
    }.map { it.notification }

    private suspend fun awaitNotice(operationId: String, kind: String): Notification = withTimeout(10_000) {
        var notice = notices(operationId).firstOrNull { it.extras.getString(TRANSFER_KIND) == kind }
        while (notice == null) {
            delay(25)
            notice = notices(operationId).firstOrNull { it.extras.getString(TRANSFER_KIND) == kind }
        }
        notice
    }

    private fun clear(id: Int) {
        manager.activeNotifications.filter { it.id == id }.forEach { manager.cancel(it.tag, id) }
    }
}
