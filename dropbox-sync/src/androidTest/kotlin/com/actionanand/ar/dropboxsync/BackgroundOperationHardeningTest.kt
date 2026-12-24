package com.actionanand.ar.dropboxsync

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BackgroundOperationHardeningTest {
    @Test fun scheduledNotificationCancelsTheColdWorkersExactActiveAndWaitingAttempt() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val grant = Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        if (grant) instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        val namespace = "worker-notice-${UUID.randomUUID()}"
        val identity = sha256(listOf("auth-v2", "${context.packageName}/$namespace/demo", "").joinToString("\u0000"))
        val generation = UUID.randomUUID().toString()
        DeviceStore(context, identity).saveBinding(Binding(null, "fixture", "Fixture", generation))
        val remote = InterruptedRemote()
        val sync = DropboxSync.initializeInstance(context, DropboxSyncConfig("Worker notice", storageNamespace = namespace),
            Adapter, demonstrationRemote = remote, startConnectionRefresh = false)
        suspend fun waitForStatus(status: BackupOperationStatus) = withTimeout(10_000L) {
            while (sync.operationState.value?.status != status) delay(25)
        }

        try {
            val request = UUID.randomUUID().toString()
            assertNull(sync.connectionGeneration.value)
            assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.performWork(generation, false, request, true))
            waitForStatus(BackupOperationStatus.WAITING_FOR_NETWORK)
            val waitingId = requireNotNull(sync.operationState.value?.id)
            val waitingAction = workerCancellationNotification(context, waitingId)
            assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.performWork(generation, false, request, true))
            assertEquals(waitingId, sync.operationState.value?.id)
            assertEquals(waitingAction.first, workerCancellationNotification(context, waitingId).first)
            waitingAction.second.send()
            waitForStatus(BackupOperationStatus.CANCELLED)
            val calls = remote.calls
            assertTrue(sync.performWork(generation, false, request, true) is SyncResult.Success)
            assertEquals(calls, remote.calls)

            val release = CompletableDeferred<Unit>()
            remote.release = release
            val next = async { sync.performWork(generation, false, UUID.randomUUID().toString(), true) }
            try {
                waitForStatus(BackupOperationStatus.RUNNING)
                val activeId = requireNotNull(sync.operationState.value?.id)
                val activeAction = workerCancellationNotification(context, activeId)
                waitingAction.second.send()
                assertFalse(sync.cancelOperation(waitingId))
                assertTrue(sync.operationState.value?.canCancel == true)
                activeAction.second.send()
                withTimeout(10_000L) { while (sync.operationState.value?.canCancel == true) delay(25) }
            } finally {
                release.complete(Unit)
            }
            next.await()
            waitForStatus(BackupOperationStatus.CANCELLED)
            assertNull(sync.connectionGeneration.value)
        } finally {
            sync.disconnect()
        }
    }

    @Test fun restoreReportsSurviveAnotherClaimAndCommitGuardsRejectLateCancellation() = runBlocking {
        val operations = BackupOperations(InstrumentationRegistry.getInstrumentation().targetContext, CoroutineScope(coroutineContext))
        val restore = requireNotNull(operations.claim(BackupOperationType.RESTORE, "generation", detached = true))
        operations.phase(restore, SyncStage.RESTORING)
        assertFalse(operations.requestCancellation(restore.id))
        val result = RestoreReport(true, "Synthetic restore")
        operations.finish(restore, SyncResult.Success(result))
        val other = requireNotNull(operations.claim(BackupOperationType.SYNC, "generation", detached = true))
        assertFalse(operations.requestCancellation(restore.id))
        assertNull(operations.consumeRestoreNotice(restore.id, "other account"))
        assertEquals(result, operations.consumeRestoreNotice(restore.id, "generation"))
        assertNull(operations.consumeRestoreNotice(restore.id, "generation"))
        operations.finish(other, SyncResult.Success(Unit))

        val oldAccount = requireNotNull(operations.claim(BackupOperationType.RESTORE, "old", detached = true))
        operations.finish(oldAccount, SyncResult.Success(result))
        operations.clearRestoreNotices()
        assertTrue(operations.unconsumedRestoreIds.value.isEmpty())
        assertNull(operations.consumeRestoreNotice(oldAccount.id, "old"))
    }

    private object Adapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "synthetic"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = error("Unexpected preview")
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) = error("Unexpected restore")
    }

    private class InterruptedRemote : BackupRemote {
        var calls = 0
        var release: CompletableDeferred<Unit>? = null
        override suspend fun list(): List<BackupFile> {
            calls++
            release?.await()
            throw SyncException(SyncError.NETWORK)
        }
        override suspend fun download(file: BackupFile, limit: Long): ByteArray = error("Unexpected download")
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = error("Unexpected upload")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected deletion")
    }
}
