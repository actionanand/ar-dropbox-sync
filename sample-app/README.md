# Sample: Notes

A small Android application demonstrating a real BackupDataAdapter<List<String>>, the optional Compose panel and a custom headless UI. This is synthetic example data, not a production note-taking app.

## Run without Dropbox

From the repository root:

```sh
bash gradlew :sample-app:installDebug
```

Open the sample on a device/emulator. Add notes, connect the demonstration provider, select a backup mode, sync, list and restore. Simulate a remote change to exercise conflict review. The keyless sample stores fake remote backups on the same device; it does not contact Dropbox. Its advanced demo profile enables password protection with a minimum of 12 characters and count 5; these are sample settings, not library defaults.

## Manual backup demonstration

Open **Manual backups** with or without a Dropbox connection. **Create manual backup** offers password setup on the first run. After setup the sample produces a compressed encrypted file and offers **Save backup file** through the document picker. A saved file can be shared. Later exports use the stored manual password. Change or reset it from the same controls. Earlier files keep their original passwords.

**Open manual backup** tries the saved password on encrypted files and prompts for a one-time password when needed. Review the decoded notes before selecting **Replace notes**. The sample checks that the notes are still at the reviewed revision before replacing them. [Manual backup API](../documentation/MANUAL-BACKUPS.md)

## Run with your own Dropbox App Key

Create a separate test Dropbox registration using [Dropbox setup](../documentation/DROPBOX-SETUP.md). On Linux/WSL:

```sh
export DROPBOX_APP_KEY=YOUR_PUBLIC_APP_KEY
bash gradlew :sample-app:installDebug
# Optional encrypted profile:
bash gradlew :sample-app:installDebug -PsampleEncryption=true
```

On Windows PowerShell set $env:DROPBOX_APP_KEY and use .\gradlew.bat. The keyless transport is disabled when the key is configured. The basic live profile uses the library defaults; the encrypted profile uses a dedicated test folder. Use only synthetic data and a test account.

## Source tour

- [NotesApplication.kt](src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesApplication.kt): initialization and adapter.
- [NotesActivity.kt](src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesActivity.kt): OAuth lifecycle, reusable and custom UI.
- [SampleRemote.kt](src/main/kotlin/com/actionanand/ar/dropboxsync/sample/SampleRemote.kt): fake provider (does not model every Dropbox API behaviour).
- [Instrumentation tests](src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DemoSyncTest.kt): synthetic integration coverage.

Run bash gradlew :sample-app:connectedDebugAndroidTest with an emulator or device. See the [integration guide](../documentation/INTEGRATION-GUIDE.md) before implementing a real database adapter.
