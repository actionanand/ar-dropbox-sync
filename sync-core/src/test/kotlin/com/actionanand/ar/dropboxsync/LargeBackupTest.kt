package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class LargeBackupTest {
    @get:Rule val directory = TemporaryFolder()
    private val largeSize = 256L * 1024 * 1024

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

    private fun engine(adapter: FileAdapter, remote: Remote, limit: Long? = null) = BackupEngine(
        DropboxSyncConfig("Sample", maxBackupBytes = limit), adapter, remote, object : SyncJournal {
            private var value = JournalState()
            override fun read() = value
            override fun write(state: JournalState) { value = state }
        }, object : BackupProtection {
            override fun encrypted(bytes: ByteArray) = false
            override fun decode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
            override fun encode(bytes: ByteArray, password: CharArray?): ByteArray = error("Array path used")
        }, {},
    )

    private class FileAdapter(var value: Long) : FileBackupDataAdapter<Long> {
        override suspend fun snapshot() = value
        override suspend fun encodeTo(data: Long, destination: File) =
            RandomAccessFile(destination, "rw").use { it.setLength(data) }
        override suspend fun decodeFrom(source: File) = source.length()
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

    private class Remote(private val directory: File) : FileBackupRemote {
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
        override suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile = error("Unexpected replace")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected delete")
    }
}
