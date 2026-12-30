# Validation history

## 1.6.2 startup authorization reconciliation

The review of `f304f29d35b3954c2a35dae1641038f5089d0623` found that authorization denial only retired recovered waits already present in memory. If denial preceded startup discovery, a scoped legacy waiting notification could become dismissible without the WorkManager metadata needed to attach an observer. Configuration now checks host authorization independently of that in-memory lookup. On denial, the existing namespace retirement records that old notices are obsolete until startup completes and discards any pending replacement for the same namespace.

The restart and failure paths were reviewed together against `master`. Foreground and scheduled work share operation ownership and distinct outcomes for verified uploads, unchanged backups, failures, and user cancellation. The startup scan separates progress, waiting, and terminal notifications, checks live ownership before applying namespace retirement, and retries incomplete cleanup. The observer retry and cancellation paths preserve original WorkManager request and window identity. Permission and authorization checks still control visibility and access at their existing boundaries.

Three instrumented fixtures exercise denial before discovery, during failed replacement posting, and after a passive legacy notice is visible. They check that the next successful scan cannot resurrect a retired wait, that a new authorized backup can complete, and that another namespace and a synthetic Journey notification survive. The existing worker cancellation fixtures arm their barriers only when retry dispatch begins, so the startup authorization check cannot consume the worker checkpoint. Their cancellation and provider-call assertions are unchanged.

The first baseline run passed three cases in 2.602 seconds using a live notification snapshot. With the pre-discovery snapshot held explicitly, the reviewed `f304f29` binary reproduced the defect in 2.409 seconds with two passed, one failed and zero skipped. The baseline scan tried to repost both legacy waits after authorization was denied for one namespace. The candidate passed the same regression and reposted only the other namespace's wait.

The isolated 1.6.2 build used the uncommitted working tree on `f304f29`. The 63-file production manifest at `.gradle/notice162/authorization162/production-SHA256SUMS` has SHA-256 `a6faf34e990bae7ea0fbbba7a8554da38027bded59d658557bcee90dc4073da8`. All 116 JVM tests passed (82 core, 21 crypto and 13 Android library). All 12 large-backup tests passed in a separate 96 MiB run. Android lint, debug and minified release assembly, instrumentation APK builds, and `git diff --check master` passed. Tamil and Sanskrit matched the 184 English Compose strings and 32 English native strings, including format placeholders.

Maven-local staging and inter-module metadata validation passed for all four modules under both Maven Central and JitPack coordinates. The sample built in debug and minified release modes against each isolated repository. All eight source archives match the working tree's Kotlin sources, all 40 artifact checksums passed, and the public Kotlin ABI for all four modules matches published 1.6.1. The artifact manifest at `.gradle/notice162/authorization162/SHA256SUMS` has SHA-256 `ac8ec7ca72fc3b15d069c112e3cf7dc2b7a380812a84f32fc1e526185bea8d02`.

The separate API 35 Android permission test passed denial and subsequent grant in 11.972 seconds (one passed, zero failed, zero skipped). The first focused run reported 34 passed, two failed and one skipped in 46.081 seconds. The first full API 35 native run reported 99 passed, two failed and one skipped in 707.693 seconds. Both runs failed the same two existing worker fixtures because the configuration-time authorization check moved their test checkpoints. The dispatch barriers were corrected in the test sources without changing the production source. The corrected focused suite finished with 36 passed, zero failed and one skipped in 50.960 seconds.

The first full API 26 native run passed the three new authorization cases and both worker cancellation tests. It finished with 100 passed, one failed and one skipped in 366.384 seconds. In the failing stale-retirement fixture, the assertion that the newer notice was present ran without waiting for Android to publish its passive replacement. The fixture now waits for each passive replacement before exercising the same stale-attempt and namespace assertions.

The next API 26 native run passed the synchronized stale-retirement fixture and finished with 100 passed, one failed and one skipped in 345.371 seconds. A separate existing cold-worker cancellation case timed out after emulator boot. That case does not call `configureOperations`, and the Android logs did not identify which cancellation checkpoint stalled. The case passed in isolation on the reused emulator with one passed, zero failed and zero skipped in 10.602 seconds. It passed again in the subsequent full run with the same APK and assertions.

| Android API | Serial suite | Passed | Failed | Skipped | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 26 | Native, final rerun | 101 | 0 | 1 | 385.423 s |
| 26 | Sample | 45 | 0 | 1 | 468.429 s |
| 35 | Native, final fixtures | 101 | 0 | 1 | 348.726 s |
| 35 | Sample | 45 | 0 | 1 | 489.912 s |

The API 26 sample skipped Android's runtime notification permission fixture, which requires API 33 or later. The API 35 sample skipped the same fixture after the separate permission run had granted access. The native in-process revocation fixture skipped when the emulators did not report the AppOps change to the running test process.

The final instrumentation APK manifest at `.gradle/notice162/authorization162/instrumentation-SHA256SUMS` has SHA-256 `f4ae57404848cfc629bcd4e299610d77bacc49306b7bdb742b91d398553ad293`. The sample APKs are the same in both device runs. The native APK was rebuilt for the fixture changes, with its production sources matching the staged source manifest.

The review found no remaining confirmed notification defect, and the candidate is ready for maintainer merge review. All device tests used synthetic providers and data. Physical LocalTell notification behavior and permission revocation, Journey notification isolation, authorized live Dropbox testing, the OS-enforced foreground-service timeout, and a representative production-signed LocalTell upgrade remain publication gates.

## 1.6.2 notification lifecycle audit

The audit of `a4a17b4` found three gaps. The live WorkManager observer lacked the recovered observer's exception boundary. Startup marked reconciliation complete even when notification service calls failed. An unexpected recovered observer failure released the job slot but left a queued manual wait visible without an observer or deadline.

Live and recovered waits now share exponential observation backoff with a 60-second maximum delay and the original schedule deadline. Unexpected observer exceptions retire the notification and release any live waiting reservation while leaving WorkManager in control of backup execution. Explicit cancellation and supersession continue to target the original operation. Notification cleanup retries exact tags after temporary failures when retiring progress and recovered notices.

Startup marks completion after a successful scan. Concurrent requests share the scan and its backoff. A partially cancelled wait retains the replacement until posting succeeds or the wait becomes obsolete. A stable replacement tag makes subsequent scans idempotent. Scoped observers can start after a successful part of a scan, before the remaining cleanup succeeds. The original transfer channel, namespace, request, attempt, account generation and schedule windows still determine ownership.

The new instrumented cases cover live transient errors, cancellation, window expiry during backoff, unexpected live and recovered exceptions, and concurrent startup requests with failures in the notification snapshot, cancellation and replacement post. The existing WorkManager, observer ownership, permission, startup and duplicate-upload regressions remain in the matrix.

| Lifecycle | Production paths reviewed |
| --- | --- |
| Active and terminal | Manual, scheduled, and queued entry points, provider checks, success after verified upload, no-change results, retryable errors, exhausted retries, and recovery-required outcomes. The operation owner completes presentation independently of the progress collector. |
| Waiting and retry | Network constraints, cancellation before or after a retry claim, pending upload verification, window rollover, WorkManager removal and completion, and schedule or authorization changes. The observation retry is independent of the backup retry budget. |
| Service and restart | Foreground promotion, app backgrounding and return, service teardown and timeout callbacks, process startup, and reconciliation of Android notices. After reboot, WorkManager owns work resumption and the startup scan uses the notices Android returns. |
| Ownership and visibility | Account generation, namespace, operation identity and cancellation token, exact notification key, explicit dismissal, delayed updates, and Android notification enablement. The API 26 and 35 tests include unrelated host notifications. |

Focused API 35 notification and worker tests finished in 35.816 seconds with 33 passed, zero failed and one in-process revocation skip. Separate API 35 checks passed restart reconciliation, foreground completion and explicit stop, immediate retry of a possibly committed upload, and password setup-to-unlock. The first real permission run reported zero passed, one failed and zero skipped in 35.116 seconds. The fixture timed out while the Android system prompt was visible. The clean API 35 run passed the denial and subsequent grant checks with one passed, zero failed and zero skipped in 15.641 seconds.

The isolated build used the uncommitted source on `a4a17b4610e2278f0f9b71cff875102e5a8e0c68`. The 62-file production manifest at `.gradle/notice162/audit162/production-SHA256SUMS` has SHA-256 `4aec1a2851b374e08960b832bf5a4b1aa63c38689e386ae13a3b0d3d55d9abfd`. The build passed all 116 JVM tests, Android lint, debug and minified release assembly, and both instrumentation APK builds. Tamil and Sanskrit each matched the 184 English Compose strings and 32 English native strings, including format placeholders. Git whitespace checks passed against `master`.

Maven-local staging passed for all four modules in both coordinate groups. The 40-file checksum verification, eight source archive comparisons, and POM and Gradle metadata checks passed. The artifact manifest at `.gradle/notice162/audit162/SHA256SUMS` has SHA-256 `5f3dfb813a831e69382f91928996bd57e2c038334a69a618048584a8da736dd7`. Kotlin public ABI dumps in both coordinate groups match published 1.6.1 for all four modules.

All 12 large-backup JVM cases passed at a 96 MiB heap limit. The sample built in debug and minified release modes against each of the two isolated artifact sets. The APK identities are recorded in `.gradle/notice162/audit162/instrumentation-SHA256SUMS`.

| Android API | Serial suite | Passed | Failed | Skipped | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 26 | Native | 98 | 0 | 1 | 359.396 s |
| 26 | Sample | 45 | 0 | 1 | 455.438 s |
| 35 | Native | 98 | 0 | 1 | 620.100 s |
| 35 | Sample, first run | 41 | 4 | 1 | 497.788 s |
| 35 | Sample, fresh emulator rerun | 45 | 0 | 1 | 546.487 s |

The first API 35 sample run failed on Back and outside-tap dismissal after the dropdown width assertions had passed. Two password dialog cases timed out finding an accessibility node. All four passed on API 26 and on a fresh API 35 emulator with the screen kept awake, using the same verified APKs and unchanged assertions. The initial input and accessibility failures did not recur. The exact cause of the first run's failures remains unconfirmed. The sample test APK and corresponding test code match the reviewed baseline.

API 26 skipped the Android 13+ runtime permission fixture. Both full API 35 sample runs skipped that fixture because a separate case had already granted permission. The native revocation skips require an AppOps change that the running emulators did not report.

The candidate is ready for maintainer merge review. Publication remains gated on physical LocalTell notification behavior and permission revocation, Journey notification isolation on that device, authorized live Dropbox testing, an OS-enforced foreground-service timeout, and a representative production-signed LocalTell upgrade. The test matrix uses synthetic data and providers.

## 1.6.2 recovered waiting observer recovery

Review of `f2c28225fc8f37d57dd0934081ff874aa2c65f5a` found that temporary WorkManager and local-storage errors ended a recovered waiting observer without releasing its registered job. A manual queued wait has no schedule window to expire, so that could leave its notification visible indefinitely.

The observer retries storage and WorkManager availability failures from one second up to a maximum delay of 60 seconds. The original window deadline bounds the whole observation, including backoff. Completed and cancelled jobs release their registration, and explicit retirement or Android dismissal cancels the exact notice's observer. A cancellation or unexpected error does not retire a still-valid notice. The observer never posts a replacement. WorkManager keeps ownership of backup retry and execution. [Android WorkManager reference](https://developer.android.com/reference/androidx/work/WorkManager#getWorkInfoByIdFlow(java.util.UUID))

The new tests use a virtual clock for backoff and Android's NotificationManager for the actual notices. They cover exception recovery and the maximum delay, a deadline reached during backoff, retirement during backoff, cancellation and re-registration, repeated reconciliation, user dismissal with a late result, and actual WorkManager cancellation, deletion and completion during recovery. The earlier native cases remain in the matrix for retry exhaustion, account and generation changes, disabled backups, host authorization, schedule changes, and namespace isolation.

An already-dismissible notice posted by the reviewed build can lack the new dismissal callback. Reconciliation keeps its existing notification key and lets its observer release when the original work ends, an explicit retirement arrives, or a retry sees that the notice has disappeared.

The focused API 35 run finished in 37.505 seconds with 28 passed, zero failed, and one in-process notification revocation skip. Separate API 35 tests passed for actual notification permission denial and grant, orphan reconciliation, foreground completion and explicit stop, immediate retry after an ambiguous commit, and the password setup-to-unlock transition.

The isolated build uses the uncommitted changes on `f2c28225fc8f37d57dd0934081ff874aa2c65f5a`. Its 61-file production source manifest at `.gradle/notice162/observer162/production-SHA256SUMS` has SHA-256 `ebc8eaf5c70a92dbf5b4804e244760521ad0c010236be0f9f590d47fd78861c6`. The build passed 116 JVM tests (82 core, 21 crypto, 13 native), Android lint, debug and minified release assembly, both instrumentation APK builds, and `git diff --check master`. Tamil and Sanskrit each matched the 184 English Compose strings and 32 English native strings, including placeholder formats.

Maven-local staging and inter-module metadata validation passed for all four modules under both Central and JitPack coordinates. All eight source archives matched the working tree's Kotlin files. All 40 artifact hashes passed verification. The manifest at `.gradle/notice162/observer162/SHA256SUMS` has SHA-256 `fc43319bb420abd8ea3a20aac09244d74e081505457422bcd48515afa8875dc2`. Kotlin public ABI dumps for both coordinate sets match Maven Central 1.6.1 for all four modules.

All 12 large-backup tests passed under a 96 MiB JVM heap. The sample built in debug and minified release modes against each isolated Maven repository. The Android test APK checksums are in `.gradle/notice162/observer162/instrumentation-SHA256SUMS`. The full Android suites ran serially against those APKs.

| API | Suite | Passed | Failed | Skipped | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 26 | Native | 93 | 0 | 1 | 344.327 s |
| 26 | Sample | 45 | 0 | 1 | 435.018 s |
| 35 | Native | 93 | 0 | 1 | 527.281 s |
| 35 | Sample | 45 | 0 | 1 | 433.331 s |

Both native suites skipped the in-process notification revocation fixture because the emulators did not report the AppOps change to the running app. The sample suite skipped its permission-dialog fixture on API 26 where the grant is unavailable, and on API 35 because the separate focused test had already exercised denial and grant.

Release gates remain for physical LocalTell notification tests including Journey isolation and permission revocation, authorized live Dropbox checks, the Android-enforced foreground-service timeout, and a representative production-signed LocalTell upgrade. Local instrumentation used test providers and synthetic data.

## 1.6.2 recovered waiting notifications

The review of `13c1148` found that startup preserved a waiting notification's tag and ID but discarded the identity of its waiting retry. Request and window retirement only consulted the in-memory operation. In particular, WorkManager can reuse a periodic request UUID after resetting its attempt count.

The notification now carries the opaque operation and namespace, the WorkRequest UUID and attempt count, the window and deadline for periodic work, and a schedule revision. The operation ID binds the stored account generation without placing the account identifier or the generation itself in the notification. Startup checks the saved state and observes that request's `WorkInfo` until it ends or is superseded. Android notification expiry and the existing timed wait cover the schedule window. Retirement targets the exact recovered entry, and legacy notices without enough information stay dismissible. The existing upload, retry budget, and schedule update behavior are reused. [Android WorkInfo reference](https://developer.android.com/reference/androidx/work/WorkInfo#getRunAttemptCount())

Regression fixtures cover cancellation of actual WorkManager work, missing requests and account bindings, periodic attempt-count reset, obsolete invocation, window expiry, changed schedule and authorization, namespace isolation, and stale retirement. The existing notification, password, upload recovery, and sample regressions remain in the matrix. See the following entry for earlier results on the reviewed parent candidate.

The first focused run reported 21 passed, one failed, and one skipped. The failing fixture started an obsolete worker before initializing its facade. The fixture now initializes the owning namespace first and still asserts successful retirement with zero provider calls. Review also found that a later attempt can reuse a live notification entry. Each wait now takes its metadata from the finishing attempt and posts on a fresh notification key. The retry regression checks the attempt counts after two consecutive failures.

The corrected API 35 focused suite completed in 36.989 seconds with 22 passed, zero failed and one skipped. The skipped test requires an in-process change to notification visibility, which the emulator did not report. Separate final APK runs passed fresh notification permission denial and grant, restart reconciliation, foreground completion and explicit stop, immediate retry after an ambiguous commit, and the password setup-to-unlock transition.

The candidate uses the uncommitted working tree on `13c1148baad7955f77db6b9b39f5178f90a14858`. The SHA-256 of its production source manifest is `d42d3e003dbed2bf2be02c704787ecc087a57a6c306712932ee5ecc01c0ccf12`. The source and instrumentation APK manifests are in `.gradle/notice162/recovered162-final/`. The build passed 116 JVM tests (82 core, 21 crypto, and 13 Android library), Android lint, debug and minified release assembly, both instrumentation APK builds, and Git whitespace validation. Both Tamil and Sanskrit passed parity for 184 Compose strings and 32 native strings, including placeholders.

Maven-local staging passed for all four modules under both coordinate groups. The first JitPack-form staging attempt failed while rendering Android API documentation. The same task succeeded on a diagnostic rerun without source changes. Artifact validation, the 40-file SHA-256 check, inter-module metadata checks, and all eight archived Kotlin source comparisons passed. The artifact manifest SHA-256 is `df4bda9c5c64f95dfb4fb05de826f602204f84df71de825938d65c8765d12919`. JetBrains Kotlin public ABI dumps match Maven Central 1.6.1 for all four modules in both staged sets.

All 12 large-backup JVM cases passed under the 96 MiB limit. The sample built in debug and minified release modes against each isolated repository. The full Android suites ran serially against the verified APKs.

| API | Suite | Passed | Failed | Skipped | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 26 | Native | 87 | 0 | 1 | 351.261 s |
| 26 | Sample | 45 | 0 | 1 | 441.056 s |
| 35 | Native | 87 | 0 | 1 | 461.862 s |
| 35 | Sample | 45 | 0 | 1 | 552.722 s |

Both native runs skipped the in-process notification revocation fixture. API 26 lacks the sample's Android runtime notification permission prompt. The API 35 sample test skipped the prompt because the separate focused test had already exercised denial and grant.

Physical LocalTell validation, authorized live Dropbox testing, the OS-enforced foreground-service timeout, and a production-signed LocalTell upgrade remain open. The test matrix uses synthetic payloads and test providers.

## 1.6.2 Android transfer notifications

The LocalTell screenshots show an ongoing “Checking Dropbox” notification aged 15 minutes while the Dropbox settings showed a completed 10:44 AM sync and offered Sync now. The screenshots establish the state mismatch. The original device logs and exact execution path were unavailable.

