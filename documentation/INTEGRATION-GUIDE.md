# Integration guide

Start with [Installation and compatibility](INSTALLATION.md) for the tested Kotlin 2.4.20 toolchain, version constraints and dependency selection. Add the Android artifact to an Android application with compatible Kotlin metadata support. Add the optional Compose artifact when using the bundled UI. Use the coordinates in [Publishing](PUBLISHING.md). Set up App Folder access and the callback in [Dropbox setup](DROPBOX-SETUP.md).

If AGP's built-in Kotlin resolves an older compiler, pin the Kotlin Gradle plugin on the build classpath. The sample uses the following declaration in its root build script.

```kotlin
plugins { kotlin("jvm") version "2.4.20" apply false }
```

Register one instance for each namespace in your application's default process. WorkManager may launch the process without opening an Activity.

To require protection for Dropbox uploads and use a custom creation policy, initialize the facade in the host application:

```kotlin
val sync = DropboxSync.initializeWithPasswordPolicy(
    applicationContext,
    DropboxSyncConfig("Example", passwordProtectionEnabled = true, retentionCount = 3),
    adapter,
    PasswordPolicy(minimumLength = 8, maximumLength = 18, requireUppercase = true,
        requireLowercase = true, requireNumber = true, requireSpecialCharacter = true,
        rejectWeakPasswords = true),
)
```

A headless or Capacitor bridge can expose `PasswordRule` names and `characterCount` as validation data. Keep entered passwords on the device and use `unlockBackupPassword` for an existing encrypted head. A TypeScript validator can iterate Unicode code points, reject unpaired surrogates, use Unicode character properties and apply the same offline screening. Java and JavaScript runtimes can ship different Unicode data versions, so use native validation as the authority for exact parity. Preserve the exact string for UTF-8 password derivation.

If a Capacitor or other native bridge stages snapshots, wire the Android adapter and upload observer in `Application.onCreate`. The adapter must read persisted state and restore through the host's transaction guard. See [the headless example](FILE-BACKUPS.md).

```kotlin
class NotesApp : Application() {
    lateinit var dropbox: DropboxSync<List<String>>
        private set

    override fun onCreate() {
        super.onCreate()
        dropbox = DropboxSync.initialize(
            this,
            DropboxSyncConfig(
                appName = "Notes",
                appKey = BuildConfig.DROPBOX_APP_KEY,
                managedDirectory = "/notes-backups",
                backupFilePrefix = "Notes",
                passwordProtectionEnabled = true,
            ),
            NotesAdapter(/* application-scoped storage */),
        )
    }
}
```

Implement `BackupDataAdapter<T>` with these guarantees.

- `snapshot` reads a consistent view of the data. If the data spans multiple tables, capture it in a single read transaction.
- `encode` and `decode` own the format, schema versions, capacity bounds, and backward compatibility. Follow `decode` with `validate`, which should reject invalid or unsupported data. Supply strict text and schema validation as appropriate.
- `fingerprint` returns the same value for identical logical content, independent of serialization timestamps or encryption salt. Use a collision-resistant digest when feasible.
- `isEmpty` describes validated data. Keep it consistent with restore and merge semantics.
- `previewRestore` describes the effects on the user's existing data and which choices are available.
- `applyRestore` validates capacity and calls `guard.check(fingerprint(current))` inside the same transaction that applies the change. Propagate guard failures so the transaction rolls back. Return an accurate report after commit. Publishers should review adapters that target multiple data stores for atomic rollback.
- `changes` may emit unit signals after local writes. The facade uses them for dirty-state indications. Sync still checks a fresh snapshot.

The [sample adapter](../sample-app/src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesApplication.kt) shows the contract with application-scoped synthetic notes.

## Lifecycle and actions

Call `connect(activity)` from a user action. Call `finishAuthorization()` when the launching Activity resumes. Collect `state` with lifecycle awareness. `refreshConnection()` verifies a persisted session. `disconnect()` clears the local session and best-effort revokes authorization. A revoke failure is reported after local disconnect.

Use `syncNow()` for comparison-based sync, `manualBackup()` for an explicit backup when the reviewed state permits it, and `enqueueSync()` for WorkManager execution. `checkForChanges()` provides a `ChangeCheck` without changing app data. `listBackups()` supplies provider-verified metadata. See [scheduling](SCHEDULING.md) for network policy.

To keep local data during a conflict, show the review and pass the resulting `ConflictTicket` to `keepLocal` after confirmation. To restore or merge, call `previewRestore(file)`, collect a password if it returns `PASSWORD_REQUIRED`, and repeat with the explicit password. Display the returned preview and call `restore(ticket, mode)` after confirmation. A ticket is in-memory, single-use, and bound to its session. Recreate it after process death. A successful local restore has its own result. Use a separate `syncNow()` to back up restored or merged data.

Set a password with matching confirmation via `setBackupPassword`, or rotate it with `changeBackupPassword`. Call `setEnabled` and `setSchedule` to update the persisted feature state and schedule. `cancelPendingWork()` cancels work for the current instance. `abandonPendingUpload()` clears a stuck receipt after the user reviews remote files.

