package com.actionanand.ar.dropboxsync.crypto

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Properties
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.zip.GZIPOutputStream
import kotlin.test.*

class BackupCompressionTest {
    private val password = "Sól-सुरक्षित-🔒-backup".toCharArray()
    private val limit = 8L * 1024 * 1024
    private val text = "தமிழ் · संस्कृतम् · 🌿\n".repeat(2000).encodeToByteArray()

    @OptIn(ExperimentalStdlibApi::class)
    @Test fun independentNodeVectorAndNativeOutput() {
        val fixture = Properties().apply {
            requireNotNull(this@BackupCompressionTest.javaClass.getResourceAsStream("/backup-compression.properties")).use(::load)
        }
        val plain = fixture.getProperty("plaintext").hexToByteArray()
        val secret = fixture.getProperty("passwordUtf8").hexToByteArray().decodeToString().toCharArray()
        assertContentEquals(plain, BackupCompression.decompress(fixture.getProperty("frame").hexToByteArray(), limit))
        assertContentEquals(plain, PasswordEnvelope.decrypt(fixture.getProperty("envelope").hexToByteArray(), secret, limit))
        System.getenv("AR_NATIVE_COMPRESSION_VECTOR")?.let {
            File(it).writeBytes(PasswordEnvelope.encrypt(plain, secret, limit, true))
        }
    }

    @Test fun writesLegacyByDefaultAndReadsLegacyV1AndV2() {
        for (envelope in listOf(PasswordEnvelope.encrypt(text, password, limit),
            PasswordEnvelope.encrypt(text, password, limit, false))) {
            assertEquals(1, envelope[8].toInt())
            assertContentEquals(text, PasswordEnvelope.decrypt(envelope, password, limit))
        }
        val legacy = ByteArrayOutputStream().apply {
            StreamingEnvelope.encrypt(text.inputStream(), text.size.toLong(), this, password, limit)
        }.toByteArray()
        assertTrue(StreamingEnvelope.recognizes(legacy))
        assertContentEquals(text, PasswordEnvelope.decrypt(legacy, password, limit))
    }

