# Changelog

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
