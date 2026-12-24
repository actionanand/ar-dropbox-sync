package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.dropbox.core.NetworkIOException
import com.dropbox.core.RateLimitException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UploadSessionTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val chunk = 8L * 1024 * 1024

    @Test fun providerPreservesTheDropboxRetryDeadline() {
        val failure = assertFailsWith<SyncException> {
            provider { throw RateLimitException("fixture", "rate limited", 19, TimeUnit.SECONDS) }
        }
        assertEquals(SyncError.RATE_LIMITED, failure.error)
        assertEquals(19_000L, failure.retryAfterMillis)
    }

    @Test fun providerDistinguishesConnectionLossFromDeliberateCancellation() {
        assertEquals(SyncError.NETWORK, assertFailsWith<SyncException> {
            provider { throw NetworkIOException(IOException("fixture link disconnected")) }
        }.error)
        val cancelled = CancellationException("fixture cancelled")
        assertEquals(cancelled, assertFailsWith<CancellationException> { provider { throw cancelled } })
    }

    @Test fun reopensSavedOffsetAfterCancellationAndRecoversLostAppendResponse() {
        val payload = payload()
        val disk = folder.newFile("checkpoint")
        fun persist(point: UploadCheckpoint) = disk.writeText("${point.session}\n${point.offset}")
        assertFailsWith<CancellationException> {
            transferUploadSession(payload, payload.length(), UploadCheckpoint(), start = { "original" },
                append = { point, _, _ ->
                    if (point.offset == 0L) AppendResult.Accepted else throw CancellationException("response lost")
                }, persist = ::persist, progress = {}, checkpoint = {})
        }
        val (session, offset) = disk.readLines()
        assertEquals(chunk, offset.toLong())
        val result = transferUploadSession(payload, payload.length(), UploadCheckpoint(session, offset.toLong()),
            start = { error("Expected to reuse original session") }, append = { point, buffer, count ->
                assertEquals("original", point.session)
                assertEquals(chunk, point.offset)
                assertEquals(1, count)
                assertEquals(42, buffer[0].toInt())
                AppendResult.IncorrectOffset(point.offset + count)
            }, persist = ::persist, progress = {}, checkpoint = {})
        assertEquals(UploadCheckpoint("original", payload.length()), result)
    }

    @Test fun expiredSessionRestartsWithOriginalPayloadFromZero() {
        val payload = payload()
        val updates = mutableListOf<UploadCheckpoint>()
        val result = transferUploadSession(payload, payload.length(), UploadCheckpoint("expired", chunk),
            start = { "replacement" }, append = { point, buffer, _ ->
                if (point.session == "expired") AppendResult.Expired else {
                    assertEquals(if (point.offset == 0L) 17 else 42, buffer[0].toInt())
                    AppendResult.Accepted
                }
            }, persist = updates::add, progress = {}, checkpoint = {})
        assertEquals(listOf(UploadCheckpoint("replacement"), UploadCheckpoint("replacement", chunk), result), updates)
        assertEquals(UploadCheckpoint("replacement", payload.length()), result)
    }

    @Test fun storedCompressionOutputAboveThresholdResumesAtConfirmedOffsetAndVerifiesHash() {
        val source = folder.newFile("incompressible")
        val random = Random(150)
        val block = ByteArray(1024 * 1024)
        source.outputStream().use { sink ->
            repeat(129) {
                random.nextBytes(block)
                sink.write(block)
            }
        }
        val stored = folder.newFile("backup")
        source.inputStream().use { input ->
            stored.outputStream().use { output ->
                BackupCompression.compress(input, source.length(), output, 140L * 1024 * 1024)
            }
        }
        assertTrue(stored.length() > 128L * 1024 * 1024)
        val received = folder.newFile("provider")
        var saved = UploadCheckpoint()
        val progress = mutableListOf<Long>()
        fun append(point: UploadCheckpoint, bytes: ByteArray, count: Int): AppendResult {
            if (point.offset != received.length()) return AppendResult.IncorrectOffset(received.length())
            FileOutputStream(received, true).use { it.write(bytes, 0, count) }
            return AppendResult.Accepted
        }
        assertEquals(SyncError.NETWORK, assertFailsWith<SyncException> {
            transferUploadSession(stored, stored.length(), saved, start = { "fixture-session" },
                append = { point, bytes, count ->
                    val response = append(point, bytes, count)
                    if (point.offset == chunk) throw SyncException(SyncError.NETWORK)
                    response
                }, persist = { saved = it }, progress = progress::add, checkpoint = {})
        }.error)
        assertEquals(chunk, saved.offset)
        assertEquals(2 * chunk, received.length())
        val result = transferUploadSession(stored, stored.length(), saved,
            start = { error("Retry must preserve the upload session") }, append = ::append,
            persist = { saved = it }, progress = progress::add, checkpoint = {})
        assertEquals(stored.length(), result.offset)
        assertEquals(stored.length(), received.length())
        assertEquals((0L..stored.length() step chunk).toList() + stored.length(), progress.distinct())
        assertEquals(stored.inputStream().use { DropboxContentHash.of(it) },
            received.inputStream().use { DropboxContentHash.of(it) })
    }

    private fun payload(): File = folder.newFile("payload").also { file ->
        RandomAccessFile(file, "rw").use {
            it.write(17)
            it.seek(chunk)
            it.write(42)
        }
    }
}
