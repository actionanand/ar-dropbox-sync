package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PasswordSetupPauseTest {
    @Test fun restoredAutomaticWorkerWritesCompressedEncryptedBackup() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "scheduled-compression-${UUID.randomUUID()}"
        val account = sha256("synthetic-account")
        val generation = UUID.randomUUID().toString()
        val identityScope = sha256(listOf("auth-v2", "${context.packageName}/$namespace/demo", "").joinToString("\u0000"))
        val datasetScope = sha256(listOf("dataset-v2", identityScope, "/password-test").joinToString("\u0000"))
        val now = ZonedDateTime.now()
        val schedule = BackupSchedule(BackupFrequency.DAILY, now.minusMinutes(5).toLocalTime())
        DeviceStore(context, identityScope).saveBinding(Binding(null, account, "Synthetic account", generation))
        val dataset = DeviceStore(context, datasetScope)
        dataset.writeSettings(SavedSettings(true, schedule, selectedAt = now.minusHours(1).toInstant().toEpochMilli()))
        val password = "Scheduled-🔒".toCharArray()
        dataset.savePassword(account, password)
        val remote = FakeRemote()
        val sync = DropboxSync.initialize(context, DropboxSyncConfig("Scheduled compression", storageNamespace = namespace,
            managedDirectory = "/password-test", passwordProtectionEnabled = true, compressionEnabled = true),
            TextAdapter, demonstrationRemote = remote)
        try {
            assertTrue(sync.performWork(generation, automatic = true) is SyncResult.Success)
            assertTrue(StreamingEnvelope.recognizesCompressed(remote.stored))
            assertArrayEquals(TextAdapter.encode(TextAdapter.snapshot()),
                PasswordEnvelope.decrypt(remote.stored, password, Long.MAX_VALUE))
            assertEquals(schedule, dataset.readSettings()?.schedule)
        } finally {
            password.fill('\u0000')
            sync.disconnect()
        }
    }

    @Test fun restoredSchedulePausesManualAndWorkerUploadsUntilPasswordIsSaved() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "password-gate-${UUID.randomUUID()}"
        val account = sha256("synthetic-account")
        val generation = UUID.randomUUID().toString()
        val identityScope = sha256(listOf("auth-v2", "${context.packageName}/$namespace/demo", "").joinToString("\u0000"))
        val datasetScope = sha256(listOf("dataset-v2", identityScope, "/password-test").joinToString("\u0000"))
        val identity = DeviceStore(context, identityScope)
        val dataset = DeviceStore(context, datasetScope)
        val now = ZonedDateTime.now()
        val schedule = BackupSchedule(BackupFrequency.DAILY, now.minusMinutes(5).toLocalTime(), network = BackupNetwork.WIFI)
        val persisted = SavedSettings(true, schedule, selectedAt = now.minusHours(1).toInstant().toEpochMilli())
        // Seed disk before creating the facade, as when a new process opens a connected installation.
        identity.saveBinding(Binding(null, account, "Synthetic account", generation))
        dataset.writeSettings(persisted)
        val remote = FakeRemote()
        val sync = DropboxSync.initialize(context, DropboxSyncConfig("Password gate", storageNamespace = namespace,
            managedDirectory = "/password-test", passwordProtectionEnabled = true), TextAdapter, demonstrationRemote = remote)
        val password = "Ta9!kX3z".toCharArray()
        try {
            assertTrue(sync.refreshConnection() is SyncResult.Success)
            assertEquals(PasswordStatus.NOT_CONFIGURED, sync.state.value.password)
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.syncNow())
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.manualBackup())
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.enqueueSync())
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.performWork(generation, automatic = false))
            assertEquals(SyncResult.Failure(SyncError.SETUP_REQUIRED), sync.performWork(generation, automatic = true))
            assertEquals(0, remote.listCalls)
            assertNull(remote.file)
            assertEquals(persisted, dataset.readSettings())
            assertEquals(generation, identity.binding()?.generation)
            assertTrue(sync.setBackupPassword(password, password) is SyncResult.Success)
            assertEquals(PasswordStatus.READY, sync.state.value.password)
            assertNotNull(remote.file)
            assertTrue(AndroidProtection(Long.MAX_VALUE).encrypted(remote.stored))
            assertEquals(schedule, sync.state.value.schedule)
            assertTrue(sync.performWork(generation, automatic = true) is SyncResult.Success)
        } finally {
            password.fill('\u0000')
            sync.disconnect()
        }
    }

    private object TextAdapter : BackupDataAdapter<String> {
        override suspend fun snapshot() = "Synthetic backup"
        override fun encode(data: String) = data.encodeToByteArray()
        override fun decode(bytes: ByteArray) = bytes.decodeToString()
        override fun validate(data: String) = Unit
        override fun fingerprint(data: String) = data
        override fun isEmpty(data: String) = data.isEmpty()
        override suspend fun previewRestore(current: String, incoming: String) = RestorePreview("Synthetic restore")
        override suspend fun applyRestore(incoming: String, mode: RestoreMode, guard: RestoreGuard) =
            error("Unexpected restore")
    }

    private class FakeRemote : BackupRemote {
        var file: BackupFile? = null
        var stored = byteArrayOf()
        var listCalls = 0
        override suspend fun list(): List<BackupFile> = listOfNotNull(file).also { listCalls++ }
        override suspend fun uploadNew(path: String, bytes: ByteArray): BackupFile {
            check(file == null)
            stored = bytes.copyOf()
            return BackupFile("id:synthetic", "1", path, bytes.size.toLong(), DropboxContentHash.of(bytes), 1).also { file = it }
        }
        override suspend fun download(file: BackupFile, limit: Long): ByteArray = stored.copyOf()
        override suspend fun deleteIfCurrent(file: BackupFile) = error("Unexpected deletion")
    }
}
