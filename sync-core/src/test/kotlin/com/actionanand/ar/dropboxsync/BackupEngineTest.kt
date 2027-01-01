package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class BackupEngineTest {
    private val config = DropboxSyncConfig("Example", managedDirectory = "/ar-backups", retentionCount = 2, maxBackupBytes = 1024)
    private val adapter = TextAdapter()
    private val remote = LocalRemote()
    private val journal = Journal()
    private var active = true
    private val engine = BackupEngine(config, adapter, remote, journal, Plaintext(), {
        if (!active) throw SyncException(SyncError.SESSION_CHANGED)
    })

    @Test fun completedDownloadEntersVerificationBeforeReportingSuccess() = runBlocking {
        val stages = mutableListOf<SyncStage>()
        val recorded = BackupEngine(config, adapter, remote, journal, Plaintext(), {}) { stages.add(it) }
        adapter.value = "Synthetic backup"
        assertNotNull(recorded.sync(null).uploaded)
        stages.clear()
        val result = recorded.sync(null)
        assertEquals(SyncDecision.CURRENT, result.check.decision)
        val download = stages.indexOf(SyncStage.DOWNLOADING)
        assertTrue(download >= 0)
        assertEquals(SyncStage.VERIFYING, stages[download + 1])
    }

    @Test fun compressedArrayBackupsKeepLogicalIdentityAcrossWriteFlagChanges() = runBlocking {
        val value = "{\"name\":\"தமிழ் 🌿\"}".repeat(500)
        val storedLimit = 1024L
        val compressedConfig = config.copy(maxDecodedBackupBytes = value.encodeToByteArray().size.toLong())
        val compressed = BackupEngine(compressedConfig, adapter, remote, journal, Plaintext(), {})
        adapter.value = value
        val uploaded = assertNotNull(compressed.sync(null).uploaded)
        val payload = remote.download(uploaded, storedLimit)
        assertTrue(BackupCompression.recognizes(payload))
        assertEquals(DropboxContentHash.of(payload), uploaded.contentHash)
        assertEquals(adapter.fingerprint(value), journal.value.baseline)

        val reopened = BackupEngine(compressedConfig.copy(compressionEnabled = false), adapter, remote, journal, Plaintext(), {})
        assertNull(reopened.sync(null).uploaded)
        adapter.value = ""
        assertEquals(value, reopened.preview(uploaded, null).ticket.preview.summary)
        val tooSmall = BackupEngine(compressedConfig.copy(maxDecodedBackupBytes = 32), adapter, remote, journal, Plaintext(), {})
        assertError(SyncError.TOO_LARGE) { tooSmall.preview(uploaded, null) }
        assertEquals(listOf(uploaded), remote.list())
    }

    @Test fun encryptedOnlyArrayRestoresRejectPlaintextBeforeReadingCredentialsOrDecoding() = runBlocking {
        val plain = """{"fixture":"synthetic"}""".encodeToByteArray()
        for (stored in listOf(plain, BackupCompression.compress(plain, 1024))) {
            val file = remote.uploadNew(config.fixedBackupPath, stored)
            assertEquals(plain.decodeToString(), engine.preview(file, null).ticket.preview.summary)
            for (protectWrites in listOf(false, true)) {
                adapter.decodeCalls = 0
                val strict = BackupEngine(config.copy(passwordProtectionEnabled = protectWrites).withEncryptedRestoreRequired(),
                    adapter, remote, journal, Plaintext(), {})
                assertError(SyncError.INVALID_BACKUP) { strict.check(null) { error("Unexpected password prompt") } }
                assertError(SyncError.INVALID_BACKUP) { strict.previewCurrent(file) { error("Unexpected vault access") } }
                assertError(SyncError.INVALID_BACKUP) { strict.previewWithSavedPassword(file) { error("Unexpected vault access") } }
                assertError(SyncError.INVALID_BACKUP) { strict.preview(file, charArrayOf('x')) }
                assertEquals(0, adapter.decodeCalls)
                assertEquals(0, adapter.applyCalls)
            }
            remote.deleteIfCurrent(file)
        }
    }

    @Test fun strictRestoreRejectsAPlaintextReviewPreparedByAPermissiveEngine() = runBlocking {
        adapter.value = "Local synthetic data"
        val initialJournal = journal.value
        val incoming = "Remote synthetic data".encodeToByteArray()
        val strict = BackupEngine(config.withEncryptedRestoreRequired(), adapter, remote, journal, Plaintext(), {})
        for (stored in listOf(incoming, BackupCompression.compress(incoming, 1024))) {
            val file = remote.uploadNew(config.fixedBackupPath, stored)
            val review = engine.preview(file, null)
            assertEquals(file, review.ticket.file)
            assertEquals(incoming.decodeToString(), review.ticket.preview.summary)
            assertError(SyncError.INVALID_BACKUP) { strict.restore(review, RestoreMode.REPLACE) }
            assertEquals(0, adapter.applyCalls)
            assertEquals("Local synthetic data", adapter.value)
            assertEquals(initialJournal, journal.value)
            remote.deleteIfCurrent(file)
        }
    }

    @Test fun strictReviewCanBeAppliedByAnotherStrictEngine() = runBlocking {
        adapter.value = "Local synthetic data"
        val stored = PasswordEnvelope.encrypt("Verified synthetic data".encodeToByteArray(), charArrayOf('z'), 1024)
        val file = remote.uploadNew(config.fixedBackupPath, stored)
        val strictConfig = config.withEncryptedRestoreRequired()
        val reviewer = BackupEngine(strictConfig, adapter, remote, journal, Plaintext(), {})
        val restorer = BackupEngine(strictConfig.copy(), adapter, remote, journal, Plaintext(), {})
        val review = reviewer.previewWithSavedPassword(file) { charArrayOf('z') }

        val withoutProvenance = BackupEngine.PreparedRestore(
            review.ticket, review.localFingerprint, review.files, review.incoming,
        )
        assertError(SyncError.INVALID_BACKUP) { restorer.restore(withoutProvenance, RestoreMode.REPLACE) }
        assertEquals(0, adapter.applyCalls)
        val downloads = remote.downloads

        assertTrue(restorer.restore(review, RestoreMode.REPLACE).changed)
        assertEquals("Verified synthetic data", adapter.value)
        assertEquals(1, adapter.applyCalls)
        assertEquals(downloads, remote.downloads)
    }

    @Test fun encryptedOnlyArrayReviewsAuthenticateHistoricalPasswordsAndAllArdsFormats() = runBlocking {
        val strict = BackupEngine(config.withEncryptedRestoreRequired(), adapter, remote, journal, Plaintext(), {
            if (!active) throw SyncException(SyncError.SESSION_CHANGED)
        })
        val historicalPassword = charArrayOf('z')
        val currentPassword = "Current-synthetic-42".toCharArray()
        val payload = "Authenticated synthetic payload".encodeToByteArray()
        val segmented = java.io.ByteArrayOutputStream().apply {
            StreamingEnvelope.encrypt(payload.inputStream(), payload.size.toLong(), this, historicalPassword, 1024)
        }.toByteArray()
        val versions = listOf(PasswordEnvelope.encrypt(payload, historicalPassword, 1024), segmented,
            PasswordEnvelope.encrypt(payload, historicalPassword, 1024, compressionEnabled = true))
        for (stored in versions) {
            val file = remote.uploadNew(config.fixedBackupPath, stored)
            var prompted: BackupFile? = null
            assertError(SyncError.PASSWORD_REQUIRED) { strict.check(null) { prompted = it } }
            assertEquals(file, prompted)
            val saved = currentPassword.copyOf()
            assertError(SyncError.INCORRECT_PASSWORD_OR_TAMPERED) { strict.previewCurrent(file) { saved } }
            assertTrue(saved.all { it.code == 0 })
            val review = strict.previewCurrent(file, historicalPassword)
            assertEquals(payload.decodeToString(), review.ticket.preview.summary)
            active = false
            assertError(SyncError.SESSION_CHANGED) { strict.restore(review, RestoreMode.REPLACE) }
            active = true
            strict.restore(strict.preview(file, historicalPassword), RestoreMode.REPLACE)
            assertEquals(payload.decodeToString(), adapter.value)
            assertContentEquals(charArrayOf('z'), historicalPassword)
            remote.deleteIfCurrent(file)
        }

        val stored = versions.last()
        val invalid = listOf(
            stored.copyOf(18) to SyncError.INVALID_BACKUP,
            stored.copyOf(stored.size - 1) to SyncError.INVALID_BACKUP,
            stored.copyOf().also { it[8] = 99 } to SyncError.UNSUPPORTED_ENCRYPTION,
            stored.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } to
                SyncError.INCORRECT_PASSWORD_OR_TAMPERED,
        )
        val decodeCount = adapter.decodeCalls
        val applied = adapter.applyCalls
        for ((bytes, error) in invalid) {
            val file = remote.uploadNew(config.fixedBackupPath, bytes)
            assertError(error) { strict.preview(file, historicalPassword) }
            if (error != SyncError.INCORRECT_PASSWORD_OR_TAMPERED) {
                assertError(error) { strict.previewWithSavedPassword(file) { error("Unexpected vault access") } }
            }
            remote.deleteIfCurrent(file)
        }
        assertEquals(decodeCount, adapter.decodeCalls)
        assertEquals(applied, adapter.applyCalls)
    }

    @Test fun encryptedOnlyPolicyPreservesUploadVerificationAndResetOwnership() = runBlocking {
        val strict = BackupEngine(config.copy(retentionScope = RetentionScope.MANAGED_DIRECTORY).withEncryptedRestoreRequired(), adapter, remote, journal, Plaintext(), {})
        adapter.value = "Local synthetic data"
        val uploaded = assertNotNull(strict.sync(null).uploaded)
        assertTrue(BackupCompression.recognizes(remote.download(uploaded, 1024)))
        assertNull(journal.value.pending)
        assertError(SyncError.INVALID_BACKUP) { strict.preview(uploaded, null) }

        val legacy = remote.seed("Legacy managed backup")
        val outside = remote.uploadNew("/unrelated/Backup-archive.backup", "leave intact".encodeToByteArray())
        var review = strict.reviewPasswordReset()
        assertEquals(setOf(uploaded, legacy), review.candidates.toSet())
        val password = "Recovery-synthetic-42".toCharArray()
        val recovered = assertNotNull(strict.resetPassword(review, password) { review = it }.recovery)
        strict.finishPasswordReset(review)
        assertEquals(setOf(outside, recovered), remote.files.keys)
        assertEquals(adapter.value, strict.preview(recovered, password).ticket.preview.summary)
    }

    @Test fun rotationRetryAndPasswordResetUseVerifiedCompressedPayloads() = runBlocking {
        val enabled = config.copy(compressionEnabled = true, passwordProtectionEnabled = true,
            retentionScope = RetentionScope.MANAGED_DIRECTORY)
        val compressed = BackupEngine(enabled, adapter, remote, journal, Plaintext(), {})
        val original = "first password".toCharArray()
        val next = "second password".toCharArray()
        adapter.value = "payload ".repeat(100)
        val first = assertNotNull(compressed.sync(original).uploaded)
        assertError(SyncError.STORAGE) {
            compressed.sync(original, force = true, newPassword = next,
                commitPassword = { throw SyncException(SyncError.STORAGE) })
        }
        val pending = assertNotNull(journal.value.pending)
        assertTrue(pending.verifiedRotation)
        val reopened = BackupEngine(enabled.copy(compressionEnabled = false), adapter, remote, journal, Plaintext(), {})
        var committed = false
        val rotated = assertNotNull(reopened.sync(original, pendingPassword = next, commitPassword = { committed = true }).uploaded)
        assertTrue(committed)
        assertEquals(pending.hash, rotated.contentHash)
        assertTrue(StreamingEnvelope.recognizesCompressed(remote.download(rotated, 1024)))
        assertEquals(adapter.value, reopened.preview(rotated, next).ticket.preview.summary)

        val resetPassword = "third password".toCharArray()
        var review = compressed.reviewPasswordReset()
        assertError(SyncError.NETWORK) {
            remote.failAfterUpload = true
            compressed.resetPassword(review, resetPassword) { review = it }
        }
        assertNotNull(review.attempted)
        assertTrue(first in remote.list())
        remote.failAfterUpload = false
        val reset = assertNotNull(reopened.resetPassword(review, resetPassword) { review = it }.recovery)
        assertTrue(StreamingEnvelope.recognizesCompressed(remote.download(reset, 1024)))
        assertEquals(adapter.value, reopened.preview(reset, resetPassword).ticket.preview.summary)
        reopened.finishPasswordReset(review)
        assertEquals(listOf(reset), remote.list())
    }

    @Test fun emptyLocalAndRemoteAreCurrent() = runBlocking {
        val outcome = engine.sync(null)
        assertEquals(SyncDecision.CURRENT, outcome.check.decision)
        assertNull(outcome.check.remote)
        assertNull(outcome.uploaded)
        assertNull(journal.value.lastSuccessAt)
        assertTrue(remote.files.isEmpty())
    }

    @Test fun singleBackupUsesOneStableFilename() = runBlocking {
        val uncompressed = config.copy(retentionCount = 1, managedDirectory = null, compressionEnabled = false)
        val single = BackupEngine(uncompressed, adapter, remote, journal, Plaintext(), {})
        adapter.value = "first"
        val first = assertNotNull(single.sync(null).uploaded)
        assertEquals("/Backup.backup", first.path)
        adapter.value = "second"
        val second = assertNotNull(single.sync(null).uploaded)
        assertEquals(first.path, second.path)
        assertEquals(first.id, second.id)
        assertNotEquals(first.revision, second.revision)
        assertEquals(listOf(second), remote.list())
        assertEquals("second", remote.download(second, 1024).decodeToString())
    }

    @Test fun singleBackupStaleRevisionCannotOverwrite() = runBlocking {
        val single = BackupEngine(config.copy(retentionCount = 1), adapter, remote, journal, Plaintext(), {})
        adapter.value = "first"
        val first = assertNotNull(single.sync(null).uploaded)
        adapter.value = "local edit"
        remote.beforeReplace = { remote.replaceIfCurrent(first, "peer edit".encodeToByteArray()) }
        assertError(SyncError.REMOTE_CHANGED) { single.sync(null) }
        val actual = remote.list().single()
        assertEquals("peer edit", remote.download(actual, 1024).decodeToString())
    }

    @Test fun omittedOrNonpositiveRetentionNeverDeletesSnapshots() = runBlocking {
        for (count in listOf(null, 0, -1, -9)) {
            val transport = LocalRemote()
            val unlimited = BackupEngine(config.copy(retentionCount = count), adapter, transport, Journal(), Plaintext(), {})
            repeat(5) {
                adapter.value = "version $it"
                assertNotNull(unlimited.sync(null).uploaded)
            }
            assertEquals(5, transport.list().size)
        }
    }

    @Test fun appendAndVerifyBeforeRecordingOwnership() = runBlocking {
        adapter.value = "first"
        val first = assertNotNull(engine.sync(null).uploaded)
        adapter.value = "second"
        val second = assertNotNull(engine.sync(null).uploaded)
        assertNotEquals(first.path, second.path)
        assertEquals(listOf(first, second), journal.value.owned)
        assertNull(journal.value.pending)
    }

    @Test fun unrelatedRemoteDataRequiresExplicitConflictChoice() = runBlocking {
        adapter.value = "local"
        val file = remote.seed("remote")
        val check = engine.sync(null).check
        assertEquals(SyncDecision.CONFLICT, check.decision)
        assertEquals(listOf(file), remote.list())
        assertNotNull(engine.sync(null, chooseLocal = requireNotNull(check.conflict)).uploaded)
        assertTrue(file in remote.list())
    }

    @Test fun emptyLocalOffersRestoreWithoutWriting() = runBlocking {
        remote.seed("remote")
        assertEquals(SyncDecision.RESTORE_AVAILABLE, engine.sync(null).check.decision)
        assertEquals("", adapter.value)
    }

    @Test fun keepLocalRequiresReviewOfTheCurrentLocalFingerprint() = runBlocking {
        adapter.value = "local"
        remote.seed("remote")
        val conflict = assertNotNull(engine.check(null).conflict)
        adapter.value = "a later edit"
        assertError(SyncError.LOCAL_CHANGED) { engine.sync(null, chooseLocal = conflict) }
        assertEquals(1, remote.files.size)
    }

    @Test fun concurrentUploadPreservesBothImmutableSnapshots() = runBlocking {
        adapter.value = "local"
        remote.concurrentUpload = true
        assertError(SyncError.REMOTE_CHANGED) { engine.sync(null) }
        assertEquals(2, remote.files.size)
        assertNull(journal.value.baseline)
        assertTrue(journal.value.owned.isEmpty())
        assertEquals(SyncDecision.CONFLICT, engine.sync(null).check.decision)
        assertEquals(SyncDecision.CONFLICT, engine.sync(null).check.decision)
    }

    @Test fun localEditDuringUploadRemainsPending() = runBlocking {
        adapter.value = "initial"
        remote.afterUpload = { adapter.value = "edited" }
        val result = engine.sync(null)
        assertNotNull(result.uploaded)
        assertEquals(SyncDecision.UPLOAD, result.check.decision)
        assertEquals(1, remote.files.size)
    }

    @Test fun newestOwnUploadCannotHideAnotherDevicesSnapshotAfterRecreation() = runBlocking {
        adapter.value = "local"
        remote.concurrentBefore = true
        assertError(SyncError.REMOTE_CHANGED) { engine.sync(null) }
        val reopened = BackupEngine(config, adapter, remote, journal, Plaintext(), {})
        val review = reopened.sync(null).check
        assertEquals(SyncDecision.CONFLICT, review.decision)
        assertEquals(SyncDecision.CONFLICT, reopened.sync(null).check.decision)
        assertNotNull(reopened.sync(null, chooseLocal = requireNotNull(review.conflict)).uploaded)
        assertEquals(3, remote.files.size)
    }

    @Test fun verifiedRotationResumesAfterVaultWriteFailure() = runBlocking {
        adapter.value = "local"
        val next = "new password".toCharArray()
        assertError(SyncError.STORAGE) {
            engine.sync(null, force = true, newPassword = next,
                commitPassword = { throw SyncException(SyncError.STORAGE) })
        }
        assertTrue(requireNotNull(journal.value.pending).verifiedRotation)
        val reopened = BackupEngine(config, adapter, remote, journal, Plaintext(), {})
        var committed = false
        val result = reopened.sync(null, pendingPassword = next, commitPassword = { committed = true })
        assertTrue(committed)
        assertNotNull(result.uploaded)
        assertEquals(1, remote.files.size)
        assertNull(journal.value.pending)
    }

    @Test fun replacingWithCompetingBackupPublishesTheResolvedHead() = runBlocking {
        verifyRestorePublishesResolution(RestoreMode.REPLACE, "other device")
    }

    @Test fun mergingWithCompetingBackupPublishesTheResolvedHead() = runBlocking {
        verifyRestorePublishesResolution(RestoreMode.MERGE, "local+other device")
    }

    @Test fun newRemoteChangeInvalidatesTheReviewedRestoreBeforeSync() = runBlocking {
        adapter.value = "local"
        remote.concurrentBefore = true
        assertError(SyncError.REMOTE_CHANGED) { engine.sync(null) }
        val competing = requireNotNull(engine.check(null).remote)
        assertTrue(engine.restore(engine.preview(competing, null), RestoreMode.REPLACE).changed)
        remote.seed("a newer competing edit")
        val files = remote.list()
        assertEquals(SyncDecision.CONFLICT, engine.sync(null).check.decision)
        assertEquals(files, remote.list())
    }

    private suspend fun verifyRestorePublishesResolution(mode: RestoreMode, expected: String) {
        adapter.value = "first owned backup"
        assertNotNull(engine.sync(null).uploaded)
        adapter.value = "second owned backup"
        assertNotNull(engine.sync(null).uploaded)
        adapter.value = "local"
        remote.concurrentBefore = true
        assertError(SyncError.REMOTE_CHANGED) { engine.sync(null) }
        val before = remote.list()
        val competing = requireNotNull(engine.check(null).remote)
        assertTrue(engine.restore(engine.preview(competing, null), mode).changed)
        assertEquals(before, remote.list())
        val reopened = BackupEngine(config, adapter, remote, journal, Plaintext(), {})
        assertNotNull(reopened.sync(null).uploaded)
        assertTrue(remote.list().containsAll(before))
        assertEquals(before.size + 1, remote.list().size)
        val peer = TextAdapter()
        val peerEngine = BackupEngine(config, peer, remote, Journal(), Plaintext(), {})
        val head = requireNotNull(peerEngine.check(null).remote)
        peerEngine.restore(peerEngine.preview(head, null), RestoreMode.REPLACE)
        assertEquals(expected, peer.value)
        assertEquals(SyncDecision.CURRENT, reopened.sync(null).check.decision)
    }

    @Test fun currentComparisonRechecksTheLocalSnapshot() = runBlocking {
        adapter.value = "equal"
        remote.seed("equal")
        remote.afterDownload = { adapter.value = "edit during comparison" }
        assertEquals(SyncDecision.UPLOAD, engine.sync(null).check.decision)
        assertNull(journal.value.lastSuccessAt)
    }

    @Test fun rotationRecoversReceiptAfterVerificationWasInterrupted() = runBlocking {
        adapter.value = "local"
        val next = "new password".toCharArray()
        remote.failDownload = true
        assertError(SyncError.NETWORK) {
            engine.sync(null, force = true, newPassword = next, commitPassword = { error("Premature commit") })
        }
        assertTrue(requireNotNull(journal.value.pending).rotation)
        assertNotNull(journal.value.pending?.receipt)
        remote.failDownload = false
        var committed = false
        engine.sync(null, pendingPassword = next, commitPassword = { committed = true })
        assertTrue(committed)
        assertEquals(1, remote.files.size)
    }

    @Test fun emptyDeviceRestoreIsCurrentAndDoesNotUpload() = runBlocking {
        val cloud = remote.seed("two records")
        val offer = engine.sync(null).check
        assertEquals(SyncDecision.RESTORE_AVAILABLE, offer.decision)
        val report = engine.restore(engine.preview(cloud, null), RestoreMode.REPLACE)
        assertTrue(report.changed)
        assertFalse(report.localChangesPending)
        assertTrue(report.syncBaselineRecorded == true)
        assertEquals(SyncDecision.CURRENT, engine.sync(null).check.decision)
        assertEquals(listOf(cloud), remote.list())
    }

    @Test fun restoreChecksLocalFingerprintInsideTransaction() = runBlocking {
        val file = remote.seed("incoming")
        val preview = engine.preview(file, null)
        adapter.value = "another local edit"
        assertError(SyncError.LOCAL_CHANGED) { engine.restore(preview, RestoreMode.REPLACE) }
        assertEquals("another local edit", adapter.value)
    }

    @Test fun restoreRechecksRemoteListing() = runBlocking {
        val file = remote.seed("incoming")
        val preview = engine.preview(file, null)
        remote.seed("another device")
        assertError(SyncError.REMOTE_CHANGED) { engine.restore(preview, RestoreMode.REPLACE) }
        assertEquals("", adapter.value)
    }

    @Test fun explicitMergeUsesAdapter() = runBlocking {
        adapter.value = "local"
        val preview = engine.preview(remote.seed("remote"), null)
        assertTrue(engine.restore(preview, RestoreMode.MERGE).changed)
        assertEquals("local+remote", adapter.value)
    }

    @Test fun cancelledSessionCannotWriteNewBackup() = runBlocking {
        adapter.value = "local"
        active = false
        assertError(SyncError.SESSION_CHANGED) { engine.sync(null) }
        assertTrue(remote.files.isEmpty())
    }

    @Test fun corruptRemoteNeverLooksEmpty() = runBlocking {
        adapter.value = "local"
        val file = remote.seed("remote")
        remote.files[file] = "tampered".toByteArray()
        assertError(SyncError.INVALID_BACKUP) { engine.sync(null) }
        assertEquals(1, remote.files.size)
    }

    @Test fun oversizedRemoteIsRejectedBeforeDownload() = runBlocking {
        remote.seed("a".repeat(1025))
        assertError(SyncError.TOO_LARGE) { engine.sync(null) }
        assertEquals(0, remote.downloads)
    }

    @Test fun unchangedSyncNeverDeletesEvenWhenManagedFolderExceedsRetention() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..15).map { remote.seed("version $it") }
        adapter.value = "version 15"
        // A separate app-root manual export and a nonmatching file are not cleanup candidates.
        val manual = remote.uploadNew("/Backup-manual.backup", "manual".encodeToByteArray())
        val other = remote.uploadNew("/ar-backups/other.txt", "other".encodeToByteArray())
        // The production provider lists only matching managed direct children.
        remote.hideFromListing = setOf(manual, other)
        val result = managed.sync(null)
        assertNull(result.uploaded)
        assertNull(result.cleanupWarning)
        assertEquals(old.toSet(), remote.list().toSet())
        assertTrue(manual in remote.files)
        assertTrue(other in remote.files)
    }

    @Test fun managedRetentionRunsAfterVerifiedUpload() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..5).map { remote.seed("version $it") }
        adapter.value = "version 5"
        managed.sync(null)
        adapter.value = "new local version"
        val uploaded = assertNotNull(managed.sync(null).uploaded)
        assertEquals(setOf(old[3], old[4], uploaded), remote.list().toSet())
    }

    @Test fun retentionPreservesEveryBackupTiedAtCutoff() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val oldest = remote.seed("oldest")
        val tied = (1..3).map { index ->
            val original = remote.seed("tied $index")
            val updated = original.copy(modifiedAtMillis = 10)
            remote.files[updated] = requireNotNull(remote.files.remove(original))
            updated
        }
        remote.counter = 20
        val head = remote.seed("latest")
        adapter.value = "latest"
        assertNull(managed.sync(null).uploaded)
        adapter.value = "new version"
        val uploaded = assertNotNull(managed.sync(null).uploaded)
        assertEquals((tied + head + uploaded).toSet(), remote.list().toSet())
        assertFalse(oldest in remote.files)
    }

    @Test fun managedRetentionPreservesAllWhenRetainedBackupCannotBeVerified() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..5).map { remote.seed("version $it") }
        // Corrupt the second newest retained payload without changing its metadata.
        remote.files[old[3]] = "tampered".encodeToByteArray()
        adapter.value = "version 5"
        assertNull(managed.sync(null).uploaded)
        adapter.value = "new local version"
        val result = managed.sync(null)
        assertEquals(SyncError.INVALID_BACKUP, result.cleanupWarning)
        assertEquals((old + assertNotNull(result.uploaded)).toSet(), remote.list().toSet())
    }

    @Test fun managedRetentionDoesNotDeleteDuringUnresolvedConflict() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..5).map { remote.seed("version $it") }
        adapter.value = "unrelated local data"
        assertEquals(SyncDecision.CONFLICT, managed.sync(null).check.decision)
        assertEquals(old.toSet(), remote.list().toSet())
    }

    @Test fun managedRetentionCleansAfterExplicitOrdinaryConflictResolution() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..5).map { remote.seed("version $it") }
        adapter.value = "keep my local data"
        val conflict = assertNotNull(managed.check(null).conflict)
        val result = managed.sync(null, chooseLocal = conflict)
        assertNull(result.cleanupWarning)
        assertEquals(setOf(old[3], old[4], assertNotNull(result.uploaded)), remote.list().toSet())
    }

    @Test fun corruptOldCandidateIsPreservedWithoutBlockingOtherOldBackups() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..6).map { remote.seed("version $it") }
        remote.files[old[0]] = "tampered".encodeToByteArray()
        adapter.value = "version 6"
        assertNull(managed.sync(null).uploaded)
        adapter.value = "new local version"
        val result = managed.sync(null)
        assertEquals(SyncError.INVALID_BACKUP, result.cleanupWarning)
        assertEquals((listOf(old[0]) + old.takeLast(2) + assertNotNull(result.uploaded)).toSet(), remote.list().toSet())
    }

    @Test fun managedScopeWithUnlimitedRetentionDoesNotDelete() = runBlocking {
        val managed = BackupEngine(config.copy(retentionCount = 0, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            adapter, remote, journal, Plaintext(), {})
        val old = (1..5).map { remote.seed("version $it") }
        adapter.value = "version 5"
        managed.sync(null)
        assertEquals(old.toSet(), remote.list().toSet())
    }

    @Test fun unknownBackupSurvivesRetention() = runBlocking {
        val unknown = remote.seed("cloud")
        adapter.value = "cloud"
        engine.sync(null)
        repeat(4) {
            adapter.value = "local " + it
            engine.sync(null)
        }
        assertTrue(unknown in remote.list())
        assertEquals(3, remote.files.size)
    }

    @Test fun interruptedVerificationResumesOriginalReceipt() = runBlocking {
        adapter.value = "local"
        remote.failDownload = true
        assertError(SyncError.NETWORK) { engine.sync(null) }
        val receipt = assertNotNull(journal.value.pending?.receipt)
        remote.failDownload = false
        val outcome = engine.sync(null)
        assertNull(outcome.uploaded)
        assertEquals(listOf(receipt), journal.value.owned)
        assertEquals(1, remote.files.size)
    }

    @Test fun responseLostAfterCommitRecoversWithoutClaimingOwnership() = runBlocking {
        adapter.value = "local"
        remote.failAfterUpload = true
        assertError(SyncError.NETWORK) { engine.sync(null) }
        assertNull(journal.value.pending?.receipt)
        remote.failAfterUpload = false
        assertNull(engine.sync(null).uploaded)
        assertTrue(journal.value.owned.isEmpty())
        assertNull(journal.value.pending)
        assertEquals(1, remote.files.size)
    }

    @Test fun missingReceiptTargetBlocksNewUploadUntilExplicitAbandon() = runBlocking {
        adapter.value = "local"
        remote.failBeforeUpload = true
        assertError(SyncError.NETWORK) { engine.sync(null) }
        remote.failBeforeUpload = false
        assertError(SyncError.PENDING_UPLOAD) { engine.sync(null) }
        engine.abandonPendingUpload()
        assertNotNull(engine.sync(null).uploaded)
        Unit
    }

    @Test fun undecryptableBackupNeverPermitsAppend() = runBlocking {
        val protectedEngine = BackupEngine(config, adapter, remote, journal, object : BackupProtection {
            override fun encrypted(bytes: ByteArray) = true
            override fun encode(bytes: ByteArray, password: CharArray?) = bytes
            override fun decode(bytes: ByteArray, password: CharArray?): ByteArray =
                throw SyncException(SyncError.INCORRECT_PASSWORD_OR_TAMPERED)
        }, {})
        adapter.value = "local"
        remote.seed("remote")
        assertError(SyncError.INCORRECT_PASSWORD_OR_TAMPERED) { protectedEngine.sync("old password".toCharArray()) }
        assertEquals(1, remote.files.size)
    }

    private suspend fun assertError(expected: SyncError, block: suspend () -> Unit) {
        val error = assertFailsWith<SyncException> { block() }
        assertEquals(expected, error.error)
    }

    private val resetPassword = "replacement".toCharArray()
    private fun resetEngine(scope: RetentionScope = RetentionScope.MANAGED_DIRECTORY, count: Int = 2) =
        BackupEngine(config.copy(retentionScope = scope, retentionCount = count), adapter, remote, journal,
            object : BackupProtection {
                override fun encrypted(bytes: ByteArray) = bytes.decodeToString().startsWith("protected:")
                override fun encode(bytes: ByteArray, password: CharArray?) =
                    if (password == null) bytes else ("protected:" + password.concatToString() + ":" + bytes.decodeToString()).encodeToByteArray()
                override fun decode(bytes: ByteArray, password: CharArray?): ByteArray {
                    if (!encrypted(bytes)) return bytes
                    if (password == null) throw SyncException(SyncError.PASSWORD_REQUIRED)
                    val prefix = "protected:" + password.concatToString() + ":"
                    if (!bytes.decodeToString().startsWith(prefix)) throw SyncException(SyncError.INCORRECT_PASSWORD_OR_TAMPERED)
                    return bytes.decodeToString().removePrefix(prefix).encodeToByteArray()
                }
            }, { if (!active) throw SyncException(SyncError.SESSION_CHANGED) })

    @Test fun resetProtectsRecoveryAndResumesAfterUploadAndDeletionResponsesAreLost() = runBlocking {
        val fixed = remote.uploadNew(config.fixedBackupPath, "protected:old:archive".encodeToByteArray())
        val second = remote.seed("protected:old:second")
        val unrelated = remote.uploadNew("/ar-backups/unrelated.txt", "leave".encodeToByteArray())
        val outside = remote.uploadNew("/elsewhere/Backup-archive.backup", "leave".encodeToByteArray())
        adapter.value = "local data"
        var state = resetEngine(count = 1).reviewPasswordReset()
        assertEquals(setOf(fixed, second), state.candidates.toSet())
        remote.failAfterUpload = true
        assertError(SyncError.NETWORK) { resetEngine(count = 1).resetPassword(state, resetPassword) { state = it } }
        assertTrue(setOf(fixed, second).all { it in remote.files })
        assertNotNull(state.attempted)
        assertNull(state.recovery)
        remote.failAfterUpload = false
        remote.failAfterDelete = true
        assertError(SyncError.NETWORK) { resetEngine(count = 1).resetPassword(state, resetPassword) { state = it } }
        val recovery = assertNotNull(state.recovery)
        assertNotEquals(config.fixedBackupPath, recovery.path)
        assertEquals(fixed, state.deleting)
        assertFalse(fixed in remote.files)
        assertTrue(recovery in remote.files)
        remote.failAfterDelete = false
        assertEquals(recovery, resetEngine(count = 1).resetPassword(state, resetPassword) { state = it }.recovery)
        assertEquals(listOf(fixed, second), state.verifiedDeletions)
        resetEngine(count = 1).finishPasswordReset(state)
        assertEquals(setOf(recovery, unrelated, outside), remote.files.keys)
        assertEquals(listOf(recovery), journal.value.owned)
        assertEquals(adapter.fingerprint("local data"), journal.value.baseline)
        assertEquals("local data", adapter.value)
    }

    @Test fun resetStopsForChangedRevisionAndCanUseANewReviewWithoutDeletingThatRevisionEarly() = runBlocking {
        val original = remote.seed("protected:old:archive")
        adapter.value = "local data"
        val reset = resetEngine()
        var state = reset.reviewPasswordReset()
        val changed = remote.replaceIfCurrent(original, "protected:old:updated".encodeToByteArray())
        assertError(SyncError.REMOTE_CHANGED) { reset.resetPassword(state, resetPassword) { state = it } }
        assertEquals(setOf(changed), remote.files.keys)
        state = reset.reviewPasswordReset(state)
        val newRecovery = assertNotNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        assertEquals(setOf(newRecovery), remote.files.keys)
    }

    @Test fun resetWithNoLocalDataDeletesOnlyReviewedHistoryAndPreservesTheDatabase() = runBlocking {
        val target = remote.seed("protected:old:archive")
        val unrelated = remote.uploadNew("/ar-backups/other.txt", "outside scope".encodeToByteArray())
        val reset = resetEngine()
        var state = reset.reviewPasswordReset()
        assertTrue(state.emptyLocal)
        assertEquals(listOf(target), state.candidates)
        assertNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        reset.finishPasswordReset(state)
        assertEquals(setOf(unrelated), remote.files.keys)
        assertNull(journal.value.baseline)
        assertEquals("", adapter.value)
    }

    @Test fun resetWithReplacedRecoveryRequiresANewReviewAndVerifiesADifferentRecoveryBeforeDeleting() = runBlocking {
        val old = remote.seed("protected:old:archive")
        adapter.value = "local data"
        val reset = resetEngine()
        var state = reset.reviewPasswordReset()
        var recovery: BackupFile? = null
        assertError(SyncError.SESSION_CHANGED) {
            reset.resetPassword(state, resetPassword) {
                state = it
                recovery = it.recovery
                if (recovery != null) throw SyncException(SyncError.SESSION_CHANGED)
            }
        }
        val replaced = remote.replaceIfCurrent(assertNotNull(recovery), "protected:other:updated".encodeToByteArray())
        assertError(SyncError.REMOTE_CHANGED) { reset.resetPassword(state, resetPassword) { state = it } }
        assertEquals(setOf(old, replaced), remote.files.keys)
        val priorPath = state.recoveryPath
        state = reset.reviewPasswordReset(state)
        assertNotEquals(priorPath, state.recoveryPath)
        assertEquals(setOf(old, replaced), state.candidates.toSet())
        val fresh = reset.resetPassword(state, resetPassword) { state = it }.recovery
        assertEquals(listOf(fresh), remote.files.keys.toList())
    }

    @Test fun resetHonorsOwnedOnlyAndExistingPendingWork() = runBlocking {
        val owned = remote.seed("protected:old:owned")
        val otherDevice = remote.seed("protected:old:foreign")
        journal.value = JournalState(owned = listOf(owned))
        val reset = resetEngine(RetentionScope.OWNED_ONLY)
        assertError(SyncError.INVALID_SELECTION) { reset.reviewPasswordReset() }
        adapter.value = "local data"
        var state = reset.reviewPasswordReset()
        assertEquals(listOf(owned), state.candidates)
        val recovery = assertNotNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        assertEquals(setOf(otherDevice, recovery), remote.files.keys)
        val pending = PendingBackup("/ar-backups/unconfirmed.backup", "hash", 10, "fingerprint", listOf(otherDevice))
        journal.value = journal.value.copy(pending = pending)
        assertError(SyncError.PENDING_UPLOAD) { reset.reviewPasswordReset() }
        assertEquals(pending, journal.value.pending)
    }

    @Test fun resetOnAnEmptyCloudOnlyUploadsWhenLocalDataExists() = runBlocking {
        val reset = resetEngine(RetentionScope.OWNED_ONLY)
        var state = reset.reviewPasswordReset()
        assertTrue(state.emptyLocal)
        assertNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        reset.finishPasswordReset(state)
        assertTrue(remote.files.isEmpty())

        adapter.value = "local data"
        state = reset.reviewPasswordReset()
        assertFalse(state.emptyLocal)
        assertTrue(state.candidates.isEmpty())
        val recovery = assertNotNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        reset.finishPasswordReset(state)
        assertEquals(listOf(recovery), remote.list())
        assertEquals("local data", reset.preview(recovery, resetPassword).ticket.preview.summary)
        assertEquals("local data", adapter.value)
    }

    @Test fun aNonemptyListingOutsideTheOwnershipOrFilenameScopeCannotStartAnEmptyCloudReset() = runBlocking {
        val outside = remote.uploadNew("/other/Backup-archive.backup", "outside".encodeToByteArray())
        assertError(SyncError.INVALID_SELECTION) { resetEngine().reviewPasswordReset() }
        val unowned = remote.seed("protected:old:foreign")
        for (local in listOf("", "fresh local data")) {
            adapter.value = local
            assertError(SyncError.INVALID_SELECTION) { resetEngine(RetentionScope.OWNED_ONLY).reviewPasswordReset() }
        }
        assertEquals(setOf(outside, unowned), remote.files.keys)
    }

    @Test fun resetClearsOnlyMarkersForVerifiedDeletionsAndStillReportsUnresolvedConflicts() = runBlocking {
        val deleted = remote.seed("protected:old:owned")
        val retained = remote.seed("protected:old:foreign")
        val unresolved = setOf(retained.id, "path:${retained.path.lowercase()}", "missing-id", "path:/ar-backups/missing")
        journal.value = JournalState(owned = listOf(deleted),
            contestedUploads = unresolved + deleted.id + "path:${deleted.path.lowercase()}")
        adapter.value = "local data"
        val reset = resetEngine(RetentionScope.OWNED_ONLY)
        var state = reset.reviewPasswordReset()
        val recovery = assertNotNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        reset.finishPasswordReset(state)
        assertEquals(setOf(retained, recovery), remote.files.keys)
        assertEquals(unresolved, journal.value.contestedUploads)
        assertEquals(SyncDecision.CONFLICT, reset.check(resetPassword).decision)
    }

    @Test fun renewedReviewPreservesDeletionEvidenceButKeepsAMarkerForAReusedPath() = runBlocking {
        val deleted = remote.seed("protected:old:owned")
        val pathMarker = "path:${deleted.path.lowercase()}"
        journal.value = JournalState(owned = listOf(deleted), contestedUploads = setOf(deleted.id, pathMarker))
        adapter.value = "local data"
        val reset = resetEngine(RetentionScope.OWNED_ONLY)
        var state = reset.reviewPasswordReset()
        reset.resetPassword(state, resetPassword) { state = it }
        val replacement = remote.uploadNew(deleted.path.uppercase(), "protected:old:new file".encodeToByteArray())
        assertError(SyncError.REMOTE_CHANGED) { reset.resetPassword(state, resetPassword) { state = it } }
        state = reset.reviewPasswordReset(state)
        assertEquals(listOf(deleted), state.verifiedDeletions)
        val recovery = assertNotNull(reset.resetPassword(state, resetPassword) { state = it }.recovery)
        reset.finishPasswordReset(state)
        assertEquals(setOf(replacement, recovery), remote.files.keys)
        assertEquals(setOf(pathMarker), journal.value.contestedUploads)
    }

    private class Journal : SyncJournal {
        var value = JournalState()
        override fun read() = value
        override fun write(state: JournalState) { value = state }
    }

    private class Plaintext : BackupProtection {
        override fun encrypted(bytes: ByteArray) = false
        override fun encode(bytes: ByteArray, password: CharArray?) = bytes
        override fun decode(bytes: ByteArray, password: CharArray?) = bytes
    }

    private class TextAdapter : BackupDataAdapter<String> {
        var value = ""
        var decodeCalls = 0
        var applyCalls = 0
        override suspend fun snapshot() = value
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray): String {
            decodeCalls++
            return bytes.decodeToString(throwOnInvalidSequence = true)
        }
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = DropboxContentHash.of(encode(data))
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = RestorePreview(incoming, canMerge = true)
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard): RestoreReport {
            guard.check(fingerprint(value))
            applyCalls++
            val next = if (mode == RestoreMode.REPLACE) incoming else value + "+" + incoming
            val changed = next != value
            value = next
            return RestoreReport(changed, "Restored")
        }
    }

    private class LocalRemote : BackupRemote {
        var downloads = 0
        var failDownload = false
        var failAfterUpload = false
        var failBeforeUpload = false
        var failAfterDelete = false
        var concurrentUpload = false
        var concurrentBefore = false
        var afterUpload: () -> Unit = {}
        var beforeReplace: suspend () -> Unit = {}
        var afterDownload: () -> Unit = {}
        val files = linkedMapOf<BackupFile, ByteArray>()
        var counter = 0L

        var hideFromListing: Set<BackupFile> = emptySet()
        override suspend fun list() = files.keys.filterNot { it in hideFromListing }
        override suspend fun download(file: BackupFile, limit: Long): ByteArray {
            downloads++
            if (failDownload) throw SyncException(SyncError.NETWORK)
            afterDownload()
            return files.getValue(file)
        }

        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile {
            if (failBeforeUpload) throw SyncException(SyncError.NETWORK)
            if (concurrentBefore) {
                concurrentBefore = false
                seed("other device")
            }
            counter++
            val file = BackupFile("id:$counter", "rev$counter", path, bytes.size.toLong(), DropboxContentHash.of(bytes), counter)
            files[file] = bytes
            if (concurrentUpload) {
                concurrentUpload = false
                seed("other device")
            }
            if (failAfterUpload) throw SyncException(SyncError.NETWORK)
            afterUpload()
            return file
        }

        override suspend fun replaceIfCurrent(file: BackupFile, bytes: ByteArray): BackupFile {
            val hook = beforeReplace
            beforeReplace = {}
            hook()
            if (!files.containsKey(file)) throw SyncException(SyncError.REMOTE_CHANGED)
            counter++
            val updated = file.copy(revision = "rev$counter", size = bytes.size.toLong(),
                contentHash = DropboxContentHash.of(bytes), modifiedAtMillis = counter)
            files.remove(file)
            files[updated] = bytes
            return updated
        }

        override suspend fun deleteIfCurrent(file: BackupFile) {
            check(files.remove(file) != null)
            if (failAfterDelete) throw SyncException(SyncError.NETWORK)
        }
        suspend fun seed(value: String) = uploadNew("/ar-backups/Backup-other-${counter + 1}.backup", value.toByteArray())
    }
}
