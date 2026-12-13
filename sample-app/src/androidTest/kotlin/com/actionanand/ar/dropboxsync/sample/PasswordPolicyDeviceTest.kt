package com.actionanand.ar.dropboxsync.sample

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PasswordPolicyDeviceTest {
    private val policy = PasswordPolicy(8, 18, requireUppercase = true, requireLowercase = true,
        requireNumber = true, requireSpecialCharacter = true, rejectWeakPasswords = true)

    @Test fun emptyCloudResetValidatesTheNewPasswordAndUploadsOnlyWhenThereIsLocalData() = runBlocking {
        for (hasLocalData in listOf(false, true)) {
            fixture { sync, notes, remote ->
                val data = listOf("Protected local note")
                if (hasLocalData) notes.add(data.single())
                val schedule = BackupSchedule(BackupFrequency.OFF, network = BackupNetwork.WIFI)
                success(sync.setSchedule(schedule))
                val review = success(sync.reviewPasswordReset())
                assertTrue(review.files.isEmpty())
                assertEquals(hasLocalData, review.willBackUpLocalData)
                val weak = "Password1!".toCharArray()
                val next = "Tq9!wS3r".toCharArray()
                try {
                    assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.confirmPasswordReset(review, weak, weak))
                    assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.confirmPasswordReset(review, next, weak))
                    assertTrue(remote.list().isEmpty())
                    val result = success(sync.confirmPasswordReset(review, next, next))
                    assertEquals(PasswordStatus.READY, sync.state.value.password)
                    assertEquals(schedule, sync.state.value.schedule)
                    if (hasLocalData) {
                        assertEquals(result.recovery, remote.list().single())
                    } else {
                        assertNull(result.recovery)
                        assertTrue(remote.list().isEmpty())
                        notes.add(data.single())
                        success(sync.setSchedule(schedule.copy(frequency = BackupFrequency.MANUAL)))
                        success(sync.syncNow())
                    }
                    val stored = remote.download(remote.list().single(), Long.MAX_VALUE)
                    assertTrue(PasswordEnvelope.recognizes(stored))
                    assertEquals(data, notes.decode(PasswordEnvelope.decrypt(stored, next, Long.MAX_VALUE)))
                    assertEquals(data, notes.snapshot())
                } finally {
                    weak.fill('\u0000')
                    next.fill('\u0000')
                }
            }
        }
    }

    @Test fun forgottenPasswordResetResumesAfterLostDeleteResponseAndKeepsSchedule() = runBlocking {
        var loseResponse = true
        fixture(scope = RetentionScope.MANAGED_DIRECTORY, wrapRemote = { remote -> object : BackupRemote by remote {
            override suspend fun deleteIfCurrent(file: BackupFile) {
                remote.deleteIfCurrent(file)
                if (loseResponse) throw SyncException(SyncError.NETWORK)
            }
        } }) { sync, notes, remote ->
            notes.add("Keep local")
            val schedule = BackupSchedule(BackupFrequency.WEEKLY, network = BackupNetwork.WIFI)
            success(sync.setSchedule(schedule))
            val old = "123456".toCharArray()
            val next = "Tq9!wS3r".toCharArray()
            remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Earlier")), old, Long.MAX_VALUE))
            remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Previous")), old, Long.MAX_VALUE))
            val review = success(sync.reviewPasswordReset())
            assertEquals(2, review.files.size)
            assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.confirmPasswordReset(review, old, old))
            assertEquals(2, remote.list().size)
            assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.confirmPasswordReset(review, next, next))
            assertTrue(sync.passwordResetPending.value)
            assertEquals(SyncResult.Failure(SyncError.PENDING_UPLOAD), sync.enqueueSync())
            assertEquals(SyncResult.Failure(SyncError.PENDING_UPLOAD), sync.syncNow())
            success(sync.refreshConnection())
            assertTrue(sync.passwordResetPending.value)
            loseResponse = false
            val result = success(sync.resumePasswordReset())
            assertEquals(listOf(result.recovery), remote.list())
            val bytes = remote.download(requireNotNull(result.recovery), Long.MAX_VALUE)
            assertEquals(listOf("Keep local"), notes.decode(PasswordEnvelope.decrypt(bytes, next, Long.MAX_VALUE)))
            assertEquals(listOf("Keep local"), notes.snapshot())
            assertEquals(schedule, sync.state.value.schedule)
            assertEquals(ConnectionStatus.VERIFIED, sync.state.value.connection.status)
            assertFalse(sync.passwordResetPending.value)
        }
    }

    @Test fun emptyResetNeedsFreshReviewWhenRemoteChangesAndRejectsAReviewFromAnOldSession() = runBlocking {
        fixture(scope = RetentionScope.MANAGED_DIRECTORY) { sync, notes, remote ->
            val old = "123456".toCharArray()
            val next = "Tq9!wS3r".toCharArray()
            val bytes = PasswordEnvelope.encrypt(notes.encode(listOf("Old backup")), old, Long.MAX_VALUE)
            remote.simulateRemoteChange(bytes)
            val stale = success(sync.reviewPasswordReset())
            remote.simulateRemoteChange(bytes)
            assertEquals(SyncResult.Failure(SyncError.REMOTE_CHANGED), sync.confirmPasswordReset(stale, next, next))
            assertEquals(2, remote.list().size)
            val reviewed = success(sync.reviewPasswordReset())
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                success(sync.disconnect())
                success(sync.connect(activity))
            }
            assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION), sync.confirmPasswordReset(reviewed, next, next))
            assertEquals(2, remote.list().size)
            val fresh = success(sync.reviewPasswordReset())
            assertFalse(fresh.willBackUpLocalData)
            assertNull(success(sync.confirmPasswordReset(fresh, next, next)).recovery)
            assertTrue(remote.list().isEmpty())
            assertTrue(notes.snapshot().isEmpty())
            assertEquals(PasswordStatus.READY, sync.state.value.password)
        }
    }

    @Test fun creationRequiresUnlockWhenRemoteBecomesEncryptedAndOfflineFailureIsRetryable() = runBlocking {
        var offline = false
        fixture(wrapRemote = { remote -> object : BackupRemote by remote {
            override suspend fun list(): List<BackupFile> {
                if (offline) throw SyncException(SyncError.NETWORK)
                return remote.list()
            }
        } }) { sync, notes, remote ->
            val local = listOf("Local edits")
            notes.add(local.single())
            remote.simulateRemoteChange(notes.encode(listOf("Previous plaintext")))
            val schedule = sync.state.value.schedule
            val connection = sync.state.value.connection
            success(sync.checkForChanges())
            val old = "123456".toCharArray()
            val next = "Ta9!kX3z".toCharArray()
            try {
                delay(1100)
                remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Competing backup")), old, Long.MAX_VALUE))
                val backups = remote.list()
                offline = true
                assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.createBackupPassword(next, next))
                assertEquals(PasswordStatus.NOT_CONFIGURED, sync.state.value.password)
                offline = false
                assertEquals(SyncResult.Failure(SyncError.PASSWORD_REQUIRED), sync.createBackupPassword(next, next))
                assertEquals(PasswordStatus.REQUIRED, sync.state.value.password)
                assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.unlockBackupPassword(next))
                assertEquals(PasswordStatus.REQUIRED, sync.state.value.password)
                offline = true
                assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.unlockBackupPassword(old))
                offline = false
                assertFalse(sync.validateNewBackupPassword(old).isValid)
                success(sync.unlockBackupPassword(old))
                assertEquals(PasswordStatus.READY, sync.state.value.password)
                assertEquals(SyncDecision.CONFLICT, success(sync.checkForChanges()).decision)
                assertEquals(local, notes.snapshot())
                assertEquals(schedule, sync.state.value.schedule)
                assertEquals(connection, sync.state.value.connection)
                assertEquals(backups.toSet(), remote.list().toSet())
            } finally {
                old.fill('\u0000')
                next.fill('\u0000')
            }
        }
    }

    @Test fun mandatoryProtectionBlocksPlaintextAndNativeCreationEnforcesRules() = runBlocking {
        fixture { sync, notes, remote ->
            notes.add("Synthetic note")
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.syncNow())
            assertTrue(remote.list().isEmpty())
            assertEquals(PasswordStatus.NOT_CONFIGURED, sync.state.value.password)
            remote.simulateRemoteChange(notes.encode(notes.snapshot()))
            val plaintext = remote.list().single()
            notes.clear()
            val restore = success(sync.previewRestore(plaintext))
            assertTrue(success(sync.restore(restore, RestoreMode.REPLACE)).changed)
            assertEquals(listOf("Synthetic note"), notes.snapshot())
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.manualBackup())
            val valid = "Ta9!kX3z".toCharArray()
            val weak = "Password1!".toCharArray()
            try {
                assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION), sync.unlockBackupPassword(weak))
                assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.setBackupPassword(weak, weak))
                assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.setBackupPassword(valid, weak))
                assertEquals(listOf(plaintext), remote.list())
                delay(1100)
                success(sync.setBackupPassword(valid, valid))
                val archives = success(sync.listBackups())
                assertEquals(2, archives.size)
                assertTrue(plaintext in archives)
                assertTrue(PasswordEnvelope.recognizes(remote.download(archives.first(), Long.MAX_VALUE)))
                success(sync.previewRestore(plaintext))
                assertEquals(SyncResult.Failure(SyncError.PASSWORD_POLICY), sync.changeBackupPassword(valid, weak, weak))
            } finally {
                valid.fill('\u0000')
                weak.fill('\u0000')
            }
        }
    }

    @Test fun legacyShortAndOverMaximumPasswordsUnlockAndRestore() = runBlocking {
        for (legacy in listOf("123456", "this-old-password-is-over-eighteen")) {
            fixture { sync, notes, remote ->
                val password = legacy.toCharArray()
                try {
                    assertFalse(sync.validateNewBackupPassword(password).isValid)
                    val data = listOf("Kept after the policy upgrade")
                    remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(data), password, Long.MAX_VALUE))
                    assertEquals(SyncResult.Failure(SyncError.PASSWORD_REQUIRED), sync.checkForChanges())
                    assertEquals(PasswordStatus.REQUIRED, sync.state.value.password)
                    if (password.size < 8) success(sync.unlockBackupPassword(password))
                    else success(sync.setBackupPassword(password, password))
                    assertEquals(PasswordStatus.READY, sync.state.value.password)
                    val ticket = success(sync.previewRestore(remote.list().single(), password))
                    assertTrue(success(sync.restore(ticket, RestoreMode.REPLACE)).changed)
                    assertEquals(data, notes.snapshot())
                    assertEquals(1, remote.list().size)
                } finally {
                    password.fill('\u0000')
                }
            }
        }
    }

    private suspend fun fixture(scope: RetentionScope = RetentionScope.OWNED_ONLY,
        wrapRemote: (SampleRemote) -> BackupRemote = { it },
        test: suspend (DropboxSync<List<String>>, NotesAdapter, SampleRemote) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "password-policy-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val remote = SampleRemote(app, "$namespace-files")
        val sync = DropboxSync.initializeWithPasswordPolicy(app,
            DropboxSyncConfig("Password policy test", storageNamespace = namespace, managedDirectory = "/sample-notes",
                backupFilePrefix = "Notes", passwordProtectionEnabled = true, retentionScope = scope),
            notes, policy, demonstrationRemote = wrapRemote(remote))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            success(sync.connect(activity))
            try { test(sync, notes, remote) } finally { success(sync.disconnect()) }
        }
    }

    private fun <T> success(result: SyncResult<T>): T = when (result) {
        is SyncResult.Success -> result.value
        is SyncResult.Failure -> throw AssertionError(result.error)
    }
}
