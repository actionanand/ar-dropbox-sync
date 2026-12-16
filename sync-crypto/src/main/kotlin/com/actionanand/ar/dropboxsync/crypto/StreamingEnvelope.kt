package com.actionanand.ar.dropboxsync.crypto

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** ARDS v2 and v3, fixed-size independently authenticated records and an authenticated terminal record. */
object StreamingEnvelope {
    private val magic = byteArrayOf(0x41, 0x52, 0x44, 0x53, 0x0d, 0x0a, 0x1a, 0x0a)
    private val random = SecureRandom()
    private const val segment = 1024 * 1024
    private const val tag = 16
    private const val headerSize = 8 + 1 + 4 + 16 + 8 + 8
    private const val iterations = 600_000

    fun recognizes(prefix: ByteArray): Boolean = recognizes(prefix, 2)

    fun recognizesCompressed(prefix: ByteArray): Boolean = recognizes(prefix, 3)

    private fun recognizes(prefix: ByteArray, version: Byte): Boolean = prefix.size >= 9 &&
        magic.indices.all { prefix[it] == magic[it] } && prefix[8] == version

    private fun records(length: Long): Long {
        if (length < 0) fail(PasswordEnvelope.Reason.MALFORMED)
        val count = length / segment + if (length % segment != 0L) 1 else 0
        if (count > 0xffff_ffffL) fail(PasswordEnvelope.Reason.SIZE)
        return count
    }

    fun storedSize(plaintextSize: Long): Long =
        plaintextSize + headerSize + (records(plaintextSize) + 1) * tag

    fun encrypt(input: InputStream, length: Long, output: OutputStream, password: CharArray,
        limit: Long, checkpoint: () -> Unit = {}) =
        encrypt(input, length, output, password, limit, 2, checkpoint)

    /** Encrypt an ARGZ frame as ARDS v3. The caller owns the streams. */
    fun encryptCompressedPayload(input: InputStream, length: Long, output: OutputStream, password: CharArray,
        limit: Long, checkpoint: () -> Unit = {}) =
        encrypt(input, length, output, password, limit, 3, checkpoint)

    private fun encrypt(input: InputStream, length: Long, output: OutputStream, password: CharArray,
        limit: Long, version: Byte, checkpoint: () -> Unit) {
        if (storedSize(length) > limit) fail(PasswordEnvelope.Reason.SIZE)
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(8).also(random::nextBytes)
        val header = ByteBuffer.allocate(headerSize).put(magic).put(version).putInt(iterations)
            .put(salt).put(nonce).putLong(length).array()
        output.write(header)
        transform(input, output, header, salt, nonce, length, password, true, checkpoint)
    }

    /** Write only to a private scratch destination. Publish it after this method returns successfully. */
    fun decrypt(input: InputStream, storedLength: Long, output: OutputStream, password: CharArray,
        limit: Long, checkpoint: () -> Unit = {}) =
        decrypt(input, storedLength, output, password, limit, 2, Long.MAX_VALUE, checkpoint)

    /** Authenticate the complete ARDS v3 envelope into private ARGZ scratch output. */
    fun decryptCompressedPayload(input: InputStream, storedLength: Long, output: OutputStream, password: CharArray,
        limit: Long, checkpoint: () -> Unit = {}) =
        decrypt(input, storedLength, output, password, limit, 3, Long.MAX_VALUE, checkpoint)

    internal fun decryptLegacy(input: InputStream, storedLength: Long, output: OutputStream, password: CharArray,
        limit: Long, decodedLimit: Long, checkpoint: () -> Unit) =
        decrypt(input, storedLength, output, password, limit, 2, decodedLimit, checkpoint)

    private fun decrypt(input: InputStream, storedLength: Long, output: OutputStream, password: CharArray,
        limit: Long, version: Byte, decodedLimit: Long, checkpoint: () -> Unit) {
        if (storedLength > limit) fail(PasswordEnvelope.Reason.SIZE)
        val source = DataInputStream(input)
        val header = ByteArray(headerSize)
        try { source.readFully(header) } catch (_: EOFException) { fail(PasswordEnvelope.Reason.MALFORMED) }
        val length = validateHeader(header, storedLength, version, decodedLimit)
        val fields = ByteBuffer.wrap(header).apply { position(13) }
        val salt = ByteArray(16).also { fields.get(it) }
        val nonce = ByteArray(8).also { fields.get(it) }
        transform(source, output, header, salt, nonce, length, password, false, checkpoint)
    }

    internal fun validateHeader(header: ByteArray, storedLength: Long, version: Byte, decodedLimit: Long): Long {
        if (header.size < headerSize) fail(PasswordEnvelope.Reason.MALFORMED)
        if (!recognizes(header, version) || ByteBuffer.wrap(header).getInt(9) != iterations)
            fail(PasswordEnvelope.Reason.UNSUPPORTED)
        val length = ByteBuffer.wrap(header).getLong(37)
        if (storedSize(length) != storedLength) fail(PasswordEnvelope.Reason.MALFORMED)
        if (length > decodedLimit) fail(PasswordEnvelope.Reason.SIZE)
        return length
    }

    private fun transform(input: InputStream, output: OutputStream, header: ByteArray, salt: ByteArray,
        nonce: ByteArray, length: Long, password: CharArray, encrypting: Boolean, checkpoint: () -> Unit) {
        if (!PasswordEnvelope.validNewPassword(password)) fail(PasswordEnvelope.Reason.PASSWORD)
        checkpoint()
        val domain = "ARDS-v${header[8]}".toByteArray(Charsets.US_ASCII)
        val spec = PBEKeySpec(password, domain + salt, iterations, 256)
        val buffer = ByteArray(segment + tag)
        var key: ByteArray? = null
        try {
            val rawKey = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            key = rawKey
            val secret = SecretKeySpec(rawKey, "AES")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val source = DataInputStream(input)
            val count = records(length)
            var remaining = length
            for (index in 0..count) {
                checkpoint()
                val plainBytes = minOf(remaining, segment.toLong()).toInt()
                val inputBytes = plainBytes + if (encrypting) 0 else tag
                source.readFully(buffer, 0, inputBytes)
                val iv = ByteBuffer.allocate(12).put(nonce).putInt(index.toInt()).array()
                cipher.init(if (encrypting) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv))
                cipher.updateAAD(header)
                val result = cipher.doFinal(buffer, 0, inputBytes)
                try { output.write(result) } finally { result.fill(0) }
                remaining -= plainBytes
            }
            checkpoint()
            if (source.read() != -1) fail(PasswordEnvelope.Reason.MALFORMED)
        } catch (_: EOFException) {
            fail(PasswordEnvelope.Reason.MALFORMED)
        } catch (_: AEADBadTagException) {
            fail(PasswordEnvelope.Reason.AUTHENTICATION)
        } catch (error: PasswordEnvelope.Failure) {
            throw error
        } catch (_: GeneralSecurityException) {
            fail(PasswordEnvelope.Reason.CRYPTO)
        } finally {
            spec.clearPassword()
            key?.fill(0)
            buffer.fill(0)
        }
    }

    private fun fail(reason: PasswordEnvelope.Reason): Nothing = throw PasswordEnvelope.Failure(reason)
}
