# Changelog

## 1.1.0 candidate

- Add a disk-backed adapter and chunked Dropbox uploads alongside the existing ByteArray interface.
- Treat missing and nonpositive size limits as unlimited at the application level.
- Add opt-in persisted size and retention preferences, transfer progress, and private prepared snapshots.
- Document the shared backup protocol and add an independent ARDS v1 Unicode test vector. Encrypted backups retain the 64 MiB compatibility boundary.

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
