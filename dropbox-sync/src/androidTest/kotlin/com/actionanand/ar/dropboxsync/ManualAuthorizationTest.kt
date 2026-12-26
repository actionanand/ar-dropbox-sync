package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicReference

class ManualAuthorizationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val config = ManualBackupPasswordConfig(UUID.randomUUID().toString(), 65_536, 65_536)
    private val manager = ManualBackupPasswordManager(context, config)
    private val coordinator = BackupAuthorizationCoordinator()
    private val old = "Synthetic-first-42".toCharArray()
    private val next = "Synthetic-next-73".toCharArray()
    private val third = "Synthetic-third-38".toCharArray()

    @Test fun oldAuthorizationCannotBorrowAReplacementGeneration() = runBlocking {
        val retired = coordinator.authorize()
        coordinator.revoke()
        val current = coordinator.authorize()
        assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked, manager.setPassword(old, old, retired))
        assertEquals(AuthorizedBackupPasswordResult.Committed, manager.setPassword(next, next, current))
        assertStored(next)
    }

    @Test fun revocationWhileWaitingAndAfterStagingPreservesTheActualCredential() = runBlocking {
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val staged = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val firstManager = ManualBackupPasswordManager(context, config, {
            staged.countDown()
            assertTrue(resume.await(20, SECONDS))
        }, null)
        val token = coordinator.authorize()
        val first = async(start = CoroutineStart.UNDISPATCHED) { firstManager.changePassword(old, next, next, token) }
        try {
            assertTrue(staged.await(20, SECONDS))
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { manager.resetPassword(third, third, true, token) }
            coordinator.revoke()
            coordinator.authorize()
            resume.countDown()
            assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked, first.await())
            assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked, waiting.await())
            assertStored(old)
        } finally {
            resume.countDown()
        }
    }

    @Test fun cancellationBeforeCommitKeepsOldPasswordAndCommitWinsLaterRevocation() = runBlocking {
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val before = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val guarded = ManualBackupPasswordManager(context, config, {
            before.countDown()
            assertTrue(resume.await(20, SECONDS))
        }, null)
        val token = coordinator.authorize()
        val abandoned = async(start = CoroutineStart.UNDISPATCHED) { guarded.resetPassword(next, next, true, token) }
        try {
            assertTrue(before.await(20, SECONDS))
            abandoned.cancel()
        } finally {
            resume.countDown()
        }
        abandoned.join()
        assertTrue(abandoned.isCancelled)
        assertStored(old)
        val committed = ManualBackupPasswordManager(context, config, null, coordinator::revoke)
        assertEquals(AuthorizedBackupPasswordResult.Committed, committed.resetPassword(next, next, true, token))
        assertStored(next)
    }

    @Test fun proofRequiresExactTargetAndOnceOnlyCommit() = runBlocking {
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val policy = BiometricResetPolicy(true)
        val token = coordinator.authorize()
        fun grant() = BiometricResetAuthorization.issue(token, policy, requireNotNull(policy.begin()), manager, null) { true }
        val unrelated = ManualBackupPasswordManager(context, config.copy(datasetNamespace = UUID.randomUUID().toString()))
        val declined = grant()
        assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked,
            unrelated.resetPasswordWithBiometrics(next, next, true, declined))
        policy.updateEnabled(false)
        policy.updateEnabled(true)
        assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked,
            manager.resetPasswordWithBiometrics(next, next, true, declined))
        assertStored(old)

        val accepted = grant()
        assertEquals(AuthorizedBackupPasswordResult.Failure(ManualBackupError.RESET_CONFIRMATION_REQUIRED),
            manager.resetPasswordWithBiometrics(next, next, false, accepted))
        assertEquals(AuthorizedBackupPasswordResult.Committed, manager.resetPasswordWithBiometrics(next, next, true, accepted))
        assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked,
            manager.resetPasswordWithBiometrics(third, third, true, accepted))
        assertStored(next)
    }

    @Test fun cancellationAfterRenameDoesNotReportAnUncommittedMutation() = runBlocking {
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val after = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val outcome = AtomicReference<AuthorizedBackupPasswordResult>()
        val committing = ManualBackupPasswordManager(context, config, null, {
            after.countDown()
            assertTrue(resume.await(20, SECONDS))
        })
        val token = coordinator.authorize()
        val caller = async(start = CoroutineStart.UNDISPATCHED) {
            outcome.set(committing.changePassword(old, next, next, token))
        }
        try {
            assertTrue(after.await(20, SECONDS))
            caller.cancel()
            coordinator.revoke()
        } finally {
            resume.countDown()
        }
        caller.join()
        assertEquals(AuthorizedBackupPasswordResult.Committed, outcome.get())
        assertStored(next)
    }

    private fun assertStored(expected: CharArray) {
        val store = DeviceStore(context, manualPasswordScope(context.packageName, config.datasetNamespace))
        val saved = requireNotNull(store.manualPassword())
        try { assertArrayEquals(expected, saved) } finally { saved.fill('\u0000') }
    }

    @Test fun committedSetupDoesNotAuthorizeContinuationAndHistoricalReadDoesNotBorrowUnlock() = runBlocking {
        val retired = coordinator.authorize()
        val setup = ManualBackupPasswordManager(context, config, null, coordinator::revoke)
        assertEquals(AuthorizedBackupPasswordResult.Committed, setup.setPassword(old, old, retired))
        assertStored(old)
        val current = coordinator.authorize()
        val payload = "Synthetic offline fixture".encodeToByteArray()
        val historical = com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope.encrypt(payload, next, 65_536)
        try {
            try {
                manager.encode(payload, retired)
                fail("Retired backup resumed")
            } catch (_: BackupAuthorizationRevoked) {}
            try {
                manager.decodeForRestore(historical, next, retired)
                fail("Retired restore resumed")
            } catch (_: BackupAuthorizationRevoked) {}
            val ready = manager.encode(payload, current) as ManualBackupResult.Success
            ready.value.fill(0)
            val decoded = manager.decodeForRestore(historical, next, current) as ManualBackupRestoreResult.Success
            assertArrayEquals(payload, decoded.value)
            decoded.value.fill(0)
            assertStored(old)
        } finally {
            payload.fill(0)
            historical.fill(0)
        }
    }

    @Test fun guardedDecodeWaitingForTheVaultRejectsAReplacementGeneration() = runBlocking {
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val payload = "Synthetic protected restore".encodeToByteArray()
        val stored = (manager.encode(payload) as ManualBackupResult.Success).value
        val staged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = ManualBackupPasswordManager(context, config, {
            staged.countDown()
            assertTrue(release.await(20, SECONDS))
        }, null)
        val original = coordinator.authorize()
        val mutation = async { writer.changePassword(old, next, next, original) }
        // Let the credential writer hold the real vault mutex before entering decode on its IO dispatcher.
        try {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                assertTrue(staged.await(20, SECONDS))
                val reading = async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        manager.decodeForRestore(stored, null, original)
                        false
                    } catch (_: BackupAuthorizationRevoked) { true }
                }
                assertFalse(reading.isCompleted)
                coordinator.revoke()
                val replacement = coordinator.authorize()
                release.countDown()
                assertTrue(reading.await())
                val decoded = manager.decodeForRestore(stored, null, replacement) as ManualBackupRestoreResult.Success
                assertArrayEquals(payload, decoded.value)
                decoded.value.fill(0)
            }
            assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked, mutation.await())
            assertStored(old)
        } finally {
            release.countDown()
            payload.fill(0)
            stored.fill(0)
        }
    }
}
