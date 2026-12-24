package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class NormalUploadRecoveryTest {
    @Test fun plaintextArrayAndEncryptedArrayAndFileBackupsRetryExactStoredBytes() = runBlocking {
        for ((file, protected) in listOf(false to false, false to true, true to true)) {
            fixture(file, protected) { f ->
                val pending = f.firstTransfer()
                val saved = f.retained()
                val bytes = saved.readBytes()
                assertArrayEquals(f.remote.uploadBodies.single(), bytes)
                assertEquals(pending.hash, DropboxContentHash.of(bytes))
                if (protected) assertTrue(PasswordEnvelope.recognizes(bytes)) else assertTrue(BackupCompression.recognizes(bytes))
                assertTrue(f.work.listFiles().orEmpty().isEmpty())

                f.remote.failBeforeCommit = false
                assertNotNull(f.engine().sync(f.password).uploaded)
                assertEquals(2, f.remote.uploadBodies.size)
                assertArrayEquals(bytes, f.remote.uploadBodies.last())
                assertEquals(0, f.remote.sessionCalls)
                f.assertClean()
            }
        }
    }

    @Test fun ambiguousFixedNameCommitAndReplacementAreReconciledWithoutDuplicateWrites() = runBlocking {
        fixture(file = true, fixed = true) { f ->
            f.remote.loseCommitResponse = true
            expect(SyncError.NETWORK) { f.engine().sync(null) }
            assertEquals(1, f.remote.files.size)
            val first = f.remote.files.values.single()
            f.remote.loseCommitResponse = false
            f.engine().apply { mayResumePendingUpload = { false } }.sync(null)
            assertEquals(1, f.remote.uploadBodies.size)
            f.assertClean()

            f.value = "replacement data"
            val pending = f.firstTransfer()
            val replacement = f.remote.uploadArguments.last()
            assertEquals(first.metadata.getString("path_lower"), replacement.getString("path"))
            assertEquals(first.metadata.getString("rev"), replacement.getJSONObject("mode").getString("update"))
            assertFalse(replacement.getBoolean("autorename"))
            assertTrue(replacement.getBoolean("strict_conflict"))
            assertEquals(first.metadata.getString("rev"), pending.previous.single().revision)
            assertSame(first, f.remote.files.values.single())
            f.remote.failBeforeCommit = false
            f.engine().sync(null)
            assertArrayEquals(f.remote.uploadBodies[1], f.remote.uploadBodies[2])
            assertEquals(1, f.remote.files.size)
            f.assertClean()
        }
    }

    @Test fun changedSnapshotChangedHeadAndDeliberatePausePreventRetransmission() = runBlocking {
        fixture { f ->
            val original = f.value
            val pending = f.firstTransfer()
            f.remote.failBeforeCommit = false
            f.value = "different local content"
            expect(SyncError.LOCAL_CHANGED) { f.engine().sync(null) }
            f.value = original
            val external = f.remote.seed("/Backup-9-fixture.backup", "External".encodeToByteArray())
            expect(SyncError.REMOTE_CHANGED) { f.engine().sync(null) }
            f.remote.files.clear()
            val independent = f.engine().apply { mayResumePendingUpload = { false } }
            expect(SyncError.PENDING_UPLOAD) { independent.sync(null) }
            assertEquals(pending, f.journal.read().pending)
            assertEquals(1, f.remote.uploadBodies.size)

            // Explicit abandonment removes only the retained local source.
            f.remote.files[external.metadata.getString("path_lower")] = external
            independent.abandonPendingUpload()
            f.assertClean()
            assertEquals(1, f.remote.files.size)
        }
    }

    @Test fun corruptPreparedBytesFailBeforeNetworkAndAbandonmentRemovesThem() = runBlocking {
        fixture { f ->
            f.firstTransfer()
            val file = f.retained()
            file.writeBytes(file.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })
            expect(SyncError.INVALID_BACKUP) { f.engine().sync(null) }
            assertEquals(1, f.remote.uploadBodies.size)
            f.engine().abandonPendingUpload()
            f.assertClean()
        }
    }

    @Test fun cancellationAtTheUploadBoundaryDoesNotOrphanARetainedPayload() = runBlocking {
        fixture(file = true, protected = true) { f ->
            val cancelled = f.engine { stage ->
                if (stage == SyncStage.UPLOADING) {
                    assertTrue(f.retained().isFile)
                    throw SyncException(SyncError.AUTHORIZATION_CANCELLED)
                }
            }
            expect(SyncError.AUTHORIZATION_CANCELLED) { cancelled.sync(f.password) }
            assertTrue(f.remote.uploadBodies.isEmpty())
            f.assertClean()
            assertNotNull(f.engine().sync(f.password).uploaded)
            assertEquals(1, f.remote.uploadBodies.size)
        }
    }

    @Test fun storageFailureAndInterruptedPreparationDoNotLeaveAnUnrecoverableReceipt() = runBlocking {
        fixture(file = true, protected = true) { f ->
            f.recovery.parentFile!!.mkdirs()
            f.recovery.writeText("blocks the recovery directory")
            expect(SyncError.STORAGE) { f.engine().sync(f.password) }
            assertNull(f.journal.read().pending)
            assertTrue(f.work.listFiles().orEmpty().isEmpty())
            assertTrue(f.recovery.delete())
            assertTrue(f.recovery.mkdirs())
            f.work.mkdirs()
            File(f.work, "ar-sync-interrupted.work").writeText("interrupted codec fixture")

            val tooLarge = f.recovery.usableSpace + 64L * 1024 * 1024
            expect(SyncError.STORAGE) {
                f.transport().retainPending(PendingBackup("/Backup-space.backup", "size", tooLarge, "unused", emptyList()),
                    byteArrayOf().inputStream())
            }
            val cancellation = CancellationException("Interrupted preparation")
            val source = object : InputStream() {
                override fun read(): Int = throw cancellation
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int = throw cancellation
            }
            try {
                f.transport().retainPending(PendingBackup("/Backup-interrupt.backup", "partial", 10, "unused", emptyList()), source)
                fail("Expected cancellation")
            } catch (error: CancellationException) {
                assertSame(cancellation, error)
            }
            f.assertClean()
            assertTrue(f.remote.uploadBodies.isEmpty())
            assertTrue(f.work.listFiles().orEmpty().isEmpty())
        }
    }

    private suspend fun expect(error: SyncError, action: suspend () -> Unit) {
        try {
            action()
            fail("Expected $error")
        } catch (failure: SyncException) {
            assertEquals(error, failure.error)
        }
    }

    private suspend fun fixture(file: Boolean = false, protected: Boolean = false, fixed: Boolean = false,
        action: suspend (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "normal-recovery-${UUID.randomUUID()}").apply { mkdirs() }
        val f = Fixture(context, root, file, protected, fixed)
        try { action(f) } finally {
            f.password?.fill('\u0000')
            root.deleteRecursively()
        }
    }

    private inner class Fixture(private val context: android.content.Context, root: File, file: Boolean, protected: Boolean, fixed: Boolean) {
        private val scope = "normal-${UUID.randomUUID()}"
        val recovery = File(root, "retained")
        val work = File(root, "work")
        val remote = RecoveryProviderFixture()
        val store = DeviceStore(context, scope)
        val journal = store.journal("fixture")
        val password = if (protected) "Fixture8!".toCharArray() else null
        val config = DropboxSyncConfig("Normal", passwordProtectionEnabled = protected,
            retentionCount = if (fixed) 1 else null, maxBackupBytes = 4096)
        var value = "retained content ".repeat(25)
        private open inner class ArrayAdapter : BackupDataAdapter<String> {
            override suspend fun snapshot() = value
            override fun encode(data: String) = data.encodeToByteArray()
            override fun decode(bytes: ByteArray) = bytes.decodeToString()
            override fun validate(data: String) = Unit
            override fun fingerprint(data: String) = data
            override fun isEmpty(data: String) = data.isEmpty()
            override suspend fun previewRestore(current: String, incoming: String) = error("Unexpected restore")
            override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) = error("Unexpected restore")
        }
        private inner class FileAdapter : ArrayAdapter(), FileBackupDataAdapter<String> {
            override fun encode(data: String) = error("Unexpected array encoding")
            override fun decode(bytes: ByteArray) = error("Unexpected array decoding")
            override suspend fun encodeTo(data: String, destination: File) = destination.writeText(data)
            override suspend fun decodeFrom(source: File) = source.readText()
        }
        private val adapter = if (file) FileAdapter() else ArrayAdapter()
        fun transport() = DropboxRemote(remote.client(), config, {}, privateDirectory = work,
            recoveryDirectory = recovery, recoveryStore = DeviceStore(context, scope), account = "fixture")
        fun engine(stage: (SyncStage) -> Unit = {}) =
            BackupEngine(config, adapter, transport(), DeviceStore(context, scope).journal("fixture"),
                AndroidProtection(4096), {}, stage)
        fun retained() = recovery.listFiles().orEmpty().single()
        suspend fun firstTransfer(): PendingBackup {
            remote.failBeforeCommit = true
            expect(SyncError.NETWORK) { engine().sync(password) }
            return requireNotNull(journal.read().pending)
        }
        fun assertClean() {
            assertNull(journal.read().pending)
            assertNull(store.uploadState("fixture"))
            assertTrue(recovery.listFiles().orEmpty().isEmpty())
        }
    }
}
