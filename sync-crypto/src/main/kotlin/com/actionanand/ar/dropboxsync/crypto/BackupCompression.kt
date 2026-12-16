package com.actionanand.ar.dropboxsync.crypto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater

/** Versioned GZIP framing shared by unencrypted backups and ARDS v3. */
object BackupCompression {
    private val magic = byteArrayOf(0x41, 0x52, 0x47, 0x5a, 0x0d, 0x0a, 0x1a, 0x0a)
    private const val bufferSize = 64 * 1024
    private const val arrayLimit = Int.MAX_VALUE - 8L
    const val HEADER_BYTES = 18
    // A GZIP header, the shortest DEFLATE stream, and a GZIP trailer.
    internal const val MINIMUM_FRAME_BYTES = HEADER_BYTES + 10 + 2 + 8

    fun recognizes(prefix: ByteArray): Boolean =
        prefix.size >= magic.size && magic.indices.all { prefix[it] == magic[it] }

    /** Conservative stored allowance for the library writer, including GZIP and frame overhead. */
    fun maximumStoredSize(decodedSize: Long): Long {
        if (decodedSize < 0) fail(PasswordEnvelope.Reason.MALFORMED)
        // Conservative for the default zlib deflater, including short and empty inputs.
        val overhead = decodedSize / 8 + decodedSize / 64 + 64 + HEADER_BYTES
        if (decodedSize > Long.MAX_VALUE - overhead) fail(PasswordEnvelope.Reason.SIZE)
        return decodedSize + overhead
    }

    fun compress(bytes: ByteArray, storedLimit: Long, checkpoint: () -> Unit = {}): ByteArray =
        SensitiveBuffer().use {
            compress(bytes.inputStream(), bytes.size.toLong(), it, minOf(storedLimit, arrayLimit), checkpoint)
            it.toByteArray()
        }

    fun decompress(bytes: ByteArray, decodedLimit: Long, checkpoint: () -> Unit = {}): ByteArray =
        SensitiveBuffer().use {
            decompress(bytes.inputStream(), it, bytes.size.toLong(), minOf(decodedLimit, arrayLimit), checkpoint)
            it.toByteArray()
        }

    /** The caller retains both streams and publishes the destination only on success. */
    fun compress(input: InputStream, decodedLength: Long, output: OutputStream,
        storedLimit: Long, checkpoint: () -> Unit = {}) {
        if (decodedLength < 0) fail(PasswordEnvelope.Reason.MALFORMED)
        val bounded = object : FilterOutputStream(output) {
            private var remaining = storedLimit
            override fun write(value: Int) {
                reserve(1)
                out.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, count: Int) {
                reserve(count)
                out.write(bytes, offset, count)
            }
            private fun reserve(count: Int) {
                if (count > remaining) fail(PasswordEnvelope.Reason.SIZE)
                remaining -= count
            }
            override fun close() = Unit
        }
        checkpoint()
        bounded.write(ByteBuffer.allocate(HEADER_BYTES).put(magic).put(1).put(1).putLong(decodedLength).array())
        val buffer = ByteArray(bufferSize)
        try {
            GZIPOutputStream(bounded, bufferSize).use { gzip ->
                var remaining = decodedLength
                while (remaining > 0) {
                    checkpoint()
                    val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (count <= 0) fail(PasswordEnvelope.Reason.MALFORMED)
                    gzip.write(buffer, 0, count)
                    remaining -= count
                }
                checkpoint()
                if (input.read() != -1) fail(PasswordEnvelope.Reason.MALFORMED)
            }
        } finally {
            buffer.fill(0)
        }
    }

    /** Inflate exactly one member into private scratch output. Both bounds are enforced while streaming. */
    fun decompress(input: InputStream, output: OutputStream, storedLimit: Long, decodedLimit: Long,
        checkpoint: () -> Unit = {}) {
        if (storedLimit < 0 || decodedLimit < 0) fail(PasswordEnvelope.Reason.SIZE)
        val bounded = object : FilterInputStream(input) {
            private var remaining = storedLimit
            override fun read(): Int {
                val value = this.`in`.read()
                if (value >= 0) consumed(1)
                return value
            }
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                val allowed = if (remaining < count) maxOf(1L, remaining + 1).toInt() else count
                return this.`in`.read(bytes, offset, minOf(count, allowed)).also { if (it > 0) consumed(it) }
            }
            private fun consumed(count: Int) {
                if (count > remaining) fail(PasswordEnvelope.Reason.SIZE)
                remaining -= count
            }
        }
        val source = PushbackInputStream(bounded, bufferSize)
        val data = DataInputStream(source)
        val compressed = ByteArray(bufferSize)
        val plain = ByteArray(bufferSize)
        val inflater = Inflater(true)
        try {
            checkpoint()
            val header = ByteArray(HEADER_BYTES).also(data::readFully)
            if (!recognizes(header)) fail(PasswordEnvelope.Reason.MALFORMED)
            if (header[8] != 1.toByte() || header[9] != 1.toByte()) fail(PasswordEnvelope.Reason.UNSUPPORTED)
            val declared = ByteBuffer.wrap(header).getLong(10)
            if (declared < 0) fail(PasswordEnvelope.Reason.MALFORMED)
            if (declared > decodedLimit) fail(PasswordEnvelope.Reason.SIZE)

            val gzip = ByteArray(10).also(data::readFully)
            if (!gzip.copyOf(4).contentEquals(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0)))
                fail(PasswordEnvelope.Reason.MALFORMED)
            val crc = CRC32()
            var remaining = declared
            var inputCount = 0
            while (!inflater.finished()) {
                checkpoint()
                if (inflater.needsInput()) {
                    inputCount = source.read(compressed)
                    if (inputCount <= 0) fail(PasswordEnvelope.Reason.MALFORMED)
                    inflater.setInput(compressed, 0, inputCount)
                }
                val count = inflater.inflate(plain)
                if (count.toLong() > remaining || (count == 0 && !inflater.finished() && !inflater.needsInput()))
                    fail(PasswordEnvelope.Reason.MALFORMED)
                output.write(plain, 0, count)
                crc.update(plain, 0, count)
                remaining -= count
            }
            source.unread(compressed, inputCount - inflater.remaining, inflater.remaining)
            val expectedCrc = Integer.reverseBytes(data.readInt()).toLong() and 0xffff_ffffL
            val expectedSize = Integer.reverseBytes(data.readInt()).toLong() and 0xffff_ffffL
            if (remaining != 0L || expectedCrc != crc.value || expectedSize != (declared and 0xffff_ffffL) ||
                source.read() != -1) fail(PasswordEnvelope.Reason.MALFORMED)
        } catch (_: EOFException) {
            fail(PasswordEnvelope.Reason.MALFORMED)
        } catch (_: DataFormatException) {
            fail(PasswordEnvelope.Reason.MALFORMED)
        } finally {
            inflater.end()
            plain.fill(0)
            compressed.fill(0)
        }
    }

    private fun fail(reason: PasswordEnvelope.Reason): Nothing = throw PasswordEnvelope.Failure(reason)
}

/** Scratch owned by the codec, never wraps caller-owned arrays. */
internal class SensitiveBuffer : ByteArrayOutputStream() {
    fun inputStream() = ByteArrayInputStream(buf, 0, count)

    override fun close() {
        buf.fill(0)
        reset()
    }
}
