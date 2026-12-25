# syntax=docker/dockerfile:1.7
# Nodo de voz. Se construye desde esta carpeta:  docker build -t stuv-cx-voice telephony
FROM nixos/nix:2.35.2 AS build
COPY node.nix /node.nix
RUN nix-build /node.nix --out-link /freeswitch \
 && mkdir -p /out/nix/store /out/opt \
 && cp -a $(nix-store -qR /freeswitch) /out/nix/store/ \
 && ln -s "$(readlink /freeswitch)" /out/opt/freeswitch

FROM debian:trixie-slim
# El mismo usuario que CX: comparten la carpeta de grabaciones.
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app \
 && mkdir -p /recordings /var/lib/voice /etc/voice/conf && chown app:app /recordings /var/lib/voice
COPY --from=build /out/ /
COPY conf/freeswitch.xml /etc/voice/conf/freeswitch.xml
COPY scripts/cx.lua /etc/voice/scripts/cx.lua
USER 10001:10001
WORKDIR /var/lib/voice
ENV FS_CARRIER_PORT=5080 FS_DEVICE_PORT=5070 FS_WEB_PORT=8081 FS_ESL_PORT=8021 FS_TLS_PORT= FS_TLS_DIR=/certs FS_RTP_START=20000 FS_RTP_END=24999 FS_MAX_SESSIONS=500 FS_CALLS_PER_SECOND=20
VOLUME /recordings
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=3 \
  CMD /opt/freeswitch/bin/fs_cli -H "$FS_BIND_IP" -P "$FS_ESL_PORT" -p "$FS_ESL_PASSWORD" -x status | grep -q "is ready" || exit 1
ENTRYPOINT ["/opt/freeswitch/bin/freeswitch", "-c", "-nf", "-nonat", "-nosql", "-conf", "/etc/voice/conf", "-scripts", "/etc/voice/scripts", "-mod", "/opt/freeswitch/lib/freeswitch/mod", "-recordings", "/recordings", \
  "-log", "/var/lib/voice", "-db", "/var/lib/voice", "-run", "/var/lib/voice", "-storage", "/var/lib/voice", "-certs", "/var/lib/voice", "-cache", "/var/lib/voice", "-temp", "/tmp"]
