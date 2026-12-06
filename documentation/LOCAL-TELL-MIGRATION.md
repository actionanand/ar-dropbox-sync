# LocalTell migration

Use an in-place Android update with the same application ID, signing lineage, application sandbox and Dropbox registration. An unrelated installation cannot access the old app's Keystore, preferences or Dropbox App Folder.

Configure the old directory `/localtell-managed-backups`, prefix `LocalTell`, extension `bklt`, and original App Key. Implement the host adapter for the existing portable schema, including legacy validation, logical fingerprints and transactional restore. Map the existing feature flag to the library's `enabled` setting.

```kotlin
val legacy = LegacyStorageMapping(
    credentials = LegacyCredentialMapping(
        preferenceName = "localtell_dropbox_credentials",
        valueKey = "credential",
        keystoreAlias = "localtell_dropbox_credentials_v1",
    ),
    settingsPreferences = "localtell_dropbox_backup",
    ownershipPreferences = "localtell_dropbox_ownership",
    preferredTime = LocalTime.of(2, 0),
    obsoleteWorkNames = setOf(
        "dropbox-manual-sync",
        "dropbox-calendar-alarm",
        "dropbox-scheduled-sync",
        "dropbox-schedule-recovery",
        "dropbox-automatic-backup",
        "dropbox-scheduled-backup",
    ),
)
```

Pass `legacy` to `DropboxSync.initialize`. The migration verifies the legacy credential against Dropbox and uses the matching account hash for ownership, baseline fingerprint, last success time, frequency, weekday and calendar anchors. A fresh verified comparison rebuilds the remote baseline token. Old preferences remain available for rollback. Explicit disconnect writes a persistent marker to prevent reimporting retired credentials.

The former `localtell_dropbox_session` stores account, credential tag and generation. The library creates a fresh generation after verifying the provider account. Retire the old scheduler in the host before enabling the library. Keep a short-lived legacy WorkerFactory mapping or a no-op compatibility worker during rollout if old workers can still be instantiated by their persisted class names.

Legacy pending receipts use a different remote-state token. Resolve them in the old app, or omit the ownership mapping and preserve those snapshots as unowned. Invalid legacy ownership data blocks the mapped migration. Verify an actual upgraded installation, including old key access, account connection, recent snapshots, trusted ownership and disabled cloud settings, before rolling it out.
