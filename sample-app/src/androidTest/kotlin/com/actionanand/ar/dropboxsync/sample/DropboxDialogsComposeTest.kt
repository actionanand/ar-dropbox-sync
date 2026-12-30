package com.actionanand.ar.dropboxsync.sample

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.*
import com.actionanand.ar.dropboxsync.compose.DropboxPasswordDialog
import com.actionanand.ar.dropboxsync.compose.DropboxScheduleDialog
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel
import com.actionanand.ar.dropboxsync.compose.ManualBackupControls
import com.actionanand.ar.dropboxsync.compose.R as SyncR
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestRule

/** Use Compose semantics, not platform accessibility projections or screen-coordinate field order.
 * The separate device test still exercises the actual IME and screen bounds. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class DropboxDialogsComposeTest {
    private lateinit var compose: ComposeTestRule

    // Use the queued dispatcher only for the three manual recovery tests.
    // Cloud/provider tests use the default: the historical review test stalled
    // on both API levels when it was moved to the queued dispatcher.
    @get:Rule val composeRule = TestRule { base, description ->
        compose = when (description.methodName) {
            "lightManualRecoveryCanRetryAndCancel",
            "darkManualRecoveryCanRetryAndCancel",
            "tamilManualRecoveryCanRetryAndCancel" ->
                createEmptyComposeRule(effectContext = StandardTestDispatcher())
            else -> createEmptyComposeRule()
        }
        compose.apply(base, description)
    }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val policy = PasswordPolicy(8, 18, requireUppercase = true, requireLowercase = true,
        requireNumber = true, requireSpecialCharacter = true, rejectWeakPasswords = true)
    private val passwordTag = "ar-dropbox-password"
    private val confirmationTag = "ar-dropbox-confirm-password"

    @Test fun firstConnectionUnlocksAndOffersRestoreWithoutAnotherSync() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        val namespace = "first-restore-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, namespace)
        val remote = SampleRemote(context, namespace)
        val original = "123456".toCharArray()
        try {
            remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Existing note")), original, Long.MAX_VALUE))
        } finally { original.fill('\u0000') }
        val files = remote.list()
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("First restore", storageNamespace = namespace, managedDirectory = "/sample-notes",
                passwordProtectionEnabled = true, requireEncryptedRestore = true,
                initialSchedule = BackupSchedule(frequency = BackupFrequency.OFF)),
            notes, policy, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                    label = { labels.getString(it) })
            } } }
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_connect))
                .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { it() }
            val unlock = hasText(labels.getString(SyncR.string.ar_dropbox_unlock_password))
            val unlockDialog = unlock and hasAnyAncestor(isDialog())
            awaitNode(unlockDialog)
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
            compose.onNode(unlockDialog).assertDoesNotExist()
            compose.onNode(unlock and isEnabled()).performScrollTo().performClick()
            awaitNode(unlockDialog)
            edit(passwordTag, "wrong")
            save(labels).performClick()
            awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_error_wrong_password)) and hasAnyAncestor(isDialog()))
            edit(passwordTag, "123456")
            save(labels).performClick()
            compose.waitUntil(30_000) { sync.state.value.restore != null }
            val found = hasText(labels.getString(SyncR.string.ar_dropbox_backup_found)) and hasAnyAncestor(isDialog())
            awaitNode(found)
            assertTrue(notes.snapshot().isEmpty())
            assertEquals(files, remote.list())
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_restore_later)).performClick()
            compose.waitUntil(20_000) { sync.state.value.restore == null }
            compose.onNode(found).assertDoesNotExist()
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_restore)).performScrollTo().performClick()
            awaitNode(found)
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_sync_restore)).performClick()
            compose.waitUntil(30_000) { sync.state.value.lastRestoredAt != null }
            assertEquals(listOf("Existing note"), notes.snapshot())
            assertEquals(SyncDecision.CURRENT, sync.state.value.change?.decision)
            assertEquals(BackupFrequency.OFF, sync.state.value.schedule.frequency)
            assertEquals(files, remote.list())
        }
    }

    @Test fun currentReviewRejectsAnOlderHeadAfterTheTemporaryPasswordPrompt() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        val namespace = "review-password-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, namespace)
        val files = SampleRemote(context, namespace)
        val downloads = AtomicInteger(-1)
        val remote = object : BackupRemote by files {
            override suspend fun download(file: BackupFile, limit: Long): ByteArray {
                // The comparison authenticates normally. Its following preview requires a password.
                if (downloads.get() >= 0 && downloads.incrementAndGet() == 2) {
                    throw SyncException(SyncError.PASSWORD_REQUIRED)
                }
                return files.download(file, limit)
            }
        }
        val password = "123456".toCharArray()
        try {
            files.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Compared backup")), password, Long.MAX_VALUE))
            val compared = files.list().single()
            val sync = DropboxSync.initializeWithPasswordPolicy(context,
                DropboxSyncConfig("Review password", storageNamespace = namespace, managedDirectory = "/sample-notes",
                    passwordProtectionEnabled = true, initialSchedule = BackupSchedule(frequency = BackupFrequency.OFF)),
                notes, policy, demonstrationRemote = remote)
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                assertTrue(sync.connect(activity) is SyncResult.Success)
                assertTrue(sync.unlockBackupPassword(password) is SyncResult.Success)
                downloads.set(0)
                try {
                    scenario.onActivity { it.setContent { MaterialTheme { DropboxSyncPanel(sync, it,
                        Modifier.verticalScroll(rememberScrollState()), label = { id -> labels.getString(id) }) } } }
                    val prompt = hasText(labels.getString(SyncR.string.ar_dropbox_restore_password)) and hasAnyAncestor(isDialog())
                    awaitNode(prompt)
                    files.simulateRemoteChange(notes.encode(listOf("New head")))
                    val newer = files.list().single { it != compared }
                    edit(passwordTag, "123456")
                    save(labels).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { it() }
                    compose.waitUntil(20_000) { sync.state.value.restore != null || sync.state.value.diagnostic?.error == SyncError.REMOTE_CHANGED }
                    assertNull("A comparison must not prepare a ticket for the old head", sync.state.value.restore)
                    assertEquals(SyncError.REMOTE_CHANGED, sync.state.value.diagnostic?.error)
                    assertTrue(notes.snapshot().isEmpty())
                    val retry = hasText(labels.getString(SyncR.string.ar_dropbox_retry)) and isEnabled()
                    awaitNode(retry)
                    compose.onNode(retry).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                    compose.waitUntil(60_000) { sync.state.value.restore?.file == newer }
                    assertTrue(notes.snapshot().isEmpty())
                    assertEquals(2, files.list().size)
                } finally { sync.disconnect() }
            }
        } finally { password.fill('\u0000') }
    }

    @Test fun recreatedUnlockPromptRecoversUntilTheUserCancelsIt() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        val namespace = "unlock-recreation-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, namespace)
        val files = SampleRemote(context, namespace)
        val listings = AtomicInteger()
        val remote = object : BackupRemote by files {
            override suspend fun list(): List<BackupFile> {
                listings.incrementAndGet()
                return files.list()
            }
        }
        val password = "123456".toCharArray()
        try {
            files.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Remote note")), password, Long.MAX_VALUE))
        } finally { password.fill('\u0000') }
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Recreated unlock", storageNamespace = namespace, managedDirectory = "/sample-notes",
                passwordProtectionEnabled = true, initialSchedule = BackupSchedule(frequency = BackupFrequency.OFF)),
            notes, policy, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            fun showPanel() = scenario.onActivity { it.setContent { MaterialTheme { DropboxSyncPanel(sync, it,
                Modifier.verticalScroll(rememberScrollState()), label = { id -> labels.getString(id) }) } } }
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            try {
                showPanel()
                val unlock = hasText(labels.getString(SyncR.string.ar_dropbox_unlock_password))
                val dialog = unlock and hasAnyAncestor(isDialog())
                awaitNode(dialog)
                scenario.recreate()
                showPanel()
                awaitNode(dialog)
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                val previousListings = listings.get()
                scenario.recreate()
                showPanel()
                compose.waitUntil(20_000) { listings.get() > previousListings && !sync.state.value.busy }
                val manualUnlock = unlock and isEnabled() and !hasAnyAncestor(isDialog())
                awaitNode(manualUnlock)
                compose.onNode(dialog).assertDoesNotExist()
                compose.onNode(manualUnlock).performScrollTo().performClick()
                awaitNode(dialog)
                assertTrue(notes.snapshot().isEmpty())
            } finally { sync.disconnect() }
        }
    }

    @Test fun successfulDiscoveryDoesNotTakeOverTheNextSyncRetry() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        val namespace = "discovery-retry-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, namespace)
        val files = SampleRemote(context, namespace)
        val failNextList = AtomicBoolean()
        val remote = object : BackupRemote by files {
            override suspend fun list(): List<BackupFile> {
                if (failNextList.getAndSet(false)) throw SyncException(SyncError.NETWORK)
                return files.list()
            }
        }
        notes.add("Waiting for sync")
        val sync = DropboxSync.initialize(context,
            DropboxSyncConfig("Sync retry", storageNamespace = namespace, managedDirectory = "/sample-notes",
                initialSchedule = BackupSchedule(frequency = BackupFrequency.DAILY)),
            notes, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme { DropboxSyncPanel(sync, it,
                Modifier.verticalScroll(rememberScrollState()), label = { id -> labels.getString(id) }) } } }
            try {
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_connect)).performClick()
                compose.waitUntil(20_000) { sync.state.value.change?.decision == SyncDecision.UPLOAD && !sync.state.value.busy }
                assertTrue(files.list().isEmpty())
                failNextList.set(true)
                // Scheduled dispatch reaches the same synchronization operation and diagnostic path.
                assertEquals(SyncResult.Failure(SyncError.NETWORK), sync.syncNow())
                val retry = hasText(labels.getString(SyncR.string.ar_dropbox_retry)) and isEnabled()
                awaitNode(retry)
                compose.onNode(retry).performScrollTo().performClick()
                compose.waitUntil(20_000) { sync.state.value.lastSuccessAt != null }
                assertEquals(1, files.list().size)
            } finally { sync.disconnect() }
        }
    }

    @Test fun manualProviderErrorsAndCancelledReadAllowAnotherSelection() {
        val context = instrumentation.targetContext
        val manager = ManualBackupPasswordManager(context, ManualBackupPasswordConfig(
            UUID.randomUUID().toString(), 4096, 2048,
        ))
        val cancelled = byteArrayOf(3, 4)
        val expected = byteArrayOf(7, 8)
        val restored = AtomicReference<ByteArray>()
        val attempts = AtomicInteger()
        val open = hasText(context.getString(SyncR.string.ar_manual_open))
        val failure = hasText(context.getString(SyncR.string.ar_dropbox_error_storage))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme {
                ManualBackupControls(manager, { error("Unexpected export") }, { error("Unexpected export") }, {
                    when (attempts.incrementAndGet()) {
                        1 -> throw IOException("Provider read failed")
                        2 -> throw SecurityException("URI read grant revoked")
                        3 -> throw FileNotFoundException("Selected file disappeared")
                        4 -> {
                            currentCoroutineContext().cancel()
                            cancelled
                        }
                        else -> expected.copyOf()
                    }
                }, restored::set)
            } } }
            repeat(3) {
                awaitNode(open and isEnabled())
                compose.onNode(open and isEnabled()).performClick()
                awaitNode(failure)
                compose.onNode(isDialog()).assertDoesNotExist()
                assertNull(restored.get())
            }
            compose.onNode(open and isEnabled()).performClick()
            compose.waitUntil(20_000) { cancelled.all { it == 0.toByte() } }
            awaitNode(open and isEnabled())
            compose.onNode(failure).assertDoesNotExist()
            compose.onNode(isDialog()).assertDoesNotExist()
            assertNull(restored.get())
            compose.onNode(open and isEnabled()).performClick()
            compose.waitUntil(20_000) { restored.get()?.contentEquals(expected) == true }
            compose.onNode(isDialog()).assertDoesNotExist()
            assertEquals(5, attempts.get())
        }
    }

    @Test fun repeatedCreateActionDoesNotStartAnotherBackup() {
        val context = instrumentation.targetContext
        val manager = ManualBackupPasswordManager(context, ManualBackupPasswordConfig(
            UUID.randomUUID().toString(), 4096, 2048, passwordProtectionEnabled = false,
        ))
        val started = AtomicInteger()
        val completed = AtomicInteger()
        val payload = CompletableDeferred<ByteArray>()
        val create = hasText(context.getString(SyncR.string.ar_manual_create))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme {
                ManualBackupControls(manager, { started.incrementAndGet(); payload.await() },
                    { it.fill(0); completed.incrementAndGet() }, { null }, { error("Unexpected restore") })
            } } }
            compose.onNode(create and isEnabled()).performSemanticsAction(SemanticsActions.OnClick) {
                it()
                it()
            }
            awaitNode(create and !isEnabled())
            assertEquals(1, started.get())
            payload.complete(byteArrayOf(1))
            awaitNode(create and isEnabled())
            assertEquals(1, completed.get())
        }
    }

    @Test fun manualControlsResumeOnceOfferTemporaryRestoreAndConfirmReset() {
        val labels = instrumentation.targetContext.localized("en")
        val manager = ManualBackupPasswordManager(labels, ManualBackupPasswordConfig(
            UUID.randomUUID().toString(), 4096, 2048, compressionEnabled = true, passwordPolicy = policy,
        ))
        val expected = "Synthetic offline sample".encodeToByteArray()
        val legacy = PasswordEnvelope.encrypt(expected, charArrayOf('a'), 4096)
        val selected = AtomicReference(legacy)
        val current = AtomicReference<ByteArray>()
        val writes = AtomicInteger()
        val restores = AtomicInteger()
        fun button(id: Int) = compose.onNodeWithText(labels.getString(id))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    ManualBackupControls(manager, { expected.copyOf() }, {
                        current.set(it.copyOf())
                        writes.incrementAndGet()
                        it.fill(0)
                    }, { selected.get().copyOf() }, {
                        assertArrayEquals(expected, it)
                        it.fill(0)
                        restores.incrementAndGet()
                    }, label = { labels.getString(it) })
                }
            } }
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_create)) and isEnabled())
            button(SyncR.string.ar_manual_create).performClick()
            awaitNode(hasTestTag(passwordTag))
            save(labels).assertIsNotEnabled()
            button(SyncR.string.ar_dropbox_cancel).performClick()
            assertEquals(0, writes.get())

            button(SyncR.string.ar_manual_create).performClick()
            awaitNode(hasTestTag(passwordTag))
            edit(passwordTag, "NativeStrong8!")
            assertRule(PasswordRule.UPPERCASE, true, labels)
            compose.onAllNodesWithContentDescription(labels.getString(SyncR.string.ar_dropbox_show_password))[0]
                .performClick()
            compose.onNodeWithContentDescription(labels.getString(SyncR.string.ar_dropbox_hide_password)).assertExists()
            edit(confirmationTag, "NativeStrong8!")
            save(labels).assertIsEnabled().performClick()
            compose.waitUntil(20_000) { writes.get() == 1 }
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_create)) and isEnabled())
            button(SyncR.string.ar_manual_create).performClick()
            compose.waitUntil(20_000) { writes.get() == 2 }
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()

            selected.set(checkNotNull(current.get()))
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_open)) and isEnabled())
            button(SyncR.string.ar_manual_open).performClick()
            compose.waitUntil(20_000) { restores.get() == 1 }
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()

            selected.set(legacy)
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_open)) and isEnabled())
            button(SyncR.string.ar_manual_open).performClick()
            awaitNode(hasTestTag(passwordTag))
            button(SyncR.string.ar_dropbox_error_wrong_password).assertExists()
            edit(passwordTag, "a")
            save(labels).assertIsEnabled().performClick()
            compose.waitUntil(20_000) { restores.get() == 2 }

            // Wait for the restore coroutine's finally block and for each
            // dialog to be retired before clicking the underlying controls.
            fun control(id: Int) = hasText(labels.getString(id)) and isEnabled() and !hasAnyAncestor(isDialog())
            fun dialogControl(id: Int) = hasText(labels.getString(id)) and isEnabled() and hasAnyAncestor(isDialog())
            fun click(matcher: SemanticsMatcher) {
                awaitNode(matcher)
                compose.onNode(matcher).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            }
            val warning = hasText(labels.getString(SyncR.string.ar_manual_reset_warning)) and hasAnyAncestor(isDialog())
            val reset = control(SyncR.string.ar_manual_reset)
            click(control(SyncR.string.ar_manual_change))
            awaitNode(hasTestTag("ar-dropbox-current-password"))
            click(dialogControl(SyncR.string.ar_dropbox_cancel))
            awaitNoDialog()
            click(reset)
            awaitNode(warning)
            compose.onNode(warning).assertExists()
            click(dialogControl(SyncR.string.ar_dropbox_cancel))
            awaitNoDialog()
            compose.onNode(warning).assertDoesNotExist()
            click(reset)
            awaitNode(warning)
            click(dialogControl(SyncR.string.ar_dropbox_continue))
            awaitNode(hasTestTag(passwordTag))
            compose.onNodeWithTag("ar-dropbox-current-password").assertDoesNotExist()
            edit(passwordTag, "AnotherStrong7!")
            edit(confirmationTag, "AnotherStrong7!")
            click(dialogControl(SyncR.string.ar_dropbox_reset_confirm))
            awaitNoDialog()
            awaitNode(control(SyncR.string.ar_manual_create))
            assertEquals(2, writes.get())
        }
    }

    @Test fun lightManualRecoveryCanRetryAndCancel() = recoverUnreadableManualPassword("en", dark = false)

    @Test fun protectedManualControlsRetireDelayedRequestsAndHistoricalPassword() {
        val labels = instrumentation.targetContext.localized("en")
        val manager = ManualBackupPasswordManager(labels, ManualBackupPasswordConfig(
            UUID.randomUUID().toString(), 4096, 2048,
        ))
        val password = "Synthetic-strong-42".toCharArray()
        runBlocking { assertTrue(manager.setPassword(password, password) is ManualBackupResult.Success) }
        password.fill('\u0000')
        val coordinator = BackupAuthorizationCoordinator()
        val host = AtomicReference<BackupAuthorization?>()
        val payload = "Synthetic snapshot".encodeToByteArray()
        val historical = PasswordEnvelope.encrypt(payload, charArrayOf('a'), 4096)
        val snapshot = AtomicReference(CompletableDeferred<ByteArray>())
        val selection = AtomicReference(CompletableDeferred<ByteArray>())
        val snapshots = AtomicInteger()
        val picks = AtomicInteger()
        val writes = AtomicInteger()
        val restores = AtomicInteger()
        fun button(id: Int) = compose.onNodeWithText(labels.getString(id))
        fun unlocked() { host.set(coordinator.authorize()) }
        fun assertExpired() = awaitNode(hasText(labels.getString(SyncR.string.ar_manual_authorization_expired)))

        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                ManualBackupControls(manager, activity, null, host::get,
                    { snapshots.incrementAndGet(); snapshot.get().await() },
                    { it.fill(0); writes.incrementAndGet() },
                    { picks.incrementAndGet(); selection.get().await() },
                    { assertArrayEquals(payload, it); it.fill(0); restores.incrementAndGet() },
                    label = { labels.getString(it) })
            } } }
            val create = button(SyncR.string.ar_manual_create)
            val open = button(SyncR.string.ar_manual_open)
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_create)) and isEnabled())
            create.performClick()
            assertExpired()
            assertEquals(0, snapshots.get())
            unlocked()
            create.performClick()
            compose.waitUntil(20_000) { snapshots.get() == 1 }
            coordinator.revoke()
            unlocked()
            val abandoned = payload.copyOf()
            snapshot.get().complete(abandoned)
            assertExpired()
            assertEquals(0, writes.get())
            assertTrue(abandoned.all { it == 0.toByte() })

            open.performClick()
            compose.waitUntil(20_000) { picks.get() == 1 }
            coordinator.revoke()
            unlocked()
            val unread = historical.copyOf()
            selection.get().complete(unread)
            assertExpired()
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()
            assertTrue(unread.all { it == 0.toByte() })

            val retired = historical.copyOf()
            selection.set(CompletableDeferred(retired))
            open.performClick()
            awaitNode(hasTestTag(passwordTag))
            coordinator.revoke()
            unlocked()
            edit(passwordTag, "a")
            save(labels).performClick()
            assertExpired()
            assertEquals(0, restores.get())
            assertTrue(retired.all { it == 0.toByte() })

            selection.set(CompletableDeferred(historical.copyOf()))
            open.performClick()
            awaitNode(hasTestTag(passwordTag))
            edit(passwordTag, "a")
            save(labels).performClick()
            compose.waitUntil(20_000) { restores.get() == 1 }
        }
    }

    @Test fun darkManualRecoveryCanRetryAndCancel() = recoverUnreadableManualPassword("sa", dark = true)

    @Test fun tamilManualRecoveryCanRetryAndCancel() = recoverUnreadableManualPassword("ta", dark = false)

    private fun recoverUnreadableManualPassword(language: String, dark: Boolean) {
        val context = instrumentation.targetContext
        val labels = context.localized(language)
        val namespace = "recovery-${UUID.randomUUID()}"
        val manager = ManualBackupPasswordManager(context,
            ManualBackupPasswordConfig(namespace, 4096, 2048, passwordPolicy = policy))
        val historical = "original".encodeToByteArray()
        val replacement = "next selection".encodeToByteArray()
        val password = "NativeStrong8!".toCharArray()
        val encrypted = try {
            runBlocking {
                assertTrue(manager.setPassword(password, password) is ManualBackupResult.Success)
                (manager.encode(historical) as ManualBackupResult.Success).value
            }
        } finally { password.fill('\u0000') }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("manual-password-v1\u0000${context.packageName}\u0000$namespace".encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        // Only damage the credential created for this test namespace.
        val record = File(context.noBackupFilesDir, "ar-dropbox-sync/$digest/manual-password")
        assertTrue(record.isFile)
        val corrupted = record.readBytes().copyOf(4)
        record.writeBytes(corrupted)

        val selected = AtomicReference(encrypted)
        val borrowed = AtomicReference<ByteArray>()
        val restored = AtomicReference<ByteArray>()
        val selectionFailure = AtomicReference(false)
        fun open() {
            val label = labels.getString(SyncR.string.ar_manual_open)
            awaitNode(hasText(label) and isEnabled())
            compose.onNodeWithText(label).performClick()
        }
        val recovery = hasText(labels.getString(SyncR.string.ar_manual_saved_password_unavailable)) and hasAnyAncestor(isDialog())
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                CompositionLocalProvider(LocalConfiguration provides labels.resources.configuration) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        ManualBackupControls(manager, { error("Unexpected export") }, { error("Unexpected export") }, {
                            if (selectionFailure.get()) throw java.io.IOException()
                            selected.get().copyOf().also(borrowed::set)
                        }, restored::set, label = { labels.getString(it) })
                    }
                }
            } }
            selectionFailure.set(true)
            open()
            awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_error_storage)))
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()

            selectionFailure.set(false)
            open()
            awaitNode(recovery)
            compose.onNodeWithTag(confirmationTag).assertDoesNotExist()
            val cancelled = checkNotNull(borrowed.get())
            val cancel = hasText(labels.getString(SyncR.string.ar_dropbox_cancel)) and hasAnyAncestor(isDialog()) and isEnabled()
            awaitNode(cancel)
            compose.onNode(cancel).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            awaitNoDialog()
            compose.waitUntil(20_000) { cancelled.all { it == 0.toByte() } }
            assertNull(restored.get())

            selected.set(replacement)
            open()
            compose.waitUntil(20_000) { restored.get()?.contentEquals(replacement) == true }
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()
            restored.set(null)

            selected.set(encrypted)
            open()
            awaitNode(recovery)
            val readyPassword = hasTestTag(passwordTag) and isEnabled()
            val readySave = hasText(labels.getString(SyncR.string.ar_dropbox_save)) and hasAnyAncestor(isDialog()) and isEnabled()
            awaitNode(readyPassword)
            edit(passwordTag, "x")
            awaitNode(readySave)
            compose.onNode(readySave).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_error_wrong_password)) and hasAnyAncestor(isDialog()))
            assertNull(restored.get())
            awaitNode(readyPassword)
            edit(passwordTag, "NativeStrong8!")
            awaitNode(readySave)
            compose.onNode(readySave).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            compose.waitUntil(60_000) { restored.get()?.contentEquals(historical) == true }
            awaitNoDialog()
            awaitNode(hasText(labels.getString(SyncR.string.ar_manual_open)) and isEnabled())
            assertArrayEquals(corrupted, record.readBytes())
        }
    }

    @Test fun historicalDropboxSelectionFallsBackToAOneTimePasswordDialog() {
        fun phase(message: String) {
            Log.i("TestRunner", "Historical review: $message")
        }
        phase("initialize fixture")
        val labels = instrumentation.targetContext.localized("en")
        val context = instrumentation.targetContext.applicationContext
        val id = "restore-password-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        val sync = DropboxSync.initialize(context, DropboxSyncConfig("Historical preview", storageNamespace = id,
            managedDirectory = "/sample-notes", backupFilePrefix = "Notes", passwordProtectionEnabled = true),
            notes, demonstrationRemote = remote)
        val current = "Current-test-password".toCharArray()
        val old = charArrayOf('a')
        try {
            // Complete the native setup before mounting the panel. Keep the
            // default Compose scheduler for this real I/O and lifecycle test.
            phase("launch activity")
            val latest = ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                phase("prepare encrypted fixtures")
                val (older, latest) = runBlocking {
                    assertTrue(sync.connect(activity) is SyncResult.Success)
                    assertTrue(sync.setBackupPassword(current, current) is SyncResult.Success)
                    val payload = notes.encode(listOf("Synthetic note"))
                    remote.uploadNew("/sample-notes/Notes-old.backup", PasswordEnvelope.encrypt(payload, old, 4096)) to
                        remote.uploadNew("/sample-notes/Notes-current.backup", PasswordEnvelope.encrypt(payload, current, 4096))
                }
                val panelVisible = mutableStateOf(true)
                phase("mount panel and await connection review")
                scenario.onActivity { activity.setContent {
                    MaterialTheme {
                        if (panelVisible.value) {
                            DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                                label = { labels.getString(it) })
                        }
                    }
                } }
                fun dialogControl(id: Int) = hasText(labels.getString(id)) and hasAnyAncestor(isDialog()) and isEnabled()
                fun click(matcher: SemanticsMatcher) {
                    awaitNode(matcher)
                    compose.onNode(matcher).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                }
                fun noReview() {
                    compose.waitUntil(20_000) {
                        sync.state.value.restore == null && !sync.state.value.busy &&
                            sync.operationState.value?.active != true
                    }
                    awaitNoDialog()
                }
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_backup_found)) and hasAnyAncestor(isDialog()),
                    timeoutMillis = 60_000)
                click(dialogControl(SyncR.string.ar_dropbox_restore_later))
                noReview()
                phase("connection review dismissed; open history")
                val list = hasText(labels.getString(SyncR.string.ar_dropbox_list)) and isEnabled()
                awaitNode(list)
                compose.onNode(list).performScrollTo().performClick()
                fun select(file: BackupFile) {
                    val tag = "ar-dropbox-backup-${file.id}"
                    awaitNode(hasTestTag(tag) and isEnabled())
                    compose.onNodeWithTag(tag).performScrollTo().performClick()
                    click(dialogControl(SyncR.string.ar_dropbox_continue))
                }
                phase("review latest with saved password")
                select(latest)
                compose.waitUntil(60_000) { sync.state.value.restore?.file == latest }
                val cancel = dialogControl(SyncR.string.ar_dropbox_cancel)
                awaitNode(cancel)
                compose.onNodeWithTag(passwordTag).assertDoesNotExist()
                click(cancel)
                noReview()
                phase("review older backup and await one-time password")
                select(older)
                awaitNode(hasTestTag(passwordTag) and isEnabled(), timeoutMillis = 60_000)
                awaitNode(hasAnyAncestor(isDialog()) and hasText(labels.getString(SyncR.string.ar_dropbox_error_wrong_password)))
                assertEquals(PasswordStatus.READY, sync.state.value.password)
                edit(passwordTag, "a")
                phase("submit one-time password")
                click(dialogControl(SyncR.string.ar_dropbox_save))
                compose.waitUntil(60_000) {
                    sync.state.value.restore?.file == older && !sync.state.value.busy &&
                        sync.operationState.value?.active != true
                }
                // The historical password dialog must be gone and the actual
                // restore review visible before cancelling it.
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_restore)) and hasAnyAncestor(isDialog()))
                compose.onNodeWithTag(passwordTag).assertDoesNotExist()
                phase("historical review ready; dismiss")
                click(cancel)
                noReview()
                // Remove the panel from its existing composition on the main
                // thread, then wait for its effects and semantics to disappear.
                // Do not replace the Activity's root while it is recomposing.
                phase("unmount panel and await idle")
                compose.runOnIdle { panelVisible.value = false }
                compose.waitForIdle()
                compose.onNodeWithTag("ar-dropbox-backup-${older.id}").assertDoesNotExist()
                awaitNoDialog()
                phase("close activity")
                latest
            }
            // Do not publish new native state into a closing composition.
            phase("verify saved password after activity closed")
            runBlocking {
                assertTrue(sync.previewRestore(latest) is SyncResult.Success)
                assertEquals(latest, sync.state.value.restore?.file)
                assertEquals(PasswordStatus.READY, sync.state.value.password)
                assertTrue(notes.snapshot().isEmpty())
            }
        } finally {
            phase("disconnect and clear fixture passwords")
            try { runBlocking { sync.disconnect() } }
            finally { current.fill('\u0000'); old.fill('\u0000') }
        }
    }

    @Test fun scheduleAndNetworkOpenInsideTheLocalizedPanel() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        for (language in listOf("en", "ta", "sa")) for (dark in listOf(false, true)) {
            val id = "schedule-${UUID.randomUUID()}"
            val labels = context.localized(language)
            val remote = SampleRemote(context, "$id-files")
            val listing = AtomicReference<CompletableDeferred<Unit>?>()
            val transport = object : BackupRemote by remote {
                override suspend fun list(): List<BackupFile> {
                    listing.get()?.await()
                    return remote.list()
                }
            }
            val sync = DropboxSync.initialize(context,
                DropboxSyncConfig("Schedule test", storageNamespace = id, managedDirectory = "/sample-notes",
                    passwordProtectionEnabled = false), NotesAdapter(context, "$id-notes"), demonstrationRemote = transport)
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                assertTrue(sync.connect(activity) is SyncResult.Success)
                try {
                    scenario.onActivity { activity.setContent {
                        CompositionLocalProvider(LocalConfiguration provides labels.resources.configuration) {
                            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                                DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()))
                            }
                        }
                    } }
                    val settings = labels.getString(SyncR.string.ar_dropbox_schedule_settings)
                    awaitNode(hasText(settings) and isEnabled())
                    compose.onNodeWithTag("ar-dropbox-panel-mode").performScrollTo().performClick()
                    assertDropdownMatchesControl("ar-dropbox-panel-mode")
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    compose.onNodeWithTag("ar-dropbox-panel-mode-menu").assertDoesNotExist()
                    if (language == "en" && !dark) {
                        compose.onNodeWithTag("ar-dropbox-panel-mode").performClick()
                        val release = CompletableDeferred<Unit>()
                        listing.set(release)
                        val check = async(kotlinx.coroutines.Dispatchers.Default) { sync.listBackups() }
                        try {
                            awaitNode(hasTestTag("ar-dropbox-panel-mode") and isNotEnabled())
                            compose.onNodeWithTag("ar-dropbox-panel-mode-menu").assertDoesNotExist()
                        } finally {
                            release.complete(Unit)
                            listing.set(null)
                        }
                        assertTrue(check.await() is SyncResult.Success)
                        awaitNode(hasTestTag("ar-dropbox-panel-mode") and isEnabled())
                        compose.onNodeWithTag("ar-dropbox-panel-mode-menu").assertDoesNotExist()
                    }
                    compose.onNodeWithText(settings).performScrollTo().performClick()
                    compose.onNodeWithTag("ar-dropbox-mode").performScrollTo().performClick()
                    assertDropdownMatchesControl("ar-dropbox-mode")
                    compose.onNodeWithTag("ar-dropbox-mode-option-3").performScrollTo().performClick()
                    compose.onNodeWithTag("ar-dropbox-weekday").performScrollTo().performClick()
                    assertDropdownMatchesControl("ar-dropbox-weekday")
                    compose.onNode(hasAnyAncestor(isPopup()) and isSelected()).assertIsDisplayed()
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    compose.onNodeWithTag("ar-dropbox-weekday-menu").assertDoesNotExist()
                    compose.onNodeWithTag("ar-dropbox-schedule-time").performScrollTo().performClick()
                    awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_time)))
                    save(labels).performClick()
                    awaitNode(hasTestTag("ar-dropbox-network"))
                    compose.onNodeWithTag("ar-dropbox-network").performScrollTo().performClick()
                    assertDropdownMatchesControl("ar-dropbox-network")
                    compose.onNodeWithTag("ar-dropbox-network-option-2").performScrollTo().performClick()
                    save(labels).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { it() }
                    compose.waitUntil(timeoutMillis = 20_000) {
                        sync.state.value.schedule.network == BackupNetwork.WIFI &&
                            sync.state.value.schedule.frequency == BackupFrequency.WEEKLY
                    }
                    assertTrue(remote.list().isEmpty())
                } finally { sync.disconnect() }
            }
        }
    }

    @Test fun explicitSyncReopensPasswordAfterCancelAndContinuesOnce() = runBlocking {
        for (encryptedCloud in listOf(false, true)) {
            val context = instrumentation.targetContext.applicationContext
            val id = "sync-password-${UUID.randomUUID()}"
            val labels = context.localized("en")
            val notes = NotesAdapter(context, "$id-notes")
            val remote = SampleRemote(context, "$id-files")
            val sync = DropboxSync.initializeWithPasswordPolicy(context,
                DropboxSyncConfig("Explicit sync", storageNamespace = id, managedDirectory = "/sample-notes",
                    passwordProtectionEnabled = true), notes, policy, demonstrationRemote = remote)
            if (encryptedCloud) {
                remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Old backup")),
                    "123456".toCharArray(), Long.MAX_VALUE))
            } else notes.add("Local data")
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                lateinit var activity: NotesActivity
                scenario.onActivity { activity = it }
                assertTrue(sync.connect(activity) is SyncResult.Success)
                try {
                    scenario.onActivity { activity.setContent { MaterialTheme {
                        DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                            label = { labels.getString(it) })
                    } } }
                    val syncLabel = labels.getString(SyncR.string.ar_dropbox_sync)
                    val manualSync = compose.onNodeWithText(syncLabel)
                    val title = labels.getString(if (encryptedCloud) SyncR.string.ar_dropbox_unlock_password
                        else SyncR.string.ar_dropbox_set_password)
                    if (encryptedCloud) {
                        awaitNode(hasText(title) and hasAnyAncestor(isDialog()))
                        compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                    }
                    repeat(2) { attempt ->
                        awaitNode(hasText(syncLabel) and isEnabled())
                        manualSync.performScrollTo().performClick()
                        awaitNode(hasTestTag(passwordTag))
                        compose.onNode(hasText(title) and hasAnyAncestor(isDialog())).assertExists()
                        if (attempt == 0) compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                    }
                    edit(passwordTag, if (encryptedCloud) "123456" else "Ta9!kX3z")
                    if (!encryptedCloud) edit(confirmationTag, "Ta9!kX3z")
                    save(labels).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { it() }
                    compose.waitUntil(timeoutMillis = 60_000) {
                        sync.state.value.password == PasswordStatus.READY &&
                            sync.state.value.lastAttemptAt != null && !sync.state.value.busy
                    }
                    assertEquals(1, remote.list().size)
                    if (encryptedCloud) {
                        assertEquals(SyncDecision.RESTORE_AVAILABLE, sync.state.value.change?.decision)
                        compose.waitUntil(timeoutMillis = 20_000) { sync.state.value.restore != null }
                        assertTrue(notes.snapshot().isEmpty())
                    }
                    sync.setSchedule(sync.state.value.schedule.copy(frequency = BackupFrequency.OFF))
                    assertEquals(SyncResult.Failure(SyncError.DISABLED), sync.syncNow())
                    assertEquals(1, remote.list().size)
                } finally { sync.disconnect() }
            }
        }
    }

    @Test fun sharedPasswordDialogBlocksInputAndDismissalDuringSubmissionThenOffersRetry() {
        val labels = instrumentation.targetContext.localized("en")
        val submitting = mutableStateOf(false)
        val error = mutableStateOf<String?>(null)
        val submits = AtomicInteger()
        val dismissals = AtomicInteger()
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent { MaterialTheme {
                    DropboxPasswordDialog("Manual backup test", true, false, { dismissals.incrementAndGet() },
                        { old, password, repeat ->
                            listOf(old, password, repeat).forEach { it.fill('\u0000') }
                            submitting.value = true
                            submits.incrementAndGet()
                        }, policy, submitting = submitting.value, submissionError = error.value,
                        label = { labels.getString(it) })
                } }
            }
            edit(passwordTag, "Ta9!kX3z")
            edit(confirmationTag, "Ta9!kX3z")
            save(labels).performClick()
            awaitNode(hasTestTag("ar-dropbox-password-progress"))
            compose.onNodeWithTag(passwordTag).assertDoesNotExist()
            compose.onNodeWithTag("$passwordTag-visibility").assertDoesNotExist()
            save(labels).assertIsNotEnabled()
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).assertIsNotEnabled()
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_BACK").close()
            compose.onNodeWithTag("ar-dropbox-password-progress").assertExists()
            assertEquals(0, dismissals.get())
            assertEquals(1, submits.get())
            compose.runOnIdle { error.value = "Connection unavailable"; submitting.value = false }
            compose.onNodeWithText("Connection unavailable").assertExists()
            edit(passwordTag, "Ta9!kX3z")
            edit(confirmationTag, "Ta9!kX3z")
            save(labels).assertIsEnabled()
        }
    }

    @Test fun forgottenPasswordFlowRequiresReviewAndCanBeCancelledWithoutDeletion() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        val id = "reset-panel-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        notes.add("Local note")
        remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Old backup")),
            "123456".toCharArray(), Long.MAX_VALUE))
        val original = remote.list().single()
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Reset panel", storageNamespace = id, managedDirectory = "/sample-notes",
                backupFilePrefix = "Notes", passwordProtectionEnabled = true, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            notes, policy, demonstrationRemote = remote)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            try {
                scenario.onActivity { activity.setContent { MaterialTheme {
                    DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()),
                        label = { labels.getString(it) })
                } } }
                val syncLabel = labels.getString(SyncR.string.ar_dropbox_sync)
                val forgot = labels.getString(SyncR.string.ar_dropbox_forgot_password)
                repeat(2) { attempt ->
                    if (attempt != 0) {
                        awaitNode(hasText(syncLabel) and isEnabled())
                        compose.onNodeWithText(syncLabel).performScrollTo().performClick()
                    }
                    val action = hasText(forgot) and hasAnyAncestor(isDialog())
                    awaitNode(action)
                    compose.onNode(action).performScrollTo().performClick()
                    awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_reset_warning)))
                    compose.onNodeWithText(original.path.substringAfterLast('/')).assertExists()
                    assertEquals(listOf(original), remote.list())
                    if (attempt == 0) compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                }
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_reset_continue)).performClick()
                edit(passwordTag, "Ta9!kX3z")
                edit(confirmationTag, "Ta9!kX3z")
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_reset_confirm))
                    .assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick) { it() }
                compose.waitUntil(timeoutMillis = 60_000) {
                    sync.state.value.password == PasswordStatus.READY && !sync.passwordResetPending.value &&
                        !sync.state.value.busy
                }
                assertNotEquals(original, remote.list().single())
                assertEquals(listOf("Local note"), notes.snapshot())
            } finally { sync.disconnect() }
        }
    }

    @Test fun changePasswordCanReviewAResetAndPendingResetOffersOnlyDedicatedRecoveryControls() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val labels = context.localized("en")
        fun label(id: Int) = labels.getString(id)
        val id = "change-reset-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        val offlineDuringDeletion = java.util.concurrent.atomic.AtomicBoolean(true)
        val transport = object : BackupRemote by remote {
            override suspend fun deleteIfCurrent(file: BackupFile) {
                if (offlineDuringDeletion.get()) throw SyncException(SyncError.NETWORK)
                remote.deleteIfCurrent(file)
            }
        }
        notes.add("Keep local notes")
        val old = "123456".toCharArray()
        remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Protected history")), old, Long.MAX_VALUE))
        val original = remote.list().single()
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Change password reset", storageNamespace = id, managedDirectory = "/sample-notes",
                backupFilePrefix = "Notes", passwordProtectionEnabled = true, retentionScope = RetentionScope.MANAGED_DIRECTORY),
            notes, policy, demonstrationRemote = transport)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            try {
                assertTrue(sync.unlockBackupPassword(old) is SyncResult.Success)
                scenario.onActivity { activity.setContent { MaterialTheme {
                    DropboxSyncPanel(sync, activity, Modifier.verticalScroll(rememberScrollState()), label = { label(it) })
                } } }
                awaitNode(hasText(label(SyncR.string.ar_dropbox_restore)) and hasAnyAncestor(isDialog()))
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_cancel)).performClick()
                val change = label(SyncR.string.ar_dropbox_change_password)
                awaitNode(hasText(change) and isEnabled())
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_advanced)).performScrollTo().performClick()
                compose.onNodeWithText(change).performScrollTo().performClick()
                awaitNode(hasTestTag("ar-dropbox-current-password"))
                compose.onNode(hasText(label(SyncR.string.ar_dropbox_forgot_password)) and hasAnyAncestor(isDialog()))
                    .performScrollTo().performClick()
                awaitNode(hasText(label(SyncR.string.ar_dropbox_reset_warning)))
                compose.onNodeWithText(original.path.substringAfterLast('/')).assertExists()
                assertEquals(listOf(original), remote.list())
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_reset_continue)).performClick()
                edit(passwordTag, "Ta9!kX3z")
                edit(confirmationTag, "Ta9!kX3z")
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_reset_confirm)).assertIsEnabled()
                    .performSemanticsAction(SemanticsActions.OnClick) { it() }
                val resume = label(SyncR.string.ar_dropbox_reset_resume)
                awaitNode(hasText(resume) and isEnabled(), timeoutMillis = 60_000)
                assertEquals(SyncError.NETWORK, sync.state.value.diagnostic?.error)
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_retry)).assertDoesNotExist()
                assertEquals(SyncResult.Failure(SyncError.PENDING_UPLOAD), sync.syncNow())
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_pending)).assertDoesNotExist()
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_check)).assertDoesNotExist()
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_list)).assertDoesNotExist()
                compose.onNodeWithText(label(SyncR.string.ar_dropbox_reset_review)).assertIsEnabled()
                assertTrue(original in remote.list())
                offlineDuringDeletion.set(false)
                compose.onNodeWithText(resume).performScrollTo().performClick()
                compose.waitUntil(timeoutMillis = 60_000) { !sync.passwordResetPending.value && !sync.state.value.busy }
                assertNotEquals(original, remote.list().single())
                assertEquals(listOf("Keep local notes"), notes.snapshot())
            } finally {
                old.fill('\u0000')
                sync.disconnect()
            }
        }
    }

    @Test fun openSetupTransitionsToUnlockWhenTheLatestBackupBecomesEncrypted() = runBlocking {
        val context = instrumentation.targetContext.applicationContext
        val id = "setup-race-${UUID.randomUUID()}"
        val notes = NotesAdapter(context, "$id-notes")
        val remote = SampleRemote(context, "$id-files")
        val sync = DropboxSync.initializeWithPasswordPolicy(context,
            DropboxSyncConfig("Setup race", storageNamespace = id, managedDirectory = "/sample-notes",
                passwordProtectionEnabled = true), notes, policy, demonstrationRemote = remote)
        notes.add("Local copy")
        remote.simulateRemoteChange(notes.encode(listOf("Earlier plaintext")))
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            lateinit var activity: NotesActivity
            scenario.onActivity { activity = it }
            assertTrue(sync.connect(activity) is SyncResult.Success)
            val panelVisible = mutableStateOf(true)
            try {
                val labels = context.localized("en")
                scenario.onActivity { activity.setContent { MaterialTheme {
                    if (panelVisible.value) DropboxSyncPanel(sync, activity,
                        Modifier.verticalScroll(rememberScrollState()), label = { labels.getString(it) })
                } } }
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_restore)) and hasAnyAncestor(isDialog()))
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                val setup = labels.getString(SyncR.string.ar_dropbox_set_password)
                compose.waitUntil(timeoutMillis = 20_000) {
                    compose.onAllNodes(hasText(setup) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
                }
                val scheduleSettings = labels.getString(SyncR.string.ar_dropbox_schedule_settings)
                compose.onNodeWithText(scheduleSettings).performScrollTo().assertIsNotEnabled()
                compose.onNodeWithText(setup).performScrollTo().performClick()
                awaitNode(hasTestTag(passwordTag))
                kotlinx.coroutines.delay(1100)
                val old = "123456".toCharArray()
                try {
                    remote.simulateRemoteChange(PasswordEnvelope.encrypt(notes.encode(listOf("Encrypted copy")), old, Long.MAX_VALUE))
                } finally { old.fill('\u0000') }
                edit(passwordTag, "Ta9!kX3z")
                edit(confirmationTag, "Ta9!kX3z")
                save(labels).assertIsEnabled().performClick()
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_unlock_password)))
                compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").assertDoesNotExist()
                compose.onNodeWithTag(confirmationTag).assertDoesNotExist()
                edit(passwordTag, "123456")
                save(labels).assertIsEnabled().performClick()
                compose.waitUntil(timeoutMillis = 20_000) {
                    sync.state.value.password == PasswordStatus.READY && !sync.state.value.busy
                }
                awaitNode(hasText(labels.getString(SyncR.string.ar_dropbox_restore)) and hasAnyAncestor(isDialog()))
                compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_cancel)).performClick()
                compose.onNodeWithText(scheduleSettings).performScrollTo().assertIsEnabled()
                assertEquals(listOf("Local copy"), notes.snapshot())
                assertEquals(2, remote.list().size)
            } finally {
                scenario.onActivity { panelVisible.value = false }
                compose.waitForIdle()
                sync.disconnect()
            }
        }
    }

    @Test fun passwordRulesAreReactiveAndUnlockAcceptsAnOldPassword() {
        val labels = instrumentation.targetContext.localized("en")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = true)
            save(labels).assertIsNotEnabled()
            assertRule(PasswordRule.UPPERCASE, false, labels)
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            assertRule(PasswordRule.WEAK_PASSWORD, false, labels)
            edit(passwordTag, "T")
            assertRule(PasswordRule.MAXIMUM_LENGTH, true, labels)
            edit(passwordTag, "")
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            edit(passwordTag, "Ta9!kX3z")
            edit(confirmationTag, "Ta9!kX3y")
            compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_password_mismatch),
                useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            save(labels).assertIsNotEnabled()
            edit(confirmationTag, "Ta9!kX3z")
            save(labels).assertIsEnabled()
            assertRule(PasswordRule.UPPERCASE, true, labels)
            assertRule(PasswordRule.MAXIMUM_LENGTH, true, labels)
            compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").performScrollTo().assertIsDisplayed()
            screenshot("password-rules-en")
            compose.onNodeWithTag("$passwordTag-visibility", useUnmergedTree = true)
                .performScrollTo().assertContentDescriptionEquals(labels.getString(SyncR.string.ar_dropbox_show_password))
                .performClick()
            compose.onNodeWithTag("$passwordTag-visibility", useUnmergedTree = true)
                .assertContentDescriptionEquals(labels.getString(SyncR.string.ar_dropbox_hide_password))
            edit(passwordTag, "ta9!kx3z")
            edit(confirmationTag, "ta9!kx3z")
            save(labels).assertIsNotEnabled()
            assertRule(PasswordRule.UPPERCASE, false, labels)
            edit(passwordTag, "Ta9!kX3zR5^uPq7HNdZ")
            assertRule(PasswordRule.MAXIMUM_LENGTH, false, labels)
            val count = labels.getString(SyncR.string.ar_dropbox_password_count, 19, 18)
            compose.onNodeWithText(count, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            save(labels).assertIsNotEnabled()
        }
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            showPassword(scenario, "en", create = false)
            compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").assertDoesNotExist()
            edit(passwordTag, "123456")
            save(labels).assertIsEnabled()
        }
    }

    @Test fun localizedPasswordRulesRenderInLightAndDarkThemes() {
        for ((locale, dark) in listOf("en" to false, "ta" to false, "sa" to true)) {
            ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
                showPassword(scenario, locale, create = true, dark = dark, fontScale = 1.35f)
                val labels = instrumentation.targetContext.localized(locale)
                val rule = String.format(Locale.forLanguageTag(locale),
                    labels.getString(SyncR.string.ar_dropbox_password_minimum), 8)
                compose.onNodeWithTag("ar-dropbox-rule-MINIMUM_LENGTH").performScrollTo().assertTextContains(rule)
                assertRule(PasswordRule.MINIMUM_LENGTH, false, labels)
                screenshot("password-rules-$locale")
            }
        }
    }

    @Test fun scheduleMenuShowsSelectionAndSavesTheNewNetwork() {
        val saved = AtomicReference<BackupSchedule>()
        val labels = instrumentation.targetContext.localized("en")
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        DropboxScheduleDialog(BackupSchedule(), {}, saved::set, label = { labels.getString(it) })
                    }
                }
            }
            val connected = labels.getString(SyncR.string.ar_dropbox_connected)
            val wifi = labels.getString(SyncR.string.ar_dropbox_wifi)
            val network = compose.onNodeWithTag("ar-dropbox-network")
            network.performScrollTo().performClick()
            val selected = compose.onNodeWithTag("ar-dropbox-network-option-${BackupNetwork.CONNECTED.ordinal}")
            val target = compose.onNodeWithTag("ar-dropbox-network-option-${BackupNetwork.WIFI.ordinal}")
            selected.assertIsDisplayed().assertTextContains(connected).assertIsSelected()
            target.assertIsDisplayed().assertTextContains(wifi).assertIsNotSelected()
            screenshot("schedule-network-en-dark")
            target.performClick()
            network.assertTextContains(wifi)
            network.performClick()
            target.assertIsSelected()
            selected.assertIsNotSelected()
            target.performClick()
            save(labels).performClick()
            assertEquals(BackupNetwork.WIFI, saved.get()?.network)
        }
    }

    private fun showPassword(scenario: ActivityScenario<NotesActivity>, tag: String, create: Boolean,
        dark: Boolean = false, fontScale: Float = 1f) {
        scenario.onActivity { activity ->
            val localized = activity.localized(tag)
            activity.setContent {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalConfiguration provides localized.resources.configuration,
                    LocalDensity provides Density(density, fontScale)) {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        val title = if (create) SyncR.string.ar_dropbox_set_password else SyncR.string.ar_dropbox_unlock_password
                        DropboxPasswordDialog(localized.getString(title), create, false, {},
                            { old, password, confirmation -> listOf(old, password, confirmation).forEach { it.fill('\u0000') } },
                            policy, label = { localized.getString(it) })
                    }
                }
            }
        }
        awaitNode(hasTestTag(passwordTag))
    }

    @Test fun scheduleDropdownDismissesOutsideAndRemeasuresAfterRecreation() {
        val selected = BackupSchedule(frequency = BackupFrequency.WEEKLY, network = BackupNetwork.WIFI)
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            fun show() = scenario.onActivity { activity ->
                activity.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density, 1.35f)) {
                        MaterialTheme { DropboxScheduleDialog(selected, {}, {}) }
                    }
                }
            }
            fun openNetwork(): Int {
                val network = compose.onNodeWithTag("ar-dropbox-network")
                network.performScrollTo().performClick()
                assertDropdownMatchesControl("ar-dropbox-network")
                compose.onNodeWithTag("ar-dropbox-network-option-${BackupNetwork.WIFI.ordinal}")
                    .performScrollTo().assertIsSelected()
                return network.fetchSemanticsNode().size.width
            }
            show()
            val originalWidth = openNetwork()
            val screen = instrumentation.targetContext.resources.displayMetrics
            val x = screen.widthPixels / 2f
            val y = screen.heightPixels / 4f
            val down = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).also { event ->
                    event.source = InputDevice.SOURCE_TOUCHSCREEN
                    try { assertTrue(instrumentation.uiAutomation.injectInputEvent(event, true)) }
                    finally { event.recycle() }
                }
            }
            compose.waitUntil(20_000) {
                compose.onAllNodesWithTag("ar-dropbox-network-menu").fetchSemanticsNodes().isEmpty()
            }
            openNetwork()
            scenario.recreate()
            show()
            compose.onNodeWithTag("ar-dropbox-network-menu").assertDoesNotExist()
            assertEquals(originalWidth, openNetwork())
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            compose.waitUntil(20_000) {
                var landscape = false
                scenario.onActivity { landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
                landscape
            }
            show()
            openNetwork()
        }
    }

    private fun Context.localized(tag: String): Context =
        createConfigurationContext(Configuration(resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) })

    private fun save(labels: Context) = compose.onNodeWithText(labels.getString(SyncR.string.ar_dropbox_save))

    private fun assertDropdownMatchesControl(tag: String) {
        val controlWidth = compose.onNodeWithTag(tag).fetchSemanticsNode().size.width
        assertEquals("Dropdown background width for $tag", controlWidth,
            compose.onNodeWithTag("$tag-menu").fetchSemanticsNode().size.width)
        assertEquals("Dropdown option width for $tag", controlWidth,
            compose.onNodeWithTag("$tag-option-0").fetchSemanticsNode().size.width)
    }

    private fun edit(tag: String, input: String) {
        compose.onNodeWithTag(tag).performScrollTo().performTextReplacement(input)
    }

    private fun assertRule(rule: PasswordRule, satisfied: Boolean, labels: Context) {
        val status = labels.getString(if (satisfied) SyncR.string.ar_dropbox_password_rule_met
            else SyncR.string.ar_dropbox_password_rule_unmet)
        compose.onNodeWithTag("ar-dropbox-rule-${rule.name}")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status))
    }

    private fun awaitNode(matcher: SemanticsMatcher, timeoutMillis: Long = 20_000) {
        compose.waitUntil(timeoutMillis = timeoutMillis) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun awaitNoDialog() {
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        }
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        val directory = requireNotNull(instrumentation.targetContext.getExternalFilesDir("screenshots"))
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try { File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }
}
