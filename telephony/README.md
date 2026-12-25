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

## Laboratorio
```bash
docker build -t stuv-cx-voice telephony
docker compose -f telephony/lab/compose.yaml up
```
Levanta un nodo y un carrier simulado en `127.0.0.1`. CX se arranca con las variables que indica `lab/compose.yaml`, y en la aplicación se crea una troncal hacia `127.0.0.1`, puerto `6060`.
El último dígito del número marcado decide qué pasa: `2` ocupado, `3` no contesta, `4` contesta tras un aviso previo, `5` fallo del carrier; con los demás contestan y suena un tono.

## Varios nodos
`CX_TELEPHONY_NODES` admite varios en orden de preferencia. Las personas abren su teléfono en el primero que responde; si cae, sus llamadas en curso se pierden, el teléfono se reconecta solo y las siguientes salen por otro nodo.
Repartir llamadas entre nodos a la vez necesitará un proxy SIP delante (Kamailio es el candidato). No se incluye porque con un nodo no aporta nada.

## Audios de los menús

Se guardan en la base y CX los copia a `<espacio>/audio/` dentro de la carpeta de grabaciones, que comparte con el nodo. CX necesita permiso de escritura en ella. Si un archivo falta, se repone con la siguiente llamada. Si hay varios nodos, todos deben ver la misma carpeta.
