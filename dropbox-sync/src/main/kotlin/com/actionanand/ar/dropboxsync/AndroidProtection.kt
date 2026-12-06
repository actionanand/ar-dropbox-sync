package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope

internal class AndroidProtection(private val limit: Long) : BackupProtection {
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

    private inline fun protect(action: () -> ByteArray): ByteArray = try {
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
    }
}
