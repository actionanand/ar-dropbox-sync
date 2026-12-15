package com.actionanand.ar.dropboxsync

import androidx.test.core.app.ApplicationProvider
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope
import java.util.Random
import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparedSnapshotTest {
    @Test fun androidProviderAuthenticatesCompressedManualBackups() {
        val original = ByteArray(1024 * 1024 + 17).also(Random(17)::nextBytes)
        val password = "Sól-सुरक्षित-🔒-backup".toCharArray()
        val protection = AndroidProtection(4L * 1024 * 1024)
        val encrypted = PasswordEnvelope.encrypt(original, password, 4L * 1024 * 1024, true)
        assertTrue(StreamingEnvelope.recognizesCompressed(encrypted))
        assertArrayEquals(original, protection.decode(encrypted, password))
        encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
        val failure = org.junit.Assert.assertThrows(SyncException::class.java) { protection.decode(encrypted, password) }
        assertEquals(SyncError.INCORRECT_PASSWORD_OR_TAMPERED, failure.error)
    }

    @Test fun androidFileProtectionVerifiesMultipleRecords() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val source = File.createTempFile("ards-source-", ".test", context.cacheDir)
        val encrypted = File.createTempFile("ards-stored-", ".test", context.cacheDir)
        val restored = File.createTempFile("ards-clear-", ".test", context.cacheDir)
        val password = "Sól-सुरक्षित-🔒-backup".toCharArray()
        try {
            val expected = ByteArray(1024 * 1024 + 7) { it.toByte() }
            source.writeBytes(expected)
            val protection = AndroidProtection(DropboxSyncConfig.MAX_BYTES)
            protection.encryptFile(source, encrypted, password, Long.MAX_VALUE) {}
            assertTrue(protection.isStreaming(encrypted))
            protection.decryptFile(encrypted, restored, password, Long.MAX_VALUE) {}
            assertArrayEquals(expected, restored.readBytes())
        } finally {
            password.fill('\u0000')
            listOf(source, encrypted, restored).forEach(File::delete)
        }
    }

    @Test fun verifiedUploadKeepsItsRevisionWhenSourceChanges() = runBlocking {
        val namespace = "prepared-test-${UUID.randomUUID()}"
        fun open() = PreparedSnapshotStore(ApplicationProvider.getApplicationContext(), namespace)
        val first = open()
        first.markSourceRevision("r1")
        first.stage("r1", "test", byteArrayOf(1, 2, 3).inputStream())
        first.uploadObserver().onUploadStarted("r1")
        val reopened = open()
        assertEquals("r1", reopened.uploadStatus().uploadingRevision)
        assertNull(reopened.uploadStatus().lastUploadedRevision)
        reopened.markSourceRevision("r2")
        assertTrue(reopened.status().isStale)
        reopened.uploadObserver().onUploadVerified("r1", 123L)
        val status = open().uploadStatus()
        assertNull(status.uploadingRevision)
        assertEquals("r1", status.lastUploadedRevision)
        assertEquals(123L, status.lastSuccessfulUploadAt)
        assertEquals("r2", status.source.latestSourceRevision)
        assertTrue(status.pendingChanges)
    }
}
