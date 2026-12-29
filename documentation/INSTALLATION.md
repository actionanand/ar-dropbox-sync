# Installation and compatibility

The examples below target version **1.6.1**. Check availability on [Maven Central](https://central.sonatype.com/artifact/io.github.actionanand.ar/dropbox-sync-compose/1.6.1) and [JitPack](https://jitpack.io/#actionanand/ar-dropbox-sync) before resolving the dependency; the previously verified public version is 1.6.0. Encrypted-only restore requires 1.6.1 or newer. No publisher account, signing key, App Secret or private repository credential is required to consume released artifacts.

For isolated sample validation, use `-PconsumeLocal` with the Central-form repository. Add `-PconsumeJitPack` to build against the JitPack-form coordinates in a separate local repository.

## Requirements and compatibility

| Component | Recommended / reference configuration | Minimum and maximum guidance |
| --- | --- | --- |
| Android runtime | API 26 and newer | minSdk 26 (Android 8.0); no library-defined maximum runtime |
| Android compile SDK | 36 | Use 36 or a newer SDK supported by your AGP. Lower compile SDKs are not validated; AAR metadata of all resolved dependencies determines the effective minimum. |
| Android target SDK | Host-owned; sample uses 36 | No library-defined targetSdk minimum or maximum; comply with Android and distribution policies. |
| Kotlin compiler / KGP | 2.4.20 | Kotlin 2.4 metadata; use 2.4.20 as the minimum recommended version, not a proven oldest compatible patch. No library-defined maximum; other versions require validation. |
| Java / JVM bytecode | 17 | JDK 17 for reference build; JVM target 17. Newer supported JDKs can run Gradle but are not automatically certified. |
| Android Gradle Plugin (AGP) | 9.3.1 | Reference version, not a proven absolute minimum; older versions are not validated by this library. |
| Gradle | 9.5.0 | AGP 9.3 requires at least 9.5.0. Check the AGP/KGP/JDK intersection when changing versions. |
| Android SDK Build Tools | 36.0.0 | Reference AGP default; let AGP select compatible tools. |
| Compose compiler (optional UI) | 2.4.20 | Match the Kotlin compiler version when compiling Compose host source. |
| Compose BOM (optional UI) | 2025.08.01 | Library-declared baseline; newer aligned BOMs may work, no certified maximum. |

The library is Android-only at the facade/UI level; the core and crypto modules are Kotlin/JVM, not Kotlin Multiplatform. It does not support Android devices below API 26. Runtime API level is different from compileSdk and targetSdk. A newer device is not prohibited simply because the library was compiled using an older SDK.

### Upstream ranges versus library testing

As of the 1.0.0 preparation, JetBrains lists Kotlin Gradle plugin 2.4.20–2.4.21 with Gradle 7.6.3–9.7.0 and AGP 8.5.2–9.3.1 as fully supported plugin combinations. Those ranges do **not** establish compatibility for this library or override the Android SDK, AAR metadata, D8/R8 or AGP requirements. Google lists AGP 9.3 with Gradle 9.5.0 minimum, JDK 17 minimum and compile SDK support through API 37. With the reference AGP and KGP, the upstream Gradle range intersection is 9.5.0–9.7.0; the library itself is built and validated on 9.5.0.

Do not assume that Kotlin 1.x, 2.0–2.3, every AGP 8.x build, or a future Kotlin/AGP release is supported. No exhaustive lower/upper compatibility matrix has been run. Use the reference configuration for reproducible builds, and verify alternatives with dependency resolution, lint, debug and minified release builds, plus instrumentation on your minimum and target Android versions. A newer compatible toolchain is not forbidden; update the entire toolchain coherently rather than suppressing metadata checks.

Official upstream references: [Kotlin Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html), [AGP 9.3 compatibility](https://developer.android.com/build/releases/agp-9-3-0-release-notes), [Kotlin/D8/R8 support](https://developer.android.com/build/kotlin-support), [Gradle Java compatibility](https://docs.gradle.org/current/userguide/compatibility.html), [built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin). The latest CI status is in [Actions](https://github.com/actionanand/ar-dropbox-sync/actions/workflows/validate.yml) and historical evidence in [Validation history](TEST-REPORT.md).

## Choose one artifact and registry

| Module | Packaging | Purpose |
| --- | --- | --- |
| dropbox-sync-compose | AAR | Ready-to-use Material 3 UI plus Android facade |
| dropbox-sync | AAR | Android facade, OAuth, scheduling and storage; no Compose required |
| sync-core | JAR | Snapshot engine, adapter and policy types |
| sync-crypto | JAR | Password encryption and backup compression codecs |

Compose transitively includes the Android facade, core and crypto. Android facade transitively includes core and crypto. Add only the entry artifact you need; do not manually add all modules. The lower-level JVM modules do not supply Android OAuth, WorkManager or UI on their own.

Version 1.6.1 uses Maven Central group `io.github.actionanand.ar` or JitPack group `com.github.actionanand.ar-dropbox-sync`. Choose one group per application to avoid duplicate classes.

## Kotlin DSL setup (reference AGP 9)

In settings.gradle.kts:

```kotlin
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // JitPack only: uncomment if using its artifact group.
        // maven("https://jitpack.io") {
        //     content { includeGroup("com.github.actionanand.ar-dropbox-sync") }
        // }
    }
}
```

Merge with existing repository settings rather than creating duplicate blocks. In root build.gradle.kts, for a new reference Compose host:

```kotlin
plugins {
    id("com.android.application") version "9.3.1" apply false
    kotlin("jvm") version "2.4.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.20" apply false
}
```

AGP 9 has built-in Kotlin. The Kotlin JVM plugin declaration pins the compiler on the shared build classpath as in the sample; do not also apply org.jetbrains.kotlin.android to a built-in-Kotlin module. If using a version catalog, align its Kotlin/Compose entries rather than declaring duplicate versions. With older AGP, configure Kotlin using its supported plugin model; that combination is not independently validated here.

In app/build.gradle.kts:

```kotlin
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "example.backup.app"
    compileSdk = 36
    defaultConfig {
        applicationId = "example.backup.app"
        minSdk = 26
        targetSdk = 36
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
dependencies {
    implementation("io.github.actionanand.ar:dropbox-sync-compose:1.6.1")
    // For a JitPack-only build, replace the line above with:
    // implementation("com.github.actionanand.ar-dropbox-sync:dropbox-sync-compose:1.6.1")
}
```

This is the library-related setup, not a complete standalone application. Keep your host's Activity, lifecycle, theme and other app dependencies. For a non-Compose app, omit the Compose compiler plugin and compose build feature and replace the dependency with dropbox-sync. No Compose installation is required for the Android facade.

If you use Groovy, the dependency is equivalently:

```groovy
dependencies {
    implementation 'io.github.actionanand.ar:dropbox-sync:1.6.1'
    // Or choose dropbox-sync-compose for the UI.
}
```

For version catalogs (gradle/libs.versions.toml):

```toml
[versions]
arDropboxSync = "1.6.1"

[libraries]
ar-dropbox-sync = { module = "io.github.actionanand.ar:dropbox-sync", version.ref = "arDropboxSync" }
ar-dropbox-sync-compose = { module = "io.github.actionanand.ar:dropbox-sync-compose", version.ref = "arDropboxSync" }
```

Use implementation(libs.ar.dropbox.sync.compose) or implementation(libs.ar.dropbox.sync) in the host, not both. For JitPack replace both module groups and add its repository.

## Direct library dependency versions

These are declarations in the module build scripts, not an exhaustive resolved transitive graph or hard maximum versions. Gradle resolves versions alongside the host's dependencies.

| Dependency | Declared version | Module / scope |
| --- | --- | --- |
| com.dropbox.core:dropbox-android-sdk | 7.1.0 | Android / API (SDK callback visible to host) |
| androidx.work:work-runtime-ktx | 2.10.5 | Android / implementation |
| org.jetbrains.kotlinx:kotlinx-coroutines-core | 1.10.2 | Core / API |
| org.jetbrains.kotlinx:kotlinx-coroutines-android | 1.10.2 | Android / implementation |
| androidx.compose:compose-bom | 2025.08.01 | Compose / API platform |
| androidx.compose.material3:material3 | BOM-managed | Compose / API |
| androidx.compose.material:material-icons-extended | BOM-managed | Compose / implementation |
| androidx.lifecycle:lifecycle-runtime-compose | 2.9.4 | Compose / implementation |
| androidx.activity:activity-compose | 1.10.1 | Compose / implementation for the optional notification permission flow |
| Kotlin standard library | Kotlin 2.4.20 build line | Kotlin toolchain / runtime |

The Dropbox Android SDK brings its own transitive dependencies including Dropbox core. Prefer Gradle's normal resolution over manually adding SDK jars. If your app already uses Dropbox, keep its Android and core SDK versions aligned. A host Compose BOM can select newer aligned dependencies; test the resulting graph rather than force-downgrading the library or using blanket exclusions. Sample-only/test dependencies and publisher plugins are not requirements of a released artifact.

## Application wiring and runtime requirements

- Configure a scoped Dropbox App Folder registration, public App Key and matching OAuth callback in [Dropbox setup](DROPBOX-SETUP.md). Never distribute an App Secret in an Android client.
- Register the adapter and initialize from Application.onCreate, including on background-worker startup. Keep the default WorkManager initialization available or configure a compatible WorkerFactory. Do not block the library worker.
- INTERNET and ACCESS_NETWORK_STATE are merged from the Android artifact. Check the merged manifest including AuthActivity. No broad storage permission is required for the library's private app storage.
- The Android artifact packages consumer R8 rules for DropboxSyncWorker. Do not disable shrinking globally to resolve issues; test your actual release build and any additional host rules.
- Use a Material 3 theme only for the optional Compose UI. See [Integration guide](INTEGRATION-GUIDE.md), [Configuration](CONFIGURATION.md), [Scheduling](SCHEDULING.md), [Migration](MIGRATION.md) and [Troubleshooting](TROUBLESHOOTING.md).

## Validate the resolved consumer build

From your Android project, using its Gradle wrapper (adjust module name as needed):

```sh
./gradlew --version
./gradlew :app:dependencies --configuration debugRuntimeClasspath
./gradlew :app:dependencyInsight --dependency dropbox-sync --configuration debugRuntimeClasspath
./gradlew :app:dependencyInsight --dependency kotlin-stdlib --configuration debugRuntimeClasspath
./gradlew :app:dependencyInsight --dependency work-runtime --configuration debugRuntimeClasspath
./gradlew :app:checkDebugAarMetadata :app:lint :app:testDebugUnitTest
./gradlew :app:assembleDebug :app:assembleRelease
```

For a Compose host inspect material3 and the Compose BOM in the same way. On Windows use gradlew.bat. Check that all four module versions originate from the same distribution group, that dependencies resolve anonymously after release, and that the app's minified build and OAuth/restore flows work.

| Symptom | What to check |
| --- | --- |
| Incompatible Kotlin metadata | Upgrade the compiler/KGP and match Compose plugin; do not skip metadata checks |
| AAR metadata / compileSdk error | Upgrade compileSdk and compatible AGP according to the failing dependency |
| JVM target mismatch | Align Kotlin JVM target and Java compile options to 17 |
| Duplicate classes | Remove the other distribution group and manually copied SDK jars |
| Artifact not found | Check published version, repository configuration and release status |
| Missing callback / worker failure | Review manifest, App Key, Application and WorkManager initialization |
