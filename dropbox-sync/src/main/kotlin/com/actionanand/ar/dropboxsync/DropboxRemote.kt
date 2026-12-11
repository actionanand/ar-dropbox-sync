package com.actionanand.ar.dropboxsync

import com.dropbox.core.*
import com.dropbox.core.oauth.DbxCredential
import com.dropbox.core.oauth.DbxOAuthException
import com.dropbox.core.v2.DbxClientV2
import com.dropbox.core.v2.files.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream

internal class DropboxRemote(
    private val client: DbxClientV2,
    private val config: DropboxSyncConfig,
    private val active: () -> Unit,
    private val beforeUpload: () -> Unit = {},
    private val previousNames: PreviousBackupNaming? = null,
    private val privateDirectory: File,
    private val progress: (BackupTransferProgress) -> Unit = {},
) : FileBackupRemote {
    override fun temporaryBackup(): File = try {
        File.createTempFile("ar-sync-", ".work", privateDirectory)
    } catch (_: IOException) {
        throw SyncException(SyncError.STORAGE)
    }

    override suspend fun list(): List<BackupFile> = provider {
        active()
        var page = try {
            client.files().listFolder(config.dropboxDirectory)
        } catch (error: ListFolderErrorException) {
            if (config.dropboxDirectory.isNotEmpty() && error.errorValue.isPath && error.errorValue.pathValue.isNotFound) return@provider emptyList()
            throw error
        }
        val result = mutableListOf<BackupFile>()
        var pages = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            active()
            if (++pages > 1000) throw SyncException(SyncError.PROVIDER)
            for (entry in page.entries.filterIsInstance<FileMetadata>()) {
                if (config.matchesBackupName(entry.name) || previousNames?.matches(entry.name) == true) {
                    result += entry.file()
                    if (result.size > 10000) throw SyncException(SyncError.PROVIDER)
                }
            }
            if (!page.hasMore) break
            page = client.files().listFolderContinue(page.cursor)
        }
        result
    }

    override suspend fun download(file: BackupFile, limit: Long): ByteArray = provider {
        if (file.size !in 0..limit) throw SyncException(SyncError.TOO_LARGE)
        if (file.size > DropboxSyncConfig.MAX_BYTES) throw SyncException(SyncError.CAPACITY_OR_ADAPTER)
        val contents = ByteArrayOutputStream(minOf(file.size, 65536).toInt())
        downloadInto(file, contents)
        contents.toByteArray()
    }

    override suspend fun downloadTo(file: BackupFile, limit: Long, destination: File) {
        if (file.size !in 0..limit) throw SyncException(SyncError.TOO_LARGE)
        if (file.size > (destination.parentFile?.usableSpace ?: 0)) throw SyncException(SyncError.STORAGE)
        destination.outputStream().use { output -> downloadInto(file, output) }
    }

    private suspend fun downloadInto(file: BackupFile, contents: OutputStream) = provider {
        progress(BackupTransferProgress(SyncStage.DOWNLOADING, 0, file.size))
        if (!file.revision.matches(Regex("[0-9a-f]{9,128}"))) throw SyncException(SyncError.INVALID_BACKUP)
        val coroutine = currentCoroutineContext()
        active()
        client.files().downloadBuilder("rev:" + file.revision).start().use { download ->
            val received = download.result
            if (received.id != file.id || received.rev != file.revision || received.size != file.size ||
                received.contentHash != file.contentHash) throw SyncException(SyncError.REMOTE_CHANGED)
            val bounded = object : OutputStream() {
                private var written = 0L
                override fun write(value: Int) {
                    check(1)
                    writeLocally { contents.write(value) }
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    check(length)
                    writeLocally { contents.write(buffer, offset, length) }
                }

                private fun check(length: Int) {
                    coroutine.ensureActive()
                    active()
                    if (length > file.size - written) throw SyncException(SyncError.TOO_LARGE)
                    written += length
                }

                private inline fun writeLocally(write: () -> Unit) {
                    try {
                        write()
                    } catch (_: IOException) {
                        throw SyncException(SyncError.STORAGE)
                    }
                    progress(BackupTransferProgress(SyncStage.DOWNLOADING, written, file.size))
                }
            }
            download.download(bounded)
        }
    }

    override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile =
        upload(path, bytes.inputStream(), bytes.size.toLong(), WriteMode.ADD)

    override suspend fun uploadNew(path: String, source: File): BackupFile =
        source.inputStream().use { upload(path, it, source.length(), WriteMode.ADD) }

    override suspend fun replaceIfCurrent(file: BackupFile, bytes: ByteArray): BackupFile = provider {
        verifyReplacement(file)
        upload(file.path, bytes.inputStream(), bytes.size.toLong(), WriteMode.update(file.revision))
    }

    override suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile = provider {
        verifyReplacement(file)
        source.inputStream().use { upload(file.path, it, source.length(), WriteMode.update(file.revision)) }
    }

    private fun verifyReplacement(file: BackupFile) {
        active()
        val current = client.files().getMetadata(file.id) as? FileMetadata ?: throw SyncException(SyncError.REMOTE_CHANGED)
        if (current.file() != file || !file.path.equals(config.fixedBackupPath, ignoreCase = true))
            throw SyncException(SyncError.REMOTE_CHANGED)
    }

    private suspend fun upload(path: String, source: InputStream, size: Long, mode: WriteMode): BackupFile = provider {
        val coroutine = currentCoroutineContext()
        beforeUpload()
        prepareFolders()
        coroutine.ensureActive()
        active()
        progress(BackupTransferProgress(SyncStage.UPLOADING, 0, size))
        val input = object : FilterInputStream(source) {
            private var transferred = 0L
            private fun report(count: Int) {
                if (count > 0) {
                    transferred += count
                    progress(BackupTransferProgress(SyncStage.UPLOADING, transferred, size))
                }
            }
            override fun read(): Int {
                beforeUpload()
                coroutine.ensureActive()
                active()
                return super.read().also { if (it >= 0) report(1) }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                beforeUpload()
                coroutine.ensureActive()
                active()
                return super.read(buffer, offset, length).also(::report)
            }
        }
        input.use {
            if (size <= 128L * 1024 * 1024) {
                client.files().uploadBuilder(path).withMode(mode).withAutorename(false)
                    .withStrictConflict(true).uploadAndFinish(it).file()
            } else uploadSession(path, mode, it, size)
        }
    }

    private fun uploadSession(path: String, mode: WriteMode, input: InputStream, size: Long): BackupFile {
        val requests = client.files()
        val buffer = ByteArray(8 * 1024 * 1024)
        val session = requests.uploadSessionStart().uploadAndFinish(ByteArray(0).inputStream()).sessionId
        val source = java.io.DataInputStream(input)
        var offset = 0L
        while (offset < size) {
            val count = minOf(buffer.size.toLong(), size - offset).toInt()
            source.readFully(buffer, 0, count)
            val cursor = UploadSessionCursor(session, offset)
            fun append() {
                beforeUpload()
                active()
                requests.uploadSessionAppendV2(cursor).uploadAndFinish(buffer.inputStream(0, count))
            }
            try {
                append()
            } catch (_: NetworkIOException) {
                // A lost response may still have advanced the server cursor.
                try {
                    append()
                } catch (error: UploadSessionAppendErrorException) {
                    if (!error.errorValue.isIncorrectOffset ||
                        error.errorValue.incorrectOffsetValue.correctOffset != offset + count) throw error
                }
            }
            offset += count
        }
        if (source.read() != -1) throw SyncException(SyncError.INVALID_BACKUP)
        beforeUpload()
        active()
        val commit = CommitInfo.newBuilder(path).withMode(mode).withAutorename(false).withStrictConflict(true).build()
        return requests.uploadSessionFinish(UploadSessionCursor(session, offset), commit)
            .uploadAndFinish(ByteArray(0).inputStream()).file()
    }

    override suspend fun deleteIfCurrent(file: BackupFile) = provider {
        active()
        val sameDirectory = file.path.substringBeforeLast('/', missingDelimiterValue = "").equals(config.dropboxDirectory, ignoreCase = true)
        val name = file.path.substringAfterLast('/')
        if (!sameDirectory || !file.path.startsWith('/') || !(config.matchesBackupName(name) || previousNames?.matches(name) == true))
            throw SyncException(SyncError.INVALID_SELECTION)
        val current = client.files().getMetadata(file.id) as? FileMetadata ?: throw SyncException(SyncError.REMOTE_CHANGED)
        if (current.file() != file) throw SyncException(SyncError.REMOTE_CHANGED)
        currentCoroutineContext().ensureActive()
        active()
        beforeUpload() // Cleanup must obey the same configured network policy as uploads.
        client.files().deleteV2(file.id, file.revision)
        Unit
    }

    private fun prepareFolders() {
        if (config.dropboxDirectory.isEmpty()) return
        var folder = ""
        for (segment in config.dropboxDirectory.drop(1).split('/')) {
            active()
            folder += "/" + segment
            val existing = try {
                client.files().getMetadata(folder)
            } catch (error: GetMetadataErrorException) {
                if (!error.errorValue.isPath || !error.errorValue.pathValue.isNotFound) throw error
                null
            }
            if (existing is FolderMetadata) continue
            if (existing != null) throw SyncException(SyncError.REMOTE_CHANGED)
            try {
                active()
                client.files().createFolderV2(folder)
            } catch (error: CreateFolderErrorException) {
                if (!error.errorValue.isPath || !error.errorValue.pathValue.isConflict ||
                    client.files().getMetadata(folder) !is FolderMetadata) throw error
            }
        }
    }

    private fun FileMetadata.file(): BackupFile {
        val path = pathLower ?: throw SyncException(SyncError.INVALID_BACKUP)
        val hash = contentHash ?: throw SyncException(SyncError.INVALID_BACKUP)
        return BackupFile(id, rev, path, size, hash, serverModified.time)
    }
}

