# Changelog

## 1.6.3

- Reconcile missing or stale automatic backup work at startup, foreground resume, network eligibility and authorization changes without requiring the backup screen. Preserve valid work, retry backoff, cancellation and the next preferred backup time; coalesce missed schedule windows.
- Treat a newly selected default network as ineligible until Android reports its blocked status on API 29 and newer. Recover stale waiting state from the persisted WorkManager attempt so controls become available again after completion.
- Show finishing download or upload after the last byte while the provider response is pending; report success only after verification. Bound stalled transfer recovery without duplicate uploads.
- Expand regression coverage for background and foreground recovery, notifications, network handoffs, real panel controls, and the Dropbox SDK transport. No intentional public API or backup-format change.

## 1.6.2

- Finish Android backup notifications when their owning operation completes, even if progress delivery is delayed or stopped. Distinguish verified uploads from checks that are already up to date.
- Clear orphaned transfer progress after a restart. Preserve dismissible results and waiting status, and limit Cancel actions to the original live transfer.
- Retire a recovered waiting notification when its original WorkManager retry ends, its schedule window closes, or its account or schedule is invalidated.
- Resume watching recovered waiting notifications after temporary WorkManager or storage failures. Dismissal stops the watcher.
- Apply the same retry policy to live waits, retry incomplete startup cleanup, and retire notices that can no longer be observed without changing their backup work.
- Retire waiting notices from an unauthorized host namespace even before startup discovers them, including legacy notices without WorkManager retry metadata.
- Clear foreground progress when Android stops or times out a backup service. Preserve pending-upload recovery and a new transfer queued during service shutdown.

## 1.6.1

- Add opt-in `requireEncryptedRestore` to `DropboxSyncConfig` and `ManualBackupPasswordConfig`. The default still accepts raw, ARGZ and encrypted ARDS v1–v3 backups.
- Strict restores require authenticated ARDS v1, v2 or v3 on both byte-array and file-backed paths. Unencrypted or structurally invalid inputs use the existing invalid-backup errors. Historical passwords remain scoped to a single restore attempt.
- Keep write protection and compression independent of the restore policy. Preserve Dropbox upload verification, interrupted transfer recovery, and the existing destructive reset review and ownership checks.
- Require authenticated provenance for the exact prepared restore review at the strict engine's restore boundary. Reject permissively prepared or caller-constructed reviews with `INVALID_BACKUP` before applying data; reviews authenticated under strict policy remain valid across engine instances.
- Retain previously published configuration constructors, copy methods, Kotlin default-argument JVM entry points and `PreparedRestore` constructor/accessors.

## 1.6.0

- Prepare and restore offline manual backup files through `encodeFile` and `decodeFileForRestore`. Large record-based backups use bounded memory and verified private files. Allow temporary disk space for the snapshot, intermediate files and verified output.
- Keep existing raw, ARGZ and ARDS v1–v3 backups readable. Compression remains enabled by default. The file API caps legacy ARDS v1 at 64 MiB of stored data because that decoder authenticates the whole array at once.
- Bind guarded backup operations and historical-password retries to the original host authorization. Recheck that authorization when returning from I/O and before borrowing a prepared file. Retire a pending setup continuation when its original authorization expires, even if the password was saved successfully.
- Restore historical files with their original password while keeping the current saved credential. Keep manual and Dropbox credentials separate.
- Offer optional native biometric password reset for opted-in hosts. Proofs expire, are scoped to the current native request, and can authorize one accepted reset. Backgrounding or recreating the Activity closes an interrupted prompt.
- Match schedule and network dropdown menus to their controls. Keep the selected option visible and prevent disabled controls from opening a menu.

## 1.5.0 candidate

- Enable compression by default for new Dropbox and offline manual backups. Pass `compressionEnabled = false` to keep writing the earlier uncompressed formats. Existing backups remain readable.
- Add observable native backup operations with exact-ID cancellation and foreground Android execution for user-initiated transfers.
- Add reusable Material progress controls with an optional timeout, and localized progress notifications for active transfers.
- Keep encrypted Dropbox restore preview and confirmation separate, including when a transfer runs without an Activity.
- Add validated network policies, including metered-only, and cancellable scheduled retry notifications. Keep the same operation ID for a scheduled retry and preserve unconsumed restore reports across operations.
- Offer opt-in notification permission controls and configurable explanation text from Compose. Use Material dropdowns for backup frequency, weekday, and network policy.

## 1.4.1 candidate

- Discover and authenticate an existing Dropbox backup during first connection. Continue to a guarded restore review after unlock, including in OFF mode, while keeping restore confirmation explicit.
- Keep comparison reviews bound to the current Dropbox head during temporary password retries. Recover unresolved unlocks after screen recreation and keep synchronization retries separate from failed discovery.

