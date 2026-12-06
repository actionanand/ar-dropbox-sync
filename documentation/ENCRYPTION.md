# Password protection

Password setup and rotation are optional. Supply a matching confirmation. The policy accepts 12 to 256 UTF-16 code units with at least one non-whitespace character. Unicode is used without normalization. Host code owns and clears supplied password arrays.

Portable data uses AES-256-GCM and PBKDF2-HMAC-SHA256 with 600,000 iterations and a fresh random 16-byte salt. PBKDF2 is provided by Android and Java and avoids native dependencies. Each backup uses a fresh random 12-byte nonce. The complete version 1 header is authenticated as additional data.

| Field | Representation |
| --- | --- |
| Magic | Eight bytes, hex `41 52 44 53 0d 0a 1a 0a` |
| Version | One byte, currently 1 |
| Work factor | Big-endian 32-bit integer, exactly 600,000 for version 1 |
| Salt | 16 random bytes |
| Nonce | 12 random bytes |
| Body | Ciphertext followed by a 16-byte GCM tag |

The reader checks size, version and work factor before decryption. Version 1 is the initial supported format. Future readers must preserve version 1 support. The host adapter owns legacy unencrypted formats and logical fingerprints. Dropbox metadata such as size and creation time is outside the envelope.

The device vault uses a Keystore AES-256-GCM key. The record type and namespace are authenticated. Secrets are stored under Android's no-backup directory. They may become inaccessible after a device reset or policy change. Lost portable backup passwords cannot be recovered.

Explicit restore always requires a password for an encrypted file. A device can adopt another device's password after verifying the latest encrypted backup. Failure to decrypt the current backup pauses writes. Turning off password management hides setup controls while continuing to use a previously saved password for new writes.

Rotation verifies the current password and remote data, creates and verifies a new encrypted snapshot, then saves the new password. It does no cleanup. Older backups can require their original passwords. If interrupted after upload, use the new password to verify and adopt the newest encrypted backup. Ordinary encrypted retention only removes eligible owned backups readable with the active password. Retention leaves files encrypted with older passwords and files with unknown provenance.
