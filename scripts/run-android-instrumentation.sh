#!/usr/bin/env bash
set -euo pipefail

# The emulator action runs this after the device boots. Stream the runner's
# per-test starts and finishes alongside Gradle so a hang names the active case.
adb logcat -T 1 -v brief 'TestRunner:I' '*:S' &
logcat_pid=$!
trap 'kill "$logcat_pid" 2>/dev/null || true; wait "$logcat_pid" 2>/dev/null || true' EXIT

# Return a failed step before the 35-minute job timeout, leaving time to
# collect diagnostics and upload any completed or partial instrumentation reports.
# Preserve both suites, their order, and the original failure exit status.
if timeout --kill-after=30s 27m bash gradlew :dropbox-sync:connectedDebugAndroidTest :sample-app:connectedDebugAndroidTest; then
    exit 0
else
    status=$?
    echo "Instrumentation failed or exceeded its 27-minute command budget (exit $status)"
    diagnostics=build/instrumentation-diagnostics
    mkdir -p "$diagnostics"
    timeout 20s adb logcat -d -t 5000 -v threadtime > "$diagnostics/logcat.txt" 2>&1 || true
    timeout 15s adb shell dumpsys activity activities > "$diagnostics/activities.txt" 2>&1 || true
    timeout 15s adb shell ps -A -T > "$diagnostics/threads.txt" 2>&1 || true
    exit "$status"
fi
