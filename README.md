# AR Dropbox Sync

AR Dropbox Sync is an Android library for backing up and restoring application snapshots. Your app defines the data, validates restored files, and applies changes in a local transaction. The library handles Dropbox authorization, backup comparison, verified transfers, scheduling, retention, and optional password protection. You can use the Material 3 Compose controls or build your own UI around the native API.

**Current source version: 1.6.1** — the installation examples target this release. Verify availability in the selected registry before consuming it; 1.6.0 is the previously verified public version. Apache-2.0 licensed. [Release notes](https://github.com/actionanand/ar-dropbox-sync/releases/tag/1.6.1) · [Installation and compatibility](documentation/INSTALLATION.md) · [Test report](documentation/TEST-REPORT.md)

**Configuration reference:** [Defaults at a glance](#backup-defaults) · [All cloud options](documentation/CONFIGURATION.md) · [Background transfers and notifications](documentation/BACKGROUND-OPERATIONS.md) · [Manual backups](documentation/MANUAL-BACKUPS.md) · [Password rules](documentation/ENCRYPTION.md)

Version **1.6.0** adds [file-based manual backups and restores](documentation/FILE-MANUAL-BACKUPS.md) and [optional biometric password reset](documentation/BIOMETRIC-RESET.md). Version **1.6.1** adds [opt-in encrypted-only restores](documentation/CONFIGURATION.md#encrypted-only-restores) for Dropbox Sync and Manual Backup.

## Choose a module

| Module | Use it for |
| --- | --- |
| `dropbox-sync-compose` | Dropbox settings, progress and restore review in Compose, plus offline manual backup controls. Includes the native module. |
| `dropbox-sync` | Native Android, a custom UI, Capacitor Android, or offline manual backup without Compose. Includes the core and crypto modules. |
| `sync-core` | Kotlin/JVM backup engine, policies, and adapter contracts. |
| `sync-crypto` | Kotlin/JVM password-protected backup and compression codecs. |

Android **API 26** or newer is required for the Android modules. The reference build uses compileSdk 36, JDK 17, Kotlin 2.4.20, AGP 9.3.1, and Gradle 9.5.0. [Installation and compatibility](documentation/INSTALLATION.md)

### Install from Maven Central (recommended)

Keep `google()` and `mavenCentral()` in `dependencyResolutionManagement.repositories` in `settings.gradle.kts`. Add one entry module in the app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("io.github.actionanand.ar:dropbox-sync-compose:1.6.1")
}
```

For a custom UI, Capacitor Android bridge or offline manual backups without Compose:

```kotlin
dependencies {
    implementation("io.github.actionanand.ar:dropbox-sync:1.6.1")
}
```

### Install from JitPack (alternative)

Keep `google()` and `mavenCentral()` and add the following inside the existing repository block in `settings.gradle.kts`:

```kotlin
maven("https://jitpack.io") {
    content { includeGroup("com.github.actionanand.ar-dropbox-sync") }
}
```

Then choose one dependency in the app's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.6.1")
    // Without Compose, replace the line above with:
    // implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync:1.6.1")
}
```

Use one registry's artifact group per application, not both. The entry module resolves the necessary core and crypto modules transitively; there is no need to install all four manually.

| Release module | Maven Central | JitPack |
| --- | --- | --- |
| `dropbox-sync-compose` | [Artifact](https://central.sonatype.com/artifact/io.github.actionanand.ar/dropbox-sync-compose/1.6.1) | [POM](https://jitpack.io/com/github/actionanand/ar-dropbox-sync/dropbox-sync-compose/1.6.1/dropbox-sync-compose-1.6.1.pom) |
| `dropbox-sync` | [Artifact](https://central.sonatype.com/artifact/io.github.actionanand.ar/dropbox-sync/1.6.1) | [POM](https://jitpack.io/com/github/actionanand/ar-dropbox-sync/dropbox-sync/1.6.1/dropbox-sync-1.6.1.pom) |
| `sync-core` | [Artifact](https://central.sonatype.com/artifact/io.github.actionanand.ar/sync-core/1.6.1) | [POM](https://jitpack.io/com/github/actionanand/ar-dropbox-sync/sync-core/1.6.1/sync-core-1.6.1.pom) |
| `sync-crypto` | [Artifact](https://central.sonatype.com/artifact/io.github.actionanand.ar/sync-crypto/1.6.1) | [POM](https://jitpack.io/com/github/actionanand/ar-dropbox-sync/sync-crypto/1.6.1/sync-crypto-1.6.1.pom) |

[Complete Gradle setup](documentation/INSTALLATION.md) · [Maven Central namespace](https://central.sonatype.com/namespace/io.github.actionanand.ar) · [JitPack project](https://jitpack.io/#actionanand/ar-dropbox-sync)

## Dropbox quick start

1. Register a Dropbox App Folder app and configure its Android OAuth callback. [Dropbox setup](documentation/DROPBOX-SETUP.md)
2. Implement a `BackupDataAdapter<T>` for your dataset. It owns the snapshot, serialization, validation, and transactional restore. Use a `FileBackupDataAdapter<T>` for large payloads. [Adapter guide](documentation/INTEGRATION-GUIDE.md) · [File-backed backups](documentation/FILE-BACKUPS.md)
3. Keep the facade in your `Application`. Initialize it in `onCreate()` so the same adapter is available to scheduled work after a cold start.

```kotlin
import android.app.Application
import com.actionanand.ar.dropboxsync.BackupDataAdapter
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.DropboxSyncConfig

fun <T : Any> initializeDropbox(
    app: Application,
    appKey: String,
    adapter: BackupDataAdapter<T>,
): DropboxSync<T> = DropboxSync.initialize(
    app,
    DropboxSyncConfig(
        appName = "Example Notes",
        appKey = appKey,
        storageNamespace = "notes",
        managedDirectory = "/notes-backups",
    ),
    adapter,
)
```

Keep the namespace and directory stable across upgrades. Supply your public Dropbox App Key through the host's build configuration. Set `passwordProtectionEnabled = true` when the dataset requires a Dropbox backup password. To also reject plaintext and unencrypted ARGZ restores, set `requireEncryptedRestore = true` (1.6.1 or newer). Set `compressionEnabled = false` if new files must use the older uncompressed format. [Configuration](documentation/CONFIGURATION.md)

### Compose

Call `sync.finishAuthorization()` in the OAuth Activity's `onResume()` using `lifecycleScope.launch`. Place the panel inside the app's Material 3 theme.

```kotlin
import android.app.Activity
import androidx.compose.runtime.Composable
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.compose.DropboxSyncPanel

@Composable
fun DropboxSettings(sync: DropboxSync<*>, activity: Activity) {
    DropboxSyncPanel(sync = sync, activity = activity)
}
```

The panel covers connection, backup schedules, password setup and unlock, progress, and restore review. **Continue in background** minimizes the progress dialog while the same transfer runs. The backup screen can reopen progress and offers cancellation while it is safe. Restores require explicit review and confirmation. The UI provides English, Tamil, and Sanskrit resources. [Sample app](sample-app/README.md) · [Background operations](documentation/BACKGROUND-OPERATIONS.md)

### Headless Android and Capacitor

Call `startSync()` from a visible, authorized user action. The success result contains an operation handle. Observe `operationState` from the current UI and use `cancelOperation(id)` with the observed ID. A recreated Activity or WebView can collect the current state again. Existing suspend calls such as `syncNow()` retain caller cancellation.

```kotlin
import com.actionanand.ar.dropboxsync.BackupOperationOptions
import com.actionanand.ar.dropboxsync.BackupOperationState
import com.actionanand.ar.dropboxsync.DropboxSync
import com.actionanand.ar.dropboxsync.SyncError
import com.actionanand.ar.dropboxsync.SyncResult

fun configureDropboxTransfers(sync: DropboxSync<*>) {
    sync.configureOperations(
        BackupOperationOptions(foregroundWaitMillis = 60_000L),
    )
}

fun startDropboxSync(
    sync: DropboxSync<*>,
    showOperation: (String) -> Unit,
    showError: (SyncError) -> Unit,
) {
    when (val result = sync.startSync()) {
        is SyncResult.Success -> showOperation(result.value.id)
        is SyncResult.Failure -> showError(result.error)
    }
}

suspend fun observeDropboxSync(sync: DropboxSync<*>, render: (BackupOperationState?) -> Unit) {
    sync.operationState.collect { render(it) }
}
```

Call `startRestorePreview()` to prepare a review, then apply the confirmed restore through `restore()`. Use `startRestore()` only when the host explicitly enables background writes and its adapter enforces the current session and local-data guard inside the transaction. Hosts with a PIN or login can supply `isAuthorized` and call `interruptBackgroundOperation()` when access is revoked. [Native API](documentation/BACKGROUND-OPERATIONS.md) · [Capacitor Android integration](documentation/CAPACITOR-INTEGRATION.md)

## Offline manual backup and restore

Manual files can be exported or restored with Dropbox disconnected, disabled, or unconfigured. The manual credential is separate from the Dropbox password. Offline restore requires a file the device can actually read offline. A cloud document provider may need internet to supply the file.

```kotlin
import android.content.Context
import com.actionanand.ar.dropboxsync.ManualBackupPasswordConfig
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager

fun initializeManualBackups(context: Context): ManualBackupPasswordManager =
    ManualBackupPasswordManager(
        context,
        ManualBackupPasswordConfig(
            datasetNamespace = "notes",
            maxStoredBytes = 6L * 1024 * 1024,
            maxDecodedBytes = 5L * 1024 * 1024,
        ),
    )
```

Use `ManualBackupControls` for Compose, or call `encode()` for an export and `decodeForRestore()` for a selected file. If a historical encrypted file requires its original password, use that password for the current restore. The host supplies document access, a restore preview, and the data transaction. [Offline manual integration](documentation/MANUAL-BACKUPS.md)

## Backup defaults

| Setting | Default | How to change it |
| --- | --- | --- |
| Dropbox availability | Enabled | Set `DropboxSyncConfig.enabled`. |
| Dropbox path and names | App Folder root, with generated `Backup-<timestamp>-<id>.backup` names | Set `managedDirectory`, `backupFilePrefix`, and `backupFileExtension`. |
| Dropbox schedule | Manual only, with Sunday and 03:00 local time as initial schedule values | Set `initialSchedule`. Saved user choices take precedence. |
| Dropbox network | Any network with validated internet | Set `BackupSchedule.network` to `CONNECTED`, `METERED`, `UNMETERED`, or `WIFI`. |
| Retention | No count limit, with an owned-only policy for eligible cleanup | Set `retentionCount`. Use `MANAGED_DIRECTORY` only for a dedicated backup folder. |
| Cloud password protection | Off | Set `passwordProtectionEnabled = true`. Use `initializeWithPasswordPolicy()` for rules on new passwords. |
| Manual password protection | On when using the manual password manager | Set `ManualBackupPasswordConfig.passwordProtectionEnabled` for new exports. Restore still recognizes older formats. |
| Encrypted-only restore | Off | Since 1.6.1, set `requireEncryptedRestore = true` to require authenticated ARDS input. |
| Compression | **On starting in 1.5.0** for new Dropbox and manual writes | Set `compressionEnabled = false` in either configuration to write uncompressed backups. Restore detects both formats. |
| Storage limits | No configured Dropbox file ceiling. Adapter and format limits still apply. | Set `maxBackupBytes` and `maxDecodedBackupBytes`. The manual manager requires explicit stored and decoded limits. |
| Progress dialog | **60 seconds**, with immediate background continuation available | Set `foregroundWaitMillis` in milliseconds. Use `null` to disable automatic minimization or `0` to minimize immediately. |
| Notifications | Ongoing progress where Android permits it, with completion and failure notices enabled | Set `notifyOnCompletion` and `notifyOnFailure` for terminal notices. Set `notificationIcon` to a monochrome drawable or leave `0` for automatic icon selection. |
| Notification permission | Host-managed (`manageNotificationPermission = false`) | Set it to `true` to offer the Compose permission action. The optional `notificationPermissionTitle` and `notificationPermissionDescription` default to localized text. In-app cancellation and manual file backups remain available after denial. |
| Detached confirmed restore | Off | Enable `allowBackgroundRestore` only for an authorized, transaction-capable host. |
| Fallback UI language | English | Set `defaultLanguage`. A supported host language takes precedence. |

## Further reading

| Guide | Covers |
| --- | --- |
| [Configuration](documentation/CONFIGURATION.md) and [API](documentation/API.md) | Full options, password recovery, return types, and errors |
| [Migration](documentation/MIGRATION.md#upgrading-to-150) | Compression default change and compatibility with earlier readers |
| [Scheduling](documentation/SCHEDULING.md) and [Background operations](documentation/BACKGROUND-OPERATIONS.md) | Android execution, network constraints, notifications, and cancellation |
| [Architecture](documentation/ARCHITECTURE.md), [File backups](documentation/FILE-BACKUPS.md), and [Backup protocol](documentation/BACKUP-PROTOCOL.md) | Adapter safety, large files, and backup compatibility |
| [Publishing](documentation/PUBLISHING.md) and [Test report](documentation/TEST-REPORT.md) | Isolated artifacts, validation results, and release gates |

## Build from source

With JDK 17 and Android SDK Platform 36 installed, run `bash gradlew test lint assembleDebug assembleRelease`. For Android tests on an attached emulator, run `bash gradlew :dropbox-sync:connectedDebugAndroidTest :sample-app:connectedDebugAndroidTest`. On Windows, use `gradlew.bat`. [Development sample](sample-app/README.md)

[Source](https://github.com/actionanand/ar-dropbox-sync) · [Issues](https://github.com/actionanand/ar-dropbox-sync/issues) · [CI validation](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/validate.yml) · [Apache 2.0 license](LICENSE)
