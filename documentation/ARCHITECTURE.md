# Architecture

| Module | Responsibility |
| --- | --- |
| `sync-core` | Kotlin/JVM contracts, remote identity, change policy, restore orchestration, upload journal and ownership proofs |
| `sync-crypto` | Kotlin/JVM versioned password envelope |
| `dropbox-sync` | Android facade, Dropbox SDK transport, Keystore, device state, WorkManager and migration |
| `dropbox-sync-compose` | Optional reusable Material 3 settings and dialogs |
| `sample-app` | Synthetic notes adapter, demonstration provider and reusable/custom Compose screens |

The application registers a process-scoped facade and supplies a consistent snapshot, deterministic logical fingerprint, validation, and transactional restore. The facade serializes operations per instance and binds workers to an account generation. Separate accounts use separate ownership and baseline records. Manual and background calls use the same engine.

A sync compares local data with the newest validated remote backup. Changes on the same reviewed remote state can be uploaded. An empty device is offered a restore. Conflicting changes require confirmation. The conflict ticket binds the decision to the local fingerprint and full managed listing. Invalid or inaccessible backups block writes when verification of the current backup fails. Sync never automatically applies remote data.

When an append races with another remote change, the journal records the attempted snapshot as contested. Review targets the competing state regardless of which file sorts first. Repeated sync and process restart preserve the conflict. Explicit keep-local writes a fresh snapshot. A confirmed restore or merge commits locally first. If the contested snapshot still sorts first, the next safe sync appends the resolved state even when its data matches the competing snapshot. Other devices can then discover the resolution. A changed remote listing requires review again. Reconciliation leaves the existing backups in place.

Uploads use unique paths and Dropbox add mode unless count one enables a stable filename and revision-conditional replacement. The SDK transport verifies the revision and content hash before the engine decodes a file. A durable write intent precedes upload. A verified receipt establishes ownership. If the upload response is lost, a matching file can be verified and reconciled without taking ownership. If the file cannot be confirmed, review Dropbox and explicitly abandon the receipt to allow a new comparison. The library retains orphan files.

Cleanup requires a fresh verified upload, protects all files tied at the retention cutoff, and uses the verified ownership ledger by default, or a dedicated managed-directory policy when explicitly configured. It uses fresh listings, verifies retained recovery points and candidate payloads, and conditionally deletes exact revisions. A retention warning does not reverse an already verified upload. Dropbox has no single atomic compare-and-append across the folder. If a concurrent upload occurs in that window, both immutable files can survive and the library reports a changed remote state. The adapter's local transaction guard protects the local side of restore. Dropbox can still change after the last remote check.

Existing suspend facade calls use the caller's coroutine. The additive start methods reserve the same transfer admission and engine, then use an Android foreground service when started by an eligible user gesture. Existing scheduled work enters through WorkManager. Both paths publish the same operation state used by custom UIs and Compose. The state and any typed result belong to one operation ID and verified account generation. [Background operation lifecycle](BACKGROUND-OPERATIONS.md)

The facade performs disk and network I/O off the caller thread. A provider may commit an SDK call already in flight when cancellation arrives. Session and coroutine checks constrain subsequent metadata writes and remote actions. Recovery follows the durable upload journal and receipt verification. The foreground service and UI never own another copy of the engine. Navigation and dialog minimization affect presentation. A process restart leaves durable recovery data and discards the in-process operation state and temporary passwords.
