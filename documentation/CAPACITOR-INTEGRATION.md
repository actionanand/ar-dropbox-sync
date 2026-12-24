# Native Capacitor integration

An Android Capacitor plugin can use the `dropbox-sync` Maven module. The Compose module is optional. Register the host adapter and initialize `DropboxSync` in the Android application so it can service WorkManager without an active WebView.

For a Kotlin bridge, use a compiler that reads the published Kotlin 2.4 metadata. When using AGP's built-in Kotlin, align its Kotlin Gradle Plugin with the version in the installation guide. Java callers can use the same JVM APIs.

New native backups use compression by default in 1.5.0. Pass `compressionEnabled = false` when the host needs uncompressed output. Restore recognizes existing compressed and uncompressed files independently of this setting. [Migration](MIGRATION.md#upgrading-to-150)

1. In a plugin call from a visible, authorized user gesture, call `startSync()`, `startRestorePreview()`, or the applicable typed start method. Return the operation ID to JavaScript.
2. Forward the current value of `operationState` and subsequent updates. A recreated WebView should read the StateFlow again and attach to the existing ID. It should avoid issuing another start request just to recover UI state.
3. Call `cancelOperation(id)` for the exact operation selected by the user. Respect `canCancel`. A cancelled WebView listener does not cancel native work.
4. Preview and present restore confirmation separately. Recreate the review after a process restart. Keep temporary passwords out of bridge persistence, logs and saved state. Prefer native password entry for protected restores.
5. Use a `FileBackupDataAdapter` and prepared snapshot store for payloads that exceed the WebView's staging budget. Keep any snapshot and transaction grants scoped to the authorized host dataset.

For a PIN-protected host, keep the launcher and the bridge behind the regular host authorization gate and provide a thread-safe `isAuthorized` option. Interrupt on logout, lock, or dataset replacement. Enable background restoration only when the native adapter checks current authorization at transaction time. JavaScript suspension or WebView recreation alone does not revoke host authority.

See [background operation API](BACKGROUND-OPERATIONS.md) and [file-based backups](FILE-BACKUPS.md).
