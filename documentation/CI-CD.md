# CI and release checks

`validate.yml` runs on pull requests, integration branch pushes and manual dispatch. It compiles Kotlin, runs JVM tests and Android lint, builds the debug and minified release sample and the instrumentation APK, installs artifacts into an isolated Maven-local repository, and builds the sample using those artifacts. A separate emulator job runs the keyless instrumentation test.

`maven-central.yml` is manually dispatched and tag-gated. A protected environment receives credentials for staging the signed Portal deployment. `jitpack.yml` is separately dispatched from an approved version tag to confirm anonymous consumption.

Normal CI uses synthetic data and public dependencies. Live Dropbox verification uses an opt-in test registration and a separate Dropbox account. Feed the sample the optional App Key through the environment, build it, and complete interactive OAuth. The validation workflow does not depend on that step.

Every GitHub Actions Android job sets up command-line tools and installs SDK 36 with the Android setup action. The standalone JitPack build installs the same SDK packages under the build user's home and handles license prompts before running Gradle.

See [publishing](PUBLISHING.md) and [actual test results](TEST-REPORT.md).
