# Extraction inventory

Reference reviewed at LocalTell commit `6c96669`. The tracked tree has no project LICENSE or COPYING file. The geography notice covers separate material. Permission to redistribute LocalTell source under Apache 2.0 is unverified. The implementation in this repository is original. “Generalize” below describes a behavioral target. Source and test transplantation remain pending written permission and review of notices and contributor rights.

| Reference file | Responsibility and treatment | Reference test scenarios |
| --- | --- | --- |
| DropboxAuthorization.kt | PKCE result, refresh token and scope validation. Generalize the SDK flow. | DropboxAuthorizationTest |
| DropboxConnection.kt | Keystore vault, account verification, refresh and revoke. Generalize with application-scoped storage. | DropboxConnectionLifecycleTest, DropboxBackupStorageTest |
| DropboxBackupWorker.kt | Provider transport, scheduling entry point, orchestration. Split these responsibilities. | DropboxSchedulerWorkManagerTest |
| DropboxBackupSchedule.kt | Calendar windows and missed runs. Generalize scheduling without screen dependencies. | DropboxBackupScheduleTest |
| DropboxBackupState.kt | Preferences, baselines, status, conflicts and retry throttle. Generalize as account-scoped state. | DropboxBackupStorageTest |
| DropboxBackupSessionStore.kt | Credential-bound generations. Generalize authenticated worker binding. | DropboxBackupStorageTest |
| DropboxBackupOwnership.kt | Managed directory, receipt and ownership persistence. Generalize layout and scope deletion to verified records. | DropboxBackupStorageTest |
| DropboxBackupPolicy.kt | Comparison, snapshot identity, retention and frequency. Reimplement the decision rules. | DropboxBackupPolicyTest |
| DropboxBackupFolder.kt | Typed folder absence and concurrent creation. Generalize path configuration. | DropboxBackupFolderTest |
| DropboxBackupDiagnostics.kt | Error classification and sanitized diagnostics. Generalize to typed failure categories. | DropboxBackupDiagnosticsTest |
| DropboxDownloadLimit.kt | Preflight size and streaming cap. Generalize the limit. | DropboxDownloadLimitTest |
| DropboxRevisionDownload.kt | Revision-pinned download and integrity checks. Reimplement with bounded I/O. | DropboxRevisionDownloadTest |
| DropboxVerifiedUpload.kt | Add-only upload, pending receipts, verification and retention. Generalize the protocol. | DropboxVerifiedUploadTest |
| DropboxRemoteRestore.kt | Guarded remote restore and state checks. Move transactional application to adapter. | DropboxRemoteRestoreTest |
| DropboxBackupViewModel.kt | Maps worker and conflict state to app UI. Replace with observable library state. | DropboxBackupResourcesTest |
| CloudBackupFeature.kt | Build-time cloud capability and disablement. Use runtime configuration. | CloudBackupFeatureTest |
| AppBackupRepository.kt | App database transaction and merge/capacity rules. Remains host responsibility. | AppBackupTest |
| AppBackupCodec.kt | App serialization, framing and fingerprint. Remains adapter responsibility. | AppBackupTest |
| AppBackupData.kt | App backup models. Remains host responsibility. | AppBackupTest |
| AppBackupViewModel.kt | Local file and app-specific restore flows. Remains host responsibility. | AppBackupTest |
| BackupFileFormat.kt | Product filename and schema. Expose naming configuration. | BackupFileFormatTest |
| BackupDocumentIO.kt / BackupDocuments.kt | Local document I/O and Android file sharing. Host responsibility. | BackupDocumentIOTest |
| BackupSnapshots.kt / StrictBackupJson.kt | App schema validation and canonical data. Adapter responsibility. | BackupSnapshotsTest |
| BackupRestoreScreen.kt / DropboxScheduleSection.kt | App Compose settings and restore. Implement independent components with resources. | DropboxBackupResourcesTest |
| MainActivity.kt / LocalTellApplication.kt | Activity callback and process initialization. Document both integration points. | DropboxConnectionLifecycleTest |
| AndroidManifest.xml / backup_file_paths.xml | Dropbox redirect and app file sharing. Consumer declares SDK callback. Vault uses no-backup storage. | Callback and merged manifest checks |
| values/strings.xml / values-ta/strings.xml / values-sa/strings.xml | Localized app UI. Supply independent strings and customization. | DropboxBackupResourcesTest |
| app/build.gradle.kts / gradle/libs.versions.toml / android-sdk.properties | SDK, App Key wiring and Android toolchain. Supply independent build. | Independent, keyless build |
| app/proguard-rules.pro | Host-specific rules. Verify an independently minified sample. | Release assembly |
| android-build.yml / android-feature-validation.yml | Host release and validation builds. Use isolated check and release jobs. | Keyless CI |
| dropbox-integration-guide.md / app-backup.md | Behavioral reference and legacy integration. Document independent contracts. | Documentation review |

No production key, credential, data fixture, workflow secret, or private endpoint is needed for this project. Deployment and migration must preserve session and ownership provenance.
