#!/usr/bin/env bash
# Starts Triage Agent on http://localhost:8790 and opens it in the browser.
# Uses the committed prebuilt jar, so nothing has to be built or downloaded. Needs Java 21+.
# Extra arguments go to the app, for example: ./scripts/run.sh --server.port=8791
set -euo pipefail
cd "$(dirname "$0")/.."

JAR=prebuilt/triage-agent.jar
[ -f "$JAR" ] || { echo "✗ $JAR is missing. Run ./scripts/build.sh first."; exit 1; }
command -v java >/dev/null || { echo "✗ Java was not found. Triage Agent needs Java 21 or later."; exit 1; }

major=$(java -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1)
if [ -n "$major" ] && [ "$major" -lt 21 ]; then
  echo "✗ Java $major found, but Triage Agent needs Java 21 or later."
  exit 1
fi

exec java -jar "$JAR" --spring.profiles.active=desktop "$@"
