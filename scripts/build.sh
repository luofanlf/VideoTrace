#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ -z "${JAVA_HOME:-}" && -x /usr/libexec/java_home ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
(cd client && npm ci && npm run build)
cd server
if command -v mvn >/dev/null 2>&1; then
  mvn -s .mvn/central-settings.xml clean package
else
  ./mvnw -s .mvn/central-settings.xml clean package
fi
