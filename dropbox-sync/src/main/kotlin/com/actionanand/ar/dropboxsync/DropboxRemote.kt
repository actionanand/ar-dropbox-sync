package com.actionanand.ar.dropboxsync

import com.dropbox.core.*
import com.dropbox.core.oauth.DbxCredential
import com.dropbox.core.oauth.DbxOAuthException
import com.dropbox.core.v2.DbxClientV2
import com.dropbox.core.v2.files.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
    private val recoveryDirectory: File,
    private val recoveryStore: DeviceStore,
    private val account: String,
    private val checkBackoff: () -> Unit = {},
    private val recordRetryAfter: (Long) -> Long = { it },
) : PreparedPayloadBackupRemote {
    init {
        clearTemporaryBackups(privateDirectory)
    }

    private fun recoveryKey(pending: PendingBackup): String = sha256(
        listOf(account, pending.path, pending.hash, pending.size.toString(), pending.fingerprint,
            pending.previous.singleOrNull { it.path.equals(pending.path, true) }?.revision.orEmpty()).joinToString("\u0000")
    )

    override suspend fun uploadPending(pending: PendingBackup, source: File): BackupFile {
        source.inputStream().use { retainPending(pending, it) }
        return resumePending(pending) ?: throw SyncException(SyncError.PENDING_UPLOAD)
    }

    override suspend fun retainPending(pending: PendingBackup, source: InputStream) {
        if (pending.size !in 0..350_000_000_000L) throw SyncException(SyncError.TOO_LARGE)
        val key = recoveryKey(pending)
        if (!recoveryDirectory.isDirectory && !recoveryDirectory.mkdirs()) throw SyncException(SyncError.STORAGE)
        val previousKey = recoveryStore.uploadState(account)?.optString("source").orEmpty()
        // The engine reaches preparation only after reconciling its existing receipt.
        // An existing slot here can be left by a process that stopped before journaling.
        if (previousKey.isNotEmpty()) {
            removeRetained(previousKey)
            recoveryStore.clearUploadState(account)
        }
        if (pending.size > recoveryDirectory.usableSpace) throw SyncException(SyncError.STORAGE)
        val temporary = File(recoveryDirectory, "$key.preparing")
        val coroutine = currentCoroutineContext()
        try {
            recoveryStore.saveUploadState(account, org.json.JSONObject().put("source", key).put("offset", 0))
            temporary.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                var remaining = pending.size
                while (remaining > 0) {
                    coroutine.ensureActive()
                    active()
                    val count = source.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count <= 0) throw SyncException(SyncError.INVALID_BACKUP)
                    output.write(buffer, 0, count)
                    remaining -= count
                }
                if (source.read() != -1) throw SyncException(SyncError.INVALID_BACKUP)
                output.fd.sync()
            }
            coroutine.ensureActive()
            active()
            if (!temporary.renameTo(File(recoveryDirectory, key))) throw SyncException(SyncError.STORAGE)
        } catch (error: Exception) {
            try {
                discardPending(pending)
            } catch (cleanup: SyncException) {
                error.addSuppressed(cleanup)
            }
            if (error is IOException) throw SyncException(SyncError.STORAGE)
            throw error
        }
    }

    override suspend fun resumePending(pending: PendingBackup): BackupFile? = resume(pending, null)

    override suspend fun resumeProtected(pending: PendingBackup, isEncrypted: (File) -> Boolean): BackupFile? =
        resume(pending, isEncrypted)

    private suspend fun resume(pending: PendingBackup, isEncrypted: ((File) -> Boolean)?): BackupFile? = request {
        val key = recoveryKey(pending)
        val source = File(recoveryDirectory, key)
        val existing = recoveryStore.uploadState(account)
        val recorded = existing?.optString("source").orEmpty()
        if (recorded.isNotEmpty() && recorded != key) throw SyncException(SyncError.STORAGE)
        if (!source.isFile || source.length() != pending.size) {
            if (recorded.isEmpty()) return@request null
            throw SyncException(SyncError.STORAGE)
        }
        val coroutine = currentCoroutineContext()
        val hash = try {
            source.inputStream().use { DropboxContentHash.of(it) { coroutine.ensureActive(); active() } }
        } catch (_: IOException) {
            throw SyncException(SyncError.STORAGE)
        }
        if (hash != pending.hash) throw SyncException(SyncError.INVALID_BACKUP)
        if (isEncrypted != null && !isEncrypted(source)) throw SyncException(SyncError.PENDING_UPLOAD)
        val replaced = pending.previous.singleOrNull { it.path.equals(pending.path, true) }
        if (pending.size <= DIRECT_UPLOAD_LIMIT) {
            return@request if (replaced == null) uploadNew(pending.path, source) else replaceIfCurrent(replaced, source)
        }
        val record = if (recorded == key) checkNotNull(existing)
            else org.json.JSONObject().put("source", key).put("offset", 0)
        beforeUpload()
        prepareFolders()
        if (replaced != null) verifyReplacement(replaced)
        val mode = replaced?.let { WriteMode.update(it.revision) } ?: WriteMode.ADD
        val requests = client.files()
        fun checkActive() {
            coroutine.ensureActive()
            active()
            beforeUpload()
        }
        fun persist(checkpoint: UploadCheckpoint) {
            recoveryStore.saveUploadState(account, record.put("session", checkpoint.session).put("offset", checkpoint.offset))
        }
        val transferred = transferUploadSession(source, pending.size,
            UploadCheckpoint(record.optString("session"), record.getLong("offset")),
            start = { requests.uploadSessionStart().uploadAndFinish(ByteArray(0).inputStream()).sessionId },
            append = { current, buffer, count ->
                try {
                    requests.uploadSessionAppendV2(UploadSessionCursor(current.session, current.offset))
                        .uploadAndFinish(buffer.inputStream(0, count))
                    AppendResult.Accepted
                } catch (error: UploadSessionAppendErrorException) {
                    val result = error.errorValue
                    when {
                        result.isNotFound -> AppendResult.Expired
                        result.isIncorrectOffset -> AppendResult.IncorrectOffset(result.incorrectOffsetValue.correctOffset)
                        else -> throw error
                    }
                }
            },
            persist = ::persist,
            progress = { progress(BackupTransferProgress(SyncStage.UPLOADING, it, pending.size)) },
            checkpoint = ::checkActive,
        )
        checkActive()
        val commit = CommitInfo.newBuilder(pending.path).withMode(mode).withAutorename(false).withStrictConflict(true).build()
        try {
            requests.uploadSessionFinish(UploadSessionCursor(transferred.session, transferred.offset), commit)
                .uploadAndFinish(ByteArray(0).inputStream()).file()
        } catch (error: UploadSessionFinishErrorException) {
            if (error.errorValue.isLookupFailed && error.errorValue.lookupFailedValue.isNotFound) {
                // The session may have expired or already committed. The engine checks the listing before reuse.
                persist(UploadCheckpoint())
                throw SyncException(SyncError.NETWORK)
            }
            if (error.errorValue.isPath) throw writeFailure(error.errorValue.pathValue)
            if (error.errorValue.isTooManyWriteOperations) throw SyncException(SyncError.RATE_LIMITED)
            throw error
        }
    }

    override fun discardPending(pending: PendingBackup) {
        val key = recoveryKey(pending)
        removeRetained(key)
        if (recoveryStore.uploadState(account)?.optString("source") == key) recoveryStore.clearUploadState(account)
    }

    private fun removeRetained(key: String) {
        if (!key.matches(Regex("[0-9a-f]{64}"))) throw SyncException(SyncError.STORAGE)
        for (name in listOf(key, "$key.preparing")) {
            val file = File(recoveryDirectory, name)
            if (file.exists() && !file.delete()) throw SyncException(SyncError.STORAGE)
        }
    }
    override fun temporaryBackup(): File = try {
        if (!privateDirectory.isDirectory && !privateDirectory.mkdirs()) throw SyncException(SyncError.STORAGE)
        File.createTempFile("ar-sync-", ".work", privateDirectory)
    } catch (_: IOException) {
        throw SyncException(SyncError.STORAGE)
    }

    override suspend fun list(): List<BackupFile> = request {
        active()
        var page = try {
            listingPage { client.files().listFolder(config.dropboxDirectory) }
        } catch (error: ListFolderErrorException) {
            if (config.dropboxDirectory.isNotEmpty() && error.errorValue.isPath && error.errorValue.pathValue.isNotFound) return@request emptyList()
            throw error
        }
        val result = BackupListing()
        while (true) {
            currentCoroutineContext().ensureActive()
            active()
            for (entry in page.entries.filterIsInstance<FileMetadata>()) {
                if (config.matchesBackupName(entry.name) || previousNames?.matches(entry.name) == true) {
                    result.add(entry.file())
                }
            }
            if (!page.hasMore) break
            val cursor = result.next(page.cursor)
            page = listingPage { client.files().listFolderContinue(cursor) }
        }
        result.files()
    }

    private suspend fun <T> listingPage(request: () -> T): T {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            active()
            try {
                return request()
            } catch (error: RetryException) {
                if (error is RateLimitException || error.backoffMillis > 0) throw error
                delay(500L shl attempt)
            }
        }
        currentCoroutineContext().ensureActive()
        active()
        return request()
    }

    override suspend fun download(file: BackupFile, limit: Long): ByteArray = request {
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

    private suspend fun downloadInto(file: BackupFile, contents: OutputStream) = request {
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

    override suspend fun replaceIfCurrent(file: BackupFile, bytes: ByteArray): BackupFile = request {
        verifyReplacement(file)
        upload(file.path, bytes.inputStream(), bytes.size.toLong(), WriteMode.update(file.revision))
    }

    override suspend fun replaceIfCurrent(file: BackupFile, source: File): BackupFile = request {
        verifyReplacement(file)
        source.inputStream().use { upload(file.path, it, source.length(), WriteMode.update(file.revision)) }
    }

    private fun verifyReplacement(file: BackupFile) {
        active()
        val current = client.files().getMetadata(file.id) as? FileMetadata ?: throw SyncException(SyncError.REMOTE_CHANGED)
        if (current.file() != file || !file.path.equals(config.fixedBackupPath, ignoreCase = true))
            throw SyncException(SyncError.REMOTE_CHANGED)
    }

    private suspend fun upload(path: String, source: InputStream, size: Long, mode: WriteMode): BackupFile = request {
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
            if (size <= DIRECT_UPLOAD_LIMIT) {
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

    override suspend fun deleteIfCurrent(file: BackupFile) = request {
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

    private inline fun <T> request(action: () -> T): T {
        checkBackoff()
        return provider(recordRetryAfter, action)
    }

    companion object {
        private const val DIRECT_UPLOAD_LIMIT = 128L * 1024 * 1024

        // The caller owns the dataset engine lock and passes only that dataset's work directory.
        fun clearTemporaryBackups(directory: File) {
            directory.listFiles()?.filter { it.name.startsWith("ar-sync-") && it.name.endsWith(".work") }
                ?.forEach { if (!it.delete()) throw SyncException(SyncError.STORAGE) }
        }
    }
}

internal fun sdkClient(appId: String, appKey: String, credential: Credential): DbxClientV2 =
    DbxClientV2(DbxRequestConfig(appId), DbxCredential(credential.access, credential.expires, credential.refresh, appKey))

internal inline fun <T> provider(action: () -> T): T = provider({ it }, action)

internal inline fun <T> provider(recordRetryAfter: (Long) -> Long, action: () -> T): T = try {
    action()
} catch (_: InvalidAccessTokenException) {
    throw SyncException(SyncError.AUTHORIZATION_REQUIRED)
} catch (error: DbxOAuthException) {
    throw SyncException(when (error.dbxOAuthError.error) {
        "invalid_grant" -> SyncError.AUTHORIZATION_REQUIRED
        "temporarily_unavailable", "server_error" -> SyncError.NETWORK
        else -> SyncError.PROVIDER
    })
} catch (error: RateLimitException) {
    throw SyncException(SyncError.RATE_LIMITED, recordRetryAfter(error.backoffMillis))
} catch (error: RetryException) {
    throw if (error.backoffMillis > 0) SyncException(SyncError.RATE_LIMITED, recordRetryAfter(error.backoffMillis))
    else SyncException(SyncError.NETWORK)
} catch (_: ServerException) {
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