    @Test fun emptyUnicodeAndOpaqueGzipRoundTripWithoutMutatingCallerBuffers() {
        val gzip = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(text) } }.toByteArray()
        assertFalse(BackupCompression.recognizes(gzip))
        for (plain in listOf(byteArrayOf(), text, gzip)) {
            val original = plain.copyOf()
            val originalPassword = password.copyOf()
            val frame = BackupCompression.compress(plain, BackupCompression.maximumStoredSize(plain.size.toLong()))
            assertContentEquals(plain, BackupCompression.decompress(frame, plain.size.toLong()))
            val encrypted = PasswordEnvelope.encrypt(plain, password, limit, true)
            val stored = encrypted.copyOf()
            assertTrue(StreamingEnvelope.recognizesCompressed(encrypted))
            assertFalse(StreamingEnvelope.recognizes(encrypted))
            assertContentEquals(plain, PasswordEnvelope.decrypt(encrypted, password, limit, plain.size.toLong()))
            assertContentEquals(stored, encrypted)
            assertContentEquals(original, plain)
            assertContentEquals(originalPassword, password)
        }
    }

    @Test fun multipleRecordsRequireAllAuthenticationBeforeReturningDecodedBytes() {
        val bytes = ByteArray(2 * 1024 * 1024 + 137).also(Random(943)::nextBytes)
        val encrypted = PasswordEnvelope.encrypt(bytes, password, limit, true)
        assertTrue(ByteBuffer.wrap(encrypted).getLong(37) > 2L * 1024 * 1024)
        assertContentEquals(bytes, PasswordEnvelope.decrypt(encrypted, password, limit))
        failure(PasswordEnvelope.Reason.AUTHENTICATION) {
            PasswordEnvelope.decrypt(encrypted, charArrayOf('x'), limit)
        }
        for (position in listOf(13, 45 + 8, encrypted.lastIndex)) {
            val changed = encrypted.copyOf().also { it[position] = (it[position].toInt() xor 1).toByte() }
            failure(PasswordEnvelope.Reason.AUTHENTICATION) { PasswordEnvelope.decrypt(changed, password, limit) }
        }
        for (changed in listOf(encrypted.copyOf(encrypted.size - 16), encrypted + 0.toByte())) {
            failure(PasswordEnvelope.Reason.MALFORMED) { PasswordEnvelope.decrypt(changed, password, limit) }
        }
        failure(PasswordEnvelope.Reason.SIZE) { StreamingEnvelope.storedSize(Long.MAX_VALUE) }
        failure(PasswordEnvelope.Reason.UNSUPPORTED) {
            PasswordEnvelope.decrypt(encrypted.copyOf().also { it[8] = 127 }, password, limit)
        }
    }

    @Test fun malformedFrameNeverReturnsDecodedBytes() {
        val frame = BackupCompression.compress(text, limit)
        for (position in listOf(8, 9)) {
            failure(PasswordEnvelope.Reason.UNSUPPORTED) {
                BackupCompression.decompress(frame.copyOf().also { it[position] = 7 }, limit)
            }
        }
        val invalidSizes = listOf(-1L, text.size - 1L, text.size + 1L).map { declared ->
            frame.copyOf().also { ByteBuffer.wrap(it).putLong(10, declared) }
        }
        val invalidGzip = listOf(
            frame.copyOf(8), frame.copyOf(frame.size - 1), frame + 0.toByte(),
            frame + frame.copyOfRange(BackupCompression.HEADER_BYTES, frame.size),
            frame.copyOf().also { it[21] = 4 },
            frame.copyOf().also { it[it.size - 8] = (it[it.size - 8].toInt() xor 1).toByte() },
            frame.copyOf().also { it[it.size - 4] = (it[it.size - 4].toInt() xor 1).toByte() },
        )
        for (invalid in invalidSizes + invalidGzip) {
            failure(PasswordEnvelope.Reason.MALFORMED) { BackupCompression.decompress(invalid, limit) }
        }
        val huge = frame.copyOf().also { ByteBuffer.wrap(it).putLong(10, Long.MAX_VALUE) }
        failure(PasswordEnvelope.Reason.SIZE) { BackupCompression.decompress(huge, limit) }
        failure(PasswordEnvelope.Reason.SIZE) { BackupCompression.decompress(frame, text.size - 1L) }
        failure(PasswordEnvelope.Reason.SIZE) { BackupCompression.compress(text, frame.size - 1L) }
        failure(PasswordEnvelope.Reason.SIZE) { BackupCompression.maximumStoredSize(Long.MAX_VALUE) }
        val encrypted = PasswordEnvelope.encrypt(text, password, limit, true)
        failure(PasswordEnvelope.Reason.SIZE) { PasswordEnvelope.decrypt(encrypted, password, limit, text.size - 1L) }
        assertContentEquals(text, PasswordEnvelope.decrypt(encrypted, password, encrypted.size.toLong(), text.size.toLong()))
        val unknownCodec = frame.copyOf().also { it[9] = 127 }
        val authenticated = ByteArrayOutputStream().apply {
            StreamingEnvelope.encryptCompressedPayload(unknownCodec.inputStream(), unknownCodec.size.toLong(),
                this, password, limit)
        }.toByteArray()
        failure(PasswordEnvelope.Reason.UNSUPPORTED) { PasswordEnvelope.decrypt(authenticated, password, limit) }
    }

    @Test fun codecChecksCancellationWhileProcessing() {
        val frame = BackupCompression.compress(text, limit)
        for (operation in listOf<(()->Unit) -> Unit>(
            { BackupCompression.compress(text, limit, it) },
            { BackupCompression.decompress(frame, limit, it) },
        )) {
            var checks = 0
            assertFailsWith<CancellationException> { operation { if (++checks == 3) throw CancellationException() } }
        }
    }

    @Test fun syntheticProductionSizeComparison() {
        val transactions = (0 until 24_000).joinToString(",", "[", "]") { id ->
            """{"id":$id,"type":"purchase","currency":"INR","amountMinor":${id % 12000},"status":"posted"}"""
        }.encodeToByteArray()
        val media = ByteArray(transactions.size).also(Random(891)::nextBytes)
        for ((name, bytes) in listOf("transactions" to transactions, "incompressible media" to media)) {
            val start = System.nanoTime()
            val frame = BackupCompression.compress(bytes, limit)
            val gzipMillis = (System.nanoTime() - start) / 1_000_000
            val compressed = PasswordEnvelope.encrypt(bytes, password, limit, true)
            val uncompressed = PasswordEnvelope.encrypt(bytes, password, limit)
            println("BENCHMARK $name original=${bytes.size} gzip=${frame.size - BackupCompression.HEADER_BYTES} " +
                "frame=${frame.size} encrypted=${compressed.size} legacy=${uncompressed.size} gzipMs=$gzipMillis")
            assertContentEquals(bytes, PasswordEnvelope.decrypt(compressed, password, limit))
        }
    }

    private fun failure(reason: PasswordEnvelope.Reason, action: () -> Unit) {
        assertEquals(reason, assertFailsWith<PasswordEnvelope.Failure>(block = action).reason)
    }
}
