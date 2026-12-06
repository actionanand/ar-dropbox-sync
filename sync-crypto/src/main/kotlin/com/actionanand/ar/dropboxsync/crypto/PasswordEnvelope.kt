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
    private val random = SecureRandom()

    enum class Reason { MALFORMED, UNSUPPORTED, AUTHENTICATION, SIZE, PASSWORD, CRYPTO }
    class Failure(val reason: Reason) : GeneralSecurityException(reason.name)

    fun recognizes(bytes: ByteArray): Boolean =
        bytes.size >= magic.size && magic.indices.all { bytes[it] == magic[it] }

    fun validNewPassword(password: CharArray): Boolean = password.size in 12..256 &&
        password.any { !it.isWhitespace() } && Charsets.UTF_8.newEncoder().canEncode(CharBuffer.wrap(password))

    fun encrypt(plaintext: ByteArray, password: CharArray, limit: Long): ByteArray {
        if (!validNewPassword(password)) throw Failure(Reason.PASSWORD)
        if (plaintext.size.toLong() + HEADER_BYTES + TAG_BYTES > limit) throw Failure(Reason.SIZE)
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(HEADER_BYTES).put(magic).put(VERSION).putInt(ITERATIONS)
            .put(salt).put(nonce).array()
        return header + crypt(Cipher.ENCRYPT_MODE, password, salt, nonce, header, plaintext, 0)
    }

    fun decrypt(envelope: ByteArray, password: CharArray, limit: Long): ByteArray {
        if (envelope.size.toLong() > limit) throw Failure(Reason.SIZE)
        if (!recognizes(envelope) || envelope.size < HEADER_BYTES + TAG_BYTES) throw Failure(Reason.MALFORMED)
        if (password.isEmpty() || password.size > 256) throw Failure(Reason.PASSWORD)
        val header = envelope.copyOf(HEADER_BYTES)
        val fields = ByteBuffer.wrap(header, magic.size, HEADER_BYTES - magic.size)
        if (fields.get() != VERSION) throw Failure(Reason.UNSUPPORTED)
        if (fields.int != ITERATIONS) throw Failure(Reason.UNSUPPORTED)
        val salt = ByteArray(SALT_BYTES).also { fields.get(it) }
        val nonce = ByteArray(NONCE_BYTES).also { fields.get(it) }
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
