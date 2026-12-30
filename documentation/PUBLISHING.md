# Publishing

For the step-by-step maintainer workflow, exact secret value formats, new-version commands and JitPack troubleshooting, see the [release runbook](RELEASE-RUNBOOK.md).

The release version is centralized as `arVersion` in `gradle.properties`. These are the 1.6.2 release coordinates. Anonymous availability depends on a successful public release.

| Artifact | Maven Central | JitPack |
| --- | --- | --- |
| Android | `io.github.actionanand.ar:dropbox-sync:1.6.2` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync:1.6.2` |
| Compose | `io.github.actionanand.ar:dropbox-sync-compose:1.6.2` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.6.2` |
| Kotlin core | `io.github.actionanand.ar:sync-core:1.6.2` | `com.github.actionanand.ar-dropbox-sync:sync-core:1.6.2` |
| Encryption | `io.github.actionanand.ar:sync-crypto:1.6.2` | `com.github.actionanand.ar-dropbox-sync:sync-crypto:1.6.2` |

Declare `google()` and `mavenCentral()`. For JitPack, also declare `maven("https://jitpack.io")`, preferably with a content filter on the JitPack group. Depend on the Android or Compose module. Compose includes the Android artifact transitively. Choose one distribution source. The JitPack multi-module group includes the repository name. See [Installation and compatibility](INSTALLATION.md) for complete consumer setup; consumers do not need signing or publishing plugins.

## Maven Central

Verify namespace ownership in Central Portal for io.github.actionanand and permission for the .ar subgroup. Confirm current Portal terms and requirements. Create a Publisher Portal token. Create an OpenPGP signing key and distribute its public key. Protect the GitHub environment `maven-central` with release reviewers where available. See [Signing key management](SIGNING-KEYS.md) for key generation, backups, recovery and CI secrets.

| GitHub secret | Purpose |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME` | Portal token username |
| `MAVEN_CENTRAL_PASSWORD` | Portal token password |
| `MAVEN_CENTRAL_SIGNING_KEY` | ASCII-armored private signing key |
| `MAVEN_CENTRAL_SIGNING_PASSWORD` | Signing key password |
| `DROPBOX_APP_KEY` | Optional only for a live sample build |

The release workflow verifies that the selected tag equals the centralized version. It stages signed artifacts via the Central Portal for validation. After approval, inspect the deployment in the Portal and release it manually. Normal CI and JitPack use unsigned Maven-local staging. Patch, minor and major releases use the same version and tag convention.

## Local validation

```powershell
$repo = Join-Path (Get-Location) ".gradle/smoke-m2"
.\gradlew.bat publishToMavenLocal "-Dmaven.repo.local=$repo"
.\gradlew.bat :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal "-Dmaven.repo.local=$repo"
```

```sh
bash gradlew publishToMavenLocal -Dmaven.repo.local="$PWD/.gradle/smoke-m2"
bash scripts/validate-artifacts.sh "$PWD/.gradle/smoke-m2"
bash gradlew :sample-app:assembleDebug :sample-app:assembleRelease -PconsumeLocal -Dmaven.repo.local="$PWD/.gradle/smoke-m2"
```

JitPack runs a Maven-local install with its multi-module group. After an approved public tag exists, dispatch the JitPack verification workflow to build the sample with anonymous dependencies. Verify real Central Portal and JitPack availability at release time.

For 1.6.2, stage all four modules locally under both groups. Resolve the Central-coordinate artifacts in a detached LocalTell checkout using an external Gradle init script, and verify the resolved versions and SHA-256 hashes against the staging repository. Repeat the affected builds, tests and artifact checks after source changes. Complete authorized live Dropbox and physical-device notification checks before release approval; validate signed application upgrades as required by the consuming app. [Validation report](TEST-REPORT.md)

[Central Portal setup](https://central.sonatype.org/register/central-portal/) · [Namespace registration](https://central.sonatype.org/register/namespace/) · [JitPack multi-module builds](https://docs.jitpack.io/building/) · [Portal Gradle plugin](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)


## Release checklist (maintainer)

Preferred: use the [single release workflow](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/release.yml). It validates the prepared version, creates the tag/release and dispatches both registries by default. The commands below are the manual fallback. Never use both paths for the same tag.

1. Ensure the exact candidate commit passes all CI jobs, including emulator, lint, translations, publication smoke tests and minified consumer builds.
2. Review API defaults, docs, license, changelog and release version. Complete live Dropbox tests for OAuth, restore, retention and account changes using test data. Do not claim registry availability from Maven-local smoke tests.
3. Merge the reviewed commit into the default branch. Verify its commit and clean CI before creating the immutable version tag. The version/tag must match `arVersion` exactly (1.6.2 for this release, no v prefix).
4. On a trusted machine with Git and authenticated GitHub CLI:

```sh
git switch master
git pull --ff-only origin master
git status --short
git tag -a 1.6.2 -m "AR Dropbox Sync 1.6.2"
git push origin refs/tags/1.6.2
gh release create 1.6.2 --verify-tag --title "AR Dropbox Sync 1.6.2" --notes-file CHANGELOG.md
gh workflow run jitpack.yml --ref master -f version=1.6.2
gh workflow run maven-central.yml --ref 1.6.2
```

Only dispatch Central after the environment and signing secrets are configured. Inspect staging and validation; approve publication manually in Central Portal. Verify JitPack from a clean anonymous consumer; first resolution may trigger its build. Verify Central from a clean consumer after publication/indexing. Confirm all four modules resolve transitively. Never rewrite a published version; use a new patch version for fixes.

5. Update README release status only after verifying actual availability. Consumers select one registry and do not need Portal or GitHub credentials.

## Source checkout consumption

For local development before publication, use an explicit composite build in your host settings or publish to an isolated Maven-local directory, as above. The group is io.github.actionanand.ar and version is arVersion. For a composite build use dependency substitution for all four modules (dropbox-sync, dropbox-sync-compose, sync-core, sync-crypto). Do not require a sibling checkout in ordinary published-dependency builds.
