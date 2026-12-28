package com.actionanand.ar.dropboxsync

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.DirectoryNotEmptyException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.CoroutineContext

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
        val manager = ManualBackupPasswordManager(context, options.withEncryptedRestoreRequired())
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

    @Test fun strictFileRestoreRejectsRenamedPlaintextAndAuthenticatesBothWriteModes() = runBlocking {
        val input = sources.newFile("synthetic.bklt").apply { writeBytes(payload) }
        val renamed = sources.newFile("renamed.bklt")
        val parent = File(context.cacheDir, "ar-manual-files-${manualPasswordScope(context.packageName, namespace)}")
        for (protect in listOf(false, true)) for (compress in listOf(false, true)) {
            val writer = ManualBackupPasswordManager(context, options.copy(
                passwordProtectionEnabled = protect, compressionEnabled = compress))
            if (protect && writer.passwordState() == ManualBackupResult.Success(ManualBackupPasswordState.NOT_CONFIGURED))
                assertTrue(writer.setPassword(old, old) is ManualBackupResult.Success)
            val reader = ManualBackupPasswordManager(context, writer.config.withEncryptedRestoreRequired())
            prepared(writer.encodeFile(input)).use { backup ->
                backup.useFile { it.copyTo(renamed, overwrite = true) }
            }
            if (protect) {
                prepared(reader.decodeFileForRestore(renamed, old)).use {
                    assertArrayEquals(payload, it.useFile { decoded -> decoded.readBytes() })
                }
                renamed.writeBytes(renamed.readBytes().also { it[8] = 99 })
                assertEquals(ManualBackupFileResult.Failure(ManualBackupError.UNSUPPORTED_FORMAT),
                    reader.decodeFileForRestore(renamed))
            } else {
                prepared(writer.decodeFileForRestore(renamed)).use {
                    assertArrayEquals(payload, it.useFile { decoded -> decoded.readBytes() })
                }
                assertEquals(ManualBackupFileResult.Failure(ManualBackupError.INVALID_BACKUP),
                    reader.decodeFileForRestore(renamed))
            }
            assertFalse(parent.walkTopDown().any { it.name.startsWith("operation-") })
        }
        assertArrayEquals(payload, input.readBytes())
    }

    @Test fun strictManualRestoreStreamsALargeEncryptedFile() = runBlocking {
        val size = 129L * 1024 * 1024
        val manager = ManualBackupPasswordManager(context, options.copy(maxStoredBytes = size + 4096,
            maxDecodedBytes = size).withEncryptedRestoreRequired())
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val input = sources.newFile("large-synthetic.bklt")
        val block = ByteArray(1024 * 1024) { (it xor (it ushr 11)).toByte() }
        input.outputStream().use { stream -> repeat(129) { stream.write(block) } }
        val expected = input.inputStream().use { DropboxContentHash.of(it) }
        val archive = sources.newFile("large-encrypted.bklt")
        prepared(manager.encodeFile(input)).use { prepared ->
            prepared.useFile { it.copyTo(archive, overwrite = true) }
        }
        prepared(manager.decodeFileForRestore(archive)).use { restore ->
            assertEquals(size, restore.sizeBytes)
            assertEquals(expected, restore.useFile { file -> file.inputStream().use { DropboxContentHash.of(it) } })
        }
        assertTrue(operationDirectories().isEmpty())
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
        val manager = ManualBackupPasswordManager(context, options.withEncryptedRestoreRequired())
        val sealed = PasswordEnvelope.encrypt(payload, old, options.maxStoredBytes)
        val encrypted = sources.newFile().apply { writeBytes(sealed) }
        val coordinator = BackupAuthorizationCoordinator()
        val token = coordinator.authorize()
        assertEquals(ManualBackupFileResult.AuthorizationRevoked,
            manager.decodeFileForRestore(encrypted, old, authorization = token) {
                if (it == BackupPayloadStage.VALIDATING) coordinator.revoke()
            })
        val reopened = coordinator.authorize()
        prepared(manager.decodeFileForRestore(encrypted, old, authorization = reopened)).use { output ->
            coordinator.revoke()
            try {
                output.useFile { fail("Revoked output was borrowed") }
                fail("Expected a revoked authorization")
            } catch (_: IllegalStateException) {
                assertArrayEquals(sealed, encrypted.readBytes())
            }
        }
    }

    @Test fun encodedFileIsDiscardedWhenAuthorizationIsRevokedAtDelivery() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options)
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val source = sources.newFile().apply { writeBytes(payload) }
        val coordinator = BackupAuthorizationCoordinator()
        val original = coordinator.authorize()
        val dispatcher = DeliveryDispatcher()
        val result = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            manager.encodeFile(source, original)
        }
        val deliver = dispatcher.takeDelivery()
        val verified = operationDirectories().single().resolve("verified")
        coordinator.revoke()
        val replacement = coordinator.authorize()
        val preparedBeforeDelivery = verified.isFile
        deliver.run()
        assertRevoked(result.await())
        assertTrue(preparedBeforeDelivery)
        assertTrue(operationDirectories().isEmpty())

        val copy = sources.newFile()
        prepared(manager.encodeFile(source, replacement)).use { backup ->
            backup.useFile { it.copyTo(copy, overwrite = true) }
        }
        prepared(manager.decodeFileForRestore(copy, authorization = replacement)).use { restore ->
            assertArrayEquals(payload, restore.useFile { it.readBytes() })
        }
        assertArrayEquals(payload, source.readBytes())
        assertTrue(operationDirectories().isEmpty())
    }

    @Test fun historicalRestoreResultsAreDiscardedWhenAuthorizationExpiresAtDelivery() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options.withEncryptedRestoreRequired())
        assertTrue(manager.setPassword(next, next) is ManualBackupResult.Success)
        val historical = PasswordEnvelope.encrypt(payload, old, options.maxStoredBytes)
        val encrypted = sources.newFile().apply { writeBytes(historical) }
        val missing = File(sources.root, "missing")
        val coordinator = BackupAuthorizationCoordinator()

        // Pause delivery of a decoded file, a password prompt and a storage failure.
        for ((source, password) in listOf(encrypted to old, encrypted to null, missing to null)) {
            val original = coordinator.authorize()
            val dispatcher = DeliveryDispatcher()
            val result = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
                manager.decodeFileForRestore(source, password, original)
            }
            val deliver = dispatcher.takeDelivery()
            coordinator.revoke()
            val replacement = coordinator.authorize()
            deliver.run()
            assertRevoked(result.await())
            assertEquals(ManualBackupFileResult.AuthorizationRevoked,
                manager.decodeFileForRestore(encrypted, old, original))
            assertTrue(operationDirectories().isEmpty())
            prepared(manager.decodeFileForRestore(encrypted, old, replacement)).use { restore ->
                assertArrayEquals(payload, restore.useFile { it.readBytes() })
            }
        }
        val stored = (manager.encode(payload) as ManualBackupResult.Success).value
        assertArrayEquals(payload, PasswordEnvelope.decrypt(stored, next, options.maxStoredBytes))
        assertArrayEquals(historical, encrypted.readBytes())
    }

    @Test fun cancellationAtDeliveryDiscardsVerifiedOutput() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options.withEncryptedRestoreRequired())
        val sealed = PasswordEnvelope.encrypt(payload, old, options.maxStoredBytes)
        val source = sources.newFile().apply { writeBytes(sealed) }
        val dispatcher = DeliveryDispatcher()
        val result = async(dispatcher, start = CoroutineStart.UNDISPATCHED) {
            manager.decodeFileForRestore(source, old, authorization = BackupAuthorizationCoordinator().authorize())
        }
        val deliver = dispatcher.takeDelivery()
        val preparedBeforeDelivery = operationDirectories().singleOrNull()?.resolve("verified")?.isFile == true
        result.cancel()
        deliver.run()
        result.join()
        assertTrue(preparedBeforeDelivery)
        assertTrue(result.isCancelled)
        assertTrue(operationDirectories().isEmpty())
        assertArrayEquals(sealed, source.readBytes())
    }

    @Test fun fileRestoreWaitingForTheVaultCannotBorrowReplacementAuthorization() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options.withEncryptedRestoreRequired())
        assertTrue(manager.setPassword(old, old) is ManualBackupResult.Success)
        val encrypted = sources.newFile().apply {
            writeBytes(PasswordEnvelope.encrypt(payload, old, options.maxStoredBytes))
        }
        val staged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = ManualBackupPasswordManager(context, options, {
            staged.countDown()
            assertTrue(release.await(20, SECONDS))
        }, null)
        val coordinator = BackupAuthorizationCoordinator()
        val original = coordinator.authorize()
        val mutation = async(start = CoroutineStart.UNDISPATCHED) {
            writer.changePassword(old, next, next, original)
        }
        try {
            withContext(Dispatchers.IO) {
                assertTrue(staged.await(20, SECONDS))
                val restore = async(start = CoroutineStart.UNDISPATCHED) {
                    manager.decodeFileForRestore(encrypted, authorization = original)
                }
                try {
                    assertFalse(restore.isCompleted)
                    assertTrue(operationDirectories().single().resolve("input").isFile)
                } finally {
                    coordinator.revoke()
                    release.countDown()
                }
                val replacement = coordinator.authorize()
                assertRevoked(restore.await())
                assertTrue(operationDirectories().isEmpty())
                prepared(manager.decodeFileForRestore(encrypted, authorization = replacement)).use { output ->
                    assertArrayEquals(payload, output.useFile { it.readBytes() })
                }
            }
            assertEquals(AuthorizedBackupPasswordResult.AuthorizationRevoked, mutation.await())
        } finally {
            release.countDown()
        }
    }

    @Test fun failedClosePreventsBorrowingAndCanBeRetried() = runBlocking {
        val manager = ManualBackupPasswordManager(context, options)
        val source = sources.newFile().apply { writeBytes(payload) }
        val output = prepared(manager.decodeFileForRestore(source))
        val sibling = output.useFile { it.resolveSibling("cleanup-blocker").apply { createNewFile() } }
        try {
            assertThrows(DirectoryNotEmptyException::class.java) { output.close() }
            assertThrows(IllegalStateException::class.java) { output.useFile { fail("Closed output was borrowed") } }
        } finally {
            assertTrue(sibling.delete())
            output.close()
        }
        assertTrue(operationDirectories().isEmpty())
    }

    private fun assertRevoked(result: ManualBackupFileResult) {
        if (result is ManualBackupFileResult.Success) result.prepared.close()
        assertEquals(ManualBackupFileResult.AuthorizationRevoked, result)
    }

    private fun operationDirectories(): List<File> {
        val root = File(context.cacheDir, "ar-manual-files-${manualPasswordScope(context.packageName, namespace)}")
        return root.walkTopDown().filter { it.isDirectory && it.name.startsWith("operation-") }.toList()
    }

    private class DeliveryDispatcher : CoroutineDispatcher() {
        private val pending = LinkedBlockingQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending.add(block)
        }

        fun takeDelivery(): Runnable = requireNotNull(pending.poll(30, SECONDS)) {
            "The I/O dispatcher did not hand back the result"
        }
    }

    private fun prepared(result: ManualBackupFileResult): PreparedManualBackup {
        assertTrue(result.toString(), result is ManualBackupFileResult.Success)
        return (result as ManualBackupFileResult.Success).prepared
    }
}
