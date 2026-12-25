package com.actionanand.ar.dropboxsync

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ManualBackupFilesTest {
    @get:Rule val sources = TemporaryFolder()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = UUID.randomUUID().toString()
    private val options = ManualBackupPasswordConfig(namespace, 256L * 1024, 128L * 1024)
    private val payload = "Synthetic data தமிழ் संस्कृतम्".repeat(500).encodeToByteArray()
    private val old = "Synthetic-file-42".toCharArray()
    private val next = "Synthetic-file-59".toCharArray()

    @Test fun fileApiAndByteApiInteroperateInAllWriteModes() = runBlocking {
        val input = sources.newFile("தமிழ்.bklt").apply { writeBytes(payload) }
        for (protect in listOf(false, true)) for (compress in listOf(false, true)) {
            val manager = ManualBackupPasswordManager(context, options.copy(
                datasetNamespace = UUID.randomUUID().toString(), passwordProtectionEnabled = protect,
                compressionEnabled = compress))
            if (protect) assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
            val copied = mutableListOf<Long>()
            val backup = prepared(manager.encodeFile(input, inputProgress = { processed, total ->
                assertEquals(payload.size.toLong(), total)
                copied.add(processed)
            }))
            assertEquals(0L, copied.first())
            assertEquals(payload.size.toLong(), copied.last())
            assertTrue(copied.zipWithNext().all { (first, second) -> first < second })
            val path = backup.useFile { it }
            try {
                assertEquals(path.length(), backup.sizeBytes)
                val bytes = backup.useFile { it.readBytes() }
                assertArrayEquals(payload, (manager.decodeForRestore(bytes) as ManualBackupRestoreResult.Success).value)
                val copy = sources.newFile().apply { writeBytes(bytes) }
                prepared(manager.decodeFileForRestore(copy)).use { restore ->
                    assertArrayEquals(payload, restore.useFile { it.readBytes() })
                }
                assertEquals(protect, PasswordEnvelope.recognizes(bytes))
                assertEquals(!protect && compress, BackupCompression.recognizes(bytes))
            } finally {
                backup.close()
            }
            assertFalse(path.parentFile!!.exists())
            assertArrayEquals(payload, input.readBytes())
        }
    }

    @Test fun legacyPasswordAndHistoricalRetriesDoNotReplaceSavedCredential() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options)
        val legacy = charArrayOf('z')
        val file = sources.newFile().apply { writeBytes(PasswordEnvelope.encrypt(payload, legacy, options.maxStoredBytes)) }
        assertEquals(ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.MISSING_PASSWORD),
            manager.decodeFileForRestore(file))
        assertTrue(manager.setPassword(next, next) is ManualBackupResult.Success)
        assertEquals(ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED),
            manager.decodeFileForRestore(file))
        prepared(manager.decodeFileForRestore(file, legacy)).use {
            assertArrayEquals(payload, it.useFile { decoded -> decoded.readBytes() })
        }
        val seal = (manager.encode(payload) as ManualBackupResult.Success).value
        assertArrayEquals(payload, PasswordEnvelope.decrypt(seal, next, options.maxStoredBytes))
        val damaged = file.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        file.writeBytes(damaged)
        assertEquals(ManualBackupFileResult.PasswordPrompt(ManualBackupRestoreResult.PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED),
            manager.decodeFileForRestore(file, legacy))
        file.writeBytes(damaged.copyOf(18))
        assertEquals(ManualBackupFileResult.Failure(ManualBackupError.INVALID_BACKUP), manager.decodeFileForRestore(file))
    }

    @Test fun rejectedAndInterruptedInputsLeaveNoOutputAndKeepSourceIntact() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options)
        val input = sources.newFile().apply { writeBytes(payload) }
        val link = File(sources.root, "source-link")
        Os.symlink(input.path, link.path)
        assertEquals(ManualBackupFileResult.Failure(ManualBackupError.INVALID_BACKUP), manager.decodeFileForRestore(link))
        assertEquals(ManualBackupFileResult.Failure(ManualBackupError.STORAGE),
            manager.decodeFileForRestore(File(sources.root, "missing")))
        val coordinator = BackupAuthorizationCoordinator()
        val token = coordinator.authorize()
        assertEquals(ManualBackupFileResult.AuthorizationRevoked,
            manager.decodeFileForRestore(input, authorization = token) { coordinator.revoke() })
        try {
            manager.decodeFileForRestore(input) { throw CancellationException("cancel selected restore") }
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            assertArrayEquals(payload, input.readBytes())
        }
        val parent = File(context.cacheDir, "ar-manual-files-${manualPasswordScope(context.packageName, namespace)}")
        assertFalse(parent.walkTopDown().any { it.name.startsWith("operation-") })
    }

    @Test fun storedAndExpansionLimitsAndEmptyInput() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options.copy(maxDecodedBytes = 1024,
            passwordProtectionEnabled = false))
        val raw = sources.newFile().apply { writeBytes(payload) }
        assertEquals(ManualBackupFileResult.Failure(ManualBackupError.TOO_LARGE), manager.encodeFile(raw))
        val frame = sources.newFile().apply { writeBytes(BackupCompression.compress(payload, options.maxStoredBytes)) }
        assertEquals(ManualBackupFileResult.Failure(ManualBackupError.TOO_LARGE), manager.decodeFileForRestore(frame))
        prepared(manager.encodeFile(sources.newFile())).use { archive ->
            val copy = sources.newFile()
            archive.useFile { it.copyTo(copy, overwrite = true) }
            prepared(manager.decodeFileForRestore(copy)).use { assertEquals(0L, it.sizeBytes) }
        }
    }

    @Test fun revocationDiscardsDecodedOutputAndTakesEffectBeforeBorrowing() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options)
        val raw = sources.newFile().apply { writeBytes(payload) }
        val coordinator = BackupAuthorizationCoordinator()
        val token = coordinator.authorize()
        assertEquals(ManualBackupFileResult.AuthorizationRevoked,
            manager.decodeFileForRestore(raw, authorization = token) {
                if (it == BackupPayloadStage.VALIDATING) coordinator.revoke()
            })
        val reopened = coordinator.authorize()
        prepared(manager.decodeFileForRestore(raw, authorization = reopened)).use { output ->
            coordinator.revoke()
            try {
                output.useFile { fail("Revoked output was borrowed") }
                fail("Expected a revoked authorization")
            } catch (_: IllegalStateException) {
                assertArrayEquals(payload, raw.readBytes())
            }
        }
    }

    private fun prepared(result: ManualBackupFileResult): PreparedManualBackup {
        assertTrue(result.toString(), result is ManualBackupFileResult.Success)
        return (result as ManualBackupFileResult.Success).prepared
    }
}
