#!/usr/bin/env bash
set -euo pipefail
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" --set=runtime_password="$RB_RUNTIME_PASSWORD" <<'SQL'
CREATE ROLE routebridge_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS PASSWORD :'runtime_password';
GRANT CONNECT ON DATABASE routebridge TO routebridge_app;
GRANT USAGE ON SCHEMA public TO routebridge_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO routebridge_app;
SQL
