# AR Dropbox Sync

Backup, restore, and synchronize application data with Dropbox from a Kotlin Android app. Your adapter owns the data format and the restore transaction. AR Dropbox Sync handles OAuth PKCE, immutable snapshots, conflict review, WorkManager scheduling, and optional password encryption.

The library is under development. Installation coordinates are proposed for the first release.

- [Integration guide](documentation/INTEGRATION-GUIDE.md)
- [Dropbox setup](documentation/DROPBOX-SETUP.md)
- [Configuration reference](documentation/CONFIGURATION.md)
- [Localization: English, Tamil, Sanskrit and adding languages](documentation/LOCALIZATION.md)
- [Migration guide](documentation/LOCAL-TELL-MIGRATION.md)
- [Publishing and artifact coordinates](documentation/PUBLISHING.md)
- [Validation results](documentation/TEST-REPORT.md)

## Use the library

Add `io.github.actionanand.ar:dropbox-sync:<version>` for the Android API. Add `io.github.actionanand.ar:dropbox-sync-compose:<version>` for optional Material 3 components. The minimum Android API is 26. The project uses JDK 17, Kotlin 2.4, and Android compile SDK 36.

Initialize in `Application.onCreate` with a host data adapter and the App Key used by your callback manifest.

```kotlin
val sync = DropboxSync.initialize(
    applicationContext,
    DropboxSyncConfig(appName = "Example Notes", appKey = BuildConfig.DROPBOX_APP_KEY),
    notesAdapter,
)
```

The sample uses synthetic notes and a device-local Dropbox simulation when the App Key is absent. It uses live Dropbox when you supply your own registered App Key.

## Build locally

Install JDK 17 and Android SDK Platform 36 with Build Tools 36.0.0. Set `JAVA_HOME` and `ANDROID_HOME` or point `local.properties` to the SDK.

Windows PowerShell

```powershell
.\gradlew.bat test lint assembleDebug assembleRelease
.\gradlew.bat :sample-app:connectedDebugAndroidTest
```

Linux or WSL2 with a Linux JDK and SDK

```sh
bash gradlew test lint assembleDebug assembleRelease
bash gradlew :sample-app:connectedDebugAndroidTest
```

Apache License 2.0. See [LICENSE](LICENSE) and the [extraction inventory](documentation/EXTRACTION-INVENTORY.md).
