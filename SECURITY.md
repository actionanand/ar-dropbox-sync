# Security

Report suspected security issues privately through the repository's GitHub private vulnerability reporting when enabled, or request a private contact from the maintainer. Include the affected version, reproduction steps using synthetic data, and impact. Redact tokens, authorization URLs, passwords, backup contents, and account identifiers.

The library uses Dropbox OAuth PKCE with App Folder permissions recommended, revision-pinned downloads, Dropbox content hashes, and adapter validation. Account credentials and device passwords are encrypted with Android Keystore-backed AES-GCM and kept in Android's no-backup directory. Host adapters are responsible for keeping sensitive configuration out of portable data.

See [encryption](documentation/ENCRYPTION.md), [architecture](documentation/ARCHITECTURE.md), and [validation](documentation/TEST-REPORT.md) for behavioral limits.

Maintainers: see [signing key management](documentation/SIGNING-KEYS.md) for publishing credentials, backup and recovery. Never commit secret keys, revocation certificates, tokens or passphrases to the public source repository.
