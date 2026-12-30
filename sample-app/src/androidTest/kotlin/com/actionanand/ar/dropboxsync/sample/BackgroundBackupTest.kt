package com.actionanand.ar.dropboxsync.sample

import android.content.Context
import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue

class BackgroundBackupTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test fun notificationOptInRespectsDenialAndExistingHostPermission() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 33)
        val permission = Manifest.permission.POST_NOTIFICATIONS
        assumeTrue(context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
        val fixture = Fixture(context)
        val sync = fixture.sync
        val enableLabel = context.getString(com.actionanand.ar.dropboxsync.compose.R.string.ar_dropbox_notification_enable)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        try {
            assertFalse(sync.operationOptions.manageNotificationPermission)
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                fixture.connect(scenario)
                fun showPanel() = scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme { DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState())) }
                } }
                showPanel()
                compose.onNodeWithText(enableLabel).assertDoesNotExist()
                sync.configureOperations(BackupOperationOptions(manageNotificationPermission = true,
                    notificationPermissionTitle = "Fixture notification title",
                    notificationPermissionDescription = "Fixture notification explanation"))
                scenario.recreate()
                showPanel()
                compose.onNodeWithText(enableLabel).performScrollTo().performClick()
                compose.onNodeWithText("Fixture notification title").assertExists()
                compose.onNodeWithText("Fixture notification explanation").assertExists()
                compose.onAllNodesWithText(enableLabel)[1].performClick()
                withTimeout(20_000) {
                    var denied = false
                    while (!denied) {
                        val root = instrumentation.uiAutomation.rootInActiveWindow
                        val controller = root?.packageName?.toString()
                        if (controller?.endsWith("permissioncontroller") == true) {
                            val candidates = root.findAccessibilityNodeInfosByViewId("$controller:id/permission_deny_button") +
                                root.findAccessibilityNodeInfosByViewId("com.android.permissioncontroller:id/permission_deny_button") +
                                root.findAccessibilityNodeInfosByText("Don’t allow") +
                                root.findAccessibilityNodeInfosByText("Don't allow")
                            denied = candidates.any { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        }
                        if (!denied) delay(100)
                    }
                }
                assertEquals(PackageManager.PERMISSION_DENIED, context.checkSelfPermission(permission))
                scenario.recreate()
                showPanel()
                compose.onNodeWithText("Fixture notification title").assertDoesNotExist()
                instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
                scenario.recreate()
                showPanel()
                compose.onNodeWithText(enableLabel).assertDoesNotExist()
                compose.onNodeWithText("Fixture notification title").assertDoesNotExist()
            }
        } finally {
            sync.disconnect()
        }
    }

    @Test fun firstPasswordSetupKeepsItsEncryptedUploadAfterActivityCloses() = runBlocking {
        val fixture = Fixture(context, passwordProtection = true)
        val sync = fixture.sync
        val password = "SyntheticPass9!".toCharArray()
        try {
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                fixture.connect(scenario)
                lateinit var setup: BackupOperationHandle<Unit>
                scenario.onActivity {
                    setup = (sync.startPasswordSetup(password, password) as SyncResult.Success).value
                }
                withTimeout(45_000) { fixture.uploading.await() }
                assertEquals(BackupOperationType.PASSWORD_SETUP, sync.operationState.value?.type)
                assertEquals(setup.id, sync.operationState.value?.id)
                scenario.moveToState(Lifecycle.State.CREATED)
                fixture.release.complete(Unit)
                assertTrue(withTimeout(45_000) { setup.await() } is SyncResult.Success)
                val backup = fixture.files.list().single()
                assertTrue(com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope.recognizes(
                    fixture.files.download(backup, 4096)))
                assertNull(sync.state.value.restore)
            }
        } finally {
            password.fill('\u0000')
            sync.disconnect()
        }
    }

    @Test fun foregroundNotificationsCompleteOrStopWithoutLeavingProgress() = runBlocking {
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, permission)
        val notifications = context.getSystemService(NotificationManager::class.java)
        for (stop in listOf(false, true)) {
            val fixture = Fixture(context)
            val sync = fixture.sync
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                fixture.connect(scenario)
                lateinit var handle: BackupOperationHandle<BackupOutcome>
                scenario.onActivity { handle = (sync.startSync() as SyncResult.Success).value }
                fun notices() = notifications.activeNotifications.filter {
                    it.notification.extras.getString("ar.operation") == handle.id
                }
                try {
                    withTimeout(20_000) { fixture.uploading.await() }
                    withTimeout(15_000) {
                        while (notices().none { it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 &&
                            it.notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX) == 100 }) delay(50)
                    }
                    if (stop) assertTrue(context.stopService(Intent(context, BackupTransferService::class.java)))
                    else fixture.release.complete(Unit)
                    val terminal = withTimeout(20_000) {
                        while (true) {
                            val current = notices()
                            val final = current.singleOrNull()?.notification
                            if (final?.extras?.getString("ar.operation.kind") == "terminal") return@withTimeout final
                            delay(50)
                        }
                        error("No terminal notification")
                    }
                    assertEquals(0, terminal.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE))
                    assertEquals(0, terminal.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
                    assertTrue(terminal.actions.isNullOrEmpty())
                    val message = if (stop) NativeR.string.ar_transfer_recovery else NativeR.string.ar_transfer_backup_completed
                    assertEquals(context.getString(message), terminal.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                    if (!stop) assertTrue(handle.await() is SyncResult.Success)
                } finally {
                    fixture.release.complete(Unit)
                    sync.disconnect()
                    notices().forEach { notifications.cancel(it.tag, it.id) }
                }
            }
        }
    }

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

    private class Fixture(context: Context, commitFirst: Boolean = false, passwordProtection: Boolean = false) {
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
            passwordProtectionEnabled = passwordProtection,
            initialSchedule = BackupSchedule(frequency = BackupFrequency.MANUAL)), notes, demonstrationRemote = remote)

        suspend fun connect(scenario: ActivityScenario<NotesActivity>) {
            notes.add("Fixture")
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
        }
    }
}
