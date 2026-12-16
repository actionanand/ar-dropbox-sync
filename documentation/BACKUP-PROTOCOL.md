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

## ARGZ version 1

An unencrypted compressed backup is one ARGZ frame. The frame also serves as the entire ARDS v3 plaintext.

| Offset | Length | Meaning |
| ---: | ---: | --- |
| 0 | 8 | Magic `41 52 47 5a 0d 0a 1a 0a` |
| 8 | 1 | Frame version `01` |
| 9 | 1 | Codec `01` (GZIP) |
| 10 | 8 | Original application byte length, big-endian signed 64-bit, nonnegative |
| 18 | Variable | Exactly one RFC 1952 GZIP member |

Require GZIP header bytes `1f 8b 08 00` for magic, method and flags. MTIME, XFL and OS are accepted as provided. Reject optional fields and reserved flags. Inflate the raw RFC 1951 DEFLATE stream. Verify CRC32 over the original bytes and ISIZE modulo 2³² using the little-endian footer. Require the full decoded length to equal the declared length, even when ISIZE wraps. Reject concatenated members, extra bytes of any value, incomplete streams, and unknown frame versions or codecs. Empty application bytes still have a complete GZIP member. DEFLATE representations may differ by writer.

Check the stored and declared decoded limits first. Bound output while inflating and verify the footer and EOF before using the output. Reserve the full eight-byte ARGZ and ARDS prefixes in raw managed payloads. Other prefixes, including ordinary GZIP and ZIP, remain opaque host bytes. Interpret one library frame with no recursive format detection.

## ARDS version 3

The 45-byte header and records follow ARDS v2, with version byte `03`. The length at offset 37 counts the entire ARGZ frame, including its 18-byte header. Derive the key with `ASCII("ARDS-v3") || salt` as the PBKDF2 salt input. The KDF algorithm, cost, key length, fresh random salt, nonce construction, record size, AAD, tags, terminal record and exact size formula follow v2. The compression version, codec and original byte length are inside the authenticated records.

Check the stored limit and record count before processing. Authenticate every record, require the empty terminal record and check EOF into private scratch before inflating the frame. Pass the original bytes to the application only after validating the complete envelope and frame. In JavaScript use `BigInt` for both length fields and validate the platform's safe integer limit before converting to `Number`.

Native reads recognize raw, ARGZ and ARDS formats independently of the write flag. Unknown versions or codecs fail without a plaintext fallback. Filename extensions and Dropbox path identity are unchanged. Provider sizes and hashes describe stored bytes. Adapter fingerprints describe original application data.

Run `node scripts/backup-compression-vector.mjs` to regenerate `sync-crypto/src/test/resources/backup-compression.properties`. Node zlib produces the GZIP member and Web Crypto derives and seals the v3 fixture. The generator normalizes the GZIP OS byte to 255 for cross-platform reproducibility. Different zlib versions may still emit alternative valid DEFLATE bytes; verify decoded content and authentication rather than requiring identical compressed representations across versions. With a native fixture file as an argument, the script independently opens the JVM writer's result. The later Angular implementation still needs strict framing, bounds and bidirectional production tests.
