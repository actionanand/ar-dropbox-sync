# Configuration

| Setting | Default and behavior |
| --- | --- |
| `appName` | Required display name. It has no effect on remote paths or storage. |
| `applicationId` | Optional validation against Android's installed package name. |
| `appKey` | Empty permits a keyless build. Live connection validates a 15-character lowercase alphanumeric key. |
| `callbackScheme` | Read-only `db-<appKey>` per the Dropbox Android SDK. Consumer registers the corresponding manifest filter. |
| `enabled` | True. Hosts can disable cloud operations at initialization or with `setEnabled(false)`. |
| `appFolderName` | Defaults to `appName`; display name of the Dropbox-authorized App Folder. The App Key determines actual access. |
| `managedDirectory` | Null by default: the authorized App Folder root. Supply a relative subfolder with or without a leading slash. Empty string and `/` also mean root. |
| `backupLocation` | Read-only display path for the app folder and optional subfolder. |
| `backupFilePrefix` | `Backup`, followed by a timestamp and unique identifier for newly created backups. |
| `backupFileExtension` | `backup`, with no leading dot. |
| `retentionCount` | Null (omitted), zero or any negative value means unlimited: no automatic deletion. One uses a fixed filename and revision-conditional replacement; positive values greater than one retain that many eligible backups according to `retentionScope`. Protected, invalid or unrecognized files may remain beyond the requested count. |
| `retentionEnabled` | True. Set false to disable retention and fixed-name replacement regardless of count. |
| `retentionScope` | `OWNED_ONLY` (default): only exact device-owned receipts. `MANAGED_DIRECTORY`: opt in to retaining the newest matching, valid backups across installations/devices in a dedicated non-root app-controlled directory. |
| `maxBackupBytes` | Omitted means 20 MiB. Configurable from 1 KiB to 64 MiB including encryption overhead. |
| `passwordProtectionEnabled` | False. Set true for password setup and rotation. Previously configured password protection and explicit encrypted restore remain supported. |
| `minimumPasswordLength` | Null by default: no app-level minimum beyond nonempty. Set a positive value (e.g. 12) to enforce the host minimum for new passwords. Old passwords remain usable for restore. |
| `initialSchedule` | Manual, 03:00 local time, Sunday, any connected network. Saved user choices take precedence on subsequent starts. |
| `storageNamespace` | `default`. Use a stable unique namespace per instance. |
| `legacy` | Optional `LegacyStorageMapping` passed to initialization for in-place migration. |
| `demonstrationRemote` | Optional injected transport, isolated from live credentials and scope. Intended for testing and demonstration. |
| Adapter and UI | Required host data adapter, optional Compose with host theme, string resolver and callbacks. |

The installed package, App Key and namespace identify the saved authorization. The managed directory identifies the dataset for passwords, schedules and the sync journal. Filename changes preserve these records. Pass `previousNames = PreviousBackupNaming(oldPrefix, oldExtension)` when renaming a dataset so old files remain visible to comparison and restore. Keep that mapping until the old naming convention is retired. When upgrading from the original filename-scoped storage, the first operation imports the prior scope. Supply the same mapping if the upgrade and rename happen together. Changing the directory selects a separate dataset and keeps authorization. Obsolete workers cannot run under the replacement work identifier.

The limit covers each encoded or downloaded backup. The adapter also needs its own bounds for snapshots and serialization. Allow for more than one in-memory copy when encoding, verifying or encrypting large backups.

Existing consumers that relied on the former three-backup or `/ar-backups` defaults must explicitly configure those values. Manual files outside the managed folder are not scanned or deleted. In root mode, ownership checks still protect unowned files.

## UI language

The optional Compose UI follows a supported primary host locale. `defaultLanguage` (default `DropboxLanguage.ENGLISH`) is the developer-configured fallback for unsupported host languages. Supported host languages always take priority and follow host language changes. There is no separate language selector or stored fallback preference. English, Tamil and Sanskrit are bundled. See [Localization](LOCALIZATION.md) for host configuration and new-language contributions.

### Managed-directory retention

Use `retentionCount = 3` and `retentionScope = RetentionScope.MANAGED_DIRECTORY` only when the subdirectory is reserved exclusively for automatic backups. Matching backup names plus successful host-codec validation identify eligible snapshots, including legacy backups without local receipts. This mode cannot be enabled at the authorized App Folder root. Manual exports must be kept outside the managed directory or use a nonmatching filename; a valid matching manually copied backup inside the reserved folder is eligible. Cleanup runs on a successful sync (including an already-current sync), never on listing, language changes, read-only checks, unresolved conflicts or failed uploads. The newest retained backups are verified before any deletion, and each deletion checks the current listing and exact file revision. Invalid, differently encrypted or unrecognized backups are preserved. An interrupted cleanup can resume on the next safe sync. Omitted/nonpositive counts still disable all cleanup.

A verified ordinary keep-local conflict resolution can prune older backups in managed-directory mode when at least two recovery points are retained; contested histories and rotation remain protected. Corrupt old candidates are preserved without blocking deletion of other valid old candidates, and the UI reports incomplete cleanup distinctly from backup failure. The cached backup listing is refreshed after synchronization.
