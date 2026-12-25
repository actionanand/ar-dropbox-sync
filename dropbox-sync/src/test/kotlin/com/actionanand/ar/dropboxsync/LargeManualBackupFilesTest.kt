package com.actionanand.ar.dropboxsync

import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.io.File
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LargeManualBackupFilesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun streamsCompressedEncryptedMediaAndTransactionsOver128MiB() = roundTrip(true)
    @Test fun streamsUncompressedEncryptedMediaAndTransactionsOver128MiB() = roundTrip(false)

    private fun roundTrip(compress: Boolean) {
        val size = 129L * 1024 * 1024
        val workspace = folder.newFolder()
        val source = File(workspace, "synthetic")
        val encoded = File(workspace, "portable")
        val restored = File(workspace, "restored")
        val config = ManualBackupPasswordConfig("synthetic", size + 2 * 1024 * 1024, size,
            compressionEnabled = compress)
        val stages = mutableSetOf<BackupPayloadStage>()
        val codec = ManualBackupFiles(config, workspace, {}, { stages.add(it) })
        val password = "Synthetic-transaction-media".toCharArray()
        val started = System.nanoTime()
        try {
            val random = Random(160)
            val media = ByteArray(1024 * 1024)
            val transactions = """{"id":203,"description":"Synthetic receipt","amount":42}"""
                .repeat(1024 * 1024 / 55 + 1).encodeToByteArray().copyOf(media.size)
            source.outputStream().use { output ->
                repeat(129) { index ->
                    random.nextBytes(media)
                    output.write(if (index < 100) media else transactions)
                }
            }
            assertEquals(size, source.length())
            codec.encode(source, encoded, password)
            val header = codec.prefix(encoded)
            assertTrue(if (compress) StreamingEnvelope.recognizesCompressed(header) else StreamingEnvelope.recognizes(header))
            assertTrue(encoded.length() > 96L * 1024 * 1024)
            codec.decode(encoded, header, restored, password)
            assertEquals(size, restored.length())
            assertEquals(source.inputStream().use { DropboxContentHash.of(it) },
                restored.inputStream().use { DropboxContentHash.of(it) })
            assertTrue(BackupPayloadStage.ENCRYPTING in stages)
            println("compressed=$compress original=$size stored=${encoded.length()} restored=${restored.length()} " +
                "elapsedMs=${(System.nanoTime() - started) / 1_000_000} workspaceBytes=${workspace.listFiles()!!.sumOf(File::length)}")
        } finally {
            password.fill('\u0000')
        }
    }
}
