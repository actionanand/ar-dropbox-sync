package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.RandomAccessFile
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.*

class LargeBackupTest {
    @get:Rule val directory = TemporaryFolder()
    private val largeSize = 256L * 1024 * 1024

    @Test fun largeCompressedFilesUseDiskAndRestoreWithCompressionDisabled() = runBlocking {
        val adapter = FileAdapter(largeSize, verifyBytes = true)
        val remote = Remote(directory.root)
        val journal = MemoryJournal()
        val password = "Streaming-🔒".toCharArray()
        val uploaded = assertNotNull(engine(adapter, remote, 8L * 1024 * 1024, journal = journal,
            compressed = true, decodedLimit = largeSize).sync(password).uploaded)
        assertTrue(uploaded.size < 8L * 1024 * 1024)
        adapter.value = 0
        val reviewer = engine(adapter, remote, 8L * 1024 * 1024, journal = journal, decodedLimit = largeSize,
            encryptedOnly = true)
        val saved = password.copyOf()
        val preview = reviewer.previewWithSavedPassword(uploaded) { saved }
        assertTrue(saved.all { it == '\u0000' })
        val restorer = engine(adapter, remote, 8L * 1024 * 1024, journal = journal, decodedLimit = largeSize,
            encryptedOnly = true)
        assertTrue(restorer.restore(preview, RestoreMode.REPLACE).changed)
        assertEquals(largeSize, adapter.value)
        assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
    }

