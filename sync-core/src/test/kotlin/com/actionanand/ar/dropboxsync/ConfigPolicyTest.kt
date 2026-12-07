package com.actionanand.ar.dropboxsync

import kotlin.test.*
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime

class ConfigPolicyTest {
    @Test fun keylessDefaultsAreBounded() {
        val config = DropboxSyncConfig("Example")
        assertNull(config.callbackScheme)
        assertNull(config.managedDirectory)
        assertEquals("", config.dropboxDirectory)
        assertEquals("Apps / Example", config.backupLocation)
        assertNull(config.effectiveRetentionCount)
        assertFalse(config.singleBackupMode)
        assertEquals(3, config.copy(retentionCount = 3).effectiveRetentionCount)
        assertEquals(20L * 1024 * 1024, config.effectiveMaxBackupBytes)
        assertFalse(config.passwordProtectionEnabled)
        assertNull(config.minimumPasswordLength)
        assertEquals(BackupFrequency.MANUAL, config.initialSchedule.frequency)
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
        assertEquals(DropboxLanguage.TAMIL, config.resolveLanguage("ta-IN", DropboxLanguage.ENGLISH))
        assertEquals(DropboxLanguage.SANSKRIT, config.resolveLanguage("sa", DropboxLanguage.TAMIL))
        assertEquals(DropboxLanguage.ENGLISH, config.resolveLanguage("en-GB", DropboxLanguage.TAMIL))
        assertEquals(DropboxLanguage.TAMIL, config.resolveLanguage("hi", DropboxLanguage.TAMIL))
        val custom = config.copy(defaultLanguage = DropboxLanguage.SANSKRIT, allowFallbackLanguageSelection = false)
        assertEquals(DropboxLanguage.SANSKRIT, custom.resolveLanguage("ml", DropboxLanguage.TAMIL))
        assertEquals(DropboxLanguage.TAMIL, custom.resolveLanguage("ta", DropboxLanguage.ENGLISH))
    }

    @Test fun rejectsUnsafeConfigurations() {
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", "db-invalid") }
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", managedDirectory = "/one/../other") }
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", backupFileExtension = "txt/bad") }
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", maxBackupBytes = Long.MAX_VALUE) }
        assertNull(DropboxSyncConfig("Example", retentionCount = 0).effectiveRetentionCount)
        assertNull(DropboxSyncConfig("Example", retentionCount = -999).effectiveRetentionCount)
        assertTrue(DropboxSyncConfig("Example", retentionCount = 1).singleBackupMode)
        assertFailsWith<IllegalArgumentException> { DropboxSyncConfig("Example", minimumPasswordLength = 0) }
        assertEquals(4, DropboxSyncConfig("Example", minimumPasswordLength = 4).minimumPasswordLength)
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
