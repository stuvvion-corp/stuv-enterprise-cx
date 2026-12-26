#!/usr/bin/env bash
# Instala CX como en un servidor propio y recorre su vida: MVP, copia, comprobación, restauración, actualización, actualización fallida,
# cambio de contraseñas y recuperación desde cero. Borra lo que crea.
#
#   onpremise/test/run.sh IMAGEN_DE_CX     necesita Docker, Java y los puertos 18080, 18443 y 8099 (o MANAGEMENT_PORT) libres
#
# Management y la aplicación web son simulados. No prueba el nodo de voz.
set -Eeuo pipefail
port=${MANAGEMENT_PORT:-8099}
cd "$(dirname "$0")/../.."
image=${1:?falta la imagen de CX}
[ -z "$(docker ps -aq --filter label=com.docker.compose.project=stuv-cx)" ] || { echo "Ya hay una instalación de CX en este equipo: no se toca." >&2; exit 1; }
[ -z "$(docker volume ls -q --filter label=com.docker.compose.project=stuv-cx)" ] || { echo "Quedan datos de una instalación de CX: no se tocan." >&2; exit 1; }

work=$(mktemp -d); export CX_HOME=$work/home CX_MIN_DISK_GB=5 CX_START_TIMEOUT=180
organization=$(cat /proc/sys/kernel/random/uuid); management=''
wipe() { docker compose -p stuv-cx down -v --timeout 5 > /dev/null 2>&1 || true; }
finish() {
  local code=$?
  [ "$code" = 0 ] || docker compose -p stuv-cx logs --tail 400 --no-color || true
  [ -z "$management" ] || kill "$management" 2>/dev/null || true
  wipe; rm -rf "${work:?}"; exit "$code"
}
trap finish EXIT
step() { echo; echo "== $* ($(date +%T))"; }
fail() { echo "FALLA: $*" >&2; exit 1; }
cx() { "$work/packages/stuv-cx-$1-$arch/cx.sh" "${@:2}"; }
sql() { docker exec stuv-cx-postgres-1 psql -XqAt -U postgres -d stuvcx -c "$1"; }
data() { sql "SELECT (SELECT count(*) FROM customer), (SELECT count(*) FROM audit_event), (SELECT string_agg(name, ',') FROM tenant)"; }
files() { docker run --rm -v stuv-cx_files:/data:ro postgres:17-alpine sh -c 'cd /data && find . -type f ! -path "./spool/*" -exec sha256sum {} + | sort'; }
same() { [ "$2" = "$3" ] || fail "$1: antes «$2», ahora «$3»"; echo "  ✓ $1"; }

step "Paquetes"
arch=$(docker version --format '{{.Server.Arch}}')
mkdir "$work/web" "$work/packages"
cat > "$work/web/Dockerfile" <<'D'
FROM nginx:1.28-alpine
ARG HEALTHY=true
RUN printf 'server { listen 8080; root /usr/share/nginx/html; }' > /etc/nginx/conf.d/default.conf && echo 'globalThis.STUV_CX_CONFIG = {};' > /usr/share/nginx/html/config.js && chown -R nginx /var/cache/nginx /run
USER nginx
HEALTHCHECK --interval=2s --retries=3 CMD $HEALTHY
ENV HEALTHY=$HEALTHY
D
docker build -q -t cx-test-web:good "$work/web"; docker build -q --build-arg HEALTHY=false -t cx-test-web:bad "$work/web"
onpremise/package.sh 1.0.0 --client cx-test-web:good --cx "$image" --out "$work/packages" &
onpremise/package.sh 1.0.1 --client cx-test-web:good --cx "$image" --out "$work/packages" &
onpremise/package.sh 1.0.2 --client cx-test-web:bad --cx "$image" --out "$work/packages" &
wait -n; wait -n; wait -n
for version in 1.0.0 1.0.1 1.0.2; do (cd "$work/packages" && sha256sum --quiet -c "stuv-cx-$version-$arch.tar.sha256" && tar -xf "stuv-cx-$version-$arch.tar" && rm "stuv-cx-$version-$arch.tar"); done

