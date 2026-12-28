package com.actionanand.ar.dropboxsync

import kotlin.test.*
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime

class ConfigPolicyTest {
    @Test fun keylessDefaultsHaveNoApplicationSizeLimit() {
        val config = DropboxSyncConfig("Example")
        assertNull(config.callbackScheme)
        assertNull(config.managedDirectory)
        assertEquals("", config.dropboxDirectory)
        assertEquals("Apps / Example", config.backupLocation)
        assertNull(config.effectiveRetentionCount)
        assertFalse(config.singleBackupMode)
        assertEquals(3, config.copy(retentionCount = 3).effectiveRetentionCount)
        assertEquals(Long.MAX_VALUE, config.effectiveMaxBackupBytes)
        assertFalse(config.passwordProtectionEnabled)
        assertNull(config.minimumPasswordLength)
        assertEquals(BackupFrequency.MANUAL, config.initialSchedule.frequency)
    }

    @Test fun restorePolicyIsIndependentAndRetainedByThePublishedCopyShape() {
        val existing = DropboxSyncConfig("Example")
        val strict = DropboxSyncConfig("Example", requireEncryptedRestore = true)
        assertFalse(existing.requireEncryptedRestore)
        assertFalse(strict.passwordProtectionEnabled)
        assertTrue(strict.compressionEnabled)
        assertNotEquals(existing, strict)
        assertTrue(strict.copy(retentionCount = 3).requireEncryptedRestore)
        assertEquals(existing, strict.withEncryptedRestoreRequired(false))
        val construct = ::DropboxSyncConfig
        assertEquals(existing, construct("Example", "", null, true, null, "Backup", "backup", null, true,
            null, false, BackupSchedule(), "default", null, "Example", DropboxLanguage.ENGLISH,
            RetentionScope.OWNED_ONLY, true, null))
    }

    @Test fun directKeyControlsRedirectAndExplicitOptions() {
        val config = DropboxSyncConfig("Example", "abcdefghijklmno", enabled = false,
            retentionEnabled = false, maxBackupBytes = 1024L, storageNamespace = "another")
        assertEquals("db-abcdefghijklmno", config.callbackScheme)
        assertEquals(1024L, config.effectiveMaxBackupBytes)
        assertNull(config.effectiveRetentionCount)
        assertFalse(config.enabled)
    }

    @Test fun folderNameIsDisplayOnlyAndRootIsOptional() {
        val config = DropboxSyncConfig("Display", appFolderName = "Notes", managedDirectory = "backups")
        assertEquals("/backups", config.dropboxDirectory)
        assertEquals("Apps / Notes / backups", config.backupLocation)
        for (root in listOf(null, "", "/")) {
            assertEquals("", config.copy(managedDirectory = root).dropboxDirectory)
            assertEquals("/Backup.backup", config.copy(managedDirectory = root).fixedBackupPath)
        }
        assertFailsWith<IllegalArgumentException> { config.copy(appFolderName = "Apps/Notes") }
    }

    @Test fun languagePolicyUsesPrimaryHostLanguageOrConfiguredFallback() {
        val config = DropboxSyncConfig("Example")
        assertEquals(DropboxLanguage.ENGLISH, config.resolveLanguage("hi-IN"))
        assertEquals(DropboxLanguage.ENGLISH, config.resolveLanguage(null))
        assertEquals(DropboxLanguage.TAMIL, config.resolveLanguage("ta-IN"))
        assertEquals(DropboxLanguage.SANSKRIT, config.resolveLanguage("sa"))
        assertEquals(DropboxLanguage.ENGLISH, config.resolveLanguage("en-GB"))
        val custom = config.copy(defaultLanguage = DropboxLanguage.SANSKRIT)
        assertEquals(DropboxLanguage.SANSKRIT, custom.resolveLanguage("ml"))
        assertEquals(DropboxLanguage.SANSKRIT, custom.resolveLanguage("hi"))
        assertEquals(DropboxLanguage.TAMIL, custom.resolveLanguage("ta"))
        assertEquals(DropboxLanguage.ENGLISH, custom.resolveLanguage("en"))
        assertEquals(DropboxLanguage.SANSKRIT, custom.resolveLanguage(null))
    }

    @Test fun managedRetentionRequiresDedicatedDirectoryAndExactChildPath() {
        assertFailsWith<IllegalArgumentException> {
            DropboxSyncConfig("Example", retentionScope = RetentionScope.MANAGED_DIRECTORY)
        }
        val config = DropboxSyncConfig("Example", managedDirectory = "/ar-backups", retentionScope = RetentionScope.MANAGED_DIRECTORY)
        assertTrue(config.isManagedBackupPath("/ar-backups/Backup-old.backup"))
        assertTrue(config.isManagedBackupPath("/AR-BACKUPS/backup.backup"))
        assertFalse(config.isManagedBackupPath("/Backup-old.backup"))
        assertFalse(config.isManagedBackupPath("/ar-backups/sub/Backup-old.backup"))
        assertFalse(config.isManagedBackupPath("/ar-backups/manual.txt"))
        assertEquals(RetentionScope.OWNED_ONLY, DropboxSyncConfig("Example").retentionScope)
    }

    @Test fun rejectsUnsafeConfigurations() {
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", "db-invalid") }
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", managedDirectory = "/one/../other") }
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", backupFileExtension = "txt/bad") }
        assertEquals(Long.MAX_VALUE, DropboxSyncConfig("Example", maxBackupBytes = Long.MAX_VALUE).effectiveMaxBackupBytes)
        assertNull(DropboxSyncConfig("Example", retentionCount = 0).effectiveRetentionCount)
        assertNull(DropboxSyncConfig("Example", retentionCount = -999).effectiveRetentionCount)
        assertTrue(DropboxSyncConfig("Example", retentionCount = 1).singleBackupMode)
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", minimumPasswordLength = 0) }
        assertEquals(4, DropboxSyncConfig("Example", minimumPasswordLength = 4).minimumPasswordLength)
    }

    @Test fun nonPositiveLimitsAreUnlimitedAndSmallPositiveLimitsApplyExactly() {
        for (limit in listOf(null, 0L, -4L, Long.MIN_VALUE)) {
            assertEquals(Long.MAX_VALUE, DropboxSyncConfig("Example", maxBackupBytes = limit).effectiveMaxBackupBytes)
        }
        assertEquals(1L, DropboxSyncConfig("Example", maxBackupBytes = 1).effectiveMaxBackupBytes)
    }

    @Test fun weeklyWindowKeepsLocalTimeAcrossDst() {
        val now = ZonedDateTime.parse("2026-03-08T01:45:00-05:00[America/New_York]")
        val schedule = BackupSchedule(BackupFrequency.WEEKLY, LocalTime.of(3, 15), DayOfWeek.SUNDAY)
        assertEquals(ZonedDateTime.parse("2026-03-08T03:15:00-04:00[America/New_York]"),
            SyncPolicy.nextWindow(schedule, now))
    }

    @Test fun manualAndOffHaveNoAutomaticWindow() {
        val now = ZonedDateTime.parse("2026-12-06T15:00:00+05:30[Asia/Kolkata]")
        assertNull(SyncPolicy.nextWindow(BackupSchedule(), now))
        assertNull(SyncPolicy.nextWindow(BackupSchedule(BackupFrequency.OFF), now))
    }

    @Test fun policyRequiresReviewForChangedOwnedState() {
        assertEquals(SyncDecision.UPLOAD, SyncPolicy.decide("local", "remote", "remote", false, false, false))
        assertEquals(SyncDecision.CONFLICT, SyncPolicy.decide("local", "remote", "remote", false, false, true))
    }
}
