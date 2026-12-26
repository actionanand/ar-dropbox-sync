package com.actionanand.ar.dropboxsync

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

/** A private, verified output. The borrower must finish using it before closing the handle. */
class PreparedManualBackup internal constructor(
    private val output: File,
    private val authorization: BackupAuthorization?,
) : AutoCloseable {
    private var closing = false
    private var cleaned = false
    val sizeBytes: Long = output.length()

    @Synchronized
    fun <T> useFile(action: (File) -> T): T {
        check(!closing)
        authorization?.check()
        return action(output)
    }

    @Synchronized
    override fun close() {
        if (cleaned) return
        closing = true
        Files.deleteIfExists(output.toPath())
        Files.deleteIfExists(output.parentFile!!.toPath())
        cleaned = true
    }
}

sealed interface ManualBackupFileResult {
    data class Success(val prepared: PreparedManualBackup) : ManualBackupFileResult
    data class Failure(val error: ManualBackupError) : ManualBackupFileResult
    data class PasswordPrompt(val reason: ManualBackupRestoreResult.PasswordPrompt) : ManualBackupFileResult
    data object AuthorizationRevoked : ManualBackupFileResult
}

internal class ManualBackupFiles(
    private val config: ManualBackupPasswordConfig,
    private val workspace: File,
    private val checkpoint: () -> Unit,
    private val progress: (BackupPayloadStage) -> Unit,
    private val stagingRoot: File = workspace,
    private val appDataDirectory: File? = null,
    private val inputProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
) {
    fun snapshot(source: File, limit: Long): File {
        progress(BackupPayloadStage.PREPARING)
        checkpoint()
        val sourcePath = source.absoluteFile.toPath()
        if (sourcePath != sourcePath.normalize()) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.MALFORMED)
        // Android may expose the application data directory through a platform-managed alias.
        val appPath = appDataDirectory?.toPath()
        val path = if (appPath != null && sourcePath.startsWith(appPath)) {
            appPath.toFile().canonicalFile.toPath().resolve(appPath.relativize(sourcePath)).toFile()
        } else sourcePath.toFile()
        if (path.canonicalFile != path || path.toPath().startsWith(stagingRoot.toPath()))
            throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.MALFORMED)
        val before = attributes(path)
        if (!before.isRegularFile) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.MALFORMED)
        if (before.size() > limit) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.SIZE)
        val copy = File(workspace, "input")
        val checked = try {
            Os.open(path.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        } catch (error: android.system.ErrnoException) {
            throw IOException(error)
        }
        val owned = try { ParcelFileDescriptor.dup(checked) } finally { Os.close(checked) }
        ParcelFileDescriptor.AutoCloseInputStream(owned).use { input ->
            val opened = Os.fstat(owned.fileDescriptor)
            if (!OsConstants.S_ISREG(opened.st_mode) || opened.st_size != before.size())
                throw IOException("Source changed during preparation")
            copy.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                try {
                    var remaining = before.size()
                    inputProgress(0L, before.size())
                    while (remaining > 0) {
                        checkpoint()
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (count <= 0) throw IOException("Source changed during preparation")
                        output.write(buffer, 0, count)
                        remaining -= count
                        inputProgress(before.size() - remaining, before.size())
                    }
                    if (input.read() != -1) throw IOException("Source changed during preparation")
                } finally { buffer.fill(0) }
            }
            val after = attributes(path)
            val current = Os.stat(path.path)
            if (after.size() != before.size() || after.lastModifiedTime() != before.lastModifiedTime() ||
                after.fileKey() != before.fileKey() || opened.st_dev != current.st_dev || opened.st_ino != current.st_ino)
                throw IOException("Source changed during preparation")
        }
        return copy
    }

    private fun attributes(path: File): BasicFileAttributes =
        Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    fun prefix(file: File): ByteArray = file.inputStream().use { input ->
        val header = ByteArray(minOf(file.length(), 64).toInt())
        java.io.DataInputStream(input).readFully(header)
        header
    }

    fun validateEncrypted(header: ByteArray, length: Long) {
        PasswordEnvelope.validateStructure(header, length, config.maxStoredBytes, config.maxDecodedBytes)
        // Legacy v1 is single-record GCM. Keep it on the existing, size-limited byte-array path.
        if (!StreamingEnvelope.recognizes(header) && !StreamingEnvelope.recognizesCompressed(header) &&
            length > DropboxSyncConfig.MAX_BYTES) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.SIZE)
    }

    fun encode(input: File, output: File, password: CharArray?) {
        val header = prefix(input)
        try {
            if (password == null && (PasswordEnvelope.recognizes(header) || BackupCompression.recognizes(header)))
                throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.MALFORMED)
        } finally { header.fill(0) }
        val frame = File(workspace, "write-frame")
        val data = if (config.compressionEnabled) {
            progress(BackupPayloadStage.COMPRESSING)
            input.inputStream().use { reader ->
                frame.outputStream().use { writer ->
                    BackupCompression.compress(reader, input.length(), writer, config.maxStoredBytes, checkpoint)
                }
            }
            frame
        } else input
        if (password != null) {
            progress(BackupPayloadStage.ENCRYPTING)
            data.inputStream().use { reader ->
                output.outputStream().use { writer ->
                    if (config.compressionEnabled)
                        StreamingEnvelope.encryptCompressedPayload(reader, data.length(), writer, password, config.maxStoredBytes, checkpoint)
                    else StreamingEnvelope.encrypt(reader, data.length(), writer, password, config.maxStoredBytes, checkpoint)
                }
            }
        } else {
            if (data.length() > config.maxStoredBytes) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.SIZE)
            if (!data.renameTo(output)) throw IOException("Could not stage output")
        }
    }

    fun decode(input: File, header: ByteArray, output: File, password: CharArray?) {
        if (PasswordEnvelope.recognizes(header)) validateEncrypted(header, input.length())
        when {
            StreamingEnvelope.recognizesCompressed(header) -> {
                val frame = File(workspace, "read-frame")
                input.inputStream().use { reader ->
                    frame.outputStream().use { writer ->
                        StreamingEnvelope.decryptCompressedPayload(reader, input.length(), writer, requireNotNull(password),
                            config.maxStoredBytes, checkpoint)
                    }
                }
                expand(frame, output)
            }
            StreamingEnvelope.recognizes(header) -> input.inputStream().use { reader ->
                output.outputStream().use { writer ->
                    StreamingEnvelope.decrypt(reader, input.length(), writer, requireNotNull(password), config.maxStoredBytes, checkpoint)
                }
            }
            PasswordEnvelope.recognizes(header) -> {
                val bytes = input.readBytes()
                try {
                    val decoded = PasswordEnvelope.decrypt(bytes, requireNotNull(password),
                        config.maxStoredBytes, config.maxDecodedBytes, checkpoint)
                    try { output.writeBytes(decoded) } finally { decoded.fill(0) }
                } finally { bytes.fill(0) }
            }
            BackupCompression.recognizes(header) -> expand(input, output)
            else -> {
                if (input.length() > config.maxDecodedBytes) throw PasswordEnvelope.Failure(PasswordEnvelope.Reason.SIZE)
                if (!input.renameTo(output)) throw IOException("Could not stage output")
            }
        }
    }

    private fun expand(frame: File, output: File) {
        frame.inputStream().use { reader ->
            output.outputStream().use { writer ->
                BackupCompression.decompress(reader, writer, frame.length(), config.maxDecodedBytes, checkpoint)
            }
        }
    }
}

