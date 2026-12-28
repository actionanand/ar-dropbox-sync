# File-based manual backups

Use `ManualBackupPasswordManager.encodeFile` to prepare an offline export and `decodeFileForRestore` to verify and unpack a selected file. Both suspend functions take an app-readable, caller-owned local file and use the same configuration and Keystore-backed manual credential as the byte-array API. Password protection and compression default to on. Continue using your app's payload schema and file extension.

To require authenticated archives, set `ManualBackupPasswordConfig.requireEncryptedRestore` to `true`. The file API verifies ARDS framing and authenticates the file before providing a prepared handle. It rejects raw and unencrypted ARGZ input with `INVALID_BACKUP` and cleans up private staging. Historical encrypted archives still accept their original password through the existing retry flow. [Manual backup policy](MANUAL-BACKUPS.md#encrypted-only-restore)

Choose separate `maxDecodedBytes` and `maxStoredBytes` limits, and allow space for envelope and compression overhead. Private cache may temporarily hold a source snapshot, compression frame, output and validation scratch files. Pick limits that fit the supported devices. The host should finish writing the source snapshot before handing it to the library. The library checks for detectable changes while staging the source, rejects unsafe paths and never modifies the caller's file.

```kotlin
import com.actionanand.ar.dropboxsync.BackupAuthorization
import com.actionanand.ar.dropboxsync.ManualBackupFileResult
import com.actionanand.ar.dropboxsync.ManualBackupPasswordManager
import java.io.File

suspend fun prepareManualBackup(
    manager: ManualBackupPasswordManager,
    snapshot: File,
    authorization: BackupAuthorization?,
    receive: (ManualBackupFileResult) -> Unit,
) {
    receive(manager.encodeFile(snapshot, authorization))
}

suspend fun prepareManualRestore(
    manager: ManualBackupPasswordManager,
    selected: File,
    originalPassword: CharArray?,
    authorization: BackupAuthorization?,
    receive: (ManualBackupFileResult) -> Unit,
) {
    try {
        receive(manager.decodeFileForRestore(selected, originalPassword, authorization))
    } finally {
        originalPassword?.fill('\u0000')
    }
}

fun copyVerifiedBackup(ready: ManualBackupFileResult.Success, destination: java.io.OutputStream) {
    ready.prepared.use { prepared ->
        prepared.useFile { file -> file.inputStream().use { it.copyTo(destination) } }
    }
}
```

- On `Success`, the host owns the `PreparedManualBackup` handle. Keep it open while saving, sharing or validating a preview. Borrow its file only within `useFile` and close the handle on success, replacement, cancellation, route disposal or abandonment. Once closing starts, the handle rejects further borrows. If deletion fails, call `close()` again to retry cleanup. Run blocking provider I/O away from the main thread.
- On `PasswordPrompt`, keep the same caller-owned selected snapshot and its original authorization for a retry with the original password. A missing or unreadable saved credential is recoverable. A historical password is scoped to that attempt and never saved. `Failure` reports storage, unsupported format, size or another operation failure. The manager checks the original authorization after returning from I/O and before delivering any of these outcomes. Cancellation propagates as coroutine cancellation. `AuthorizationRevoked` requires a fresh host action.
- Authentication and container verification are distinct from application restore. Validate your payload, make a preview, keep it tied to the snapshot and dataset, and recheck your host authorization and local revision inside the confirmed application transaction.
- The `inputProgress` callback reports the bytes copied and total input bytes during staging. The `progress` callback reports preparation, compression, encryption or validation stages, which the host can display with an indeterminate indicator. The callbacks run during I/O. The suspend result supplies completion or failure. Cancellation and revocation discard staged output. File operations are interactive and process-local. The next staging session in a new process removes abandoned workspaces after checking their file leases.

New file-based writes use raw, ARGZ, or the existing record-based ARDS v2 or v3 formats. Record-based files and ARGZ use bounded buffers. The configured limits and available device storage still apply. ARDS permits up to 2³² − 1 data records of 1 MiB each plus the authentication terminator. In v3 the record limit applies to the compressed frame. Legacy ARDS v1 uses single-record authenticated decryption and the existing whole-array decoder. The file API limits this fallback to a stored size of 64 MiB, and v1 can still need substantial heap below that size. The byte-array API retains its existing limits and behavior.

## Android document providers and Capacitor

Use Android's Storage Access Framework in the foreground. Copy a selected content URI to private native staging with a byte limit while the grant is valid. Pass that local file to the manager. Write verified exports to the document provider only after selection, or share using a narrowly scoped FileProvider URI with a temporary read grant. Keep a shared copy until the receiver has finished with it. Treat denied, revoked, missing and unavailable provider access separately from password outcomes. A cancelled or failed provider write may leave a partial destination document, so use provider cleanup where permitted.

Host authorization is checked when `useFile` begins. For a long export, check the original token during copying and before completing the host's handoff. Android grants and streams already opened by a document provider or sharing recipient remain outside the library's authorization boundary.

A native Capacitor plugin can retain staging and prepared handles in a host-generation-scoped registry. Send JavaScript opaque operation references, stages and typed outcomes. Keep paths, grants, credential proofs and bulk data on the native side. Clear the registry when the WebView or dataset is replaced. The native file API has no WebView transport ceiling. A WebView-side export and staging limit still applies wherever your application uses that path.

### Angular native bridge handoff

1. Start each request in the native plugin and bind its registry entry to the current native host authorization and WebView session. A JavaScript operation reference is for lookup. The plugin checks the original native token before acting on it.
2. Stage an export from a native dataset adapter or append bounded, ordered chunks to a private file. Check the cumulative decoded byte limit before writing each chunk and finalize the source before encoding. For restore, copy the selected document URI to private staging under the stored byte limit. Keep that snapshot for an original-password retry.
3. Forward preparation byte counts and codec stages from the native callbacks. Return the typed outcome and retain the successful handle for native save, share or preview. Use the existing password and confirmation screens for interaction. The final restore still belongs to the host's schema, revision and transactional apply checks.
4. On a native biometric action, query the scope's availability using the host's existing preference. Launch the native prompt from the foreground Activity, retain its grant in the native registry, and submit the exact reviewed reset with the new password and confirmation. The Angular web build hides the action. On Android, render disabled availability states from native results.
5. Cancel the coroutine and retire its registry entries on dismissal, WebView replacement or host revocation. Close any unused biometric grant or prepared file. A document write or Dropbox reset that has already committed retains its actual outcome.

[Offline manual backup basics](MANUAL-BACKUPS.md) · [Host authorization and biometric reset](BIOMETRIC-RESET.md)
