package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.RandomAccessFile
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class LargeBackupTest {
    @get:Rule val directory = TemporaryFolder()
    private val largeSize = 256L * 1024 * 1024

    @Test fun mandatoryPasswordBlocksForcedUploadAndLegacySessionRecovery() = runBlocking {
        val journal = MemoryJournal()
        val adapter = FileAdapter(1024)
        val paused = Remote(directory.root, pauseUpload = true)
        assertFailsWith<kotlinx.coroutines.CancellationException> { engine(adapter, paused, journal = journal).sync(null) }
        val pending = assertNotNull(journal.read().pending)
        val reopened = Remote(directory.root)
        val protected = engine(adapter, reopened, journal = journal, requireProtection = true)
        assertEquals(SyncError.SETUP_REQUIRED, assertFailsWith<SyncException> { protected.sync(null, force = true) }.error)
        assertEquals(SyncError.SETUP_REQUIRED, assertFailsWith<SyncException> {
            protected.sync(null, newPassword = charArrayOf('x'))
        }.error)
        assertTrue(reopened.list().isEmpty())
        assertEquals(pending, journal.read().pending)
    }

    @Test fun encryptedSyncAndRestoreVerifyEveryByte() = runBlocking {
        val adapter = FileAdapter(largeSize, verifyBytes = true)
        val remote = Remote(directory.root)
        val engine = engine(adapter, remote, protection = object : StreamingBackupProtection {
            override fun encrypted(bytes: ByteArray) = StreamingEnvelope.recognizes(bytes)
            override fun decode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
            override fun encode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
            override fun isStreaming(source: File) = source.inputStream().use { StreamingEnvelope.recognizes(it.readNBytes(9)) }
            override fun encryptFile(source: File, destination: File, password: CharArray, limit: Long, checkpoint: () -> Unit) {
                source.inputStream().use { input -> destination.outputStream().use { output ->
                    StreamingEnvelope.encrypt(input, source.length(), output, password, limit, checkpoint)
                } }
            }
            override fun decryptFile(source: File, destination: File, password: CharArray, limit: Long, checkpoint: () -> Unit) {
                source.inputStream().use { input -> destination.outputStream().use { output ->
                    StreamingEnvelope.decrypt(input, source.length(), output, password, limit, checkpoint)
                } }
            }
        })
        val password = "Sól-सुरक्षित-🔒-backup".toCharArray()
        val uploaded = assertNotNull(engine.sync(password).uploaded)
        assertEquals(StreamingEnvelope.storedSize(largeSize), uploaded.size)
        adapter.value = 0
        assertTrue(engine.restore(engine.preview(uploaded, password), RestoreMode.REPLACE).changed)
        assertEquals(largeSize, adapter.value)
        assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
    }

    @Test fun listingAcceptsMoreThanTenThousandBackupsAndRejectsRepeatedCursors() {
        val listing = BackupListing()
        repeat(10_501) { index ->
            if (index % 10 == 0) listing.next("cursor-$index")
            listing.add(BackupFile("id:$index", "rev", "/sample/$index", 1, "hash", index.toLong()))
        }
        assertEquals(10_501, listing.files().size)
        assertEquals(SyncError.PROVIDER, assertFailsWith<SyncException> { listing.next("cursor-0") }.error)
        val file = listing.files().first()
        listing.add(file)
        assertEquals(10_501, listing.files().size)
        assertEquals(SyncError.REMOTE_CHANGED, assertFailsWith<SyncException> {
            listing.add(file.copy(revision = "changed"))
        }.error)
    }

    @Test fun interruptedTransferResumesFromPersistedPayloadAfterEngineReopens() = runBlocking {
        val journal = MemoryJournal()
        val adapter = FileAdapter(1024)
        val original = Remote(directory.root, pauseUpload = true)
        assertFailsWith<kotlinx.coroutines.CancellationException> { engine(adapter, original, journal = journal).sync(null) }
        assertNotNull(journal.read().pending)
        val reopened = Remote(directory.root)
        adapter.value++
        assertEquals(SyncError.LOCAL_CHANGED, assertFailsWith<SyncException> {
            engine(adapter, reopened, journal = journal).sync(null)
        }.error)
        adapter.value--
        val uploaded = assertNotNull(engine(adapter, reopened, journal = journal).sync(null).uploaded)
        assertEquals(1024L, uploaded.size)
        assertNull(journal.read().pending)
        assertFalse(File(directory.root, "retained").exists())
    }

    @Test fun syncAndRestoreUseFilesAboveLegacyCapacity() = runBlocking {
        val adapter = FileAdapter(largeSize)
        val remote = Remote(directory.root)
        val engine = engine(adapter, remote)
        val result = assertNotNull(engine.sync(null).uploaded)
        assertEquals(largeSize, result.size)
        adapter.value = 0
        val preview = engine.preview(result, null)
        assertTrue(engine.restore(preview, RestoreMode.REPLACE).changed)
        assertEquals(largeSize, adapter.value)
        assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
    }

    @Test fun configuredFileLimitFailsWithoutUploading() = runBlocking {
        val remote = Remote(directory.root)
        assertEquals(SyncError.TOO_LARGE, assertFailsWith<SyncException> {
            engine(FileAdapter(1025), remote, limit = 1024).sync(null)
        }.error)
        assertTrue(remote.list().isEmpty())
        assertTrue(directory.root.listFiles().isNullOrEmpty())
    }

    @Test fun largeEncryptedRequestFailsInsteadOfUploadingPlaintext() = runBlocking {
        val remote = Remote(directory.root)
        assertEquals(SyncError.CAPACITY_OR_ADAPTER, assertFailsWith<SyncException> {
            engine(FileAdapter(65L * 1024 * 1024), remote).sync(charArrayOf('x'))
        }.error)
        assertTrue(remote.list().isEmpty())
    }

    private fun engine(adapter: FileAdapter, remote: Remote, limit: Long? = null,
        protection: BackupProtection = object : BackupProtection {
            override fun encrypted(bytes: ByteArray) = false
            override fun decode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
            override fun encode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
        },
        journal: SyncJournal = MemoryJournal(),
        requireProtection: Boolean = false,
    ) = BackupEngine(
        DropboxSyncConfig("Sample", maxBackupBytes = limit, passwordProtectionEnabled = requireProtection),
        adapter, remote, journal, protection, {},
    )

    private class MemoryJournal : SyncJournal {
        private var value = JournalState()
        override fun read() = value
        override fun write(state: JournalState) { value = state }
    }

    private class FileAdapter(var value: Long, private val verifyBytes: Boolean = false) : FileBackupDataAdapter<Long> {
        private val pattern = ByteArray(64 * 1024) { (it * 37 + it / 256).toByte() }
        override suspend fun snapshot() = value
        override suspend fun encodeTo(data: Long, destination: File) {
            if (!verifyBytes) {
                RandomAccessFile(destination, "rw").use { it.setLength(data) }
                return
            }
            destination.outputStream().use { output -> repeat((data / pattern.size).toInt()) { output.write(pattern) } }
        }
        override suspend fun decodeFrom(source: File): Long {
            if (verifyBytes) java.io.DataInputStream(source.inputStream()).use { input ->
                val buffer = ByteArray(pattern.size)
                repeat((source.length() / pattern.size).toInt()) {
                    input.readFully(buffer)
                    assertTrue(buffer.contentEquals(pattern))
                }
                assertEquals(-1, input.read())
            }
            return source.length()
        }
        override fun validate(data: Long) { require(data >= 0) }
        override fun fingerprint(data: Long) = data.toString()
        override fun isEmpty(data: Long) = data == 0L
        override suspend fun previewRestore(current: Long, incoming: Long) = RestorePreview("Restore")
        override suspend fun applyRestore(incoming: Long, mode: RestoreMode, guard: RestoreGuard): RestoreReport {
            guard.check(fingerprint(value))
            val changed = value != incoming
            value = incoming
            return RestoreReport(changed, "Restored")
        }
    }

    private class Remote(private val directory: File, private val pauseUpload: Boolean = false) : RecoverableFileBackupRemote {
        private val stored = File(directory, "remote")
        private var uploaded: BackupFile? = null
        override fun temporaryBackup() = File.createTempFile("large-", ".work", directory)
        override suspend fun list() = listOfNotNull(uploaded)
        override suspend fun download(file: BackupFile, limit: Long): ByteArray = error("Array path used")
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = error("Array path used")
        override suspend fun downloadTo(file: BackupFile, limit: Long, destination: File) {
            require(file == uploaded && file.size <= limit)
            stored.copyTo(destination, overwrite = true)
        }
        override suspend fun uploadNew(path: String, source: File): BackupFile {
            source.copyTo(stored)
            return BackupFile("id:large", "revision", path, source.length(),
                stored.inputStream().use { DropboxContentHash.of(it) }, 1).also { uploaded = it }
        }
        override suspend fun uploadPending(pending: PendingBackup, source: File): BackupFile {
            if (!pauseUpload) return uploadNew(pending.path, source)
            source.copyTo(File(directory, "retained"))
            throw kotlinx.coroutines.CancellationException("Transfer interrupted")
        }
        override suspend fun resumePending(pending: PendingBackup): BackupFile? {
            val retained = File(directory, "retained")
            return if (retained.exists()) uploadNew(pending.path, retained) else null
        }
        override fun discardPending(pending: PendingBackup) { File(directory, "retained").delete() }
        override suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile = error("Unexpected replace")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected delete")
    }
}
