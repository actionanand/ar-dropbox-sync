# Offline manual backups

Depend on `io.github.actionanand.ar:dropbox-sync:1.4.0` for the Android API or `io.github.actionanand.ar:dropbox-sync-compose:1.4.0` for the Android API and themed controls. The JitPack equivalents use `com.github.actionanand.ar-dropbox-sync`. Use one distribution source and keep the modules at matching versions. The library supports Android API 26 and later. [Installation](INSTALLATION.md) · [Candidate artifact validation](PUBLISHING.md#local-validation)

## Opt in

```kotlin
import com.actionanand.ar.dropboxsync.ManualBackupPasswordConfig
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager
import com.actionanand.ar.dropboxsync.PasswordPolicy

val manual = ManualBackupPasswordManager(
    context,
    ManualBackupPasswordConfig(
        datasetNamespace = "personal-data",
        maxStoredBytes = 24L * 1024 * 1024,
        maxDecodedBytes = 20L * 1024 * 1024,
        passwordProtectionEnabled = true,
        compressionEnabled = true,
        passwordPolicy = PasswordPolicy(minimumLength = 12, rejectWeakPasswords = true),
        weakPasswordTerms = setOf(appName),
    ),
)
```

Keep the dataset namespace stable across upgrades. The manager works offline independently of Dropbox initialization, OAuth, schedules and the Dropbox feature state. Creating one opts the dataset into password persistence. Use `passwordProtectionEnabled = false` for raw or ARGZ writes. Compression defaults to false, and restores recognize existing stored formats regardless of both write flags. Adopt a separate stored limit that accommodates format overhead while keeping your logical limit. [Sizing examples](CONFIGURATION.md#compressed-backups-with-a-20-mib-logical-limit)

## Native API

- Use `passwordState()` to detect a usable configured credential or a typed storage failure. After collecting a new password and confirmation, call `setPassword(password, confirmation)` and resume the pending export once it succeeds.
- Use `encode(originalPayload)` to produce bytes for an existing save or share flow. Protected writes report `SETUP_REQUIRED` before setup and `STORAGE` if the vault cannot be read. They fail closed.
- Use `decode(selectedFileBytes)` to read raw, ARGZ and ARDS v1, v2 or v3. For `PASSWORD_REQUIRED` or `INCORRECT_PASSWORD_OR_TAMPERED`, offer the file's original password and retry with `decode(selectedFileBytes, originalPassword)`. Validation, capacity, unsupported format and storage errors require their own handling. Storage failure can still permit an explicit restore with the original password. Authentication failure can mean an incorrect password or damaged encrypted data.
- Use `changePassword(current, new, confirmation)` to authenticate and replace the saved credential, or `resetPassword(new, confirmation, confirmed = true)` after the user explicitly agrees to reset it. The latter can recover an unreadable vault. Change and reset affect only future writes. Existing files still require their original passwords, and one-time restore passwords never become saved credentials.

```kotlin
import com.actionanand.ar.dropboxsync.ManualBackupResult

try {
    when (val result = manual.decode(selectedFileBytes, oneTimePassword)) {
        is ManualBackupResult.Success -> try {
            prepareHostRestorePreview(result.value)
        } finally {
            result.value.fill(0)
        }
        is ManualBackupResult.Failure -> showManualBackupError(result.error)
    }
} finally {
    oneTimePassword?.fill('\u0000')
}
```

The byte-array APIs leave caller inputs intact. Keep buffers available until each call finishes, clear caller-owned passwords and sensitive payloads afterward, and bound file-picker reads before allocation. The library clears the saved password buffers it loads. Decode authenticates and unpacks bytes. The host still validates its schema, presents a preview and applies any confirmed restore in its own transaction. Keep the existing file extension.

## Compose

```kotlin
import com.actionanand.ar.dropboxsync.compose.ManualBackupControls

ManualBackupControls(
    manager = manual,
    createPayload = { exportOriginalBytes() },
    onBackupReady = { openSaveOrShareFlow(it) },
    readBackup = { pickAndReadBoundedFileOrNull() },
    onRestoreDecoded = { previewValidatedPayload(it) },
)
```

The controls use the existing Material password dialog, policy rules, visibility and accessibility semantics in English, Tamil and Sanskrit. They own input arrays returned by the loading callbacks and transfer successful output arrays to the host. The sample shows how to use the Android document picker, provide a save and share flow and guard a replacement against notes changed since preview. [Notes sample](../sample-app/README.md)

## Persistence and compatibility

The manager reuses `DeviceStore` Keystore AES-GCM protection inside the app's `noBackupFilesDir`. The application ID and manual dataset namespace derive a separate storage scope. Manual operations never open a Dropbox account credential, rotation or reset record. Passwords are excluded from portable backups and Android automatic backup. They survive reopening the app and ordinary upgrades on the same installation. Device transfer or Keystore invalidation can require an explicit reset.

The manager serializes same-dataset operations on the device and uses a file lock across processes. A new credential is written to a private file, synced and atomically renamed over the old record. A reset uses another Keystore key slot so the old record stays usable until replacement succeeds. Both slots are confined to the manual dataset.

The existing 1.3.0 codecs and wire formats are used. Hosts that use raw crypto or Dropbox Sync alone can continue their existing integration. In 1.4.0 the Dropbox facade interprets a null restore password as permission to try the saved password. Explicit passwords still remain scoped to that restore.
