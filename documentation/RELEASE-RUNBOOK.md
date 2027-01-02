# Maintainer release runbook

This guide describes the public Android library's release process. It contains secret names and value formats only, never actual credentials.

Each candidate requires maintainer approval of the exact tested source and staged artifacts before tagging or dispatch. For 1.6.3, check isolated consumer validation, authorized live Dropbox checks and physical-device notification and automatic backup recovery checks. Production-signed host upgrades must also be validated by the consuming application. [Validation report](TEST-REPORT.md)

## 1. One-time setup

- Verify the `io.github.actionanand` namespace and the `io.github.actionanand.ar` group in [Central Portal](https://central.sonatype.com/publishing/namespaces).
- Generate a publishing user token in Central Portal. Use its two generated fields, not your website login password or the combined Base64 credential.
- Generate or recover an OpenPGP signing key on a trusted workstation; publish the **public** key and test independent retrieval. See [Signing key management](SIGNING-KEYS.md) for generation, export, encrypted backup, recovery and rotation.
- Set the four repository secrets at Settings > Secrets and variables > Actions. The release job uses the `maven-central` environment; an environment secret of the same name overrides a repository secret.

| Repository secret | Exact value type | Gradle environment variable |
| --- | --- | --- |
| MAVEN_CENTRAL_USERNAME | Generated Central Portal token username | ORG_GRADLE_PROJECT_mavenCentralUsername |
| MAVEN_CENTRAL_PASSWORD | Generated Central Portal token password | ORG_GRADLE_PROJECT_mavenCentralPassword |
| MAVEN_CENTRAL_SIGNING_KEY | Complete ASCII-armored OpenPGP private key export, including BEGIN/END lines | ORG_GRADLE_PROJECT_signingInMemoryKey |
| MAVEN_CENTRAL_SIGNING_PASSWORD | Original private signing-key passphrase, not encrypted backup archive passphrase | ORG_GRADLE_PROJECT_signingInMemoryKeyPassword |

Set or replace values from a trusted terminal; enter token fields and passphrase at the interactive prompts. Never paste credentials into commands, documentation, source or logs.

```bash
gh auth status
REPO=actionanand/ar-dropbox-sync
gh secret set MAVEN_CENTRAL_USERNAME --repo "$REPO"
gh secret set MAVEN_CENTRAL_PASSWORD --repo "$REPO"
GPG_KEY=YOUR_FULL_PRIMARY_FINGERPRINT
set -o pipefail
gpg --armor --export-secret-keys "$GPG_KEY" | gh secret set MAVEN_CENTRAL_SIGNING_KEY --repo "$REPO"
gh secret set MAVEN_CENTRAL_SIGNING_PASSWORD --repo "$REPO"
gh secret list --repo "$REPO"
```

The secret list shows names only. The private key signs release binaries and metadata, and the public key permits verification. The Portal token authorizes the upload. The encrypted backup archive is for recovery, not a CI secret. Keep passphrases separate from the backup and do not commit private material, even to a private source repository.

GitHub Actions receives these values at runtime and installs Java 17, Gradle and Android SDK itself. After setup, any authenticated machine with Git and GitHub CLI can create tags and dispatch workflows. Dispatching by repository and ref does not require a local clone, GPG, JDK, Android SDK, or Central credentials. Local Gradle builds do require a suitable Java and Android environment. Do not run local publishing commands in addition to CI.

## Preferred: single GitHub Actions release

Open [Release AR Dropbox Sync](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/release.yml), select Run workflow, choose master and enter:

| Input | Example / default |
| --- | --- |
| version | 1.6.3 (must match arVersion) |
| release_title | Optional; AR Dropbox Sync + version by default |
| release_notes | Optional; CHANGELOG.md by default |
| publish_maven | true |
| verify_jitpack | true |
| live_checks_confirmed | false; enable only after completing live Dropbox release checks |
| validate_only | false; enable for a dry run with no release or registry dispatch |

Prepare and merge the desired version first. Example for a future, untagged 1.6.3:

```bash
gh workflow run release.yml --ref master \
    --repo actionanand/ar-dropbox-sync \
    -f version=1.6.3 \
    -f release_title="AR Dropbox Sync 1.6.3" \
    -f publish_maven=true \
    -f verify_jitpack=true \
    -f live_checks_confirmed=true
```

The workflow requires master, version agreement, live-check confirmation and tag absence. It invokes full reusable validation against the dispatch commit and checks that master did not advance during validation before creating a tag and GitHub release. It explicitly dispatches both registry workflows by default with the built-in GITHUB_TOKEN: Maven Central from the tag and JitPack verification from master with the release tag as input. Repository policies can restrict tag creation or dispatch. Check the downstream runs independently. Central requires manual Portal approval; JitPack builds on demand. No extra secrets are necessary.

Safe dry run of the existing version (no tags, releases or publishing):

```bash
gh workflow run release.yml --ref master \
    --repo actionanand/ar-dropbox-sync \
    -f version=1.6.3 -f validate_only=true
```

Dry runs test source validation, not actual write permissions or registry publication. Never rerun the full release workflow for an existing tag. Retry only the failed registry workflow, checking the Central Portal before any staging retry. If tag creation succeeded but GitHub Release creation failed, verify the tag and create the missing GitHub Release manually, then dispatch only missing jobs.

## 2. Prepare a new version

### Check the existing and latest released versions

- [GitHub Releases](https://github.com/actionanand/ar-dropbox-sync/releases): release history and latest release.
- [Git tags](https://github.com/actionanand/ar-dropbox-sync/tags): existing version tags.
- [gradle.properties on master](https://github.com/actionanand/ar-dropbox-sync/blob/master/gradle.properties): current source/build version, which may be newer than the latest published release.
- [Maven Central](https://central.sonatype.com/artifact/io.github.actionanand.ar/dropbox-sync-compose) and [JitPack](https://jitpack.io/#actionanand/ar-dropbox-sync): verify the actual version available from each registry independently.

```bash
gh release list --repo actionanand/ar-dropbox-sync
git ls-remote --tags --refs origin
grep '^arVersion=' gradle.properties
```

### Update arVersion before a new release

The sole source of the library version is `arVersion` in the root `gradle.properties` file. All four modules use this same version. For example, the first release used:

```properties
arVersion=1.0.0
```

For the 1.6.3 release, the version is:

```properties
arVersion=1.6.3
```

Keep all other Gradle properties unchanged. Choose the version based on the changes:

| Release type | Example after 1.0.0 | Meaning |
| --- | --- | --- |
| Patch | 1.0.1 | Backward-compatible bug fixes |
| Minor | 1.1.0 | Backward-compatible new features |
| Major | 2.0.0 | Breaking API changes |

Use plain numeric major.minor.patch, without a v prefix. Choose a new version higher than the previous release; the workflow verifies the format, equality with arVersion and tag absence, but does not independently enforce increasing semantic versions.

Example WSL/Bash procedure for a future patch release (choose the version and branch appropriate to your actual changes):

```bash
git switch master
git pull --ff-only origin master
git status --short
git switch -c release/1.6.3
# Edit gradle.properties with your preferred editor:
nano gradle.properties
# Set arVersion=1.6.3; save and exit.
grep '^arVersion=' gradle.properties
# Update CHANGELOG.md with the actual release changes.
# Update versioned installation examples as appropriate.
git diff
git add gradle.properties CHANGELOG.md
# Stage any additional reviewed documentation changes as needed.
git commit -m "chore: prepare release 1.6.3"
git push -u origin release/1.6.3
gh pr create --base master --head release/1.6.3 --title "Prepare release 1.6.3" --body "Update library version and release notes."
```

Review the PR, confirm CI passes, merge it into master, then pull master locally. Check the new version on master before running the release workflow:

```bash
git switch master
git pull --ff-only origin master
grep '^arVersion=' gradle.properties
```

In the GitHub Actions **Release AR Dropbox Sync** form, enter exactly `1.6.3` for this example. The release title is optional and does not control the artifact version. Enter custom release notes or leave them empty to use CHANGELOG.md. Both registry options are enabled by default. Check live Dropbox release checks only after real-account tests are complete; leave dry run unchecked for actual release. For validation only, check dry run; it does not publish and can use an existing version. The workflow does not modify gradle.properties or bump arVersion automatically.

Never overwrite a published version or move its tag.

From the repository root:

```bash
git switch master
git pull --ff-only origin master
git status --short
git log -1 --oneline
grep '^arVersion=' gradle.properties
gh workflow run validate.yml --ref master
gh run list --workflow validate.yml --branch master --limit 5
# Use the actual run ID displayed:
gh run watch RUN_ID --exit-status
```

Require a clean working tree and successful validation of the exact commit to be tagged, including unit tests, lint, translations, emulator tests, Maven-local artifacts and minified consumer builds. Complete live Dropbox checks with test data before release. The automatic push workflow may already be running; avoid duplicate validation runs.

## 3. Tag and create the GitHub Release

Read the centralized version, verify the intended clean commit and ensure the tag does not already exist. In Bash:

```bash
VERSION=$(sed -n 's/^arVersion=//p' gradle.properties | tr -d '\r')
printf 'Release version: %s\n' "$VERSION"
git ls-remote --tags origin "refs/tags/$VERSION"
# Only continue if the version is correct, validation passed and the tag is absent.
git tag -a "$VERSION" -m "AR Dropbox Sync $VERSION"
git push origin "refs/tags/$VERSION"
gh release create "$VERSION" --verify-tag --title "AR Dropbox Sync $VERSION" --notes-file CHANGELOG.md
```

The tag must equal the plain numeric version (no v prefix). For a retry of an existing tag, verify it points to the intended commit; do not recreate the tag or release. A GitHub Release is not a Maven Central publication.

## 4. Stage Maven Central

```bash
gh workflow run maven-central.yml --ref "$VERSION" --repo actionanand/ar-dropbox-sync
gh run list --workflow maven-central.yml --repo actionanand/ar-dropbox-sync --limit 5
gh run watch RUN_ID --repo actionanand/ar-dropbox-sync --exit-status
```

The job verifies the tag, builds/tests/lints, signs all four modules and submits the artifacts with `publishToMavenCentral -PcentralRelease --no-configuration-cache`. The Vanniktech plugin is configured with `automaticRelease = false`. A green workflow means staging succeeded, not that consumers can download the library.

Open [Central Portal deployments](https://central.sonatype.com/publishing/deployments), verify the deployment contains the expected coordinates and version, wait for validation, and click Publish only after release gates pass. After the deployment is Published, check anonymous availability for all four 1.6.3 modules. Indexing may lag.

```bash
VERSION=1.6.3
for MODULE in dropbox-sync-compose dropbox-sync sync-core sync-crypto; do
  curl -fsSL -o /dev/null "https://repo.maven.apache.org/maven2/io/github/actionanand/ar/$MODULE/$VERSION/$MODULE-$VERSION.pom" || break
done
```

Verify AARs for the two Android modules, JARs for core and crypto, signatures and a clean consumer debug/release build with only google() and mavenCentral(). A POM probe alone does not prove the complete dependency graph resolves.

If staging fails, inspect the job and Portal deployment details. Check token permissions/namespace, private key format, original signing passphrase, public key retrieval, and artifact metadata as applicable. Do not regenerate keys or rotate secrets without evidence. If a deployment already exists, inspect it before retrying to avoid duplicate uploads.

## 5. JitPack: public repository, on-demand builds

No JitPack account or token is necessary for ordinary anonymous resolution of this public repository. JitPack fetches the Git tag and builds it using the root `jitpack.yml`, Java 17, Android SDK setup script and `publishToMavenLocal -Pjitpack`. It does not use the Maven Central signing or upload secrets.

1. Open [JitPack project lookup](https://jitpack.io/#actionanand/ar-dropbox-sync), find the release tag and request **Get it** if needed. A dependency request can also start the build. The first request may take time.
2. Check the build status and actual JitPack build log, replacing the version below for later releases:

```bash
VERSION=1.0.0
curl -fsSL --max-time 60 "https://jitpack.io/api/builds/com.github.actionanand/ar-dropbox-sync/$VERSION"
curl -fsSL --max-time 120 "https://jitpack.io/com/github/actionanand/ar-dropbox-sync/$VERSION/build.log"
```

3. Run the current verification workflow from master against an existing immutable release tag. It requests the provider build, polls for all four POMs and binaries for up to 20 minutes, reports provider failures and builds both consumer variants using extended HTTP timeouts:

```bash
gh workflow run jitpack.yml --ref master --repo actionanand/ar-dropbox-sync -f version="$VERSION"
gh run list --workflow jitpack.yml --repo actionanand/ar-dropbox-sync --limit 5
gh run watch RUN_ID --repo actionanand/ar-dropbox-sync --exit-status
# To retry a failed consumer run instead:
gh run rerun FAILED_RUN_ID --failed --repo actionanand/ar-dropbox-sync
```

The GitHub job is a consumer test; it does not upload binaries to JitPack. JitPack builds independently. A Gradle read timeout during the first request may mean the JitPack build has not finished. Check the provider status first. The master-based workflow extends Gradle HTTP timeouts (see [JitPack FAQ](https://docs.jitpack.io/faq/)) and can verify old tags without changing their source. For old tag-based runs, dispatch a fresh master-based run instead of rerunning the obsolete workflow. Sign in via GitHub only if you need maintainer controls such as rebuilding a failed JitPack build. No private repository permissions or JitPack secret are necessary for this public project. Do not rebuild a successfully published tag with changed source; use a new patch release.

See [JitPack build docs](https://docs.jitpack.io/building/) and [API docs](https://docs.jitpack.io/api/).

## Complete manual fallback (future 1.6.3 example)

Use only if the orchestrator is unavailable. Prepare and merge version 1.6.3, ensure the exact commit passed all validation and live checks, and confirm the tag is absent.

```bash
git switch master
git pull --ff-only origin master
git status --short
git tag -a 1.6.3 -m "AR Dropbox Sync 1.6.3"
git push origin refs/tags/1.6.3

gh release create 1.6.3 \
    --verify-tag \
    --title "AR Dropbox Sync 1.6.3" \
    --notes-file CHANGELOG.md

gh workflow run maven-central.yml --ref 1.6.3
gh workflow run jitpack.yml --ref master -f version=1.6.3
```

The first release used identical commands with 1.0.0. Do not repeat them for the existing tag. GitHub Actions internally executes:

```bash
bash gradlew publishToMavenCentral \
    -PcentralRelease \
    --no-configuration-cache
```

This is not an extra local command. After staging, approve in Central Portal and verify both registries separately.

## 6. Consumer coordinates and verification

| Module | Central group | JitPack group | Packaging |
| --- | --- | --- | --- |
| dropbox-sync-compose | io.github.actionanand.ar | com.github.actionanand.ar-dropbox-sync | AAR |
| dropbox-sync | io.github.actionanand.ar | com.github.actionanand.ar-dropbox-sync | AAR |
| sync-core | io.github.actionanand.ar | com.github.actionanand.ar-dropbox-sync | JAR |
| sync-crypto | io.github.actionanand.ar | com.github.actionanand.ar-dropbox-sync | JAR |

Choose one registry. Example Central dependency: `implementation("io.github.actionanand.ar:dropbox-sync-compose:1.0.0")`. Compose includes the other modules transitively. For JitPack use its group and add the JitPack Maven repository with a group filter. Consumers need no maintainer secrets. See [Installation](INSTALLATION.md).

## 7. First-release operational record (8 December 2026, IST)

- Version 1.0.0 tag and GitHub release created at `0a9d41f3a51f42fd3c0d8c805be97cbe06b5e532`.
- [Master validation](https://github.com/actionanand/ar-dropbox-sync/actions/runs/47901975851) and [automatic master validation](https://github.com/actionanand/ar-dropbox-sync/actions/runs/47903676710) passed.
- [Central staging](https://github.com/actionanand/ar-dropbox-sync/actions/runs/47902719776) passed. Portal final publication and anonymous resolution still require confirmation.
- [JitPack consumer verification](https://github.com/actionanand/ar-dropbox-sync/actions/runs/47903357532) initially failed due to a read timeout retrieving the Compose POM. This is not an authentication error. Actual provider build result is not confirmed; inspect JitPack status/log before deciding whether a retry or new version is needed.
- Live Dropbox verification is a separate release gate. A docs-only commit after tagging does not change the tagged source or require retagging.
