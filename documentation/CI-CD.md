# CI and release checks

`validate.yml` runs on pull requests, integration branch pushes and manual dispatch. It compiles Kotlin, runs JVM tests and Android lint, builds the debug and minified release sample and the instrumentation APK, installs artifacts into an isolated Maven-local repository, and builds the sample using those artifacts. A separate emulator matrix runs the native library and sample Compose instrumentation tests on API 26 and 35.

`maven-central.yml` is manually dispatched and tag-gated. A protected environment receives credentials for staging the signed Portal deployment. `jitpack.yml` is separately dispatched from `master` with the approved version tag as its input to confirm anonymous consumption.

Normal CI uses synthetic data and public dependencies. Live Dropbox verification uses an opt-in test registration and a separate Dropbox account. Feed the sample the optional App Key through the environment, build it, and complete interactive OAuth. The validation workflow does not depend on that step.

Every GitHub Actions Android job sets up command-line tools and installs SDK 36 with the Android setup action. The standalone JitPack build installs the same SDK packages under the build user's home and handles license prompts before running Gradle.

See [publishing](PUBLISHING.md) and [actual test results](TEST-REPORT.md).

Release gates: all validation jobs must be green on the exact release commit; confirm a clean anonymous dependency build after publication. A failed dependency-resolution step is not a passing test run. Tag and registry publication are distinct from building artifacts locally.

## Release orchestration

The manual `release.yml` workflow runs on master, validates the exact version and commit through reusable `validate.yml`, requires live-check confirmation, creates the tag and release and dispatches the independent registry workflows. Both are selected by default. Validate-only mode creates no release and dispatches no publishing jobs. Inspect downstream results and approve Central publication manually. See [Release runbook](RELEASE-RUNBOOK.md).
