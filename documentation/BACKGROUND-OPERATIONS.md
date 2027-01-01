# Android backup and restore operations

Use `DropboxSyncPanel` to show a transfer's current stage and recorded byte count. A user can minimize the progress dialog immediately and reopen it from the backup screen. The default 60-second timer minimizes the dialog on a slow transfer. Fast transfers complete as soon as verification finishes.

Native consumers can start and observe the same engine without Compose. Initialize once in `Application.onCreate`, then call a start method from an authorized, visible user gesture.

```kotlin
sync.configureOperations(BackupOperationOptions(foregroundWaitMillis = 30_000))

when (val request = sync.startSync()) {
    is SyncResult.Success -> {
        val id = request.value.id
        // Collect sync.operationState from any subsequent Activity or bridge instance.
        // sync.cancelOperation(id) cancels this exact operation if still safe.
    }
    is SyncResult.Failure -> showError(request.error)
}
```

The typed handle exposes `await()`. Cancelling a waiter leaves detached work running. Existing suspend functions continue to run in the caller's coroutine and propagate its cancellation. Operations reject conflicting starts with `SyncError.BUSY`; a WorkManager collision uses its existing backoff. The state includes an opaque ID, operation kind, lifecycle, stage, transferred bytes, and a typed failure where available. It contains no account identifier, credentials, backup filename, or data records. Capture the typed result from the handle when your UI needs it.

| API | Use |
| --- | --- |
| `startSync(force = false)` | Compare and synchronize, or explicitly force a backup. Both paths reconcile an existing prepared upload through the same engine. |
| `startDiscovery()` | Run a read-only cloud comparison from an eligible visible action. |
| `startKeepLocal(conflict)` | Execute a confirmed Keep Local choice using its existing conflict ticket. |
| `startRestorePreview(file, requireCurrent)` | Prepare a review. Set `requireCurrent` for a comparison review. The overload with a password makes a temporary copy for this operation. |
| `startRestore(ticket, mode)` | Apply the explicitly confirmed review. Requires background restore permission from the host and a transaction-capable adapter. |
| `startPasswordRotation(old, next, confirmation)` | Start a verified credential rotation using temporary copies of the submitted arrays. |
| `startPasswordSetup(password, confirmation)` and `startPasswordUnlock(password, expected)` | Prepare the first encrypted backup or authenticate the selected current backup. Restore still requires confirmation. |
| `startPasswordReset(review, value, confirmation)` and `startResumePasswordReset()` | Confirm a reviewed reset or resume its durable recovery state. |
| `operationState` and `BackupOperationHandle.await()` | Observe progress independently of a screen and collect the typed result from the original request. |
| `cancelOperation(id)` and `interruptBackgroundOperation()` | Cancel a specific operation or invalidate background access when the host's authorization changes. |
| `setOperationMinimized(id, minimized)` and `remainingForegroundWaitMillis(id)` | Coordinate the optional progress popup across screen instances. |
| `unconsumedRestoreOperationIds` and `consumeOperationRestoreReport(id)` | Observe pending completion IDs and consume each verified report once for the current connection. Subsequent operations leave unconsumed reports available. |

| Option | Default | Behavior |
| --- | --- | --- |
| `foregroundWaitMillis` | `60_000L` | Dialog-only delay. `null` disables automatic minimization. Zero minimizes immediately. Negative values are rejected. |
| `notifyOnCompletion` | `true` | Show a terminal completion notification when Android allows it. Restore previews requiring review have their own notification. |
| `notifyOnFailure` | `true` | Show a terminal waiting, recovery, or failure notification when possible. |
| `notificationIcon` | `0` | Supply a monochrome vector or bitmap drawable. A suitable vector app icon is used next, followed by the bundled fallback. |
| `manageNotificationPermission` | `false` | With `true`, the Compose panel offers a user-initiated notification permission action. Headless hosts request their own permission. |
| `notificationPermissionTitle` | `null` | Localized explanation title using the Android application label. A host may supply an alternative string. |
| `notificationPermissionDescription` | `null` | Localized explanation of progress and cancellation. A host may supply an alternative string. |
| `allowBackgroundRestore` | `false` | Enable confirmed background writes only after the host has verified the adapter and its authorization boundary. |
| `isAuthorized` | `{ true }` | Nonblocking, thread-safe check used when configuring operations and during detached work. Provide a current host session check for PIN- or login-protected data. |

## Android execution

The native AAR contributes its data-sync foreground service and manifest permissions. Start user-initiated work from a visible authorized screen. The engine waits until Android promotes the service. The notification opens the normal app launcher, where the host decides what the current session may see. The foreground service still provides the required notification to Android when drawer visibility is denied. If Android denies the start or times out the service, use the displayed recovery state and the existing safe retry flow.

### Notification permission

