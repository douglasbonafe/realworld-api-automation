#!/usr/bin/env bash
# Build the local Conduit reference server, start it with seed data, run the
# test modules against it with every group enabled, then stop it.
#
#   scripts/run-against-reference.sh                          # all three modules
#   scripts/run-against-reference.sh springboot-restassured   # one module
#   PORT=3100 scripts/run-against-reference.sh                # another port
#
# CI runs exactly this script, so a local run and a CI run are the same thing.
set -euo pipefail

cd "$(dirname "$0")/.."

PORT="${PORT:-3000}"
BASE_URL="http://127.0.0.1:${PORT}/api"
MODULES="${*:-testng-java-httpclient springboot-junit-restclient springboot-restassured}"
LOG="conduit-reference-server/target/server.log"

mvn -B -q -pl conduit-reference-server -am package -DskipTests

java -jar conduit-reference-server/target/conduit-reference-server.jar \
  --port "$PORT" --seed > "$LOG" 2>&1 &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null || true' EXIT

for _ in $(seq 1 50); do
  if curl -fsS -o /dev/null "$BASE_URL/tags"; then
    break
  fi
  if ! kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "The reference server exited during startup:" >&2
    cat "$LOG" >&2
    exit 1
  fi
  sleep 0.2
done
curl -fsS -o /dev/null "$BASE_URL/tags" || { echo "Server did not answer on $BASE_URL" >&2; exit 1; }
echo "Reference server up on $BASE_URL (log: $LOG)"

# One module at a time and never -am: the server module is already built, and
# each test module should report on its own.
status=0
for module in $MODULES; do
  echo "==> $module"
  mvn -B -pl "$module" test -Preference -Drealworld.base.url="$BASE_URL" || status=1
done
exit "$status"
