package com.actionanand.ar.dropboxsync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import com.actionanand.ar.dropboxsync.compose.R as ComposeR
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.testhost.ScheduledBackupTestActivity
import com.dropbox.core.http.HttpRequestor
import java.io.ByteArrayInputStream
import java.net.SocketTimeoutException
import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ScheduledBackupPanelTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun periodicRetryFinishesWithThePanelStoppedAndControlsRecoverOnResume() = runBlocking {
        verifyRecovery(stopPanel = true)
    }

    @Test fun scheduledCompletionReenablesTheVisiblePanelWithoutRecreatingIt() = runBlocking {
        verifyRecovery(stopPanel = false)
    }

    @Test fun scheduledUploadShowsFinishingUntilDropboxRespondsAndVerifies() = runBlocking {
        val fixture = Fixture()
        val bodyReceived = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        try {
            fixture.remote.onUpload = {
                bodyReceived.complete(Unit)
                runBlocking { withTimeout(30_000) { finishUpload.await() } }
                null
            }
            fixture.remote.onDownload = null
            fixture.prepareSchedule()
            val worker = async { fixture.runScheduledBackup() }
            assertTrue("Expected the scheduled worker to reach the upload response",
                withTimeoutOrNull(60_000) { bodyReceived.await(); true } == true)
            val operation = requireNotNull(fixture.sync.operationState.value)
            assertEquals(SyncStage.UPLOADING, operation.stage)
            assertTrue(operation.active)
            val transfer = requireNotNull(operation.transfer)
            assertTrue(transfer.totalBytes > 0)
            assertEquals(transfer.totalBytes, transfer.bytesTransferred)
            assertTrue(fixture.remote.files.isEmpty())
            fixture.awaitOnlyNotice(operation.id, PROGRESS, R.string.ar_transfer_finishing_upload).also {
                assertTrue(it.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            }

            finishUpload.complete(Unit)
            assertTrue(worker.await() is SyncResult.Success)
            fixture.awaitOnlyNotice(operation.id, TERMINAL, R.string.ar_transfer_backup_completed)
            assertEquals(1, fixture.remote.uploadBodies.size)
            assertEquals(1, fixture.remote.files.size)
            assertTrue(fixture.remote.downloadCalls > 0)
        } finally {
            finishUpload.complete(Unit)
            fixture.finishResponse.complete(Unit)
            fixture.close()
        }
    }

    @Test fun periodicWorkRecoversFromAResponseTimeoutWithoutAnActivityOrAnotherUpload() = runBlocking {
        val fixture = Fixture(timeoutAfterResponse = true)
        try {
            fixture.prepareSchedule()
            val id = fixture.enqueueDueWork()
            withTimeout(30_000) { fixture.endOfResponse.await() }
            val operation = requireNotNull(fixture.sync.operationState.value)
            fixture.awaitOnlyNotice(operation.id, PROGRESS, R.string.ar_transfer_finishing_download)
            fixture.finishResponse.complete(Unit)
            fixture.awaitWork(id) { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
            assertEquals(BackupOperationStatus.WAITING_FOR_NETWORK, fixture.sync.operationState.value?.status)
            fixture.awaitOnlyNotice(operation.id, WAITING, R.string.ar_transfer_network)
            assertEquals(1, fixture.remote.uploadBodies.size)

            fixture.awaitWork(id, timeout = 75_000) { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 }
            fixture.awaitOnlyNotice(operation.id, TERMINAL, R.string.ar_transfer_up_to_date)
            awaitIdle(fixture.sync)
            assertEquals(BackupOperationStatus.COMPLETED, fixture.sync.operationState.value?.status)
            assertFalse(requireNotNull(fixture.sync.operationState.value).canCancel)
            assertEquals(1, fixture.remote.uploadBodies.size)
            assertEquals(1, fixture.remote.files.size)
            assertTrue(fixture.remote.downloadCalls >= 2)
            assertNull(fixture.sync.state.value.lastRestore)
        } finally {
            fixture.finishResponse.complete(Unit)
            fixture.close()
        }
    }

    private suspend fun verifyRecovery(stopPanel: Boolean): Unit = kotlinx.coroutines.coroutineScope {
        val fixture = Fixture()
        val sync = fixture.sync
        val verification = CompletableDeferred<Unit>()
        val observer = launch(Dispatchers.Unconfined) {
            sync.operationState.first {
                fixture.endOfResponse.isCompleted && it?.stage == SyncStage.VERIFYING &&
                    it.transfer == null && sync.transferProgress.value == null
            }
            verification.complete(Unit)
        }
        try {
            fixture.prepareSchedule()
            assertEquals(PasswordStatus.READY, sync.state.value.password)
            ActivityScenario.launch(ScheduledBackupTestActivity::class.java).use { scenario ->
                lateinit var original: ScheduledBackupTestActivity
                scenario.onActivity { activity ->
                    original = activity
                    activity.showPanel(sync)
                }
                awaitIdle(sync)
                assertControls(fixture, enabled = true)

                fixture.mobile()
                awaitEligibility(sync, false)
                assertControls(fixture, enabled = false)
                val providerCalls = fixture.remote.accountCalls + fixture.remote.listCalls

                val request = if (stopPanel) {
                    scenario.moveToState(Lifecycle.State.CREATED)
                    fixture.enqueueDueWork().also { id ->
                        fixture.awaitWork(id) { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 1 }
                        assertEquals(BackupOperationStatus.WAITING_FOR_NETWORK, sync.operationState.value?.status)
                        assertEquals(providerCalls, fixture.remote.accountCalls + fixture.remote.listCalls)
                        assertTrue(fixture.remote.uploadBodies.isEmpty())
                    }
                } else null

                fixture.blockedWifi()
                assertFalse(sync.isNetworkEligible(BackupNetwork.WIFI))
                fixture.unblockWifi()
                awaitEligibility(sync, true)
                val id = request ?: fixture.enqueueDueWork()
                withTimeout(85_000) { fixture.endOfResponse.await() }
                val active = requireNotNull(sync.operationState.value)
                assertEquals(BackupOperationType.SCHEDULED_BACKUP, active.type)
                assertEquals(SyncStage.DOWNLOADING, active.stage)
                assertTrue(active.active)
                assertTrue(sync.state.value.busy)
                val progress = requireNotNull(active.transfer)
                assertTrue(progress.totalBytes > 0)
                assertEquals(progress.totalBytes, progress.bytesTransferred)
                fixture.awaitOnlyNotice(active.id, PROGRESS, R.string.ar_transfer_finishing_download)
                    .also {
                        assertTrue(it.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
                        assertEquals(SCHEDULED_PROGRESS_LEASE_MILLIS, it.timeoutAfter)
                    }
                if (!stopPanel) assertControls(fixture, enabled = false)
                else assertEquals(Lifecycle.State.CREATED, scenario.state)

                fixture.finishResponse.complete(Unit)
                assertTrue("Expected verification after the last byte, state was ${sync.operationState.value}",
                    withTimeoutOrNull(15_000) { verification.await(); true } == true)
                fixture.awaitWork(id) { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 }
                val finished = withTimeout(15_000) {
                    sync.operationState.first { it?.id == active.id && it.status == BackupOperationStatus.COMPLETED }
                }
                assertFalse(requireNotNull(finished).active)
                assertFalse(finished.canCancel)
                awaitIdle(sync)
                assertNull(sync.transferProgress.value)
                val terminal = fixture.awaitOnlyNotice(active.id, TERMINAL, R.string.ar_transfer_backup_completed)
                assertEquals(0, terminal.flags and Notification.FLAG_ONGOING_EVENT)
                assertTrue(terminal.actions.isNullOrEmpty())
                assertEquals(0, terminal.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
                assertEquals(1, fixture.remote.uploadBodies.size)
                assertEquals(1, fixture.remote.files.size)
                assertTrue(PasswordEnvelope.recognizes(fixture.remote.uploadBodies.single()))
                assertNull(sync.state.value.lastRestore)

                if (stopPanel) {
                    scenario.moveToState(Lifecycle.State.RESUMED)
                    // The resumed panel may start read-only comparison, including encrypted verification.
                    awaitIdle(sync, timeout = 45_000)
                }
                scenario.onActivity { assertSame(original, it) }
                assertControls(fixture, enabled = true, timeout = 45_000)
                fixture.mobile()
                awaitEligibility(sync, false)
                assertControls(fixture, enabled = false)
                fixture.blockedWifi()
                fixture.unblockWifi()
                awaitEligibility(sync, true)
                assertControls(fixture, enabled = true)

                compose.onNodeWithText(fixture.context.getString(ComposeR.string.ar_dropbox_sync))
                    .performScrollTo().performClick()
                withTimeout(45_000) {
                    sync.operationState.first {
                        it?.type == BackupOperationType.SYNC && it.id != active.id &&
                            it.status == BackupOperationStatus.COMPLETED
                    }
                }
                awaitIdle(sync)
                compose.onNodeWithText(fixture.context.getString(ComposeR.string.ar_dropbox_status_current)).assertExists()
                assertControls(fixture, enabled = true)
                assertEquals(1, fixture.remote.uploadBodies.size)
                assertEquals(1, fixture.remote.files.size)
                assertNull(sync.state.value.restore)
                scenario.onActivity { assertSame(original, it) }
            }
        } finally {
            fixture.finishResponse.complete(Unit)
            observer.cancelAndJoin()
            fixture.close()
        }
    }

    private fun assertControls(fixture: Fixture, enabled: Boolean, timeout: Long = 10_000) {
        val labels = listOf(ComposeR.string.ar_dropbox_sync, ComposeR.string.ar_dropbox_list,
            ComposeR.string.ar_dropbox_change_password).map(fixture.context::getString)
        val expected = 1 to (if (enabled) 1 else 0)
        fun counts(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().size to
            compose.onAllNodes(hasText(text) and isEnabled()).fetchSemanticsNodes().size
        try {
            compose.waitUntil(timeout) {
                labels.all { text -> counts(text) == expected }
            }
        } catch (error: ComposeTimeoutException) {
            val state = fixture.sync.state.value
            throw AssertionError("Expected controls enabled=$enabled, found (total, enabled) ${labels.associateWith(::counts)}. " +
                "Engine busy=${state.busy}, stage=${state.stage}, password=${state.password}, connection=${state.connection.status}, " +
                "eligible=${fixture.sync.networkEligible.value}, operation=${fixture.sync.operationState.value}", error)
        }
        for (text in labels) {
            val control = compose.onNodeWithText(text)
            if (enabled) control.assertIsEnabled() else control.assertIsNotEnabled()
        }
    }

    private suspend fun awaitIdle(sync: DropboxSync<*>, timeout: Long = 15_000) {
        assertNotNull("Expected idle state, operation was ${sync.operationState.value}",
            withTimeoutOrNull(timeout) { sync.state.first { !it.busy } })
    }

    private suspend fun awaitEligibility(sync: DropboxSync<*>, eligible: Boolean) = withTimeout(15_000) {
        sync.networkEligible.first { it == eligible }
    }

    private class Fixture(timeoutAfterResponse: Boolean = false) {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        private val config = DropboxSyncConfig("Scheduled panel fixture", storageNamespace = "panel-${UUID.randomUUID()}",
            passwordProtectionEnabled = true)
        private val namespace = "${context.packageName}/${config.storageNamespace}/live"
        private val scope = sha256("work-v2/" + sha256(listOf(namespace, config.appKey, config.dropboxDirectory,
            config.backupFilePrefix, config.backupFileExtension).joinToString("\u0000")))
        private val workName = "ar-dropbox-sync-$scope-automatic"
        private val wifi = BackupConnectivity(validated = true, metered = false, wifi = true)
        private val cellular = BackupConnectivity(validated = true, metered = true, wifi = false)
        private val defaultNetwork = DefaultBackupNetwork("wifi", wifi)
        private val network = MutableStateFlow(wifi)
        private val manager = WorkManager.getInstance(context)
        private val notices = context.getSystemService(NotificationManager::class.java)
        private val operationIds = mutableSetOf<String>()
        val endOfResponse = CompletableDeferred<Unit>()
        val finishResponse = CompletableDeferred<Unit>()
        val remote = RecoveryProviderFixture()
        private val generation = UUID.randomUUID().toString()
        private val store: DeviceStore
        private val now = ZonedDateTime.now()
        private val schedule = BackupSchedule(BackupFrequency.DAILY, now.minusMinutes(5).toLocalTime().withNano(0),
            network = BackupNetwork.WIFI)
        val sync: DropboxSync<String>

        init {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            }
            val account = sha256(remote.account)
            val identity = sha256(listOf("auth-v2", namespace, config.appKey).joinToString("\u0000"))
            DeviceStore(context, identity).saveBinding(Binding(Credential("fixture", "fixture", null), account,
                "Fixture Account", generation))
            store = DeviceStore(context, sha256(listOf("dataset-v2", identity, config.dropboxDirectory.lowercase(Locale.ROOT))
                .joinToString("\u0000")))
            store.writeSettings(SavedSettings(true, schedule.copy(frequency = BackupFrequency.MANUAL)))
            val password = "SyntheticPass9!".toCharArray()
            try { store.savePassword(account, password) } finally { password.fill('\u0000') }
            remote.onDownload = {
                if (endOfResponse.isCompleted) null else {
                    val file = remote.files.values.single()
                    val body = object : ByteArrayInputStream(file.bytes) {
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val count = super.read(bytes, offset, length)
                            if (count == -1) {
                                endOfResponse.complete(Unit)
                                runBlocking { withTimeout(30_000) { finishResponse.await() } }
                                if (timeoutAfterResponse) throw SocketTimeoutException("Synthetic response timeout")
                            }
                            return count
                        }
                    }
                    HttpRequestor.Response(200, body, mapOf("dropbox-api-result" to listOf(file.metadata.toString())))
                }
            }
            sync = DropboxSync.initializeWithEnvironment(context, config, Adapter,
                DropboxSyncEnvironment(connectivity = network) { remote.client() }, startConnectionRefresh = false)
        }

        fun mobile() {
            network.value = defaultNetwork.available("cellular")
            network.value = defaultNetwork.changed("cellular", cellular)
            network.value = defaultNetwork.lost("wifi")
        }

        fun blockedWifi() {
            network.value = defaultNetwork.available("wifi")
            network.value = defaultNetwork.blocked("wifi", true)
            network.value = defaultNetwork.changed("wifi", wifi)
            network.value = defaultNetwork.changed("cellular", cellular)
            network.value = defaultNetwork.blocked("cellular", false)
        }

        fun unblockWifi() { network.value = defaultNetwork.blocked("wifi", false) }

        suspend fun prepareSchedule() {
            // Verify the session before scheduling an already eligible window.
            assertTrue(sync.refreshConnection() is SyncResult.Success)
            assertTrue(sync.setSchedule(schedule) is SyncResult.Success)
            store.writeSettings(requireNotNull(store.readSettings()).copy(selectedAt = now.minusDays(2).toInstant().toEpochMilli()))
        }

        suspend fun enqueueDueWork(): UUID {
            val request = PeriodicWorkRequestBuilder<DropboxSyncWorker>(1, TimeUnit.HOURS)
                .setInputData(workDataOf("scope" to scope, "generation" to generation, "automatic" to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setNextScheduleTimeOverride(System.currentTimeMillis()).build()
            manager.cancelUniqueWork(workName).await()
            manager.enqueueUniquePeriodicWork(workName, ExistingPeriodicWorkPolicy.UPDATE, request).await()
            return request.id
        }

        // Exercise the scheduled worker's production path without relying on the
        // platform to dispatch a periodic request in this response-specific test.
        suspend fun runScheduledBackup() = sync.performWork(generation, automatic = true)

        suspend fun awaitWork(id: UUID, timeout: Long = 20_000, predicate: (WorkInfo) -> Boolean) = withTimeout(timeout) {
            manager.getWorkInfoByIdFlow(id).first { it != null && predicate(it) }
        }

        suspend fun awaitOnlyNotice(id: String, kind: String, message: Int): Notification {
            operationIds += id
            val expected = context.getString(message)
            fun forOperation() = notices.activeNotifications.filter { it.notification.extras.getString(BackupTransferService.ID) == id }
                .map { it.notification }
            return withTimeoutOrNull(15_000) {
                var matching: Notification? = null
                while (matching == null) {
                    matching = forOperation().singleOrNull()?.takeIf {
                        it.extras.getString(TRANSFER_KIND) == kind && it.extras.getCharSequence(Notification.EXTRA_TEXT).toString() == expected
                    }
                    if (matching == null) delay(25)
                }
                matching
            } ?: error("Expected only '$expected' ($kind), found ${forOperation().map { it.extras.getCharSequence(Notification.EXTRA_TEXT) }}")
        }

        suspend fun close() {
            sync.operationState.value?.id?.let(operationIds::add)
            manager.cancelUniqueWork(workName).await()
            sync.disconnect()
            notices.activeNotifications.filter { it.notification.extras.getString(BackupTransferService.ID) in operationIds }
                .forEach { notices.cancel(it.tag, it.id) }
        }
    }

    private object Adapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "Synthetic scheduled backup"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = false
        override suspend fun previewRestore(current: String, incoming: String) = error("Unexpected preview")
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) = error("Unexpected restore")
    }
}
