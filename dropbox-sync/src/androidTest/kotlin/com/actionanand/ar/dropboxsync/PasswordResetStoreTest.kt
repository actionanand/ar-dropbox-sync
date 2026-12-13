package com.actionanand.ar.dropboxsync

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PasswordResetStoreTest {
    @Test fun resetIntentAndPasswordSurviveReopeningOnlyForTheOriginalAccountAndDataset() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scope = "reset-store-${UUID.randomUUID()}"
        val account = "original"
        val old = BackupFile("original-id", "reviewed", "/managed/Backup.backup", 10, "old", 1)
        val removed = BackupFile("deleted-id", "reviewed-before-retry", "/managed/Backup-old.backup", 10, "old", 0)
        val fresh = BackupFile("fresh-id", "published", "/managed/Backup-new.backup", 20, "new", 2)
        val attempt = PendingBackup(fresh.path, fresh.contentHash, fresh.size, "local", emptyList())
        val state = PasswordResetState(listOf(fresh, old), listOf(old), fresh.path, false, attempt, fresh, old)
            .withVerifiedDeletions(listOf(removed))
        val password = "newPassword1!".toCharArray()
        try {
            DeviceStore(context, scope).apply {
                saveResetPassword(account, password)
                savePasswordReset(account, state)
            }
            val reopened = DeviceStore(context, scope)
            assertEquals(state, reopened.passwordReset(account))
            assertEquals(listOf(removed), reopened.passwordReset(account)?.verifiedDeletions)
            val saved = reopened.resetPassword(account)
            try { assertArrayEquals(password, saved) } finally { saved?.fill('\u0000') }
            assertNull(reopened.passwordReset("different"))
            assertNull(reopened.resetPassword("different"))
            assertNull(DeviceStore(context, "$scope-other").passwordReset(account))
            assertNull(reopened.password(account))
            reopened.clearPasswordReset(account)
            assertNull(DeviceStore(context, scope).passwordReset(account))
            assertNull(DeviceStore(context, scope).resetPassword(account))
        } finally { password.fill('\u0000') }
    }
}
