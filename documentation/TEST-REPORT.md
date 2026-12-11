# Validation history

## 1.1.0 candidate

Validated locally on 11 December 2026 on `feature/large-backup-capacitor-support`. LocalTell's opt-in candidate change is on `feature/dropbox-sync-1-1-0`.

- `gradlew.bat --offline --console=plain --max-workers=3 test lint assembleDebug assembleRelease :dropbox-sync:assembleDebugAndroidTest :sample-app:assembleDebugAndroidTest publishToMavenLocal -Dmaven.repo.local=<isolated-repository>` succeeded. There were 63 unit tests across core, configuration, large-file support, crypto and OAuth. Android lint, debug assembly, minified release assembly and both instrumentation APK builds passed.
- `java -Xmx96m -cp <test-runtime-classpath> org.junit.runner.JUnitCore com.actionanand.ar.dropboxsync.LargeBackupTest` passed all three tests, including sync and restore of a synthetic 256 MiB file through a filesystem fake remote. The fake rejects ByteArray transfers. The heap cap tests bounded processing in this fixture. Peak memory and live Dropbox throughput were not measured.
- `gradlew.bat --offline :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -Dmaven.repo.local=<isolated-repository>` built the sample from the candidate Maven artifacts, including R8 release assembly.
- `gradlew.bat --offline publishToMavenLocal -Pjitpack -Dmaven.repo.local=<separate-isolated-repository>` succeeded. Both local coordinate groups contain the four binaries, POMs, source JARs and documentation JARs. Dokka reported unavailable external package-list URLs in offline mode. The JitPack group was verified on disk.
- The baseline attempt in offline mode lacked a Compose dependency. The release build later resolved the missing dependency with network approval, and the final validation was offline.
- Instrumentation APKs include tests for staged snapshot reopening, stale-source rejection and runtime preference validation. ADB could not start in the sandbox, so those tests were not executed. Automatic approval review rejected the escalated LocalTell and release-verification requests when its usage limit was reached. LocalTell's build and app-data upgrade are unverified.
- Live Dropbox behavior and cross-registry availability still need verification. Durable mid-session restart, encrypted streaming beyond the v1 compatibility boundary, and automatic last-uploaded revision tracking for prepared snapshots remain unimplemented. The existing Dropbox listing guards still stop at 1,000 pages or 10,000 matched files.

The LocalTell diff is limited to `app/build.gradle.kts` and `settings.gradle.kts`. The production artifact version stays at 1.0.1 unless the isolated repository property is supplied. The codec remains capped at 12 MiB.

### Library changed-file inventory

```text
CHANGELOG.md
README.md
documentation/API.md
documentation/BACKUP-PROTOCOL.md
documentation/CONFIGURATION.md
documentation/FILE-BACKUPS.md
documentation/INSTALLATION.md
documentation/MIGRATION.md
documentation/PUBLISHING.md
documentation/RELEASE-RUNBOOK.md
documentation/TEST-REPORT.md
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/BackupPreferenceControls.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxSyncPanel.kt
dropbox-sync-compose/src/main/res/values-sa/strings.xml
dropbox-sync-compose/src/main/res/values-ta/strings.xml
dropbox-sync-compose/src/main/res/values/strings.xml
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxRemote.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSyncState.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/PreparedSnapshotStore.kt
gradle.properties
sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DemoSyncTest.kt
sample-app/src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesApplication.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupEngine.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupModels.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupPreferences.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/FileBackup.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/SyncPolicy.kt
sync-core/src/test/kotlin/com/actionanand/ar/dropboxsync/ConfigPolicyTest.kt
sync-core/src/test/kotlin/com/actionanand/ar/dropboxsync/LargeBackupTest.kt
sync-crypto/src/test/kotlin/com/actionanand/ar/dropboxsync/crypto/PasswordEnvelopeTest.kt
sync-crypto/src/test/resources/ards-v1-unicode.properties
```

Historical results appear below. Hosted validation is tracked in [GitHub Actions](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/validate.yml).


## SDK bootstrap and conflict-resolution follow-up

Validated on `feature/initial-library` from `f45d665`, the line-ending follow-up to `7acf994`.

| Check | Result |
| --- | --- |
| Unit tests | 42 passed. Three new tests cover replace and merge when the contested upload is newest, preservation of existing backups, discovery by another device, and a remote change after restore. |
| Android API 26 instrumentation | Four passed using the local fake Dropbox provider and synthetic migration fixtures. |
| Android lint and builds | Lint, debug and release assembly, sample R8, and both instrumentation APKs passed. |
| Maven-local | Installed and validated the four artifacts. The sample built and passed lint against the local dependencies, including a minified release build. A separate Android-only consumer built with no Compose dependencies. |
| Git whitespace | `git diff --check` passed. The working tree uses LF for source and scripts and CRLF for `gradlew.bat`. |
| Standalone Android bootstrap | Bash syntax and a fake SDK manager verified the SDK paths, package arguments, unattended license input and failure propagation. |

