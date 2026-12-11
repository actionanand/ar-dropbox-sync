# File backups and native integration

`BackupDataAdapter<T>` remains the existing ByteArray entry point. Its encoder owns its allocations. The engine rejects stored backups above 64 MiB on that path before downloading them. A configured smaller number fails with `TOO_LARGE`. The compatibility ceiling fails with `CAPACITY_OR_ADAPTER` when the application limit permits the file.

Opt in with `FileBackupDataAdapter<T>`. Implement the existing logical snapshot, validation, fingerprint, preview and restore methods and supply suspending `encodeTo(data, destination)` and `decodeFrom(source)`. The private files are borrowed for the call. A decoded value must not refer to the borrowed file. For large datasets, have it refer to a durable application snapshot or compact metadata supported by the host transaction. Use `RestorePreview(canMerge = false)` for replace-only operations. The host must bound decompression, record decoding and its own allocations, and call the restore guard before committing any transaction.

Unencrypted file transfer has no application size ceiling unless explicitly configured. Dropbox documents a 150 MB request ceiling, a 350 GB upload-session ceiling and a seven-day session lifetime. Files up to 128 MiB use an ordinary upload. Larger files use a sequential Dropbox upload session with an 8 MiB buffer and a revision-conditional commit when replacing the fixed-name snapshot. A lost chunk response can retry the same offset and recognize that the server already accepted the chunk. Session IDs and offsets are currently in memory. A partially sent session cannot resume across a process restart. An uncertain final commit still uses the existing journal and remote size/hash verification. [Dropbox upload-session endpoint](https://opensource.dropbox.com/SwiftyDropbox/api-docs/latest/Classes/FilesRoutes.html)

ARDS v1 encrypted file backups still use bounded authenticated decryption before giving bytes to the adapter. The 64 MiB compatibility boundary applies to the complete protected file. Large encrypted requests fail without sending plaintext. There is currently no alternate streaming encryption format.

## Headless Android setup

```kotlin
val sync = DropboxSync.initializeWithPreferences(
    applicationContext,
    DropboxSyncConfig("Example", maxBackupBytes = null, retentionCount = 3),
    adapter,
    BackupPreferencePolicy(
        allowSizeChanges = true,
        allowRetentionChanges = true,
        hardMaxBackupBytes = 512L * 1024 * 1024,
    ),
)
```

Initialize in `Application.onCreate` using an adapter that can run without the UI. Connect from an Activity and forward its OAuth completion through the same Android facade methods as a Compose application. Map `SyncResult`, `state`, `transferProgress`, and `backupPreferences()` into bridge DTOs. Keep passwords and OAuth state within Android. `setBackupRetention` takes explicit cleanup confirmation for tighter policies. `cancelActiveTransfer` invalidates transfer work and retains the configured schedule. Progress counts local bytes transferred and final success still comes from a verified outcome.

## Prepared snapshots

```kotlin
val prepared = PreparedSnapshotStore(applicationContext, config.storageNamespace)
prepared.markSourceRevision("revision-42")
payload.inputStream().use { prepared.stage("revision-42", "example-v1", it) }
val staged = prepared.status()
```

Call `markSourceRevision` whenever the application changes. Implement native adapter snapshot and export using `status()` and `copyCurrentTo(destination)`. Compare the returned stage ID with the snapshot being exported to detect a concurrent replacement. A stale source returns `LOCAL_CHANGED`. Staging publishes a fsynced payload with a source revision, timestamp, format, length and Dropbox hash through an atomic manifest. It can be reopened by WorkManager without a WebView. The host still supplies format validation and restore transactions. The staging store does not write a last-uploaded source revision. Hosts that need this distinction must record their source revision when a verified upload is reported.

For device checks, use synthetic data and an isolated Dropbox App Folder subdirectory. Compare a downloaded file above 150 MB with the source hash. Interrupt a chunk, cancel before final commit, and simulate loss of the final response. Compare the previous verified recovery point before retrying. Exercise custom preferences and single-file transitions with two devices. Mark a staged snapshot stale, terminate the UI process, and confirm the background worker reports pending source changes. Test password rotation and old ARDS v1 archives separately within the compatibility boundary.
