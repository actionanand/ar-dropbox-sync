# Password protection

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

Explicit restore always requires a password for an encrypted file. A device can adopt another device's password after verifying the latest encrypted backup. Failure to decrypt the current backup pauses writes. Turning off password management hides setup controls while continuing to use a previously saved password for new writes.

Rotation saves the proposed password in a separate encrypted vault record. A durable verified receipt precedes password promotion. A later sync can recover an interruption or retry the vault write without another upload. Concurrent changes require explicit review. Rotation leaves earlier files in place, where they can still require their original passwords.

Setup and rotation can save pending local state with the schedule OFF. Enable manual or scheduled sync and run sync to complete the upload. A deferred rotation returns `PENDING_UPLOAD`. Setting a password also queues an encryption upgrade when the current plaintext snapshot contains identical data.

Review the managed folder when a receipt cannot be verified. Abandoning a pending upload keeps remote files and discards the proposed password. A verified rotation must be reconciled through sync. Encrypted retention requires candidate eligibility under the configured retention scope and the ability to verify the retained and candidate backups with the active password. Older backups encrypted with different passwords remain protected.
