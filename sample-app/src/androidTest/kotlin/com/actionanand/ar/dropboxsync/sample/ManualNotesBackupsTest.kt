package com.actionanand.ar.dropboxsync.sample

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.actionanand.ar.dropboxsync.ManualBackupPasswordConfig
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager
import com.actionanand.ar.dropboxsync.ManualBackupResult
import com.actionanand.ar.dropboxsync.compose.R as SyncR
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ManualNotesBackupsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = Uri.parse("content://com.actionanand.ar.dropboxsync.sample.test.documents")

    @Test fun pickerAndProviderFailuresRecoverWithoutFalseSuccessOrRestorePreview() {
        val namespace = UUID.randomUUID().toString()
        val notes = NotesAdapter(context, namespace)
        val manager = ManualBackupPasswordManager(context, ManualBackupPasswordConfig(
            namespace, 4096, 2048, passwordProtectionEnabled = false,
        ))
        val registry = TestRegistry()
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val privateFile = base.buildUpon().appendPath("private").build()
        val open = hasText(context.getString(SyncR.string.ar_manual_open))
        val storage = hasText(context.getString(SyncR.string.ar_dropbox_error_storage))
        val save = hasText(context.getString(R.string.sample_manual_save))
        val saved = hasText(context.getString(R.string.sample_manual_saved))
        val writeFailure = hasText(context.getString(R.string.sample_manual_write_failed))
        val review = hasText(context.getString(R.string.sample_manual_review))
        fun await(matcher: SemanticsMatcher) {
            compose.waitUntil(30_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        }
        fun click(matcher: SemanticsMatcher) {
            await(matcher and isEnabled())
            compose.onNode(matcher and isEnabled()).performClick()
        }
        fun select(matcher: SemanticsMatcher, name: String?) {
            click(matcher)
            compose.runOnIdle { registry.complete(name?.let { base.buildUpon().appendPath(it).build() }) }
        }
        fun checkReadFailure() {
            await(storage)
            compose.onNode(isDialog()).assertDoesNotExist()
            compose.onNode(review).assertDoesNotExist()
        }
        ActivityScenario.launch(NotesActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent { MaterialTheme {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    ManualNotesBackups(notes, manager)
                }
            } } }
            registry.unavailable = true
            click(open)
            checkReadFailure()
            registry.unavailable = false
            select(open, "private")
            checkReadFailure()

            context.contentResolver.call(base, "grant", context.packageName, null)
            try {
                assertEquals(PackageManager.PERMISSION_GRANTED, context.checkUriPermission(
                    privateFile, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION,
                ))
            } finally {
                context.contentResolver.call(base, "revoke", context.packageName, null)
            }
            assertEquals(PackageManager.PERMISSION_DENIED, context.checkUriPermission(
                privateFile, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ))
            select(open, "private")
            checkReadFailure()
            select(open, "missing")
            checkReadFailure()
            select(open, null)
            await(open and isEnabled())
            compose.onNode(storage).assertDoesNotExist()
            select(open, "readable")
            await(review)
            click(hasText(context.getString(R.string.sample_manual_cancel)))
            compose.onNode(review).assertDoesNotExist()
            select(open, "private")
            checkReadFailure()
            assertTrue(runBlocking { notes.snapshot() }.isEmpty())

            click(hasText(context.getString(SyncR.string.ar_manual_create)))
            await(save and isEnabled())
            val launches = registry.launches
            compose.onNode(save and isEnabled()).performSemanticsAction(SemanticsActions.OnClick) {
                it()
                it()
            }
            compose.runOnIdle { registry.complete(null) }
            await(save and isEnabled())
            assertEquals(launches + 1, registry.launches)
            compose.onNode(writeFailure).assertDoesNotExist()
            compose.onNode(saved).assertDoesNotExist()
            registry.unavailable = true
            click(save)
            await(writeFailure)
            compose.onNode(saved).assertDoesNotExist()
            registry.unavailable = false
            select(save, "read-only")
            await(writeFailure)
            compose.onNode(saved).assertDoesNotExist()
            await(save and isEnabled())
            select(save, "writable")
            await(saved)
            compose.onNode(writeFailure).assertDoesNotExist()
            compose.onNode(save).assertDoesNotExist()
            val output = requireNotNull(context.contentResolver.openInputStream(base.buildUpon().appendPath("writable").build()))
            val stored = output.use { it.readBytes() }
            assertTrue(BackupCompression.recognizes(stored))
            val decoded = runBlocking { manager.decode(stored) }
            assertTrue(decoded is ManualBackupResult.Success)
            assertEquals("[]", (decoded as ManualBackupResult.Success).value.decodeToString())
        }
    }

    @Test fun documentIoClosesStreamsAndPropagatesCancellation() = runBlocking {
        var readClosed = false
        var readReturned = false
        val read = launch {
            val operation = requireNotNull(currentCoroutineContext()[Job])
            readManualDocument(4096) {
                object : InputStream() {
                    override fun read() = error("Expected buffered reads")
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        bytes[offset] = 42
                        operation.cancel()
                        return 1
                    }
                    override fun close() { readClosed = true }
                }
            }
            readReturned = true
        }
        read.join()
        assertTrue(read.isCancelled)
        assertTrue(readClosed)
        assertFalse(readReturned)

        var writeClosed = false
        var chunks = 0
        var writeReturned = false
        val write = launch {
            val operation = requireNotNull(currentCoroutineContext()[Job])
            writeManualDocument(ByteArray(32 * 1024)) {
                object : OutputStream() {
                    override fun write(byte: Int) = error("Expected buffered writes")
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        chunks++
                        operation.cancel()
                    }
                    override fun close() { writeClosed = true }
                }
            }
            writeReturned = true
        }
        write.join()
        assertTrue(write.isCancelled)
        assertTrue(writeClosed)
        assertEquals(1, chunks)
        assertFalse(writeReturned)
    }

    private class TestRegistry : ActivityResultRegistry() {
        var unavailable = false
        var launches = 0
            private set
        private var request: Int? = null

        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
            input: I, options: ActivityOptionsCompat?) {
            launches++
            if (unavailable) throw ActivityNotFoundException()
            check(request == null)
            request = requestCode
        }

        fun complete(uri: Uri?) {
            val code = checkNotNull(request)
            request = null
            dispatchResult(code, if (uri == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                uri?.let { Intent().setData(it) })
        }
    }
}
