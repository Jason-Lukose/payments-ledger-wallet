#!/usr/bin/env bash
# Stops `make run` if the local database is from before ledger_owner became an ordinary role. There
# it is still a superuser. Everything would work, but without the protection, and nobody would know.
# PostgreSQL never lets the role that created a database cluster stop being a superuser, so the only
# way out is a new database.
set -euo pipefail

superuser=$(docker compose exec -T postgres \
  psql -U ledger_owner -d "$LEDGER_DB_NAME" -tAc \
  "SELECT rolsuper FROM pg_roles WHERE rolname = 'ledger_owner'")

if [ "$superuser" != "f" ]; then
  echo "Your local database was created by an older version, where ledger_owner is a superuser." >&2
  echo "Run 'make down' and then 'make run' again. This deletes the local test data." >&2
  exit 1
fi
