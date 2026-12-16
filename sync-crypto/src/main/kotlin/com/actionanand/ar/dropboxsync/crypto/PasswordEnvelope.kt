package com.actionanand.ar.dropboxsync.crypto

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object PasswordEnvelope {
    private val magic = byteArrayOf(0x41, 0x52, 0x44, 0x53, 0x0d, 0x0a, 0x1a, 0x0a)
    private const val VERSION: Byte = 1
    private const val ITERATIONS = 600_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val TAG_BYTES = 16
    private const val HEADER_BYTES = 8 + 1 + 4 + SALT_BYTES + NONCE_BYTES
    const val V1_OVERHEAD_BYTES = HEADER_BYTES + TAG_BYTES
    private val random = SecureRandom()

    enum class Reason { MALFORMED, UNSUPPORTED, AUTHENTICATION, SIZE, PASSWORD, CRYPTO }
    class Failure(val reason: Reason) : GeneralSecurityException(reason.name)

    fun recognizes(bytes: ByteArray): Boolean =
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    /** Vault format permits a 64 KiB record, including its 29-byte authenticated wrapper. */
    const val MAX_PASSWORD_UTF8_BYTES = 65_507

    fun validNewPassword(password: CharArray, minimumLength: Int? = null): Boolean =
        password.size >= (minimumLength ?: 1) && validPassword(password)

    private fun validPassword(password: CharArray): Boolean {
        if (password.isEmpty() || password.size > MAX_PASSWORD_UTF8_BYTES ||
            !Charsets.UTF_8.newEncoder().canEncode(CharBuffer.wrap(password))) return false
        // Count UTF-8 bytes without creating another copy of the secret.
        var bytes = 0
        var index = 0
        while (index < password.size) {
            val ch = password[index++]
            bytes += when {
                ch.isHighSurrogate() -> { index++; 4 }
                ch.code < 0x80 -> 1
                ch.code < 0x800 -> 2
                else -> 3
            }
            if (bytes > MAX_PASSWORD_UTF8_BYTES) return false
        }
        return true
    }

    fun encrypt(plaintext: ByteArray, password: CharArray, limit: Long): ByteArray {
        if (!validNewPassword(password)) throw Failure(Reason.PASSWORD)
        if (plaintext.size.toLong() + HEADER_BYTES + TAG_BYTES > limit) throw Failure(Reason.SIZE)
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(magic).put(VERSION).putInt(ITERATIONS)
            .put(salt).put(nonce).array()
        return header + crypt(Cipher.ENCRYPT_MODE, password, salt, nonce, header, plaintext, 0)
    }

    /** Compress before encryption when requested. Caller buffers remain unchanged. */
    fun encrypt(plaintext: ByteArray, password: CharArray, limit: Long, compressionEnabled: Boolean,
        decodedLimit: Long = limit, checkpoint: () -> Unit = {}): ByteArray {
        if (plaintext.size.toLong() > decodedLimit) throw Failure(Reason.SIZE)
        if (!compressionEnabled) {
            checkpoint()
            return encrypt(plaintext, password, limit)
        }
        if (!validPassword(password)) throw Failure(Reason.PASSWORD)
        val arrayLimit = minOf(limit, Int.MAX_VALUE - 8L)
        val frame = BackupCompression.compress(plaintext, arrayLimit, checkpoint)
        try {
            return SensitiveBuffer().use {
                StreamingEnvelope.encryptCompressedPayload(frame.inputStream(), frame.size.toLong(), it,
                    password, arrayLimit, checkpoint)
                it.toByteArray()
            }
        } finally {
            frame.fill(0)
        }
    }

    fun decrypt(envelope: ByteArray, password: CharArray, limit: Long): ByteArray =
        decrypt(envelope, password, limit, limit)

    /** Check public framing and lengths before asking for a password. This does not authenticate any bytes. */
    fun validateStructure(prefix: ByteArray, storedLength: Long, limit: Long, decodedLimit: Long) {
        if (storedLength > limit || decodedLimit < 0) throw Failure(Reason.SIZE)
        if (!recognizes(prefix) || prefix.size < 13 || storedLength < V1_OVERHEAD_BYTES)
            throw Failure(Reason.MALFORMED)
        when (prefix[8]) {
            VERSION -> {
                if (prefix.size < HEADER_BYTES) throw Failure(Reason.MALFORMED)
                if (ByteBuffer.wrap(prefix).getInt(9) != ITERATIONS) throw Failure(Reason.UNSUPPORTED)
                if (storedLength - V1_OVERHEAD_BYTES > decodedLimit) throw Failure(Reason.SIZE)
            }
            2.toByte() -> StreamingEnvelope.validateHeader(prefix, storedLength, 2, decodedLimit)
            3.toByte() -> {
                val frameLength = StreamingEnvelope.validateHeader(prefix, storedLength, 3, Long.MAX_VALUE)
                if (frameLength < BackupCompression.MINIMUM_FRAME_BYTES) throw Failure(Reason.MALFORMED)
            }
            else -> throw Failure(Reason.UNSUPPORTED)
        }
    }

    /** Read supported ARDS versions independently of the current write option. */
    fun decrypt(envelope: ByteArray, password: CharArray, limit: Long, decodedLimit: Long,
        checkpoint: () -> Unit = {}): ByteArray {
        validateStructure(envelope, envelope.size.toLong(), limit, decodedLimit)
        if (!validPassword(password)) throw Failure(Reason.PASSWORD)
        if (StreamingEnvelope.recognizesCompressed(envelope)) {
            return SensitiveBuffer().use { frame ->
                StreamingEnvelope.decryptCompressedPayload(envelope.inputStream(), envelope.size.toLong(), frame,
                    password, limit, checkpoint)
                SensitiveBuffer().use { decoded ->
                    BackupCompression.decompress(frame.inputStream(), decoded, frame.size().toLong(),
                        minOf(decodedLimit, Int.MAX_VALUE - 8L), checkpoint)
                    decoded.toByteArray()
                }
            }
        }
        if (StreamingEnvelope.recognizes(envelope)) {
            return SensitiveBuffer().use {
                StreamingEnvelope.decryptLegacy(envelope.inputStream(), envelope.size.toLong(), it, password,
                    limit, decodedLimit, checkpoint)
                it.toByteArray()
            }
        }
        val header = envelope.copyOf(HEADER_BYTES)
        val fields = ByteBuffer.wrap(header).apply { position(13) }
        val salt = ByteArray(SALT_BYTES).also { fields.get(it) }
        val nonce = ByteArray(NONCE_BYTES).also { fields.get(it) }
        checkpoint()
        return crypt(Cipher.DECRYPT_MODE, password, salt, nonce, header, envelope, HEADER_BYTES)
    }

    private fun crypt(
        mode: Int,
        password: CharArray,
        salt: ByteArray,
        nonce: ByteArray,
        header: ByteArray,
        input: ByteArray,
        offset: Int,
    ): ByteArray {
        val specification = PBEKeySpec(password, salt, ITERATIONS, 256)
        try {
            val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).encoded
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
                cipher.updateAAD(header)
                return cipher.doFinal(input, offset, input.size - offset)
            } finally {
                key.fill(0)
            }
        } catch (_: AEADBadTagException) {
            throw Failure(Reason.AUTHENTICATION)
        } catch (_: GeneralSecurityException) {
            throw Failure(Reason.CRYPTO)
        } finally {
            specification.clearPassword()
        }
    }
}
