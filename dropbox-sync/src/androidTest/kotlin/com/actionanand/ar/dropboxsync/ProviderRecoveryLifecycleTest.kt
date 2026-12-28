package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    @Test fun syncDeadlineBlocksCloudOperationsAndLocalBackupCanRestoreOffline() = runBlocking {
        fixture { f ->
            val sync = f.open()
            f.remote.onUpload = { f.throttle(5) }
            assertEquals(rateLimit(5_000), sync.syncNow())
            val calls = f.remoteCalls()
            val pending = f.store.journal(f.binding.account).read().pending
            assertNotNull(pending)
            assertEquals(rateLimit(5_000), sync.listBackups())
            assertEquals(rateLimit(5_000), sync.checkForChanges())
            assertEquals(rateLimit(5_000), sync.refreshConnection())
            assertEquals(rateLimit(5_000), sync.manualBackup())
            assertEquals(rateLimit(5_000), sync.abandonPendingUpload())
            assertEquals(calls, f.remoteCalls())
            assertEquals(pending, f.store.journal(f.binding.account).read().pending)

            f.network.value = BackupConnectivity(false, false, false)
            val manual = ManualBackupPasswordManager(f.context, ManualBackupPasswordConfig(
                "offline-provider-${UUID.randomUUID()}", 4096, 4096,
            ))
            val password = "Offline-Backup8!".toCharArray()
            try {
                assertTrue(manual.setPassword(password, password) is ManualBackupResult.Success)
                val payload = "offline manual backup".encodeToByteArray()
                val stored = manual.encode(payload) as ManualBackupResult.Success
                val restored = manual.decodeForRestore(stored.value) as ManualBackupRestoreResult.Success
                assertArrayEquals(payload, restored.value)
                assertTrue(sync.disconnect() is SyncResult.Success)
                assertEquals(ConnectionStatus.DISCONNECTED, sync.state.value.connection.status)
                assertNull(f.identity.binding())
                assertEquals(calls, f.remoteCalls())
                assertEquals(f.time.get() + 5_000, f.store.readSettings()!!.retryAt)
            } finally { password.fill('\u0000') }
        }
    }

    @Test fun strictDropboxDiscoveryAndHistoryRejectPlaintextAndKeepTheSavedCredential() = runBlocking {
        fixture(encryptedOnly = true) { f ->
            val sync = f.open()
            val payload = "synthetic history data".encodeToByteArray()
            val saved = "Saved-fixture-92!".toCharArray()
            val historical = charArrayOf('z')
            f.store.savePassword(f.binding.account, saved)
            f.remote.seed("/Backup-plaintext.backup", BackupCompression.compress(payload, 4096))
            val plain = (sync.listBackups() as SyncResult.Success).value.single()
            val invalid = SyncResult.Failure(SyncError.INVALID_BACKUP)
            assertEquals(invalid, sync.checkForChanges())
            assertEquals(invalid, sync.previewCurrentRestore(plain))
            assertEquals(invalid, sync.previewRestore(plain, historical))
            assertNull(sync.backupRequiringPassword.value)
            assertNull(sync.state.value.restore)

            f.remote.seed("/Backup-encrypted.backup", PasswordEnvelope.encrypt(payload, historical, 4096,
                compressionEnabled = true))
            val encrypted = (sync.listBackups() as SyncResult.Success).value.single { it.path.contains("encrypted") }
            assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.previewRestore(encrypted))
            val ticket = (sync.previewRestore(encrypted, historical) as SyncResult.Success).value
            assertEquals(payload.decodeToString(), ticket.preview.summary)
            assertTrue(sync.restore(ticket, RestoreMode.REPLACE) is SyncResult.Success)
            assertArrayEquals(saved, f.store.password(f.binding.account))
            saved.fill(0.toChar())
        }
    }

    @Test fun listingAndDiscoveryCanEstablishADeadlineAndRestoreKeepsItsTicket() = runBlocking {
        for (discovery in listOf(false, true)) fixture { f ->
            val sync = f.open()
            f.remote.seed("/Backup-fixture.backup", "Historical fixture".encodeToByteArray())
            val file = (sync.listBackups() as SyncResult.Success).value.single()
            val ticket = (sync.previewRestore(file) as SyncResult.Success).value
            f.remote.onList = {
                f.time.addAndGet(25_000)
                f.throttle(3)
            }
            assertEquals(rateLimit(3_000), if (discovery) sync.checkForChanges() else sync.listBackups())
            val deadline = f.time.get() + 3_000
            assertEquals(deadline, f.store.readSettings()!!.retryAt)
            val calls = f.remoteCalls()
            f.time.incrementAndGet()
            assertEquals(rateLimit(2_999), sync.syncNow())
            assertEquals(rateLimit(2_999), sync.previewRestore(file))
            assertEquals(rateLimit(2_999), sync.restore(ticket, RestoreMode.REPLACE))
            assertEquals(ticket, sync.state.value.restore)
            assertEquals(calls, f.remoteCalls())
            assertEquals(deadline, f.store.readSettings()!!.retryAt)

            f.time.set(deadline)
            f.remote.onList = null
            assertTrue(sync.restore(ticket, RestoreMode.REPLACE) is SyncResult.Success)
            assertTrue(sync.listBackups() is SyncResult.Success)
        }
    }

    @Test fun downloadFailureIsRecordedOnceThroughNestedProviderCalls() = runBlocking {
        fixture { f ->
            val sync = f.open()
            f.remote.seed("/Backup-fixture.backup", "Historical fixture".encodeToByteArray())
            val file = (sync.listBackups() as SyncResult.Success).value.single()
            f.remote.onDownload = {
                f.time.addAndGet(40_000)
                f.clockReads.set(0)
                f.throttle(4)
            }
            assertEquals(rateLimit(4_000), sync.previewRestore(file))
            assertEquals(1, f.clockReads.get())
            val deadline = f.time.get() + 4_000
            assertEquals(deadline, f.store.readSettings()!!.retryAt)
            val calls = f.remoteCalls()
            assertEquals(rateLimit(4_000), sync.listBackups())
            assertEquals(calls, f.remoteCalls())
            f.remote.onDownload = null
            f.time.set(deadline)
            assertTrue(sync.previewRestore(file) is SyncResult.Success)
        }
    }

    @Test fun postCommitListingFailureRegistersTheDeadlineWithoutDowngradingSuccess() = runBlocking {
        fixture { f ->
            val sync = f.open()
            val journal = f.store.journal(f.binding.account)
            f.remote.onList = {
                if (journal.read().lastSuccessAt != null) f.throttle(6) else null
            }
            val outcome = (sync.syncNow() as SyncResult.Success).value
            assertNotNull(outcome.uploaded)
            assertNull(journal.read().pending)
            assertTrue(sync.state.value.backupListStale)
            assertEquals(f.time.get() + 6_000, f.store.readSettings()!!.retryAt)
            val calls = f.remoteCalls()
            assertEquals(rateLimit(6_000), sync.listBackups())
            assertEquals(calls, f.remoteCalls())
        }
    }

    @Test fun passwordSetupAndRotationRetainTheirRecoveryStateDuringBackoff() = runBlocking {
        fixture(protected = true) { f ->
            val sync = f.open()
            val previous = "Fixture-Previous8!".toCharArray()
            val next = "Fixture-Replacement9!".toCharArray()
            try {
                f.remote.onUpload = { f.throttle(4) }
                assertEquals(rateLimit(4_000), sync.createBackupPassword(previous, previous))
                val journal = f.store.journal(f.binding.account)
                assertNotNull(journal.read().pending)
                assertArrayEquals(previous, f.store.password(f.binding.account))
                assertTrue(f.store.encryptionPending(f.binding.account))
                val setupCalls = f.remoteCalls()
                assertEquals(rateLimit(4_000), sync.createBackupPassword(previous, previous))
                assertEquals(setupCalls, f.remoteCalls())
                f.time.addAndGet(4_000)
                f.remote.onUpload = null
                assertTrue(sync.syncNow() is SyncResult.Success)
                assertNull(journal.read().pending)
                assertFalse(f.store.encryptionPending(f.binding.account))

                f.remote.onUpload = { f.throttle(7) }
                assertEquals(rateLimit(7_000), sync.changeBackupPassword(previous, next, next))
                val pending = journal.read().pending
                assertTrue(pending!!.rotation)
                assertArrayEquals(previous, f.store.password(f.binding.account))
                assertArrayEquals(next, f.store.password(f.binding.account, pending = true))
                val rotationCalls = f.remoteCalls()
                assertEquals(rateLimit(7_000), sync.syncNow())
                assertEquals(rateLimit(7_000), sync.listBackups())
                assertEquals(rotationCalls, f.remoteCalls())
                assertEquals(pending, journal.read().pending)
                f.remote.onUpload = null
                f.time.addAndGet(7_000)
                assertTrue(sync.syncNow() is SyncResult.Success)
                assertNull(journal.read().pending)
                assertFalse(f.store.rotationPending(f.binding.account))
                assertArrayEquals(next, f.store.password(f.binding.account))
            } finally { previous.fill('\u0000'); next.fill('\u0000') }
        }
    }

    @Test fun resetReviewAndConfirmedResetShareTheDeadlineAndResumeAfterExpiry() = runBlocking {
        fixture(protected = true) { f ->
            val sync = f.open()
            val password = "Fixture-Recovery8!".toCharArray()
            try {
                f.remote.onList = { f.throttle(2) }
                assertEquals(rateLimit(2_000), sync.reviewPasswordReset())
                val reviewCalls = f.remoteCalls()
                assertEquals(rateLimit(2_000), sync.reviewPasswordReset())
                assertEquals(reviewCalls, f.remoteCalls())
                assertNull(f.store.passwordReset(f.binding.account))
                f.remote.onList = null
                f.time.addAndGet(2_000)
                val review = (sync.reviewPasswordReset() as SyncResult.Success).value

                f.remote.onUpload = { f.throttle(8) }
                assertEquals(rateLimit(8_000), sync.confirmPasswordReset(review, password, password))
                val reset = f.store.passwordReset(f.binding.account)
                assertNotNull(reset?.attempted)
                assertTrue(sync.passwordResetPending.value)
                assertNull(f.store.password(f.binding.account))
                assertArrayEquals(password, f.store.resetPassword(f.binding.account))
                val resetCalls = f.remoteCalls()
                assertEquals(rateLimit(8_000), sync.resumePasswordReset())
                assertEquals(resetCalls, f.remoteCalls())
                assertEquals(reset, f.store.passwordReset(f.binding.account))
                f.remote.onUpload = null
                f.time.addAndGet(8_000)
                assertTrue(sync.resumePasswordReset() is SyncResult.Success)
                assertNull(f.store.passwordReset(f.binding.account))
                assertFalse(sync.passwordResetPending.value)
                assertArrayEquals(password, f.store.password(f.binding.account))
                assertEquals(1, f.remote.files.size)
            } finally { password.fill('\u0000') }
        }
    }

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

    @Test fun biometricResetStillRequiresCurrentReviewAndExplicitConsent() = runBlocking {
        fixture(protected = true) { f ->
            val sync = f.open()
            val account = f.binding.account
            val old = "Synthetic-cloud-42".toCharArray()
            val next = "Synthetic-cloud-57".toCharArray()
            val host = BackupAuthorizationCoordinator().authorize()
            val policy = BiometricResetPolicy(true)
            f.store.savePassword(account, old)
            fun grant(review: PasswordResetReview) =
                BiometricResetAuthorization.issue(host, policy, requireNotNull(policy.begin()), sync, review) { true }

            val review = (sync.reviewPasswordReset() as SyncResult.Success).value
            grant(review).use { proof ->
                val calls = f.remoteCalls()
                assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION),
                    sync.confirmPasswordResetWithBiometrics(review, next, next, false, proof))
                assertEquals(calls, f.remoteCalls())
                f.remote.seed("/Backup-new.backup", "Synthetic competing backup".encodeToByteArray())
                assertEquals(SyncResult.Failure(SyncError.REMOTE_CHANGED),
                    sync.confirmPasswordResetWithBiometrics(review, next, next, true, proof))
                assertNull(f.store.passwordReset(account))
                assertArrayEquals(old, f.store.password(account))
            }

            grant(review).use { proof ->
                policy.updateEnabled(false)
                policy.updateEnabled(true)
                val calls = f.remoteCalls()
                assertEquals(SyncResult.Failure(SyncError.AUTHORIZATION_CANCELLED),
                    sync.confirmPasswordResetWithBiometrics(review, next, next, true, proof))
                assertEquals(calls, f.remoteCalls())
                assertNull(f.store.passwordReset(account))
                assertArrayEquals(old, f.store.password(account))
            }
            assertEquals(1, f.remote.files.size)
        }
    }

    @Test fun biometricCloudResetKeepsDurableRecoveryAndDoesNotAcceptTheGrantAgain() = runBlocking {
        fixture(protected = true) { f ->
            val sync = f.open()
            val account = f.binding.account
            val old = "Synthetic-cloud-42".toCharArray()
            val next = "Synthetic-cloud-57".toCharArray()
            f.store.savePassword(account, old)
            val review = (sync.reviewPasswordReset() as SyncResult.Success).value
            val coordinator = BackupAuthorizationCoordinator()
            val host = coordinator.authorize()
            val policy = BiometricResetPolicy(true)
            BiometricResetAuthorization.issue(host, policy, requireNotNull(policy.begin()), sync, review) { true }.use { proof ->
                f.remote.onUpload = { f.throttle(3) }
                assertEquals(rateLimit(3_000), sync.confirmPasswordResetWithBiometrics(review, next, next, true, proof))
                assertNotNull(f.store.passwordReset(account))
                assertArrayEquals(old, f.store.password(account))
                val calls = f.remoteCalls()
                assertEquals(SyncResult.Failure(SyncError.AUTHORIZATION_CANCELLED),
                    sync.confirmPasswordResetWithBiometrics(review, next, next, true, proof))
                assertEquals(calls, f.remoteCalls())
            }
            coordinator.revoke()
            f.remote.onUpload = null
            f.time.addAndGet(3_000)
            assertTrue(sync.resumePasswordReset() is SyncResult.Success)
            assertNull(f.store.passwordReset(account))
            assertArrayEquals(next, f.store.password(account))
            assertEquals(1, f.remote.files.size)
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

    private fun rateLimit(delayMillis: Long) = SyncResult.Failure(SyncError.RATE_LIMITED, delayMillis)

    private suspend fun fixture(policy: BackupNetwork = BackupNetwork.CONNECTED, protected: Boolean = false,
        encryptedOnly: Boolean = false, action: suspend (Fixture) -> Unit) {
        val f = Fixture(policy, protected, encryptedOnly)
        try { action(f) } finally {
            f.remote.onAccount = null
            f.sync?.disconnect()
        }
    }

    private class Fixture(policy: BackupNetwork, protected: Boolean, encryptedOnly: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val namespace = "provider-recovery-${UUID.randomUUID()}"
        private val config = DropboxSyncConfig("Provider recovery", storageNamespace = namespace,
            initialSchedule = BackupSchedule(BackupFrequency.MANUAL, network = policy),
            passwordProtectionEnabled = protected, requireEncryptedRestore = encryptedOnly)
        private val identityId = sha256(listOf("auth-v2", "${context.packageName}/$namespace/live", "").joinToString("\u0000"))
        val identity = DeviceStore(context, identityId)
        val store = DeviceStore(context, sha256(listOf("dataset-v2", identityId, config.dropboxDirectory).joinToString("\u0000")))
        val time = AtomicLong(10_000_000)
        val clockReads = AtomicInteger()
        val network = MutableStateFlow(BackupConnectivity(true, false, true))
        val remote = RecoveryProviderFixture()
        val binding = Binding(Credential("access-fixture", "refresh-fixture", null), sha256(remote.account),
            "Fixture Account", UUID.randomUUID().toString())
        var sync: DropboxSync<String>? = null

        init { identity.saveBinding(binding) }

        fun open(autoRefresh: Boolean = false) = DropboxSync.initializeWithEnvironment(context, config, Adapter,
            DropboxSyncEnvironment({ clockReads.incrementAndGet(); time.get() }, network) { remote.client() },
            startConnectionRefresh = autoRefresh).also { sync = it }

        fun remoteCalls() = listOf(remote.accountCalls, remote.listCalls, remote.downloadCalls, remote.uploadBodies.size, remote.revokeCalls)
        fun throttle(seconds: Int) = remote.failure(429, "too_many_requests", seconds)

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
        override suspend fun previewRestore(current: String, incoming: String) = RestorePreview(incoming)
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard): RestoreReport {
            guard.check(snapshot())
            return RestoreReport(true, incoming)
        }
    }
}
