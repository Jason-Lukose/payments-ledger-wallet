#!/usr/bin/env bash
# Stops `make run` before it starts anything if a port is taken. Docker and Spring would also fail,
# but with a long error that doesn't say which setting to change.
set -euo pipefail

taken=0

# Usage: check SETTING "what uses it"
check() {
  local port="${!1}"
  # Succeeds only if something accepts connections there.
  if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
    echo "Port $port, for $2, is already in use. Set $1 in .env to a free port, or stop what uses it." >&2
    taken=1
  fi
}

# Our own containers may still be running from last time. Then the port is taken, but by us.
is_ours() {
  [ "$(docker compose port "$1" "$2" 2>/dev/null)" = "127.0.0.1:$3" ]
}

is_ours postgres 5432 "$LEDGER_DB_PORT" || check LEDGER_DB_PORT PostgreSQL
is_ours keycloak 8080 "$KEYCLOAK_PORT" || check KEYCLOAK_PORT Keycloak
check LEDGER_API_PORT "the API (perhaps an earlier make run)"

exit "$taken"
