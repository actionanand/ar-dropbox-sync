package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.io.File
import java.io.DataInputStream
import java.io.IOException

internal class AndroidProtection(private val limit: Long) : StreamingBackupProtection {
    override fun encrypted(bytes: ByteArray): Boolean = PasswordEnvelope.recognizes(bytes)

    override fun decode(bytes: ByteArray, password: CharArray?): ByteArray {
        if (!encrypted(bytes)) return bytes
        if (password == null) throw SyncException(SyncError.PASSWORD_REQUIRED)
        return protect { PasswordEnvelope.decrypt(bytes, password, limit) }
    }

    override fun encode(bytes: ByteArray, password: CharArray?): ByteArray {
        if (password == null) {
            if (encrypted(bytes)) throw SyncException(SyncError.INVALID_BACKUP)
            return bytes
        }
        return protect { PasswordEnvelope.encrypt(bytes, password, limit) }
    }

    override fun isStreaming(source: File): Boolean {
        if (source.length() < 9) return false
        val prefix = ByteArray(9)
        DataInputStream(source.inputStream()).use { it.readFully(prefix) }
        return StreamingEnvelope.recognizes(prefix)
    }

    override fun encryptFile(source: File, destination: File, password: CharArray, limit: Long,
        checkpoint: () -> Unit) = protect {
        val size = StreamingEnvelope.storedSize(source.length())
        if (size > limit) throw SyncException(SyncError.TOO_LARGE)
        if (size > (destination.parentFile?.usableSpace ?: 0L)) throw SyncException(SyncError.STORAGE)
        source.inputStream().use { input ->
            destination.outputStream().use { StreamingEnvelope.encrypt(input, source.length(), it, password, limit, checkpoint) }
        }
    }

    override fun decryptFile(source: File, destination: File, password: CharArray, limit: Long,
        checkpoint: () -> Unit) = protect {
        if (source.length() > (destination.parentFile?.usableSpace ?: 0L)) throw SyncException(SyncError.STORAGE)
        source.inputStream().use { input ->
            destination.outputStream().use { StreamingEnvelope.decrypt(input, source.length(), it, password, limit, checkpoint) }
        }
    }

    private inline fun <T> protect(action: () -> T): T = try {
        action()
    } catch (error: PasswordEnvelope.Failure) {
        throw SyncException(when (error.reason) {
            PasswordEnvelope.Reason.SIZE -> SyncError.TOO_LARGE
            PasswordEnvelope.Reason.PASSWORD -> SyncError.PASSWORD_POLICY
            PasswordEnvelope.Reason.AUTHENTICATION -> SyncError.INCORRECT_PASSWORD_OR_TAMPERED
            PasswordEnvelope.Reason.UNSUPPORTED -> SyncError.UNSUPPORTED_ENCRYPTION
            PasswordEnvelope.Reason.MALFORMED -> SyncError.INVALID_BACKUP
            PasswordEnvelope.Reason.CRYPTO -> SyncError.STORAGE
        })
    } catch (_: IOException) {
        throw SyncException(SyncError.STORAGE)
    }
}
