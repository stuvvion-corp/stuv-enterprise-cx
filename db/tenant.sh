#!/usr/bin/env bash
# Copia un espacio completo de una base de CX a otra: a una dedicada, o a la de otra instalación. Guía: docs/escala.md.
#
#   tenant.sh create BASE           crea una base vacía para un espacio, con los dos roles (DB_PASSWORD y DB_MIGRATOR_PASSWORD)
#   tenant.sh export ESPACIO        escribe el espacio en la salida, desde FROM
#   tenant.sh import                lo lee de la entrada y lo guarda en TO
#   tenant.sh move ESPACIO          cierra el espacio en FROM, lo copia a TO, lo comprueba y lo da por mudado
#   tenant.sh reopen ESPACIO        vuelve a abrirlo en FROM (si la mudanza falló, o para volver atrás antes de usar la nueva)
#
# FROM y TO son las órdenes que abren psql en cada base con un rol superusuario, por ejemplo:
#   FROM="docker exec -i cx-postgres psql -U postgres -d stuvcx"  TO="psql -h otra -U postgres -d stuvcx_banco"
# Lo exportado contiene datos personales sin cifrar y se ejecuta como SQL al importarlo: trátalo como una copia de seguridad.
set -euo pipefail

die() { echo "tenant.sh: $*" >&2; exit 1; }
sql() { local -a c; read -ra c <<< "$1"; shift; "${c[@]}" -XqAt -v ON_ERROR_STOP=1 "$@"; }
tenant() { [[ "${1:-}" =~ ^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$ ]] || die "falta el UUID del espacio"; echo "$1"; }

# La misma huella de migraciones en las dos bases, o las columnas podrían no coincidir.
SCHEMA="SELECT md5(string_agg(version || ':' || checksum, ',' ORDER BY version)) FROM flyway_schema_history WHERE success AND version IS NOT NULL"

# Registros que llenan las migraciones, iguales en todas las bases: no son de ningún espacio.
GLOBAL="'flyway_schema_history','privacy_table','retention_table'"

