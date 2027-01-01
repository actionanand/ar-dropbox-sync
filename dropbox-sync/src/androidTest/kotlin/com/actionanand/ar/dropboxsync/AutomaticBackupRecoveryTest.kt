package com.actionanand.ar.dropboxsync

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.actionanand.ar.dropboxsync.testhost.ScheduledBackupTestActivity
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AutomaticBackupRecoveryTest {
    @Test fun offlineColdStartRecoversMissingWorkWithoutAnActivity() = runBlocking {
        Fixture().use { f ->
            f.open()
            f.awaitStatus { it.diagnostic?.error == SyncError.NETWORK && !it.busy }
            assertEquals(0, f.remote.accountCalls)
            f.network.value = BackupConnectivity(true, true, false)
            assertFalse(f.sync.isNetworkEligible(BackupNetwork.WIFI))
            f.network.value = Wifi
            val initial = f.awaitWork { it != null }!!
            f.awaitBackup(initial.id)
            assertEquals(f.window, f.store.readSettings()?.window)
            assertEquals(1, f.remote.uploadBodies.size)
            assertEquals(0, f.adapter.restores)
        }
    }

    @Test fun warmResumeRecoversTheLatestMissedWeeklyWindowAndKeepsThePreferredDay() = runBlocking {
        Fixture(BackupFrequency.WEEKLY, realLifecycle = true).use { f ->
            // The installed schedule predates several windows, but the data is exported once.
            f.clock.set(f.reference.minusDays(1))
            f.store.writeSettings(f.store.readSettings()!!.copy(window =
                latestScheduleWindow(f.schedule, f.clock.get())!!))
            withTimeout(10_000) {
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.STARTED) }
            }
            f.open()
            f.awaitStatus { it.diagnostic?.error == SyncError.NETWORK && !it.busy }
            f.network.value = Wifi
            f.awaitStatus { it.connection.status == ConnectionStatus.VERIFIED && !it.busy }
            val installed = f.awaitWork { it != null }!!
            assertTrue(f.remote.uploadBodies.isEmpty())
            // Keep the test's simulated removal distinct from a pending startup or
            // connectivity event that is also entitled to reconcile missing work.
            f.authorized.set(false)
            f.cancelSchedule()
            f.awaitWork { it == null }

            f.clock.set(f.reference)
            // Open a blank host Activity. It never composes or visits the backup panel.
            f.authorized.set(true)
            ActivityScenario.launch(ScheduledBackupTestActivity::class.java).use {
                val recovered = f.awaitWork { it != null && it.id != installed.id }!!
                f.awaitBackup(recovered.id)
                assertEquals(f.window, f.store.readSettings()?.window)
                assertEquals(f.schedule, f.store.readSettings()?.schedule)
                assertTrue(f.sync.refreshConnection() is SyncResult.Success)
                assertEquals(recovered.id, f.awaitWork { it?.id == recovered.id }?.id)
                assertEquals(1, f.remote.uploadBodies.size)
            }
        }
    }

    @Test fun previousScopeWorkCanBeRetiredBeforeTheNewScopeHasAnEligibleNetwork() = runBlocking {
        Fixture(previousNames = PreviousBackupNaming("PreviousBackup", "old")).use { f ->
            val prior = requireNotNull(f.priorScope)
            val work = SyncWork(f.context, prior)
            val oldName = "ar-dropbox-sync-$prior-automatic"
            work.configure(f.schedule, f.binding.generation,
                nextAttemptAt = f.reference.plusHours(12).toInstant().toEpochMilli())
            try {
                f.open()
                withTimeout(20_000) {
                    f.manager.getWorkInfosForUniqueWorkFlow(oldName)
                        .first { requests -> requests.isNotEmpty() && requests.all { it.state.isFinished } }
                }
                f.awaitStatus { it.diagnostic?.error == SyncError.NETWORK && !it.busy }
                assertEquals(0, f.remote.accountCalls)
                f.network.value = Wifi
                val replacement = f.awaitWork { it != null }!!
                f.awaitBackup(replacement.id)
                assertEquals(f.schedule, f.store.readSettings()?.schedule)
                assertEquals(f.window, f.store.readSettings()?.window)
                assertEquals(1, f.remote.uploadBodies.size)
            } finally {
                work.cancelAll()
            }
        }
    }

    @Test fun authorizationReturnReconcilesMissingWorkAndRespectsTheProviderDeadline() = runBlocking {
        Fixture().use { f ->
            f.network.value = Wifi
            val deadline = f.reference.plusMinutes(5).toInstant().toEpochMilli()
            f.store.writeSettings(f.store.readSettings()!!.copy(retryAt = deadline, retryAccount = f.binding.account))
            f.authorized.set(false)
            f.open()
            f.foreground.value = true
            f.authorized.set(true)
            f.sync.configureOperations(BackupOperationOptions(isAuthorized = f.authorized::get))
            val scheduled = f.awaitWork { it?.nextScheduleTimeMillis == deadline }!!
            assertEquals(0, scheduled.runAttemptCount)
            assertEquals(0, f.remote.accountCalls)
            assertTrue(f.remote.uploadBodies.isEmpty())
            assertEquals(deadline, f.store.readSettings()?.retryAt)
            f.sync.cancelPendingWork()
            f.awaitWork { it == null }
            f.sync.configureOperations(BackupOperationOptions(isAuthorized = f.authorized::get))
            f.awaitWork { it != null && it.id != scheduled.id && it.nextScheduleTimeMillis > deadline }
            assertTrue(f.remote.uploadBodies.isEmpty())
            assertEquals(deadline, f.store.readSettings()?.retryAt)
        }
    }

    @Test fun exhaustingRetriesOnDisallowedMobileDataLeavesTheWindowAvailableOnWifi() = runBlocking {
        Fixture().use { f ->
            f.network.value = BackupConnectivity(true, true, false)
            f.open(recoverAutomatically = false)
            val stopped = UUID.randomUUID()
            assertEquals(SyncResult.Failure(SyncError.NETWORK), f.sync.performWork(f.binding.generation,
                automatic = true, requestId = stopped.toString(), allowRetry = false, workManagerId = stopped, workAttempt = MAX_RETRIES))
            assertEquals(0L, f.store.readSettings()?.window)
            assertEquals(0, f.remote.accountCalls)
            val parked = f.awaitWork { it != null }!!
            assertTrue(parked.nextScheduleTimeMillis > f.reference.toInstant().toEpochMilli())

            f.network.value = Wifi
            assertTrue(f.sync.refreshConnection() is SyncResult.Success)
            f.awaitBackup(parked.id)
            assertEquals(f.window, f.store.readSettings()?.window)
            assertEquals(1, f.remote.uploadBodies.size)
        }
    }

    @Test fun manualAndOffModesDoNotStartAnOverdueBackup() = runBlocking {
        for (frequency in listOf(BackupFrequency.MANUAL, BackupFrequency.OFF)) Fixture(frequency).use { f ->
            f.network.value = Wifi
            f.open()
            f.foreground.value = true
            f.awaitStatus { it.connection.status == ConnectionStatus.VERIFIED && !it.busy }
            assertNull(f.activeWork())
            assertTrue(f.remote.uploadBodies.isEmpty())
        }
    }

    private class Fixture(
        frequency: BackupFrequency = BackupFrequency.DAILY,
        private val realLifecycle: Boolean = false,
        private val previousNames: PreviousBackupNaming? = null,
    ) : AutoCloseable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = WorkManager.getInstance(context)
        val reference = ZonedDateTime.now()
        val clock = AtomicReference(reference)
        val foreground = MutableStateFlow(false)
        val network = MutableStateFlow(DefaultBackupNetwork.OFFLINE)
        val authorized = AtomicBoolean(true)
        val remote = RecoveryProviderFixture()
        val adapter = Adapter()
        private val preferred = reference.minusMinutes(3)
        val schedule = BackupSchedule(frequency, preferred.toLocalTime(),
            weekday = preferred.dayOfWeek, network = BackupNetwork.WIFI)
        val window: Long get() = latestScheduleWindow(schedule, reference)!!
        private val namespace = "auto-recovery-${UUID.randomUUID()}"
        private val config = DropboxSyncConfig("Automatic recovery", storageNamespace = namespace,
            initialSchedule = if (previousNames == null) schedule else BackupSchedule(),
            appKey = if (previousNames == null) "" else "fixture00000000")
        private val scope = "${context.packageName}/$namespace/live"
        private val identityId = sha256(listOf("auth-v2", scope, config.appKey).joinToString("\u0000"))
        private val identity = DeviceStore(context, identityId)
        val store = DeviceStore(context, sha256(listOf("dataset-v2", identityId, config.dropboxDirectory).joinToString("\u0000")))
        val binding = Binding(Credential("fixture-access", "fixture-refresh", null), sha256(remote.account),
            "Fixture Account", UUID.randomUUID().toString())
        private val workInput = sha256(listOf(scope, config.appKey, config.dropboxDirectory, config.backupFilePrefix,
            config.backupFileExtension).joinToString("\u0000"))
        private val workName = "ar-dropbox-sync-${sha256("work-v2/$workInput")}-automatic"
        val priorScope = previousNames?.let {
            sha256(listOf(scope, config.appKey, config.dropboxDirectory, it.prefix, it.extension).joinToString("\u0000"))
        }
        lateinit var sync: DropboxSync<String>

        init {
            val settings = SavedSettings(true, schedule, selectedAt = reference.minusWeeks(4).toInstant().toEpochMilli())
            if (priorScope == null) {
                identity.saveBinding(binding)
                store.writeSettings(settings)
            } else {
                DeviceStore(context, priorScope).apply {
                    saveBinding(binding)
                    writeSettings(settings)
                }
            }
        }

        fun open(recoverAutomatically: Boolean = true) {
            sync = DropboxSync.initializeWithEnvironment(context, config, adapter,
                DropboxSyncEnvironment(connectivity = network, foreground = foreground.takeUnless { realLifecycle },
                    scheduleClock = clock::get) { remote.client() }, previousNames = previousNames,
                startConnectionRefresh = recoverAutomatically)
            sync.configureOperations(BackupOperationOptions(isAuthorized = authorized::get))
        }

        private val work get() = manager.getWorkInfosForUniqueWorkFlow(workName)
        suspend fun cancelSchedule() { manager.cancelUniqueWork(workName).await() }
        suspend fun activeWork() = work.first().singleOrNull { !it.state.isFinished }
        suspend fun awaitWork(condition: (WorkInfo?) -> Boolean) = withTimeout(30_000) {
            work.first { condition(it.singleOrNull { current -> !current.state.isFinished }) }
                .singleOrNull { !it.state.isFinished }
        }

        suspend fun awaitStatus(condition: (DropboxSyncState) -> Boolean) = withTimeout(30_000) {
            sync.state.first(condition)
        }

        suspend fun awaitBackup(id: UUID) {
            withTimeout(35_000) {
                sync.operationState.first { it?.status == BackupOperationStatus.COMPLETED }
            }
            awaitStatus { it.lastSuccessAt != null && !it.busy }
            awaitWork { it?.id == id && it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount == 0 }
        }

        override fun close() {
            authorized.set(false)
            if (::sync.isInitialized) sync.cancelPendingWork()
        }
    }

    private class Adapter : BackupDataAdapter<String> {
        var restores = 0
        override suspend fun snapshot() = "Synthetic data for automatic backup"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = RestorePreview(incoming)
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard): RestoreReport {
            restores++
            return RestoreReport(true, incoming)
        }
    }

    private companion object {
        val Wifi = BackupConnectivity(validated = true, metered = false, wifi = true)
    }
}