step "Preparar"
mkdir "$work/management" && mkdir "$work/management/.well-known" && echo '{"keys":[]}' > "$work/management/.well-known/jwks.json"
python3 -m http.server "$port" --directory "$work/management" > /dev/null 2>&1 & management=$!
cx 1.0.0 init --host cx.ejemplo.test --management "http://host.docker.internal:$port" --organization "$organization"
sed -i 's/^CX_HTTP_PORT=.*/CX_HTTP_PORT=18080/; s/^CX_HTTPS_PORT=.*/CX_HTTPS_PORT=18443/; s/^CX_WEB_REPLICAS=.*/CX_WEB_REPLICAS=2/' "$CX_HOME/config/server.env"
if cx 1.0.0 check; then fail "check debía avisar de que falta el certificado"; fi
openssl req -x509 -newkey rsa:2048 -nodes -days 90 -subj /CN=cx.ejemplo.test -addext subjectAltName=DNS:cx.ejemplo.test -keyout "$CX_HOME/config/tls/key.pem" -out "$CX_HOME/config/tls/cert.pem" 2> /dev/null

step "Instalar con dos réplicas"
cx 1.0.0 install
same "/internal y /actuator no se publican" "404 404" "$(for route in internal/telephony/directory actuator/prometheus; do curl -sk -o /dev/null -w '%{http_code} ' "https://127.0.0.1:18443/$route"; done | xargs)"
kill "$management"; wait "$management" 2>/dev/null || true; management=''

step "Recorrer el MVP"
./gradlew -q ${GRADLE_ARGS:-} mvpFlow -Purl=https://localhost:18443 -Porganization="$organization" -PmanagementPort="$port"
python3 -m http.server "$port" --directory "$work/management" > /dev/null 2>&1 & management=$!
docker exec stuv-cx-worker-1 sh -c 'echo contenido > /data/attachments/prueba'
before=$(data); stored=$(files); echo "  $before"

step "Copia"
cx 1.0.0 backup; backup=$(find "$CX_HOME/backups" -name 'cx-*Z.tar.enc'); cx 1.0.0 verify-backup "$backup"
cp "$backup" "$work/altered.enc"; cp "$backup.mac" "$work/altered.enc.mac"; printf x | dd of="$work/altered.enc" bs=1 seek=5000 conv=notrunc status=none
if cx 1.0.0 verify-backup "$work/altered.enc"; then fail "aceptó una copia alterada"; fi
cx 1.0.0 status

step "Restaurar encima"
sql "UPDATE tenant SET name = 'Cambiado'"; docker exec stuv-cx-worker-1 rm /data/attachments/prueba
cx 1.0.0 restore "$backup" < /dev/null
same "datos" "$before" "$(data)"; same "archivos" "$stored" "$(files)"

step "Actualizar"
cx 1.0.1 update; same "versión" 1.0.1 "$(cat "$CX_HOME/current/VERSION")"; same "datos" "$before" "$(data)"

step "Actualización que falla"
if CX_START_TIMEOUT=60 cx 1.0.2 update; then fail "la 1.0.2 no debía quedar instalada"; fi
same "versión" 1.0.1 "$(cat "$CX_HOME/current/VERSION")"; same "datos" "$before" "$(data)"; cx 1.0.1 status

step "Cambiar contraseñas"
old=$(grep ^DB_PASSWORD= "$CX_HOME/config/cx.env"); cx 1.0.1 rotate
[ "$old" != "$(grep ^DB_PASSWORD= "$CX_HOME/config/cx.env")" ] || fail "no cambió"
cx 1.0.1 status

step "Diagnóstico sin claves"
cx 1.0.1 diagnostics; mkdir "$work/diagnostics"; tar -C "$work/diagnostics" -xzf "$CX_HOME"/diagnostico-*.tar.gz
sed -nE 's/^[A-Z_0-9]*(PASSWORD|KEY)=(.{8,})$/\2/p' "$CX_HOME"/config/*.env > "$work/secrets"
[ -s "$work/secrets" ] || fail "no se encontraron claves que buscar"
if grep -rqFf "$work/secrets" "$work/diagnostics"; then fail "el diagnóstico lleva una clave"; fi; echo "  ✓ sin claves"

step "Recuperar en un servidor vacío"
cx 1.0.1 backup; latest=$(find "$CX_HOME/backups" -name 'cx-*Z.tar.enc' | sort | tail -1)
mkdir "$work/safe"; cp "$latest" "$latest.mac" "$CX_HOME/config/backup.key" "$work/safe/"
wipe; rm -rf "${CX_HOME:?}"
cx 1.0.1 restore "$work/safe/$(basename "$latest")" --key "$work/safe/backup.key" < /dev/null
same "datos" "$before" "$(data)"; same "archivos" "$stored" "$(files)"

step "Todo correcto"
