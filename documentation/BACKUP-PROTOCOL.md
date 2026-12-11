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

## ARDS version 2 binary layout

All integers use big-endian encoding. Writers use version 2 for encrypted file-adapter payloads whose version 1 envelope would exceed 64 MiB. Readers with file support accept both versions.

| Offset | Length | Meaning |
| ---: | ---: | --- |
| 0 | 8 | Magic `41 52 44 53 0d 0a 1a 0a` |
| 8 | 1 | Version `02` |
| 9 | 4 | PBKDF2 cost `00 09 27 c0` (600000) |
| 13 | 16 | Fresh random salt |
| 29 | 8 | Fresh random nonce prefix |
| 37 | 8 | Plaintext byte length |
| 45 | Variable | Authenticated records followed by an authenticated empty terminal record |

Encode the validated password as UTF-8 without normalization. Run PBKDF2-HMAC-SHA256 with `ASCII("ARDS-v2") || salt` and derive a 32-byte key. For each consecutive 1,048,576-byte plaintext segment, using a shorter final segment when needed, append AES-256-GCM ciphertext and its 16-byte tag. Each record uses the complete 45-byte header as additional authenticated data, and the nonce is the 8-byte prefix followed by the zero-based 32-bit record index. Seal the zero-length terminal segment at the next index, including for empty plaintext. Its record contains exactly the tag.

The declared size must fit a nonnegative signed 64-bit value and at most `2^32 − 1` data records. The exact stored length is `45 + plaintextLength + 16 × (ceil(plaintextLength / 1048576) + 1)`. Reject invalid length, unsupported version or cost, absent or extra bytes, and any record that fails authentication. Keep decoded output in private scratch space and deliver it to the host only after terminal and EOF checks. Version 2 uses standard browser Web Crypto primitives. The [Google Tink streaming AEAD overview](https://developers.google.com/tink/streaming-aead) describes segmented authenticated encryption.

Run `node scripts/ards-v2-vector.mjs` to generate and decrypt the Unicode fixture independently with Web Crypto. The JVM reads the same bytes in `StreamingEnvelopeTest`.

```text
Password: Sól-सुरक्षित-🔒-backup
Plaintext: AR Dropbox Sync 🔒 followed by LF
Envelope: 415244530d0a1a0a02000927c0000102030405060708090a0b0c0d0e0f101112131415161700000000000000153cf3d2e117c32330c6d902264b77dfcfd5995e0882bad74b64a7930187144a965d5a0c3d427ecae9c438f8e399f03283ba9352b735
```
