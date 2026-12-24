#!/bin/bash
# Se ejecuta una sola vez, al crear el volumen de PostgreSQL. Dos roles: el migrador es propietario del esquema;
# la aplicación no, y por eso no puede saltarse el aislamiento entre tenants.
set -euo pipefail
: "${DB_PASSWORD:?}" "${DB_MIGRATOR_PASSWORD:?}"
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" -v app="$DB_PASSWORD" -v migrator="$DB_MIGRATOR_PASSWORD" <<'SQL'
CREATE ROLE stuvcx_migrator LOGIN PASSWORD :'migrator';
CREATE ROLE stuvcx_app LOGIN PASSWORD :'app';
CREATE DATABASE stuvcx OWNER stuvcx_migrator;
REVOKE ALL ON DATABASE stuvcx FROM PUBLIC;
GRANT CONNECT ON DATABASE stuvcx TO stuvcx_app;
\connect stuvcx
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT ALL ON SCHEMA public TO stuvcx_migrator;
ALTER ROLE stuvcx_app SET statement_timeout = '10s';
ALTER ROLE stuvcx_app SET idle_in_transaction_session_timeout = '30s';
ALTER ROLE stuvcx_app SET lock_timeout = '5s';
SQL
