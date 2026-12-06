# Publishing

The release version is centralized as `arVersion` in `gradle.properties`. These are the proposed first-release coordinates. Anonymous availability depends on a successful public release.

| Artifact | Maven Central | JitPack |
| --- | --- | --- |
| Android | `io.github.actionanand.ar:dropbox-sync:1.0.0` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync:1.0.0` |
| Compose | `io.github.actionanand.ar:dropbox-sync-compose:1.0.0` | `com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.0.0` |
| Kotlin core | `io.github.actionanand.ar:sync-core:1.0.0` | `com.github.actionanand.ar-dropbox-sync:sync-core:1.0.0` |
| Encryption | `io.github.actionanand.ar:sync-crypto:1.0.0` | `com.github.actionanand.ar-dropbox-sync:sync-crypto:1.0.0` |

Declare `google()` and `mavenCentral()`. For JitPack, also declare `maven("https://jitpack.io")`, preferably with a content filter on the JitPack group. Depend on the Android or Compose module. Compose includes the Android artifact transitively. Choose one distribution source. The JitPack multi-module group includes the repository name.

## Maven Central

Confirm free publishing eligibility and verify `io.github.actionanand` in the Portal for permission to publish in the `.ar` subgroup. Create a Publisher Portal token. Create an OpenPGP signing key and distribute its public key. Protect the GitHub environment `maven-central` with release reviewers.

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

[Central Portal setup](https://central.sonatype.org/register/central-portal/) · [Namespace registration](https://central.sonatype.org/register/namespace/) · [JitPack multi-module builds](https://docs.jitpack.io/building/) · [Portal Gradle plugin](https://vanniktech.github.io/gradle-maven-publish-plugin/central/)
