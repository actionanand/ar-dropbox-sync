package com.actionanand.ar.dropboxsync.sample

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.*
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DemoSyncTest {
    @Test fun preparedSnapshotSurvivesReopeningAndRejectsStaleSource() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = java.util.UUID.randomUUID().toString()
        val store = PreparedSnapshotStore(context, namespace)
        val payload = "A complete synthetic snapshot".toByteArray()
        store.markSourceRevision("revision-1")
        val snapshot = payload.inputStream().use { store.stage("revision-1", "notes-v1", it) }
        val reopened = PreparedSnapshotStore(context, namespace)
        val destination = java.io.File.createTempFile("prepared-test", ".tmp", context.cacheDir)
        try {
            assertEquals(snapshot, reopened.copyCurrentTo(destination))
            assertArrayEquals(payload, destination.readBytes())
            reopened.markSourceRevision("revision-2")
            assertTrue(store.status().isStale)
            try {
                store.copyCurrentTo(destination)
                fail("A stale stage was copied")
            } catch (error: SyncException) {
                assertEquals(SyncError.LOCAL_CHANGED, error.error)
            }
        } finally {
            destination.delete()
        }
    }

    @Test fun preferenceChangesRequireAuthorizationAndDoNotUpload() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val id = java.util.UUID.randomUUID().toString()
        val remote = SampleRemote(app, id)
        val sync = DropboxSync.initializeWithPreferences(app, DropboxSyncConfig("Preference test", storageNamespace = id),
            NotesAdapter(app, id), BackupPreferencePolicy(true, true, hardMaxBackupBytes = 1000),
            demonstrationRemote = remote)
        assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION), sync.setBackupSizeLimit(null))
        assertEquals(750L, success(sync.setBackupSizeLimit(750)).maxBackupBytes)
        assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION), sync.setBackupRetention(1))
        assertEquals(1, success(sync.setBackupRetention(1, confirmCleanup = true)).retentionCount)
        assertEquals(5000, success(sync.setBackupRetention(5000)).retentionCount)
        assertNull(success(sync.setBackupRetention(null)).retentionCount)
        assertTrue(remote.list().isEmpty())
    }

    @Test fun localeFollowsHostLanguageChangesAndDeveloperFallback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = DropboxSyncConfig("Locale test", storageNamespace = "locale-test")
        fun withLocales(tags: String): android.content.Context {
            val configuration = android.content.res.Configuration(context.resources.configuration)
            configuration.setLocales(android.os.LocaleList.forLanguageTags(tags))
            return context.createConfigurationContext(configuration)
        }
        val syncString = com.actionanand.ar.dropboxsync.compose.R.string.ar_dropbox_sync
        val hindi = withLocales("hi-IN,ta-IN")
        val tamil = withLocales("ta-IN,hi-IN")
        val english = DropboxUiLocale.localizedContext(hindi, config)
        assertEquals("en", english.resources.configuration.locales[0].language)
        assertEquals("Sync now", english.getString(syncString))
        val custom = config.copy(defaultLanguage = DropboxLanguage.SANSKRIT)
        val sanskrit = DropboxUiLocale.localizedContext(hindi, custom)
        assertEquals("sa", sanskrit.resources.configuration.locales[0].language)
        assertEquals("इदानीं समन्वययतु", sanskrit.getString(syncString))
        assertEquals("இப்போது ஒத்திசை", DropboxUiLocale.localizedContext(tamil, custom).getString(syncString))
        assertEquals("Sync now", DropboxUiLocale.localizedContext(withLocales("en-GB"), custom).getString(syncString))
        assertEquals("इदानीं समन्वययतु", DropboxUiLocale.localizedContext(withLocales("sa"), config).getString(syncString))
        // Changing the Compose configuration also works with the same base context.
        assertEquals("இப்போது ஒத்திசை", DropboxUiLocale.localizedContext(hindi, custom, tamil.resources.configuration).getString(syncString))
        assertEquals("hi", hindi.resources.configuration.locales[0].language)
    }

    @Test fun automaticRestorePromptIsOncePerSessionRevisionAndNeverForConflicts() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "prompt-test-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val remote = SampleRemote(app, "$namespace-files")
        val sync = DropboxSync.initialize(app, DropboxSyncConfig("Prompt test",
            storageNamespace = namespace, managedDirectory = "/sample-notes"), notes, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            success(sync.connect(activity))
            notes.clear()
            remote.simulateRemoteChange(notes.encode(listOf("Cloud note")))
            val first = success(sync.checkForChanges())
            assertEquals(SyncDecision.RESTORE_AVAILABLE, first.decision)
            val file = requireNotNull(first.remote)
            assertTrue(sync.claimAutomaticRestoreOffer(file))
            val ticket = success(sync.previewRestore(file))
            sync.dismissRestore(ticket)
            assertNull(sync.state.value.restore)
            scenario.recreate()
            success(sync.refreshConnection())
            assertEquals(SyncDecision.RESTORE_AVAILABLE, success(sync.checkForChanges()).decision)
            assertFalse(sync.claimAutomaticRestoreOffer(file))
            notes.add("Local note")
            val conflict = success(sync.checkForChanges())
            assertEquals(SyncDecision.CONFLICT, conflict.decision)
            assertFalse(sync.claimAutomaticRestoreOffer(requireNotNull(conflict.remote)))
            val manual = success(sync.previewRestore(file))
            assertNotNull(sync.state.value.restore)
            sync.dismissRestore(manual)
            notes.clear()
            kotlinx.coroutines.delay(1100)
            remote.simulateRemoteChange(notes.encode(listOf("Cloud note changed")))
            val changed = success(sync.checkForChanges())
            assertEquals(SyncDecision.RESTORE_AVAILABLE, changed.decision)
            assertTrue(sync.claimAutomaticRestoreOffer(requireNotNull(changed.remote)))
            success(sync.disconnect())
        }
    }

    @Test fun managedRetentionRefreshesListedBackupsAfterSync() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "retention-test-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val remote = SampleRemote(app, "$namespace-files")
        val sync = DropboxSync.initialize(app, DropboxSyncConfig("Retention test",
            storageNamespace = namespace, managedDirectory = "/sample-notes", backupFilePrefix = "Notes",
            retentionCount = 3, retentionScope = RetentionScope.MANAGED_DIRECTORY), notes, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            success(sync.connect(activity))
            notes.clear()
            repeat(5) { index ->
                remote.simulateRemoteChange(notes.encode(listOf("Cloud note $index")))
                kotlinx.coroutines.delay(1100) // Some Android filesystems expose one-second modification times.
            }
            notes.add("Cloud note 4")
            assertEquals(5, success(sync.listBackups()).size)
            val result = success(sync.syncNow())
            assertEquals(SyncDecision.CURRENT, result.check.decision)
            assertNull(result.cleanupWarning)
            assertNull(result.uploaded)
            assertEquals(5, remote.list().size)
            assertEquals(5, sync.state.value.backups.size)
            notes.add("New local note")
            kotlinx.coroutines.delay(1100) // Ensure a distinct provider timestamp for the new head.
            assertNotNull(success(sync.syncNow()).uploaded)
            assertEquals(3, remote.list().size)
            assertEquals(3, sync.state.value.backups.size)
            success(sync.disconnect())
        }
    }

    @Test fun changingScheduleDoesNotTriggerSyncOrReportFailure() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "schedule-test-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val remote = SampleRemote(app, "$namespace-files")
        val sync = DropboxSync.initialize(app, DropboxSyncConfig("Schedule test",
            storageNamespace = namespace, managedDirectory = "/sample-notes"), notes, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            success(sync.connect(activity))
            try {
                notes.clear()
                notes.add("Initial schedule test note")
                success(sync.syncNow())
                val before = sync.state.value
                val count = remote.list().size
                notes.add("Unsynced schedule test note")
                val time = java.time.LocalTime.now().plusHours(2).withSecond(0).withNano(0)
                val daily = BackupSchedule(BackupFrequency.DAILY, time)
                val schedules = listOf(daily, daily.copy(time = time.plusHours(1)),
                    daily.copy(network = BackupNetwork.WIFI),
                    daily.copy(frequency = BackupFrequency.WEEKLY, weekday = java.time.DayOfWeek.FRIDAY),
                    daily.copy(frequency = BackupFrequency.MANUAL), daily,
                    daily.copy(frequency = BackupFrequency.OFF), daily)
                for (schedule in schedules) {
                    success(sync.setSchedule(schedule))
                    assertEquals(schedule, sync.state.value.schedule)
                    assertNull(sync.state.value.diagnostic)
                    assertEquals(before.lastAttemptAt, sync.state.value.lastAttemptAt)
                    assertEquals(before.lastSuccessAt, sync.state.value.lastSuccessAt)
                    assertEquals(count, remote.list().size)
                }
                success(sync.syncNow())
                assertNull(sync.state.value.diagnostic)
                assertNotNull(sync.state.value.lastSuccessAt)
            } finally {
                success(sync.disconnect())
            }
        }
    }

    @Test fun workManagerUsesTheRegisteredAdapter() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "worker-test-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val sync = DropboxSync.initialize(app, DropboxSyncConfig("Worker test", storageNamespace = namespace,
            managedDirectory = "/sample-notes"), notes, demonstrationRemote = SampleRemote(app, "$namespace-files"))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            success(sync.connect(activity))
            withContext(Dispatchers.IO) { notes.add("Durable worker note") }
            success(sync.enqueueSync())
            success(sync.enqueueSync())
            withTimeout(45000) { sync.state.first { it.lastSuccessAt != null && !it.busy } }
            assertEquals(1, success(sync.listBackups()).size)
            success(sync.disconnect())
        }
    }

    @Test fun encryptedBackupRestoreAndRotation() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NotesApplication
        val namespace = "encrypted-test-${UUID.randomUUID()}"
        val notes = NotesAdapter(app, "$namespace-notes")
        val remote = SampleRemote(app, "$namespace-files")
        val sync = DropboxSync.initialize(app, DropboxSyncConfig("Encrypted test", storageNamespace = namespace,
            managedDirectory = "/sample-notes", backupFilePrefix = "Notes", passwordProtectionEnabled = true),
            notes, demonstrationRemote = remote)
        val old = "Demo encrypted passphrase 1".toCharArray()
        val next = "Demo encrypted passphrase 2".toCharArray()
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            try {
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                val connected = sync.connect(activity)
                assertTrue(connected is SyncResult.Success)
                assertEquals(ConnectionStatus.VERIFIED, sync.state.value.connection.status)
                withContext(Dispatchers.IO) { notes.add("Synthetic instrumentation note") }
                withContext(Dispatchers.IO) {
                    remote.simulateRemoteChange(notes.encode(notes.snapshot()))
                }
                kotlinx.coroutines.delay(1100)
                success(sync.setBackupPassword(old, old))
                val backups = success(sync.listBackups())
                assertEquals(2, backups.size)
                val backup = backups.first()
                success(sync.previewRestore(backup))
                assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.previewRestore(backup, next))
                withContext(Dispatchers.IO) { notes.clear() }
                val preview = success(sync.previewRestore(backup))
                assertTrue(success(sync.restore(preview, RestoreMode.REPLACE)).changed)
                assertEquals(listOf("Synthetic instrumentation note"), notes.notes.value)
                success(sync.setSchedule(BackupSchedule(BackupFrequency.OFF)))
                assertEquals(SyncResult.Failure(SyncError.PENDING_UPLOAD), sync.changeBackupPassword(old, next, next))
                assertEquals(PasswordStatus.ROTATION_PENDING, sync.state.value.password)
                assertEquals(2, success(sync.listBackups()).size)
                success(sync.setSchedule(BackupSchedule()))
                kotlinx.coroutines.delay(1100)
                val rotated = requireNotNull(success(sync.syncNow()).uploaded)
                assertNotEquals(backup.id, rotated.id)
                assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.previewRestore(rotated, old))
                success(sync.previewRestore(rotated))
                assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.previewRestore(backup))
                assertEquals(PasswordStatus.READY, sync.state.value.password)
                val historical = success(sync.previewRestore(backup, old))
                sync.dismissRestore(historical)
                assertEquals(SyncResult.Failure(SyncError.INVALID_SELECTION), sync.restore(historical, RestoreMode.REPLACE))
                success(sync.previewRestore(rotated))
                kotlinx.coroutines.delay(1100)
                val later = requireNotNull(success(sync.manualBackup()).uploaded)
                success(sync.previewRestore(later, next))
                assertEquals(SyncResult.Failure(SyncError.INCORRECT_PASSWORD_OR_TAMPERED), sync.previewRestore(later, old))
                success(sync.setEnabled(false))
                assertEquals(SyncResult.Failure(SyncError.DISABLED), sync.syncNow())
            } finally {
                old.fill('\u0000')
                next.fill('\u0000')
            }
        }
    }

    private fun <T> success(result: SyncResult<T>): T = when (result) {
        is SyncResult.Success -> result.value
        is SyncResult.Failure -> throw AssertionError(result.error)
    }
}
