# Changelog

## Unreleased

- Independent Kotlin Android API for Dropbox account connections, sync, and confirmed restore.
- Optional portable password-encrypted backup envelope and Keystore-backed device storage.
- WorkManager scheduling, optional Material 3 components, and a synthetic notes sample.
- Maven Central and JitPack build and validation configuration.
- After a confirmed conflict restore or merge, the next safe sync appends a resolved snapshot so other devices can see it. Reconciliation preserves the existing backups.
- GitHub Actions installs the Android SDK explicitly, and the standalone JitPack build bootstraps Google command-line tools and handles SDK licenses non-interactively.
- Repository attributes enforce LF for source and build files and CRLF checkout for Windows batch files.
- Local validation passed 42 unit tests, four Android API 26 instrumentation tests, lint, release assembly, and Maven-local sample consumption.
