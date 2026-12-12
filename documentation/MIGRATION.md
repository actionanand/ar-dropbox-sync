# Upgrading an existing Android backup implementation

On the LocalTell feature branch, pass `-ParDropboxSyncMaven=<isolated-repository-path>` to select the 1.1.0 candidate. The normal build keeps the existing dependency. The current adapter, Dropbox directory, filename conventions, credentials, scheduling and three-backup retention remain in place. LocalTell's 12 MiB payload limit is enforced by its own codec.

For isolated LocalTell preference checks, also pass `-PlocaltellDropboxTestEncryption=true` and install the debug variant. It selects LocalTell's existing isolated Dropbox test folder and exposes the retention and size controls. It starts with three backups and keeps a hard stored-size limit of 12 MiB plus the version 1 overhead. Use a test Dropbox registration and account to exercise the connected UI.

File-adapter deployments that write large encrypted backups should upgrade all readers before relying on ARDS v2 archives. Existing ARDS v1 backups remain readable. Keep a compatible reader available when testing a rollback. See [the backup protocol](BACKUP-PROTOCOL.md).

For an upgrade check, install the candidate over a synthetic prior installation with the same signing key and application ID. Verify preserved places and custom names, old plaintext and protected restores, account connection, the first-run restore prompt on a separate installation, and retention using an isolated Dropbox directory. Check the three host languages, conflict review, and schedule recovery after timezone changes and reboot.

For a new app, skip this guide. For an existing app, preserve application ID, signing lineage, Dropbox registration, data format, folder, filename conventions and stable logical fingerprints. Retire the old scheduler before activating the new one. Do not run two backup engines on the same dataset concurrently.

Use the optional LegacyStorageMapping and LegacyCredentialMapping only for compatible storage formats. Map the old preference name, value key, Keystore alias, settings/ownership preferences, preferred time and obsolete WorkManager names. See the declarations in [LegacyStorage.kt](../dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/LegacyStorage.kt). Map only fields whose meaning and encoding you have verified.

Pass the mapping to initialize; verify account binding, settings, schedule, fingerprint, known receipts and old worker cancellation on an actual signed upgrade. Keep legacy preferences for rollback until a safe migration window has ended. Resolve old pending upload receipts before switching engines; incompatible receipts must not be silently interpreted as owned.

Keep the original codec and validate legacy payloads. Use previousNames when renaming the backup convention. Changing directory selects a distinct dataset; changing app key or namespace may require authorization again. Do not enable managed-directory cleanup on an existing shared folder until the deletion boundary is confirmed.

Test upgrade, restart, reconnect, offline operations, restore, merge, existing backups and rollback on a separate profile. Back up local data before upgrade. A debug build with a different signature cannot validate an in-place production migration.
