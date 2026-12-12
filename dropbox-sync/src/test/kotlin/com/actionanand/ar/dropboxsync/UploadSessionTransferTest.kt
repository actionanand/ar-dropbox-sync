package com.actionanand.ar.dropboxsync

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UploadSessionTransferTest {
    @get:Rule val folder = TemporaryFolder()
    private val chunk = 8L * 1024 * 1024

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

    private fun payload(): File = folder.newFile("payload").also { file ->
        RandomAccessFile(file, "rw").use {
            it.write(17)
            it.seek(chunk)
            it.write(42)
        }
    }
}