internal fun sdkClient(appId: String, appKey: String, credential: Credential): DbxClientV2 =
    DbxClientV2(DbxRequestConfig(appId), DbxCredential(credential.access, credential.expires, credential.refresh, appKey))

internal inline fun <T> provider(action: () -> T): T = try {
    action()
} catch (_: InvalidAccessTokenException) {
    throw SyncException(SyncError.AUTHORIZATION_REQUIRED)
} catch (_: DbxOAuthException) {
    throw SyncException(SyncError.AUTHORIZATION_REQUIRED)
} catch (error: RateLimitException) {
    throw SyncException(SyncError.RATE_LIMITED, error.backoffMillis)
} catch (_: RetryException) {
    throw SyncException(SyncError.NETWORK)
} catch (_: NetworkIOException) {
    throw SyncException(SyncError.NETWORK)
} catch (error: UploadErrorException) {
    throw if (error.errorValue.isPath) writeFailure(error.errorValue.pathValue.reason)
    else SyncException(SyncError.PROVIDER)
} catch (error: CreateFolderErrorException) {
    throw if (error.errorValue.isPath) writeFailure(error.errorValue.pathValue)
    else SyncException(SyncError.PROVIDER)
} catch (_: DbxException) {
    throw SyncException(SyncError.PROVIDER)
} catch (_: IOException) {
    throw SyncException(SyncError.NETWORK)
}

private fun writeFailure(error: WriteError): SyncException = when {
    error.isInsufficientSpace -> SyncException(SyncError.QUOTA)
    error.isNoWritePermission || error.isAccessRestricted -> SyncException(SyncError.PERMISSION)
    error.isTooManyWriteOperations -> SyncException(SyncError.RATE_LIMITED)
    error.isConflict -> SyncException(SyncError.REMOTE_CHANGED)
    else -> SyncException(SyncError.PROVIDER)
}
