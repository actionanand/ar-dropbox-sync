# AR Dropbox Sync

The 1.5.0 candidate adds Android transfer progress, background continuation and exact-operation cancellation. Manual encrypted backups can still be restored offline using the original file password. [Manual backup guide](documentation/MANUAL-BACKUPS.md) · [Shared backup protocol](documentation/BACKUP-PROTOCOL.md)

Hosts can add a `PasswordPolicy` for password creation and rotation. Existing encrypted backups can be unlocked using their original passwords. Backup size and retention are controlled by the host unless it opts into `BackupPreferencePolicy` editors. See [configuration](documentation/CONFIGURATION.md).

With protection enabled, **Sync now** offers setup or unlock on every explicit
attempt when a password is missing. Schedule and network settings are available
after authentication. If the original password is lost, the library can review
and reset the managed Dropbox backup history after explicit consent. See
[password recovery](documentation/API.md#forgotten-password-reset-in-121).

Reusable, open-source Dropbox backup, restore and snapshot synchronization for Kotlin Android applications. Your app supplies its data format and transactional restore logic; the library manages Dropbox OAuth, snapshot comparison, verified transfers, scheduling, retention and optional encryption. Use the Material 3 Compose UI or build your own.

The 1.5.0 examples target the release candidate. Check public availability separately for each registry. [Maven Central](https://central.sonatype.com/namespace/io.github.actionanand.ar) · [JitPack](https://jitpack.io/#actionanand/ar-dropbox-sync) · [GitHub releases](https://github.com/actionanand/ar-dropbox-sync/releases)

[CI validation](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/validate.yml) · [Apache 2.0 license](LICENSE)

## Features

- Dropbox OAuth PKCE, secure credentials, account switching and disconnect.
- Explicit restore, merge and conflict review; never silently restore over local data.
- Manual, daily, weekly and off modes; configurable preferred time and network policy.
- App Folder or dedicated subfolder; custom backup prefix, extension and size limit.
- Unlimited retention by default, fixed-name single backup, or latest-N verified backups.
- Optional password encryption (AES-256-GCM), password rotation and host password policy.
- Temporary passwords for historical Dropbox restores and a separate Keystore-backed password manager for offline manual files.
- Optional GZIP compression for file and ByteArray adapters, with separate stored and decoded size limits.
- Optional Material 3 settings panel follows the host's language (English, Tamil, Sanskrit); developer-configured fallback.
- Sample notes app with a local fake Dropbox provider for development without credentials.

This is an Android snapshot backup library, not real-time database replication, a hosted service or a multiplatform SDK.

## Requirements

Android minSdk **26** (Android 8.0); recommended compileSdk **36 or newer**, Kotlin **2.4.20**, Java/JDK **17**, AGP **9.3.1** and Gradle **9.5.0**. This is the reference build configuration, not a claim that every older or newer version works. The host controls targetSdk. No maximum Android runtime or Kotlin version is imposed by the library; newer toolchains require consumer validation.

See [installation and compatibility](documentation/INSTALLATION.md) for minimum requirements, upstream compatibility ranges, Gradle examples, dependency versions, Compose-free integration and troubleshooting.

## Installation

The installation examples use 1.5.0. Use the isolated repository procedure for local candidate validation. [Publishing guide](documentation/PUBLISHING.md#local-validation)

### Maven Central (preferred)

In the host's `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

In the host's `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("io.github.actionanand.ar:dropbox-sync-compose:1.5.0")
    // For a custom UI, use only:
    // implementation("io.github.actionanand.ar:dropbox-sync:1.5.0")
}
```

### JitPack (alternative)

In the host's `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.actionanand.ar-dropbox-sync") }
        }
    }
}
```

In the host's `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.5.0")
    // For a custom UI, use only:
    // implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync:1.5.0")
}
```

### All versioned artifact coordinates

| Module | Maven Central | JitPack |
| --- | --- | --- |
| Compose UI | `io.github.actionanand.ar:dropbox-sync-compose:1.5.0` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.5.0` |
| Android facade | `io.github.actionanand.ar:dropbox-sync:1.5.0` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync:1.5.0` |
| Kotlin core | `io.github.actionanand.ar:sync-core:1.5.0` | `com.github.actionanand.ar-dropbox-sync:sync-core:1.5.0` |
| Encryption | `io.github.actionanand.ar:sync-crypto:1.5.0` | `com.github.actionanand.ar-dropbox-sync:sync-crypto:1.5.0` |

Compose includes the Android module, which includes core and crypto transitively. Do not mix groups. Both registries use the same plain numeric release version. Consumers need no publisher credentials. For pre-release source or Maven-local consumption, see [publishing](documentation/PUBLISHING.md).

## Maintainer releases

Use [Release AR Dropbox Sync](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/release.yml) from master. Enter the version matching arVersion, optional title and release notes, confirm live tests, and select the registries (both selected by default). The workflow runs full validation, creates an immutable tag and GitHub release, then dispatches the independent registry workflows. JitPack verification runs from master against the selected immutable release tag, waits for artifacts and checks consumer builds. Maven Central retains manual Portal approval. A green orchestration run confirms dispatch, not public artifact availability. See the [release runbook](documentation/RELEASE-RUNBOOK.md) for dry-run, retry and manual commands.

## Quick start

1. Create a scoped Dropbox app with App Folder access. Configure the public App Key and Android OAuth callback: [Dropbox setup](documentation/DROPBOX-SETUP.md).
2. Implement `BackupDataAdapter<T>` for your own data type: [adapter contract](documentation/INTEGRATION-GUIDE.md).
3. Initialize once from `Application.onCreate()` so background workers can also obtain the adapter.

```kotlin
val sync = DropboxSync.initialize(
    applicationContext,
    DropboxSyncConfig(
        appName = "Example Notes",
        appKey = BuildConfig.DROPBOX_APP_KEY,
        managedDirectory = "/notes-backups",
        backupFilePrefix = "Notes",
        retentionCount = 3,
        // Opt in ONLY for a folder reserved for managed backups:
        retentionScope = RetentionScope.MANAGED_DIRECTORY,
        defaultLanguage = DropboxLanguage.ENGLISH,
    ),
    notesAdapter,
)
```

4. In the OAuth-launching Activity, call `sync.finishAuthorization()` in `onResume` using a lifecycle coroutine. Display the panel inside your Material 3 theme:

```kotlin
DropboxSyncPanel(sync = sync, activity = this)
```

The sample contains working application, Activity and adapter code. [Sample app](sample-app/README.md)

For a custom Android UI or Capacitor bridge, call `sync.startSync()` from a visible, authorized user action. Collect `sync.operationState` in the current UI and call `sync.cancelOperation(id)` with the observed operation ID. [Native API and authorization](documentation/BACKGROUND-OPERATIONS.md)

For offline password-protected exports, create a `ManualBackupPasswordManager` for a stable dataset namespace. Use `encode` before invoking the document picker or share flow. Use `decodeForRestore` to authenticate an existing file before preparing the app's restore preview. [Manual backup setup and Compose example](documentation/MANUAL-BACKUPS.md)

## Defaults at a glance

| Setting | Default |
| --- | --- |
| Enabled | true |
| Managed directory | null (Dropbox App Folder root) |
| Filename | Backup-<epochMillis>-<UUID>.backup |
| Retention | unlimited; owned-only scope |
| Maximum stored backup | Unlimited by default for unencrypted file adapters |
| Password protection | false; no configured minimum length |
| Compression | Off |
| Transfer progress dialog | Automatically minimizes after 60 seconds |
| Transfer notifications | Ongoing while required or permitted, with optional completion and failure notices enabled |
| Schedule | Manual only; preferred 3:00 AM local time; Sunday |
| Network | Any connected network |
| Unsupported host language | English |

[Full configuration reference](documentation/CONFIGURATION.md)

## Documentation

- [Background operations and notifications](documentation/BACKGROUND-OPERATIONS.md)
- [Headless Capacitor integration](documentation/CAPACITOR-INTEGRATION.md)

| Guide | Contents |
| --- | --- |
| [Installation and compatibility](documentation/INSTALLATION.md) | Supported baseline, dependency graph, Kotlin/AGP/SDK versions and Gradle setup |
| [Integration guide](documentation/INTEGRATION-GUIDE.md) | Setup, lifecycle, adapter, Compose and custom UI |
| [Dropbox setup](documentation/DROPBOX-SETUP.md) | App registration, scopes, key, callback and Gradle |
| [Configuration](documentation/CONFIGURATION.md) | Every setting, default, limits and profiles |
| [API](documentation/API.md) | Operations, state, results and error handling |
| [Scheduling](documentation/SCHEDULING.md) | Network restrictions, calendar windows, retries |
| [Encryption](documentation/ENCRYPTION.md) | Password setup, vault, rotation and envelope |
| [Localization](documentation/LOCALIZATION.md) | Host language, fallback, resource overrides and new languages |
| [Troubleshooting](documentation/TROUBLESHOOTING.md) | OAuth, restore, retention and build problems |
| [Migration](documentation/MIGRATION.md) | Generic upgrade and rollback considerations |
| [Sample app](sample-app/README.md) | Keyless and live Dropbox examples |
| [Architecture](documentation/ARCHITECTURE.md) | Modules, safety boundaries and concurrency |
| [Publishing](documentation/PUBLISHING.md) | Release and consumption verification |
| [Release runbook](documentation/RELEASE-RUNBOOK.md) | Secret formats, versioning, CI dispatch, Central approval and JitPack troubleshooting |
| [Signing key management](documentation/SIGNING-KEYS.md) | Maintainer GPG setup, backup, recovery and rotation |
| [CI and validation](documentation/CI-CD.md) | Automated checks and release gates |
| [Test report](documentation/TEST-REPORT.md) | Candidate artifacts, test results and outstanding release checks |

## Build from source

Install JDK 17, Android SDK Platform 36 and Build Tools 36.0.0. Set JAVA_HOME and ANDROID_HOME or use local.properties.

```sh
git clone https://github.com/actionanand/ar-dropbox-sync.git
cd ar-dropbox-sync
bash gradlew test lint assembleDebug assembleRelease
bash gradlew :sample-app:connectedDebugAndroidTest
python3 scripts/validate-translations.py
```

On Windows replace `bash gradlew` with `.\gradlew.bat`. Run the sample on an emulator or test device. See [contributing](CONTRIBUTING.md) and [security](SECURITY.md).

Licensed under [Apache License 2.0](LICENSE). Independent project; not affiliated with Dropbox.

[Source](https://github.com/actionanand/ar-dropbox-sync) · [Issues](https://github.com/actionanand/ar-dropbox-sync/issues)