## Compose or custom UI

```kotlin
DropboxSyncPanel(sync = app.dropbox, activity = this)
```

The panel inherits Material 3. Supply a label resolver for translated resources and an error label function to customize typed errors. `DropboxConnectionControls`, `DropboxBackupList`, `DropboxScheduleDialog`, `DropboxRestoreDialog` and `DropboxPasswordDialog` are individually reusable. A View-based or Compose application can use the facade directly. Keep credential and password text out of saved instance state, diagnostics, and analytics.

The Compose schedule panel exposes immediate sync icons on Daily and Weekly rows, using the standard Material sync icon. These respect the currently selected backup mode (Off disables uploads). Weekly displays locale-ordered horizontal single-selection chips inline and in the schedule/network settings dialog. The selected chip uses the host theme's primary color and the chips wrap on narrow screens; saving the dialog persists the selected weekday, time and network. Cancelling the dialog makes no changes.

## Localization

The Compose artifact includes English, Tamil and Sanskrit. It automatically follows the consuming app's supported primary locale; unsupported languages use English by default or a developer-configured fallback. There is no separate Dropbox language selector. See the [localization guide](LOCALIZATION.md) for per-app and device-default language configuration, host label/error overrides, adapter messages, resource packaging and adding languages.

Automatic restore review is offered only for an empty local dataset with a remote backup, once per remote revision in the connected library instance. Navigation, Activity recreation and locale changes do not repeat it. Nonempty conflicts remain visible and can be reviewed via explicit sync or the review action; manual backup-list selections remain available. Dismissing the exact ticket clears it without modifying either dataset. Backup-list cards show local date, AM/PM time and localized file size rather than raw filenames. List backups toggles to Hide backups. Selecting a listed backup first asks permission to download and review it, then the existing restore/merge confirmation remains required. A failed list refresh preserves cached entries with a stale warning and disables selection until refreshed. Save actions are right-aligned, while restore review retains its Merge/Restore/Cancel layout.

For dedicated app-managed backup directories, opt in to `RetentionScope.MANAGED_DIRECTORY` to count verified backups from older installs and other devices. See the configuration reference for its explicit deletion boundary and safety guarantees.


## Complete host wiring checklist

1. Add the dependency using the README. Enable Compose only if using the optional UI. Configure the app key and manifest as shown in Dropbox setup.
2. Register the Application class using android:name in the application manifest. Supply your existing repository adapter in Application.onCreate, not in an Activity or Composable. This is required for scheduled workers after restart.
3. Use lifecycleScope.launch { app.dropbox.finishAuthorization() } in the launching Activity's onResume. Do not pass an Activity into the adapter or retain one in the Application.
4. Mount DropboxSyncPanel inside a scrollable settings page, with your MaterialTheme. The panel collects state and handles connection, review, password and scheduling dialogs. A headless consumer should collect state and render its own explicit confirmation actions.
5. Keep the host's local export/import independent. Use stable logical fingerprints and transactional restore guards. The portable backup must exclude credentials, app secrets, passwords, ownership records and transient settings.
6. Test with synthetic data before real OAuth. Test an empty device, a nonempty device, an older backup, duplicates, conflict, cancellation, network restriction, account switch, restart and retention.

## Adapter design example

The sample uses a bounded List<String> encoded as UTF-8 JSON, a SHA-256 fingerprint of its logical encoding, a mutex around snapshot and restore, and a single durable SharedPreferences commit. For Room or SQLite, use your database transaction instead. See the actual [NotesAdapter implementation](../sample-app/src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesApplication.kt); copy the contract, not the sample data schema.

| Method | When called | Required invariant |
| --- | --- | --- |
| snapshot | Comparison and transfer | Consistent immutable snapshot |
| encode/decode | Upload and validated download | Bounded, compatible data format |
| validate | Before accepting data | Reject unsupported schema and invalid records |
| fingerprint | Compare, verify and guard | Stable for equivalent data |
| isEmpty | Comparison | Reflect meaningful domain data |
| previewRestore | Before consent | No writes; explain exact allowed actions |
| applyRestore | After consent | Guard inside atomic transaction; return only after commit |
| changes | After local writes | Emit notification without exposing data |

Use canReplace=false when replacement of a nonempty dataset is prohibited by your app. Use canMerge=false if merging is unsupported or would exceed capacity. Do not display or enable a restore action the adapter cannot safely execute.

## Manual file backups

Hosts can opt into offline password reuse with a separate `ManualBackupPasswordManager` and a stable manual dataset namespace. `ManualBackupControls` handles setup, change, reset and original-password prompts, including recovery when the saved credential is inaccessible. Custom screens can use `decodeForRestore` to make the same decisions. The host keeps its format, document picker, backup-ready actions, schema validation and transactional restore confirmation. [Manual backup examples](MANUAL-BACKUPS.md)
