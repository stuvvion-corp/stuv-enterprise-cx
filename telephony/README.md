# Nodo de voz

FreeSWITCH 1.10.12 como motor de la telefonía propia: recibe y hace llamadas SIP con los carriers, atiende los teléfonos SIP y los del navegador (WebRTC), y mezcla, graba y reproduce el audio.
CX decide qué hacer con cada llamada y se lo ordena por el Event Socket. **El audio nunca pasa por CX.**

```
Carrier ──SIP/RTP──┐                       ┌── órdenes y eventos (Event Socket, 8021) ──► CX
Teléfono SIP ──────┼──► nodo de voz ◄──────┤
Navegador ─wss─► Nginx ─ws─┘  (y RTP)      └── usuarios y troncales (HTTP, /internal/telephony) ──► CX
```

El nodo no guarda carriers, números ni usuarios. Se los pide a CX cuando los necesita, así que añadir un carrier, una IP o un número se hace desde la aplicación, sin tocar este servidor.

| Archivo | Qué es |
|---|---|
| `Dockerfile`, `node.nix` | Imagen del nodo, con la versión de FreeSWITCH fijada. Sirve para AMD64 y ARM64. |
| `conf/freeswitch.xml` | Configuración del nodo, sin datos: todo lo del servidor llega por variables. |
| `scripts/cx.lua` | Pregunta a CX por usuarios y troncales. |
| `lab/` | Carrier simulado para probar sin contratar nada. |

## Variables del nodo
| Variable | Para qué |
|---|---|
| `FS_ESL_PASSWORD` | Contraseña del Event Socket. La misma que `CX_TELEPHONY_ESL_PASSWORD`. |
| `FS_BIND_IP` | IP privada del servidor. |
| `FS_PUBLIC_IP` | IP pública fija, la que se da al carrier para autorizarla. |
| `FS_TLS_PORT` (vacío), `FS_TLS_DIR` (`/certs`) | Puerto de señalización cifrada con los carriers y carpeta de sus certificados. Vacío = sin TLS. |
| `CX_URL`, `CX_NODE_KEY` | Dirección privada de CX y la misma clave que `CX_TELEPHONY_NODE_KEY`. |
| `FS_CARRIER_PORT` (5080), `FS_DEVICE_PORT` (5070), `FS_WEB_PORT` (8081), `FS_ESL_PORT` (8021) | Puertos de señalización. |
| `FS_RTP_START` y `FS_RTP_END` (20000 a 24999) | Puertos de audio. |
| `FS_MAX_SESSIONS` (500), `FS_CALLS_PER_SECOND` (20) | Topes de protección. No son una capacidad medida. |

Las de CX están en `.env.example`. Las contraseñas y claves se generan por ambiente y no se guardan en este repositorio.

## Qué abrir en la red
| Puerto | Desde dónde |
|---|---|
| SIP de carriers (UDP y TCP) | Solo las IP de cada carrier. |
| Audio (UDP, rango RTP) | Internet: carriers, navegadores y teléfonos envían audio desde direcciones que cambian. |
| SIP de teléfonos (UDP y TCP) | Donde estén los teléfonos. Mejor por VPN; cerrado si nadie los usa. |
| Web (`FS_WEB_PORT`) | Solo Nginx, que lo publica como `wss://`. Sin HTTPS el navegador no da acceso al micrófono. |
| Event Socket | Solo CX. **Nunca a Internet:** quien entra controla el nodo. |
| `/internal/telephony` de CX | Solo el nodo. Nginx no debe publicar `/internal`. |

El contenedor necesita red `host`: publicar miles de puertos UDP uno a uno no funciona bien. Con `tty: true` los avisos salen al registro en el momento.
Cada llamada se graba en dos canales, el cliente a la izquierda y quien atiende a la derecha: unos 1,9 MB por minuto.
La carpeta `/recordings` tiene que ser la misma para el nodo y para CX (los dos usan el usuario 10001).

## Cifrado con el carrier
En la troncal se elige `TLS` y, si el carrier lo ofrece, audio cifrado (SRTP). El nodo necesita `FS_TLS_PORT` (lo habitual es 5061) y dos archivos en `FS_TLS_DIR`:

| Archivo | Contenido |
|---|---|
| `agent.pem` | Certificado del nodo seguido de su clave. |
| `cafile.pem` | Autoridades en las que se confía para comprobar el certificado del carrier. |

Si el certificado del carrier no lo firma una de esas autoridades, la llamada no sale. Una troncal TLS rechaza lo que llega sin cifrar, y una con audio cifrado, también el audio en claro.
Si falta `agent.pem`, FreeSWITCH crea uno que ningún carrier aceptará: el certificado bueno hay que ponerlo antes de arrancar.

## Servidor TURN
Algunas redes de oficina y móviles no dejan salir el audio del navegador. Para esas hace falta un servidor TURN, por ejemplo coturn en un servidor con IP pública:

```
listening-port=3478
tls-listening-port=5349
use-auth-secret
static-auth-secret=<el mismo valor que CX_TELEPHONY_TURN_SECRET>
realm=<dominio>
no-multicast-peers
denied-peer-ip=10.0.0.0-10.255.255.255
denied-peer-ip=172.16.0.0-172.31.255.255
denied-peer-ip=192.168.0.0-192.168.255.255
```

CX entrega a cada persona un usuario y una clave que caducan a las 12 horas; el secreto no sale del servidor. Las direcciones van en `CX_TELEPHONY_TURN_URLS`, por ejemplo `turn:turn.ejemplo.com:3478?transport=udp,turns:turn.ejemplo.com:5349?transport=tcp`.
Si el nodo de voz solo tiene IP privada para el servidor TURN, hay que permitirla con `allowed-peer-ip`.

## Contestadores
`mod_avmd` busca el pitido de un contestador en las campañas que lo activan. Si nadie atiende todavía, CX cuelga; si ya hay una persona hablando, solo se lo indica. Oye pitidos, no voces: un contestador sin pitido no se detecta, y un tono largo en la línea puede parecer uno.

## Laboratorio
```bash
docker build -t stuv-cx-voice telephony
docker compose -f telephony/lab/compose.yaml up
```
Levanta un nodo y un carrier simulado en `127.0.0.1`. CX se arranca con las variables que indica `lab/compose.yaml`, y en la aplicación se crea una troncal hacia `127.0.0.1`, puerto `6060`.
El último dígito del número marcado decide qué pasa: `2` ocupado, `3` no contesta, `4` contesta tras un aviso previo, `5` fallo del carrier, `6` un contestador con su pitido; con los demás contestan y suena un tono.
El carrier simulado también escucha TLS en el puerto `6061`, con un certificado que crea al arrancar. Para llamarlo cifrado, ese certificado (`agent.pem`) debe estar en el `cafile.pem` del nodo.

## Varios nodos
`CX_TELEPHONY_NODES` admite varios en orden de preferencia. Las personas abren su teléfono en el primero que responde; si cae, sus llamadas en curso se pierden, el teléfono se reconecta solo y las siguientes salen por otro nodo.
Repartir llamadas entre nodos a la vez necesitará un proxy SIP delante (Kamailio es el candidato). No se incluye porque con un nodo no aporta nada.

## Audios de los menús

Se guardan en la base y CX los copia a `<espacio>/audio/` dentro de la carpeta de grabaciones, que comparte con el nodo. CX necesita permiso de escritura en ella. Si un archivo falta, se repone con la siguiente llamada. Si hay varios nodos, todos deben ver la misma carpeta.
