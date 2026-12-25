#!/usr/bin/env bash
# STUV Enterprise CX en un servidor propio. Guía: LEEME.md.
#
#   cx.sh init --host DIRECCIÓN --management URL --organization UUID [--management-public URL]
#                               prepara la configuración y genera las claves
#   cx.sh check                 comprueba el servidor antes de instalar o actualizar
#   cx.sh install               carga las imágenes y arranca CX
#   cx.sh status                qué funciona, qué versión, espacio en disco, última copia y certificado
#   cx.sh backup                copia cifrada de la base, los archivos y la configuración
#   cx.sh verify-backup ARCHIVO restaura la copia en una base desechable y la comprueba, sin tocar CX
#   cx.sh restore ARCHIVO [--key CLAVE]
#                               vuelve a esa copia. Reemplaza los datos actuales
#   cx.sh update                pasa a la versión de este paquete; si no arranca, vuelve a la anterior con sus datos
#   cx.sh rotate                cambia las contraseñas internas
#   cx.sh diagnostics           reúne registros y estado para soporte, sin claves
#   cx.sh compose …             docker compose con la configuración de esta instalación
#
# CX_HOME (/opt/stuv-cx) guarda la configuración, las copias y las versiones instaladas.
set -Eeuo pipefail
shopt -s inherit_errexit
umask 077

HERE=$(cd "$(dirname "$(readlink -f "$0")")" && pwd)
export CX_HOME=${CX_HOME:-/opt/stuv-cx}
CONFIG=$CX_HOME/config BACKUPS=$CX_HOME/backups RELEASES=$CX_HOME/releases CURRENT=$CX_HOME/current
APPS=(web calls worker client proxy)

say() { echo "$*" >&2; }
die() { say "cx.sh: $*"; exit 1; }
secret() { openssl rand -hex 24; }
# Se leen como texto: nada de lo que haya en la configuración se ejecuta.
get() { sed -n "s/^$2=//p" "$CONFIG/$1.env" | tail -1; }
version_of() { cat "$1/VERSION"; }
installed() { [ -e "$CURRENT/VERSION" ] || die "CX no está instalado en $CX_HOME."; }
configured() { [ -f "$CONFIG/cx.env" ] && [ -f "$CONFIG/server.env" ] || die "falta la configuración: empieza con «cx.sh init»."; }
has_voice() { [ "$(get server CX_VOICE)" = true ]; }

compose() { # con la versión instalada, o la de RELEASE
  local release=${RELEASE:-$CURRENT} files
  files=(-f "$release/compose.yaml")
  ! has_voice || files+=(-f "$release/compose.voice.yaml")
  [ ! -f "$CONFIG/compose.override.yaml" ] || files+=(-f "$CONFIG/compose.override.yaml")
  COMPOSE_PROGRESS=quiet CX_VERSION=$(version_of "$release") CX_CLIENT_VERSION=$(cat "$release/CLIENT_VERSION") \
    docker compose --env-file "$CONFIG/server.env" --env-file "$CONFIG/cx.env" "${files[@]}" "$@"
}
stop_apps() { if has_voice; then compose stop "${APPS[@]}" voice >&2; else compose stop "${APPS[@]}" >&2; fi; }
psql_in() { compose exec -T postgres psql -XqAt -v ON_ERROR_STOP=1 -U postgres "$@"; }
lock() { mkdir -p "$CX_HOME"; exec 9> "$CX_HOME/.lock"; flock -n 9 || die "hay otra operación en marcha."; }

