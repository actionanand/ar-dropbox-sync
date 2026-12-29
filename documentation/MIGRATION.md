# Upgrading an existing Android backup implementation

## Upgrading to 1.6.1

Upgrade the Android and optional Compose modules together; core and crypto resolve transitively. Existing 1.6.0 consumers can keep their existing configuration and restore behavior. The new `requireEncryptedRestore` setting defaults to `false`; enable it only for datasets that must restore authenticated ARDS v1–v3 backups. Use `withEncryptedRestoreRequired(true)` on an existing configuration or the Kotlin named option. Strict restores reject plaintext and unencrypted ARGZ, even when their filenames match the configured extension. Existing encrypted backups continue to require their original password.

To enforce encrypted-only backups in both directions, enable the corresponding write-protection setting as well. Turning on strict restore does not rewrite or delete earlier backups. Decide how users will migrate or retire any plaintext history before enabling strict mode. Generate a fresh strict restore review rather than transferring a review prepared with the permissive policy. [Configuration](CONFIGURATION.md#encrypted-only-restores) · [Manual backups](MANUAL-BACKUPS.md#encrypted-only-restore) · [Validation history](TEST-REPORT.md#161-restore-review-provenance)

## Upgrading to 1.5.0

New Dropbox and offline manual backups default to compression. Existing consumers that omit `compressionEnabled` get the new default, including consumers compiled against 1.4.1. Existing explicit `compressionEnabled = false` settings continue to write uncompressed files. Set that value in your cloud or manual configuration if older readers depend on uncompressed writes.

Restore still recognizes raw files, ARGZ and ARDS v1–v3. Changing the write flag alone leaves unchanged snapshots and backup history in place. A prepared upload retains its original bytes when it resumes. [Format support](BACKUP-PROTOCOL.md)

`BackupNetwork.METERED` is appended after the three existing values. Persisted schedule names continue to work. An exhaustive source `when` over `BackupNetwork` needs the new branch when recompiled. Code compiled against an earlier release should avoid receiving `METERED` until its network switch is updated. Custom operation observers should also handle `INTERRUPTED` and `DISCOVERY`. The default `CONNECTED` policy now requires Android-validated internet. Notification permission remains host-managed by default. Protected hosts should invalidate prepared reviews on lock, logout, PIN change, or dataset replacement. [Background integration](BACKGROUND-OPERATIONS.md)

## Upgrading to the 1.3.0 candidate

The write option defaults to false. Existing raw and ARDS v1/v2 backups remain readable. Opting in affects new backups. It does not rewrite history or trigger a backup of unchanged data. A retained upload resumes with its recorded bytes. Existing application schemas, naming mappings, credentials and schedules continue to apply.

Upgrade readers before opting into compressed writes. Restore detection still runs if a later build turns the flag off. Older native or Angular readers require a supported uncompressed export. See the [format specification](BACKUP-PROTOCOL.md).

## Upgrading to 1.2.1

Keep the current application ID, Dropbox app key, storage namespace, backup
directory and filename identity. The update reuses existing Dropbox credentials,
preferences, password vault and ARDS backups. The original backup password still
unlocks existing data regardless of the current creation policy.

The advanced schedule and network dialog is disabled until password setup or
unlock when protection is required. Explicit Sync now remains the setup entry
point in active backup modes. The saved schedule stays in place during setup.
Forgotten-password reset runs only after explicit confirmation. Finish a confirmed
reset with 1.2.1 before downgrading to a library version that does not recognize
its journal. See [forgotten-password reset](API.md#forgotten-password-reset-in-121).

## LocalTell 1.2.0 candidate

Build the feature branch with `-ParDropboxSyncMaven=<isolated-Central-repository>` to select the packaged 1.2.0 integration. Ordinary builds continue to resolve public 1.1.0 and retain its release encryption behavior. After verifying public Central availability, promote the 1.2.0 source set and dependency together. Release builds against 1.2.0 require Dropbox password protection. Debug builds use separate folders. Add `-PlocaltellDropboxTestEncryption=true` to exercise the isolated encrypted debug variant.

The encrypted production variant uses the original managed folder and `.bklt` codec with a 20 MiB plaintext limit plus ARDS v1 overhead. Retention is three eligible files, and every variant uses developer-controlled size and retention. A connected user can set a password for new encrypted backups or unlock the latest encrypted backup with its original password. Plaintext backups remain explicitly restorable. A pending plaintext session must be explicitly abandoned before a new encrypted upload is attempted. Account credentials and scheduling use the existing storage namespace.

File-adapter deployments that write large encrypted backups should upgrade all readers before relying on ARDS v2 archives. Existing ARDS v1 backups remain readable. Keep a compatible reader available when testing a rollback. See [the backup protocol](BACKUP-PROTOCOL.md).

For an upgrade check, install the candidate over a synthetic prior installation with the same signing key and application ID. Verify preserved places and custom names, old plaintext and protected restores, account connection, the first-run restore prompt on a separate installation, and retention using an isolated Dropbox directory. Check the three host languages, conflict review, and schedule recovery after timezone changes and reboot.

For a new app, skip this guide. For an existing app, preserve application ID, signing lineage, Dropbox registration, data format, folder, filename conventions and stable logical fingerprints. Retire the old scheduler before activating the new one. Do not run two backup engines on the same dataset concurrently.

Use the optional LegacyStorageMapping and LegacyCredentialMapping only for compatible storage formats. Map the old preference name, value key, Keystore alias, settings/ownership preferences, preferred time and obsolete WorkManager names. See the declarations in [LegacyStorage.kt](../dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/LegacyStorage.kt). Map only fields whose meaning and encoding you have verified.

Pass the mapping to initialize; verify account binding, settings, schedule, fingerprint, known receipts and old worker cancellation on an actual signed upgrade. Keep legacy preferences for rollback until a safe migration window has ended. Resolve old pending upload receipts before switching engines; incompatible receipts must not be silently interpreted as owned.

Keep the original codec and validate legacy payloads. Use previousNames when renaming the backup convention. Changing directory selects a distinct dataset; changing app key or namespace may require authorization again. Do not enable managed-directory cleanup on an existing shared folder until the deletion boundary is confirmed.

Test upgrade, restart, reconnect, offline operations, restore, merge, existing backups and rollback on a separate profile. Back up local data before upgrade. A debug build with a different signature cannot validate an in-place production migration.