/** A process lease keeps cleanup from deleting another live process's private operations. */
internal object ManualBackupWorkspace {
    private val leases = mutableMapOf<File, Pair<File, FileLock>>()

    @Synchronized
    fun open(root: File): File {
        leases[root]?.let { (directory, lease) ->
            if (directory.isDirectory) return directory
            lease.channel().close()
            leases.remove(root)
        }
        Files.createDirectories(root.toPath())
        FileChannel.open(File(root, ".lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { guard ->
            guard.lock().use {
                for (previous in root.listFiles().orEmpty()) {
                    if (!previous.name.startsWith("run-") || !Files.isDirectory(previous.toPath(), LinkOption.NOFOLLOW_LINKS))
                        continue
                    FileChannel.open(File(previous, ".lease").toPath(), StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { lease ->
                        lease.tryLock()?.use { removeManualWorkspace(previous) }
                    }
                }
                val process = Files.createTempDirectory(root.toPath(), "run-").toFile()
                val channel = FileChannel.open(File(process, ".lease").toPath(), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)
                try {
                    leases[root] = process to channel.lock()
                } catch (error: Exception) {
                    channel.close()
                    throw error
                }
                return process
            }
        }
    }
}

internal fun removeManualWorkspace(directory: File) {
    Files.walk(directory.toPath()).use { entries ->
        entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
