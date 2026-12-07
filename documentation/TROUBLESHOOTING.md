# Troubleshooting

| Symptom | What to check |
| --- | --- |
| Cannot connect | App key, App Folder registration, required scopes, merged manifest scheme db-<appKey>, callback exported activity, onResume finishAuthorization |
| Folder missing | Managed directory is created on actual upload, not when both datasets are empty |
| Empty device sees backup | Expected; review and explicitly restore; no automatic upload of empty data |
| Conflict on nonempty device | Review the current cloud backup, merge/restore if allowed, or explicitly keep local |
| Restore rejected after preview | Local data or Dropbox listing changed; reopen the preview |
| Password required | Enter original password for that file; password rotation does not decrypt older backups automatically |
| More than N backups | Check positive count, retentionEnabled, scope, dedicated folder, names, validation, encryption mode, unresolved conflict and cleanup warning |
| Backup list stale | Use Refresh backups or hide and reopen the list; failed refreshes preserve the previous list with a stale warning |
| Wi-Fi only not syncing | Confirm active Wi-Fi transport and Android network policy |
| Scheduled time missed | Android may defer WorkManager; check mode, network, battery and reboot handling |
| Unsupported language | Uses developer defaultLanguage; host must update its resource configuration |
| Dependency unresolved | Confirm artifact/version actually published, selected repository, Google/Maven Central, and matching Kotlin metadata |
| Duplicate classes | Do not mix JitPack and Central groups or source composite plus published modules |
| Callback interrupted by process death | Start a fresh authorization if SDK PKCE state is lost |

## Retention verification

Use a separate test Dropbox account and a dedicated directory. Create five valid snapshots and confirm an unchanged sync deletes none. Change local data (or explicitly create a backup), sync with count three, and confirm the latest three remain both in the list and actual Dropbox folder, allowing ties at the cutoff. Repeat with a fresh installation. Verify that manually exported files outside the folder are unchanged. If a protected backup remains, inspect it before any manual deletion. Never turn off validation or delete arbitrary files to reach a numeric limit.

## Report a bug

Include library version, Android API level, reproducible steps with synthetic data, backup mode/network, scope, whether encryption is active, and sanitized typed error/stage. Do not include raw credentials, passwords, authorization URLs, personal backup content or account IDs. For vulnerabilities use [SECURITY.md](../SECURITY.md).
