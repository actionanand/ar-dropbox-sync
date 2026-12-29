#!/usr/bin/env bash
set -euo pipefail

# The emulator action runs this after the device boots. Stream the runner's
# per-test starts and finishes alongside Gradle so a hang names the active case.
adb logcat -T 1 -v brief 'TestRunner:I' '*:S' &
logcat_pid=$!
trap 'kill "$logcat_pid" 2>/dev/null || true; wait "$logcat_pid" 2>/dev/null || true' EXIT

bash gradlew :dropbox-sync:connectedDebugAndroidTest :sample-app:connectedDebugAndroidTest
