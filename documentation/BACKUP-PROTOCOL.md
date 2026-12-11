# Shared backup protocol

Paths are relative to the authorized Dropbox App Folder. A managed subdirectory restricts discovery and optional directory-scoped cleanup. The configured filename prefix and extension determine membership. Fixed-name single mode uses `Prefix.extension`. History mode uses `Prefix-epochMillis-UUID.extension`. App identity, Dropbox account identity and the managed directory scope credential and journal state. Reuse the prior filename mapping if renaming an existing dataset.

Each remote file has a Dropbox ID, revision, byte count and Dropbox content hash. For the Dropbox hash, SHA-256 each consecutive 4 MiB block, concatenate the raw digests and SHA-256 that concatenation. The logical fingerprint is separate and hashes or identifies host data independent of encryption and serialization details. Different hosts must agree on their payload schema and fingerprint semantics before sharing an archive.

The library journal records the compared listing, pending path and expected content hash before sending an upload. A commit receipt is checked against a revision-pinned download, exact length and hash before accepting a new recovery point. Fixed-name commits are revision conditional. Ownership is local to the dataset journal unless the host explicitly opts into managed-directory scope. Retention operates after a verified new upload. Conflicts use explicit tickets and restore uses a fresh comparison plus the host transaction guard. There is no required sidecar manifest on Dropbox. Local prepared snapshots have their own private manifest and are separate from the Dropbox payload.

## ARDS version 1 binary layout

| Offset | Length | Meaning |
| ---: | ---: | --- |
| 0 | 8 | Magic `41 52 44 53 0d 0a 1a 0a` |
| 8 | 1 | Version `01` |
| 9 | 4 | Unsigned big-endian PBKDF2 cost `00 09 27 c0` (600000) |
| 13 | 16 | Random salt |
| 29 | 12 | Random GCM nonce |
| 41 | Variable | AES-256-GCM ciphertext |
| End − 16 | 16 | GCM authentication tag |

Encode the password as UTF-8 without Unicode normalization and derive exactly 32 bytes with PBKDF2-HMAC-SHA256. Reject invalid Unicode rather than substituting characters. All 41 header bytes are GCM additional authenticated data. The tag is appended to the ciphertext. Require the exact version and cost before derivation. A wrong password or tampered authentication tag produces `INCORRECT_PASSWORD_OR_TAMPERED`; unsupported versions produce `UNSUPPORTED_ENCRYPTION`; malformed payloads, configured size limits and adapter capacity have separate typed failures. Authenticate the entire payload before applying data. An independent Unicode vector is in `sync-crypto/src/test/resources/ards-v1-unicode.properties`.

Password rotation keeps the old password active until a new encrypted snapshot is verified. Use `SyncError` enum names and optional retry timing at the bridge boundary. Recover a lost final response by comparing the pending receipt against Dropbox. Never infer success from transfer progress alone.
