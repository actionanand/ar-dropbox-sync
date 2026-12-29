# Password protection

Since 1.2.0, `PasswordPolicy` optionally checks minimum and maximum length, Unicode character classes, and guessed passwords. These rules govern only newly created passwords. Unlock and restore use the original password, even when it would fail current creation rules. The library uses the exact password without normalization, trimming, or truncation. ARDS v1 and v2 retain their wire formats and password derivation.

Starting in 1.6.1, `requireEncryptedRestore` can independently require authenticated ARDS v1–v3 when restoring Dropbox or manual backups. It defaults to `false` for backward compatibility; enabling write protection alone does not reject existing plaintext backups. Enable both settings for an encrypted-only dataset. Strict mode checks authenticated contents, not the filename, and retains historical-password retries for supported encrypted backups. [Policy combinations](CONFIGURATION.md#encrypted-only-restores)

Weak-password screening also checks complete repeated patterns and weak stems with up to six predictable characters around them. Hosts can pass `weakPasswordTerms = setOf(config.appName)` when initializing `DropboxSync`. Explicit terms participate only when `rejectWeakPasswords` is enabled. A term matches the entire password or its entire stem, so unrelated text containing the term can still pass. Rotations and creation use the same rules in Compose and the native facade.

With `passwordProtectionEnabled`, uploads pause while there is no saved password. The engine stops before opening or resuming an upload. Android returns `SETUP_REQUIRED` before checking the network for a write, and scheduled work keeps its configured schedule without retrying as a network failure. Backup listing, preview and explicit restore remain available. The panel shows **Backup password required** and prompts on the first blocked manual attempt in a screen session. The explicit setup or unlock action remains available after dismissal. A successful unlock can resume the manual request that opened the dialog.

Offline screening compares whole passwords against the Xato top 10,000 password-only list in SecLists, pinned at `2e3e92569043d24297ca6c35070078e5cf41651e` with SHA-256 `c63d5e4ccc31344d662583cc39ca4bd5bd20517ff1d24501f0c4e0c22d9b722a`. It also detects repeated characters, ASCII sequences, keyboard rows, and bounded predictable suffixes and substitutions. Case folding and substitutions apply only to screening. No data derived from an entered password is sent to another service. The list and MIT notice ship in `sync-core`. When refreshing the list, pin the source revision, verify the license and checksum, and run the pattern and false-positive fixtures. The list favors historically common passwords and has limited language and pattern coverage. Passing these rules does not establish password strength. [Pinned list](https://github.com/danielmiessler/SecLists/blob/2e3e92569043d24297ca6c35070078e5cf41651e/Passwords/Common-Credentials/xato-net-10-million-passwords-10000.txt) · [MIT license](https://github.com/danielmiessler/SecLists/blob/2e3e92569043d24297ca6c35070078e5cf41651e/LICENSE)

Password setup and rotation are optional. Supply a matching confirmation. The host may supply `minimumPasswordLength` in `DropboxSyncConfig` (UTF-16 code units). By default any nonempty, valid Unicode password is accepted. No fixed 12/256-character policy is imposed. The encrypted device vault retains a technical 65,507 UTF-8 byte limit; this is not a host minimum. The configured minimum applies to new passwords, not existing encrypted files. Use a strong password; short passwords weaken offline attack resistance. Unicode is used without normalization. Host code owns and clears supplied password arrays.

Portable data uses AES-256-GCM and PBKDF2-HMAC-SHA256 with 600,000 iterations and a fresh random 16-byte salt. PBKDF2 is provided by Android and Java. Version 1 uses a fresh random 12-byte nonce per backup. The complete version 1 header is authenticated as additional data.

| Field | Representation |
| --- | --- |
| Magic | Eight bytes, hex `41 52 44 53 0d 0a 1a 0a` |
| Version | One byte, `01` for this format |
| Work factor | Big-endian 32-bit integer, exactly 600,000 for version 1 |
| Salt | 16 random bytes |
| Nonce | 12 random bytes |
| Body | Ciphertext followed by a 16-byte GCM tag |

The reader checks size, version and work factor before decryption. Large file adapters use ARDS v2 with authenticated 1 MiB records and a terminal tag. The library validates the entire stream and keeps partial plaintext in private scratch storage before calling the adapter. See the [shared binary protocol and Unicode fixture](BACKUP-PROTOCOL.md). The host adapter owns legacy unencrypted formats and logical fingerprints. Dropbox metadata such as size and creation time is outside the envelope.

The device vault uses a Keystore AES-256-GCM key. The record type and namespace are authenticated. Secrets are stored under Android's no-backup directory. They may become inaccessible after a device reset or policy change. Lost portable backup passwords cannot be recovered.

Dropbox history preview tries the verified account and dataset's saved password for an encrypted file. If it is missing or authentication fails, enter the selected file's original password. The restore password is temporary and historical failures leave the current password status and schedule alone. A device can adopt another device's current password only through the explicit unlock flow. A sync failure to decrypt the current backup can pause writes. Turning off Dropbox password management hides setup controls while retaining use of a saved password for writes.

Rotation saves the proposed password in a separate encrypted vault record. A durable verified receipt precedes password promotion. A later sync can recover an interruption or retry the vault write without another upload. Concurrent changes require explicit review. Rotation leaves earlier files in place, where they can still require their original passwords.

Setup and rotation can save pending local state with the schedule OFF. Enable manual or scheduled sync and run sync to complete the upload. A deferred rotation returns `PENDING_UPLOAD`. Setting a password also queues an encryption upgrade when the current plaintext snapshot contains identical data.

Review the managed folder when a receipt cannot be verified. Abandoning a pending upload keeps remote files and discards the proposed password. A verified rotation must be reconciled through sync. Encrypted retention requires candidate eligibility under the configured retention scope and the ability to verify the retained and candidate backups with the active password. Older backups encrypted with different passwords remain protected.

## Manual backups

Use the [offline manual backup password manager](MANUAL-BACKUPS.md) for persistent reuse and reusable Compose controls. These lower-level APIs remain available for one-time passwords and hosts that manage their own flow.

```kotlin
import com.actionanand.ar.dropboxsync.crypto.BackupCompression
import com.actionanand.ar.dropboxsync.crypto.PasswordEnvelope
import com.actionanand.ar.dropboxsync.crypto.StreamingEnvelope

val logicalLimit = 20L * 1024 * 1024
val storedLimit = StreamingEnvelope.storedSize(BackupCompression.maximumStoredSize(logicalLimit))
val encrypted = PasswordEnvelope.encrypt(
    originalPayload, newPassword, storedLimit, compressionEnabled = true, decodedLimit = logicalLimit,
)
val original = when {
    PasswordEnvelope.recognizes(selectedFileBytes) ->
        PasswordEnvelope.decrypt(selectedFileBytes, originalPassword, storedLimit, decodedLimit = logicalLimit)
    BackupCompression.recognizes(selectedFileBytes) ->
        BackupCompression.decompress(selectedFileBytes, logicalLimit)
    else -> selectedFileBytes.also { require(it.size <= logicalLimit) }
}
```

Check the stored limit while reading from the file picker, before allocating the input array. Use `PasswordPolicy` when the user creates a password and use the original password for restore. The three-argument `PasswordEnvelope.encrypt` still writes v1. The optional compression overload writes ARDS v3 when enabled. For unencrypted writes, `BackupCompression.compress(originalPayload, storedLimit)` writes ARGZ. Keep the host extension and validate and transactionally apply the decoded application payload.

The byte-array codecs return new arrays and leave inputs intact. The caller owns and clears its original payload, any returned sensitive plaintext and password arrays. For large inputs, use the stream overloads with private scratch destinations, keep ownership of the streams, and publish only after successful completion. For v3 restore, `StreamingEnvelope.decryptCompressedPayload` authenticates into private ARGZ scratch. Then use `BackupCompression.decompress` with separate stored and decoded limits. Supply a checkpoint to propagate cancellation during streaming. The one-shot v1 encryption retains its original behavior.

Codec failures report `SIZE`, `MALFORMED`, `UNSUPPORTED`, `AUTHENTICATION`, `PASSWORD` or `CRYPTO` through `PasswordEnvelope.Failure`. Stream I/O and cancellation propagate separately. See the [wire format](BACKUP-PROTOCOL.md).
