# Android facade API

## Encrypted-only restore in 1.6.1

`DropboxSyncConfig.requireEncryptedRestore` and `ManualBackupPasswordConfig.requireEncryptedRestore` default to `false`. Enable this option per dataset to reject raw and unencrypted ARGZ restores and require authenticated ARDS v1–v3 on both byte-array and file-backed paths. The option does not enable encryption for new writes; also set the corresponding write-protection option when both are required. Use `withEncryptedRestoreRequired(true)` to opt in on an existing configuration (including Java callers).

A strict `BackupEngine.restore(prepared, mode)` accepts only the exact review authenticated under the strict policy. Passing a permissive or caller-constructed review fails with `INVALID_BACKUP` before data is applied. A strict review can be passed between strict engine instances in the same process; the existing remote revision, local fingerprint and authorization guards still apply. Create a new strict preview rather than reconstructing a review from its fields. [Configuration](CONFIGURATION.md#encrypted-only-restores) · [Manual backup policy](MANUAL-BACKUPS.md#encrypted-only-restore)

## Background operations in 1.5.0

Use an operation handle for work that should survive Activity or WebView recreation. Existing suspend methods keep caller cancellation. See the [operation API, notification settings and Android execution limits](BACKGROUND-OPERATIONS.md).

## First-connection review

The Compose panel checks the active Dropbox account without uploading. If the comparison needs an original password, its unlock prompt is scoped to the connection and cloud revision. A successful standalone unlock continues with a fresh comparison and prepares a guarded restore ticket. OFF mode allows this review and explicit restore while keeping backup transfers disabled. Hosts with custom UI can use the additive `connectionGeneration`, `backupRequiringPassword`, and revision-bound `unlockBackupPassword(password, expected)` APIs. Temporary passwords for history continue to use `previewRestore(file, password)`.

For a review reached through comparison, use `previewCurrentRestore(file)` with the saved credential or retry with `previewCurrentRestore(file, password)`. The comparison must still refer to the current reviewable head. If the head changes, run a fresh comparison and ask for confirmation on a new ticket. The caller owns the temporary password buffer and should clear it in `finally`. Deliberately dismissing the automatic unlock suppresses the same revision's popup for the connection. Recreating the screen during unresolved unlock leaves the prompt recoverable.

## Manual restore recovery in 1.4.1

`ManualBackupPasswordManager.decodeForRestore(bytes, password = null)` returns decoded bytes on success and authenticates encrypted backups before returning their contents. It returns a `PasswordPrompt` when the original password can be tried, or a typed `Failure` for other backup errors. The prompt distinguishes a missing password, an authentication failure that can also indicate tampering, and an inaccessible saved credential after public validation. Supply the original password to retry independently of the vault. The library leaves the credential intact. Existing `decode` callers still receive `STORAGE` for saved-credential access failures. [Integration example](MANUAL-BACKUPS.md#native-api)

## Restore authentication and manual password reuse in 1.4.0

`previewRestore(file)` and `previewRestore(file, null)` try the current account and dataset's saved password for a verified encrypted file. With the default permissive restore policy, plaintext and ARGZ previews bypass the password vault. Strict mode instead rejects them before credential retrieval. A historical password supplied to `previewRestore(file, password)` is used only for that operation. An incorrect password and damaged authenticated data share `INCORRECT_PASSWORD_OR_TAMPERED`. The existing restore ticket still requires a separate explicit confirmation.

The Android module exposes the offline `ManualBackupPasswordManager`. The Compose module exposes `ManualBackupControls` for the same manager. [Configuration and examples](MANUAL-BACKUPS.md)

## Backup compression since 1.3.0

`DropboxSyncConfig.compressionEnabled` defaults to `true`. Set it to `false` to keep writing uncompressed backups. Use `maxDecodedBackupBytes` for the original application-byte limit and `maxBackupBytes` for the stored-file limit. Manual, forced and scheduled Dropbox requests, native rotation and password-reset recovery use the same setting. A prepared upload keeps its exact bytes and verification metadata across retries. Restore detects the stored format independently of the write option. [Configuration and sizing](CONFIGURATION.md#compressed-backups-with-a-20-mib-logical-limit) · [Manual file APIs](ENCRYPTION.md#manual-backups)

## Password policy in 1.2.0

Use `DropboxSync.initializeWithPasswordPolicy(context, config, adapter, passwordPolicy, preferencePolicy = …)` for a per-instance creation policy. `initialize` and `initializeWithPreferences` remain available. `validateNewBackupPassword(CharArray)` gives a `PasswordValidation` with the code-point count and a set of `PasswordRule` failures. `PasswordPolicy.validate` in `sync-core` provides the same validation outside Android. Callers own submitted arrays and should clear them in `finally`.

An overload of `initializeWithPasswordPolicy` accepts a `weakPasswordTerms` set. `PasswordPolicy.validate` and `DropboxPasswordDialog` also expose overloads for host terms. Use `createBackupPassword` for setup screens. When the latest remote backup is already encrypted, it returns `PASSWORD_REQUIRED` so the host can switch to `unlockBackupPassword` and authenticate the original password.

`setBackupPassword` requires matching confirmation. It applies policy to creation and verifies the actual password when adopting a pre-existing encrypted backup. `unlockBackupPassword(CharArray)` only adopts a password after verifying the existing encrypted head. `changeBackupPassword` authenticates the old password separately from new-password validation. `SyncError.PASSWORD_POLICY` remains the native failure code for invalid password input or confirmation. `DropboxSync.ARDS_V1_OVERHEAD_BYTES` exposes the v1 size overhead for ByteArray hosts.

## Forgotten-password reset in 1.2.1

Use the original password to unlock and restore whenever available. A reset
irreversibly removes the reviewed backups. The Compose panel can present the
review, warning, password policy, confirmation, and progress. Custom hosts can
use the same operation:

1. Call `reviewPasswordReset()` with a verified account and password protection
   enabled. Display the returned `accountName`, exact `files`, and whether
   local data will produce a recovery copy. Require explicit consent after
   explaining permanent loss of the reviewed contents.
2. Pass the exact review, new password and confirmation to
   `confirmPasswordReset(review, password, confirmation)`. Clear the caller's
   password arrays in `finally`. The library applies its configured policy and
   host weak-password terms. Reviews are in-memory and bound to the current
   verified session.
3. If a confirmed reset pauses, observe `passwordResetPending`. The operation
   records exact intended mutations and retains the new password in the device
   vault. Call `resumePasswordReset()` to retry. On `REMOTE_CHANGED`, obtain
   a new review and explicitly confirm it with `confirmPasswordReset(review)`.
   If the recovery revision changed, the renewed review uses a new recovery
   path. Further deletion requires the renewed consent and, when local data
   exists, verification of the new copy.

The reset respects the managed directory, filename identity, and retention
ownership scope. `OWNED_ONLY` requires exact receipts. In
`MANAGED_DIRECTORY`, eligible matching files can include backup history from
another device. Keep hand-managed archives outside that directory. An
empty-device reset requires that the matching history can be removed within the
configured scope. With local data, a fresh encrypted copy is verified before
any deletion. Even in fixed-filename mode, the reset first writes a distinct
managed recovery file. A subsequent ordinary sync can restore the fixed name.

A genuinely empty managed listing can be reset. If the device also has no
data, the validated new password is saved for future backups. If the device
has data, reset creates and verifies an encrypted copy. A nonempty listing
needs at least one eligible file to start a reset. Reset clears conflict
markers only for verified removals. Markers for
retained files, reused paths, and unresolved uploads remain available for
normal conflict review.

Ordinary sync, queued work, restore changes and password rotation are blocked
on the connected device while its reset is pending. Resolve or explicitly
abandon a pending upload before starting a reset. Account binding, schedule,
network preferences and local application data are kept. Dropbox revision
conditions protect each mutation individually. Other devices can still make
changes, so the library checks the listing before each deletion and pauses if
the reviewed set changes.

The built-in Android provider checks the protection marker on the immutable retained payload before a protected resume. If you supply a recoverable file provider, implement `ProtectedFileBackupRecovery.resumeProtected` to verify the retained hash and invoke the supplied protection check before sending bytes. A provider that implements only `RecoverableFileBackupRemote` cannot resume an upload while the host requires encryption. Already committed uploads still go through receipt verification.

Import `com.actionanand.ar.dropboxsync.*`. Initialize `DropboxSync<T>` once per stable storage namespace from Application.onCreate. Register the same adapter for background work.

The 1.1.0 candidate adds `initializeWithPreferences`, `backupPreferences`, `setBackupSizeLimit`, `setBackupRetention`, `transferProgress` and `cancelActiveTransfer`. A headless host can pair `FileBackupDataAdapter` with `PreparedSnapshotStore` and delegate `BackupUploadObserver` to `uploadObserver()`. Read the verified and pending source revisions with `uploadStatus()`. See [the integration example](FILE-BACKUPS.md).

| Operation | Purpose |
| --- | --- |
| initialize(context, config, adapter, ...) | Register the process-scoped instance; optional legacy mapping, previous naming and test provider |
| state | StateFlow of connection, schedule, busy/stage, backups, change, restore, password, timestamps and diagnostics |
| connect(activity) | Start OAuth from a user action |
| finishAuthorization() | Handle pending OAuth on Activity resume |
| refreshConnection() | Verify a saved session |
| disconnect() | Invalidate work/session, best-effort revoke, clear local credentials; does not delete data |
| setEnabled(enabled) | Persist feature switch and adjust work |
| setSchedule(schedule) | Persist frequency, preferred time/day and network |
| cancelPendingWork() | Cancel instance work |
| checkForChanges() | Read-only comparison |
| listBackups() | Read-only metadata, newest first; failed refresh marks the previous list stale |
| syncNow() | Safe comparison-based sync |
| manualBackup() | Force new backup only when comparison permits |
| enqueueSync() | Durable WorkManager request |
| keepLocal(conflict) | Explicit conflict resolution using current reviewed ticket |
| previewRestore(file, password) | Validate/decode and return an in-memory restore ticket |
| restore(ticket, mode) | Apply explicit MERGE or REPLACE transaction |
| dismissRestore(ticket) | Clear exact prepared ticket without data changes |
| claimAutomaticRestoreOffer(file) | UI-only one-time offer marker for empty-device restore |
| setBackupPassword(password, confirmation) | Set/adopt a password |
| changeBackupPassword(old, next, confirmation) | Rotate with durable receipt verification |
| abandonPendingUpload() | Explicitly abandon ambiguous pending receipt after review, without deleting files |

Operations are suspending unless initialization, state access, cancellation or the UI offer marker. Call from coroutines; the facade handles I/O. Do not block the main thread.

## Results and conflict handling

```kotlin
when (val result = sync.syncNow()) {
    is SyncResult.Success -> {
        val outcome = result.value
        when (outcome.check.decision) {
            SyncDecision.CURRENT -> { /* verified current */ }
            SyncDecision.UPLOAD -> { /* local changes still pending */ }
            SyncDecision.RESTORE_AVAILABLE -> { /* offer review */ }
            SyncDecision.CONFLICT -> { /* offer explicit resolution */ }
        }
        // cleanupWarning may coexist with a successful backup.
    }
    is SyncResult.Failure -> {
        // Map result.error to a localized message. Respect retryAfterMillis.
    }
}
```

A successful result does not always mean an upload happened. Show timestamps from state rather than fabricating success. A cleanup warning means retention is incomplete, not that the already-verified backup failed. No-change sync never prunes; cleanup can retry after a fresh verified upload. The state backupListStale flag distinguishes cached entries from a successful metadata refresh.

For a restore, select an exact BackupFile from listBackups or the current comparison. Call previewRestore, display its summary/details and allowed modes, then restore with the returned ticket only after consent. Tickets bind to the session, remote listing and local fingerprint; do not serialize them. On LOCAL_CHANGED or REMOTE_CHANGED, obtain a fresh preview. On PASSWORD_REQUIRED ask for the original backup password and retry preview. Clear password CharArrays after use, including on failure. A local restore does not automatically upload data; follow with an explicit sync if desired.

For keep-local, use the ConflictTicket from the current ChangeCheck and pass it to keepLocal after confirmation. Never fabricate a ticket or treat a conflict as an ordinary upload.

## Error handling

Use typed SyncError values internally; never display enum names, stack traces, paths, tokens or raw provider responses. Network/rate limits can be retried with backoff. Authorization errors require reconnecting; permission and quota failures need user action. Invalid, oversized or unsupported encrypted files must not be treated as empty. Pending uploads require reconciliation; abandonment is explicit. Storage errors require retry or repair. Session changes/cancellation invalidate in-flight review.

Use the optional Compose panel's label/errorLabel hooks for host-specific messages. A null errorLabel result falls back to the library translation. The host owns adapter-generated preview and completion text.
