# Dropbox setup

Create a scoped Dropbox app in the App Console with **App Folder** access. Grant `account_info.read`, `files.metadata.read`, `files.content.read`, and `files.content.write`. Each host app should have its own registration. The Android client uses OAuth PKCE and requires only the public App Key.

Resolution in the [sample build](../sample-app/build.gradle.kts) is environment variable `DROPBOX_APP_KEY`, Gradle property `dropboxAppKey`, then the `directAppKey` fallback. The same validated value populates `BuildConfig.DROPBOX_APP_KEY` and the `dropboxCallbackScheme` manifest placeholder. You can also set `appKey = "YOUR_DROPBOX_APP_KEY"` in configuration when the manifest declares its matching callback. Use this activity declaration in the host manifest.

```xml
<activity android:name="com.dropbox.core.android.AuthActivity"
    android:configChanges="orientation|keyboard"
    android:exported="true" android:launchMode="singleTask">
    <intent-filter>
        <action android:name="android.intent.action.VIEW"/>
        <category android:name="android.intent.category.DEFAULT"/>
        <category android:name="android.intent.category.BROWSABLE"/>
        <data android:scheme="${dropboxCallbackScheme}"/>
    </intent-filter>
    <intent-filter>
        <action android:name="android.intent.action.VIEW"/>
        <category android:name="android.intent.category.DEFAULT"/>
    </intent-filter>
</activity>
```

The placeholder resolves to `db-<appKey>` for live Dropbox. A custom redirect URI is outside the Dropbox Android SDK integration. Verify the scheme in your merged manifest if the callback fails. Wire `finishAuthorization()` into the launching Activity's resume callback. If the SDK loses in-flight PKCE state after process death, reconnect to start a fresh authorization.

Use an optional secret for a key-based sample build or separately authorized live verification.

```yaml
env:
  DROPBOX_APP_KEY: ${{ secrets.DROPBOX_APP_KEY }}
```

The keyless sample uses a local simulation. Never put a Dropbox App Secret, refresh token or authorization URL in Android source or logs.

To enable password workflows in the live sample, add `-PsampleEncryption=true` to its Gradle build. That advanced sample configuration uses a dedicated managed directory.

[Dropbox App Console](https://www.dropbox.com/developers/apps) · [Dropbox SDK](https://github.com/dropbox/dropbox-sdk-java)

Set `appFolderName` to the App Console folder name for display. The Dropbox API already scopes paths to the authorized App Folder: omit `managedDirectory` to store backups at that root or specify an optional relative subfolder. Do not prepend `/Apps/<name>` to the API path.

For automatic cleanup across devices, reserve a non-root subfolder exclusively for managed backups and set `retentionScope = RetentionScope.MANAGED_DIRECTORY` with a positive retention count. Manual exports outside that folder are not touched. Keep the default `OWNED_ONLY` policy when the folder is shared with manual files.


## Host Gradle wiring example

Use a single source for the public key and callback scheme in app/build.gradle.kts:

```kotlin
val dropboxKey = providers.environmentVariable("DROPBOX_APP_KEY")
    .orElse(providers.gradleProperty("dropboxAppKey"))
    .orElse("").get()
require(dropboxKey.matches(Regex("[a-z0-9]{15}")))

android {
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxKey\"")
        manifestPlaceholders["dropboxCallbackScheme"] = "db-$dropboxKey"
    }
}
```

Use the manifest declaration above, and verify INTERNET and ACCESS_NETWORK_STATE in the merged manifest. Supply the actual key through your build environment (not an App Secret). For debug/release variants sharing a key, callback routing may be ambiguous when both are installed. Prefer a separate test registration where possible. Reauthorize when scopes change. Review Dropbox's current production-app approval/limits before distributing a live app; the library cannot grant app registration approval.
