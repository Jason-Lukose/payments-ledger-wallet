#!/usr/bin/env bash
# Runs the end-to-end UI tests in a simulator, against a backend of their own: other containers,
# ports and data than `make run`, which can keep running. Everything started here is removed again.
set -euo pipefail
cd "$(dirname "$0")/.."

export COMPOSE_PROJECT_NAME=ledger-wallet-e2e
export LEDGER_DB_PORT=${E2E_DB_PORT:-55437}
export KEYCLOAK_PORT=${E2E_KEYCLOAK_PORT:-58088}
export LEDGER_API_PORT=${E2E_API_PORT:-58089}

logs=ios/DerivedData/e2e
result=$logs/result.xcresult
mkdir -p "$logs"
rm -rf "$result"

api=
clean_up() {
  status=$?
  trap - EXIT
  if [ -n "$api" ]; then
    kill "$api" 2>/dev/null || true
    wait "$api" 2>/dev/null || true
  fi
  docker compose down --volumes --remove-orphans >/dev/null 2>&1 ||
    { echo "Could not remove the containers of $COMPOSE_PROJECT_NAME." >&2; status=1; }
  exit "$status"
}

# Before anything is started, so that a port in use is reported and nothing is removed.
bash scripts/check-ports.sh
trap clean_up EXIT
trap 'exit 130' INT TERM

echo "Starting PostgreSQL, Keycloak and the API..."
docker compose up -d --wait >"$logs/compose.log" 2>&1 || { cat "$logs/compose.log" >&2; exit 1; }
(cd backend && ./mvnw -B -ntp -q package -DskipTests)
"$JAVA_HOME/bin/java" -jar backend/target/ledger-backend.jar >"$logs/api.log" 2>&1 &
api=$!
# Any answer will do. Without a token that is a 401.
for _ in $(seq 60); do
  curl -s -o /dev/null "http://localhost:$LEDGER_API_PORT/v1/me" && break
  kill -0 "$api" 2>/dev/null || { tail -20 "$logs/api.log" >&2; echo "The API stopped." >&2; exit 1; }
  sleep 1
done

# xcodebuild passes on variables that start with TEST_RUNNER_, without that part.
export TEST_RUNNER_E2E_API_URL="http://localhost:$LEDGER_API_PORT"
export TEST_RUNNER_E2E_SIGN_IN_URL="http://localhost:$KEYCLOAK_PORT/realms/ledger"
export TEST_RUNNER_E2E_ALICE_PASSWORD="$DEMO_ALICE_PASSWORD"

status=0
(cd ios && xcodebuild test -quiet -project LedgerWallet.xcodeproj -scheme LedgerWallet \
  -destination "${IOS_DEVICE:-platform=iOS Simulator,name=iPhone 17}" \
  -derivedDataPath DerivedData -resultBundlePath "../$result" \
  -only-testing:LedgerWalletUITests/SignInEndToEndTests) || status=$?

# xcodebuild also succeeds if it ran nothing, or skipped everything.
[ -d "$result" ] || { echo "No test result was written." >&2; exit 1; }
xcrun xcresulttool get test-results summary --path "$result" | python3 -c '
import json, sys

counts = json.load(sys.stdin)
passed, failed, skipped = (counts[k + "Tests"] for k in ["passed", "failed", "skipped"])
print(f"End-to-end tests: {passed} passed, {failed} failed, {skipped} skipped")
sys.exit(0 if passed and not failed and not skipped else 1)
'
exit "$status"