GitHub Actions run `47660976686` was not rerun. GitHub-hosted setup, the standalone JitPack environment, live Dropbox, and registry publication were outside the local verification. Existing compiler and lint advisories remain.

## Pre-release review validation

On `feature/initial-library`, 39 unit tests and four Android API 26 instrumentation tests passed. The new unit tests cover both upload orderings, a reopened engine, repeated conflict detection, explicit resolution, an interrupted rotation, a vault write failure, and a local edit during a CURRENT comparison. The device tests cover a matching plaintext snapshot upgraded to encryption, rotation deferred while sync is OFF, encrypted restore, queued WorkManager sync, and synthetic legacy ownership and schedule migration.

Debug and release assembly, Android lint, R8, instrumentation APK assembly, and isolated Maven-local installation passed. The sample built in debug and minified release modes and passed lint with the published Maven-local dependencies. Artifact validation found the binaries, POMs, source JARs and API documentation. Git records `gradlew` and `scripts/validate-artifacts.sh` as executable. Validation now runs on feature-branch pushes.

Lint retains SDK, dependency and sample advisories. Kotlin flagged a redundant expression in password setup and a redundant safe call in rotation recovery. The Android tests used a local fake provider and synthetic legacy preferences. Live Dropbox network transitions, OAuth and remote races, an actual consuming-app upgrade, and reboot or timezone rescheduling still need device verification. The review did not publish artifacts to a registry.

## Initial implementation validation

Validated on Windows on 6 December 2026 with Gradle 9.5.0, AGP 9.3.1, Kotlin 2.4.20, JDK 17 and Android compile SDK 36. Instrumentation ran on a headless Android API 26 emulator using the local demonstration provider. The destination branch is `feature/initial-library`.

## Unit and instrumentation tests

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Core engine | 18 | 0 | 0 |
| Configuration and scheduling policy | 6 | 0 | 0 |
| Password envelope | 7 | 0 | 0 |
| Android OAuth callback policy | 4 | 0 | 0 |
| Android API 26 instrumentation | 2 | 0 | 0 |

The JVM tests cover configuration, calendar policy, append and verification, full remote-list and local-fingerprint guards, empty data, receipt recovery, concurrency, retention eligibility, corruption and size limits, OAuth result validation, and password derivation and authenticated decryption. The Android tests exercised the real Keystore, explicit encrypted restore, invalid password behavior, rotation, retained old backups, feature disabling, and a queued WorkManager request using the initialized adapter and isolated fake provider.

## Build, lint and distribution

- Gradle wrapper, debug and release Kotlin compilation, library AAR/JAR assembly, minified release sample and instrumentation APK assembly succeeded.
- Android lint succeeded with zero errors. It reported SDK and dependency upgrade advisories, the sample's API 26 backup-rule compatibility advisory, and the explicit synchronous SharedPreferences commit. Kotlin reported a redundant `Unit` expression in disconnect. Release dependency compilation and R8 were exercised.
- The sample built in debug and minified release modes using Maven-local Compose artifacts. A separate Android consumer built from the core Android artifact and had no Compose dependency in its runtime classpath.
- Isolated Maven-local installs succeeded with both Central and JitPack coordinate groups. Each group contained the four binaries, POMs, source JARs and generated API documentation JARs. A credential-free dry run included signing tasks for all four Central publications.
- The ordinary build was keyless. Synthetic App Key builds verified that the environment takes precedence over the Gradle property and that both sources drive the generated runtime value and the manifest scheme together.

## Decisions and remaining verification

- Library examples and test fixtures are independent and synthetic. Consuming applications retain responsibility for their own source, data, license and upgrade validation.
- The AndroidX build targets SDK 36. The Dropbox SDK version is 7.1.0, and a consumer needs a Kotlin compiler that can read 2.4 metadata.
- Restoration always requires an explicit confirmation. If the newest managed snapshot fails validation, comparison-based sync stops. An older backup can be selected explicitly. A missing in-flight upload receipt requires review when the library cannot confirm the target file.
- Live checks remain for Dropbox callback delivery, token refresh and revocation, account switching, real network and quota errors, and conditional deletion through Dropbox. The library tests did not use a live Dropbox registration.
- Verify an in-place upgrade of an existing consuming application before rollout. Validate legacy Keystore access, active worker cancellation, old portable snapshots, and ownership preservation on representative installations. Android reboot and clock rescheduling also need an end-to-end device check.
- Maven Central namespace ownership, free publishing eligibility and production signing credentials require maintainer confirmation. Anonymous downloads from Central and JitPack need a public release. No public registry publication was performed during these historical checks.

