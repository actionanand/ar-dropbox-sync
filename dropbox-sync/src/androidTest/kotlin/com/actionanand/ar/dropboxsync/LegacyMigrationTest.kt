package com.actionanand.ar.dropboxsync

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalTime
import java.util.UUID

class LegacyMigrationTest {
    @Test fun importsVerifiedOwnershipAndScheduleIdempotently() {
        val fixture = Fixture()
        val result = fixture.migrate()
        val journal = fixture.store.journal(fixture.account)
        assertEquals(BackupFrequency.WEEKLY, result.schedule.frequency)
        assertEquals(LocalTime.of(2, 0), result.schedule.time)
        assertEquals("previous baseline", journal.read().baseline)
        assertEquals("/legacy/backup-example.backup", journal.read().owned.single().path)
        journal.write(journal.read().copy(baseline = "new baseline"))
        fixture.migrate()
        assertEquals("new baseline", journal.read().baseline)
    }

    @Test fun blocksLegacyPendingReceiptWithoutRecordingOwnership() {
        val fixture = Fixture()
        fixture.ownership.edit().putString(fixture.account + ".pending", "synthetic receipt").commit()
        val error = assertThrows(SyncException::class.java) { fixture.migrate() }
        assertEquals(SyncError.PENDING_UPLOAD, error.error)
        assertTrue(fixture.store.journal(fixture.account).read().owned.isEmpty())
    }

    private class Fixture {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val suffix = UUID.randomUUID().toString()
        val account = sha256("synthetic account")
        val store = DeviceStore(context, sha256(suffix))
        private val stateName = "synthetic-settings-" + suffix
        private val ownershipName = "synthetic-ownership-" + suffix
        val ownership = context.getSharedPreferences(ownershipName, 0)
        private val mapping = LegacyStorageMapping(
            LegacyCredentialMapping("synthetic-credentials", "value", "synthetic-keystore"),
            settingsPreferences = stateName, ownershipPreferences = ownershipName,
            preferredTime = LocalTime.of(2, 0),
        )

        init {
            val payload = JSONArray().put(JSONObject()
                .put("id", "id:synthetic").put("revision", "0123456789")
                .put("path", "/legacy/backup-example.backup").put("size", 16)
                .put("hash", "a".repeat(64)).put("modified", 100L)).toString()
            check(ownership.edit().putString(account, JSONObject().put("version", 1)
                .put("payload", payload).put("sha256", sha256(payload)).toString()).commit())
            check(context.getSharedPreferences(stateName, 0).edit().putString("frequency", "weekly")
                .putString("account.$account.baseline_fingerprint", "previous baseline").commit())
        }

        fun migrate() = migrateLegacyState(context, store, DropboxSyncConfig("Synthetic", managedDirectory = "/legacy"),
            Binding(null, account, "Synthetic", suffix), mapping, SavedSettings(true, BackupSchedule()))
    }
}
