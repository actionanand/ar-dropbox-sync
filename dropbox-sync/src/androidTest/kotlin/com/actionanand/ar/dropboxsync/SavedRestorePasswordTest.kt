package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

class SavedRestorePasswordTest {
    @Test fun verifiedAccountControlsPasswordLookupAndFailuresLeavePasswordAndScheduleUntouched() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "preview-${UUID.randomUUID()}"
        fun identityFor(namespace: String) =
            sha256(listOf("auth-v2", "${context.packageName}/$namespace/demo", "").joinToString("\u0000"))
        val identityId = identityFor(namespace)
        val identity = DeviceStore(context, identityId)
        fun dataset(directory: String, identityScope: String = identityId) =
            DeviceStore(context, sha256(listOf("dataset-v2", identityScope, directory).joinToString("\u0000")))
        val account = sha256("synthetic-account-A")
        val other = sha256("synthetic-account-B")
        val current = "Current-🔒".toCharArray()
        val historical = "Earlier-🔒".toCharArray()
        val generation = UUID.randomUUID().toString()
        val store = dataset("/history")
        store.savePassword(account, current)
        store.savePassword(account, historical, pending = true)
        val journal = JournalState(baseline = "baseline", lastAttemptAt = 42)
        store.journal(account).write(journal)
        val schedule = BackupSchedule(BackupFrequency.WEEKLY, network = BackupNetwork.WIFI)
        val settings = SavedSettings(true, schedule)
        store.writeSettings(settings)
        identity.saveBinding(Binding(null, account, "Account A", generation))
        val remote = ArchiveRemote()
        fun open(directory: String, storageNamespace: String = namespace) = DropboxSync.initialize(context, DropboxSyncConfig("Restore test",
            storageNamespace = storageNamespace, managedDirectory = directory, passwordProtectionEnabled = true,
            maxBackupBytes = 4096), Adapter, demonstrationRemote = remote)
        val sync = open("/history")
        val raw = "Synthetic restore payload".encodeToByteArray()
        val v1 = PasswordEnvelope.encrypt(raw, historical, 4096)
        val v2 = ByteArrayOutputStream().apply {
            StreamingEnvelope.encrypt(raw.inputStream(), raw.size.toLong(), this, current, 4096)
        }.toByteArray()
        val v3 = PasswordEnvelope.encrypt(raw, current, 4096, compressionEnabled = true)
        val older = remote.seed("/history", v1)
        val latest = remote.seed("/history", v3)
        try {
            success(sync.refreshConnection())
            assertEquals(PasswordStatus.ROTATION_PENDING, sync.state.value.password)
            for (bytes in listOf(v2, raw, BackupCompression.compress(raw, 4096))) {
                success(sync.previewRestore(remote.seed("/history", bytes)))
            }
            val ticket = success(sync.previewRestore(latest))
            failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, sync.previewRestore(older))
            failure(SyncError.INVALID_SELECTION, sync.restore(ticket, RestoreMode.REPLACE))
            failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, sync.previewRestore(latest, historical))
            success(sync.previewRestore(older, historical))
            assertArrayEquals("Earlier-🔒".toCharArray(), historical)

            failure(SyncError.INVALID_BACKUP, sync.previewRestore(remote.seed("/history", v2.copyOf(v2.size - 16))))
            failure(SyncError.UNSUPPORTED_ENCRYPTION, sync.previewRestore(remote.seed("/history", v1.copyOf().also { it[8] = 99 })))
            failure(SyncError.INVALID_BACKUP, sync.previewRestore(remote.seed("/history", v3, wrongHash = true)))
            failure(SyncError.TOO_LARGE, sync.previewRestore(remote.seed("/history", ByteArray(4097))))
            failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, sync.previewRestore(
                remote.seed("/history", v3.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() })))
            assertEquals(PasswordStatus.ROTATION_PENDING, sync.state.value.password)
            assertEquals(journal, store.journal(account).read())
            assertEquals(settings, store.readSettings())
            assertArrayEquals(current, store.password(account))
            assertArrayEquals(historical, store.password(account, pending = true))

            val previousTicket = success(sync.previewRestore(latest))
            identity.saveBinding(Binding(null, other, "Account B", UUID.randomUUID().toString()))
            failure(SyncError.INVALID_SELECTION, sync.restore(previousTicket, RestoreMode.REPLACE))
            failure(SyncError.PASSWORD_REQUIRED, sync.previewRestore(latest))
            success(sync.previewRestore(latest, current))
            assertNull(store.password(other))

            val secondNamespace = "$namespace-dataset"
            val secondIdentity = identityFor(secondNamespace)
            DeviceStore(context, secondIdentity).saveBinding(Binding(null, account, "Account A", generation))
            dataset("/history", secondIdentity).savePassword(account, current)
            val distinct = open("/other-history", secondNamespace)
            try {
                failure(SyncError.PASSWORD_REQUIRED, distinct.previewRestore(remote.seed("/other-history", v3)))
                success(distinct.previewRestore(remote.seed("/other-history", raw)))
                assertNull(dataset("/other-history", secondIdentity).password(account))
            } finally { distinct.disconnect() }
        } finally { sync.disconnect() }
    }

    private object Adapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "Local sample"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString(throwOnInvalidSequence = true)
        override fun validate(data: String) { require(data.isNotBlank()) }
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = RestorePreview(incoming)
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard): RestoreReport =
            error("Preview must not apply data")
    }

    private class ArchiveRemote : BackupRemote {
        private val files = linkedMapOf<BackupFile, ByteArray>()
        fun seed(directory: String, bytes: ByteArray, wrongHash: Boolean = false): BackupFile {
            val id = files.size + 1
            return BackupFile("id:$id", "1", "$directory/Backup-$id.backup", bytes.size.toLong(),
                if (wrongHash) "bad hash" else DropboxContentHash.of(bytes), id.toLong()).also { files[it] = bytes }
        }
        override suspend fun list() = files.keys.toList()
        override suspend fun download(file: BackupFile, limit: Long) = files.getValue(file).copyOf()
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile = error("Unexpected upload")
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected deletion")
    }

    private fun failure(expected: SyncError, result: SyncResult<*>) {
        assertEquals(SyncResult.Failure(expected), result)
    }

    private fun <T> success(result: SyncResult<T>): T = when (result) {
        is SyncResult.Success -> result.value
        is SyncResult.Failure -> throw AssertionError(result.error)
    }
}
