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
import java.io.IOException
import java.io.OutputStream

internal class DropboxRemote(
    private val client: DbxClientV2,
    private val config: DropboxSyncConfig,
    private val active: () -> Unit,
    private val beforeUpload: () -> Unit = {},
    private val previousNames: PreviousBackupNaming? = null,
) : BackupRemote {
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
        if (!file.revision.matches(Regex("[0-9a-f]{9,128}"))) throw SyncException(SyncError.INVALID_BACKUP)
        val coroutine = currentCoroutineContext()
        active()
        client.files().downloadBuilder("rev:" + file.revision).start().use { download ->
            val received = download.result
            if (received.id != file.id || received.rev != file.revision || received.size != file.size ||
                received.contentHash != file.contentHash) throw SyncException(SyncError.REMOTE_CHANGED)
            val contents = ByteArrayOutputStream(minOf(file.size, 65536).toInt())
            val bounded = object : OutputStream() {
                override fun write(value: Int) {
                    check(1)
                    contents.write(value)
                }

                override fun write(buffer: ByteArray, offset: Int, length: Int) {
                    check(length)
                    contents.write(buffer, offset, length)
                }

                private fun check(length: Int) {
                    coroutine.ensureActive()
                    active()
                    if (length.toLong() + contents.size() > file.size) throw SyncException(SyncError.TOO_LARGE)
                }
            }
            download.download(bounded)
            contents.toByteArray()
        }
    }

    override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = upload(path, bytes, WriteMode.ADD)

    override suspend fun replaceIfCurrent(file: BackupFile, bytes: ByteArray): BackupFile = provider {
        active()
        val current = client.files().getMetadata(file.id) as? FileMetadata ?: throw SyncException(SyncError.REMOTE_CHANGED)
        if (current.file() != file || !file.path.equals(config.fixedBackupPath, ignoreCase = true))
            throw SyncException(SyncError.REMOTE_CHANGED)
        upload(file.path, bytes, WriteMode.update(file.revision))
    }

    private suspend fun upload(path: String, bytes: ByteArray, mode: WriteMode): BackupFile = provider {
        val coroutine = currentCoroutineContext()
        beforeUpload()
        prepareFolders()
        coroutine.ensureActive()
        active()
        val input = object : FilterInputStream(bytes.inputStream()) {
            override fun read(): Int {
                beforeUpload()
                coroutine.ensureActive()
                active()
                return super.read()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                beforeUpload()
                coroutine.ensureActive()
                active()
                return super.read(buffer, offset, length)
            }
        }
        input.use {
            client.files().uploadBuilder(path).withMode(mode).withAutorename(false)
                .withStrictConflict(true).uploadAndFinish(it).file()
        }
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