    @Test fun encryptedOnlyFileReviewsAuthenticateFormatsAndCleanUpAfterFailure() = runBlocking {
        val adapter = FileAdapter(0)
        val remote = Remote(directory.root)
        val strict = engine(adapter, remote, encryptedOnly = true)
        val value = ByteArray(100) { it.toByte() }
        val password = charArrayOf('z')
        val fixture = directory.newFile()
        var sequence = 0
        suspend fun seed(bytes: ByteArray): BackupFile =
            remote.uploadNew("/Backup-fixture-${++sequence}.backup", fixture.apply { writeBytes(bytes) })
        fun noScratch() = assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
        fun beforeDecode() = assertEquals(0, adapter.decodeCalls)
        for (stored in listOf(value, BackupCompression.compress(value, 4096))) {
            val input = seed(stored)
            assertEquals(SyncError.INVALID_BACKUP, assertFailsWith<SyncException> {
                strict.previewWithSavedPassword(input) { error("Unexpected vault access") }
            }.error)
            beforeDecode()
            noScratch()
            engine(adapter, remote).preview(input, null)
            adapter.decodeCalls = 0
        }

        val segmented = java.io.ByteArrayOutputStream().apply {
            StreamingEnvelope.encrypt(value.inputStream(), value.size.toLong(), this, password, 4096)
        }.toByteArray()
        val compressed = PasswordEnvelope.encrypt(value, password, 4096, compressionEnabled = true)
        for (stored in listOf(PasswordEnvelope.encrypt(value, password, 4096), segmented, compressed)) {
            val input = seed(stored)
            val rejected = listOf(
                stored.copyOf(12) to SyncError.INVALID_BACKUP,
                stored.copyOf().also { it[8] = 99 } to SyncError.UNSUPPORTED_ENCRYPTION,
                stored.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } to
                    SyncError.INCORRECT_PASSWORD_OR_TAMPERED,
            )
            for ((bytes, error) in rejected) {
                assertEquals(error, assertFailsWith<SyncException> { strict.preview(seed(bytes), password) }.error)
                beforeDecode()
                noScratch()
            }
            assertEquals(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, assertFailsWith<SyncException> {
                strict.preview(input, charArrayOf('a'))
            }.error)
            beforeDecode()
            noScratch()
            val cancelling = engine(adapter, remote, encryptedOnly = true, active = {
                if (directory.root.listFiles().orEmpty().count { it.name.endsWith(".work") } >= 2)
                    throw kotlinx.coroutines.CancellationException("Abort before host decode")
            })
            if (stored[8] != 1.toByte()) {
                assertFailsWith<kotlinx.coroutines.CancellationException> { cancelling.preview(input, password) }
                beforeDecode()
                noScratch()
            }
            val review = strict.preview(input, password)
            strict.restore(review, RestoreMode.REPLACE)
            assertEquals(value.size.toLong(), adapter.value)
            adapter.decodeCalls = 0
            noScratch()
        }
    }

    @Test fun preparedCompressedUploadResumesWithoutChangingItsBytes() = runBlocking {
        val journal = MemoryJournal()
        val adapter = FileAdapter(1024)
        val remote = Remote(directory.root, pauseUpload = true)
        val password = "Retry-🔒".toCharArray()
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            engine(adapter, remote, journal = journal, requireProtection = true, compressed = true).sync(password)
        }
        val retained = File(directory.root, "retained").readBytes()
        val pending = assertNotNull(journal.read().pending)
        assertTrue(StreamingEnvelope.recognizesCompressed(retained))
        assertEquals(DropboxContentHash.of(retained), pending.hash)
        assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
        remote.pauseUpload = false
        val paused = engine(adapter, remote, journal = journal, requireProtection = true)
        paused.mayResumePendingUpload = { false }
        assertEquals(SyncError.PENDING_UPLOAD, assertFailsWith<SyncException> { paused.sync(password) }.error)
        assertContentEquals(retained, File(directory.root, "retained").readBytes())
        assertTrue(remote.list().isEmpty())
        val reopened = engine(adapter, remote, journal = journal, requireProtection = true)
        val uploaded = assertNotNull(reopened.sync(password).uploaded)
        assertEquals(pending.hash, uploaded.contentHash)
        assertEquals(pending.size, uploaded.size)
        assertContentEquals(retained, File(directory.root, "remote-1").readBytes())
        assertFalse(File(directory.root, "retained").exists())
    }

    @Test fun plaintextFileCompressionAndCancellationCleanUpPrivateScratch() = runBlocking {
        val adapter = FileAdapter(1024 * 1024)
        val remote = Remote(directory.root)
        var interrupted = false
        val cancelled = engine(adapter, remote, compressed = true, active = {
            if (directory.root.listFiles().orEmpty().count { it.name.endsWith(".work") } == 2) {
                interrupted = true
                throw kotlinx.coroutines.CancellationException()
            }
        })
        assertFailsWith<kotlinx.coroutines.CancellationException> { cancelled.sync(null) }
        assertTrue(interrupted)
        assertTrue(directory.root.listFiles().isNullOrEmpty())

        val uploaded = assertNotNull(engine(adapter, remote, compressed = true).sync(null, force = true).uploaded)
        assertTrue(BackupCompression.recognizes(File(directory.root, "remote-1").readBytes()))
        val reopened = engine(adapter, remote, active = {
            if (directory.root.listFiles().orEmpty().count { it.name.endsWith(".work") } == 2)
                throw kotlinx.coroutines.CancellationException()
        })
        assertFailsWith<kotlinx.coroutines.CancellationException> { reopened.preview(uploaded, null) }
        assertTrue(directory.root.listFiles().orEmpty().none { it.name.endsWith(".work") })
        engine(adapter, remote).previewWithSavedPassword(uploaded) { error("ARGZ restore must not open the vault") }
        assertEquals(listOf(uploaded), remote.list())
    }

    @Test fun configuredPasswordCannotResumePlaintextButCanUploadAfterAbandoningIt() = runBlocking {
        val journal = MemoryJournal()
        val adapter = FileAdapter(1024)
        val remote = Remote(directory.root)
        val protection = object : BackupProtection {
            override fun encrypted(bytes: ByteArray) = PasswordEnvelope.recognizes(bytes)
            override fun encode(bytes: ByteArray, password: CharArray?): ByteArray =
                if (password == null) bytes else PasswordEnvelope.encrypt(bytes, password, Long.MAX_VALUE)
            override fun decode(bytes: ByteArray, password: CharArray?): ByteArray =
                if (!encrypted(bytes)) bytes else PasswordEnvelope.decrypt(bytes, requireNotNull(password), Long.MAX_VALUE)
        }
        val legacy = engine(adapter, remote, protection = protection, journal = journal)
        val recoveryPoint = assertNotNull(legacy.sync(null).uploaded)
        adapter.value++
        remote.pauseUpload = true
        assertFailsWith<kotlinx.coroutines.CancellationException> { legacy.sync(null) }
        val pending = assertNotNull(journal.read().pending)
        val upgraded = engine(adapter, remote, protection = protection, journal = journal, requireProtection = true)
        val password = "Sól!new3".toCharArray()
        try {
            assertEquals(SyncError.SETUP_REQUIRED, assertFailsWith<SyncException> { upgraded.sync(null) }.error)
            assertEquals(SyncError.PENDING_UPLOAD, assertFailsWith<SyncException> { upgraded.sync(password) }.error)
            assertEquals(listOf(recoveryPoint), remote.list())
            assertEquals(pending, journal.read().pending)
            assertEquals(1025L, adapter.value)
            upgraded.abandonPendingUpload()
            assertNull(journal.read().pending)
            assertFalse(File(directory.root, "retained").exists())
            assertEquals(listOf(recoveryPoint), remote.list())
            remote.pauseUpload = false
            val encrypted = assertNotNull(upgraded.sync(password).uploaded)
            assertEquals(setOf(recoveryPoint, encrypted), remote.list().toSet())
            assertTrue(encrypted.size > adapter.value)
            upgraded.preview(encrypted, password)
        } finally { password.fill('\u0000') }
        Unit
    }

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
        val upgraded = engine(adapter, reopened, journal = journal, compressed = true)
        assertEquals(SyncError.LOCAL_CHANGED, assertFailsWith<SyncException> {
            upgraded.sync(null)
        }.error)
        adapter.value--
        val uploaded = assertNotNull(upgraded.sync(null).uploaded)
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
        compressed: Boolean = false,
        decodedLimit: Long? = null,
        encryptedOnly: Boolean = false,
        active: () -> Unit = {},
    ) = BackupEngine(
        DropboxSyncConfig("Sample", maxBackupBytes = limit, passwordProtectionEnabled = requireProtection,
            compressionEnabled = compressed, maxDecodedBackupBytes = decodedLimit,
            requireEncryptedRestore = encryptedOnly),
        adapter, remote, journal, protection, active,
    )

    private class MemoryJournal : SyncJournal {
        private var value = JournalState()
        override fun read() = value
        override fun write(state: JournalState) { value = state }
    }

    private class FileAdapter(var value: Long, private val verifyBytes: Boolean = false) : FileBackupDataAdapter<Long> {
        private val pattern = ByteArray(64 * 1024) { (it * 37 + it / 256).toByte() }
        var decodeCalls = 0
        override suspend fun snapshot() = value
        override suspend fun encodeTo(data: Long, destination: File) {
            if (!verifyBytes) {
                RandomAccessFile(destination, "rw").use { it.setLength(data) }
                return
            }
            destination.outputStream().use { output -> repeat((data / pattern.size).toInt()) { output.write(pattern) } }
        }
        override suspend fun decodeFrom(source: File): Long {
            decodeCalls++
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

    private class Remote(private val directory: File, var pauseUpload: Boolean = false) : ProtectedFileBackupRecovery {
        private val uploaded = linkedMapOf<BackupFile, File>()
        override fun temporaryBackup() = File.createTempFile("large-", ".work", directory)
        override suspend fun list() = uploaded.keys.toList()
        override suspend fun download(file: BackupFile, limit: Long): ByteArray = error("Array path used")
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = error("Array path used")
        override suspend fun downloadTo(file: BackupFile, limit: Long, destination: File) {
            require(file.size <= limit)
            requireNotNull(uploaded[file]).copyTo(destination, overwrite = true)
        }
        override suspend fun uploadNew(path: String, source: File): BackupFile {
            val index = uploaded.size + 1
            val stored = source.copyTo(File(directory, "remote-$index"))
            return BackupFile("id:large-$index", "revision", path, source.length(),
                stored.inputStream().use { DropboxContentHash.of(it) }, index.toLong()).also { uploaded[it] = stored }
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
        override suspend fun resumeProtected(pending: PendingBackup, isEncrypted: (File) -> Boolean): BackupFile? {
            val retained = File(directory, "retained")
            if (!retained.exists()) return null
            if (!isEncrypted(retained)) throw SyncException(SyncError.PENDING_UPLOAD)
            return resumePending(pending)
        }
        override fun discardPending(pending: PendingBackup) { File(directory, "retained").delete() }
        override suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile = error("Unexpected replace")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected delete")
    }
}
