#!/bin/sh
# Creates the two roles that the application uses, once, when the database is first initialised.
# Neither is a superuser: a superuser can turn off every ledger rule and run programs on the
# database server. That role (POSTGRES_USER) runs this script, and the application never sees it.
#
# ledger_owner runs the migrations. Owning the database is what lets it create tables in the public
# schema. ledger_app is what requests run as. It owns nothing: the migrations grant it only what
# the application needs.
set -eu
psql -v ON_ERROR_STOP=1 -v database="$POSTGRES_DB" \
  -v owner_password="$LEDGER_OWNER_PASSWORD" -v app_password="$LEDGER_APP_PASSWORD" \
  --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE ledger_owner LOGIN PASSWORD :'owner_password'
  NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
CREATE ROLE ledger_app LOGIN PASSWORD :'app_password'
  NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
ALTER DATABASE :"database" OWNER TO ledger_owner;
SQL
