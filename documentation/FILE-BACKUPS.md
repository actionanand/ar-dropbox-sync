# File backups and native integration

`BackupDataAdapter<T>` remains the existing ByteArray entry point. Its encoder owns its allocations. The engine rejects stored backups above 64 MiB on that path before downloading them. A configured smaller number fails with `TOO_LARGE`. The compatibility ceiling fails with `CAPACITY_OR_ADAPTER` when the application limit permits the file.

Opt in with `FileBackupDataAdapter<T>`. Implement the existing logical snapshot, validation, fingerprint, preview and restore methods and supply suspending `encodeTo(data, destination)` and `decodeFrom(source)`. The private files are borrowed for the call. A decoded value must not refer to the borrowed file. For large datasets, have it refer to a durable application snapshot or compact metadata supported by the host transaction. Use `RestorePreview(canMerge = false)` for replace-only operations. The host must bound decompression, record decoding and its own allocations, and call the restore guard before committing any transaction.

File transfer uses the configured size limit and the available device and provider resources. Dropbox documents a 150 MB request ceiling, a 350 GB upload-session ceiling and a seven-day session lifetime. Files up to 128 MiB use an ordinary upload. Larger files use a sequential Dropbox upload session with an 8 MiB buffer and a revision-conditional fixed-name commit. The Keystore-protected session record stores the last confirmed offset. The journal and a private retained payload bind recovery to the original account, scope, local fingerprint, Dropbox path, expected revision, size and hash. A lost chunk response can recover at the server's confirmed offset. A missing session restarts from the same stored bytes after the listing and source guards pass. An uncertain final commit is reconciled against the listing and verified by revision, size, hash and logical fingerprint. [Dropbox upload-session endpoint](https://opensource.dropbox.com/SwiftyDropbox/api-docs/latest/Classes/FilesRoutes.html)

ARDS v1 readers retain the 64 MiB protected-file boundary. Large file-adapter backups use [ARDS v2 streaming encryption](BACKUP-PROTOCOL.md). Provision disk space for the export, encrypted payload, durable upload copy and verification scratch files. Large plaintext uploads also retain a private copy until the remote result is verified or the upload is explicitly abandoned.

With compression enabled, the library streams original adapter bytes into an ARGZ scratch file and, for encrypted writes, streams the frame into ARDS v3. Restore authenticates the entire encrypted stream before inflating to a separate private file. Original, compressed, encrypted and verification files can coexist, and a resumable upload may also have a durable copy of the stored bytes. Plan disk space as well as stored and decoded limits. Compression and file hashing use 64 KiB chunks. Encryption uses 1 MiB records. Compression adds CPU usage and can slightly increase the size of incompressible input.

Use `DropboxSyncConfig.requireEncryptedRestore` to require authenticated ARDS input for file-backed and byte-array restores. The file engine verifies the stored format and authenticates the complete archive before decoding with the host adapter. Large ARDS v2 and v3 restores retain bounded-memory processing. The default continues to accept raw and unencrypted ARGZ files. [Restore policy options](CONFIGURATION.md#encrypted-only-restores)

Transfer scratch files are removed when an operation unwinds. Android may retain app-private cache files after abrupt process termination until cache eviction. Staging removes orphan snapshots on a subsequent stage operation while preserving the manifest's active snapshot.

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

Call `markSourceRevision` whenever the application changes. Implement native adapter snapshot and export using `status()` and `copyCurrentTo(destination)`. Compare the returned stage ID with the snapshot being exported to detect a concurrent replacement. A stale source returns `LOCAL_CHANGED`. Staging publishes a fsynced payload with a source revision, timestamp, format, length and Dropbox hash through an atomic manifest. It can be reopened by WorkManager without a WebView. The host still supplies format validation and restore transactions.

Delegate the observer from the adapter used to initialize `DropboxSync` in `Application.onCreate`. Its `fingerprint` must return the stable source revision for both locally exported and decoded snapshots.

```kotlin
class HeadlessAdapter(
    private val codec: FileBackupDataAdapter<NativeSnapshot>,
    prepared: PreparedSnapshotStore,
) : FileBackupDataAdapter<NativeSnapshot> by codec,
    BackupUploadObserver by prepared.uploadObserver()
```

`uploadStatus()` reports the source and staged revisions, active upload revision, last verified uploaded revision and timestamp. If the source changes during the transfer, the earlier uploaded revision can still be recorded and `pendingChanges` remains true. Export and manifest operations are serialized, and the engine sends a private copy of the selected stage.

History discovery consumes the complete provider listing before sync or retention decisions. Cursor and identity checks use memory proportional to history size. Very large histories can still be limited by device memory and journal storage.

For device checks, use synthetic data and an isolated Dropbox App Folder subdirectory. Compare a downloaded file above 150 MB with the source hash. Interrupt a chunk, cancel before final commit, and simulate loss of the final response. Compare the previous verified recovery point before retrying. Exercise custom preferences and single-file transitions with two devices. Mark a staged snapshot stale, terminate the UI process, and confirm the background worker reports pending source changes. Test password rotation and old ARDS v1 archives separately within the compatibility boundary.
