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
| `retentionCount` | Null (omitted), zero or any negative value means unlimited: no automatic deletion. One uses a fixed filename and revision-conditional replacement; positive values greater than one retain that many eligible, verified app-owned backups. Unowned or protected files may remain beyond the requested count. |
| `retentionEnabled` | True. Set false to disable retention and fixed-name replacement regardless of count. |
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

The optional Compose UI follows a supported primary host locale. `defaultLanguage` (default `DropboxLanguage.ENGLISH`) controls unsupported-language fallback, and `allowFallbackLanguageSelection` (default true) enables a persisted user choice in the panel only for unsupported host languages. When false, the configured fallback is fixed. Supported host languages always take priority. English, Tamil and Sanskrit are bundled. See [Localization](LOCALIZATION.md) for host configuration and new-language contributions.