Android 13 and later use the app-wide `POST_NOTIFICATIONS` permission. On older Android versions, app and channel notification settings determine visibility. Use one permission owner. Keep `manageNotificationPermission = false` if another feature requests permission. When opted in from a Compose host with an Android Activity Result registry, the panel checks the real permission before both the explanation and the system request. Denial leaves cloud operations and local files available. When the system stops offering the prompt or the channel is disabled, the panel offers settings. Overrides apply only to the library explanation. Android owns the system dialog. The library serializes its own requests and keeps preferences for `BackupOperationOptions.NOTIFICATION_CHANNEL_ID`.

```kotlin
sync.configureOperations(BackupOperationOptions(
    manageNotificationPermission = true,
    notificationPermissionTitle = context.getString(R.string.backup_notifications_title),
    notificationPermissionDescription = context.getString(R.string.backup_notifications_description),
    notificationIcon = R.drawable.ic_backup_notification,
))
```

| Android | Behavior |
| --- | --- |
| API 26–30 | Notification channel and ongoing foreground execution for eligible detached operations. |
| API 31–32 | Foreground-service restrictions apply. Start from a visible user action. |
| API 33 | The host may ask for notification permission. Android controls notification visibility and dismissal. |
| API 34 | The merged manifest declares the foreground service's `dataSync` type and permission. |
| API 35 | Android can time out data-sync services. The service stops and leaves recovery to the existing journal. |
| API 36 | Existing scheduled WorkManager jobs remain subject to scheduling quotas. The direct user-initiated foreground service does not require a new scheduled job. |

Daily, weekly, and queued work use WorkManager, with network constraints and bounded backoff. A retry keeps the operation ID of its WorkRequest UUID and schedule window, and releases the worker while it waits. A different WorkRequest or a later window gets its own operation ID. The waiting status and its notification end when WorkManager stops or removes the request, the window expires, the retry budget runs out, or eligible work supersedes the wait.

The library reserves the transfer notification channel for its own notices. Active notices show progress and a Cancel action when the transfer can be safely cancelled. Terminal notices are dismissible and follow the completion and failure options. A verified upload shows **Backup completed successfully**. An unchanged comparison shows **Up to date**.

On process restart the library removes orphaned progress and makes a recovered waiting message dismissible without its expired Cancel action. Within the owning namespace, it matches the original WorkManager request and attempt to the saved account generation and schedule. Work cancellation or removal, retry exhaustion, a later attempt, window expiry, schedule changes, and account or host authorization invalidation retire the original notice. Periodic waiting notices also carry an Android expiry for their window. Older notices without retry metadata remain dismissible. The library can retire an older notice with a known namespace when that namespace changes settings or starts fresh work.

If local storage or WorkManager is temporarily unavailable, live and recovered waits retry observation after 1 second, doubling the delay up to 60 seconds. A confirmed end or window expiry removes the notice. Explicit retirement cancels observation, including pending backoff. A recovered notice's Android dismissal callback also cancels its observer. A notice from an older build can lack this callback, and its observer stops when the work ends, the wait is retired, or a retry sees that the notice has disappeared. An unexpected observer failure clears the waiting presentation and leaves the request under WorkManager's existing backup policy.

When Android interrupts startup cleanup, the library retries the scan and restores each affected wait using a stable notification key. It tracks waits from successful parts of the scan while cleanup continues. If an eligible operation supersedes a wait or the host denies authorization during startup, the old notices in that namespace are retired, including legacy notices the scan has yet to discover. Pending replacements for that namespace are discarded. Once authorization returns, a new eligible backup can publish its own notifications. Other namespaces and notifications outside the transfer channel retain their own lifecycle.

Cancelling a waiting notification stops that exact retry. A possible remote commit remains eligible for verification. Any retransmission of a deliberately cancelled prepared upload requires an explicit user decision. Later schedule windows remain active. User-initiated foreground transfers stop on interruption and use explicit safe retry through the existing journal when automatic recovery is unavailable. The production Dropbox transport retains the exact stored payload for both byte-array and file-backed adapters before recording the upload receipt. Protected backups retain the prepared encrypted payload. Verified completion or explicit abandonment removes the retained source. A process restart discards in-memory handles and temporary passwords. Restore previews and confirmations must be rebuilt after a process restart.

| Network policy | Behavior |
| --- | --- |
| `CONNECTED` | Any default network with Android-validated internet. |
| `METERED` | Validated internet on a metered default network. |
| `UNMETERED` | Validated internet on an unmetered default network. |
| `WIFI` | Validated internet on a default Wi-Fi network, regardless of its metering status. |

`connectivity` exposes the current capabilities. `networkEligible` applies the saved schedule policy. The engine rechecks the policy at provider checkpoints, so a validated network can still surface a Dropbox connection failure or rate limit. The offline document flow does not depend on either state.

### Network changes, idle devices, and progress

The reported LocalTell symptoms have two corresponding failure paths. Transfer
progress could retain the final download byte count while the engine awaited the
response or verified its contents. Scheduled notices could then remain visible
while Android suspended the host process. The settings panel could show the
last successful comparison while its controls still depended on stale network
eligibility or a cancellable wait for a periodic attempt that had already ended.
The screen status and the control gates are derived from different state.