- Treat unavailable document pickers and denied or revoked file access as recoverable storage errors in manual backup controls. The sample keeps the backup available for another save attempt.
- Offer an original-password retry when a manual backup has valid public framing and the saved credential cannot be read. The retry works offline and leaves the stored credential and backup file intact.
- Add `ManualBackupPasswordManager.decodeForRestore` and `ManualBackupRestoreResult` for custom restore screens. Keep the 1.4.0 `decode` API and result meanings.
- Reject impossible compressed encrypted frame lengths before accessing the credential vault. Keep raw, ARGZ and ARDS v1–v3 compatibility and verify encrypted content before passing bytes to the host.

## 1.4.0 candidate

- Try the current saved Dropbox password when previewing encrypted history. Accept one-time passwords for historical backups while preserving current credentials and scheduling.
- Add opt-in offline Keystore-backed manual password management, bounded encode and decode APIs, and reusable English, Tamil and Sanskrit Compose controls.
- Demonstrate manual document export, sharing and explicit restore preview in the sample. Preserve raw, ARGZ and ARDS v1–v3 compatibility.

## 1.3.0 candidate

- Add opt-in GZIP for new native backups, with automatic reading of raw, ARGZ and ARDS v1, v2 and v3 files. Default writes keep the prior format.
- Add independent stored and decoded limits, size allowances and a disk-backed compression path. Keep fingerprints based on application data and resume prepared uploads using their recorded bytes.
- Add compression-capable manual APIs, a shared protocol specification and independent Node Web Crypto fixtures for later browser integration.

## 1.2.1

- Replace the experimental Material3 schedule selector that crashed with newer host runtimes. Gate advanced settings on password setup or unlock when protection is enabled.
- Reopen setup on every explicit Sync now attempt after dismissal. Continue the requested operation after unlock and keep restore or conflict decisions explicit.
- Show blocking, theme-based password progress with a reduced-motion fallback.
- Add confirmed, resumable forgotten-password reset with revision-conditional deletion and a verified encrypted recovery point when local data exists.

## 1.2.0 candidate

- Screen complete repeated passwords, decorated sequences, and optional host terms. Switch an open setup dialog to legacy-password unlock when the latest backup becomes encrypted.

- Add optional creation and rotation rules with structured results and offline weak-password screening. Legacy passwords remain usable to unlock and restore ARDS v1 and v2 backups.
- Preserve existing initialization and Compose dialog overloads. Add a separate unlock API and expose ARDS v1 stored-size overhead to Android consumers.
- Show live localized password rules and accessible completion states. Group the backup action buttons and use Material exposed dropdowns for schedule and network selection.
- Resize password dialogs above the software keyboard and scroll the focused field into view.
- Pause all backup uploads before password setup, show a setup action, and prompt once after manual sync while leaving restore available.
- Ignore saved size and retention overrides when the host disables user mutation. Guard retained plaintext sessions when a host upgrades to mandatory encryption.

## 1.1.0 candidate

- Add a disk-backed adapter and chunked Dropbox uploads alongside the existing ByteArray interface.
- Treat missing and nonpositive size limits as unlimited at the application level.
- Add opt-in persisted size and retention preferences, transfer progress, and private prepared snapshots.
- Add ARDS v2 segmented encryption for large file-adapter backups and retain ARDS v1 support. Verify the version 2 Unicode fixture using Web Crypto and the JVM reader.
- Persist upload-session state and the exact stored payload for large file uploads. Validate recovered uploads before releasing the local payload.
- Remove fixed Dropbox listing caps and detect repeated cursors and inconsistent duplicate metadata.
- Persist prepared-snapshot upload revision and verification time through the optional adapter observer.
- Verify a synthetic 256 MiB encrypted upload and restore with a 96 MiB JVM heap, and test upload offset recovery and listings above 10,000 entries. See [the test report](documentation/TEST-REPORT.md) for device and live-provider coverage.

## 1.0.1

- Fix daily and weekly schedule changes and clock/timezone rescheduling by updating the existing WorkManager periodic request with its next-run override rather than cancelling and replacing it.
- Await scheduling operations so failures are reported; ignore obsolete workers after automatic backup is turned off or switched to manual mode.
- Add Android regression tests for schedule changes, network policy changes, cancellation and no unintended sync.

## 1.0.0

- Independent Kotlin Android Dropbox facade and optional Material 3 UI.
- OAuth PKCE, account-scoped secure state, revision/hash verification, explicit restore and conflict handling, pending upload recovery.
- Manual/daily/weekly/off, configurable network, local time and day.
- Optional managed directory, custom file naming and size limit; unlimited by default, fixed-name single backup, configurable newest-N retention with safe opt-in directory scope.
- Optional password-protected backups and rotation, configurable minimum password length.
- Host locale following with English, Tamil and Sanskrit; developer-configurable fallback.
- Localized review and error messages, expandable backup list, explicit backup-selection confirmation, stale-list protection, standard sync icons and accessible weekday selection.
- Retention only after a verified new upload; preserve backups tied at the cutoff timestamp.
- Synthetic notes sample, fake transport, JVM/Android tests and Maven Central/JitPack publishing setup.

Publication and latest CI verification pending.
