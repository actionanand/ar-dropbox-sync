# Offline manual backups

Depend on `io.github.actionanand.ar:dropbox-sync` for the Android API or `io.github.actionanand.ar:dropbox-sync-compose` for the Android API and themed controls. The JitPack equivalents use `com.github.actionanand.ar-dropbox-sync`. Use one distribution source and keep the modules at matching versions. The library supports Android API 26 and later. [Installation](INSTALLATION.md) · [Candidate artifact validation](PUBLISHING.md#local-validation)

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
        passwordPolicy = PasswordPolicy(minimumLength = 12, rejectWeakPasswords = true),
        weakPasswordTerms = setOf(appName),
    ),
)
```

Keep the dataset namespace stable across upgrades. The manager works offline independently of Dropbox initialization, OAuth, schedules and the Dropbox feature state. Compression defaults to `true`. Set `compressionEnabled = false` to write uncompressed files. With password protection disabled, new files use ARGZ when compression is on or raw bytes when it is off. Restore recognizes supported existing formats independently of both write flags. Set a stored limit that accommodates format overhead in addition to your logical limit. [Sizing examples](CONFIGURATION.md#compressed-backups-with-a-20-mib-logical-limit)

## Encrypted-only restore

Starting in 1.6.1, the manager can require authenticated ARDS v1, v2 or v3 input on both the byte and file APIs. Raw data and unencrypted ARGZ produce `ManualBackupError.INVALID_BACKUP` before the manager reads the credential vault. A supported encrypted backup can still prompt for its original password. A successful password retry leaves the saved credential unchanged.

```kotlin
val compatibleManual = ManualBackupPasswordConfig(
    datasetNamespace = "localtell",
    maxStoredBytes = 24L * 1024 * 1024,
    maxDecodedBytes = 20L * 1024 * 1024,
)
val strictManual = ManualBackupPasswordConfig(
    datasetNamespace = "cardnest",
    maxStoredBytes = 24L * 1024 * 1024,
    maxDecodedBytes = 20L * 1024 * 1024,
    passwordProtectionEnabled = true,
    requireEncryptedRestore = true,
)
```

Use both options when the dataset should only write and restore encrypted backups. The default accepts supported plaintext and ARGZ alongside encrypted archives. [Write and restore policy combinations](CONFIGURATION.md#encrypted-only-restores)

## Native API

Since 1.6.0 the library also supports [file-based offline export and restore](FILE-MANUAL-BACKUPS.md) and [optional guarded credential changes and native biometric reset](BIOMETRIC-RESET.md). Existing byte-array integrations can keep their current API.

The `encode(payload, authorization)` and `decodeForRestore(stored, password, authorization)` overloads check the original host generation during processing and throw `BackupAuthorizationRevoked` if it has expired. Keep the same token for historical password retries. Call `authorization.requireCurrent()` before delivery and recheck host authorization inside the eventual restore transaction. The existing overloads support callers without a host authorization coordinator.

- Use `passwordState()` to detect a usable configured credential or a typed storage failure. After collecting a new password and confirmation, call `setPassword(password, confirmation)` and resume the pending export once it succeeds.
- Use `encode(originalPayload)` to produce bytes for an existing save or share flow. Protected writes report `SETUP_REQUIRED` before setup and `STORAGE` if the vault cannot be read. They fail closed.
- Use `decodeForRestore(selectedFileBytes)` to read raw, ARGZ and ARDS v1, v2 or v3. A `PasswordPrompt` identifies when to offer the original password for the same file. An inaccessible saved credential has its own reason. Public framing and size checks run before opening the vault. Raw and ARGZ use no saved credential. A bad password or altered authenticated bytes can produce the same authentication failure.
- For a custom screen such as LocalTell, use `DropboxPasswordDialog` with `confirmPassword = false` for each restore prompt. Explain an inaccessible saved password using `ar_manual_saved_password_unavailable`. The original password may predate the current creation policy. Keep the selected file bytes for a retry and release them on cancellation or after a successful preview. The explicit password bypasses the vault and is used for that restore only.
- Existing `decode` callers retain the 1.4.0 result semantics, including `STORAGE` when opening the saved credential fails.
- Use `changePassword(current, new, confirmation)` to authenticate and replace the saved credential, or `resetPassword(new, confirmation, confirmed = true)` after the user explicitly agrees to reset it. The latter can recover an unreadable vault. Change and reset affect only future writes. Existing files still require their original passwords, and one-time restore passwords never become saved credentials.

```kotlin
import com.actionanand.ar.dropboxsync.ManualBackupRestoreResult

try {
    when (val result = manual.decodeForRestore(selectedFileBytes, oneTimePassword)) {
        is ManualBackupRestoreResult.Success -> try {
            prepareHostRestorePreview(result.value)
        } finally {
            result.value.fill(0)
        }
        is ManualBackupRestoreResult.PasswordPrompt -> askForOriginalPassword(result)
        is ManualBackupRestoreResult.Failure -> showManualBackupError(result.error)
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

The controls use the existing Material password dialog, policy rules, visibility and accessibility semantics in English, Tamil and Sanskrit. They offer a one-time original-password prompt when the vault is unavailable and release the selected file on dismissal. They own input arrays returned by the loading callbacks and transfer successful output arrays to the host. The sample shows how to use the Android document picker, provide a save and share flow and guard a replacement against notes changed since preview. [Notes sample](../sample-app/README.md)

If the picker is unavailable or the provider denies access, the controls show a storage error and allow another selection. A picker cancellation can return `null`. Coroutine cancellation propagates, and hosts that save to a provider asynchronously handle write failures in their save callback, as shown in the sample.

For guarded Compose actions, use the overload with `hostAuthorization`. It captures the token at the tap and uses it for document selection, password retries and any continuation after setup. A password saved before revocation stays committed. A retired backup must be started again. Pass `biometricPolicy = null` to guard actions independently of biometric reset. Host callbacks own their own document writes and final data transactions.

## Persistence and compatibility

The manager reuses `DeviceStore` Keystore AES-GCM protection inside the app's `noBackupFilesDir`. The application ID and manual dataset namespace derive a separate storage scope. Manual operations never open a Dropbox account credential, rotation or reset record. Passwords are excluded from portable backups and Android automatic backup. They survive reopening the app and ordinary upgrades on the same installation. After device transfer or Keystore invalidation, use the original password to restore old files and explicitly reset the credential to resume protected backup creation.

The manager serializes same-dataset operations on the device and uses a file lock across processes. A new credential is written to a private file, synced and atomically renamed over the old record. A reset uses another Keystore key slot so the old record stays usable until replacement succeeds. Both slots are confined to the manual dataset.

The existing 1.3.0 codecs and wire formats are used. Hosts that use raw crypto or Dropbox Sync alone can continue their existing integration. In 1.4.0 the Dropbox facade interprets a null restore password as permission to try the saved password. Explicit passwords still remain scoped to that restore.