Default-network changes use Android's ordered capability and blocked-status callbacks.
The UI and provider checkpoints consume the same state. A delayed capability,
blocked-status, or loss event for an obsolete network leaves the new default's
eligibility intact. A blocked default is ineligible until Android unblocks it,
even if it advertises validated internet. When an eligible transfer finishes,
the engine clears busy state and the scheduled attempt releases its controls.
An existing panel observes those changes while visible or on resume. A resumed
panel may start a fresh read-only comparison and keep the controls disabled until
it completes. Sync now, List backups and Change backup password each still
require the applicable backup, password, authorization, and network prerequisites.

A received byte count equal to the expected file size does not establish
success. While the response finishes, show indeterminate **Finishing download**;
then show verification before comparing the hash. Terminal success requires the
existing verified engine result. A scheduled progress notice expires after two
minutes without renewal from its live observer; it does not cancel or mark the
underlying worker successful. A running observer renews the notice every 40 seconds.
Live periodic retry observation also retires a wait when its observed attempt
ends or resets, without waiting for the periodic request itself to finish.

The native regression suite drives the actual `DropboxSyncPanel`, a periodic
WorkManager request, and the Dropbox SDK with synthetic responses. It covers
primary and obsolete network callbacks, Wi-Fi and metering rules, a restricted
attempt followed by a retry, a paused response after the last byte, verification,
and control recovery in the same Activity after foreground completion or resume.
The resume check accounts for any read-only comparison the panel starts on
entry. It also covers timeout after remote commitment, upload deduplication, and
renewal and retirement of scheduled progress notifications.

Android can defer execution and network access in Doze or App Standby. WorkManager
scheduling is best effort. OEM power management, force-stop, and a genuine
network restriction can delay work independently of the library. The library
does not request battery-optimization exemptions.

#### Physical-device verification

1. Install an authorized host test build. Use synthetic data and an isolated Dropbox folder. Enable notifications and select an automatic backup schedule and Wi-Fi-only policy.
2. Change local data and leave the settings screen visible for one run. During a backup, confirm the panel disables the cloud controls and distinguishes finishing a download from success. After verification, confirm the progress notice is gone and another Sync now can start.
3. For a second run, leave the Activity in the background and turn off the screen. Disable Wi-Fi through a scheduled attempt, leave mobile data enabled, then restore Wi-Fi. Check that a policy-ineligible network never causes an upload. Observe completion and the terminal notice before reopening the app.
4. Resume the same settings screen. Confirm that Sync now, List backups and Change backup password are enabled when their prerequisites are met. Repeat with metered and unmetered policies, and compare the cases with screen-off and simulated Doze. Record Android version, OEM, policy, timestamps, and outcome. Confirm that the managed folder contains exactly the expected backups and that local data was never restored without confirmation.

## Restore and cancellation

Preview checks the selected revision and tries the current account's saved password. The temporary-password preview method keeps historical selection and current-head review distinct. It copies the caller's password for the in-process operation, clears its copy at termination, and never persists it. The caller should clear its own array. A preview becoming ready does not apply the restore. Confirm the exact ticket, then call the foreground suspend restore or opt into `startRestore`. The engine rechecks the Dropbox list and asks the adapter to enforce the local fingerprint and active session inside its transaction.

Call `interruptBackgroundOperation()` when authorization is revoked or the host replaces its session or dataset, even while the engine is idle. That call invalidates outstanding restore and reset reviews. Use `isAuthorized` to read current authorization at guarded checkpoints, and enforce it again in the adapter's transaction.

Cancellation is scoped to the operation ID and current verified connection. A transfer that may have committed remains recoverable. Once a guarded local commit or remote verification has started, the UI disables ordinary cancellation. The saved schedule is preserved. Legacy file-picker and manual-backup callbacks retain their caller lifetime and permission grants.

## Capacity and progress

Dropbox uses a single upload for stored files up to 128 MiB and session uploads above that threshold. Recovery checks for an existing remote commit before retransmission. Single uploads that need retransmission restart at byte zero using the retained payload. Session uploads use 8 MiB chunks and resume at the confirmed offset while the session remains valid. Session progress reflects that cumulative offset, while download reports bytes written. Preparation, compression, encryption, validation and verification use indeterminate indicators when work units are unknown. Compression can move a large logical payload below the session threshold.

| Limit | Applies to |
| --- | --- |
| Byte-array adapter limit | In-memory application payloads and supported envelopes. Use a file adapter to avoid holding the whole backup in a single array. |
| Stored and decoded limits | The host's configured `maxBackupBytes` and `maxDecodedBackupBytes`, plus existing provider and protocol limits. |
| Staging space | Local payload, intermediate compression or encryption, and prepared upload files as applicable. The engine maps staging I/O failures to the existing storage error. |

See [file backups](FILE-BACKUPS.md), [configuration](CONFIGURATION.md), [Android foreground service restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start), [service timeouts](https://developer.android.com/develop/background-work/services/fgs/timeout), and [Android background work changes](https://developer.android.com/develop/background-work/services/fgs/changes).
