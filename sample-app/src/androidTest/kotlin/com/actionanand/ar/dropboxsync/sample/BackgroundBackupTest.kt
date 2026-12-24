package com.actionanand.ar.dropboxsync.sample

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.R as NativeR
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel
import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class BackgroundBackupTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test fun minimizationAndActivityLossKeepTheSameTransfer() = runBlocking {
        val fixture = Fixture(context)
        val sync = fixture.sync
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            fixture.connect(scenario)
            sync.configureOperations(BackupOperationOptions(foregroundWaitMillis = null))
            fun showPanel() = scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme { DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                        label = { context.getString(it) }) }
                }
            }
            showPanel()
            compose.waitUntil(15_000) { sync.state.value.change != null && !sync.state.value.busy }
            compose.onNodeWithText("Sync now", ignoreCase = true).performScrollTo().performClick()
            withTimeout(15_000) { fixture.uploading.await() }
            val started = requireNotNull(sync.operationState.value)
            assertTrue(started.background)
            assertEquals(SyncStage.UPLOADING, started.stage)
            val backgroundLabel = context.getString(NativeR.string.ar_transfer_background)
            compose.waitUntil(10_000) { compose.onAllNodesWithText(backgroundLabel).fetchSemanticsNodes().isNotEmpty() }
            screenshot("background-progress")
            compose.onNodeWithText(backgroundLabel).performClick()
            screenshot("background-minimized")
            scenario.recreate()
            showPanel()
            compose.onNodeWithText(backgroundLabel).assertDoesNotExist()
            scenario.moveToState(Lifecycle.State.CREATED)
            fixture.release.complete(Unit)
            withTimeout(15_000) {
                sync.operationState.first { it?.status == BackupOperationStatus.COMPLETED }
            }
            assertEquals(started.id, sync.operationState.value?.id)
            assertEquals(1, fixture.uploads.get())
            assertEquals(1, fixture.files.list().size)
        }
        assertTrue(sync.disconnect() is SyncResult.Success)
    }

    @Test fun rejectsConcurrentRequestsAndOldCancellationIds() = runBlocking {
        val fixture = Fixture(context)
        val sync = fixture.sync
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            fixture.connect(scenario)
            lateinit var handle: BackupOperationHandle<BackupOutcome>
            scenario.onActivity {
                handle = (sync.startSync() as SyncResult.Success).value
                assertEquals(SyncResult.Failure(SyncError.BUSY), sync.startSync(true))
            }
            withTimeout(15_000) { fixture.uploading.await() }
            assertFalse(sync.cancelOperation(UUID.randomUUID().toString()))
            assertEquals(SyncResult.Failure(SyncError.BUSY), sync.setBackupRetention(3, confirmCleanup = true))
            assertTrue(sync.cancelOperation(handle.id))
            withTimeout(15_000) {
                sync.operationState.first { it?.status == BackupOperationStatus.RECOVERY_REQUIRED }
            }
            assertFalse(sync.state.value.busy)
            assertEquals(BackupFrequency.MANUAL, sync.state.value.schedule.frequency)
            assertTrue(fixture.files.list().isEmpty())
            assertFalse(sync.cancelOperation(handle.id))
        }
        assertTrue(sync.disconnect() is SyncResult.Success)
    }

    @Test fun automaticMinimizationAndCancellationReconcileACommittedUpload() = runBlocking {
        val fixture = Fixture(context, commitFirst = true)
        val sync = fixture.sync
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            fixture.connect(scenario)
            sync.configureOperations(BackupOperationOptions(foregroundWaitMillis = 500))
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme { DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                        label = { context.getString(it) }) }
                }
            }
            compose.waitUntil(15_000) { sync.state.value.change != null && !sync.state.value.busy }
            compose.onNodeWithText("Sync now", ignoreCase = true).performScrollTo().performClick()
            withTimeout(15_000) { fixture.uploading.await() }
            val started = requireNotNull(sync.operationState.value)
            val view = context.getString(NativeR.string.ar_transfer_view)
            compose.waitUntil(10_000) { compose.onAllNodesWithText(view).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(sync.operationState.value?.minimized == true)
            assertTrue(sync.cancelOperation(started.id))
            withTimeout(15_000) {
                sync.operationState.first { it?.status == BackupOperationStatus.RECOVERY_REQUIRED }
            }
            assertEquals(1, fixture.files.list().size)
            lateinit var resumed: BackupOperationHandle<BackupOutcome>
            scenario.onActivity { resumed = (sync.startSync() as SyncResult.Success).value }
            assertNotEquals(started.id, resumed.id)
            assertFalse(sync.cancelOperation(started.id))
            assertTrue(withTimeout(15_000) { resumed.await() } is SyncResult.Success)
            assertEquals(1, fixture.uploads.get())
            assertEquals(1, fixture.files.list().size)
        }
        assertTrue(sync.disconnect() is SyncResult.Success)
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        try {
            val directory = context.getExternalFilesDir("screenshots") ?: return
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
    }

    private class Fixture(context: Context, commitFirst: Boolean = false) {
        private val namespace = "operation-${UUID.randomUUID()}"
        private val notes = NotesAdapter(context, namespace)
        val files = SampleRemote(context, namespace)
        val uploading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val uploads = AtomicInteger()
        private val remote = object : BackupRemote by files {
            override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile {
                uploads.incrementAndGet()
                val committed = if (commitFirst) files.uploadNew(path, bytes) else null
                uploading.complete(Unit)
                release.await()
                return committed ?: files.uploadNew(path, bytes)
            }
        }
        val sync = DropboxSync.initialize(context, DropboxSyncConfig("Background fixture",
            storageNamespace = namespace, managedDirectory = "/sample-notes",
            initialSchedule = BackupSchedule(frequency = BackupFrequency.MANUAL)), notes, demonstrationRemote = remote)

        suspend fun connect(scenario: ActivityScenario<NotesActivity>) {
            notes.add("Fixture")
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
        }
    }
}
