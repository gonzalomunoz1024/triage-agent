#!/usr/bin/env bash
# Builds everything and refreshes prebuilt/:
#   prebuilt/triage-agent.jar          the app (backend with the UI embedded)
#   prebuilt/triage-bridge-<v>.vsix    the VS Code extension
# The prebuilt files are committed so a machine that cannot reach Maven Central or npm
# (a locked-down corporate network) can still run the app with scripts/run.sh.
set -euo pipefail
cd "$(dirname "$0")/.."

echo "▸ 1/5 building frontend"
(cd frontend && { npm ci --silent 2>/dev/null || npm install --silent; } && npm run build --silent)

echo "▸ 2/5 embedding UI into the backend"
# the copy under target/ goes too: Maven adds to it and never removes, so page bundles
# of earlier builds would otherwise ride along in the jar
rm -rf backend/src/main/resources/static backend/target/classes/static
mkdir -p backend/src/main/resources/static
cp -R frontend/dist/* backend/src/main/resources/static/

echo "▸ 3/5 testing and building the app jar"
# -s settings-public.xml goes straight to Maven Central, bypassing any corporate
# Artifactory mirror configured in ~/.m2/settings.xml.
(cd backend && ./mvnw -q -s .mvn/settings-public.xml package)

echo "▸ 4/5 testing and packaging the VS Code extension"
(cd triage-bridge && rm -f triage-bridge-*.vsix && { npm ci --silent 2>/dev/null || npm install --silent; } && npm test --silent && npm run package --silent)

echo "▸ 5/5 refreshing prebuilt/"
mkdir -p prebuilt
cp backend/target/triage-agent-*.jar prebuilt/triage-agent.jar
rm -f prebuilt/triage-bridge-*.vsix
cp triage-bridge/triage-bridge-*.vsix prebuilt/

echo
echo "✓ prebuilt/triage-agent.jar"
echo "✓ $(ls prebuilt/triage-bridge-*.vsix)"
echo "  Run the app with ./scripts/run.sh"
