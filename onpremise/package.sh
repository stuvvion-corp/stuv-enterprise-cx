#!/usr/bin/env bash
# Arma el paquete que se lleva a un servidor propio: imágenes, cx.sh y su guía. No hace falta internet para instalarlo.
#
#   onpremise/package.sh VERSIÓN --client IMAGEN:ETIQUETA [--arch amd64|arm64] [--voice] [--cx IMAGEN:ETIQUETA] [--out CARPETA]
#
#   --client  imagen de la aplicación web (repositorio stuv-enterprise-cx-app)
#   --arch    procesador del servidor de destino. Por defecto, el de este equipo
#   --voice   incluye el nodo de voz
#   --cx      usa una imagen de CX ya construida, en vez de construirla
set -Eeuo pipefail
die() { echo "package.sh: $*" >&2; exit 1; }

ROOT=$(cd "$(dirname "$0")/.." && pwd)
version=${1:-}; shift || true
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "la versión debe ser X.Y.Z"
client='' arch=$(docker version --format '{{.Server.Arch}}') voice='' cx='' out=$ROOT/build/onpremise
while [ $# -gt 0 ]; do case "$1" in
  --client) client=$2; shift 2;; --arch) arch=$2; shift 2;; --cx) cx=$2; shift 2;; --out) out=$2; shift 2;; --voice) voice=1; shift;; *) die "no conozco «$1»";;
esac; done
[[ "$client" =~ :[A-Za-z0-9._-]+$ ]] || die "--client: la imagen de la aplicación web, con su etiqueta"
[[ "$arch" =~ ^(amd64|arm64)$ ]] || die "--arch: amd64 o arm64"

name=stuv-cx-$version-$arch
mkdir -p "$out"
work=$(mktemp -d "$out/.work.XXXXXX"); trap 'rm -rf "${work:?}"' EXIT
target=$work/$name; mkdir -p "$target/images" "$target/db"

save() { # imagen, nombre del archivo
  [ "$(docker image inspect -f '{{.Architecture}}' "$1")" = "$arch" ] || die "$1 no es para $arch"
  docker save "$1" | gzip -n > "$target/images/$2.tar.gz"
}

if [ -n "$cx" ]; then docker tag "$cx" "stuv-enterprise-cx:$version"; else
  docker build --platform "linux/$arch" -t "stuv-enterprise-cx:$version" "$ROOT"
fi
save "stuv-enterprise-cx:$version" cx
docker image inspect "$client" > /dev/null 2>&1 || docker pull --platform "linux/$arch" "$client"
docker tag "$client" "stuv-enterprise-cx-web:${client##*:}"; save "stuv-enterprise-cx-web:${client##*:}" web
for image in postgres:17-alpine nginx:1.28-alpine; do
  [ "$(docker image inspect -f '{{.Architecture}}' "$image" 2>/dev/null)" = "$arch" ] || docker pull --platform "linux/$arch" "$image"
  save "$image" "${image%%:*}"
done
if [ -n "$voice" ]; then
  docker build --platform "linux/$arch" -t "stuv-cx-voice:$version" "$ROOT/telephony"; save "stuv-cx-voice:$version" voice
fi

cp -R "$ROOT"/onpremise/{cx.sh,compose.yaml,compose.voice.yaml,proxy,LEEME.md} "$target/"
cp "$ROOT/db/init/01-roles.sh" "$ROOT/db/tenant.sh" "$target/db/"
cp "$ROOT/src/main/resources/application.properties" "$target/OPCIONES.properties"
echo "$version" > "$target/VERSION"; echo "${client##*:}" > "$target/CLIENT_VERSION"; echo "$arch" > "$target/ARCH"
(cd "$target" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum > SHA256SUMS)
tar -C "$work" -cf "$out/$name.tar" "$name"
(cd "$out" && sha256sum "$name.tar" > "$name.tar.sha256")
echo "$out/$name.tar"
