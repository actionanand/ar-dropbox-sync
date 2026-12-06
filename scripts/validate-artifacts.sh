#!/usr/bin/env bash
set -euo pipefail
repository="${1:?Provide a Maven local repository path}"
group="${2:-io/github/actionanand/ar}"
version="$(sed -n 's/^arVersion=//p' gradle.properties | tr -d '\r')"
jar_command=jar
if [[ -n "${JAVA_HOME:-}" ]]; then jar_command="$JAVA_HOME/bin/jar"; fi

for module in sync-core sync-crypto dropbox-sync dropbox-sync-compose; do
  packaging=jar
  if [[ "$module" == dropbox-sync* ]]; then packaging=aar; fi
  base="$repository/$group/$module/$version/$module-$version"
  for suffix in ".$packaging" .pom -sources.jar -javadoc.jar; do
    test -s "$base$suffix"
  done
  grep -q '<name>Apache License, Version 2.0</name>' "$base.pom"
  "$jar_command" tf "$base-javadoc.jar" | awk '/index.html$/ { found = 1 } END { exit !found }'
done
echo "Verified artifacts for $version"
