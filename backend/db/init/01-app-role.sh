#!/bin/sh
# Creates the runtime role once, when the database is first initialised. It owns nothing:
# migrations run as ledger_owner and grant ledger_app only what the application needs.
set -eu
psql -v ON_ERROR_STOP=1 -v app_password="$LEDGER_APP_PASSWORD" \
  --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE ledger_app LOGIN PASSWORD :'app_password'
  NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
SQL
