#!/usr/bin/env bash
set -euo pipefail

export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/.android/sdk}}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
tools="$ANDROID_HOME/cmdline-tools/22.0"
sdkmanager="$tools/bin/sdkmanager"

if [[ ! -x "$sdkmanager" ]]; then
  scratch="$(mktemp -d)"
  trap 'rm -rf -- "$scratch"' EXIT
  curl --fail --silent --show-error --location --retry 3 \
    https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip \
    --output "$scratch/tools.zip"
  printf '%s  %s\n' 040d3996a65543d22ec4bf73e4c37aa37a8d4af4 "$scratch/tools.zip" | sha1sum --check
  unzip -q "$scratch/tools.zip" -d "$scratch"
  mkdir -p "$(dirname "$tools")"
  mv "$scratch/cmdline-tools" "$tools"
  rm -rf -- "$scratch"
  trap - EXIT
fi

export PATH="$tools/bin:$ANDROID_HOME/platform-tools:$PATH"
# Process substitution keeps the SDK manager's exit status when it closes the input pipe.
"$sdkmanager" --sdk_root="$ANDROID_HOME" --licenses < <(yes)
"$sdkmanager" --sdk_root="$ANDROID_HOME" 'platform-tools' 'platforms;android-36' 'build-tools;36.0.0'
exec "$@"
