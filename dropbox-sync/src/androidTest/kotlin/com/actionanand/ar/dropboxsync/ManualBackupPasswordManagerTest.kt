package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import com.actionanand.ar.dropboxsync.ManualBackupRestoreResult.PasswordPrompt
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID

class ManualBackupPasswordManagerTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val namespace = UUID.randomUUID().toString()
    private val config = ManualBackupPasswordConfig(namespace, 64 * 1024, 32 * 1024, compressionEnabled = true,
        passwordPolicy = PasswordPolicy(minimumLength = 8, rejectWeakPasswords = true), weakPasswordTerms = setOf("example"))
    private val scope get() = manualPasswordScope(context.packageName, namespace)
    private val old = "First-Synthetic-42".toCharArray()
    private val next = "Second-Synthetic-56".toCharArray()
    private val reset = "Third-Synthetic-78".toCharArray()
    private val payload = "Synthetic தமிழ் 🌿\n".repeat(20).encodeToByteArray()
    private fun open(options: ManualBackupPasswordConfig = config) = ManualBackupPasswordManager(context, options)

    @Test fun persistedCredentialSurvivesARestart() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        val restartId = arguments.getString("manualRestartId") ?: namespace
        val options = config.copy(datasetNamespace = restartId)
        val manager = open(options)
        val phase = arguments.getString("manualRestartPhase")
        if (phase != "verify") {
            assertEquals(ManualBackupPasswordState.NOT_CONFIGURED, success(manager.passwordState()))
            success(manager.setPassword(old, old))
        }
        if (phase != "save") {
            val reopened = open(options)
            assertEquals(ManualBackupPasswordState.CONFIGURED, success(reopened.passwordState()))
            assertArrayEquals(payload, PasswordEnvelope.decrypt(success(reopened.encode(payload)), old, config.maxStoredBytes))
        }
    }

    @Test fun setupChangeAndResetOnlyAffectFutureBackups() = runBlocking {
        val manager = open()
        assertEquals(ManualBackupPasswordState.NOT_CONFIGURED, success(manager.passwordState()))
        failure(ManualBackupError.SETUP_REQUIRED, manager.encode(payload))
        failure(ManualBackupError.CONFIRMATION_MISMATCH, manager.setPassword(old, next))
        failure(ManualBackupError.PASSWORD_POLICY, manager.setPassword(charArrayOf('a'), charArrayOf('a')))
        val weak = "Example123!".toCharArray()
        failure(ManualBackupError.PASSWORD_POLICY, manager.setPassword(weak, weak))
        success(manager.setPassword(old, old))
        failure(ManualBackupError.ALREADY_CONFIGURED, manager.setPassword(next, next))
        val reopened = open()
        assertEquals(ManualBackupPasswordState.CONFIGURED, success(reopened.passwordState()))
        val first = success(manager.encode(payload))
        val second = success(reopened.encode(payload))
        assertTrue(StreamingEnvelope.recognizesCompressed(first))
        assertFalse(first.contentEquals(second))
        assertArrayEquals(payload, restored(reopened.decodeForRestore(second)))
        val historical = first.copyOf()
        failure(ManualBackupError.CURRENT_PASSWORD_INCORRECT, manager.changePassword(next, reset, reset))
        success(manager.changePassword(old, next, next))
        failure(ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED, reopened.decode(first))
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED, reopened.decodeForRestore(first))
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED, reopened.decodeForRestore(first, reset))
        assertArrayEquals(payload, restored(reopened.decodeForRestore(first, old)))
        assertArrayEquals(first, historical)
        val current = success(reopened.encode(payload))
        assertArrayEquals(payload, PasswordEnvelope.decrypt(current, next, config.maxStoredBytes))
        failure(ManualBackupError.RESET_CONFIRMATION_REQUIRED, manager.resetPassword(reset, reset, confirmed = false))
        success(manager.resetPassword(reset, reset, confirmed = true))
        assertArrayEquals(payload, success(open().decode(current, next)))
        assertArrayEquals(first, historical)
        assertArrayEquals(payload, PasswordEnvelope.decrypt(success(manager.encode(payload)), reset, config.maxStoredBytes))
        assertArrayEquals("First-Synthetic-42".toCharArray(), old)
    }

    @Test fun legacyEncryptedOverrideIsTemporaryAndPlaintextFormatsAreIndependent() = runBlocking {
        val writer = open(config.copy(passwordProtectionEnabled = false))
        val plain = success(open(config.copy(passwordProtectionEnabled = false, compressionEnabled = false)).encode(payload))
        val frame = success(writer.encode(payload))
        assertArrayEquals(payload, plain)
        assertTrue(BackupCompression.recognizes(frame))
        assertArrayEquals(payload, success(open().decode(frame)))
        assertArrayEquals(payload, success(open().decode(plain)))
        val legacy = charArrayOf('z')
        val v2 = ByteArrayOutputStream().apply {
            StreamingEnvelope.encrypt(payload.inputStream(), payload.size.toLong(), this, legacy, config.maxStoredBytes)
        }.toByteArray()
        val v1 = PasswordEnvelope.encrypt(payload, legacy, config.maxStoredBytes)
        val v3 = PasswordEnvelope.encrypt(payload, legacy, config.maxStoredBytes, compressionEnabled = true)
        for (stored in listOf(v1, v2, v3)) {
            failure(ManualBackupError.PASSWORD_REQUIRED, writer.decode(stored))
            assertEquals(PasswordPrompt.MISSING_PASSWORD, writer.decodeForRestore(stored))
            assertArrayEquals(payload, restored(writer.decodeForRestore(stored, legacy)))
            assertEquals(ManualBackupPasswordState.NOT_CONFIGURED, success(open().passwordState()))
        }
        failure(ManualBackupError.INVALID_BACKUP, writer.decode(v2.copyOf(v2.size - 16)))
        failure(ManualBackupError.UNSUPPORTED_FORMAT, writer.decode(v1.copyOf().also { it[8] = 99 }))
        failure(ManualBackupError.TOO_LARGE, writer.decode(ByteArray(config.maxStoredBytes.toInt() + 1)))
        failure(ManualBackupError.TOO_LARGE, open(config.copy(maxDecodedBytes = 5)).decode(frame))
        failure(ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED,
            writer.decode(v3.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }, legacy))
    }

    @Test fun aMissingKeyIsAStorageFailureAndResetTouchesOnlyTheManualDataset() = runBlocking {
        val manager = open()
        val separate = open(config.copy(datasetNamespace = "$namespace-other"))
        val cloud = DeviceStore(context, sha256("cloud-test-$namespace"))
        cloud.savePassword("account", old)
        cloud.savePassword("account", next, pending = true)
        cloud.saveResetPassword("account", reset)
        success(manager.setPassword(next, next))
        success(separate.setPassword(old, old))
        val stored = success(manager.encode(payload))
        val originalBackup = stored.copyOf()
        val record = File(context.noBackupFilesDir, "ar-dropbox-sync/$scope/manual-password")
        val originalRecord = record.readBytes()
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "ar.dropboxsync.$scope.manual.0"
        vault.deleteEntry(alias)
        failure(ManualBackupError.STORAGE, manager.passwordState())
        failure(ManualBackupError.STORAGE, manager.encode(payload))
        failure(ManualBackupError.STORAGE, manager.setPassword(reset, reset))
        failure(ManualBackupError.STORAGE, manager.decode(stored))
        assertEquals(PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE, manager.decodeForRestore(stored))
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED, manager.decodeForRestore(stored, old))
        assertArrayEquals(payload, restored(manager.decodeForRestore(stored, next)))
        assertArrayEquals(payload, restored(manager.decodeForRestore(payload)))
        val argz = BackupCompression.compress(payload, config.maxStoredBytes)
        assertArrayEquals(payload, restored(manager.decodeForRestore(argz)))
        assertArrayEquals(originalRecord, record.readBytes())
        assertFalse(vault.containsAlias(alias))
        assertArrayEquals(originalBackup, stored)
        success(manager.resetPassword(reset, reset, confirmed = true))
        assertArrayEquals(payload, success(manager.decode(success(manager.encode(payload)))))
        failure(ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED, separate.decode(stored))
        assertArrayEquals(payload, success(separate.decode(success(separate.encode(payload)))))
        val corrupted = byteArrayOf(1, 2, 3)
        record.writeBytes(corrupted)
        failure(ManualBackupError.STORAGE, manager.passwordState())
        assertEquals(PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE, manager.decodeForRestore(stored))
        assertArrayEquals(payload, restored(manager.decodeForRestore(stored, next)))
        assertArrayEquals(corrupted, record.readBytes())
        assertArrayEquals(originalBackup, stored)
        success(manager.resetPassword(next, next, confirmed = true))
        assertArrayEquals(payload, success(manager.decode(success(manager.encode(payload)))))
        assertArrayEquals(old, cloud.password("account"))
        assertArrayEquals(next, cloud.password("account", pending = true))
        assertArrayEquals(reset, cloud.resetPassword("account"))
    }

    @Test fun invalidPublicFramingTakesPrecedenceOverAnUnreadableCredential() = runBlocking {
        val manager = open()
        success(manager.setPassword(old, old))
        val record = File(context.noBackupFilesDir, "ar-dropbox-sync/$scope/manual-password")
        // A short record fails independently of the random ciphertext and tag values.
        val corrupted = record.readBytes().copyOf(4)
        record.writeBytes(corrupted)
        val v1 = PasswordEnvelope.encrypt(payload, old, config.maxStoredBytes)
        val compressed = PasswordEnvelope.encrypt(payload, old, config.maxStoredBytes, compressionEnabled = true)
        val impossibleV3 = ByteArrayOutputStream().also {
            StreamingEnvelope.encryptCompressedPayload(byteArrayOf().inputStream(), 0, it, old, config.maxStoredBytes)
        }.toByteArray()
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.INVALID_BACKUP),
            manager.decodeForRestore(impossibleV3))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.UNSUPPORTED_FORMAT),
            manager.decodeForRestore(v1.copyOf().also { it[8] = 99 }))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.INVALID_BACKUP),
            manager.decodeForRestore(compressed.copyOf(compressed.size - 1)))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.TOO_LARGE),
            manager.decodeForRestore(ByteArray(config.maxStoredBytes.toInt() + 1)))
        val limited = open(config.copy(maxDecodedBytes = 32))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.TOO_LARGE), limited.decodeForRestore(v1))
        // The public ARDS v3 header cannot reveal the decoded size before authentication.
        assertEquals(PasswordPrompt.SAVED_PASSWORD_UNAVAILABLE, limited.decodeForRestore(compressed))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.TOO_LARGE),
            limited.decodeForRestore(compressed, old))
        val damaged = BackupCompression.compress(payload, config.maxStoredBytes).dropLast(1).toByteArray()
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.INVALID_BACKUP), manager.decodeForRestore(damaged))
        val tampered = compressed.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED, manager.decodeForRestore(tampered, old))
        assertArrayEquals(corrupted, record.readBytes())
    }

    @Test fun allWriteModesRestoreIndependentlyOfTheirConfiguration() = runBlocking {
        val reader = open(config.copy(passwordProtectionEnabled = false, compressionEnabled = false))
        success(reader.setPassword(old, old))
        for (protected in listOf(false, true)) for (compressed in listOf(false, true)) {
            val writer = open(config.copy(passwordProtectionEnabled = protected, compressionEnabled = compressed))
            val stored = success(writer.encode(payload))
            assertEquals(protected, PasswordEnvelope.recognizes(stored))
            assertEquals(protected && compressed, StreamingEnvelope.recognizesCompressed(stored))
            assertEquals(!protected && compressed, BackupCompression.recognizes(stored))
            if (!protected && !compressed) assertArrayEquals(payload, stored)
            assertArrayEquals(payload, restored(reader.decodeForRestore(stored)))
        }
    }

    @Test fun strictByteAndAuthorizedRestoreRejectPlaintextAndPreserveHistoricalCredentials() = runBlocking {
        val reader = open(config.withEncryptedRestoreRequired())
        val legacyPassword = charArrayOf('z')
        success(reader.setPassword(next, next))
        val oldProtected = PasswordEnvelope.encrypt(payload, legacyPassword, config.maxStoredBytes)
        val newerProtected = success(reader.encode(payload))
        val coordinator = BackupAuthorizationCoordinator()
        val grant = coordinator.authorize()
        for (protect in listOf(false, true)) for (compress in listOf(false, true)) {
            val options = config.copy(passwordProtectionEnabled = protect, compressionEnabled = compress)
            val stored = success(open(options).encode(payload))
            val strict = open(options.withEncryptedRestoreRequired())
            if (protect) {
                assertArrayEquals(payload, restored(strict.decodeForRestore(stored, null, grant)))
            } else {
                assertArrayEquals(payload, restored(open(options).decodeForRestore(stored)))
                assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.INVALID_BACKUP),
                    strict.decodeForRestore(stored, null, grant))
                failure(ManualBackupError.INVALID_BACKUP, strict.decode(stored, old))
            }
        }
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED, reader.decodeForRestore(oldProtected, null, grant))
        assertArrayEquals(payload, restored(reader.decodeForRestore(oldProtected, legacyPassword, grant)))
        assertArrayEquals(payload, restored(reader.decodeForRestore(newerProtected, null, grant)))
        assertArrayEquals(payload, PasswordEnvelope.decrypt(success(reader.encode(payload)), next, config.maxStoredBytes))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.INVALID_BACKUP),
            reader.decodeForRestore(newerProtected.copyOf(newerProtected.size - 1)))
        assertEquals(ManualBackupRestoreResult.Failure(ManualBackupError.UNSUPPORTED_FORMAT),
            reader.decodeForRestore(newerProtected.copyOf().also { it[8] = 99 }))
        assertEquals(PasswordPrompt.INCORRECT_PASSWORD_OR_TAMPERED,
            reader.decodeForRestore(newerProtected.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }))
    }

    @Test fun omittedCompressionWritesCompressedManualBackups() = runBlocking {
        val options = ManualBackupPasswordConfig(namespace, config.maxStoredBytes, config.maxDecodedBytes)
        val manager = open(options)
        success(manager.setPassword(old, old))
        val encrypted = success(manager.encode(payload))
        assertTrue(StreamingEnvelope.recognizesCompressed(encrypted))
        assertArrayEquals(payload, restored(manager.decodeForRestore(encrypted)))

        val plaintext = open(options.copy(passwordProtectionEnabled = false))
        val compressed = success(plaintext.encode(payload))
        assertTrue(BackupCompression.recognizes(compressed))
        assertArrayEquals(payload, restored(plaintext.decodeForRestore(compressed)))
    }

    @Test fun failedAtomicChangeAndResetKeepThePreviousCredentialAndRecord() = runBlocking {
        val manager = open()
        success(manager.setPassword(old, old))
        val store = DeviceStore(context, scope)
        val root = File(context.noBackupFilesDir, "ar-dropbox-sync/$scope")
        val record = File(root, "manual-password")
        val before = record.readBytes()
        for (reset in listOf(false, true)) {
            val error = org.junit.Assert.assertThrows(SyncException::class.java) {
                store.withManualLock { store.saveManualPassword(next, reset) { _, _ -> throw IOException() } }
            }
            assertEquals(SyncError.STORAGE, error.error)
            assertArrayEquals(before, record.readBytes())
            assertArrayEquals(payload, PasswordEnvelope.decrypt(success(manager.encode(payload)), old, config.maxStoredBytes))
            assertFalse(root.listFiles().orEmpty().any { it.name.endsWith(".new") })
        }
    }

    @Test fun concurrentManagersSerializeSetupAndRejectAStaleChange() = runBlocking {
        val manager = open()
        val other = open()
        val setups = listOf(async { manager.setPassword(old, old) }, async { other.setPassword(next, next) }).awaitAll()
        assertEquals(1, setups.count { it is ManualBackupResult.Success })
        assertEquals(1, setups.count { it == ManualBackupResult.Failure(ManualBackupError.ALREADY_CONFIGURED) })
        val winner = if (setups.first() is ManualBackupResult.Success) old else next
        val first = success(manager.encode(payload))
        val writing = async { other.encode(payload) }
        val resetting = async { manager.resetPassword(reset, reset, confirmed = true) }
        val reading = async { other.decode(first) }
        success(resetting.await())
        val racing = success(writing.await())
        val restore = reading.await()
        if (restore is ManualBackupResult.Success) assertArrayEquals(payload, restore.value)
        else failure(ManualBackupError.INCORRECT_PASSWORD_OR_TAMPERED, restore)
        val recovered = runCatching { PasswordEnvelope.decrypt(racing, winner, config.maxStoredBytes) }
            .getOrElse { PasswordEnvelope.decrypt(racing, reset, config.maxStoredBytes) }
        assertArrayEquals(payload, recovered)
        failure(ManualBackupError.CURRENT_PASSWORD_INCORRECT, other.changePassword(winner, old, old))
        assertArrayEquals(payload, PasswordEnvelope.decrypt(success(other.encode(payload)), reset, config.maxStoredBytes))
    }

    private fun failure(expected: ManualBackupError, result: ManualBackupResult<*>) {
        assertEquals(ManualBackupResult.Failure(expected), result)
    }

    private fun restored(result: ManualBackupRestoreResult): ByteArray =
        (result as? ManualBackupRestoreResult.Success)?.value ?: throw AssertionError(result)

    private fun <T> success(result: ManualBackupResult<T>): T = when (result) {
        is ManualBackupResult.Success -> result.value
        is ManualBackupResult.Failure -> throw AssertionError(result.error)
    }
}
