# Configuration

Background transfer presentation, notification preferences and authorization use the optional `BackupOperationOptions` passed to `DropboxSync.configureOperations`. See the [background configuration reference](BACKGROUND-OPERATIONS.md#android-backup-and-restore-operations).

| Setting | Default and behavior |
| --- | --- |
| `appName` | Required display name. It has no effect on remote paths or storage. |
| `applicationId` | Null by default; optional validation against Android's installed package name. |
| `appKey` | Empty string by default; permits a keyless build. Live connection validates a 15-character lowercase alphanumeric key. |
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
| `maxBackupBytes` | Omitted, null, zero and negative values mean no application limit on stored backups. A positive limit covers the whole file, including framing and encryption overhead. ByteArray and ARDS v1 paths also have a 64 MiB capacity boundary. |
| `compressionEnabled` | True. New uploads use GZIP before encryption when a password is active. Use `false` for uncompressed writes. Restore detects the stored format. |
| `maxDecodedBackupBytes` | Optional positive limit on original encoded bytes for writes and restores. When omitted, the compressed format uses the lesser of the stored limit and 1 GiB. ByteArray adapters also enforce their 64 MiB boundary. |
| `passwordProtectionEnabled` | False. Set true for password setup and rotation. Previously configured password protection and explicit encrypted restore remain supported. |
| `requireEncryptedRestore` | False. When true, Dropbox restore and comparison require authenticated ARDS backups. |
| `defaultLanguage` | `DropboxLanguage.ENGLISH`; used only when the primary host locale is unsupported. |
| `minimumPasswordLength` | Legacy optional minimum for new passwords, measured in UTF-16 code units. When a `PasswordPolicy` is supplied, both configurations apply. |
| `initialSchedule` | Manual, 03:00 local time, Sunday, and any Android-validated default network. Alternatives include metered only, unmetered only, and Wi-Fi only. Saved user choices take precedence on subsequent starts. |
| `storageNamespace` | `default`. Use a stable unique namespace per instance. |
| `legacy` | Optional `LegacyStorageMapping` passed to initialization for in-place migration. |
| `demonstrationRemote` | Optional injected transport, isolated from live credentials and scope. Intended for testing and demonstration. |
| Adapter and UI | Required host data adapter, optional Compose with host theme, string resolver and callbacks. |

## Encrypted-only restores

Version 1.6.1 adds `requireEncryptedRestore` to `DropboxSyncConfig` and `ManualBackupPasswordConfig`. Enable the policy per dataset. The restore decoder checks the contents, authenticates supported ARDS v1–v3 envelopes and validates the decoded payload before a Dropbox adapter applies it. Manual Backup returns verified bytes or a private file for the host to validate and review. A filename or extension carries no authentication information.

| New write protection | Restore policy | Behavior |
| --- | --- | --- |
| Off | Default | New backups can be unencrypted. Restore can read supported raw, ARGZ and encrypted ARDS input. |
| On | Default | New backups require a password. Restore can also read supported raw and ARGZ input. |
| Off | Encrypted-only | The setting allows unencrypted writes. A strict consumer can only restore authenticated ARDS backups. |
| On | Encrypted-only | New backups require a password and restores require authenticated ARDS. |

Compression defaults to `true` in both modes. Strict restores accept both compressed and uncompressed ARDS, including older backups that still need their original password. For Dropbox, the policy also applies to the remote head during sync comparison. A plaintext head returns `INVALID_BACKUP`. Existing upload verification and the reviewed password-reset workflow can still recognize legacy backups for their original purposes. A strict engine also requires the exact restore review prepared under strict policy at the apply boundary; permissive or reconstructed reviews fail with `INVALID_BACKUP`. An authenticated review may be applied by a separate strict engine in the same process, subject to the existing ownership and revision checks.

An existing consumer such as LocalTell can omit the option. A strict consumer such as CardNest can enable write protection and strict restore together.

```kotlin
val compatibleDropbox = DropboxSyncConfig("LocalTell", passwordProtectionEnabled = true)
val strictDropbox = DropboxSyncConfig(
    "CardNest",
    passwordProtectionEnabled = true,
    requireEncryptedRestore = true,
)
```

To change the policy on an existing configuration, call `withEncryptedRestoreRequired(true)`. Its `copy()` method retains the chosen policy. Java consumers can construct the configuration using their existing constructor and call the same method with an explicit boolean.

See the [manual configuration example](MANUAL-BACKUPS.md#encrypted-only-restore) and the [file-backed limits](FILE-BACKUPS.md).

The installed package, App Key and namespace identify the saved authorization. The managed directory identifies the dataset for passwords, schedules and the sync journal. Filename changes preserve these records. Pass `previousNames = PreviousBackupNaming(oldPrefix, oldExtension)` when renaming a dataset so old files remain visible to comparison and restore. Keep that mapping until the old naming convention is retired. When upgrading from the original filename-scoped storage, the first operation imports the prior scope. Supply the same mapping if the upgrade and rename happen together. Changing the directory selects a separate dataset and keeps authorization. Obsolete workers cannot run under the replacement work identifier.

The limit covers each encoded or downloaded backup. The adapter also needs its own bounds for snapshots and serialization. Allow for more than one in-memory copy when encoding, verifying or encrypting large backups.

Always explicitly set the retention count and folder when a particular policy is required. Manual files outside the managed folder are not scanned or deleted. In root mode, ownership checks still protect unowned files.

## UI language

The optional Compose UI follows a supported primary host locale. `defaultLanguage` (default `DropboxLanguage.ENGLISH`) is the developer-configured fallback for unsupported host languages. Supported host languages always take priority and follow host language changes. There is no separate language selector or stored fallback preference. English, Tamil and Sanskrit are bundled. See [Localization](LOCALIZATION.md) for host configuration and new-language contributions.

### Managed-directory retention

Use `retentionCount = 3` and `retentionScope = RetentionScope.MANAGED_DIRECTORY` only when the subdirectory is reserved exclusively for automatic backups. Matching backup names plus successful host-codec validation identify eligible snapshots, including legacy backups without local receipts. This mode cannot be enabled at the authorized App Folder root. Manual exports must be kept outside the managed directory or use a nonmatching filename; a valid matching manually copied backup inside the reserved folder is eligible. Cleanup runs only after a new backup is successfully uploaded and verified, never on an already-current sync, listing, language changes, read-only checks, unresolved conflicts or failed uploads. Backups tied at the retention cutoff timestamp are retained together; the count can temporarily exceed the target. The newest retained backups are verified before any deletion, and each deletion checks the current listing and exact file revision. Invalid, differently encrypted or unrecognized backups are preserved. An interrupted cleanup can be retried after the next verified new upload (including an explicit Create backup). Omitted/nonpositive counts still disable all cleanup.

A verified ordinary keep-local conflict resolution can prune older backups in managed-directory mode when at least two recovery points are retained; contested histories and rotation remain protected. Corrupt old candidates are preserved without blocking deletion of other valid old candidates, and the UI reports incomplete cleanup distinctly from backup failure. The cached backup listing is refreshed after synchronization; on refresh failure the previous list is marked stale and selection is disabled until a successful refresh.


## Configuration examples

Imports: `com.actionanand.ar.dropboxsync.*`, `java.time.LocalTime`, `java.time.DayOfWeek`.

### Minimal plaintext / unlimited

```kotlin
DropboxSyncConfig(appName = "My App", appKey = BuildConfig.DROPBOX_APP_KEY)
```

Stores directly at the authorized root, creates uniquely named snapshots, never automatically deletes older backups, uses manual mode and any connected network.

### Latest three in a dedicated folder

```kotlin
DropboxSyncConfig(
    appName = "My App",
    appKey = BuildConfig.DROPBOX_APP_KEY,
    appFolderName = "My App",
    managedDirectory = "/managed-backups",
    backupFilePrefix = "MyApp",
    backupFileExtension = "backup",
    retentionCount = 3,
    retentionEnabled = true,
    retentionScope = RetentionScope.MANAGED_DIRECTORY,
    maxBackupBytes = 12L * 1024 * 1024,
    initialSchedule = BackupSchedule(
        frequency = BackupFrequency.DAILY,
        time = LocalTime.of(2, 0),
        weekday = DayOfWeek.SUNDAY,
        network = BackupNetwork.WIFI,
    ),
    storageNamespace = "primary",
    defaultLanguage = DropboxLanguage.ENGLISH,
)
```

Keep manually exported documents outside the dedicated folder. The three-backup limit is a safety-bounded target, not a guarantee if the folder contains protected, invalid or conflicting backups.

### Fixed-name backup

```kotlin
DropboxSyncConfig(
    appName = "My App",
    appKey = BuildConfig.DROPBOX_APP_KEY,
    managedDirectory = "/managed-backups",
    backupFilePrefix = "MyApp",
    retentionCount = 1,
)
```

Creates MyApp.backup and uses revision-conditional replacement after comparison. Unowned older snapshots can remain with the default scope. An existing fixed-name file that is not the reviewed head is not silently replaced. Disable retention to disable fixed-name mode as well.

### Encrypted weekly backup

```kotlin
DropboxSyncConfig(
    appName = "My App",
    appKey = BuildConfig.DROPBOX_APP_KEY,
    managedDirectory = "/private-backups",
    passwordProtectionEnabled = true,
    minimumPasswordLength = 12,
    retentionCount = 5,
    initialSchedule = BackupSchedule(
        frequency = BackupFrequency.WEEKLY,
        time = LocalTime.of(2, 30),
        weekday = DayOfWeek.SUNDAY,
        network = BackupNetwork.UNMETERED,
    ),
    defaultLanguage = DropboxLanguage.TAMIL,
)
```

Password setup must complete before an encrypted upload. The host locale still wins when supported. Saved schedules take precedence over initialSchedule on later starts.

### Compressed backups with a 20 MiB logical limit

```kotlin
import com.actionanand.ar.dropboxsync.DropboxSyncConfig
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope

val logicalLimit = 20L * 1024 * 1024
val frameAllowance = BackupCompression.maximumStoredSize(logicalLimit)
val config = DropboxSyncConfig(
    appName = "My App",
    compressionEnabled = true,
    passwordProtectionEnabled = true,
    maxDecodedBackupBytes = logicalLimit,
    maxBackupBytes = StreamingEnvelope.storedSize(frameAllowance),
)
```

Use the coordinated `sync-crypto` dependency for sizing. `frameAllowance` covers unencrypted ARGZ alone. A smaller stored budget may reject incompressible files that fit the logical limit. Changing the write flag leaves unchanged data current and preserves prepared uploads. See [file adapters](FILE-BACKUPS.md) and the [migration notes](MIGRATION.md).

## Validation constraints

- App key: empty for keyless builds or exactly 15 lowercase ASCII letters/digits. Live authorization needs a real key and callback.
- Namespace: 1–64 ASCII letters, digits, underscores or hyphens. Keep stable across upgrades.
- Prefix: 1–64 ASCII letters/digits/underscore/hyphen, starting with an alphanumeric. Extension: 1–16 ASCII alphanumerics, no dot.
- Directory: at most 240 characters; each nonempty segment 1–64 ASCII letters/digits/underscore/dot/hyphen, starts with alphanumeric, underscore or hyphen; no trailing dot or traversal segments. Root disallows managed-directory retention.
- Stored size: `maxBackupBytes` accepts a positive byte limit (including framing and encryption overhead); null or nonpositive means no application-configured ceiling. The 64 MiB boundary applies to byte-array/ARDS v1 paths, not file-backed streaming uploads. Format, provider and available storage constraints still apply. A positive `maxDecodedBackupBytes` is a separate logical payload ceiling. See [File-backed backups](FILE-BACKUPS.md).
- Minimum password length: null or positive; measured in UTF-16 code units. See [encryption](ENCRYPTION.md) for technical limits.
- App Folder name: display only, nonblank, no slash, backslash or control character; not . or ...

## Runtime settings versus initialization

Use setEnabled and setSchedule for user-selected settings. Never reinitialize on every recomposition or language change. Folder, namespace, key and naming settings are integration-time choices; changing them may require migration. Never switch namespaces merely to reset a failed sync.
Opt in with `DropboxSync.initializeWithPreferences` and `BackupPreferencePolicy`. The configured size and retention values become the initial preferences. A separate hard maximum can constrain each preference. The panel can hide either editor while native callers retain access. Tightening retention requires confirmation. Changes persist in the dataset and take effect during a subsequent sync.

The default sets all four `allowSizeChanges`, `allowRetentionChanges`, `showSizeSettings`, and `showRetentionSettings` flags to false. When native editing is disabled, a previously saved override has no effect. Changing preferences does not upload or remove data on its own. A positive size limit applies to each stored file including protection overhead. It does not limit the sum of retained files.

## New password policy

| Setting | Default | Example and effect |
| --- | --- | --- |
| `minimumLength` | `null` | `8` requires eight Unicode code points. |
| `maximumLength` | `null` | `18` permits at most eighteen code points. |
| `requireUppercase` | `false` | `true` requires the Unicode `Uppercase` property. |
| `requireLowercase` | `false` | `true` requires the Unicode `Lowercase` property. |
| `requireNumber` | `false` | `true` requires Unicode `Decimal_Number`. |
| `requireSpecialCharacter` | `false` | `true` requires a code point in Unicode `Punctuation` or `Symbol`. |
| `rejectWeakPasswords` | `false` | `true` checks a local blocklist and common patterns. |
| `passwordProtectionEnabled` | `false` | `true` requires a password before uploading a new backup. |

Lengths count Unicode code points, including combining marks individually. The legacy minimum counts UTF-16 code units. Both minimums apply when set. Impossible minimum/maximum combinations and insufficient space for required character classes fail at configuration time. All passwords must be nonempty valid Unicode and fit the UTF-8 vault limit. See [password protection](ENCRYPTION.md).