- The scheduled and foreground paths both depended on a progress collector reaching its terminal branch. A failed or interrupted collector could leave the last posted progress visible. A failed terminal post also left the previous notification in place. The foreground service detached its progress from the service before attempting the terminal update, so Android service shutdown did not necessarily remove the detached notification.
- The coordinator now retires progress and publishes the outcome directly, independent of progress collection. Progress reads the latest state under the same per-notification lock and stops permanently at completion. The foreground service independently awaits operation termination and removes its foreground notification on stop. Terminal notifications use a separate tag, and verified upload, up-to-date, and still-needs-backup outcomes have distinct copy.
- Startup reconciles the library's reserved transfer channel once in the default Android process. It removes orphaned progress, preserves terminal and waiting messages, and retires expired actions. A fresh operation on the same namespace replaces its recovered waiting notice. A random token distinguishes a Cancel action from a new operation even if WorkManager reuses the logical retry identity after restart. Current instances and unrelated notification channels are preserved.
- WorkManager requests, account bindings, wire formats and pending-upload recovery are unchanged. Notification permission remains host-managed unless the host enables the existing opt-in UI. An Android foreground timeout uses the same interruption cleanup as service teardown. [Android foreground service lifecycle](https://developer.android.com/develop/background-work/services/fgs/stop-fgs) · [Android timeout behavior](https://developer.android.com/develop/background-work/services/fgs/timeout)

The 1.6.2 review branch is based on `668cb7d1fe9bfaabaecf9e47da8afdd49dc42f31`. The isolated build used the branch's working-tree sources. All 116 JVM tests passed (82 core, 21 crypto, and 13 Android-library), along with Android lint, debug and minified release builds, and both instrumentation APK builds. All 12 `LargeBackupTest` cases also passed in a separate run with a 96 MiB test heap. The localization validator checked 184 Compose and 32 native strings in both Tamil and Sanskrit, including positional formatting parity. Git whitespace validation passed. The final handoff fix is identified by `.gradle/notice162/final162/production-SHA256SUMS`, with manifest SHA-256 `98cc3f6930b14c3c877c3e8aaedf8dcdb42ddb227233554ebfa4bdb43a4d4379`.

Maven-local staging passed for all four modules under both distribution coordinates after the foreground handoff fix. POMs and Gradle metadata resolve internal modules to the matching group and version. The eight source archives match the working-tree Kotlin files. All 40 files in `.gradle/notice162/final162/SHA256SUMS` passed verification. The manifest SHA-256 is `89bbdab51df49818d308c875d3300ec31a98c51c72cc33d3460a3f509a8fdab5`. The sample built in debug and minified release modes against the final Central-form Maven-local artifacts.

JetBrains Kotlin ABI dumps match published Maven Central 1.6.1 for all four modules across both local coordinate sets: 705 lines for `sync-core`, 63 for `sync-crypto`, 804 for `dropbox-sync`, and 31 for `dropbox-sync-compose`. Kotlin-internal notification helpers and Android framework callback overrides account for differences in the raw JVM class listings. [Kotlin backward compatibility guidelines](https://kotlinlang.org/docs/api-guidelines-backward-compatibility.html)

The first API 35 run reproduced a restart failure in the new reconciliation path. Android's recovered builder retained the original Cancel action when given an empty action list. The fix clears the action array on a copy of the waiting notification and removes its ongoing flags. An isolated restart retry passed, but the full suite reproduced the stale action. Device logcat showed NotificationManager shedding an update to the original key. Live waiting transitions and recovered, dismissible waiting notices now use distinct keys and remove the prior progress or waiting notice. Both earlier device runs were stopped after confirming their respective failures. A WSL emulator startup also stalled, so device validation moved to fresh Windows hypervisor AVDs. [Android notification builder implementation](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/app/Notification.java) · [Android notification update rate limiter](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/notification/NotificationManagerService.java)

The API 35 APKs with the notification key fix passed the focused restart test, Android permission-dialog denial and subsequent grant, and foreground-service completion and explicit stop. The foreground test inspected the system notification's foreground flag, progress, terminal text, and actions. The full native API 35 run completed in 474.734 seconds with 80 passed, zero failed, and one skipped. The in-process revocation fixture was skipped because changing AppOps did not change the notification visibility reported to the running test process.

The subsequent API 35 sample suite stopped after 15 of 46 cases had started. Twelve passed, one skipped because the focused permission test had already granted the permission, and two failed. The immediate committed-upload retry was cancelled, and the setup-to-unlock test crashed during Compose disposal. Normal service completion now stops with the latest delivered Android start ID to preserve a newer start that Android has queued. The setup-to-unlock fixture unmounts its panel on the main thread before disconnecting and destroying its activity. The rebuilt APK passed the focused restart, foreground stop/completion, and immediate committed-upload retry cases. The focused setup-to-unlock rerun reached the final password submission but timed out waiting for the authenticated state. The focused permission test on the reused emulator retained the sample's prior opt-in preference, so it did not reach the system prompt after the Android grant was revoked. [Android started-service shutdown contract](https://developer.android.com/reference/android/app/Service#stopSelfResult(int))

The final APK SHA-256 values are in `.gradle/notice162/final162/instrumentation-SHA256SUMS`. Both full device matrices ran serially against those APKs.

| Android API | Suite | Passed | Failed | Skipped | Duration |
| --- | --- | ---: | ---: | ---: | ---: |
| 26 | Native | 80 | 0 | 1 | 528.535 s |
| 26 | Sample | 45 | 0 | 1 | 463.176 s |
| 35 | Native | 80 | 0 | 1 | 570.263 s |
| 35 | Sample | 45 | 0 | 1 | 669.595 s |

Both native runs skipped the in-process revocation case because the emulator did not reflect the AppOps change in notification visibility. The sample permission-dialog case skipped on API 26 because that Android version has no runtime notification grant. It skipped in the API 35 full run because the grant was already held. On the final APK with clean sample data, a focused API 35 run passed the Android permission denial and subsequent grant in 12.267 seconds. Setup-to-unlock passed in both full sample runs and in the clean API 35 focused run in 20.769 seconds after its earlier isolated timeout.

Physical validation, authorized live Dropbox checks, and a representative production-signed LocalTell upgrade remain pending. Use a test account and isolated folder to verify fast no-change sync, a verified upload, scheduled retry, permission changes, and a cold start after interrupted progress. Keep a Journey notification visible during reconciliation and check that its controls remain available. The OS-enforced foreground-service time budget and the original production trigger still need device evidence.

## 1.6.1 historical review scheduler correction

[Run 52458623565](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52458623565) passed the build and both 74-test native suites. Both sample jobs stalled in the same case, `historicalDropboxSelectionFallsBackToAOneTimePasswordDialog`, after 31 completed tests on API 35 and 32 completed tests (one skipped) on API 26, with zero reported failures. The test ran without completion for about 19 and 18 minutes respectively until the existing 35-minute job timeout. This reproduces the stall after the preceding commit expanded the queued Compose dispatcher to the historical cloud test; the precise blocked call was not captured.

Restore the default dispatcher for the historical cloud test and retain the queued dispatcher only for the three manual recovery cases that completed successfully. Keep the encrypted fixture, saved-password and temporary-password assertions, explicit review dismissals and no-restore assertion. Unmount the panel through Compose state on the UI thread and await idle before closing the Activity; verify the saved credential and disconnect only after closure. Add phase logging for the historical test, and a 27-minute instrumentation command budget within the existing 35-minute job timeout so failure diagnostics and available reports can be uploaded. Both API levels and all tests remain required. No production sources, dependencies or version changes are included. Hosted verification of this correction is pending.

## 1.6.1 historical review teardown follow-up

[Run 52455597266](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52455597266) passed the build and API 26 jobs. On API 35 the earlier dark manual recovery and manual reset tests completed successfully, as confirmed by the per-test logs. The sample process then crashed in `historicalDropboxSelectionFallsBackToAOneTimePasswordDialog` at Activity destruction: `ArrayIndexOutOfBoundsException` inside Compose's `SlotWriter.removeSlots` / `CompositionImpl.dispose`. The native suite completed, but the process crash prevented the rest of the sample suite from running. No release was created.

The historical review test now uses the focused queued dispatcher, performs blocking native setup before installing the UI, explicitly dismisses both restore reviews and awaits idle before disposing the panel. It verifies the saved credential against the latest backup after the Activity has closed, then disconnects and clears passwords. The historical password prompt, successful historical review, original credential check and no-restore assertion remain mandatory. No library runtime sources, dependency coordinates or test matrix coverage are changed. Shell syntax and workflow diagnostics are retained; the revised test still requires hosted validation.

## 1.6.1 instrumentation scheduler follow-up

[Run 52448697940](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52448697940) compiled and passed the build job and both native instrumentation suites. Both sample jobs stalled after reaching 13/45 (API 35, no skips) and 14/45 (API 26, one skip), with no further progress for approximately 34 and 39 minutes respectively. The maintainer cancelled the run. The logs do not identify the active test, so they do not establish an exact deadlock location. Applying `StandardTestDispatcher` globally was the only test scheduling change and is the primary suspect.

Keep the previous default rule for the existing cloud/provider, password/reset and lifecycle tests; opt in to the queued dispatcher only for the three manual credential-recovery tests affected by the earlier off-main dialog recomposition. Retain all explicit synchronization and security assertions. Both API matrix jobs now have a 35-minute timeout, stream the Android test runner's start/finish messages, and upload available reports on failure. Production library sources and the 1.6.1 version remain unchanged. The new matrix must pass before starting a fresh release run.

## 1.6.1 hosted instrumentation follow-up

The documentation-only candidate `d995e554ecfc85330ba836e49d1dbbcd14d69885` passed the build and API 35 jobs in [feature validation run 52443353538](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52443353538). The API 26 sample Compose suite failed `manualControlsResumeOnceOfferTemporaryRestoreAndConfirmReset` because the test could not find the reset confirmation warning after cancelling the change-password dialog. The identical master source passed all jobs in [run 52443465464](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52443465464). [Release run 52443796033](https://github.com/actionanand/ar-dropbox-sync/actions/runs/52443796033) passed preflight, the build and API 26 jobs but failed API 35's `darkManualRecoveryCanRetryAndCancel` with `CalledFromWrongThreadException` from Compose Dialog side effects in the test frame clock. No release or registry dispatch occurred in that run.

The sample instrumentation rule now explicitly uses a queued `StandardTestDispatcher` instead of the default unconfined test dispatcher, and the manual reset and credential-recovery tests wait for the owning dialog, enabled actions, completed operations and dialog removal. The reset warning, cancel, confirm, historical password and recovery assertions remain in place. These changes affect sample test code/dependencies only, not the published library's runtime or restore policy. The refreshed hosted validation and a fresh release workflow run must pass before tagging; the result is not yet verified.

## 1.6.1 restore review provenance

The updated source commit is `708cfb6b18b906e646ed4d4206da4547c2bea76f`. The previous independent review covered `f03bbe147d0d34f32543aec7a633bd5102f22cf2`.

The strict engine now checks the provenance of the exact `PreparedRestore` instance before applying it. Preparation records provenance only after authenticated decoding under the strict policy and completion of the restore review. A permissive preview or a caller-constructed review returns `INVALID_BACKUP` at the strict restore boundary. The provenance record is shared across engine instances and uses weak keys. The Android facade can prepare and apply the same authenticated review in separate operations. The existing revision, data fingerprint and authorization checks still run.

The deterministic tests reproduced two successful restores without provenance on the reviewed commit. The updated build rejects permissive raw and ARGZ reviews and a new object constructed from an authenticated review's fields. The tests verify zero application calls for the rejected reviews and a successful restore across strict engine instances without another download. The 256 MiB file-backed test also previews and applies using separate strict instances.

### Regression and ABI results

- All 116 JVM tests passed across the three test modules. Lint, debug and minified sample release builds, and both Android instrumentation APK builds passed.
- All 14 large-backup tests passed at 96 MiB of JVM heap.
- On each of API 26 and API 35, two focused native facade tests and two Compose tests passed. They cover strict history restore, a review retained through provider backoff, strict first-connection restore, and rejection of a stale current-head review.
- The staged builds retain the reviewed `PreparedRestore` JVM constructor and accessors, and all existing `BackupEngine` JVM signatures. The published baseline comparison found no new regressions against 1.2.1, 1.5.0 or 1.6.0. All 1,741 public JVM entries from the prior 1.6.1 review were retained.
- A Java consumer compiled against the reviewed `PreparedRestore` ran with both refreshed artifact sets. The Java and Kotlin consumers compiled against published 1.6.0 also passed.

### Artifact verification and review

Both local coordinate sets contain the four 1.6.1 modules. The updated 40-file manifest covers the binaries, POMs, Gradle metadata, and source and documentation archives. The source archives match the updated production commit. The manifest SHA-256 is `a8956b5db04f537751a359904d8e16767465f285fea17a58707452644935c66f`. The original review stage remains available for comparison.

```sh
cd "$HOME/ar-dropbox-sync-encrypted-only"
git diff --stat f03bbe147d0d34f32543aec7a633bd5102f22cf2..HEAD
git ls-remote origin refs/heads/feature/encrypted-only-restore

cd "$HOME/ar-dropbox-sync-1.6.1-candidate/provenance"
sha256sum -c SHA256SUMS
```

The updated candidate awaits independent review. The release approval, authorized live Dropbox checks, and physical-device biometric checks remain release gates.

## 1.6.1 encrypted-only restore candidate

The production sources are from commit `de395111322f3f55e0a997a8d0ab98473aafa01e`. The branch started at `de86a32ec81f2a5dfe7041e123c495f96a5cf98d`, the peeled commit for the published 1.6.0 tag.

Both configuration types now default to accepting raw, ARGZ and encrypted ARDS backups. Opt in with `requireEncryptedRestore = true` in Kotlin or `withEncryptedRestoreRequired(true)` on an existing configuration. The policy applies to Manual Backup byte and file restore, Dropbox comparison, first-connection review, latest and history restore, and authenticated reset recovery. Password protection and compression still control new writes independently. Upload receipt verification and reset deletion eligibility retain their existing checks.

The restored input must authenticate as ARDS v1, v2 or v3 before application decoding. Raw and ARGZ return the existing invalid-backup errors under the strict policy. The regression fixtures cover malformed framing, unsupported versions, truncation, tampering, historical password retries, credential isolation, generation revocation, cancellation and temporary workspace cleanup.

### Published API compatibility

The public constructors and `copy` methods used by 1.6.0 keep their JVM signatures, including Kotlin default-argument bridges. Both configurations retain the selected policy through `copy`. The Kotlin opt-in syntax uses companion factories so an existing untyped Kotlin constructor reference retains its original arity and the published Java constructor remains available.

| Published baseline | JVM entries checked | Already absent in published 1.6.0 | New regressions |
| --- | ---: | ---: | ---: |
| 1.2.1 | 1,070 | 11 | 0 |
| 1.5.0 | 1,529 | 5 | 0 |
| 1.6.0 | 1,724 | 0 | 0 |

Unmodified Java and Kotlin fixtures compiled against the public Maven Central 1.6.0 binaries and ran with the staged 1.6.1 artifacts. Both sources also recompiled and ran against 1.6.1. The fixtures cover full constructors, omitted Kotlin arguments, explicit and defaulted copies, callable references, and false as the default restore policy.

### Local artifact verification

Local Maven Central-form and JitPack-form repositories each contain all four 1.6.1 modules. The 40-file SHA-256 manifest covers both sets of binaries, POMs, Gradle metadata, source archives and documentation archives. POM and Gradle metadata dependency versions matched the intended coordinates. Source archive Kotlin files matched the production commit byte for byte. The manifest SHA-256 is `8dccdf1dcb47d07453067350cfc3910b279b7928631b9ccba17376e5afdf1204`.

| Module | Maven Central-form binary SHA-256 | JitPack-form binary SHA-256 |
| --- | --- | --- |
| `sync-core` | `ae1be509aac1baa6cf3396db6bab3eeae6ef43117dec1a8100e9f0c13077328d` | `50a45db9b22bba547f5b2e77191c9a2390e71a1cbe968db5be95c3c9758e4524` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `b26ea6ee9bef1bab1365c61ee3ea7ca4890815110318932117e1d2c1f200e653` | `b26ea6ee9bef1bab1365c61ee3ea7ca4890815110318932117e1d2c1f200e653` |
| `dropbox-sync-compose` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` |

### Build and restricted-heap results

Gradle 9.5.0 used a Java 21 launcher and the configured Java 17 JVM toolchain. All 114 repository JVM tests passed, with 80 in sync-core, 21 in sync-crypto and 13 in dropbox-sync. Lint, debug and minified sample release builds, both instrumentation APK builds, and Tamil and Sanskrit translation parity passed. The two 96 MiB heap runs passed 12 Dropbox file tests and two Manual Backup file tests. Those runs include a 256 MiB strict Dropbox restore and compressed and uncompressed Manual Backup round trips above 128 MiB.

The first strict file unit test used duplicate Dropbox paths in its synthetic fixture and hit the existing remote-change check. The corrected fixture uses unique paths. A test call to a private data-class copy signature also failed to compile during ABI work. The final Android instrumentation APKs use the public settings API and compiled successfully.

### Isolated LocalTell build

LocalTell ran from a clean detached checkout at `9c1b8031511a89eb3fa3ceda7e8a4ae3c6bf4fc5` with an external Gradle init script. Both debug and release resolved all four Central-form 1.6.1 binaries with SHA-256 hashes identical to the verified local repository. The host build compiled with Android API 37 and produced `com.actionanand.localtell.app.debug` version `1.0.39-debug` (50) with synthetic Dropbox configuration.

All 324 LocalTell JVM and 54 Python tests passed. Debug lint, application and instrumentation APK assembly, and minified release APK assembly passed. Packaging retained the existing `libandroidx.graphics.path.so` as-is and emitted a native-symbol stripping warning.

### Validation workspace

The WSL volume used approximately 24 GiB before preparation and 38 GiB after cleanup. The shared SDK now holds the API 26 and API 35 images, with one reusable virtual device per API level. Cleanup removed 519,077,888 bytes of allocated Gradle intermediates plus generated Python caches. All 40 staged files and seven validation APK checksums verified again after cleanup.

### Android device regression results

| API level | Native library | Compose sample | Isolated LocalTell |
| --- | --- | --- | --- |
| 26 | 74 passed | 44 passed, 1 skipped | 21 passed, 1 skipped |
| 35 | 74 passed | 45 passed | 22 passed |

The API 26 skips were notification-permission tests that require Android 13 or later. Both native runs passed the strict 129 MiB Manual Backup restore, the historical Dropbox retry, and the biometric recovery and single-use grant regressions. Both Compose runs passed the strict first-connection unlock and restore review. Android tests used isolated emulators and synthetic inputs.

The replayable artifact and ABI evidence is in the candidate staging directory. The `SHA256SUMS` manifest covers both distribution coordinate sets. APK hashes and individual test logs are under `results`.

### Review and release gates

Review the feature branch and verify the staged file checksums before release approval. Authorized live Dropbox testing and physical-device biometric checks remain release gates. Signing and publishing to Maven Central and verifying the public JitPack build require the separate release approval.

```sh
cd "$HOME/ar-dropbox-sync-encrypted-only"
git status --short --branch
git diff --name-status 1.6.0..HEAD
git ls-remote origin refs/heads/feature/encrypted-only-restore

cd "$HOME/ar-dropbox-sync-1.6.1-candidate"
sha256sum -c SHA256SUMS
```

## 1.6.0 candidate authorization handoff

Production source `796b79aae776fb329bebc7713b39ac73370d1ea6` on `feature/file-based-manual-backup`. The reviewed baseline was `37250a15061896c3273281fe5772dd8d56cc7c2f`. Tests and documentation are committed separately.

- **High, fixed.** `ManualBackupPasswordManager.kt` verified the host token on the I/O dispatcher, but a result could wait for delivery while the host revoked that token. File encoding and decoding now recheck cancellation and the original generation before delivering a prepared file, password prompt or failure. The unpublished workspace is removed on revocation or cancellation. File operations check the original token after acquiring the saved-password vault lock. The byte path also checks caller cancellation before delivery and wipes an undelivered result.
- **Medium, fixed.** `ManualBackupFiles.kt` left a prepared handle borrowable if cleanup deleted the file and then failed to remove its directory. A close attempt now retires the handle immediately, and a later close can retry deletion.
- `ManualBackupFilesTest.kt` queues the I/O continuation until the test revokes the token or cancels the coroutine. Against the reviewed production code on API 35, three of nine file tests failed as expected. Encoded and historical decoded results were delivered after revocation, and partially closed output was still borrowable. The final test set also covers password prompts, storage failures, an immediate new unlock, vault contention and retained credentials.
- Existing Compose delivery and historical retries retain the captured host token. Native biometric proofs remain tied to the host generation, policy, target and review. Dropbox reset acceptance guards the durable local transition and allows existing recovery to preserve a reset that has already committed. The file guide documents host checks during export and final restore, private staging and the effect of already-open external streams.

### Repository build and static checks

The full `test lint assembleDebug assembleRelease` rerun passed in 12 minutes 13 seconds. It ran 109 JVM tests across `sync-core` (75), `sync-crypto` (21) and `dropbox-sync` (13). During the first run, the 256 MiB encrypted round trip returned `STORAGE` while the host was running out of space. The full rerun after storage recovery passed. The sample also built debug and minified release against each isolated coordinate set. The translation validator checked all 184 Tamil and 184 Sanskrit resources. Git whitespace validation passed against the reviewed baseline.

The separate 96 MiB Java heap runs passed all 11 large Dropbox tests and both manual file tests. The manual tests each restored 135,266,304 bytes. Compressed encryption produced 104,980,318 bytes in 14.549 seconds with 585,470,208 peak workspace bytes. Uncompressed encryption produced 135,268,429 bytes in 10.343 seconds with 405,801,037 peak workspace bytes. These restricted-heap fixtures differ from the cross-version compression fixtures below.

### Local artifact and ABI checks

Built `sync-core`, `sync-crypto`, `dropbox-sync` and `dropbox-sync-compose` at version `1.6.0` in isolated local repositories for `io.github.actionanand.ar` and `com.github.actionanand.ar-dropbox-sync`. Both source sets contained 41 Kotlin files that matched the production commit byte for byte. Verified all 40 manifest entries, covering the primary binaries, POMs, Gradle metadata, sources and Javadoc. The manifest is `.gradle/handoff160-SHA256SUMS`, with SHA-256 `3c29b03dfb12a1ae947335ccaa9d915ee135233862e26bfeb43126eee2cb1819`.

| Module | Maven Central coordinate SHA-256 | JitPack coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `88d2884670f718c32980ff3548ab1a590a9eeb073ab549aabbb649f93612b67d` | `93f273a12d8c351c6e60c7ecd85cf30d474916ea16e6afe12b7775ee057d36c5` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `00196a4febbd8dfbf8e4d16dba2242424c6552234dbb6941d96688353e64c17f` | `00196a4febbd8dfbf8e4d16dba2242424c6552234dbb6941d96688353e64c17f` |
| `dropbox-sync-compose` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` |

The `javap -public -s` comparison retained all 341 public JVM descriptors across the 22 checked classes in the published 1.5.0 API. An existing Java client compiled against published 1.5.0 linked and restored its encrypted fixture against both staged coordinate sets.

### Android instrumentation

The full native runs passed 70 tests on API 26 in 325.914 seconds and 70 on API 35 in 324.502 seconds. The sample's full API 35 run passed all 45 tests in 586.794 seconds. Two separately run API 35 Compose cases also passed, covering delayed manual authorization, historical passwords and schedule/network menus. Installation required replacing an earlier debug-signed copy of the synthetic native test package on the disposable API 35 emulator.

The first full API 26 sample run had 42 passes, one Android 13 notification-permission assumption skip and two failures. `protectedManualControlsRetireDelayedRequestsAndHistoricalPassword` hit an off-main-thread Android dialog construction from the Compose test clock. It passed the focused retry in 13.254 seconds. `firstConnectionUnlocksAndOffersRestoreWithoutAnotherSync` timed out waiting for the second review prompt. A complete rerun on the same APK, with the competing Android compression run stopped, passed 44 tests in 500.958 seconds with the same platform skip. Both previously failing cases passed in that run.

### Isolated LocalTell build

Built LocalTell at `9c1b8031511a89eb3fa3ceda7e8a4ae3c6bf4fc5` with an external Gradle initialization script and the exact candidate binaries. All four resolved SHA-256 values matched the stage in both debug and release runtime configurations. The host configuration keeps its existing `.bklt` format and production settings. The encrypted debug APK uses `com.actionanand.localtell.app.debug`, version `1.0.39-debug` (50), and `/localtell-library-test-backups`.

The LocalTell JVM suite reported 323 passes and one skip, and the host Python suite passed 54 tests. The JVM skip requires Windows symlink creation privileges. Lint, debug APK, instrumentation APK, minified release APK and release AAB built successfully. The initial AAB packaging stopped because the host disk filled. Packaging completed after reclaiming generated staging data. The debug signer certificate SHA-256 was `f4886b98a6fbcd50589fea6c0d2f50a427a2eb10943aea15716228983bfaf8ff`.

The full LocalTell runs passed 22 tests on API 35 in 214.894 seconds and 22 on API 26 in 151.657 seconds. The suite exercised the actual manual Backup & Restore screen and original-password recovery, saved-password reuse, credential isolation, transactional restore, backup bounds and sync settings. Dropdown and host authorization cases were exercised in the sample and native library suites. The LocalTell snapshot does not enable biometric reset, which is exercised separately in the headless Android fixture. The geography asset hash matched across both APKs and the AAB. The native-symbol check emitted warnings for the already packaged `libandroidx.graphics.path.so` on four ABIs.

APK `.gradle/handoff160-validation/LocalTell-1.6.0-encrypted-debug.apk`, SHA-256 `69f19fefdcaba7737854db7cc7c8aa6eb20357481688a7bd7e8477b6d32caebf`. This validation build uses a synthetic Dropbox key. Live testing requires an authorized isolated test configuration.

### Angular bridge review

Reviewed `angular-lib-demo` at `3daf95587d5e4ad9c4cc78bcb3141e904fd10aea`. The Dropbox plugin checks native account generation, keeps reviews tied to the verified session and cancels by the facade's exact operation ID. The manual plugin obtains the dataset generation from the native host and stores its own opaque references per plugin instance. It checks the reference after successful encode/decode and clears its registry and cancels its coroutine scope when the plugin is destroyed. The web manual path handles its own browser save, restore and password flow.

The existing Android manual plugin calls the unguarded password and byte-array APIs. Its native generation check before a vault call does not guard the library's eventual atomic credential commit if authorization changes during the wait. Adoption of generation-bound commits should pass the captured native `BackupAuthorization` to the guarded APIs. The bridge also stages manual imports and exports through Base64 and caps transfers at 64 MiB before encoding. Larger native files and optional biometric reset require explicit bridge integration using native prepared handles and native proofs. The existing JavaScript consent field records reset confirmation only. It supplies no proof of native biometric authentication.

An isolated Angular build compiled `backup-core`, `dropbox-sync` and `manual-backup`. The Chromium suites passed 91 Dropbox Sync and 15 manual backup tests. Initial runner attempts stopped before executing tests because Vitest could not write through the dependency junction and Playwright could not find Chromium at its default path. The passing runs used an isolated writable dependency directory and the cached headless browser.

Both actual native plugin source trees compiled inside the isolated Capacitor fixture against the hash-matched candidate. Its runtime classpath included `sync-core`, `sync-crypto` and `dropbox-sync`, with no Compose dependency. API 35 passed five of seven default fixture cases in 54.593 seconds. The two sensor-dependent cases were skipped by default for dedicated enrolled-device runs. The passing cases covered an authorization reference in the actual Angular manual plugin across native revocation and WebView recreation, a recreated WebView observing the existing cloud operation, and a native round trip exceeding 128 MiB.

The enrolled API 35 emulator displayed the native biometric prompt and completed its manual-vault reset test in 20.498 seconds using the emulator fingerprint sensor. The test verified the reset proof was single-use and the original password still opened an older backup. The dedicated background and Activity recreation test passed in 10.786 seconds, preserving the existing credential and releasing the interrupted request. An initial focused lifecycle invocation omitted the fixture's biometric argument and was skipped. The recorded passing run supplied the argument.

### Compression rerun on the staged artifacts

Reran the four synthetic fixtures against the published 1.5.0 byte API and both 1.6.0 APIs from the verified stage. Omitted `compressionEnabled` was asserted to be `true`. Compressed encrypted ARDS v3 sizes were identical across all three write paths. Savings below use the uncompressed file API output as the denominator. The other uncompressed outputs use ARDS v1 and the file API uses segmented ARDS v2.

| Synthetic input | Original bytes | Encrypted with compression, all paths | Uncompressed encrypted, both byte APIs | Uncompressed encrypted, file API | File write savings |
| --- | ---: | ---: | ---: | ---: | ---: |
| 10,000 financial transactions | 1,526,550 | 154,661 | 1,526,607 | 1,526,643 | 89.869% |
| 100 locations and 500 journeys | 59,038 | 7,976 | 59,095 | 59,115 | 86.508% |
| JPEG receipt attachments | 6,133,196 | 6,121,499 | 6,133,253 | 6,133,353 | 0.193% |
| Mixed 129 MiB fixture | 135,266,304 | 128,144,519 | 135,266,361 (JVM) | 135,268,429 | 5.266% |

| Synthetic input | Android write seconds, 1.5 byte / 1.6 byte / 1.6 file, compressed | Android write seconds, same order, uncompressed | File heap delta in MiB, compressed / uncompressed | File temporary space in MiB, compressed / uncompressed |
| --- | --- | --- | --- | --- |
| Transactions | 2.918 / 2.547 / 6.969 | 3.478 / 2.881 / 4.640 | 4.68 / 15.98 | 2.95 / 4.37 |
| Locations and journeys | 2.981 / 2.319 / 4.700 | 2.816 / 2.448 / 4.619 | 5.02 / 4.78 | 0.07 / 0.11 |
| JPEG attachments | 2.592 / 2.644 / 4.874 | 2.297 / 2.291 / 4.564 | 16.84 / 20.11 | 29.21 / 13.70 |
| Mixed fixture | 19.691 / 11.673 / 15.743 | OOM at 4.372 / OOM at 3.662 / 8.123 | 23.15 / 26.16 | 624.62 / 387.00 |

On the mixed fixture, the compressed byte writers added about 522 MiB of sampled Java heap. Their uncompressed Android attempts added about 525 MiB before failing. The 1.5.0 and 1.6.0 JVM fallback uncompressed writes took 56.769 and 103.256 seconds on the loaded host and added about 393 MiB each. Time is a measured observation, with builds and emulator work competing for the same host. The benchmark samples Java heap and private temporary usage and does not measure whole-process resident memory.

Forty of 48 Android cross-format read cases matched the input SHA-256. Two reads were correctly rejected by the 64 MiB legacy ARDS v1 file-reader limit and six 129 MiB byte-reader cases exhausted the Android heap. All 12 large JVM fallback reads matched the original SHA-256, including both 1.5.0 reads of 1.6.0 file output. All successful Android reads checked the complete restored payload, including both API directions and both settings for the three smaller fixtures. Random salts and nonces make encrypted-file hashes vary. Inputs, per-path read and write timings, heap, temporary usage and error outcomes are in `.gradle/compression-handoff/comparison-results.json`. The last ADB export was short on the host. A later staged pull matched the full on-device file hash before the final two JVM reads were accepted.

### Physical and live release gates

Live Dropbox backup, restore, reset and interrupted-transfer recovery remain pending. No authorized isolated Dropbox test credentials were available. Physical Android biometrics and a production-signed in-place LocalTell upgrade also remain pending. An enrolled emulator and a debug-signed LocalTell APK exercise different environments from these gates.

The candidate is ready for physical-device validation. The ordinary LocalTell and Angular checkouts remained clean. Use the exact feature-branch commit for [hosted Android validation](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/validate.yml?query=branch%3Afeature%2Ffile-based-manual-backup).

## 1.6.0 compression regression comparison with published 1.5.0

Compared the published Maven 1.5.0 binaries with the hash-verified 1.6.0 candidate from `4a31cf1695ed00abb70b2bff29dd3b5212f37765`. The same API 35 emulator, test app, saved synthetic password and original files were used for both versions. The trial used the public manual manager byte APIs in both versions and the new file APIs in 1.6.0. The compressed cases exercised omitted `compressionEnabled` and explicitly asserted its default is `true`. Production code, dependencies, formats and candidate binaries were unchanged.

The fixtures contain 10,000 synthetic financial transactions, 100 saved places and 500 journeys, 48 distinct synthetic 384 × 640 JPEG receipts, and a 129 MiB mixed file consisting of 96 MiB of seeded incompressible bytes plus 33 MiB of the first three fixtures. They use no application or personal data.

| Synthetic payload | Original bytes | Compressed encrypted bytes on all three paths | Reduction from original | Uncompressed encrypted bytes, both byte paths | Uncompressed encrypted bytes, 1.6.0 file |
| --- | ---: | ---: | ---: | ---: | ---: |
| Financial transactions | 1,526,550 | 154,661 | 89.869% | 1,526,607 | 1,526,643 |
| Saved locations and journeys | 59,038 | 7,976 | 86.490% | 59,095 | 59,115 |
| JPEG receipts | 6,133,196 | 6,121,499 | 0.191% | 6,133,253 | 6,133,353 |
| Mixed 129 MiB | 135,266,304 | 128,144,519 | 5.265% | 135,266,361¹ | 135,268,429 |

Each compressed output used ARDS v3 and had exactly the same size across all three paths. The uncompressed byte paths used ARDS v1. The uncompressed file path used the existing bounded-memory ARDS v2 record envelope. Its extra 20 to 2,068 bytes are framing and authentication overhead. Ciphertext hashes were excluded from the comparison because encryption uses random salts and nonces.

¹ Both Android uncompressed byte writers ran out of memory on the 129 MiB input, even with a 576 MiB large heap. The exact Maven `sync-crypto` JVM binaries produced the stated 135,266,361-byte archives from the same input using their public byte API and a 1,536 MiB JVM heap. JVM encode took 2,234 ms for 1.5.0 and 2,149 ms for 1.6.0, with about 393 MiB of additional sampled Java heap in each run.

### Runtime and space

Elapsed time includes local source reads and saving the encrypted result. The file manager also performs private staging and verification during encoding. Heap is the peak observed Java-heap increase above the pre-operation sample. Temporary space is sampled library cache usage, excluding the original and exported files. These are single-run measurements, sampled every 8 ms. They do not measure native memory or exact allocation peaks.

| Payload | 1.5.0 byte encode ms, compressed / uncompressed | 1.6.0 byte encode ms, compressed / uncompressed | 1.6.0 file encode ms, compressed / uncompressed | Sampled heap increase MiB, 1.6.0 byte → file, compressed / uncompressed | Temporary cache MiB, file, compressed / uncompressed |
| --- | ---: | ---: | ---: | --- | ---: |
| Financial transactions | 72,266² / 2,499 | 1,947 / 1,820 | 3,683 / 3,648 | 7.75 → 4.55 / 9.45 → 15.71 | 3.35 / 3.91 |
| Saved locations and journeys | 2,247 / 1,935 | 1,824 / 1,840 | 3,617 / 3,597 | 4.65 → 6.13 / 2.62 → 4.57 | 0.07 / 0.11 |
| JPEG receipts | 1,940 / 2,028 | 1,965 / 1,804 | 3,822 / 3,663 | 49.18 → 16.63 / 35.20 → 20.08 | 29.21 / 17.55 |
| Mixed 129 MiB | 7,183 / Android OOM | 5,292 / Android OOM | 8,160 / 12,796 | 535.24 → 34.26 / Android OOM → 20.27 | 624.62 / 387.00 |

Both byte writers recorded zero library-cache scratch across the successful cases. The 1.5.0 byte writer's sampled heap increases, compressed / uncompressed, were 7.69 / 12.45 MiB for transactions, 4.63 / 2.59 MiB for locations and journeys, 49.18 / 35.20 MiB for receipts, and 521.40 MiB for compressed mixed content.

² The published compressed transaction encode took 2,081 ms on repeat and 2,016 ms in a preliminary pass. All runs produced 154,661 bytes. The first timed pass's 72,266 ms was an outlier with an unconfirmed cause.

### Restore interoperability

On Android, 40 of 48 cross-restore attempts matched the input SHA-256. All 36 smaller-payload combinations matched, including the published byte reader restoring candidate file archives and the candidate file reader restoring both versions' byte archives. The mixed file had four matching Android cross-restores. The candidate file reader restored both versions' large compressed byte archives in 3,244–4,261 ms with 22.1–31.0 MiB of additional sampled Java heap and 368.5–372.1 MiB of sampled cache. Both byte readers restored the candidate's large uncompressed ARDS v2 file in 13,873–13,995 ms.

Six mixed-file Android byte reads reached the emulator's heap limit. Both exact Maven JVM readers restored all six large archive variants with the expected SHA-256, for 12 matches across the fallback matrix. The Android file reader returned `TOO_LARGE` for both large uncompressed ARDS v1 byte archives, preserving the existing 64 MiB stored ceiling for that legacy format.

The smaller successful Android byte restores took 1,705–1,963 ms. File restores took 1,996–2,659 ms apart from one 78,743 ms compressed receipt restore. That case took 1,851 ms on repeat and returned the same payload hash. The cause of the first timing outlier is unconfirmed.

| Payload | Original and restored SHA-256 |
| --- | --- |
| Financial transactions | `59d26986552deeb5d2b4163eb2394901ced10b5a1ed8a4453a61e96231467376` |
| Saved locations and journeys | `2e69324672181b93e1fe8e0ca4c6ecf8442aea569c1cd54b98152ec17306bc91` |
| JPEG receipts | `1d245643f3553da28e774ea425854b272056b904da5669a0af5c7031aae4f633` |
| Mixed 129 MiB | `fdf116060fd61ca8afc527a2477906e173df3188b8a595470aa3cd93f123692d` |

An initial byte restore received a five-byte input after Windows ADB stdin stopped at the legacy text EOF byte. Direct binary transfer with SHA-256 verification corrected the harness. The isolated raw data and fixture scripts are under `.gradle/compression-compare`.

## 1.6.0 final authorization, biometric lifecycle and dropdown pass

Reviewed base `8473218dfed267bd028838a7d133ddf8e7ea1eb0`. Production source `4a31cf1695ed00abb70b2bff29dd3b5212f37765` on `feature/file-based-manual-backup`. This report is recorded separately from the artifact source.

| Changed files | Behavior |
| --- | --- |
| `dropbox-sync/…/BackupAuthorization.kt`, `ManualBackupPasswordManager.kt` | Add guarded byte-array encoding and restore decoding. Recheck the original token during processing and before handing back the result. Clear undelivered bytes on cancellation or revocation. |
| `dropbox-sync-compose/…/ManualBackupControls.kt` and its English, Tamil and Sanskrit `strings.xml` | Guard snapshot and document callbacks, historical password retries, output delivery and setup continuation with the original token. |
| `dropbox-sync/…/BiometricBackupReset.kt` | Release a verified proof when dispatch discards it, and detach the lifecycle observer when the proof is consumed. Keep the existing strong native prompt and cloud reset protocol. |
| `dropbox-sync-compose/…/DropboxDialogs.kt` | Clear open menu state when the control is disabled. Preserve the measured width, option rows and selected icon. |
| `ManualAuthorizationTest.kt`, `DropboxDialogsComposeTest.kt` | Cover committed setup, revocation across delayed host callbacks, historical retries and the shared dropdowns. |
| `documentation/BIOMETRIC-RESET.md`, `documentation/MANUAL-BACKUPS.md`, `documentation/TEST-REPORT.md` | Document configuration and guarded APIs, and record candidate validation. |

The file-based codecs and the Dropbox background engine did not change in this pass. Legacy ARDS v1 retains its 64 MiB stored ceiling on the file API. A consumed biometric proof still leaves any accepted cloud reset in the existing durable recovery journal.

Both focused API 35 Compose tests passed in 43.180 seconds. They exercised revocation with suspended snapshot and document selection callbacks, retired historical-password retries, a successful fresh restore, all four dropdown controls, Android Back, disabled and re-enabled menu state, and the existing language and theme combinations. The Android debug and instrumentation APK builds succeeded.

<details>
<summary>Exact changed paths</summary>

```text
documentation/BIOMETRIC-RESET.md
documentation/MANUAL-BACKUPS.md
documentation/TEST-REPORT.md
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxDialogs.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/ManualBackupControls.kt
dropbox-sync-compose/src/main/res/values-sa/strings.xml
dropbox-sync-compose/src/main/res/values-ta/strings.xml
dropbox-sync-compose/src/main/res/values/strings.xml
dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/ManualAuthorizationTest.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupAuthorization.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BiometricBackupReset.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/ManualBackupPasswordManager.kt
sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DropboxDialogsComposeTest.kt
```

</details>

### Final candidate artifacts

All 40 files in `.gradle/final160-SHA256SUMS` verified. The manifest SHA-256 is `3fc263229617260d1a4cf8a543185e2c173a93edee11ed5d05680e2e70061ef3`. Both isolated repositories contain four primary binaries with their POMs, Gradle module metadata, sources and Javadoc archives. Each coordinate group includes 41 Kotlin source files that matched the pinned production commit byte for byte, including the shared dropdown and guarded authorization code.

| Module | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `88d2884670f718c32980ff3548ab1a590a9eeb073ab549aabbb649f93612b67d` | `93f273a12d8c351c6e60c7ecd85cf30d474916ea16e6afe12b7775ee057d36c5` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `24d0813e8e0c5bfad45a6408ddcb08f9cc12e419ff11829922b8eea66ec63223` | `24d0813e8e0c5bfad45a6408ddcb08f9cc12e419ff11829922b8eea66ec63223` |
| `dropbox-sync-compose` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` | `011234a899df4b4bd3e62da4197affde2cbb41e6d8cbc8260916a5ceabca50bb` |

The ABI audit retained 341 checked public JVM descriptors in 22 classes against the actual published 1.5.0 binaries. A Java client compiled against 1.5.0 restored its encrypted test payload with each staged coordinate group.

The sample debug and minified release builds passed against both coordinate groups. The isolated LocalTell checkout used `9c1b8031511a89eb3fa3ceda7e8a4ae3c6bf4fc5`. Its debug and release runtime classpaths matched all four Central-coordinate checksums. Lint, the debug and instrumentation APKs, the minified release APK and the release bundle built successfully. The LocalTell JVM suite had 323 passes and one symlink-test skip. All 54 Python host tests passed. Its debug validation APK is `.gradle/final160-validation/LocalTell-1.6.0-encrypted-debug.apk`, SHA-256 `ee83c6519d58c4a95c71e93667e4cf2d177b0dc8fd05735f183fa74b05b5e55f`. The native symbol check reported missing embedded symbols for four AndroidX graphics library variants.

The headless Capacitor debug and instrumentation builds resolved the three native 1.6.0 modules and matched their Central-coordinate hashes. Its runtime graph contained no Compose modules. An initial isolated fixture compile attempted to access a runtime-only codec dependency. Replacing that fixture call with the public restore API fixed compilation with the same artifacts.

The repository `test lint assembleDebug assembleRelease` invocation succeeded. Its JVM suites recorded 109 passes with zero failures or skips across 75 core, 21 crypto and 13 Android-library cases. The 21 crypto tests also passed on a forced rerun.

The 96 MiB heap runs passed all 11 large Dropbox tests and both manual file cases. Each manual case restored 135,266,304 bytes with a matching fingerprint. Compressed encrypted output was 104,980,318 bytes and the round trip took 17.893 seconds. Uncompressed encrypted output was 135,268,429 bytes and took 11.429 seconds.

### Device results

| Suite | API 35 | API 26 |
| --- | --- | --- |
| Native library | 64 passed in 368.727 s | 64 passed in 316.744 s |
| Sample Compose and Android UI | 44 passed in 549.400 s | 43 passed and one API 33+ notification test skipped in 481.210 s |
| Isolated LocalTell | 22 passed in 150.345 s | 21 passed and one API 33+ notification test skipped in 134.701 s |
| Headless Capacitor | 4 passed, 2 opt-in native prompt cases skipped in 38.175 s | Not run |

The two supplemental regressions ran separately from the full suites. The delayed vault test passed in 4.129 seconds on API 35 and 3.788 seconds on API 26. The dropdown test passed on both APIs after sending a touchscreen-source event and waiting for dismissal. It also verified Activity recreation, a 1.35 font scale, and the anchor width after rotating to landscape. The final focused times were 6.159 seconds on API 35 and 4.624 seconds on API 26. The first supplemental installation hit a debug-signature mismatch. Reinstalling only synthetic library and sample test packages on the disposable emulators resolved it. The initial injected outside tap left the popup open on API 26. The test input and wait changed before the successful rerun. Production popup behavior was unchanged between those runs.

The headless fixture round-tripped an incompressible 135,266,304-byte file through the real Android manual manager. The stored file was 135,309,746 bytes and the matching restore took 14.061 seconds including export. The focused enrolled-emulator AndroidX prompt test passed in 17.329 seconds. The fingerprint HAL recorded one rejected and one accepted scan. The test verified a single-use manual reset and old-backup restoration using the original password. A separate 10.331-second native prompt test confirmed that backgrounding and Activity recreation canceled pending authentication, freed prompt ownership and preserved the credential. The first enrollment driver ran before Android Settings had an accessibility root. The retry waited for the confirmation window and enrolled a synthetic fingerprint.

The isolated LocalTell APK installed on API 26 and API 35 matched the verified APK hash. The ordinary LocalTell checkout was untouched.

### Release gates

Live Dropbox with an authorized isolated account, physical biometric verification, a representative production-signed upgrade and independent Angular Backup UI validation remain open. Dedicated physical low-memory measurement and API 33, 34 and 36 instrumentation were unavailable. Device-specific biometric lockout and enrollment changes remain unverified on physical devices.

## 1.6.0 file-based manual backups and biometric recovery

Implementation source `39db178937bf34746dff931e11354348b67b9196` on `feature/file-based-manual-backup`, based on `9f14caf7d309b7df6c8dd39a8973e4a14deff311`. The report is kept in a separate documentation commit.

### Contracts under validation

- The existing byte-array manual APIs, password policy, Keystore credential scopes, Dropbox operation ownership, compression default and portable formats remain available. The new manual file APIs use verified private output with explicit close and reuse the existing raw, ARGZ and ARDS codecs. ARDS v2 and v3 use bounded record-based processing. Legacy v1 retains its whole-array authenticated decoder, capped at 64 MiB stored on the new file path.
- Guarded password mutations capture the original coordinator token. The credential mutex and cross-process file lock are acquired before the authorization monitor. Validation, Keystore work and fsync happen before the short coordinated rename. Cancelling or revoking before rename leaves the previous record authoritative. If rename wins, guarded completion reports the committed result.
- Biometric recovery is optional. AndroidX Biometric 1.1.0 uses a resumed `FragmentActivity` and `BIOMETRIC_STRONG`. A grant is bound to one native request, the original host authorization and exact credential target. Dropbox also binds the account generation and reviewed backup set. The grant expires after 60 seconds, is single-use and is invalidated by lifecycle exit or disabling the host preference. The Compose panel keys saved restore reviews to the sync session and keeps biometric prompts and grants in transient state.
- A manual reset changes future manual exports. A Dropbox reset retains explicit review, confirmation, revision-conditional deletions and verified backup creation. Its durable journal acceptance is the first local commit. Network work runs outside the host authorization lock and committed remote work remains recoverable through the existing resume path. Existing ordinary reset methods stay available.

| Host, device or operation state | Biometric reset action |
| --- | --- |
| Policy absent, scope excluded or no credential eligible for reset | Hidden |
| Host preference disabled | Visible and disabled |
| Strong authentication unavailable or not enrolled | Visible and disabled |
| Conflicting operation active | Visible and disabled |
| Eligible host and device in the active foreground | Native prompt, followed by the existing password flow after verification |
| Authentication canceled, failed or locked out | No credential change. A new eligible request or existing recovery flow is available. |

[File ownership and Capacitor handoff](FILE-MANUAL-BACKUPS.md) · [Biometric API and examples](BIOMETRIC-RESET.md)

<details>
<summary>Changed files</summary>

```text
README.md
documentation/BIOMETRIC-RESET.md
documentation/FILE-MANUAL-BACKUPS.md
documentation/MANUAL-BACKUPS.md
documentation/TEST-REPORT.md
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/BiometricResetAction.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxSyncPanel.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/ManualBackupControls.kt
dropbox-sync-compose/src/main/res/values-sa/strings.xml
dropbox-sync-compose/src/main/res/values-ta/strings.xml
dropbox-sync-compose/src/main/res/values/strings.xml
dropbox-sync/build.gradle.kts
dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/ManualAuthorizationTest.kt
dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/ManualBackupFilesTest.kt
dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/ProviderRecoveryLifecycleTest.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupAuthorization.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BiometricBackupReset.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DeviceStore.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/ManualBackupFiles.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/ManualBackupPasswordManager.kt
dropbox-sync/src/test/kotlin/com/actionanand/ar/dropboxsync/LargeManualBackupFilesTest.kt
gradle.properties
```

</details>

### Isolated Maven artifacts and binary compatibility

Final candidate repositories are `.gradle/backup160-central` and `.gradle/backup160-jitpack`. All 40 entries in `.gradle/backup160-SHA256SUMS` verified. The final manifest SHA-256 is `87aea339f3906585349fc1f05a7e6819d2aa9c39f19efc914d3ef590dd948ef8`. Each coordinate group's 41 archived Kotlin sources matched `39db178937bf34746dff931e11354348b67b9196` byte for byte. The Compose artifacts were restaged after the Activity recreation correction. All 30 other artifact entries matched the initial manifest byte for byte. The primary packages, POM dependencies, module metadata, source archives and Javadoc archives were checked. Offline Dokka emitted warnings about external package lists and produced the Javadoc archives.

| Module | Maven Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `88d2884670f718c32980ff3548ab1a590a9eeb073ab549aabbb649f93612b67d` | `93f273a12d8c351c6e60c7ecd85cf30d474916ea16e6afe12b7775ee057d36c5` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `853533137bc17b9c8aabe420bafdf5a7c9a4573c7ae7edbc523341cfae434317` | `853533137bc17b9c8aabe420bafdf5a7c9a4573c7ae7edbc523341cfae434317` |
| `dropbox-sync-compose` | `e033946963ac01a2be9e5b9da740bb2aad218f52850fb34310bb419c004a8b1e` | `e033946963ac01a2be9e5b9da740bb2aad218f52850fb34310bb419c004a8b1e` |

The ABI comparison against the actual published Maven Central 1.5.0 binaries retained 341 checked public JVM descriptors across 22 classes. The two Maven Central-coordinate JVM JARs matched the corresponding published 1.5.0 binaries byte for byte. A Java client compiled against published 1.5.0 linked and round-tripped an encrypted backup with both candidate coordinate groups.

The sample consumer assembled debug and minified release against both restaged coordinate groups. Compose and sample lint passed after the Activity recreation correction. The isolated headless Capacitor build resolved the candidate `dropbox-sync`, `sync-core` and `sync-crypto` binaries at 1.6.0 and verified their primary hashes against the final Central-coordinate entries above. Its debug runtime dependency graph had no Compose modules.

The isolated LocalTell source is `9c1b8031511a89eb3fa3ceda7e8a4ae3c6bf4fc5`. Its final debug and release runtime classpaths matched all four Central-coordinate hashes. Its JVM suite had 323 passes, one symlink-test skip and zero failures across 324 tests. Its 54 Python host tests passed. The new Kotlin documentation examples compiled in the isolated debug source set. Lint, debug APK and instrumentation APK builds, the minified release APK and the release bundle completed. The geography artifact matched across all package types. The native-symbol check reported missing embedded symbols for four AndroidX graphics library variants.

The isolated LocalTell validation APK is `.gradle/backup160-validation/LocalTell-1.6.0-encrypted-debug.apk`, SHA-256 `181136162f87aa9c04e939d2fc8aaf5dd7738fe88ebe94af8022a643fb6959ba`. Both installed packages matched that hash.

### Native biometric validation

The verified headless Capacitor APK opened AndroidX BiometricPrompt on API 35 in an enrolled emulator. The emulator's fingerprint HAL recorded one rejected scan and one accepted scan. The focused instrumentation test passed in 36.186 seconds and verified that a successful prompt could commit one manual password reset, that the grant could not be reused, and that a historical backup still decoded only with its original password. The system redacted the biometric window in the screen capture. The test used an emulated sensor. The cloud reset regression tests use test-issued grants and a scripted provider.

The headless API 35 suite completed in 125.692 seconds. It had four passes and one assumption skip for the separately executed sensor test. The actual Android manual manager compressed, encrypted and restored a 135,266,304-byte synthetic file with matching fingerprints. The stored file was 135,309,746 bytes. Export and restore took 51.622 seconds. This was a native file round trip through the Maven artifact, with no bulk data in the WebView.

The final Compose AAR contains all seven new biometric labels in English, Tamil and Sanskrit. The environment supplied API 26 and API 35 emulator images. API 33, 34 and 36 instrumentation remains unexecuted.

### JVM, memory and build results

The repository `test lint assembleDebug assembleRelease` run completed. The 109 JVM tests comprised 75 core tests, 21 crypto tests and 13 Android-library JVM tests. The existing 11 large Dropbox tests and both new large manual file tests passed on separate reruns with a 96 MiB JVM heap.

| Restricted-heap manual file case | Original and restored bytes | Stored bytes | Elapsed | Test workspace bytes |
| --- | ---: | ---: | ---: | ---: |
| Compressed and encrypted | 135,266,304 | 104,980,318 | 10.437 s | 585,470,208 |
| Uncompressed and encrypted | 135,266,304 | 135,268,429 | 6.592 s | 405,801,037 |

Both manual cases verified matching content hashes. Test workspace bytes include the fixture source and intermediate codec outputs. The heap restriction applies to the JVM tests. Peak Android process memory was not measured.

### Serial Android device results

| Suite | API 35 | API 26 |
| --- | --- | --- |
| Native library, corrected suite | 63 passed in 755.271 s | 63 passed in 512.921 s |
| Sample Compose and Android UI | 43 passed in 577.033 s | 42 passed and one API 33+ notification check skipped in 475.479 s |
| Isolated LocalTell | 22 passed in 216.936 s | 21 passed and one API 33+ notification check skipped in 234.011 s |

The native runs used test-only correction `c448d6bae48589386ff5b9f2ffb1929acff0f6ef` and the production native sources that are byte-identical at the final implementation commit. The test APK SHA-256 is `848105cc8c1699d9fd8a8f2f0578be909a99ffc2a156739c3c2c55b6fd8e0a51`.

The staged JitPack sample app has SHA-256 `e5b286c8d879e76c1bb4393092db67e3d0f2d230397583dda8bd9dbaf403199d`. The installed packages on both emulators matched this hash. The unchanged precompiled sample test APK has SHA-256 `db4299c224cc1cc41a49e8c2d86fad4d4d5cb2f006b10025c24b6dfe45bc643e`. A DEX definition check confirmed that the app supplies the candidate Dropbox panel and the test APK does not define a shadow copy. The final API 35 run passed the Change Password reset case that timed out in the preliminary run.

### Preliminary device runs and corrections

- The preliminary native runs on API 35 and API 26 each passed 62 of 63 tests. The new Dropbox test incorrectly expected a fresh reset review to accept a competing backup outside the deletion scope. The engine correctly rejected that review. Test-only commit `c448d6bae48589386ff5b9f2ffb1929acff0f6ef` keeps the competing backup in place and checks the revoked grant against the original review.
- The first API 35 Compose run passed 42 of 43 tests. The existing Change Password reset test timed out after 20 seconds waiting for the initial restore dialog, before exercising password reset. The preliminary API 26 Compose run passed 42 tests, including that case, with the expected API 33+ notification skip. The cause of the API 35 timeout is unconfirmed.
- The first focused biometric attempt stopped at JUnit class validation because an isolated fixture method inferred a non-void return type. Its signature was corrected before retrying Android's prompt. No library or artifact change was needed.
- The first combined Windows Gradle invocation reached lint while a second invocation rewrote debug Kotlin classes. Lint reported a missing class file. The serial lint runs completed, including the Compose and sample rerun after the Activity recreation correction.
- An additional sample test APK rebuild failed when the JVM could not allocate native memory. The sample test sources did not change. The staged JitPack candidate app can run those precompiled tests.

### Release gates

Live Dropbox against an authorized isolated account, a representative production-signed LocalTell upgrade, physical-device biometric verification and independent Angular Backup UI suite validation remain open before publication. The emulated sensor run covers a matching and a nonmatching fingerprint. Device-specific lockout, enrollment changes and the full native prompt lifecycle matrix still need validation. The provider and grant tests use synthetic inputs and no live Dropbox account.

## 1.5.0 Provider backoff across cloud operations

Reviewed base `00b0be5c0148b0d3607aaa7ef73392199042d5d1`. Artifact source `2682ee88813f54ea38d56c0137650a059413fd21` on `feature/background-backup-restore`.

| Changed files | Behavior covered |
| --- | --- |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt` | Apply the existing account-scoped deadline to all bound-account cloud engine operations and connection verification. Clear the local session and skip token revocation during active provider backoff. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxRemote.kt` | Record retry-after once when the Dropbox SDK reports it, including when optional metadata refresh or retention handles the failure internally. |
| `dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/ProviderRecoveryLifecycleTest.kt`, `RecoveryProviderFixture.kt` | Use the existing scripted SDK responses and controlled clock for cross-operation deadlines, nested download failure, password recovery, and offline manual backup and restore. |
| `documentation/SCHEDULING.md`, `documentation/TEST-REPORT.md` | Document the boundary and validation. |

All 13 focused provider lifecycle tests passed on API 35 in 83.983 seconds. The six new tests cover a sync deadline blocking listing, discovery, verification, forced backup, and pending abandonment. They also cover listing and discovery starting a deadline that blocks subsequent sync and restore, one deadline write through nested download handling, and a post-commit refresh failure that preserves backup success. Password setup, rotation, and confirmed reset preserve their recovery states and resume after expiry. The local manual backup and restore round trip and local disconnect succeeded with the network offline during an active provider deadline. The existing scheduled regression verified cancellation and schedule changes preserve the deadline.

All 107 library JVM tests and all 11 large-backup tests under a 96 MiB heap passed. Android lint, debug assembly, minified release assembly, and both instrumentation APK builds succeeded.

### Isolated Maven artifacts

The 40 entries in `.gradle/backoff150-SHA256SUMS` passed verification. Manifest SHA-256 is `de05d3da06d0cae322297f367578c6c8a52a80c5738fc2cd5c34ed6150af61e3`. Each coordinate group's source archives matched all 37 Kotlin files in the pinned commit byte for byte.

| Module | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `88d2884670f718c32980ff3548ab1a590a9eeb073ab549aabbb649f93612b67d` | `93f273a12d8c351c6e60c7ecd85cf30d474916ea16e6afe12b7775ee057d36c5` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `c9cfc9a6371d0cb88482c2605aa9f917588ccaf017c77897f7999631e82fa6eb` | `c9cfc9a6371d0cb88482c2605aa9f917588ccaf017c77897f7999631e82fa6eb` |
| `dropbox-sync-compose` | `ba356da329813031fce2514cad49b08e80e62d623c30a340d0f884044112d1f5` | `ba356da329813031fce2514cad49b08e80e62d623c30a340d0f884044112d1f5` |

The published 1.4.1 ABI audit retained 298 JVM descriptors across 20 classes. All 127 checked descriptors on six Android classes from the reviewed 1.5.0 candidate were also retained. Precompiled 1.4.1 Java and Kotlin consumers passed against both staged coordinate groups.

The sample built debug and minified release APKs against both isolated coordinate groups.

### Android and isolated consumer validation

The native suite passed all 51 tests on API 26 in 209.296 seconds and on API 35 in 627.572 seconds, including the existing WorkManager, upload recovery, password, and connection regressions. On API 35, all 43 sample tests passed in 448.120 seconds, all 21 LocalTell tests passed in 143.040 seconds, and both headless Capacitor tests passed in 13.751 seconds.

The API 26 sample passed 42 tests in 362.820 seconds. It skipped the runtime notification permission test, which requires API 33 or later. All 21 LocalTell tests passed on API 26 in 116.227 seconds.

On API 35, Android stopped a held `dataSync` foreground service at the temporarily shortened platform timeout. The application process survived and the timeout setting was restored.

The isolated LocalTell checkout used snapshot `d71424760ab61d9b704085525f183979977ab8a9`. All 227 archived files matched after accounting for two dependency version substitutions. Its debug and release classpaths matched all four staged Central binary hashes. LocalTell passed 312 JVM tests and 54 Python tests, with one Windows symlink fixture skipped. Lint, debug and instrumentation APK assembly, the minified APK, and the release bundle passed. The ordinary LocalTell checkout remained clean.

The encrypted offline LocalTell validation APK is `.gradle/backoff150-validation/LocalTell-1.5.0-encrypted-debug.apk`, SHA-256 `d4ba0c37b2ff12f36385f244fc28e6d4004e2ae31b9f1a8b85f13ea0f83119e2`. It uses the isolated debug application ID and a placeholder Dropbox App Key.

The headless Capacitor 8.7.1 fixture built debug and instrumentation APKs against the verified `dropbox-sync`, `sync-core`, and `sync-crypto` hashes. Its debug runtime graph contains no Compose modules.

Git whitespace validation passed. The serial device logs are under `.gradle/backoff150-*-api26.log` and `.gradle/backoff150-*-api35.log`.

### Release gates

Live Dropbox validation and a representative production-signed upgrade remain required. The available local Android images cover API 26 and API 35. Platform behavior on APIs 33, 34, and 36 remains unverified.

## 1.5.0 Production upload and connection recovery

Reviewed base `c1812d2d6179e8f7a997ac55a765a170c57991a0`. Artifact source `18df9790f49db2fe6383cb6a4e4d94728ed81fe2` on `feature/background-backup-restore`.

| Changed files | Behavior covered |
| --- | --- |
| `sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupEngine.kt`, `FileBackup.kt` | Stage exact stored bytes before journaling through an optional transport interface. Preserve the existing contracts for providers that use the byte-array or file APIs. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxRemote.kt` | Retain and verify normal and session payloads, resume at the correct boundary, and clean the account's retained source. Remove scoped interrupted codec files on the next engine initialization. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt`, `DropboxSyncState.kt`, `SavedSettings.kt` | Apply account-scoped provider deadlines, retry cold connection verification from validated connectivity, and expose the saved-but-unverified state. |
| `dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxSyncPanel.kt`, `dropbox-sync-compose/src/main/res/values/strings.xml`, `values-ta/strings.xml`, `values-sa/strings.xml` | Display the unverified connection status and allow disconnecting it in all three languages. |
| `dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/NormalUploadRecoveryTest.kt`, `ProviderRecoveryLifecycleTest.kt`, `RecoveryProviderFixture.kt` | Exercise the real SDK transport with scripted responses, real app-private retention, a controlled provider clock, and connectivity and authorization gates. |
| `sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DropboxDialogsComposeTest.kt` | Wait for the historical preview to release the engine and dispatch localized password retry actions through Compose semantics. |
| `documentation/BACKGROUND-OPERATIONS.md`, `documentation/SCHEDULING.md`, `documentation/TEST-REPORT.md` | Document single-upload restart, session checkpoint resume, provider backoff, connection recovery, and validation. |

Normal upload tests covered plaintext and protected byte-array adapters, a protected file adapter, exact stored bytes after transport reconstruction, fixed-name creation and conditional replacement, and verification of an ambiguous commit while retransmission was blocked. Local and remote changes, corrupt bytes, cancellation, insufficient storage, and explicit abandonment preserved the expected journal and recovery files. The rate-limit tests advanced a controlled clock through a long transfer and repeated provider responses. The scheduled test checked that cancellation and a schedule edit leave backoff in force. The cold-start tests exercised wrong network policy, revocation, outstanding refresh during disconnect or account replacement, one discovery observer, and verification with no open observer or upload.

The first test run used an account identifier shorter than the Dropbox SDK permits. A subsequent run passed 11 of 12 cases, with a storage fixture that used a one-byte free-space margin. The corrected 12-case run passed. The next candidate added an upload-stage regression that cancels between retaining the payload and committing the journal and verifies that a new request can upload safely. It also retained the published Kotlin constructor bridge.

The initial API 26 native run passed 44 of 45 tests at `e54358ea283afd384bbad65336368548feb2f0eb`. The failed account-replacement test found that a new refresh could reuse a stale session's rejection while the earlier refresh released the lock. Session changes and engine-busy results are now excluded from refresh coalescing. All 13 focused API 35 tests passed on the rebuilt source in 65.401 seconds.

All 107 library JVM tests, lint, debug assembly, minified release assembly, and both instrumentation APK builds passed. All 11 large-backup tests passed with a 96 MiB heap. The upload-session suite passed the lost-append, expired-session, and compressed payload above 128 MiB regressions, including the confirmed offset and stored content hash. The published 1.4.1 ABI audit retained 298 JVM descriptors across 20 classes. The reviewed 1.5.0 comparison retained 125 descriptors across six Android classes, excluding compiler accessors. The new `UNVERIFIED` enum constant is additive. Kotlin callers with exhaustive source-level connection-status checks need to handle it when recompiling. Precompiled 1.4.1 Java and Kotlin clients passed against both coordinate groups.

### Isolated Maven artifacts

All 40 entries in `.gradle/releaseRecovery150-SHA256SUMS` verified. Its SHA-256 is `af11f26ee859686843a8fbd8afefac03d7b3739de482aa37288d4335e5e7b537`. The 37 archived Kotlin sources in each coordinate group match the production pin byte for byte.

| Module | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `88d2884670f718c32980ff3548ab1a590a9eeb073ab549aabbb649f93612b67d` | `93f273a12d8c351c6e60c7ecd85cf30d474916ea16e6afe12b7775ee057d36c5` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `6c166c20e13b073891ef4293a9a224cb947b28be01462fab84fdf5f01f1e0655` | `6c166c20e13b073891ef4293a9a224cb947b28be01462fab84fdf5f01f1e0655` |
| `dropbox-sync-compose` | `ba356da329813031fce2514cad49b08e80e62d623c30a340d0f884044112d1f5` | `ba356da329813031fce2514cad49b08e80e62d623c30a340d0f884044112d1f5` |

The sample built debug and minified release APKs against both isolated coordinate groups.

### Serial Android instrumentation

The rebuilt native suite passed all 45 tests on API 26 in 184.236 seconds and on API 35 in 240.166 seconds, including account replacement and the existing WorkManager and cancellation regressions. LocalTell passed all 21 tests on API 26 in 118.19 seconds and on API 35 in 133.347 seconds. Headless Capacitor passed both tests on API 35 in 13.658 seconds.

The first API 35 sample run on the final production pin passed 41 of 43 tests in 650.988 seconds. An immediate second preview could run while the first still owned the engine. The Tamil manual recovery fixture timed out waiting for the decoded payload after tapping the password submission button. Fixture commits `b3a38003e6d4a320daa17ad728e136c7c5122e5b` and `07399d0627293e4d15fa738ec5eeecbcdb030944` wait for engine ownership to release and dispatch enabled password actions through Compose semantics. The stored-password and decoded-payload assertions are retained. Both changes affect instrumentation only. The corrected test APK has SHA-256 `e70793f97b69a9d909c18e5e184359653f2efae9b4e6a8fdc0ea01331706c138`.

The corrected sample suite passed 42 tests in 382.171 seconds on API 26. It skipped the runtime notification permission test, which requires API 33 or later. All 43 tests passed in the full API 35 rerun in 438.010 seconds. The device runs are recorded in `.gradle/releaseRecovery150-*-api26.log` and `.gradle/releaseRecovery150-*-api35.log`.

### Isolated consumer validation

The LocalTell fixture used snapshot `d71424760ab61d9b704085525f183979977ab8a9` with two dependency version substitutions in its isolated build file. An external Gradle init script matched all four Central binary hashes on the debug and release classpaths. LocalTell passed 312 JVM and 54 Python tests, with one Windows symlink fixture skipped. Lint, debug and instrumentation APK assembly, and the minified release APK and app bundle passed. The ordinary LocalTell checkout stayed clean.

The offline encrypted validation APK is `.gradle/releaseRecovery150-validation/LocalTell-1.5.0-encrypted-debug.apk`. Its SHA-256 is `c7d9d12e1c6438b84803be2b927742a2053f1cf5b0edfd9e85f3b4c09cab03f1`. It uses the isolated `com.actionanand.localtell.app.debug` application ID and versionCode 48.

The isolated headless Capacitor 8.7.1 fixture built debug and instrumentation APKs. It resolved `dropbox-sync`, `sync-core`, and `sync-crypto` at the verified Central hashes above. The debug dependency graph contains no Compose modules.

Git whitespace validation passed. Dokka produced documentation archives with warnings about unavailable external package lists.

### Release gates

Live Dropbox validation and a representative production-signed consumer upgrade remain required. The local emulator images cover API 26 and API 35. Device behavior on API 33, 34, and 36 remains unverified. The LocalTell validation APK uses an offline placeholder Dropbox key.

## 1.5.0 WorkManager cancellation at retry dispatch

Independently reviewed base `89458476004d07ef9acab2ca2b0416cdac44d1d0`. Artifact source `14b8336f00308b957ad5768d87fa9ef123fcf31f` on `feature/background-backup-restore`.

| Changed file | Behavior covered |
| --- | --- |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupOperations.kt` | Recheck the cancellation marker while holding the claim lock. Record accepted active cancellation before releasing the lock. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt` | Use the request and window identity at claim time and surface cancellation accepted while a retryable error is finalized. Keep the prepared-upload pause and remote commit verification paths. |
| `dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/DropboxSyncWorkerTest.kt` | Gate retry dispatch on either side of the claim, cancel an active worker while delivering a failed upload reply, and reject cancellation during irreversible verification. |
| `dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/BackgroundOperationHardeningTest.kt` | Retain the cold-start cancellation test and match its notification action to the exact worker operation. |
| `documentation/TEST-REPORT.md` | Record the pinned build and validation results. |

The worker tests use the real notification action, WorkRequest UUIDs, ready signals, and controlled release gates. They reinvoke the cancelled request, run an independent request, and verify that an already committed backup can be reconciled without a second upload.

The first focused API 35 run passed 9 of 11 tests. A new verification test was gated inside the verification download and expected the earlier `VERIFYING` stage. The existing cold-start test selected a notification by channel and timed out. Fixture commit `a2ee6152e9ba69b2aa32ac5b6b46def96a3025a3` checks the recorded receipt and the download stage, and matches notification intents by operation ID. The production source is identical to the artifact pin.

The library build passed all 107 JVM tests, Android lint, debug assembly, minified release assembly, and both instrumentation APK builds. All 11 large-backup tests passed with a 96 MiB heap.

### Isolated Maven artifacts

All 40 entries in `.gradle/cancel150-SHA256SUMS` verified. The manifest SHA-256 is `5f8fb40e953c2d94d3fad03a5ba732492f18afce062e0dda8f41cfb40d10b319`. The 37 archived Kotlin sources in each coordinate group match the pinned commit byte for byte.

| Module | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `0c9b0076c5650a34bcf219f67023a8d387fc1285c2fc526de7e56b88077ba02c` | `fa72aa59a0af6edb1dfd6e59752c9f0d21eb15a1437fce3160259fb37094a125` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `b12b5a3a21046991c8f5114db7e705f0a1ad8b8d0cb9316dba0233fd45fd7e21` | `b12b5a3a21046991c8f5114db7e705f0a1ad8b8d0cb9316dba0233fd45fd7e21` |
| `dropbox-sync-compose` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` |

The ABI audit retained 298 published 1.4.1 JVM descriptors across 20 classes. It also matched 173 descriptors across `DropboxSync`, `DropboxSyncWorker`, `BackupOperationOptions`, and `BackupOperationHandle` against the reviewed 1.5.0 artifact. Java and Kotlin clients compiled against 1.4.1 passed with both staged coordinate groups.

The sample built debug and minified release APKs against each isolated coordinate group.

### Serial Android instrumentation

The full native suites passed all 32 tests on API 26 in 187.602 seconds and on API 35 in 433.704 seconds. This covers all four new cancellation cases, the five earlier worker tests, and the cold-start notification test. The API 26 emulator required an ADB reconnect before instrumentation.

The sample passed 42 tests in 378.803 seconds on API 26, with one skip for the runtime notification permission introduced in API 33. All 43 sample tests passed in 454.986 seconds on API 35. LocalTell passed all 21 tests on API 26 in 121.312 seconds and on API 35 in 170.612 seconds. Headless Capacitor passed 2 tests on API 35 in 14.113 seconds. Logs are under `.gradle/cancel150-*-api26.log` and `.gradle/cancel150-*-api35.log`.

### Isolated consumers

LocalTell used archived snapshot `d71424760ab61d9b704085525f183979977ab8a9`. Its isolated dependency declarations select the candidate modules, and the external init script confirmed all four Central-coordinate hashes on the debug and release classpaths. LocalTell passed 312 JVM tests and 54 Python tests. The existing Windows symlink fixture was skipped. Lint, debug and instrumentation APKs, minified release APK, and release bundle builds passed. The geography asset matched across package formats and the symbol check reported four pre-stripped AndroidX graphics binaries.

The offline encrypted validation APK is `.gradle/cancel150-validation/LocalTell-1.5.0-encrypted-debug.apk`, with SHA-256 `5d49febb8ee54df6f7b693907489a8fa687ad54cbcd0ef164965e5b9d1dd4ec9`. It uses `com.actionanand.localtell.app.debug`, versionCode 48, and the isolated encrypted Dropbox test configuration with a placeholder App Key.

The isolated Capacitor 8.7.1 fixture verified the three staged Central-coordinate hashes for `dropbox-sync`, `sync-crypto`, and `sync-core`. Its debug and instrumentation APKs built successfully and its debug runtime graph contains no Compose modules.

Git whitespace validation passed. The ordinary LocalTell checkout remained clean at its original commit.

### Release gates

Live Dropbox transfers and a representative production-signed consumer upgrade remain required. The local device matrix covers API 26 and API 35. Device behavior on API 33, 34, and 36 remains unverified.

## 1.5.0 WorkManager retry identity and lifecycle

Reviewed base `67465a07c610dd619d844ceb60301d8814d73483`. Pinned artifact source `92ff14e1e408ce271f3e13d9aa455fc9ff1c3f2b` on `feature/background-backup-restore`.

| Changed file | Behavior covered |
| --- | --- |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/SyncWork.kt` | Pass the real WorkRequest UUID and observe cancellation or removal in WorkManager. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt` | Scope retries and cancellation records to the WorkRequest and schedule window. Retire ineligible attempts and advance an exhausted periodic window while preserving an applicable Dropbox retry deadline. |
| `dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupOperations.kt` | Release obsolete waits and their notifications while retaining the engine journal. Reuse the operation and notification IDs for eligible retries of the same request and window. |
| `dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/DropboxSyncWorkerTest.kt` | Invoke `DropboxSyncWorker.doWork()` with real enqueued WorkRequest UUIDs and controlled attempt counts. Use the platform notification action and the WorkManager database, alongside a synthetic Dropbox provider. |
| `sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DropboxDialogsComposeTest.kt` | Exercise the enabled Retry action directly in the existing stale restore review regression. |
| `documentation/BACKGROUND-OPERATIONS.md`, `documentation/SCHEDULING.md`, `documentation/TEST-REPORT.md` | Document the retry lifecycle, the explicit user-initiated recovery path, and the validation record. |

The worker boundary fixture checks identity across retries, independence between queued backups, stale notification cancellation, cancellation before any upload, daily and weekly rollover, request cancellation in WorkManager, exhaustion, host revocation, and verification of a possible remote commit without retransmitting a deliberately cancelled prepared upload. The original cold-start test continues to exercise the actual Android notification action with no published UI connection. An expired or replaced wait does not modify prepared bytes or the verified offset. The cancellation marker for a deliberately stopped prepared upload remains in the same store and prevents later automatic retransmission.

### Isolated Maven artifacts

All 40 entries in `.gradle/identity150-SHA256SUMS` passed verification. The manifest SHA-256 is `7a6e018af8831dfa7d45215bfcc8b1c314829fa723663fe159f67fabda6c9e7e`. The source archive audit matched all 37 Kotlin files in each coordinate group to the pinned commit byte for byte.

| Module | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `0c9b0076c5650a34bcf219f67023a8d387fc1285c2fc526de7e56b88077ba02c` | `fa72aa59a0af6edb1dfd6e59752c9f0d21eb15a1437fce3160259fb37094a125` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `1918759ad60f7ff63928c99bf4ea6800aadb29b3ef74f42574b4e9f878360b12` | `1918759ad60f7ff63928c99bf4ea6800aadb29b3ef74f42574b4e9f878360b12` |
| `dropbox-sync-compose` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` |

The library build passed all 107 JVM tests, Android lint, debug assembly, minified release assembly, and both instrumentation APK builds. All 11 large-backup JVM tests passed at a 96 MiB heap. The sample built debug and minified release APKs against the isolated Central and JitPack coordinates. The ABI audit retained 298 published 1.4.1 JVM descriptors across 20 classes. Java and Kotlin clients compiled against 1.4.1 ran with both staged coordinate groups. The Kotlin client verified compression defaults and explicit opt-out. The original two-argument worker entry point retains its JVM descriptor.

The first API 35 native run passed 27 of 28 tests. The failing fixture selected an Android notification left visible by an earlier test. Fixture commit `28fcdcc19db21b90b269512f99ce2761f952d2cc` matches the real notification action to the exact operation ID before exercising it. Only the instrumentation fixture changed after the artifact source pin. The corrected instrumentation APK has SHA-256 `bad3fc0a797ae8bd62c759ea57d7309e03592bd6449beaae291c08bfb3136847`.

The first API 35 sample run passed 42 of 43 tests. It rejected the stale restore as expected, then timed out waiting for a fresh review after a simulated touch on Retry. Fixture commit `9c8a72eceacad294cef5985e1d7a2b0e95b5ab06` dispatches the enabled Retry action through Compose semantics and allows 60 seconds for rediscovery. The assertions for the stale and fresh reviews are unchanged. The corrected sample instrumentation APK has SHA-256 `f82f426754e26b95672c432f5c863c7b974272f60e6c8e5977218b3118bdb2ea`.

All five new worker tests and the existing cold-start cancellation test passed on both APIs. The validation workflow already runs both instrumentation modules and the JVM suites.

| Serial device suite | API 26 | API 35 |
| --- | --- | --- |
| Native Android | 28 passed in 169.672 s | 28 passed in 172.839 s |
| Sample Android | 42 passed, 1 skipped in 357.246 s | 43 passed in 396.509 s |
| LocalTell against the staged candidate | 21 passed in 113.857 s | 21 passed in 122.234 s |
| Headless Capacitor | — | 2 passed in 10.492 s |

The sample skipped the API 26 runtime notification permission test because Android exposes that permission starting at API 33. API 35 passed that test. The final device runs are recorded in `.gradle/identity150-*-api26.log` and `.gradle/identity150-*-api35.log`. The corrected API 35 native and sample runs use the `rerun` filenames.

### Isolated consumer validation

LocalTell used archived snapshot `d71424760ab61d9b704085525f183979977ab8a9`. All 227 archived files matched the validation checkout after accounting for the two candidate dependency version substitutions in its isolated build file. An external Gradle init script verified all four Central-coordinate binary hashes on both the debug and release runtime classpaths. LocalTell passed 312 JVM tests and 54 Python tests. One existing Windows symlink fixture was skipped. Lint, debug and instrumentation APKs, and minified release APK and app bundle builds passed. The geographic asset matched in all three output formats. The native symbol check reported four pre-stripped AndroidX graphics binaries.

The validation APK is `.gradle/identity150-validation/LocalTell-1.5.0-encrypted-debug.apk`, SHA-256 `3f5fe9b839e5e77bafc5afbbfaf12068a83f6ae6c6b5dd5c4f053ffab18d3af1`. It uses `com.actionanand.localtell.app.debug`, versionName `1.0.38-debug`, versionCode 48, encrypted test mode and `/localtell-library-test-backups`. The build uses an offline placeholder Dropbox App Key.

The API 26 debug upgrade installed versionCode 48 over versionCode 47 without uninstalling or clearing data. The package kept its first-install timestamp, and the new build recovered the manual backup credential saved by the old build.

The first separate API 26 offline screen test timed out waiting for the password creation dialog to close after tapping Cancel. The same production screen test passed in both full LocalTell suites. The offline rerun passed in 37.957 seconds on a fresh emulator with the same APKs. Android reported no default network before and after both offline runs.

The isolated Capacitor 8.7.1 fixture built its debug and instrumentation APKs and resolved `dropbox-sync`, `sync-core`, and `sync-crypto` at the three Central-coordinate hashes above. Its runtime graph contains no Compose modules.

Android 15 also logged a real `dataSync` foreground service timeout after the platform limit was temporarily shortened to five seconds. The held transfer stopped, the application process survived, and the platform configuration was restored.

Git whitespace validation passed. The ordinary LocalTell checkout remained clean at its original commit. Both isolated coordinate groups and the consumer APKs were built locally.

### Release gates

Live Dropbox testing and a representative production-signed consumer upgrade remain required. The available local emulator images cover API 26 and 35. This pass leaves API 33, 34, and 36 device behavior unverified.

## 1.5.0 background transfer hardening

Reviewed base `64b4fd9dd1e7c9f231bdb56f0dc39eff58853eb7`. Candidate source `72de3aeee034e23011842be3a8c2808d2f4df01e`. The tracked change list is available with `git diff --name-status 64b4fd9..72de3ae`.

| Area | Change |
| --- | --- |
| Cloud execution | Observe Android-validated default network capabilities. Support connected, metered, unmetered, and Wi-Fi policies. Keep the checkpointed file transfer and verification paths. |
| Scheduled work | Bind notification cancellation to independently verified worker ownership, including before the UI publishes the connection. Keep operation identity across retries in the same work window and persist deliberate cancellation. Preserve later schedule windows. |
| Restore and credentials | Track detached password setup, unlock, and explicit discovery. Keep unconsumed reports scoped to the verified connection. Invalidate idle restore and reset reviews when the host revokes authorization. |
| Compose and notifications | Use Material dropdowns for network, frequency, and weekday. Add opt-in permission controls with localized explanation and host drawable support. The permission flow adds an Activity Compose dependency to the Compose module only. |
| Compression | Retain default-on cloud and manual compression, explicit opt-out, and the existing wire formats. |

The focused intermediate API 35 run opened Android's real permission dialog, but the test could not locate its denial button on the Google system image. The test selector was updated to recognize both permission-controller resource packages. The same focused run passed the first-password detached upload and the two schedule dropdown tests. The native fixture cancelled an actual notification before visible connection publication. Revoking its test permission in teardown killed the instrumented process, so the fixture now leaves the granted permission in its isolated package for the rest of that run.

An intermediate lint invocation failed inside the AndroidX Kotlin detector. The next isolated build passed lint with all checks enabled. The intermediate artifact audit also identified that the scheduled-worker change replaced the old two-argument JVM descriptor. The candidate restores that entry point and delegates to the new worker path. An intermediate native run rejected the reset-review fixture because its backup was outside the permitted deletion scope. The fixture now opts into managed-directory retention for its dedicated synthetic folder. The production safeguard is unchanged.

LocalTell remains dependent on the published version in its ordinary checkout. The isolated verification uses a dependency-only version change. Confirmed restores still use the foreground API by default. A protected consumer choosing detached confirmed restores must opt in with `allowBackgroundRestore`, provide its current session through `isAuthorized`, call `interruptBackgroundOperation()` on revocation, and check authorization inside the adapter's transaction.

### Verified artifacts and host checks

All 40 entries in `.gradle/release150-SHA256SUMS` verified. The LF manifest SHA-256 is `2e1c8a8829f64c9f9fef0f1f752a251e6ed23fb5d9c1859b2ae1068db2bef6a5`. The two isolated repositories contain matching internal coordinates and versions. Each set of source archives contains 37 Kotlin files that match the pinned Git source byte for byte.

| Binary | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `0c9b0076c5650a34bcf219f67023a8d387fc1285c2fc526de7e56b88077ba02c` | `fa72aa59a0af6edb1dfd6e59752c9f0d21eb15a1437fce3160259fb37094a125` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `4fe083c51cd9040599aa0748489434d4ab448021fc2961d0c8eb27341036c2c0` | `4fe083c51cd9040599aa0748489434d4ab448021fc2961d0c8eb27341036c2c0` |
| `dropbox-sync-compose` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` | `bf78c5890a4807b689a7bae64866ef20ff74469142e369b089ce76a03b412a46` |

All 105 JVM tests passed from the artifact pin, and all 11 large-backup JVM tests passed at a 96 MiB heap. Test-only commit `cde2e870750b0f4e792e2ec95e9332dd341193e2` added two passing JVM checks for the Dropbox retry delay and connection-loss mapping. The library build passed lint, debug assembly, and minified release assembly. The sample independently built debug and minified release APKs using both isolated coordinate groups. All four Kotlin README examples compiled in the sample module. The published 1.4.1 ABI comparison retained 298 public JVM descriptors across 20 classes. Precompiled Java and Kotlin 1.4.1 consumers ran against the staged binaries. The Kotlin configuration consumer observed default-on compression and retained explicit opt-out. Linux Node ARDS v2 and v3 vectors matched the earlier outputs. English, Tamil and Sanskrit each contain 175 Compose strings. Dokka generated its documentation archives with external package-list warnings.

The controlled upload-session test uses a compressed stored file above 128 MiB. It drops an append response, resumes from the confirmed checkpoint, validates cumulative 8 MiB progress, and compares the final Dropbox content hash. The file-backed recovery tests also verify that preventing retransmission leaves prepared bytes available for explicit recovery. Validated connectivity, metered Wi-Fi, unmetered Wi-Fi, and a Wi-Fi-to-cellular switch are covered by the capability policy tests. These tests do not make live Dropbox HTTP requests.

The isolated LocalTell source is `d71424760ab61d9b704085525f183979977ab8a9`. Its debug and release classpaths resolved the four Central-coordinate hashes above. LocalTell passed 312 JVM tests and 54 Python tests. The existing Windows symlink fixture was skipped. Lint, debug, minified APK and AAB builds passed. The debug APK, `.gradle/release150-validation/LocalTell-1.5.0-encrypted-debug.apk`, has SHA-256 `f216c832e49979d63a06e402b8880b41e298dc984df7ef2aae1ceda93464b26d`. It retains the `.debug` application ID, versionName 1.0.38-debug, versionCode 48 and isolated encrypted Dropbox test directory. The APK uses an offline placeholder App Key.

The isolated Capacitor 8.7.1 build resolved the three headless Central-coordinate hashes above. Its debug runtime dependency report contains no Compose modules. Its debug and instrumentation APK builds passed. The fixture uses the independent native adapter and the previously isolated Linux-installed Capacitor dependency.

| Device suite | API 26 passed | API 35 passed |
| --- | ---: | ---: |
| Native Android | 23 | 23 |
| Sample Android | 42, 1 skipped | 43 |
| LocalTell | 21 | 21 |
| Sample manual backup and restore with Android offline and notification permission denied | — | 1 |
| LocalTell offline production manual restore screen | 1 | — |
| Android data-sync timeout at a shortened platform limit | — | 1 |
| Headless Capacitor | — | 2 |

The first full API 35 sample run passed 42 of 43. The document-provider fixture expected raw JSON for an export that now correctly uses ARGZ. Fixture-only commit `f7bf4afa436f056252e729604f617b9aac1b8647` verifies the stored format and decodes the payload through the same manual backup manager. It leaves the pinned production source and all staged artifacts unchanged. The corrected sample instrumentation APK has SHA-256 `0db1435653e7b3c85bb60115058297f5c8c7eece9dc70d7c52e63b57f5de4a67`. The full API 35 rerun passed in 558.194 seconds.

The API 26 sample skipped the runtime notification permission test because Android exposes that permission starting at API 33. The compatible API 26 debug upgrade installed versionCode 48 over versionCode 47 without clearing app data. The package kept its first-install timestamp and the saved manual credential remained usable. Android reported no default network before and after the separate production manual restore screen test.

The first Capacitor run passed WebView recreation and completion after the Activity closed. The large-file fixture retained 135,307,605 stored bytes and failed its older assertion that stored and logical sizes were equal. The corrected isolated fixture verifies the stored size and Dropbox content hash independently, then checks the decoded size and fingerprint through the native adapter. The full rerun passed both tests with Android notification permission denied. The Maven binaries are identical across the two fixture builds. Android separately logged a real `dataSync` timeout at the temporary five-second setting. The service stopped, the application process survived, and the platform setting was restored.

The full device logs are `.gradle/release150-*-api26.log` and `.gradle/release150-*-api35.log`. The corrected API 35 sample and Capacitor runs use the `rerun` filenames. The existing Android CI workflow includes the native and sample instrumentation suites and the JVM regressions. Git whitespace validation passed.

### Release gates

Live Dropbox transfers and a representative production-signed consumer upgrade remain separate release checks. The local SDK has API 26 and API 35 emulator images. Runtime behavior on API 33, 34, and 36 remains outside this local matrix. Wi-Fi-to-cellular and captive-network eligibility were exercised through controlled capability values. A physical network handoff during live HTTPS upload or restore download, and sustained execution subject to the Android 16 quotas, remain unverified.

## 1.5.0 compression default follow-up

New Dropbox and manual backups now use compression when the caller omits `compressionEnabled`. Explicit opt-out is covered by the fixed-filename Dropbox assertion and the manual writer's format matrix. The Dropbox default regression also checks that changing only the write flag leaves the existing snapshot current. The manual device regression checks the stored format and restore for both default protected and default plaintext writes.

The full JVM suite passed 102 tests. The 11 large-backup tests also passed with a 96 MiB heap. Android lint, debug builds, minified release builds, and both instrumentation APK builds passed. On API 35, all 20 native tests and four targeted sample tests passed. The sample run covered background operation lifecycle, cancellation and lost-response recovery, and encrypted backup, restore, and rotation. All four Kotlin README examples compiled in the sample module. The two configuration classes retained their public JVM descriptors. A Kotlin client compiled against published 1.4.1 observed the new defaults on the rebuilt binaries and continued to honor explicit `false` for both configurations. Translation and Git whitespace checks passed.

The checksum manifest and consumer APK below belong to background-transfer commit `d9f35a9e5b4939f221be4611102263b594fa7731`, which predates this default change.

## 1.5.0 Android background backup and restore candidate

Candidate source `d9f35a9e5b4939f221be4611102263b594fa7731` is on `feature/background-backup-restore`. The production implementation extends the existing Dropbox engine, journal and scheduler. It preserves the existing file upload threshold of 128 MiB, 8 MiB session chunks, compression default and backup formats.

The intermediate build at `4d1d390f9a0b6d3cb857622eeab5425a8b2cbd5b` returned `BUSY` to an existing suspend restore-preview caller while an account refresh held the mutex. The replacement reserves a conflicting transfer separately from the engine mutex. It rejects competing transfers while allowing the reserved operation to wait for short account initialization. Progress updates are associated with the operation that owns the engine. The intermediate sample run recorded five timeouts while the builds were active. The fixture commit `4b1db751299b60b73aaca515e94585100b909e79` invokes the enabled Compose actions directly on the affected paths and allows up to 60 seconds for selected authenticated operations. Outcome, verification and data-safety assertions are unchanged.

The full API 35 run of the replacement at `92ae4f9ab48b37e71194a2008b62114877b2c5d0` passed the native and LocalTell suites. Its sample suite passed 40 tests and missed the automatic first-connection unlock prompt in one test. The panel previously keyed its discovery effect on separate connection-status and generation emissions. The second emission could restart the effect while the first discovery still held its guard. The final panel starts unprompted discovery from the coherent verified generation and scopes in-flight UI flags to that generation.

### Implementation and compatibility

- `BackupOperations.kt`, `BackupTransferService.kt`, `DropboxSync.kt` and `SyncWork.kt` coordinate application-scoped execution, status, notification identity and guarded cancellation. The manifest declares the non-exported service, notification cancel receiver and standard Android permissions. Three native resource files localize the new status messages.
- `BackupEngine.kt` and `BackupModels.kt` add advisory payload stages without expanding the legacy `SyncStage` enum. `DropboxSyncPanel.kt` and `BackupOperationControls.kt` present the same operation across composition lifetimes.
- Public additions include `operationState`, typed start and await handles, exact-ID cancellation, and host authorization and notification options. Existing suspend entry points remain caller-cancellable. The AAR adds Android components and resources using existing dependencies. Headless use does not require Compose.
- `BackgroundBackupTest.kt` exercises foreground continuation, configurable minimization, concurrency, stale cancellation IDs and a committed upload with a lost response. Existing encryption, protocol, file-provider and credential recovery tests remain in their original suites.
- `README.md`, `CHANGELOG.md`, `API.md`, `ARCHITECTURE.md`, `CONFIGURATION.md`, `INSTALLATION.md`, `MANUAL-BACKUPS.md`, `BACKGROUND-OPERATIONS.md` and `CAPACITOR-INTEGRATION.md` document installation and integration. The configuration defaults and Android execution limits are described in the background operations guide.

The diff from `1.4.1` also includes `gradle.properties`, which changes `arVersion` to 1.5.0, and `documentation/TEST-REPORT.md`. Run `git diff --name-only 1.4.1 HEAD` for the exact paths. The library does not add dependencies or raise its minimum Android API level. The new defaults are a 60-second foreground dialog, completion and failure notifications enabled, the Android transfer icon, detached confirmed restore disabled, and an authorization callback that permits operation for hosts without an app lock. Protected hosts supply a current authorization callback and enforce it at the adapter transaction boundary.

The isolated LocalTell baseline is `d71424760ab61d9b704085525f183979977ab8a9`, versionName 1.0.38 and versionCode 48. Its only validation-source edit changes the two active Maven dependency versions from 1.4.1 to 1.5.0. The ordinary checkout is untouched. The independent Capacitor fixture uses Capacitor 8.7.1 and consumes only the native Dropbox module and its transitive dependencies. Its JavaScript packages were installed with Linux Node 24.15.0 and npm 11.12.1 under WSL2.

The candidate uses Android's direct foreground-service mechanism for eligible visible gestures, and ordinary constrained WorkManager execution for scheduled transfers. Process recreation discards the in-process operation ID and any temporary password. Resume uses the existing durable Dropbox recovery journal where available. A protected host must explicitly authorize detached restore writes. Local manual file-picker and document callbacks retain their existing caller lifetime and grants.

### Isolated artifact verification

The portable 40-entry manifest is `.gradle/candidate150-SHA256SUMS`. Both coordinate groups contain the four 1.5.0 modules, with matching internal POM and Gradle dependency versions. The published 1.4.1 comparison retained 294 public JVM descriptors across 20 classes. A standalone consumer compiled against the published 1.4.1 core and crypto JARs ran against the staged 1.5.0 JARs.

| Binary | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `f8a92535f32911a0cdbfcb4d4011f96b556288fc41540132730f5866770152ef` | `c67fad1c5bfc49577d87ff8fbd4572cb537b96190717ab68725a9fcbda59a530` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `2af4ad0f105e3ba61826d13845656d4e41c84fbcf1595afeff386a8e78062a3d` | `2af4ad0f105e3ba61826d13845656d4e41c84fbcf1595afeff386a8e78062a3d` |
| `dropbox-sync-compose` | `fbe21eeecb5b6b581762d7579a2acba220a2ff986d2fe3045be73869eb713a5c` | `fbe21eeecb5b6b581762d7579a2acba220a2ff986d2fe3045be73869eb713a5c` |

The LocalTell debug and release configurations resolved all four Central-coordinate binaries with the listed hashes. The headless Capacitor configuration resolved the same three native and JVM binaries. Compose was absent from its AR Dropbox Sync dependency graph. The fixture's original Kotlin 2.2 compiler could not read the library's Kotlin 2.4 metadata. Aligning the fixture's Kotlin Gradle plugin with the library resolved the build error.

All 40 SHA-256 checks passed. The LF manifest itself has SHA-256 `49633fa38a726035716be8d3002a59b7e69dc9c1ed74537110fb134007d0eb83`. The 35 Kotlin sources in each coordinate group matched the candidate Git source byte for byte. Independent sample debug and R8 release builds consumed both coordinate groups. Dokka produced the documentation archives with warnings about unavailable external package lists.

### LocalTell APK and validation

The signed debug candidate is `.gradle/candidate150-validation/LocalTell-1.5.0-encrypted-debug.apk`, versionName 1.0.38-debug and versionCode 48. Its SHA-256 is `1b1ecf7d1444fcf266007b142a7b15eb80509429743685c8fb58ecb200e888db`. Inspection confirmed the debug ID and compatible debug certificate, the isolated encrypted Dropbox folder, and the existing backup configuration. This APK uses the offline placeholder key. LocalTell's production configuration and signing inputs were untouched. The existing LocalTell integration obtains progress and background execution for Dropbox Sync and selected previews through the dependency update. Detached confirmed restore requires explicit host opt-in and an adapter that can enforce authorization in its transaction.

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Library JVM | 102 | 0 | 0 |
| Library large backup JVM at 96 MiB | 11 | 0 | 0 |
| LocalTell JVM | 312 | 0 | 1 |
| LocalTell Python | 54 | 0 | 0 |
| Native API 26 full instrumentation | 19 | 0 | 0 |
| Sample API 26 full instrumentation | 41 | 0 | 0 |
| LocalTell API 26 full instrumentation | 21 | 0 | 0 |
| LocalTell API 26 offline production screen | 1 | 0 | 0 |
| API 26 debug upgrade credential save and verification | 2 | 0 | 0 |
| Native API 35 full instrumentation | 19 | 0 | 0 |
| API 35 focused first-connection regression | 1 | 0 | 0 |
| API 35 focused schedule screen disposal check | 1 | 0 | 0 |
| Sample API 35 full instrumentation with CI animation settings | 41 | 0 | 0 |
| LocalTell API 35 full instrumentation | 21 | 0 | 0 |
| Headless Capacitor API 35 instrumentation | 2 | 0 | 0 |
| API 35 shortened Android foreground-service timeout | 1 | 0 | 0 |

The JVM skip was the existing Windows symlink fixture. Android lint, debug assembly and minified release builds passed in the library and isolated LocalTell consumer. LocalTell release APK and AAB geographic assets matched. The native-symbol inventory reported the existing stripped AndroidX graphics library for four ABIs. ARDS v2 and v3 Linux Node outputs matched the prior fixtures. The Compose translation checks had 169 strings per locale, and the native transfer resources had 28 per locale. Android refused to start one API 35 sample run because the fixture rebuild and the target APK had different debug certificates. The matching APK pair was signed before rerunning the suite. The completed API 26 upgrade installed the versionCode 48 candidate over the versionCode 47 debug baseline. It preserved the first-install timestamp and recovered the saved manual credential without removing app data. Android reported no default network before and after the separate offline production-screen run.

The existing Android validation workflow includes the full JVM suite and both instrumented Android modules. Its API 35 job will include the new sample tests when the candidate is pushed.

The first full API 35 sample run using the final matching APK pair aborted on test 16, `scheduleAndNetworkOpenInsideTheLocalizedPanel`. The Compose runtime threw `ArrayIndexOutOfBoundsException` in `SlotWriter.moveSlotGapTo` while disposing the Activity. The isolated schedule check then passed on the same APK pair. The cause of the disposal exception remains unconfirmed. The original stack is preserved in `.gradle/candidate150-sample-api35-activity-disposal.log`. The next run completed 41 tests with one failure. The dark manual recovery test's Compose test frame applied a dialog update from a `DefaultDispatcher` worker. The trace is in `.gradle/candidate150-sample-api35.log`. An explicit test dispatcher then stalled the schedule fixture and was reverted. The final verification used the original APK pair and disabled system animations, matching the existing hosted CI configuration. All 41 tests passed in 503.18 seconds, including both prior failures. See `.gradle/candidate150-sample-ci-animations-api35.log`.

The API 35 native suite ran with the same instrumentation APK bytes as the final candidate, SHA-256 `b33254e5fcb85814210c02692b6c7f2a0609738a9868acb9cd28d1e83bf6674c`.

### Independent Capacitor and notification checks

The headless Capacitor fixture completed both tests on API 35 with `POST_NOTIFICATIONS` denied. Its three Maven binaries are byte-identical to the final candidate. JavaScript started a native transfer after the host authorized it, observed the same operation ID from a replacement WebView, tried a stale cancellation ID, and observed confirmed completion after the Activity closed. With host authorization denied, the transfer returned `SESSION_CHANGED` before the simulated provider received bytes. Confirmed detached restore returned `PERMISSION` when host opt-in was absent. The disk-backed native adapter also uploaded, verified, and prepared a restore preview for a 129 MiB payload through a synthetic provider. It checked size, content hash, a single retained file, and temporary-file cleanup. This run exercised file preparation and verification above the browser staging limit. It used the synthetic provider for I/O, so HTTPS upload sessions remain a separate live gate.

On the same emulator with notification visibility enabled, Android showed a private, low-importance foreground notification. Its Cancel action stopped a held transfer and changed its notification to recovery required. Android also logged a real `dataSync` service timeout after the test temporarily lowered the platform limit to five seconds. The foreground service stopped and the application retained its process ID. The first two timeout attempts stopped in the UI and service-detection helpers. The final attempt restored the previous platform setting after recording the result. See `.gradle/candidate150-platform-timeout-api35.log` and `.gradle/candidate150-capacitor-extended-api35.log`.

The screenshots under `.gradle/candidate150-review` include the progress dialog, minimized background status, backup cancellation and recovery, successful backup notification, restore progress and review notifications, and light and dark Compose screens. An earlier optional sample notification capture did not complete.

### Release gates and limitations

Live Dropbox validation and a representative production-signed LocalTell in-place upgrade remain release gates. The local APK is suitable for offline physical-device validation. LocalTell's production screen was exercised offline. Its live progress, notification cancellation and recovery require an authorized isolated account and a build with the corresponding test key. No artifacts have been published or tagged.

The local SDK contained API 26 and API 35 emulator images. API 33, 34 and 36 runtime behavior and Android 16 quota interactions were outside these device runs. WebView and Activity recreation are covered separately from process death. Recovery journals, upload offsets and lost responses are exercised with synthetic providers. Live Dropbox sessions, process-kill recovery against a live large upload, and production host lock and transaction behavior still require representative validation.

For live review, use expendable data in the isolated Dropbox folder. Run a backup long enough to switch apps, cancel through Android's notice, and retry after reconnecting. Confirm Dropbox has one verified backup for the transfer. Review a current and a historical restore before applying either. For the signed upgrade, install the candidate over a compatible production-signed baseline without clearing app data. Confirm saved credentials, settings, and existing records still work before making a new export or backup.

## 1.4.1 revision-bound password retry

The review began at `2294b2a544e21e1f5735bd7a759c7f87c7d8fe58`, with the previous artifacts built from `3949cca47d237f71d1f2140a308e1fb12f38173a`. The new library artifacts use `e5f7c9ab13f268a6b6e190f434d4b70d95fa216f`. LocalTell pins and consumes that source in `dd45d86a48bc9c54fcb890133741b6cf1f739b52` at versionName 1.0.37.

The baseline prepared an older restore ticket after a new cloud head arrived during a comparison review's temporary password prompt. The guarded retry now checks for the current reviewable head before authentication and rechecks the remote list before issuing a ticket. If the selection is stale, Retry runs fresh discovery and leaves restore subject to explicit confirmation. Explicit selections from backup history retain their temporary password path. Preview leaves stored credentials untouched.

The baseline also lost an unresolved unlock on Activity recreation and incorrectly routed an external synchronization failure to read-only discovery after a successful comparison. The panel now records deliberate unlock dismissal for the connection and revision, leaving an interrupted prompt recoverable. Retry for a discovery error applies only to the diagnostic from that discovery. Existing account, revision, local fingerprint and restore-ticket guards continue to apply.

The baseline reproduction logs are `.gradle/review141-baseline-device.log` and `.gradle/review141-baseline-extra.log`. The sample tests exercise the stale selection, explicit historical restore, recreation before and after dismissal, and a synchronization error published outside the panel. The native tests also cover a head change during temporary authentication and confirm saved and pending passwords are unchanged.

All 40 entries in `.gradle/head141-SHA256SUMS` verified. The manifest covers both isolated coordinate groups, including binaries, POMs, module metadata, and source and documentation archives. The four binaries used by LocalTell matched the stage on both runtime classpaths.

| Binary | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `2f9a3d45a55ce9ffb5ba9ae44c5deca59bbdd75e893e381f7d7c96e22f7f5673` | `11cca5761aa167ddf1a4af833b82f38862df666255509195482e3c586c298c80` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `6b48f4f8a6e7e24d843d4866660154e3d5d70d570c0be3d0d14d652282260ef4` | `6b48f4f8a6e7e24d843d4866660154e3d5d70d570c0be3d0d14d652282260ef4` |
| `dropbox-sync-compose` | `04cda8449d5d545a911f415c52733fef2a231be08c64ef80e8694bfd432235d3` | `04cda8449d5d545a911f415c52733fef2a231be08c64ef80e8694bfd432235d3` |

The LocalTell signed debug APK is `.gradle/head141-validation/LocalTell-1.0.37-AR-Dropbox-Sync-1.4.1-encrypted-debug.apk`. Its SHA-256 is `0c82bde96fc6a703f834f02e310500c9ff054b68bae7975145d306141a4a9d8f`. It uses the encrypted debug test folder and the offline test fixture key.

Both coordinate groups passed independent debug and minified release sample builds. Each source archive set matched all 32 archived Kotlin sources to the pinned commit byte for byte. The published API audit retained 283 descriptors across 20 1.4.0 classes, and a Kotlin client compiled against 1.4.0 ran against the new core and crypto JARs. The ARDS v2 and v3 compatibility vectors matched the previous validation output. Tamil and Sanskrit each retained all 169 strings. Dokka generated the documentation archives with warnings about unavailable external package lists.

The library build passed JVM tests, Android lint, and debug and release assembly. LocalTell passed lint, debug APK and instrumentation APK assembly, unsigned minified release APK and AAB assembly, and the packaged geographic asset check. The native asset inventory still reports stripped AndroidX graphics libraries for four ABIs.

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Library JVM | 102 | 0 | 0 |
| Large backup JVM at 96 MiB | 11 | 0 | 0 |
| LocalTell JVM | 312 | 0 | 1 |
| LocalTell Python | 54 | 0 | 0 |
| Native API 26 full instrumentation | 19 | 0 | 0 |
| Sample API 26 full instrumentation | 38 | 0 | 0 |
| LocalTell API 26 full instrumentation | 21 | 0 | 0 |
| LocalTell API 26 offline production screen | 1 | 0 | 0 |
| Native API 35 full instrumentation | 19 | 0 | 0 |
| Sample API 35 full instrumentation | 38 | 0 | 0 |
| LocalTell API 35 full instrumentation | 21 | 0 | 0 |
| API 35 debug upgrade credential save and verification | 2 | 0 | 0 |

The JVM skip is the existing Windows symbolic-link fixture. The final sample instrumentation uses fixture-only commit `c800f1d36fc97b8bb6ae21e4d3eff1e429dd627f`. The recreation test starts from a verified test account to isolate the lifecycle behavior. An initial focused run timed out at the Connect-to-prompt step in that fixture. The revised focused test passed twice on API 35 before the full serial run.

All six full instrumentation suites ran serially with one emulator at a time. The separate API 26 production-screen test passed with Android reporting no default network before and after it ran. The compatible debug APK installed over the previous debug baseline without clearing data. The package retained its first-install timestamp and the saved manual credential remained usable. Raw logs are in `.gradle/head141-<suite>-api<level>.log`. Git whitespace validation passed in both repositories.

Live Dropbox and a representative production-signed LocalTell in-place upgrade are still required before release. The hosted feature workflow will fetch the pinned source after the library branch is pushed.

## 1.4.1 first-connection and lifecycle candidate

**NOT READY FOR RELEASE.** Live Dropbox and a representative production-signed LocalTell upgrade remain separate release gates.

Candidate source `3949cca47d237f71d1f2140a308e1fb12f38173a` is on `fix/manual-backup-credential-recovery`. It follows the document-provider candidate `f2eb7d7fa21dfbc5b6291f096972a7b0e3ca72b6`.

The initial comparison set the password-required status but did not open an unlock dialog. The panel resumed Sync only when a Sync request was pending, so standalone unlock ended before the next comparison. The new API 35 regression timed out waiting for the first unlock popup on the old implementation. After the fix, it observed the automatic popup, cancelled it, reopened the standalone unlock, retried a wrong password, reviewed the backup and explicitly restored in OFF mode with the remote file list unchanged.

The panel now discovers backups without uploading. An application-scoped marker suppresses a repeated automatic prompt for the same connection and revision. Restore offers are recorded after preview succeeds. The comparison preview rechecks the managed cloud head, and the simple empty-device action relies on the preview's own snapshot. Apply continues to check the remote revision list and local fingerprint before the adapter commits. Explicit Sync remains distinct from discovery. Discovery, unlock, preview and apply respect the saved network policy.

Library production changes are in `BackupEngine.kt`, `BackupModels.kt`, `DropboxSync.kt`, `DropboxSyncPanel.kt` and the English, Tamil and Sanskrit `dropbox-sync-compose/src/main/res/values*/strings.xml` files. Documentation changes are in `CHANGELOG.md`, `documentation/API.md` and this report. Regression tests are in `SavedRestorePasswordTest.kt` and `DropboxDialogsComposeTest.kt`. LocalTell owns its one-time snackbar acknowledgement and continues to use the library panel.

### Candidate build and artifact verification

LocalTell APK source is `0ee592b699b49387f0da718599ded12726df4fcb` on `feature/backup-password-reuse`. The final instrumentation APK adds screen assertions from test-only commit `f79456fea96354e22c12fa8671664313423c4591`. Its feature-only workflow pins the library candidate. Both debug and release runtime classpaths resolved all four Central-coordinate binaries below and matched the staged SHA-256 values. The ordinary repository selection and dependency versions remain as configured by the feature branch.

The isolated Central and JitPack repositories each contain four modules at 1.4.1. Both groups passed archive, POM, Gradle module metadata and internal dependency validation. Each source stage contained 32 Kotlin files that matched the pinned Git source byte for byte. Sample debug and minified release builds resolved each coordinate group independently. The published 1.4.0 ABI check retained 283 public descriptors across 20 classes. A client precompiled against the published 1.4.0 core and crypto JARs ran using these 1.4.1 JARs.

The full 40-entry SHA-256 manifest is `.gradle/flow141-SHA256SUMS` relative to the library root. All 40 entries passed verification on this Windows build.

| Binary | Central-coordinate SHA-256 | JitPack-coordinate SHA-256 |
| --- | --- | --- |
| `sync-core` | `68ebbbaa509c514d75027740b5f659524d671122fc18d2a7046b0bff2a221353` | `57bddb0febed3621ee534ccd8edcc374887bf29d5e79958dad28ab04ce1ab702` |
| `sync-crypto` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync` | `3389e7fce9a029b7a3214514d228d2c854514cd58817065fe1dda4bbb680cc19` | `3389e7fce9a029b7a3214514d228d2c854514cd58817065fe1dda4bbb680cc19` |
| `dropbox-sync-compose` | `36597ea633e5a2308d8019fd94e94ca735554d4899be7d59ac5cbee2932dad27` | `36597ea633e5a2308d8019fd94e94ca735554d4899be7d59ac5cbee2932dad27` |

The signed debug APK is `.gradle/flow141-validation/LocalTell-1.0.37-AR-Dropbox-Sync-1.4.1-encrypted-debug.apk`. Its SHA-256 is `2e9ad0c3fad63d449a3eab2466904e23a71d7130a8a6a7b4fad9f48999cfc638`. APK inspection confirmed the debug application ID, versionCode 47, isolated directory, compression, 5 MiB limit, 500 journey points, 100 places, `.bklt` extension and the actual `decodeForRestore` call and implementation. The debug APK certificate matched the prior debug build. No authorized Dropbox key was available locally. The APK uses the existing offline test placeholder.

### Validation results

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Library JVM | 102 | 0 | 0 |
| Large backup JVM with a 96 MiB heap | 11 | 0 | 0 |
| LocalTell JVM | 312 | 0 | 1 |
| LocalTell Python | 54 | 0 | 0 |
| Native API 26 full instrumentation | 19 | 0 | 0 |
| Sample API 26 full instrumentation | 35 | 0 | 0 |
| LocalTell API 26 full instrumentation | 21 | 0 | 0 |
| LocalTell API 26 offline production screen | 1 | 0 | 0 |
| LocalTell API 35 debug upgrade credential save and verification | 2 | 0 | 0 |
| Native API 35 full instrumentation | 19 | 0 | 0 |
| Sample API 35 full instrumentation | 35 | 0 | 0 |
| LocalTell API 35 full instrumentation | 21 | 0 | 0 |

The JVM skip was the existing Windows symlink fixture. Library Android lint, debug and minified sample releases, all instrumentation APK builds, English/Tamil/Sanskrit translation parity and both ARDS compatibility vectors passed. LocalTell lint, debug APK, unsigned minified release APK and AAB, geographic artifact parity and the native-library inventory completed. All four copies of AndroidX's native graphics library lack embedded symbol metadata. The native artifact check permits those stripped third-party binaries.

The API 35 serial run passed all 35 sample tests. On the intermediate candidate, two sample tests reached their 20-second timeout while build work was active, including the password reset confirmation and explicit Sync continuation. Both passed in the full serial final run without changing their assertions or timeouts. The screen tests passed across simulated English, Tamil and Sanskrit resource changes, light and dark themes, navigation, and Activity recreation. They exercised successful Save, Share and Restore feedback and an invalid-file failure.

The API 35 debug-signed in-place upgrade used `adb install -r` from the published-library debug baseline. Its package ID and certificate matched. The package's first-install timestamp was preserved, and the one-test credential save and verify phases both passed. Production signature and representative installed data still require a separate upgrade gate.

The API 26 offline screen run exercised manual Save, Share, protected Restore, historical credential recovery and inaccessible file handling. Android reported no active default network before and after the run. An earlier API 35 run completed after the radio toggles but still showed a default network when checked, so it is excluded from offline results. All six final full instrumentation runs used one emulator at a time. Raw evidence is in `.gradle/flow141-<suite>-api<level>.log`.

### Physical-device and release gates

**READY FOR PHYSICAL DEVICE VALIDATION.** The local debug APK is ready for offline testing. To test live Dropbox, use the corresponding encrypted feature-CI artifact after the two branches are pushed with the library branch first, or rebuild the pinned candidate using an authorized test `DROPBOX_APP_KEY`. Build and artifact retrieval instructions are in the LocalTell integration report. Check first-time connection to an existing encrypted backup using only the authorized account and `/localtell-library-test-backups`. Verify the original-password prompt, cancellation and retry, restore after explicit confirmation, unchanged remote files and the saved schedule. Also exercise a limited network policy and a conflict with existing local data.

**NOT READY FOR RELEASE.** The live Dropbox checks and a representative production-signed in-place LocalTell upgrade remain pending. Confirm the production signature, install the candidate in place without removing app data, and compare the preserved credentials, schedules, backup files, saved places, custom names and journey records. The isolated debug-signed upgrade passed separately.

## 1.4.1 final document-provider hardening

**NOT READY FOR RELEASE.** The isolated live Dropbox checks and production-signed in-place LocalTell upgrade remain release gates.

The final pass starts from independently reviewed commit `9cb52d734429113c5a6e71955e9e1332ccf5b9a7`. Review covered the full change from the published 1.4.0 tag, including public framing before vault access, authenticated retry, buffer ownership, and the legacy `decode` API. This pass changes the Compose file-access boundary and the sample. The approved core implementation, wire protocol, credential storage, and compression remain as reviewed.

The final candidate source commit is `f2eb7d7fa21dfbc5b6291f096972a7b0e3ca72b6` on the local `fix/manual-backup-credential-recovery` branch. This report is a separate documentation change.

LocalTell validation used base `06c9615bc3c511575c1901dc7bca46b791ce822e` and detached validation snapshot `b602d0ac41ceb9412a5ea6782eea2ee8fe65eb96` from `.gradle/harden141-localtell-source`. Only that checkout used `.gradle/harden141-consumer.init.gradle` to select the exact locally staged candidate.

`ManualBackupControls` reports provider I/O, denied URI permissions and unavailable pickers as localized storage errors. A failed selection clears pending state and leaves the Open action available. Cancellation propagates and releases owned buffers. The sample handles open and save failures, keeps the prepared backup available for a retry, and shows success after the document stream closes. An interrupted external write may leave a partial document in the provider. Selecting another document invalidates the previous restore preview.

Regressions are in the existing sample instrumentation source set. The CI workflow already runs the full sample and native instrumentation tasks. The test-only document provider exercises actual Android URI permissions and streams. The library controls tests cover callback exceptions, cancellation after handing off bytes, subsequent selection and a repeated create action. LocalTell's detached validation checkout adds missing-file and denied-destination assertions to its existing screen and FileProvider flow.

### Final candidate artifacts

The isolated stage uses the intended Maven Central and JitPack coordinates. The artifact audit passed for all four modules in each group. It checked the archives, sources, generated documentation, POMs, Gradle metadata and internal dependency versions. All 32 Kotlin sources in the Central-coordinate source archives matched the candidate checkout byte for byte. LocalTell's separate Gradle init script verified all four artifact versions and SHA-256 hashes on both debug and release runtime classpaths. Regenerating both stages from the candidate commit reproduced all 40 hashes, including the binaries already used by LocalTell. Its ordinary dependency declarations remain on published 1.4.0.

The complete 40-file checksum manifest is saved as `.gradle/harden141-SHA256SUMS`, relative to the library root.

| Binary | Central-coordinate staging SHA-256 | JitPack-coordinate staging SHA-256 |
| --- | --- | --- |
| `sync-core-1.4.1.jar` | `f5ef45a7410d0a65a6c8fbbd4099b2d27e4e8dabb3eac9574f3f8c38c619811b` | `f625630e5885235732a0437870265c2b92b6650434002051907d27f782e0288c` |
| `sync-crypto-1.4.1.jar` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync-1.4.1.aar` | `29de953f011ce651429e05a2295b38e25487d1a15ee8a78a23b5b599cc2d1bda` | `29de953f011ce651429e05a2295b38e25487d1a15ee8a78a23b5b599cc2d1bda` |
| `dropbox-sync-compose-1.4.1.aar` | `180e78e5e9f70ac7d653f2fb7baf69175a510e8890c84e4574ea5889cc7bd642` | `180e78e5e9f70ac7d653f2fb7baf69175a510e8890c84e4574ea5889cc7bd642` |

`javap` verified 283 retained 1.4.0 public descriptors across 20 classes. The Kotlin client compiled against the published 1.4.0 core and crypto JARs ran against the final staged 1.4.1 JARs.

### Final validation

| Suite | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Library JVM | 102 | 0 | 0 |
| Large backup JVM with a 96 MiB heap | 11 | 0 | 0 |
| LocalTell JVM | 312 | 0 | 1 |
| LocalTell Python | 54 | 0 | 0 |
| LocalTell API 26 full instrumentation | 19 | 0 | 0 |
| LocalTell API 35 full instrumentation | 19 | 0 | 0 |
| Native API 26 full instrumentation | 18 | 0 | 0 |
| Native API 35 full instrumentation | 18 | 0 | 0 |
| Sample API 26 full instrumentation | 34 | 0 | 0 |
| Sample API 35 full instrumentation | 34 | 0 | 0 |
| Focused API 26 sample document-provider regression | 2 | 0 | 0 |
| LocalTell API 35 offline production screen | 1 | 0 | 0 |
| Translation parity | 2 | 0 | 0 |
| Independent Node protocol vectors | 2 | 0 | 0 |

The JVM symlink test requires a Windows privilege this process lacks. The LocalTell JVM fixture restored the equivalent of 500 journeys and 100 saved places with custom names and matched the source fingerprint. It measured 5,039,945 raw bytes, 20,183 compressed bytes, and 20,260 encrypted compressed bytes. These are fixture measurements.

The independent review of the preceding commit reported 27 manual credential-recovery assertions against a simulated vault. This pass used the Android Keystore in native instrumentation. Both coordinate groups passed isolated sample debug and minified release assembly, and Android lint passed on the committed hardening source. The test provider was absent from the sample release APK manifest. Dokka generated documentation with offline package-list warnings.

The first API 26 sample run completed 26 cases before Android aborted a Binder transaction in the standalone test provider. The provider's Kotlin runtime was available in the instrumented app process and absent in the provider process. The test-only provider now uses Java and Android framework classes. After rebuilding the test APK, both focused tests and all 34 cases in the serial full suite passed.

LocalTell lint, debug APK, minified APK and release AAB builds passed. Its geographic verifier matched the expected packaged asset in all three app artifacts. The native-symbol verifier completed and reported four AndroidX ABI copies without embedded symbols. The production screen exercised password recovery and retry, a real FileProvider destination that denied writing, and a selected FileProvider URI whose backing file had been deleted on API 26 and API 35. The denied write retained the prepared backup, and the missing selection cleared the preview and allowed a valid retry.

All final native, sample and LocalTell instrumentation suites completed serially. The API 35 LocalTell screen also passed with Wi-Fi and mobile data disabled and no active default network. Git whitespace validation passed for the candidate and both LocalTell checkouts.

### Remaining release gates

- **Live Dropbox.** No authorized isolated live account and folder were provided for this pass. The integration checks used the demonstration transport. Live OAuth, upload, restore, retention, scheduling and account-change checks remain pending.
- **Production-signed LocalTell upgrade.** Compatible production-signed APKs were unavailable. The earlier debug-signed credential retention check is recorded below and does not cover the production-signed app, its Dropbox credentials or its persisted schedules.
- **Hosted validation and release approval.** The existing CI workflow discovers the new instrumentation tests. The local candidate has not been pushed or dispatched to a hosted release workflow. The local staging repositories consumed no Maven Central releases.

## 1.4.1 manual backup credential recovery candidate

Earlier validation before the final document-provider changes.

### Source

| Checkout | Base commit | Validation snapshot |
| --- | --- | --- |
| AR Dropbox Sync, `fix/manual-backup-credential-recovery` | `8af6bf0f28287b2e65684c0048c3ec3d3cae03ce` | `cffcfcba6b0c295b19e4fa98108441603706c030` |
| LocalTell, detached from `feature/backup-password-reuse` | `06c9615bc3c511575c1901dc7bca46b791ce822e` | `a801fab6c0e824044703a8e20156c2cfe20f3899` |

The snapshots are in `.gradle/recovery141-library-source` and `.gradle/recovery141-localtell-final-source`. The library snapshot captures artifact source, tests and documentation before this report. The LocalTell full suites used snapshot `5f6f9512a0dafa4c34ebcd86213d340d1169dd04`. The final LocalTell snapshot changes only the screen test's wait for enabled dialog buttons. LocalTell uses the external `.gradle/recovery141-consumer.init.gradle` script to resolve 1.4.1 in the detached checkout. Its production dependency declarations still target published 1.4.0. Source changes require a fresh snapshot and repeat validation of affected artifacts and their consumers.

| Production file | Change |
| --- | --- |
| `dropbox-sync/.../ManualBackupPasswordManager.kt` | Adds a typed restore result after public backup validation. An explicit original password bypasses the vault. Legacy `decode` retains its signature and error codes. Clears decoded bytes if cancellation prevents transfer to the caller. |
| `dropbox-sync-compose/.../ManualBackupControls.kt` | Uses the shared typed decision, preserves file/provider errors, guards the active request, and releases buffers on dismissal or disposal. |
| `dropbox-sync-compose/src/main/res/{values,values-ta,values-sa}/strings.xml` | Explains inaccessible saved credentials in English, Tamil and Sanskrit. |
| `sync-crypto/.../BackupCompression.kt`, `PasswordEnvelope.kt` | Rejects a v3 header whose declared payload cannot hold the shortest ARGZ frame. Valid raw, ARGZ and ARDS v1–v3 wire formats remain compatible. |
| `gradle.properties` | Sets all four modules and the sample to 1.4.1. |

Library test changes are in `ManualBackupPasswordManagerTest.kt` (Keystore and record failures, retries, invalid inputs, four write modes), `PasswordEnvelopeTest.kt` (v3 framing boundary) and `DropboxDialogsComposeTest.kt` (recovery, cancellation, provider failure, matching restore and localized dialogs). Documentation changes are in `README.md`, `CHANGELOG.md` and `documentation/{API,INSTALLATION,INTEGRATION-GUIDE,MANUAL-BACKUPS,PUBLISHING,RELEASE-RUNBOOK,TEST-REPORT}.md`.

In the detached LocalTell checkout, `AppBackupViewModel.kt` maps the new result to the existing `BackupRestoreScreen`. Its production constructor still creates the configured manager and repository. The test revision adds screen instrumentation in `DropboxBackupStorageTest.kt`, its test dependency in `app/build.gradle.kts` and an updated assertion in `scripts/test_saved_places_backup_contract.py`. LocalTell uses the library's existing encryption and validation APIs throughout.

`DeviceStore` retains Android Keystore storage and atomic replacement. Automatic access failures leave the saved credential intact. Explicit restore passwords never enter storage. Authentication and applicable limits precede handing bytes to the host, which still validates the payload, shows a preview, and applies confirmed writes transactionally. An incorrect password and a failed authentication tag share an outcome. Authenticated inner framing can only be validated after a successful decrypt. Manual recovery has no access to Dropbox credentials, rotation/reset state, schedules or retention.

### Library validation

| Check | Passed | Failed | Skipped | Details |
| --- | ---: | ---: | ---: | --- |
| Library JVM tests | 102 | 0 | 0 | 75 core, 21 crypto, 6 Android adapter |
| Android native instrumentation | 36 | 0 | 0 | 18 each on API 26 and API 35 |
| Separate process restart phases | 4 | 0 | 0 | Save, force-stop, verify on API 26 and 35 |
| Sample instrumentation, API 26 | 28 | 2 | 0 | Parallel full run |
| Sample instrumentation, API 35 | 29 | 1 | 0 | Parallel full run |
| Sample isolated reruns | 3 | 0 | 0 | Two on API 26, one on API 35 |
| Translation parity | 2 | 0 | 0 | Tamil and Sanskrit each include all 165 English string keys |
| Independent Node protocol vectors | 2 | 0 | 0 | ARDS v2 and compressed ARDS v3 |

Gradle lint, debug, minified release and instrumentation APK assembly passed. Both isolated Maven consumers compiled debug and minified sample releases. The repository artifact script and metadata audit passed for both coordinate groups, including internal transitive versions and primary, sources and documentation archives. Offline Dokka produced documentation with external package-list lookup warnings.

Three Compose tests reached their 20-second wait during the parallel full runs. API 26 timed out in the setup/historical restore scenario and the change/reset review scenario. API 35 timed out in the forgotten-password reset scenario. Each passed when run individually from the same APK. English light, Tamil light and Sanskrit dark recovery tests passed on both API levels in the original runs. The localized policy tests, visibility toggle, requirement indicators and confirmation mismatch also passed. On the 320 × 640 API 26 screen, the keyboard was visible and the confirmation input received focus after scrolling the password dialog.

`javap -public -s` retained 283 descriptors across 20 classes compared with published 1.4.0, covering the manual manager and results, Dropbox façade, Compose entry points, core and crypto. The comparison excludes synthetic private-access bridges. A Kotlin client compiled with the published 1.4.0 core and crypto JARs ran with the corresponding 1.4.1 JARs.

### Staged artifacts

LocalTell's debug runtime classpath resolved all four `io.github.actionanand.ar` modules at 1.4.1. Each binary matched the SHA-256 of the isolated stage. The 40-entry manifest for both coordinate groups, including POM, Gradle module metadata, source and documentation artifacts, is in `.gradle/recovery141-SHA256SUMS` with paths relative to the library root.

| Binary | Maven Central staging SHA-256 | JitPack-group staging SHA-256 |
| --- | --- | --- |
| `sync-core-1.4.1.jar` | `f5ef45a7410d0a65a6c8fbbd4099b2d27e4e8dabb3eac9574f3f8c38c619811b` | `f625630e5885235732a0437870265c2b92b6650434002051907d27f782e0288c` |
| `sync-crypto-1.4.1.jar` | `3911dc784fb2b48b9fbc58464b11777eb2cb653b1d3cb7341afc357322065860` | `f9d1215dcb6f8a14082eabe0f0187c8803eddee95e90cf73b6a00224608777c0` |
| `dropbox-sync-1.4.1.aar` | `29de953f011ce651429e05a2295b38e25487d1a15ee8a78a23b5b599cc2d1bda` | `29de953f011ce651429e05a2295b38e25487d1a15ee8a78a23b5b599cc2d1bda` |
| `dropbox-sync-compose-1.4.1.aar` | `03f5778ec30f44ed4d5b965a525668e98f5209b7453a299fde2f1e756300397e` | `03f5778ec30f44ed4d5b965a525668e98f5209b7453a299fde2f1e756300397e` |

### LocalTell validation

| Check | Passed | Failed | Skipped | Details |
| --- | ---: | ---: | ---: | --- |
| Python host tests | 54 | 0 | 0 | Existing host suite with candidate API assertion |
| JVM tests | 312 | 0 | 1 | Windows symlink test skipped because the process lacks symlink creation privilege |
| API 26 instrumentation | 19 | 0 | 0 | Includes the same screen flow on a 320 × 640 emulator |
| API 35 instrumentation | 19 | 0 | 0 | Includes the existing app screen and ViewModel with real FileProvider reads |
| Separate process restart phases | 4 | 0 | 0 | Save and verify across force-stop on API 26 and API 35 |
| API 35 offline screen, initial revision | 1 | 0 | 0 | Wi-Fi and mobile data off, with no active default network |
| API 26 targeted screen runs, initial revision | 1 | 2 | 0 | One passing retry with an active network, two setup cancellation timeouts |
| Final offline screen reruns | 2 | 0 | 0 | One each on API 26 and API 35, no active default network on either device |

LocalTell debug lint, debug APK and instrumentation APK assembly, minified release APK and release AAB all passed. The geographic verifier found the expected 6,032,996-byte packaged asset in all three app artifacts, with SHA-256 `e34ce12b0ad1d5a289704a30848fcb021f6a09ed70babf421e90136df1ebb4e0`. The native-symbol verifier exited successfully and warned that all four ABI copies of `libandroidx.graphics.path.so` lack embedded debug symbol metadata. The AndroidX dependency could not be stripped further while packaging. The library and both LocalTell checkouts passed Git whitespace validation.

The synthetic full-capacity JVM fixture used the configured 500 journeys, 100 saved places with custom names, 5 MiB logical file limit and `.bklt` filename. The original payload was **5,039,945 bytes**. ARGZ was **20,182 bytes** (249.72:1), and encrypted ARGZ inside ARDS v3 was **20,259 bytes** (248.78:1). The decoded backups matched the original application fingerprint in both cases. Highly repetitive fixture content accounts for the ratio. Stored size varies with actual backup data.

The on-device full-capacity restore used a named 100-place and 500-journey fixture, previewed both record counts, applied the restore to isolated SQLite databases and matched the source fingerprint. The production screen test drove setup cancellation, setup continuation, repeat export, matching-password preview, historical retry, changed-password settings, corrupted-vault recovery, cancel and reselection, invalid UTF-8 and schema rejection, and reset consent. It gives the existing ViewModel a FileProvider URI at the picker callback boundary. The system document UI itself was outside this check. The existing Dropbox history test exercised a compressed backup, temporary original-password restore and credential isolation against the demonstration remote.

The API 26 screen test reached its 30-second wait after the setup Cancel action in two early runs. One intermediate retry passed with a default network still present. The final harness waits for the dialog button to be enabled before tapping it. The rebuilt instrumentation passed on both APIs with the default network absent, using the same candidate app APK and staged library binaries. No Compose runtime linkage error occurred in the exercised flows.

### Release gates

The API 35 debug in-place replacement passed. The previous LocalTell debug binary using published AR Dropbox Sync 1.4.0 and the candidate using 1.4.1 were signed with the same validation debug key and installed with data preserved. The first install timestamp stayed the same. A scoped manual credential created by the previous binary remained usable after replacement, and the candidate created and decrypted a compressed backup. The save and verify instrumentation phases each passed. This smoke test held the app's version code fixed and did not exercise production signing or persisted Dropbox credentials and schedules.

Live Dropbox OAuth, transfers, account isolation, scheduling, retention, password rotation and reset still require an authorized test account and isolated folder. Demonstration remotes cover integration behavior without contacting the provider. A production-representative signed upgrade needs a compatible previous and candidate APK pair to verify application data, manual and Dropbox credentials and schedules in place. The isolated builds use synthetic data and a synthetic Dropbox app key. Registry availability and signing require separate maintainer verification after approval.

## 1.4.0 backup password reuse candidate

The candidate is based on `9bb0f03` on `feature/backup-password-reuse`. Dropbox history previously forwarded a null password directly to the engine. The Compose panel also handled only `PASSWORD_REQUIRED` as a prompt condition. The facade now asks for the matching account and dataset's saved password after validating the selected encrypted file's revision, content hash and public framing. The panel handles both missing passwords and authentication failures. A temporary historical password never changes the currently saved password or rotation state. Explicit password-free probes used during password setup still call the original engine method.

Manual file encryption previously exposed codecs only. `ManualBackupPasswordManager` now adds opt-in persistence and typed offline operations. It uses the existing Keystore AES-GCM vault protection with a domain-separated manual scope derived from the Android package and dataset namespace. A coroutine lock and an app-private file lock serialize access. Atomic record replacement and alternating reset key slots preserve the prior record if replacement fails. Raw and ARGZ restores and explicit password overrides can run independently of the vault. The Compose controls handle setup, reset consent, change and one-time restore passwords. The sample supplies document I/O, a save/share flow and a separate notes restore confirmation. [Manual password API](MANUAL-BACKUPS.md)

### Verification

- The repository's JDK 17, Gradle 9.5.0, Kotlin 2.4.20, AGP 9.3.1 and SDK 36 were used. The JVM suite passed 101 tests with zero failures or skips. Lint, source debug and minified release builds, and both instrumentation APK builds passed.
- The four 1.4.0 modules were staged separately under the Maven Central and JitPack coordinate groups. The artifact validator passed for each group. Both isolated sample consumers resolved the four matching modules and passed debug and minified release assembly. Offline Dokka generation completed with warnings about external package-list lookups.
- The 16-test native instrumentation suite passed on Android API 26 and API 35. The full API 35 sample suite passed all 27 tests. The full API 26 sample run passed 26 tests and timed out in the existing password-dismissal accessibility fixture. After removing the extra global Back action from that fixture, it passed a targeted rerun on both API levels. The corrected history-dialog test also passed independently on both API levels. Instrumentation APKs ran directly through AndroidJUnitRunner on the emulators.
- Manual credential setup in one instrumentation process and encode verification after a force-stop and fresh instrumentation process passed on API 26 and API 35. Tests used synthetic passwords and local mock transport.
- Translation validation found all 164 library keys and all 12 new sample keys present in Tamil and Sanskrit.

### Compatibility

Compared the published Maven Central 1.3.0 artifacts to the staged 1.4.0 artifacts with `javap -public -s`. The config, engine, facade, crypto codecs, Compose password dialogs and panel retained their existing JVM method descriptors, including default-argument bridges. Compiler-generated accessors for private implementation were excluded. A Kotlin JVM caller compiled against the published 1.3.0 core and crypto artifacts ran with the candidate artifacts without recompilation.

Dropbox history preview has one intentional behavior change for existing callers. Null now tries the saved password for verified encrypted backups. Explicit passwords, legacy file support and restore confirmation retain their existing behavior. Adoption of the manual password manager is opt-in, and its vault scope is separate from legacy Dropbox data.

### Changed files

- `sync-core` updates `BackupEngine.kt` and `LargeBackupTest.kt`. `sync-crypto` updates `PasswordEnvelope.kt` and `StreamingEnvelope.kt` for reusable public framing checks. Raw, ARGZ and ARDS v1, v2 and v3 layouts are preserved.
- `dropbox-sync` updates `DropboxSync.kt` and `DeviceStore.kt`, adds `ManualBackupPasswordManager.kt), and adds `ManualBackupPasswordManagerTest.kt` and `SavedRestorePasswordTest.kt` under Android instrumentation.
- `dropbox-sync-compose` updates `DropboxDialogs.kt` and `DropboxSyncPanel.kt`, adds `ManualBackupControls.kt`, and updates the English, Tamil and Sanskrit `strings.xml` resources.
- `sample-app` updates `NotesActivity.kt`, `NotesApplication.kt` and `README.md`, adds `ManualNotesBackups.kt` and the three localized `manual_backups.xml` resource files, and updates `DemoSyncTest.kt`, `DropboxDialogsComposeTest.kt` and `DropboxDialogsDeviceTest.kt`.
- Repository documentation updates include `README.md`, `CHANGELOG.md`, `documentation/API.md`, `ENCRYPTION.md`, `INSTALLATION.md`, `INTEGRATION-GUIDE.md`, `PUBLISHING.md`, `RELEASE-RUNBOOK.md`, the new `MANUAL-BACKUPS.md` guide and this report. `gradle.properties` supplies 1.4.0 to all four modules and the sample.

### Release handover

Live Dropbox testing and signed consumer upgrade validation remain pending release checks. The existing workflows still govern review, real Dropbox validation with synthetic data, release authorization, Central staging and JitPack verification. Confirm public 1.4.0 availability in the intended registry before upgrading ordinary consumer dependencies. [Publishing checklist](PUBLISHING.md) · [Release runbook](RELEASE-RUNBOOK.md)

Review the local diff from the repository root before committing and pushing the feature branch from WSL2.

```bash
git branch --show-current
git status --short
git diff --check
git diff --stat
git add -- README.md CHANGELOG.md gradle.properties documentation dropbox-sync dropbox-sync-compose sample-app sync-core sync-crypto
git diff --cached --check
git diff --cached --stat
git commit -m "Add reusable backup password management"
git push -u origin feature/backup-password-reuse
```

## 1.3.0 compression candidate

Validated on `feature/optional-backup-compression` from native baseline `6056bc1` (1.2.1). The local candidate uses 1.3.0 for all four Maven modules. Maven Central returned HTTP 404 for the four 1.3.0 POM URLs at the time of the check.

### Pipeline and format

Plaintext file adapters previously uploaded their export directly, bypassing byte-array protection. Compression now runs in `BackupEngine.withPayload` for both adapter types. It applies to ordinary, forced and scheduled writes, rotation and reset recovery. It preserves the host encoding and fingerprint. Receipt sizes and provider hashes cover the actual stored payload. Prepared-upload recovery still compares the existing recorded bytes and remote receipt. An unchanged-data check does not create a backup when only the write flag changes.

`compressionEnabled` defaults to false. `maxDecodedBackupBytes` sets a separate logical limit. ARGZ stores a versioned, length-checked single GZIP member. ARDS v3 authenticates the complete ARGZ frame before any decompressed bytes reach the adapter. Existing raw and ARDS v1/v2 data remain readable. Manual callers can opt in with the new overload of `PasswordEnvelope.encrypt` and can use `BackupCompression` for unencrypted files. [Shared wire layouts and independent fixture](BACKUP-PROTOCOL.md) · [Manual APIs](ENCRYPTION.md#manual-backups)

### Verification

- JDK 17, the pinned Gradle 9.5.0 distribution, Kotlin 2.4.20, AGP 9.3.1 and Android SDK 36. The distribution SHA-256 matched the wrapper pin.
- Passed all 101 JVM tests, Android lint, debug builds and the minified sample release build. The tests cover legacy readers, strict framing, wrong passwords, decoded limits, temporary-file cleanup, logical identity, rotation, reset and prepared retries in both write flag directions. All 11 large-file tests passed again under a 96 MiB JVM heap, including byte-verified 256 MiB encrypted backups and restores.
- Node regenerated the independent fixture byte for byte in the original environment. Kotlin read the Node ARGZ and ARDS v3 outputs, and Node Web Crypto opened the Kotlin writer's ARDS v3 output. The follow-up fixture generator normalizes the GZIP OS byte; different zlib versions may produce equivalent compressed representations.
- The repository artifact validator passed for the four locally staged Maven Central coordinates. The sample's debug and minified release builds resolved those four 1.3.0 artifacts through the existing isolated Maven consumer path. The artifact check inspected package files, POM licensing and generated documentation. External Dokka package-list lookups were unavailable in the offline environment.
- The library passed 9 instrumentation tests on each of Android API 26 and API 35. They included a scheduled encrypted compressed upload and multi-record v3 verification with the Android provider. The sample passed all 25 tests on API 35. Gradle's `connectedDebugAndroidTest` stopped before launching tests because the offline cache lacked `com.android.tools.utp:android-test-plugin-host-additional-test-output:32.3.1`. The instrumentation APKs were run directly with the same AndroidJUnitRunner.
- Tamil and Sanskrit translation validation and `git diff --check` passed.

### Synthetic benchmark

The JVM produced both encrypted forms from each identical input. The transaction fixture contains 24,000 generated JSON records. The media proxy is seeded incompressible bytes of the same size. The table reports observed GZIP times across two host runs and excludes encryption and I/O time.

| Input | Original bytes | GZIP bytes | ARGZ bytes | ARDS v1 bytes | ARDS v3 bytes | Stored change | GZIP time |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Transactions | 2,030,671 | 131,932 | 131,950 | 2,030,728 | 132,027 | −93.50% | 36–95 ms |
| Incompressible media proxy | 2,030,671 | 2,031,309 | 2,031,327 | 2,030,728 | 2,031,420 | +0.034% | 85–196 ms |

File adapters use fixed-size GZIP buffers and run authentication in 1 MiB records. They trade temporary disk space and added CPU work for bounded processing memory. The benchmark measures synthetic payloads on this host and gives no estimate for user data or real Dropbox throughput.

### API and ABI

`javap -public -s` compared `DropboxSyncConfig`, `BackupEngine`, `PasswordEnvelope` and `StreamingEnvelope` with their baseline 1.2.1 JARs. The existing descriptors remain, including the config constructor, Kotlin default-argument constructor, `copy` and `copy$default`. A Kotlin caller compiled against 1.2.1 ran against 1.3.0 without recompilation, exercising default configuration, copying, destructuring and legacy crypto calls. Kotlin callers retain existing named/default-argument source usage. The data class includes new properties in its primary constructor, generated equality, hash code and string representation. Reflection, Java source that calls the full positional constructor or `copy`, and code with typed Kotlin constructor or copy references may require source updates. The old calls remain available for JVM linkage. `sync-core` now declares `sync-crypto` as a runtime dependency in Maven metadata.

### Changed files

- `sync-core` implementation and tests include `build.gradle.kts`, `BackupEngine.kt`, `BackupModels.kt`, `BackupEngineTest.kt` and `LargeBackupTest.kt`.
- `sync-crypto` implementation and tests include `BackupCompression.kt`, `PasswordEnvelope.kt`, `StreamingEnvelope.kt`, `BackupCompressionTest.kt` and `backup-compression.properties`.
- `dropbox-sync` instrumentation changes are in `PasswordSetupPauseTest.kt` and `PreparedSnapshotTest.kt`.
- Fixture generator `scripts/backup-compression-vector.mjs`, coordinated candidate version in `gradle.properties`, `README.md`, `CHANGELOG.md` and documentation in `API.md`, `BACKUP-PROTOCOL.md`, `CONFIGURATION.md`, `ENCRYPTION.md`, `FILE-BACKUPS.md`, `MIGRATION.md` and this report.

### Remaining release checks

The next Angular stage needs a strict ARGZ and ARDS v3 implementation and bidirectional tests with the two production libraries, including legacy and malformed files. The Node fixture checks cover the wire format without exercising the Angular runtime. Live Dropbox transfer, cancellation and recovery checks and consumer upgrade validation remain release checks. All staging for this change is local to the repository.

## 1.2.1 reset follow-up at `3afc935`

Regression coverage opens **Forgot password?** from the Change password
dialog using a verified account with a working stored password. The test
confirms the reset, interrupts deletion, and verifies that the panel offers
**Resume password reset** and **Review Dropbox files again** while hiding the
ordinary retry, abandonment, and backup inspection controls.

The empty-list tests verify policy and confirmation, an authenticated recovery
copy when local data exists, and password setup without an upload when both
sides are empty. Separate tests reject nonempty listings with no eligible files.
Journal tests cover verified deletions after a lost response, evidence surviving
re-review and Android storage, and preservation of unresolved markers for
retained files and reused paths.

| Check | Result |
| --- | --- |
| JVM | 89 passed across core, crypto, and Android. |
| Android API 26 | All 7 native and 25 sample cases passed, including the isolated retry of the existing setup-prompt accessibility case. |
| Android API 35 | All 7 native and 25 sample cases passed, including isolated retries of the two existing accessibility cases after dismissing an unrelated Google Messages ANR overlay. |
| Build and lint | Debug, R8-minified release, and instrumentation APKs built. Debug and release lint reported zero errors. |
| Localization and whitespace | All 151 keys matched across English, Tamil, and Sanskrit. `git diff --check` passed. |

The public JVM descriptor check preserved the existing reset state, outcome,
and engine members, including the original reset state constructor and copy.
The run logs use the `recovery-edge-` prefix under `.gradle/ar-toolchain`.
Live Dropbox reset and concurrent-device validation remain release gates.

## 1.2.1 password setup and recovery

The starting checkout was `804423b` on `fix/password-setup-recovery`.
The crash was reproduced on an API 26 emulator inside the LocalTell debug
host using the published 1.2.0 Compose AAR and LocalTell's own Material3
runtime. The test connected the real panel to a synthetic account, left the
backup password unset, and opened Schedule and network settings.

```text
FATAL EXCEPTION: main
Process: com.actionanand.localtell.app.debug
java.lang.NoSuchMethodError: No static method ExposedDropdownMenuBox(...)V
  in androidx.compose.material3.ExposedDropdownMenu_androidKt
  at com.actionanand.ar.dropboxsync.compose.DropboxDialogsKt.Choice(DropboxDialogs.kt:139)
  at com.actionanand.ar.dropboxsync.compose.DropboxDialogsKt.DropboxScheduleDialog$lambda$22(DropboxDialogs.kt:74)
```

The experimental Material3 selector had a different binary signature in the
host runtime. Password gating prevented the affected path before setup.
Opening it after setup still required replacing the selector. The replacement
uses stable observable selections in the dialog's scrollable content. The
panel scopes localized resources without replacing the Android window context.
The isolated LocalTell debug harness passed schedule, time and network
selection in English, Tamil and Sanskrit on API 26 and API 35 using the fix
and its original Material3 runtime.

Minified testing exposed a separate startup failure. The R8 stack retraced
to `Room.getGeneratedImplementation` calling the no-argument
`WorkDatabase_Impl` constructor. The Android library now keeps that
constructor. The corrected minified sample APK launched normally on both
emulators. The separately shrunk instrumentation runner failed to load shared
AndroidX tracing and Kotlin classes. The minified regression therefore used
Android UI automation against an isolated LocalTell APK with the real panel,
without loading the instrumentation runner in the app process.

| Check | Result |
| --- | --- |
| JVM | 85 passed across core, crypto and Android. |
| Debug instrumentation | 7 native library tests and 23 sample tests passed on each of API 26 and API 35. The sample matrix covers English, Tamil and Sanskrit with light and dark themes. |
| Debug and release lint and assembly | Passed for both Android library modules and the sample. R8 ran for the sample release. |
| Minified LocalTell runtime | All 12 combinations of API 26 or 35, English or Tamil or Sanskrit, and light or dark passed. The test opened the actual settings dialog after authentication, saved Wi-Fi, reopened it, and verified the selection. |
| Resource key audit | 149 keys in each of English, Tamil and Sanskrit. |
| Git whitespace | Passed. |

JVM regressions cover a lost upload response, a lost conditional-delete
response, a revised remote file, a replaced recovery point, an empty device,
fixed-name safety, ownership and pending uploads. Android tests exercise an
actual Android Keystore record reopened through a fresh store instance. The
sample uses real Compose dialogs and synthetic Dropbox transport for the
explicit Sync now retry, legacy unlock, restore review, progress, keyboard
and confirmed reset flows.

The API surface comparison preserved prior public members of `DropboxSync`,
`DropboxDialogsKt` and `DropboxSyncPanelKt`. The loader uses host theme colors
and displays stationary arcs when animations are disabled. [Loader inspiration](https://cssloaders.github.io/#circle)

The baseline Logcat, instrumentation results and minified runtime UI logs are
under `.gradle/ar-toolchain/recovery-*.log`. The reproduction used isolated
APK builds and synthetic Dropbox transports.

Live validation requires an isolated Dropbox account and managed folder.
Exercise OAuth, interruption after a conditional delete, and a second device
changing a reviewed revision while reset is pending. Verify the new encrypted
copy independently, confirm unrelated files and the local database survive,
and run a representative signed LocalTell upgrade before release.

## 1.2.0 candidate

### Hosted API 35 follow-up

Run `49013218444` passed the build job and 16 of 17 sample instrumentation tests, including the previous setup/unlock, password validation and network dropdown failures. The remaining localized-rule assertion exposed an actual locale mismatch: the Sanskrit label contained ASCII `8` instead of Devanagari `८`. The password dialog now captures the host composition locale before entering the dialog window and passes it to every formatted rule and the character counter. The existing exact localized assertion is unchanged; a new hosted run must confirm the fix.

GitHub Actions run `49011130799` passed the build job but failed four sample dialog instrumentation tests while the API 26 local run had passed. The failures were timeouts in platform accessibility queries for the password mismatch, localized rules, selected dropdown option, and setup-to-unlock submission. Those four scenarios now use Compose's native semantics testing APIs and stable, non-secret test tags, including direct field selection and scroll actions, enabled-state and selected-state assertions. The real IME geometry test and manual-sync prompt dismissal device test remain in the suite. No tests are skipped or disabled; the API 35 workflow is unchanged. Hosted and local reruns are required to confirm this correction.

### Final review of `7934dc9`

- Regression cases include repeated multi-character units, decorated repeated characters, prefixed and suffixed keyboard and sequential patterns, and host-name variants. Negative cases cover near-repetitions and unrelated passwords containing the same keyboard, numeric or host-name text.
- The sample exercises an encrypted head appearing after an open setup dialog, temporary listing failures during creation and unlock, an incorrect password, and authentication with the original weak password. It checks that both remote recovery points, local edits, account and schedule remain in place.
- A filesystem transport fixture starts a plaintext upload under the earlier policy, verifies the protected engine rejects that retained payload even after password setup, abandons it explicitly, and verifies a new encrypted upload while preserving the earlier recovery point. The existing startup fixture covers the account, Wi-Fi policy, schedule and upload gate.
- The LocalTell candidate uses the library’s `ARDS_V1_OVERHEAD_BYTES` and screens variations of its configured app name. The ordinary build stays on the published Maven Central 1.1.0 dependency. The release gates below call for live Dropbox and a representative signed LocalTell upgrade.

The review library build passed 80 JVM tests, lint, debug and minified release assembly. All six library and 17 sample instrumentation tests passed on API 26. A targeted `javap -public -s` comparison preserved the reviewed public descriptors across eight classes, including the old Kotlin constructors, data-class methods and Compose and Android facade overloads. The ordinary LocalTell debug build resolved Maven Central 1.1.0. The 1.1.0 compatibility source retains its legacy size calculation because that public facade predates the shared constant.

The artifact validator passed for all four modules in both isolated coordinate groups. The sample assembled in debug and minified release modes against each coordinate group. The non-Compose consumer built with no Compose runtime dependency. All eight `LargeBackupTest` cases passed with a 96 MiB test heap, including the 256 MiB encrypted round-trip. LocalTell passed lint, debug and minified release assembly against the isolated Central-form candidate, with 304 JVM tests passed, one skipped, and all 12 API 26 instrumentation tests passed. Debug lint reported zero errors, with 8 Android library warnings, 6 Compose warnings, 6 sample warnings, and 151 LocalTell warnings. Git whitespace validation passed in both checkouts.

The final-review runs use the reproduction commands below with isolated repositories `.gradle/ar-toolchain/12-review-central-m2` and `.gradle/ar-toolchain/12-review-jitpack-m2`. Emulator and build logs use the `12-review-` prefix.

Work is on `feature/password-policy-ui` in the library and `feature/dropbox-sync-1-2-0` in LocalTell. The initial library baseline completed tests, lint and debug and minified release assembly. The initial LocalTell offline baseline lacked cached Central 1.1.0 metadata. After fetching it, the baseline exposed an unresolved initializer in both app variants. The feature branch selects and compiles one version-specific initializer using AGP Kotlin source sets.

The candidate passed all 78 JVM tests. Coverage includes default policy, Unicode and UTF-16 compatibility, each rule, LocalTell’s 7/8/18/19-character boundaries, common and substituted passwords, ARDS v1/v2, the synthetic 256 MiB encrypted restore, upload-session recovery, and the setup gate before forced upload. Fixtures use local providers or transport test doubles.

The separate seven-test large-backup run passed with a 96 MiB test JVM heap. Both debug and minified release sample builds resolved the isolated Maven artifacts under each coordinate group. A standalone non-Compose Android consumer assembled with no Compose artifacts in its runtime dependency tree.

`javap -public -s` preserved prior public members across 22 selected classes from all four artifacts, including the Compose dialog overloads and Kotlin default-argument methods. The comparison excluded synthetic accessors for private implementation and the synthetic bridge to the private Android facade constructor. Both local coordinate groups passed archive and metadata validation. A resource audit matched 133 English keys and positional format arguments in the Tamil and Sanskrit variants.

The ordinary LocalTell debug build resolved Maven Central 1.1.0. The isolated candidate, rebuilt with the packaged keyboard fix and password gate, passed lint, debug, minified release and Android test APK builds. It passed 304 JVM tests with one skipped and all 12 API 26 instrumentation tests. Installing the candidate over the ordinary same-signature debug build preserved a synthetic app-private marker. A representative signed upgrade with an existing OAuth binding and production-format archives remains a separate check.

The library passed six API 26 instrumentation tests, and the final sample suite passed all 15 with zero failures or skips. The sample tests cover native password creation, confirmation, plaintext-to-encrypted migration, and unlock and restore with short and over-maximum legacy passwords. The Compose tests used a 320 px-wide emulator, with screen captures in English, Tamil and Sanskrit. The keyboard regression opened the input method with enlarged Sanskrit text in dark mode. It verified that the focused field kept its full pre-keyboard height and that both action buttons remained above the keyboard. Earlier runs exposed overlapped controls and viewport/accessibility assumptions. The final implementation uses keyboard insets and scrolls the focused field after the viewport changes.

The password-setup pause regressions cover a forced engine upload with a retained session, manual and scheduled worker calls on a newly opened persisted dataset, cancellation of the setup prompt, explicit restore of plaintext, and resumption with a verified encrypted backup. The Compose test dismisses the prompt, checks that a second manual sync does not reopen it, then opens it through **Set backup password**. The restart fixture seeds connection and schedule on disk before facade initialization, using a synthetic provider.

### Reproduction commands

Use Gradle 9.5.0 and JDK 17. Library builds use Android SDK 36 and LocalTell builds use SDK 37. `gradle` below refers to that installed Gradle. The library also supports `gradlew.bat`.

The Windows run used `.gradle/ar-toolchain/gradle/gradle-9.5.0/bin/gradle.bat`, `--max-workers=3`, and `emulator-5582`. The final isolated repositories are `.gradle/ar-toolchain/12-pause-central-m2` and `.gradle/ar-toolchain/12-pause-jitpack-m2`. Emulator screenshots are in `.gradle/ar-toolchain/12-screenshots`.

```text
gradle --offline --max-workers=3 test lint assembleDebug assembleRelease :dropbox-sync:assembleDebugAndroidTest :sample-app:assembleDebugAndroidTest publishToMavenLocal -Dmaven.repo.local=<central-repo>
gradle --offline --max-workers=3 :sample-app:assembleDebug :sample-app:assembleDebugAndroidTest :dropbox-sync-compose:lint
gradle --offline --max-workers=3 assembleRelease publishToMavenLocal -Dmaven.repo.local=<central-repo>
gradle --offline --max-workers=3 publishToMavenLocal -Pjitpack -Dmaven.repo.local=<jitpack-repo>
bash scripts/validate-artifacts.sh <central-repo>
bash scripts/validate-artifacts.sh <jitpack-repo> com/github/actionanand/ar-dropbox-sync
gradle --offline :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -Dmaven.repo.local=<central-repo>
gradle --offline :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -PconsumeJitPack -Dmaven.repo.local=<jitpack-repo>
gradle --offline -I <heap-limit-init> :sync-core:test --tests '*LargeBackupTest'
gradle --offline -p <non-compose-smoke-project> assembleDebug dependencies --configuration debugRuntimeClasspath -Dmaven.repo.local=<central-repo>
gradle :dropbox-sync:connectedDebugAndroidTest :sample-app:connectedDebugAndroidTest
adb -s <emulator-serial> shell am instrument -w -r -e class com.actionanand.ar.dropboxsync.sample.DropboxDialogsDeviceTest com.actionanand.ar.dropboxsync.sample.test/androidx.test.runner.AndroidJUnitRunner
adb -s <emulator-serial> shell am instrument -w -r com.actionanand.ar.dropboxsync.sample.test/androidx.test.runner.AndroidJUnitRunner
git diff --check
```

The heap-limit init script contains `allprojects { tasks.withType(Test).configureEach { maxHeapSize = '96m' } }`.

For LocalTell use `DROPBOX_APP_KEY=arsynthetic0001` for tests that never connect to Dropbox. Run the following in the corresponding checkout. Use a dedicated registered key and account for live tests.

```text
gradle --offline :app:assembleDebug :app:dependencyInsight --dependency dropbox-sync-compose --configuration debugRuntimeClasspath
gradle --offline :app:testDebugUnitTest :app:lint :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest -ParDropboxSyncMaven=<central-repo> -PlocaltellDropboxTestEncryption=true
gradle :app:connectedDebugAndroidTest -ParDropboxSyncMaven=<central-repo> -PlocaltellDropboxTestEncryption=true
```

### Remaining live release checks

1. On a dedicated Dropbox account and an isolated test folder, seed plaintext and ARDS archives from existing app builds. Include weak, short, and over-maximum passwords, a saved schedule, custom places and journey data.
2. Install a same-signature production candidate over that synthetic installation. Verify connection and schedule retention, then open Backup & Restore. Confirm the configuration and the absence of size and retention editors in LocalTell.
3. Verify that scheduled and manual writes cannot produce plaintext while setup is pending. Create a password, verify the new encrypted archive independently, and confirm the previous recovery point can still be restored. Unlock a separate dataset with its original password and rotate it.
4. Interrupt encryption activation and rotation. Restart and retry on the configured network. Verify the existing recovery point and exact payload are preserved, and use explicit resolution if two devices upload competing backups.
5. Exercise English, Tamil and Sanskrit on a narrow screen with enlarged fonts in both themes. Check the action row, field hit targets, dismiss and save behavior, and the first-time setup and legacy unlock prompts.
6. Follow the [release runbook](RELEASE-RUNBOOK.md) after the above checks. Verify anonymous artifacts from each public registry before promoting LocalTell’s 1.2.0 dependency and source set.

Suggested library commit message is `Add configurable backup password policy and refine Compose controls`. Suggested LocalTell commit message is `Integrate Dropbox Sync 1.2.0 password policy and lock backup preferences`.

### Changed files

Library candidate.

```text
CHANGELOG.md
documentation/API.md
documentation/CONFIGURATION.md
documentation/ENCRYPTION.md
documentation/INSTALLATION.md
documentation/INTEGRATION-GUIDE.md
documentation/MIGRATION.md
documentation/PUBLISHING.md
documentation/RELEASE-RUNBOOK.md
documentation/TEST-REPORT.md
dropbox-sync/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/PasswordSetupPauseTest.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxDialogs.kt
dropbox-sync-compose/src/main/kotlin/com/actionanand/ar/dropboxsync/compose/DropboxSyncPanel.kt
dropbox-sync-compose/src/main/res/values-sa/strings.xml
dropbox-sync-compose/src/main/res/values-ta/strings.xml
dropbox-sync-compose/src/main/res/values/strings.xml
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxRemote.kt
dropbox-sync/src/main/kotlin/com/actionanand/ar/dropboxsync/DropboxSync.kt
gradle.properties
README.md
sample-app/build.gradle.kts
sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/DropboxDialogsDeviceTest.kt
sample-app/src/androidTest/kotlin/com/actionanand/ar/dropboxsync/sample/PasswordPolicyDeviceTest.kt
sample-app/src/main/kotlin/com/actionanand/ar/dropboxsync/sample/NotesApplication.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/BackupEngine.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/FileBackup.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/PasswordPolicy.kt
sync-core/src/main/kotlin/com/actionanand/ar/dropboxsync/WeakPasswords.kt
sync-core/src/main/resources/ar-dropbox-sync/common-passwords.txt
sync-core/src/main/resources/ar-dropbox-sync/LICENSE-SecLists.txt
sync-core/src/test/kotlin/com/actionanand/ar/dropboxsync/LargeBackupTest.kt
sync-core/src/test/kotlin/com/actionanand/ar/dropboxsync/PasswordPolicyTest.kt
sync-crypto/src/main/kotlin/com/actionanand/ar/dropboxsync/crypto/PasswordEnvelope.kt
```

LocalTell candidate.

```text
app/build.gradle.kts
app/src/androidTest/java/com/actionanand/localtell/app/dropbox/DropboxPreferencePolicyTest.kt
app/src/dropboxCandidate/kotlin/com/actionanand/localtell/app/dropbox/LocalTellDropboxCandidate.kt
app/src/dropboxCandidateAndroidTest/kotlin/com/actionanand/localtell/app/dropbox/DropboxCandidatePasswordTest.kt
app/src/dropboxStable/kotlin/com/actionanand/localtell/app/dropbox/LocalTellDropboxStable.kt
app/src/main/java/com/actionanand/localtell/app/dropbox/LibraryDropboxIntegration.kt
app/src/main/java/com/actionanand/localtell/app/dropbox/LocalTellDropboxInitializer.kt
settings.gradle.kts
```

## 1.1.0 streaming and restart recovery

The candidate remains on `feature/large-backup-capacitor-support`. The LocalTell integration remains on `feature/dropbox-sync-1-1-0`. Tests used synthetic data and an Android API 26 emulator. Local Maven installations use separate directories for the two coordinate groups.

- The final library source build passed all 72 JVM tests, lint, debug assembly, minified release assembly and both instrumentation APK builds. Five library and eight sample Android instrumentation tests passed on API 26, covering JCE ARDS v2, prepared revisions, password activation and rotation, restore, scheduling and migration. The first sample run exposed stale emulator fixture state and timestamp ties. The passing rerun used unique fixture namespaces and distinct file timestamps. Dokka generated documentation with offline external-link warnings.
- The final restricted JVM run passed all six large-backup tests with a 96 MiB maximum heap. The suite took 24.188 seconds and included a 256 MiB encrypted file-adapter upload and restore. The fixture checked the restored bytes, logical data identity and Dropbox content hash through a filesystem provider. It does not measure Dropbox throughput or device memory.
- Node Web Crypto generated and decrypted the Unicode ARDS v2 fixture. The JVM independently read the same bytes and rejected wrong passwords, substituted and missing records, and damaged terminal authentication. Existing ARDS v1 tests passed. The streamed format details and fixture are in [Backup protocol](BACKUP-PROTOCOL.md).
- The history regression feeds 10,501 distinct metadata entries across more than 1,000 synthetic cursor transitions. It also covers identical duplicates, divergent metadata and a repeated cursor. Discovery, comparison and journal state still require memory proportional to metadata volume.
- The engine fixture reopens the journal and retained payload, refuses a changed source revision, then resumes a matching upload. The Android upload-session state machine has separate deterministic tests for a persisted offset, lost append response and expired session. Live Dropbox process termination, reboot, authentication refresh and rate limits remain device checks.
- Source and staged revisions remain distinct from the last verified revision across store reopening and source changes. The Compose sample uses a local provider. LocalTell candidate settings are gated by its isolated debug option.
- LocalTell's ordinary debug build resolved `io.github.actionanand.ar:dropbox-sync-compose:1.0.1`. Installing the isolated 1.1.0 debug APK over that same-signature build with `adb install -r` preserved a synthetic app-private marker. The seven Dropbox instrumentation tests passed on API 26, including saved-place and custom-name fixtures, transactional restoration and the candidate preference policy. This is an app-data preservation smoke test. A signed production-version upgrade with seeded account, settings and archives remains to be exercised.
- LocalTell rebuilt against the final isolated 1.1.0 artifacts. Unit tests reported 303 passed and one skipped. Lint passed with zero errors and 157 warnings. Debug, minified release and Android test APK assembly succeeded, and all seven Dropbox instrumentation tests passed again on API 26.
- Both local coordinate groups passed the repository artifact validator for all four binaries, POMs, source JARs and documentation JARs. The sample assembled in debug and minified release modes against each group of packaged artifacts. A separate non-Compose Android consumer assembled against the Central-form Android artifact, and its debug runtime dependency tree contained no Compose libraries. Git whitespace checks passed in both repositories.

### Reproduction commands

Use JDK 17 and Android SDK 36 for the library. Install Android SDK 37 for LocalTell. Start an API 26 emulator or use a dedicated test device. The `gradlew.bat` commands below are from the corresponding checkout. On Unix use `./gradlew`.

```text
gradlew.bat --offline test lint assembleDebug assembleRelease :dropbox-sync:assembleDebugAndroidTest :sample-app:assembleDebugAndroidTest
gradlew.bat --offline -I heap-limit.init.gradle :sync-core:test --tests '*LargeBackupTest'
node scripts/ards-v2-vector.mjs
python scripts/validate-translations.py
gradlew.bat --offline publishToMavenLocal -Dmaven.repo.local=<central-test-repository>
gradlew.bat --offline publishToMavenLocal -Pjitpack -Dmaven.repo.local=<jitpack-test-repository>
bash scripts/validate-artifacts.sh <central-test-repository>
bash scripts/validate-artifacts.sh <jitpack-test-repository> com/github/actionanand/ar-dropbox-sync
gradlew.bat --offline :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -Dmaven.repo.local=<central-test-repository>
gradlew.bat --offline :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -PconsumeJitPack -Dmaven.repo.local=<jitpack-test-repository>
gradlew.bat --offline -p <non-compose-smoke-project> assembleDebug dependencies --configuration debugRuntimeClasspath -Dmaven.repo.local=<central-test-repository>
gradlew.bat :dropbox-sync:connectedDebugAndroidTest :sample-app:connectedDebugAndroidTest
adb -s <emulator-serial> shell am instrument -w -r com.actionanand.ar.dropboxsync.test/androidx.test.runner.AndroidJUnitRunner
adb -s <emulator-serial> shell am instrument -w -r com.actionanand.ar.dropboxsync.sample.test/androidx.test.runner.AndroidJUnitRunner
git diff --check
```

The Gradle init file contains `allprojects { tasks.withType(Test).configureEach { maxHeapSize = '96m' } }`.

From LocalTell, set `DROPBOX_APP_KEY` to a synthetic alphanumeric value for offline tests that never connect to Dropbox. Run the following against the Central-form repository produced above.

```text
gradlew.bat :app:testDebugUnitTest :app:lint :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest -ParDropboxSyncMaven=<central-test-repository> -PlocaltellDropboxTestEncryption=true
gradlew.bat :app:connectedDebugAndroidTest -ParDropboxSyncMaven=<central-test-repository> -PlocaltellDropboxTestEncryption=true
gradlew.bat :app:assembleDebug :app:dependencyInsight --dependency dropbox-sync-compose --configuration debugRuntimeClasspath
adb -s <emulator-serial> install -r <ordinary-debug-apk>
adb -s <emulator-serial> install -r <candidate-debug-apk>
adb -s <emulator-serial> shell am instrument -w -r -e package com.actionanand.localtell.app.dropbox com.actionanand.localtell.app.debug.test/androidx.test.runner.AndroidJUnitRunner
```

### Live Dropbox and upgrade checks

1. In a dedicated Dropbox test account and folder, upload synthetic encrypted data above 150 MB. Verify the stored size and Dropbox content hash, download it, and compare the complete restored bytes and logical fingerprint.
2. Interrupt an append, kill the process and retry on WorkManager with the same account. Repeat across reboot, transient network loss and refreshed credentials. Check offset continuity and preserve the prior verified backup throughout.
3. Use an expired session and separately lose the final response. Verify an expired session restarts from the original payload and that a committed file gets verified by its revision without another upload. Change the source revision and account in separate trials and verify the old session is not resumed.
4. Use two devices in the test folder. Exercise competing backups, restore and merge conflict resolution, single-backup mode, rotation, and retention cleanup after a new verified recovery point. Include a protection mismatch and an unrelated file.
5. Install a previous, same-signature LocalTell build on the test device. Seed custom names, saved places, backup settings, an account and schedules using test data. Install the candidate over it with `adb install -r` and preserve its data. Check all settings and restore an old `.bklt`, then make and restore a new one. In the isolated debug build, open the size and retention dialogs and confirm the changed settings without using any production folder.

### API compatibility and change inventory

The completion changes add optional interfaces and types. Existing `BackupDataAdapter`, `FileBackupDataAdapter`, `BackupProtection`, `FileBackupRemote` and `PreparedSnapshotStatus` signatures remain available. The prepared store adds a separate upload status type. The coordinates and version stay at 1.1.0 for the candidate. Large ARDS v2 archives require a version 2 reader. A targeted `javap -public -s` comparison against the baseline Maven artifacts found all prior public JVM member signatures across 19 checked classes, excluding compiler-generated accessors for private implementation. This was a targeted check alongside consumer compilation.

Library files changed since `82022c6`. Kotlin names below appear under their module's existing package.

| Area | Files |
| --- | --- |
| Android production | `AndroidProtection.kt`, `DeviceStore.kt`, `DropboxRemote.kt`, `DropboxSync.kt`, `PreparedSnapshotStore.kt`, `UploadSessionTransfer.kt` |
| Android tests | `PreparedSnapshotTest.kt`, `UploadSessionTransferTest.kt` |
| Core | `sync-core/build.gradle.kts`, `BackupEngine.kt`, `BackupListing.kt`, `FileBackup.kt`, `LargeBackupTest.kt` |
| Crypto | `StreamingEnvelope.kt`, `StreamingEnvelopeTest.kt`, `scripts/ards-v2-vector.mjs` |
| Sample | `sample-app/build.gradle.kts`, `DemoSyncTest.kt` |
| Documentation | `CHANGELOG.md`, `API.md`, `BACKUP-PROTOCOL.md`, `CONFIGURATION.md`, `ENCRYPTION.md`, `FILE-BACKUPS.md`, `INSTALLATION.md`, `INTEGRATION-GUIDE.md`, `MIGRATION.md`, `TEST-REPORT.md` |

LocalTell candidate files are `app/build.gradle.kts`, `settings.gradle.kts`, `app/src/main/.../LibraryDropboxIntegration.kt`, `app/src/dropboxStable/.../LocalTellDropboxInitializer.kt`, `app/src/dropboxCandidate/.../LocalTellDropboxInitializer.kt`, and `app/src/dropboxCandidateAndroidTest/.../DropboxCandidatePreferencesTest.kt`.

Suggested library commit message is `Complete streamed backups and durable upload recovery`. Suggested LocalTell commit message is `Validate optional Dropbox Sync 1.1.0 integration`.

## 1.1.0 baseline at 82022c6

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

