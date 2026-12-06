# Configuration

| Setting | Default and behavior |
| --- | --- |
| `appName` | Required display name. It has no effect on remote paths or storage. |
| `applicationId` | Optional validation against Android's installed package name. |
| `appKey` | Empty permits a keyless build. Live connection validates a 15-character lowercase alphanumeric key. |
| `callbackScheme` | Read-only `db-<appKey>` per the Dropbox Android SDK. Consumer registers the corresponding manifest filter. |
| `enabled` | True. Hosts can disable cloud operations at initialization or with `setEnabled(false)`. |
| `managedDirectory` | `/ar-backups` inside the Dropbox App Folder. Slash-separated validated components. |
| `backupFilePrefix` | `Backup`, followed by a timestamp and unique identifier for newly created backups. |
| `backupFileExtension` | `backup`, with no leading dot. |
| `retentionCount` | Omitted means three eligible owned backups. Valid range 1 to 1,000. |
| `retentionEnabled` | True. Set false to disable cleanup. |
| `maxBackupBytes` | Omitted means 20 MiB. Configurable from 1 KiB to 64 MiB including encryption overhead. |
| `passwordProtectionEnabled` | False. Set true for password setup and rotation. Previously configured password protection and explicit encrypted restore remain supported. |
| `initialSchedule` | Manual, 03:00 local time, Sunday, any connected network. Saved user choices take precedence on subsequent starts. |
| `storageNamespace` | `default`. Use a stable unique namespace per instance. |
| `legacy` | Optional `LegacyStorageMapping` passed to initialization for in-place migration. |
| `demonstrationRemote` | Optional injected transport, isolated from live credentials and scope. Intended for testing and demonstration. |
| Adapter and UI | Required host data adapter, optional Compose with host theme, string resolver and callbacks. |

App Key, installed package, namespace, managed directory and filename policy determine the storage scope. Keep them stable through ordinary upgrades. Changing any of these values creates an independent scope. Keep App Keys separate per registered application. Dropbox App Folder names and access are controlled by the Dropbox registration.

The limit covers each encoded or downloaded backup. The adapter also needs its own bounds for snapshots and serialization. Allow for more than one in-memory copy when encoding, verifying or encrypting large backups.
