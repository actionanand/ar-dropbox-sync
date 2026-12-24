package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ProviderRecoveryLifecycleTest {
    @Test fun ordinarySyncAnchorsEachDeadlineAtTheProviderResponse() = runBlocking {
        fixture { f ->
            val sync = f.open()
            f.remote.onUpload = {
                f.time.addAndGet(20_000)
                f.remote.failure(429, "too_many_requests", 3)
            }
            assertEquals(SyncResult.Failure(SyncError.RATE_LIMITED, 3_000), sync.syncNow())
            val firstDeadline = f.time.get() + 3_000
            assertEquals(firstDeadline, f.store.readSettings()!!.retryAt)
            f.time.set(firstDeadline - 1)
            assertEquals(SyncResult.Failure(SyncError.RATE_LIMITED, 1), sync.syncNow())
            assertEquals(1, f.remote.uploadBodies.size)

            f.time.set(firstDeadline)
            f.remote.onUpload = {
                f.time.addAndGet(10_000)
                val current = f.store.readSettings()!!
                f.store.writeSettings(current.copy(retryAt = f.time.get() + 9_000))
                f.remote.failure(429, "too_many_requests", 2)
            }
            assertEquals(SyncResult.Failure(SyncError.RATE_LIMITED, 9_000), sync.syncNow())
            assertEquals(f.time.get() + 9_000, f.store.readSettings()!!.retryAt)
            f.time.addAndGet(9_001)
            f.remote.onUpload = null
            assertTrue(sync.syncNow() is SyncResult.Success)
            assertEquals(3, f.remote.uploadBodies.size)
            assertArrayEquals(f.remote.uploadBodies.first(), f.remote.uploadBodies.last())
        }
    }

    @Test fun cancellingScheduledRetryAndChangingItsScheduleLeaveTheProviderDeadlineInForce() = runBlocking {
        fixture { f ->
            val next = ZonedDateTime.now().plusHours(1)
            val schedule = BackupSchedule(BackupFrequency.DAILY, next.toLocalTime().withNano(0),
                network = BackupNetwork.CONNECTED)
            f.store.writeSettings(SavedSettings(true, schedule, selectedAt = next.minusDays(3).toInstant().toEpochMilli()))
            val sync = f.open()
            val request = UUID.randomUUID().toString()
            f.remote.onUpload = {
                f.time.addAndGet(30_000)
                f.remote.failure(429, "too_many_requests", 5)
            }
            assertEquals(SyncResult.Failure(SyncError.RATE_LIMITED, 5_000),
                sync.performWork(f.binding.generation, true, request, true))
            val deadline = f.time.get() + 5_000
            assertTrue(sync.cancelOperation(sync.operationState.value!!.id))
            assertTrue(sync.performWork(f.binding.generation, true, request, true) is SyncResult.Success)
            assertEquals(deadline, f.store.readSettings()!!.retryAt)
            assertTrue(sync.setSchedule(BackupSchedule(BackupFrequency.MANUAL)) is SyncResult.Success)
            val calls = f.remote.accountCalls
            assertEquals(SyncResult.Failure(SyncError.RATE_LIMITED, 5_000), sync.syncNow())
            assertEquals(calls, f.remote.accountCalls)

            f.time.set(deadline + 1)
            f.remote.onUpload = null
            val independent = UUID.randomUUID().toString()
            assertEquals(SyncResult.Failure(SyncError.PENDING_UPLOAD),
                sync.performWork(f.binding.generation, false, independent, false))
            assertEquals(1, f.remote.uploadBodies.size)
            assertTrue(sync.syncNow() is SyncResult.Success)
            assertEquals(2, f.remote.uploadBodies.size)
            assertArrayEquals(f.remote.uploadBodies.first(), f.remote.uploadBodies.last())
        }
    }

    @Test fun offlineColdStartWaitsForTheSelectedNetworkWithoutScreenOrCloudWrites() = runBlocking {
        fixture(BackupNetwork.WIFI) { f ->
            f.network.value = BackupConnectivity(false, false, false)
            val password = "Fixture8!".toCharArray()
            f.store.savePassword(f.binding.account, password)
            val history = JournalState(baseline = "saved fingerprint", lastAttemptAt = 7)
            f.store.journal(f.binding.account).write(history)
            val sync = f.open(autoRefresh = true)
            f.awaitConnection(ConnectionStatus.UNVERIFIED)
            assertNull(sync.state.value.connection.accountName)
            assertNull(sync.connectionGeneration.value)
            f.network.value = BackupConnectivity(true, false, false)
            repeat(3) {
                f.network.value = BackupConnectivity(false, it % 2 == 0, true)
                delay(25)
            }
            assertEquals(0, f.remote.accountCalls)
            f.network.value = BackupConnectivity(true, true, true)
            f.awaitVerified()
            assertEquals(f.binding.generation, sync.connectionGeneration.value)
            assertArrayEquals(password, f.store.password(f.binding.account))
            assertEquals(history, f.store.journal(f.binding.account).read())
            assertEquals(BackupNetwork.WIFI, f.store.readSettings()!!.schedule.network)
            assertEquals(1, f.remote.accountCalls)
            assertEquals(0, f.remote.listCalls)
            assertTrue(f.remote.uploadBodies.isEmpty())
            password.fill('\u0000')
        }
    }

    @Test fun temporaryProviderErrorRetriesButRevokedCredentialRequiresAuthorization() = runBlocking {
        fixture { f ->
            f.remote.onAccount = {
                if (f.remote.accountCalls == 1) f.remote.failure(500, "internal_error") else null
            }
            f.open(autoRefresh = true)
            f.awaitVerified()
            assertEquals(2, f.remote.accountCalls)
            assertEquals(0, f.remote.listCalls)
        }
        fixture { f ->
            f.remote.onAccount = { f.remote.failure(401, "invalid_access_token") }
            val sync = f.open(autoRefresh = true)
            f.awaitConnection(ConnectionStatus.REAUTHORIZATION_REQUIRED)
            assertNull(sync.connectionGeneration.value)
            assertNull(sync.state.value.connection.accountName)
            assertEquals(f.binding.generation, f.identity.binding()?.generation)
            assertEquals(1, f.remote.accountCalls)
        }
    }

    @Test fun aVisibleObserverCanDiscoverOnceAfterColdVerificationAndConcurrentRefreshCoalesces() = runBlocking {
        fixture { f ->
            f.network.value = BackupConnectivity(false, false, true)
            val sync = f.open(autoRefresh = true)
            f.awaitConnection(ConnectionStatus.UNVERIFIED)
            withTimeout(10_000) { sync.state.first { !it.busy } }
            val providerEntered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.remote.onAccount = {
                if (f.remote.accountCalls == 1) {
                    providerEntered.complete(Unit)
                    runBlocking { withTimeout(10_000) { release.await() } }
                }
                null
            }
            val discovery = async {
                f.awaitVerified()
                sync.checkForChanges()
            }
            f.network.value = BackupConnectivity(true, false, true)
            withTimeout(10_000) { providerEntered.await() }
            val concurrentRefresh = async(start = CoroutineStart.UNDISPATCHED) { sync.refreshConnection() }
            release.complete(Unit)
            assertTrue(concurrentRefresh.await() is SyncResult.Success)
            assertTrue(discovery.await() is SyncResult.Success)
            assertEquals(2, f.remote.accountCalls) // Connection verification and the explicit discovery.
            assertEquals(1, f.remote.listCalls)
            assertTrue(f.remote.uploadBodies.isEmpty())
        }
    }

    @Test fun hostRevocationDuringPendingVerificationDoesNotExposeTheSavedAccount() = runBlocking {
        fixture { f ->
            val authorized = AtomicBoolean(true)
            val sync = f.open()
            sync.configureOperations(BackupOperationOptions(isAuthorized = authorized::get))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.remote.onAccount = {
                entered.complete(Unit)
                runBlocking { withTimeout(10_000) { release.await() } }
                null
            }
            val verification = async { sync.refreshConnection() }
            try {
                withTimeout(10_000) { entered.await() }
                authorized.set(false)
                sync.interruptBackgroundOperation()
            } finally {
                release.complete(Unit)
            }
            assertEquals(SyncResult.Failure(SyncError.SESSION_CHANGED), verification.await())
            assertNull(sync.connectionGeneration.value)
            assertNull(sync.state.value.connection.accountName)
            assertEquals(f.binding.generation, f.identity.binding()?.generation)
            assertEquals(1, f.remote.accountCalls)
            assertTrue(f.remote.uploadBodies.isEmpty())
        }
    }

    @Test fun pendingVerificationCannotPublishAfterDisconnectOrReplacement() = runBlocking {
        for (disconnect in listOf(true, false)) fixture { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.remote.onAccount = {
                entered.complete(Unit)
                runBlocking { withTimeout(10_000) { release.await() } }
                null
            }
            val sync = f.open(autoRefresh = true)
            withTimeout(10_000) { entered.await() }
            try {
                if (disconnect) {
                    val action = async(start = CoroutineStart.UNDISPATCHED) { sync.disconnect() }
                    release.complete(Unit)
                    assertTrue(action.await() is SyncResult.Success)
                    assertEquals(ConnectionStatus.DISCONNECTED, sync.state.value.connection.status)
                    assertNull(f.identity.binding())
                } else {
                    val replacement = Binding(f.binding.credential, f.binding.account, f.binding.name, UUID.randomUUID().toString())
                    f.identity.saveBinding(replacement)
                    release.complete(Unit)
                    withTimeout(10_000) { sync.state.first { it.diagnostic?.error == SyncError.SESSION_CHANGED } }
                    assertNull(sync.connectionGeneration.value)
                    assertNull(sync.state.value.connection.accountName)
                    assertTrue(sync.refreshConnection() is SyncResult.Success)
                    assertEquals(replacement.generation, sync.connectionGeneration.value)
                }
                assertEquals(0, f.remote.listCalls)
                assertTrue(f.remote.uploadBodies.isEmpty())
            } finally {
                release.complete(Unit)
            }
        }
    }

    private suspend fun fixture(policy: BackupNetwork = BackupNetwork.CONNECTED, action: suspend (Fixture) -> Unit) {
        val f = Fixture(policy)
        try { action(f) } finally {
            f.remote.onAccount = null
            f.sync?.disconnect()
        }
    }

    private class Fixture(policy: BackupNetwork) {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val namespace = "provider-recovery-${UUID.randomUUID()}"
        private val config = DropboxSyncConfig("Provider recovery", storageNamespace = namespace,
            initialSchedule = BackupSchedule(BackupFrequency.MANUAL, network = policy))
        private val identityId = sha256(listOf("auth-v2", "${context.packageName}/$namespace/live", "").joinToString("\u0000"))
        val identity = DeviceStore(context, identityId)
        val store = DeviceStore(context, sha256(listOf("dataset-v2", identityId, config.dropboxDirectory).joinToString("\u0000")))
        val time = AtomicLong(10_000_000)
        val network = MutableStateFlow(BackupConnectivity(true, false, true))
        val remote = RecoveryProviderFixture()
        val binding = Binding(Credential("access-fixture", "refresh-fixture", null), sha256(remote.account),
            "Fixture Account", UUID.randomUUID().toString())
        var sync: DropboxSync<String>? = null

        init { identity.saveBinding(binding) }

        fun open(autoRefresh: Boolean = false) = DropboxSync.initializeWithEnvironment(context, config, Adapter,
            DropboxSyncEnvironment(time::get, network) { remote.client() }, startConnectionRefresh = autoRefresh).also { sync = it }

        suspend fun awaitConnection(status: ConnectionStatus) = withTimeout(15_000) {
            sync!!.state.first { it.connection.status == status }
        }

        suspend fun awaitVerified() = withTimeout(15_000) { sync!!.connectionGeneration.first { it != null } }
    }

    private object Adapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "Provider fixture payload"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = error("Unexpected restore")
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) = error("Unexpected restore")
    }
}