export_tenant() {
  local t orphan; t=$(tenant "${1:-}")
  orphan=$(sql "$FROM" -c "SELECT string_agg(c.relname, ', ') FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname NOT IN ('tenant',$GLOBAL)
    AND NOT EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = c.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped)")
  [ -z "$orphan" ] || die "hay tablas que no dicen de qué espacio es cada fila: $orphan"
  [ "$(sql "$FROM" -c "SELECT count(*) FROM tenant WHERE id = '$t'")" = 1 ] || die "ese espacio no está en la base de origen"
  local schema tables table key columns
  schema=$(sql "$FROM" -c "$SCHEMA")
  tables=$(sql "$FROM" -c "SELECT quote_ident(c.relname), CASE c.relname WHEN 'tenant' THEN 'id' ELSE 'tenant_id' END, string_agg(quote_ident(a.attname), ', ' ORDER BY a.attnum)
    FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped AND a.attgenerated = ''
    WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' AND c.relname NOT IN ('tenant_closure',$GLOBAL) GROUP BY c.relname ORDER BY c.relname")
  # Una sola transacción de lectura: todas las tablas se copian como estaban en el mismo instante. Cada orden escribe un trozo del guion que leerá «import».
  { echo "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;"
    echo "SELECT \$q\$SELECT pg_temp.begin_import('$schema');\$q\$;"
    while IFS='|' read -r table key columns; do
      echo "SELECT \$q\$COPY $table ($columns) FROM stdin;\$q\$;"
      echo "COPY (SELECT $columns FROM $table WHERE $key = '$t') TO STDOUT;"
      echo "\\qecho '\\\\.'"
      echo "SELECT format('SELECT pg_temp.check_import(%L, %s);', '$table', count(*)) FROM $table WHERE $key = '$t';"
    done <<< "$tables"
    echo "SELECT 'SELECT pg_temp.end_import();';"
    echo "COMMIT;"; } | sql "$FROM"
}

import_tenant() {
  { cat <<SQL
BEGIN;
-- Sin disparadores ni claves foráneas mientras se copia: las tablas van en orden alfabético y la historia es de solo inserción. Al final se comprueban todas.
SET LOCAL session_replication_role = replica;
SET LOCAL statement_timeout = 0;
CREATE FUNCTION pg_temp.begin_import(schema text) RETURNS void LANGUAGE plpgsql AS \$\$ BEGIN
    IF ($SCHEMA) IS DISTINCT FROM schema THEN RAISE EXCEPTION 'las dos bases no tienen la misma versión de CX'; END IF;
    IF EXISTS (SELECT 1 FROM public.tenant) THEN RAISE EXCEPTION 'la base de destino ya tiene un espacio: tiene que estar vacía'; END IF;
END \$\$;
CREATE FUNCTION pg_temp.check_import(name text, expected bigint) RETURNS void LANGUAGE plpgsql AS \$\$ DECLARE found bigint; BEGIN
    EXECUTE 'SELECT count(*) FROM public.' || name INTO found;
    IF found <> expected THEN RAISE EXCEPTION '%: se esperaban % filas y hay %', name, expected, found; END IF;
END \$\$;
CREATE FUNCTION pg_temp.end_import() RETURNS void LANGUAGE plpgsql AS \$\$ DECLARE r record; bad boolean; BEGIN
    FOR r IN SELECT c.oid::regclass AS name, a.attname FROM pg_class c JOIN pg_attribute a ON a.attrelid = c.oid AND a.attidentity <> '' WHERE c.relnamespace = 'public'::regnamespace AND c.relkind = 'r' LOOP
        EXECUTE format('SELECT setval(pg_get_serial_sequence(%L, %L), coalesce(max(%I), 0) + 1, false) FROM %s', r.name, r.attname, r.attname, r.name);
    END LOOP;
    FOR r IN SELECT k.conname, k.conrelid::regclass AS child, k.confrelid::regclass AS parent,
            (SELECT string_agg(format('c.%I = p.%I', ca.attname, pa.attname), ' AND ') FROM unnest(k.conkey, k.confkey) AS x(c, p) JOIN pg_attribute ca ON ca.attrelid = k.conrelid AND ca.attnum = x.c JOIN pg_attribute pa ON pa.attrelid = k.confrelid AND pa.attnum = x.p) AS matches,
            (SELECT string_agg(format('c.%I IS NOT NULL', ca.attname), ' AND ') FROM unnest(k.conkey) AS x(c) JOIN pg_attribute ca ON ca.attrelid = k.conrelid AND ca.attnum = x.c) AS filled
        FROM pg_constraint k WHERE k.contype = 'f' AND k.connamespace = 'public'::regnamespace LOOP
        EXECUTE format('SELECT EXISTS (SELECT 1 FROM %s c WHERE %s AND NOT EXISTS (SELECT 1 FROM %s p WHERE %s))', r.child, r.filled, r.parent, r.matches) INTO bad;
        IF bad THEN RAISE EXCEPTION '% (%): hay filas que se refieren a otras que no llegaron', r.child, r.conname; END IF;
    END LOOP;
    PERFORM set_config('cx.imported', 'true', true);
END \$\$;
CREATE FUNCTION pg_temp.finish() RETURNS void LANGUAGE plpgsql AS \$\$ BEGIN
    IF current_setting('cx.imported', true) IS DISTINCT FROM 'true' THEN RAISE EXCEPTION 'la copia está incompleta'; END IF;
END \$\$;
SQL
    cat
    echo "SELECT pg_temp.finish();"
    echo "COMMIT;"; } | sql "$TO" -o /dev/null
}

close_tenant() {
  sql "$FROM" -c "INSERT INTO tenant_closure (tenant_id, reason) VALUES ('$1', '$2') ON CONFLICT (tenant_id) DO UPDATE SET reason = excluded.reason, since = clock_timestamp()"
}

case "${1:-}" in
  create)
    [[ "${2:-}" =~ ^[a-z][a-z0-9_]{0,40}$ ]] || die "nombre de base no válido"
    : "${TO:?}" "${DB_PASSWORD:?}" "${DB_MIGRATOR_PASSWORD:?}"
    # Las contraseñas van por la entrada, no en la orden: así no se ven en la lista de procesos.
    { printf '%s\n' "\\set db '$2'" "\\set app '${DB_PASSWORD//\'/\'\'}'" "\\set migrator '${DB_MIGRATOR_PASSWORD//\'/\'\'}'"; cat <<'SQL'
SELECT 'CREATE ROLE stuvcx_migrator LOGIN' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'stuvcx_migrator') \gexec
SELECT 'CREATE ROLE stuvcx_app LOGIN' WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'stuvcx_app') \gexec
ALTER ROLE stuvcx_migrator PASSWORD :'migrator';
ALTER ROLE stuvcx_app PASSWORD :'app';
ALTER ROLE stuvcx_app SET statement_timeout = '10s';
ALTER ROLE stuvcx_app SET idle_in_transaction_session_timeout = '30s';
ALTER ROLE stuvcx_app SET lock_timeout = '5s';
CREATE DATABASE :"db" OWNER stuvcx_migrator;
REVOKE ALL ON DATABASE :"db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"db" TO stuvcx_app;
\connect :"db"
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT ALL ON SCHEMA public TO stuvcx_migrator;
SQL
    } | sql "$TO"
    echo "Base $2 creada." >&2;;
  export) : "${FROM:?}"; export_tenant "${2:-}";;
  import) : "${TO:?}"; import_tenant; echo "Espacio importado y comprobado." >&2;;
  reopen) : "${FROM:?}"; t=$(tenant "${2:-}"); sql "$FROM" -c "DELETE FROM tenant_closure WHERE tenant_id = '$t'"; echo "Espacio abierto de nuevo en el origen." >&2;;
  move)
    : "${FROM:?}" "${TO:?}"; t=$(tenant "${2:-}")
    [ "$(sql "$TO" -c "SELECT ($SCHEMA) = '$(sql "$FROM" -c "$SCHEMA")' AND NOT EXISTS (SELECT 1 FROM tenant)")" = t ] || die "la base de destino tiene que estar vacía y con la misma versión de CX"
    trap 'echo "La mudanza no terminó. Los datos siguen en el origen: ábrelo de nuevo con «tenant.sh reopen $t»." >&2' ERR
    echo "1/4 Cerrar el espacio" >&2; close_tenant "$t" MOVING; cut=$(sql "$FROM" -c "SELECT clock_timestamp()")
    echo "2/4 Esperar a lo que estaba en curso" >&2
    for i in $(seq 60); do
      [ "$(sql "$FROM" -c "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND usename = 'stuvcx_app' AND xact_start <= '$cut'")" = 0 ] && break
      [ "$i" -lt 60 ] || { echo "Hay transacciones que no terminan." >&2; false; }
      sleep 1
    done
    echo "3/4 Copiar y comprobar" >&2; export_tenant "$t" | import_tenant
    echo "4/4 Dar el espacio por mudado" >&2; close_tenant "$t" MOVED
    trap - ERR
    echo "Listo. CX empieza a usar la base nueva en unos segundos." >&2;;
  *) sed -n '2,14p' "$0"; exit 1;;
esac