# ---- preparar ----
init() {
  local host='' management='' public='' organization=''
  while [ $# -gt 1 ]; do case "$1" in
    --host) host=$2;; --management) management=${2%/};; --management-public) public=${2%/};; --organization) organization=$2;; *) die "no conozco «$1»";; esac; shift 2; done
  [[ "$host" =~ ^[a-z0-9.-]+$ ]] || die "--host: la dirección con la que entrarán las personas, por ejemplo cx.empresa.ec"
  [[ "$management" =~ ^https?://[A-Za-z0-9.:/_-]+$ ]] || die "--management: la dirección de STUVVION Management, donde cada persona inicia sesión"
  [[ "$organization" =~ ^[0-9a-fA-F-]{36}(,[0-9a-fA-F-]{36})*$ ]] || die "--organization: el UUID de la organización en Management"
  [ ! -e "$CONFIG/cx.env" ] || die "ya hay una configuración en $CONFIG. No se reemplaza."
  mkdir -p "$CONFIG/tls" "$CONFIG/proxy.d" "$BACKUPS" "$RELEASES"
  chmod 755 "$CX_HOME" "$CONFIG" "$CONFIG/proxy.d"
  cat > "$CONFIG/server.env" <<ENV
# El servidor. Lo lee solo cx.sh: la contraseña de administración de PostgreSQL no llega a la aplicación.
CX_HOST=$host
CX_HTTP_PORT=80
CX_HTTPS_PORT=443
MANAGEMENT_PUBLIC_URL=${public:-$management}
POSTGRES_PASSWORD=$(secret)
# Procesos que atienden a las personas. Cada uno abre hasta DB_POOL_MAX conexiones.
CX_WEB_REPLICAS=1
# Memoria de cada parte. LEEME.md explica cómo repartirla.
CX_DB_MEMORY=2g
CX_DB_SHARED_BUFFERS=512MB
CX_WEB_MEMORY=1g
CX_CALLS_MEMORY=768m
CX_WORKER_MEMORY=1536m
# Copias que se conservan en este servidor, y programa que lleva cada una fuera (recibe su ruta).
CX_BACKUP_KEEP=14
CX_BACKUP_HOOK=
# Nodo de voz en este servidor: true, y sus direcciones privada y pública.
CX_VOICE=false
CX_PRIVATE_IP=
CX_PUBLIC_IP=
ENV
  cat > "$CONFIG/cx.env" <<ENV
# La aplicación. Todas las opciones están en OPCIONES.properties, junto a cx.sh.
DB_PASSWORD=$(secret)
DB_MIGRATOR_PASSWORD=$(secret)
DB_POOL_MAX=10
MANAGEMENT_API_URL=$management
MANAGEMENT_JWKS_URI=$management/.well-known/jwks.json
CX_ALLOWED_ORGANIZATIONS=$organization
METRICS_PASSWORD=$(secret)
# Cifra las contraseñas de carriers, canales y buzones. Si se pierde, hay que volver a escribirlas todas. No la cambia «rotate».
CX_TELEPHONY_KEY=$(openssl rand -base64 32)
CX_TELEPHONY_ESL_PASSWORD=$(secret)
CX_TELEPHONY_NODE_KEY=$(secret)
CX_TELEPHONY_NODES=
CX_APP_URL=https://$host
CX_MAIL_HOST=
CX_MAIL_FROM=
ENV
  secret > "$CONFIG/backup.key"
  say "Configuración creada en $CONFIG."
  say "1. Pon el certificado en $CONFIG/tls/cert.pem (con su cadena) y su clave en $CONFIG/tls/key.pem."
  say "2. Guarda FUERA de este servidor $CONFIG/backup.key. Sin ella no se puede abrir ninguna copia."
  say "3. En Management, permite el origen https://$host."
  say "4. Sigue con «cx.sh check» y «cx.sh install»."
}

# ---- comprobar ----
PROBLEMS=0
ok() { say "  ✓ $*"; }
warn() { say "  ! $*"; }
bad() { say "  ✗ $*"; PROBLEMS=$((PROBLEMS + 1)); }
at_least() { [ "$(printf '%s\n%s\n' "$2" "$1" | sort -V | head -1)" = "$2" ]; }

certificate() {
  local cert=$CONFIG/tls/cert.pem key=$CONFIG/tls/key.pem host; host=$(get server CX_HOST)
  [ -f "$cert" ] && [ -f "$key" ] || { bad "faltan $cert y $key"; return 0; }
  [ "$(openssl x509 -in "$cert" -noout -pubkey 2>/dev/null)" = "$(openssl pkey -in "$key" -pubout 2>/dev/null)" ] || { bad "la clave no es la del certificado"; return 0; }
  [[ "$(openssl x509 -in "$cert" -noout -checkhost "$host")" == *"does match"* ]] || { bad "el certificado no es para $host"; return 0; }
  openssl x509 -in "$cert" -noout -checkend 0 > /dev/null || { bad "el certificado ya venció"; return 0; }
  if openssl x509 -in "$cert" -noout -checkend 1814400 > /dev/null; then ok "certificado de $host válido hasta $(openssl x509 -in "$cert" -noout -enddate | cut -d= -f2)"; else warn "el certificado vence en menos de 3 semanas"; fi
}

check() {
  configured; PROBLEMS=0
  local docker compose_version arch memory disk port name
  say "Servidor"
  docker=$(docker version --format '{{.Server.Version}}' 2>/dev/null) || die "Docker no responde. ¿Está en marcha y tienes permiso?"
  if at_least "$docker" 26.0.0; then ok "Docker $docker"; else bad "Docker $docker: hace falta 26 o posterior"; fi
  compose_version=$(docker compose version --short 2>/dev/null || echo 0)
  if at_least "${compose_version#v}" 2.24.4; then ok "Docker Compose $compose_version"; else bad "Docker Compose $compose_version: hace falta 2.24.4 o posterior"; fi
  arch=$(docker version --format '{{.Server.Arch}}')
  if [ "$arch" = "$(cat "$HERE/ARCH")" ]; then ok "procesador $arch"; else bad "este paquete es para $(cat "$HERE/ARCH") y el servidor es $arch"; fi
  memory=$(awk '/MemTotal/ {print int($2 / 1048576 + 0.5)}' /proc/meminfo)
  if [ "$memory" -ge 8 ]; then ok "$memory GB de memoria"; elif [ "$memory" -ge 6 ]; then warn "$memory GB de memoria: ajusta el reparto en server.env"; else bad "$memory GB de memoria: hacen falta 6, mejor 8"; fi
  disk=$(df -Pk "$CX_HOME" | awk 'NR == 2 {print int($4 / 1048576)}')
  if [ "$disk" -ge "${CX_MIN_DISK_GB:-20}" ]; then ok "$disk GB libres en $CX_HOME"; else bad "$disk GB libres en $CX_HOME: hacen falta ${CX_MIN_DISK_GB:-20}"; fi
  [ -e "$CURRENT" ] || for port in "$(get server CX_HTTP_PORT)" "$(get server CX_HTTPS_PORT)"; do
    if (exec 3<> "/dev/tcp/127.0.0.1/$port") 2> /dev/null; then bad "el puerto $port ya está en uso"; else ok "puerto $port libre"; fi
  done
  say "Configuración"
  certificate
  if curl -fsS --noproxy '*' --max-time 10 -o /dev/null "$(get cx MANAGEMENT_JWKS_URI | sed 's/host\.docker\.internal/127.0.0.1/')"; then ok "Management responde"; else bad "Management no responde en $(get cx MANAGEMENT_JWKS_URI): sin él nadie puede entrar"; fi
  ! has_voice || for name in CX_PRIVATE_IP CX_PUBLIC_IP; do [ -n "$(get server $name)" ] || bad "falta $name en server.env"; done
  say "Paquete"
  # Lo ya instalado no guarda las imágenes: están en Docker.
  [ ! -d "$HERE/images" ] || if (cd "$HERE" && sha256sum --quiet --strict -c SHA256SUMS >&2); then ok "paquete $(version_of "$HERE") completo"; else bad "el paquete está incompleto, dañado o cambiado"; fi
  [ "$PROBLEMS" = 0 ] || die "falta resolver lo marcado con ✗ ($PROBLEMS)."
  say "Todo listo."
}

# ---- instalar y actualizar ----
load_images() { local image; for image in "$1"/images/*.tar.gz; do say "Cargando $(basename "$image" .tar.gz)"; docker load -q -i "$image" >&2; done; }

keep_release() { # deja el paquete en releases/ y escribe su ruta
  local target; target=$RELEASES/$(version_of "$HERE")
  if [ "$HERE" != "$target" ]; then
    mkdir -p "$RELEASES"
    local fresh; fresh=$(mktemp -d "$RELEASES/.new.XXXXXX")
    # Las imágenes ya quedan en Docker.
    tar -C "$HERE" --exclude=./images -cf - . | tar -C "$fresh" -xf -
    chmod -R a+rX "$fresh"
    rm -rf "${target:?}"; mv "$fresh" "$target"
  fi
  echo "$target"
}

point_to() { ln -sfn "$1" "$CURRENT.new"; mv -T "$CURRENT.new" "$CURRENT"; }

start() { # arranca RELEASE y espera a que todo responda
  # Primero uno solo: así las migraciones no compiten.
  compose up -d --wait --wait-timeout "${CX_START_TIMEOUT:-300}" worker >&2 &&
    compose up -d --wait --wait-timeout "${CX_START_TIMEOUT:-300}" --remove-orphans >&2 && answers
}

answers() { # por la misma puerta que las personas: la API pide sesión y la web está. Sin pasar por el proxy de salida que tenga el servidor
  local host port; host=$(get server CX_HOST); port=$(get server CX_HTTPS_PORT)
  [ "$(curl -sSk --noproxy '*' --max-time 10 --resolve "$host:$port:127.0.0.1" -o /dev/null -w '%{http_code}' "https://$host:$port/api/v1/me")" = 401 ] &&
    curl -fsSk --noproxy '*' --max-time 10 --resolve "$host:$port:127.0.0.1" -o /dev/null "https://$host:$port/config.js"
}

tls_permissions() { chmod 755 "$CONFIG/tls"; chmod 644 "$CONFIG/tls/cert.pem"; chmod 600 "$CONFIG/tls/key.pem"; }

install() {
  lock; [ ! -e "$CURRENT" ] || die "CX ya está instalado. Para cambiar de versión usa «update»."
  check; tls_permissions; load_images "$HERE"
  local release; release=$(keep_release)
  if RELEASE=$release start; then point_to "$release"; else
    RELEASE=$release compose ps -a >&2 || true
    die "CX no arrancó. Mira por qué con «docker compose -p stuv-cx logs», corrígelo y repite «install»: no se pierde nada."
  fi
  say "CX $(version_of "$release") funciona en https://$(get server CX_HOST). La persona propietaria de la organización entra y crea el espacio."
  say "Programa ya la copia diaria (LEEME.md) y prueba a restaurarla."
}

update() {
  installed; configured; lock
  local before after file release; before=$(readlink -f "$CURRENT"); after=$(version_of "$HERE")
  [ "$(version_of "$before")" != "$after" ] || die "ya está instalada la $after."
  at_least "$after" "$(version_of "$before")" || die "la $after es anterior a la $(version_of "$before"). Para volver atrás se restaura una copia."
  check; tls_permissions; load_images "$HERE"; release=$(keep_release)
  say "Parando CX $(version_of "$before")"
  # Con CX parado la copia es exacta: si hay que volver atrás no se pierde nada.
  stop_apps
  file=$(make_backup "antes-de-$after") || { start || true; die "no se pudo hacer la copia, así que no se actualizó."; }
  if RELEASE=$release start; then
    point_to "$release"; say "CX está en la $after. La copia anterior queda en $file."
    return
  fi
  say "La $after no arranca. Volviendo a la $(version_of "$before")."
  RELEASE=$release compose logs --tail 200 --no-color > "$CX_HOME/update-$after.log" 2>&1 || true
  RELEASE=$release stop_apps || true
  load_databases "$file"
  start || die "la versión anterior tampoco arranca. La copia está en $file y los registros en $CX_HOME/update-$after.log."
  die "se volvió a la $(version_of "$before") con sus datos. Motivo en $CX_HOME/update-$after.log."
}

# ---- copias ----
seal() { openssl enc -aes-256-cbc -pbkdf2 -iter 200000 -salt -pass "file:$1"; }
unseal() { openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -pass "file:$1"; }
# El cifrado por sí solo no avisa si alguien cambió la copia: además lleva una huella que solo se puede calcular con la clave.
mark() { local sum; sum=$(sha256sum < "$2"); { cat "$1"; echo "$sum"; cat "$1"; } | sha256sum | cut -d' ' -f1; }

# Se llama donde un fallo no detiene el guion, así que cada paso lo comprueba.
make_backup() ( # escribe la ruta de la copia
  name=$BACKUPS/cx-$(date -u +%Y%m%dT%H%M%SZ)${1:+-$1}.tar.enc
  work=$(mktemp -d "$BACKUPS/.work.XXXXXX") || exit 1
  trap 'rm -rf "${work:?}" "${name:?}.part"' EXIT
  mkdir "$work/databases" || exit 1
  databases=$(psql_in -d postgres -c "SELECT datname FROM pg_database WHERE datname ~ '^stuvcx' ORDER BY datname") || exit 1
  for database in $databases; do
    say "Copiando la base $database"
    compose exec -T postgres pg_dump -U postgres -Fc -Z 6 "$database" > "$work/databases/$database.dump" || exit 1
  done
  [ -s "$work/databases/stuvcx.dump" ] || exit 1
  version_of "$CURRENT" > "$work/VERSION" || exit 1
  cp -a "$CONFIG" "$work/config" && rm -f "$work/config/backup.key" || exit 1 # la clave no viaja dentro de lo que abre
  say "Copiando los archivos"
  compose run --rm --no-deps -T --entrypoint tar prepare -C /data --exclude=./spool -cf - . > "$work/files.tar" || exit 1
  tar -C "$work" -cf - . | seal "$CONFIG/backup.key" > "$name.part" || exit 1
  mark "$CONFIG/backup.key" "$name.part" > "$name.mac" && mv "$name.part" "$name" || exit 1
  echo "$name"
)

backup() {
  installed; configured; lock
  local file hook keep old; file=$(make_backup "") || die "no se pudo hacer la copia."
  hook=$(get server CX_BACKUP_HOOK); keep=$(get server CX_BACKUP_KEEP)
  say "Copia lista: $file ($(du -h "$file" | cut -f1))"
  # Solo se retiran las diarias: las de antes de actualizar o restaurar se borran a mano.
  find "$BACKUPS" -maxdepth 1 -name 'cx-*Z.tar.enc' | sort -r | tail -n "+$((${keep:-14} + 1))" | while read -r old; do rm -f "${old:?}" "${old:?}.mac"; done
  if [ -z "$hook" ]; then warn "la copia sigue en este servidor: configura CX_BACKUP_HOOK para llevarla fuera"; return; fi
  { "$hook" "$file" && "$hook" "$file.mac"; } || die "la copia está hecha, pero $hook no pudo llevarla fuera."
}

open_backup() { # clave, copia, carpeta
  [ -f "$2.mac" ] && [ "$(mark "$1" "$2")" = "$(cat "$2.mac")" ] || die "la copia no se puede abrir con esa clave, o está dañada."
  mkdir -p "$3"; unseal "$1" < "$2" | tar -C "$3" -xf -
}

verify_backup() (
  file=${1:-}; [ -f "$file" ] || die "indica la copia"; configured
  work=$(mktemp -d "$CX_HOME/.verify.XXXXXX"); name=cx-verify-$$
  trap 'docker rm -f "$name" > /dev/null 2>&1 || true; rm -rf "${work:?}"' EXIT
  open_backup "$CONFIG/backup.key" "$file" "$work"
  docker run -d --name "$name" --network none -e POSTGRES_PASSWORD="$(secret)" postgres:17-alpine > /dev/null
  # Al crearse arranca dos veces; solo la definitiva escucha por red.
  for _ in $(seq 60); do ! docker exec "$name" pg_isready -qh 127.0.0.1 -U postgres || break; sleep 1; done
  docker exec "$name" psql -qU postgres -c "CREATE ROLE stuvcx_migrator" -c "CREATE ROLE stuvcx_app"
  for dump in "$work"/databases/*.dump; do
    database=$(basename "$dump" .dump)
    docker exec -i "$name" pg_restore -U postgres --create --exit-on-error -d postgres < "$dump"
    summary=$(docker exec "$name" psql -qAtU postgres -d "$database" -c "SELECT format('%s espacios, %s clientes, %s registros de auditoría, %s migraciones', (SELECT count(*) FROM tenant), (SELECT count(*) FROM customer), (SELECT count(*) FROM audit_event), (SELECT count(*) FROM flyway_schema_history WHERE success))")
    ok "$database: $summary"
  done
  ok "$(tar -tf "$work/files.tar" | grep -vc '/$' || true) archivos, configuración y versión $(cat "$work/VERSION")"
  say "La copia sirve."
)

load_databases() ( # copia ya comprobada, y «files» para reponer también los archivos. CX tiene que estar parado
  work=$(mktemp -d "$CX_HOME/.restore.XXXXXX"); trap 'rm -rf "${work:?}"' EXIT
  open_backup "$CONFIG/backup.key" "$1" "$work"
  compose up -d --wait postgres >&2
  for dump in "$work"/databases/*.dump; do
    database=$(basename "$dump" .dump); say "Restaurando la base $database"
    psql_in -d postgres -c "DROP DATABASE IF EXISTS \"$database\" WITH (FORCE)"
    compose exec -T postgres pg_restore -U postgres --create --exit-on-error -d postgres < "$dump"
  done
  if [ "${2:-}" = files ]; then
    say "Restaurando los archivos"
    compose run --rm --no-deps -T --entrypoint sh prepare -c 'find /data -mindepth 1 -delete && tar -C /data -xf - && mkdir -p /data/spool && chown -R 10001:10001 /data' < "$work/files.tar"
  fi
  set_passwords
)

restore() {
  local file=${1:-} key=$CONFIG/backup.key version release saved answer
  [ -f "$file" ] || die "indica la copia"
  if [ $# -gt 1 ]; then [ "$2" = --key ] && [ $# = 3 ] || die "uso: restore ARCHIVO [--key CLAVE]"; key=$3; fi
  [ -f "$key" ] || die "falta la clave de las copias (--key)"
  lock
  WORK=$(mktemp -d "$CX_HOME/.restore.XXXXXX"); trap 'rm -rf "${WORK:?}"' EXIT
  open_backup "$key" "$file" "$WORK/copy"; cp "$key" "$WORK/key"
  version=$(cat "$WORK/copy/VERSION")
  # Los datos solo encajan con la versión que los escribió: después se actualiza.
  if [ -e "$RELEASES/$version/VERSION" ]; then release=$RELEASES/$version
  elif [ "$(version_of "$HERE")" = "$version" ]; then load_images "$HERE"; release=$(keep_release)
  else die "la copia es de la $version. Ejecuta «restore» desde el paquete de esa versión."; fi
  if [ -e "$CURRENT" ]; then
    if [ -t 0 ]; then read -rp "Se reemplazarán TODOS los datos actuales por los de esa copia. Escribe RESTAURAR para seguir: " answer; [ "$answer" = RESTAURAR ] || die "cancelado."; fi
    stop_apps
    say "Guardando antes lo que hay ahora"; saved=$(make_backup antes-de-restaurar) || die "no se pudo guardar lo actual, así que no se restauró. CX está parado: arráncalo con «cx.sh compose up -d»."
    say "Lo anterior queda en $saved"
  fi
  mkdir -p "$BACKUPS"
  [ ! -e "$CONFIG" ] || mv "$CONFIG" "$CONFIG.$(date -u +%Y%m%dT%H%M%SZ)"
  cp -a "$WORK/copy/config" "$CONFIG"; cp "$WORK/key" "$CONFIG/backup.key"; tls_permissions
  export RELEASE=$release
  load_databases "$file" files
  start || die "CX no arrancó con la copia. Mira por qué con «docker compose -p stuv-cx logs»."
  point_to "$release"; say "CX $version funciona con los datos de $(basename "$file")."
}

# ---- mantener ----
set_passwords() { # las de la configuración, aunque la base se creara con otras. Por la entrada: en la orden se verían en la lista de procesos
  printf "ALTER ROLE stuvcx_app PASSWORD '%s';\nALTER ROLE stuvcx_migrator PASSWORD '%s';\nALTER ROLE postgres PASSWORD '%s';\n" "$(get cx DB_PASSWORD)" "$(get cx DB_MIGRATOR_PASSWORD)" "$(get server POSTGRES_PASSWORD)" | psql_in -d postgres
}

rotate() {
  installed; configured; lock
  local name; cp -a "$CONFIG/cx.env" "$CONFIG/cx.env.previous"; cp -a "$CONFIG/server.env" "$CONFIG/server.env.previous"
  for name in DB_PASSWORD DB_MIGRATOR_PASSWORD METRICS_PASSWORD CX_TELEPHONY_ESL_PASSWORD CX_TELEPHONY_NODE_KEY; do sed -i "s|^$name=.*|$name=$(secret)|" "$CONFIG/cx.env"; done
  sed -i "s|^POSTGRES_PASSWORD=.*|POSTGRES_PASSWORD=$(secret)|" "$CONFIG/server.env"
  set_passwords
  if start; then rm -f "${CONFIG:?}/cx.env.previous" "${CONFIG:?}/server.env.previous"; say "Contraseñas cambiadas. CX se reinició con ellas."; return; fi
  mv "$CONFIG/cx.env.previous" "$CONFIG/cx.env"; mv "$CONFIG/server.env.previous" "$CONFIG/server.env"; set_passwords; start || true
  die "CX no arrancó con las contraseñas nuevas: se dejaron las anteriores."
}

status() {
  installed; configured; PROBLEMS=0
  local service state age newest used dead late expected; expected=(postgres "${APPS[@]}"); ! has_voice || expected+=(voice)
  say "CX $(version_of "$CURRENT") en https://$(get server CX_HOST)"
  for service in "${expected[@]}"; do
    state=$(compose ps -a --format '{{.Status}}' "$service" | paste -sd, -)
    case "$state" in ''|*unhealthy*|*Exited*|*Restarting*|*Created*) bad "$service: ${state:-no está en marcha}";; *) ok "$service: $state";; esac
  done
  if answers 2>/dev/null; then ok "responde a las personas"; else bad "no responde por la dirección pública"; fi
  if state=$(psql_in -d stuvcx -c "SELECT format('base de datos: %s, %s de %s conexiones', pg_size_pretty(pg_database_size('stuvcx')), (SELECT count(*) FROM pg_stat_activity WHERE backend_type = 'client backend'), current_setting('max_connections'))" 2>/dev/null); then
    ok "$state"
    dead=$(psql_in -d stuvcx -c "SELECT count(*) FROM outbox_event WHERE status = 'DEAD'"); late=$(psql_in -d stuvcx -c "SELECT count(*) FROM outbox_event WHERE status = 'PENDING' AND next_attempt_at < now() - interval '5 minutes'")
    [ "$dead" = 0 ] || warn "$dead eventos agotaron sus reintentos: revísalos en Auditoría"
    if [ "$late" = 0 ]; then ok "trabajo de segundo plano al día"; else bad "$late eventos llevan más de 5 minutos esperando"; fi
  else bad "la base de datos no responde"; fi
  used=$(df -Pk "$CX_HOME" | awk 'NR == 2 {sub("%", "", $5); print $5}')
  if [ "$used" -lt 70 ]; then ok "disco al $used %"; elif [ "$used" -lt 85 ]; then warn "disco al $used %"; else bad "disco al $used %"; fi
  newest=$(find "$BACKUPS" -maxdepth 1 -name 'cx-*.tar.enc' -printf '%T@\n' | sort -rn | head -1)
  if [ -z "$newest" ]; then bad "no hay ninguna copia"; else
    age=$((($(date +%s) - ${newest%.*}) / 3600)); if [ "$age" -le 26 ]; then ok "última copia hace $age h"; else bad "última copia hace $age h"; fi
  fi
  certificate
  [ "$PROBLEMS" = 0 ]
}

diagnostics() (
  installed; configured
  work=$(mktemp -d); trap 'rm -rf "${work:?}"' EXIT; file=$CX_HOME/diagnostico-$(date -u +%Y%m%dT%H%M%SZ).tar.gz
  (status) > "$work/estado.txt" 2>&1 || true
  { version_of "$CURRENT"; docker version; docker compose version; uname -a; free -m; df -h; docker stats --no-stream; } > "$work/servidor.txt" 2>&1 || true
  compose logs --since 24h --no-color --timestamps > "$work/registros.txt" 2>&1 || true
  # De la configuración, solo qué opciones tienen valor.
  sed -nE 's/^([A-Za-z_0-9]+)=$/\1 vacía/p; s/^([A-Za-z_0-9]+)=.+$/\1 con valor/p' "$CONFIG/server.env" "$CONFIG/cx.env" > "$work/opciones.txt"
  # Y, por si algún registro repitiera una clave, se tapa.
  sed -nE 's/^[A-Z_0-9]*(PASSWORD|KEY|SECRET)[A-Z_0-9]*=(.{8,})$/\2/p' "$CONFIG/server.env" "$CONFIG/cx.env" | sed 's/[][\.*^$/|]/\\&/g; s/.*/s|&|[oculto]|g/' > "$work/.hide"
  sed -i -f "$work/.hide" "$work"/*.txt; rm -f "${work:?}/.hide"
  tar -C "$work" -czf "$file" .; say "Diagnóstico en $file. Revísalo antes de enviarlo: no lleva claves, pero sí direcciones y horas."
)

command=${1:-}; shift || true
case "$command" in
  init|check|install|update|backup|restore|rotate|status|diagnostics) "$command" "$@";;
  verify-backup) verify_backup "$@";;
  compose) installed; configured; compose "$@";;
  *) sed -n '2,20p' "$0"; exit 1;;
esac
