# Upgrading an existing Android backup implementation

For a new app, skip this guide. For an existing app, preserve application ID, signing lineage, Dropbox registration, data format, folder, filename conventions and stable logical fingerprints. Retire the old scheduler before activating the new one. Do not run two backup engines on the same dataset concurrently.

Use the optional LegacyStorageMapping and LegacyCredentialMapping only for compatible storage formats. Map the old preference name, value key, Keystore alias, settings/ownership preferences, preferred time and obsolete WorkManager names. See the declarations in [LegacyStorage.kt](../dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/LegacyStorage.kt). Map only fields whose meaning and encoding you have verified.

Pass the mapping to initialize; verify account binding, settings, schedule, fingerprint, known receipts and old worker cancellation on an actual signed upgrade. Keep legacy preferences for rollback until a safe migration window has ended. Resolve old pending upload receipts before switching engines; incompatible receipts must not be silently interpreted as owned.

Keep the original codec and validate legacy payloads. Use previousNames when renaming the backup convention. Changing directory selects a distinct dataset; changing app key or namespace may require authorization again. Do not enable managed-directory cleanup on an existing shared folder until the deletion boundary is confirmed.

Test upgrade, restart, reconnect, offline operations, restore, merge, existing backups and rollback on a separate profile. Back up local data before upgrade. A debug build with a different signature cannot validate an in-place production migration.
