package com.actionanand.ar.dropboxsync.sample

import android.content.Context
import com.actionanand.ar.dropboxsync.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/** Deliberately local transport used when the sample has no App Key. */
class SampleRemote(context: Context, storageName: String = "sample-fake-dropbox") : BackupRemote {
    private val directory = File(context.noBackupFilesDir, storageName)
    private val lock = Mutex()

    override suspend fun list(): List<BackupFile> = lock.withLock {
        directory.listFiles()?.filter { it.isFile && it.name.endsWith(".backup") }?.map { it.metadata() }.orEmpty()
    }

    override suspend fun download(file: BackupFile, limit: Long): ByteArray = lock.withLock {
        val stored = find(file)
        if (stored.length() > limit) throw SyncException(SyncError.TOO_LARGE)
        stored.readBytes()
    }

    override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = lock.withLock {
        check(directory.isDirectory || directory.mkdirs())
        val file = File(directory, path.substringAfterLast('/'))
        if (file.exists()) throw SyncException(SyncError.REMOTE_CHANGED)
        val temporary = File.createTempFile("upload", ".pending", directory)
        try {
            temporary.writeBytes(bytes)
            check(temporary.renameTo(file))
            file.metadata()
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    override suspend fun deleteIfCurrent(file: BackupFile) {
        lock.withLock { check(find(file).delete()) }
    }

    suspend fun simulateRemoteChange(bytes: ByteArray) {
        uploadNew("/sample-notes/Notes-other-device-${UUID.randomUUID()}.backup", bytes)
    }

    private fun find(expected: BackupFile): File {
        val file = File(directory, expected.path.substringAfterLast('/'))
        if (!file.isFile || file.metadata() != expected) throw SyncException(SyncError.REMOTE_CHANGED)
        return file
    }

    private fun File.metadata(): BackupFile {
        val hash = DropboxContentHash.of(readBytes())
        return BackupFile("id:" + name, hash.take(16), "/sample-notes/" + name, length(), hash, lastModified())
    }
}
