#!/bin/sh
set -eu

: "${POSTGRES_USER:?POSTGRES_USER is required}"
: "${POSTGRES_DB:?POSTGRES_DB is required}"
: "${KIRA_DB_RUNTIME_PASSWORD:?KIRA_DB_RUNTIME_PASSWORD is required}"

psql --set ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  --set runtime_password="$KIRA_DB_RUNTIME_PASSWORD" \
  --set db_name="$POSTGRES_DB" \
  --set migrator_user="$POSTGRES_USER" <<'SQL'
SELECT format('CREATE ROLE kira_runtime LOGIN PASSWORD %L', :'runtime_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'kira_runtime') \gexec

REVOKE CREATE ON SCHEMA public FROM PUBLIC;

SELECT format('GRANT CONNECT ON DATABASE %I TO kira_runtime', :'db_name') \gexec
GRANT USAGE ON SCHEMA public TO kira_runtime;

SELECT format(
  'ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO kira_runtime',
  :'migrator_user'
) \gexec
SELECT format(
  'ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT USAGE, SELECT, UPDATE ON SEQUENCES TO kira_runtime',
  :'migrator_user'
) \gexec
SELECT format(
  'ALTER DEFAULT PRIVILEGES FOR ROLE %I IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO kira_runtime',
  :'migrator_user'
) \gexec
SQL

