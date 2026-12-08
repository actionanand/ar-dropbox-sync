#!/usr/bin/env bash
# Request on-demand JitPack artifacts; wait for availability before invoking Gradle.
set -euo pipefail
version="${1:?Usage: verify-jitpack.sh VERSION}"
[[ "$version" =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || exit 2
root="https://jitpack.io"
group="com/github/actionanand/ar-dropbox-sync"
api="$root/api/builds/com.github.actionanand/ar-dropbox-sync/$version"
log="$root/$group/$version/build.log"
deadline=$((SECONDS + 1200))
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
# Each HTTP probe is bounded by the remaining overall readiness window.
get() {
    local url="$1" output="$2" remaining=$((deadline - SECONDS))
    (( remaining > 0 )) || return 1
    local limit=25
    (( remaining >= limit )) || limit="$remaining"
    curl -fsSL --connect-timeout 10 --max-time "$limit" "$url" -o "$output"
}
status() {
    if get "$api" "$tmp/status.json" 2>/dev/null; then
        python3 - "$tmp/status.json" <<'PY'
import json, sys
try:
    data = json.load(open(sys.argv[1]))
    print(str(data.get("status", "")).strip().lower())
except (ValueError, AttributeError):
    print("")
PY
    fi
}
diagnose() {
    echo "JitPack status: $api"
    echo "JitPack build log: $log"
    if [[ -f "$tmp/status.json" ]]; then
        cat "$tmp/status.json"
        echo
    fi
    if curl -fsSL --connect-timeout 10 --max-time 30 "$log" -o "$tmp/build.log"; then
        tail -n 80 "$tmp/build.log"
    fi
}
modules=(dropbox-sync-compose dropbox-sync sync-core sync-crypto)
while (( SECONDS < deadline )); do
    # A POM request triggers the provider's build even when the status API is empty.
    if get "$root/$group/dropbox-sync-compose/$version/dropbox-sync-compose-$version.pom" "$tmp/trigger.pom" 2>/dev/null; then
        echo "Compose POM available"
    fi
    state="$(status)"
    echo "JitPack provider state: ${state:-unknown}"
    case "$state" in
        error|failed|failure)
            echo "::error::JitPack reports a provider-side build failure"
            diagnose
            exit 1
            ;;
    esac
    ready=true
    for module in "${modules[@]}"; do
        ext=jar
        case "$module" in dropbox-sync|dropbox-sync-compose) ext=aar ;; esac
        base="$root/$group/$module/$version/$module-$version"
        if ! get "$base.pom" "$tmp/$module.pom" 2>/dev/null ||
           ! get "$base.$ext" "$tmp/$module.$ext" 2>/dev/null ||
           ! python3 - "$tmp/$module.pom" "$tmp/$module.$ext" "$module" "$version" <<'PY'
import sys, xml.etree.ElementTree as ET, zipfile
try:
    pom, binary, module, version = sys.argv[1:]
    root = ET.parse(pom).getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    assert root.findtext("m:artifactId", namespaces=ns) == module
    assert root.findtext("m:version", namespaces=ns) == version
    assert root.findtext("m:groupId", namespaces=ns) == "com.github.actionanand.ar-dropbox-sync"
    with zipfile.ZipFile(binary) as archive:
        assert archive.namelist()
        assert archive.testzip() is None
except (AssertionError, OSError, ValueError, ET.ParseError, zipfile.BadZipFile):
    sys.exit(1)
PY
        then
            ready=false
            break
        fi
    done
    if [[ "$ready" == true ]]; then
        echo "All four JitPack modules are publicly available."
        exit 0
    fi
    remaining=$((deadline - SECONDS))
    if (( remaining > 0 )); then
        sleep "$((remaining < 30 ? remaining : 30))"
    fi
done
echo "::error::JitPack artifacts not ready within the 20-minute readiness window"
diagnose
exit 1
