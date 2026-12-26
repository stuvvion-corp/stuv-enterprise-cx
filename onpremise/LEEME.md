# CX en un servidor propio

Una instalación completa y separada: su base de datos, sus archivos y sus claves no se comparten con nadie. Todo corre en un servidor con Docker, y se maneja con `cx.sh`.

## Qué hace falta
| | |
|---|---|
| Servidor | Linux de 64 bits (AMD64 o ARM64, según el paquete), 4 CPU, 8 GB de memoria (mínimo 6) y 20 GB libres, más lo que ocupen archivos, grabaciones y copias. |
| Programas | Docker 26 o posterior con Compose 2.24.4 o posterior, `bash`, `curl` y `openssl`. |
| Red | Puertos 80 y 443. Las imágenes van en el paquete: no se descarga nada al instalar. |
| Certificado | Uno para la dirección con la que entrarán las personas. |
| **STUVVION Management** | CX no guarda contraseñas: las personas inician sesión en Management. El servidor y los navegadores tienen que llegar a él. Sin conexión a internet, Management también tiene que estar en la red de la empresa. |

Estos números son un punto de partida para un equipo pequeño, no una capacidad medida en tu servidor. `docs/capacidad.md` del repositorio explica qué se midió y cómo repetirlo.

## Instalar
```bash
sha256sum -c stuv-cx-1.0.0-amd64.tar.sha256
tar xf stuv-cx-1.0.0-amd64.tar && cd stuv-cx-1.0.0-amd64
sudo ./cx.sh init --host cx.empresa.ec --management https://api.management.empresa.ec --organization UUID
# certificado en /opt/stuv-cx/config/tls/cert.pem y key.pem
sudo ./cx.sh check
sudo ./cx.sh install
```
Si los navegadores llegan a Management por una dirección distinta de la del servidor, añade `--management-public URL`.
`init` genera todas las claves. **Guarda fuera del servidor `/opt/stuv-cx/config/backup.key`**: sin ella ninguna copia se puede abrir.

La configuración está en dos archivos de `/opt/stuv-cx/config`:
- `server.env`: puertos, memoria, procesos, copias y nodo de voz.
- `cx.env`: la aplicación. Todas sus opciones están explicadas en `OPCIONES.properties`.

Después de cambiarlos: `sudo ./cx.sh compose up -d --wait`. Quien instaló puede borrar la carpeta del paquete: `cx.sh` queda también en `/opt/stuv-cx/current`.

## Copias de seguridad
```bash
# /etc/cron.d/stuv-cx
0 2 * * * root /opt/stuv-cx/current/cx.sh backup >> /var/log/stuv-cx-backup.log 2>&1
```
Cada copia lleva las bases, los archivos (documentos, adjuntos, grabaciones) y la configuración, cifrada y con una huella que detecta cambios. No para CX.

- **Llévalas fuera.** Una copia en el mismo servidor no protege de perderlo. `CX_BACKUP_HOOK` es la ruta de un programa tuyo que recibe cada archivo y lo sube a otro sitio.
- **Pruébalas.** `cx.sh verify-backup ARCHIVO` la restaura en una base desechable sin tocar CX. Hazlo cada mes.
- Se pierde como mucho lo hecho desde la última copia. Con una al día, hasta 24 horas. Para perder menos, haz más copias.
- Se conservan 14 (`CX_BACKUP_KEEP`). Las de antes de actualizar o restaurar no se borran solas.
- Un archivo que se suba mientras se copia puede quedar fuera, y entrar en la siguiente.

**Recuperar en un servidor nuevo:** descomprime el paquete de la misma versión y ejecuta `sudo ./cx.sh restore ARCHIVO --key backup.key`. No hace falta `init`.

## Actualizar
```bash
cd stuv-cx-1.1.0-amd64 && sudo ./cx.sh update
```
CX se para, se hace una copia, arranca la versión nueva y se comprueba que responde. Si no arranca, **vuelve sola** a la anterior con sus datos, y deja el motivo en `/opt/stuv-cx/update-1.1.0.log`. Hazlo fuera de horario: nadie puede trabajar mientras dura, sobre todo por la copia.
Para volver atrás más tarde hay que restaurar la copia, y se pierde lo hecho desde entonces.

## Operar
| Orden | Para qué |
|---|---|
| `cx.sh status` | Qué funciona, trabajo atrasado, disco, última copia y certificado. Termina con error si algo falla, así que sirve para tu monitoreo. |
| `cx.sh diagnostics` | Un archivo para soporte, con las claves tapadas. Lleva registros: revísalo antes de enviarlo. |
| `cx.sh rotate` | Cambia las contraseñas internas y reinicia CX. No cambia `CX_TELEPHONY_KEY`, que cifra lo guardado. |
| `cx.sh compose logs -f web` | Los registros en vivo. |

Cuando renueves el certificado: `cx.sh compose restart proxy`.

**Más capacidad en el mismo servidor.** Sube `CX_WEB_REPLICAS`. Cada proceso de CX abre hasta `DB_POOL_MAX` conexiones: `(réplicas + 2) × DB_POOL_MAX` tiene que quedar por debajo de `CX_DB_MAX_CONNECTIONS` (100). La memoria de todo tiene que caber en el servidor.

## Voz en este servidor
Con un paquete hecho con `--voice`, en `server.env`: `CX_VOICE=true`, `CX_PRIVATE_IP` y `CX_PUBLIC_IP`. En `cx.env`: `CX_TELEPHONY_NODES=principal|IP_PRIVADA|8021|wss://cx.empresa.ec/telefono|cx.empresa.ec:5070`. Y para el teléfono del navegador, `config/proxy.d/telefono.conf`:
```nginx
location = /telefono { proxy_pass http://IP_PRIVADA:8081; proxy_read_timeout 3600s; }
```
Qué abrir en el cortafuegos está en `telephony/README.md`. El 8021 y el 8090 nunca se abren a internet.

## Traer un espacio que ya existe
De la nube compartida a esta instalación, con las dos en la misma versión y desde esta carpeta:
```bash
FROM="ssh nube docker exec -i cx-postgres psql -U postgres -d stuvcx" TO="docker exec -i stuv-cx-postgres-1 psql -U postgres -d stuvcx" ./db/tenant.sh move UUID_DEL_ESPACIO
```
El espacio se cierra en el origen mientras se copia, y ahí se queda cerrado. Aparte hay que:
1. Copiar sus grabaciones, que están en la carpeta `recordings/UUID_DEL_ESPACIO`, y sus adjuntos: los nombres salen de `SELECT file FROM message_attachment WHERE tenant_id = …`.
2. Abrir lo que se cifró con la clave de la otra instalación (archivos, grabaciones y contraseñas): pon su `CX_TELEPHONY_KEY` en `CX_PREVIOUS_KEYS` de `cx.env` antes de reiniciar. CX lo pasa a la clave de aquí. Quítala cuando el registro del proceso `worker` diga «the previous key can be retired». Esa clave abre también los datos de los demás espacios del origen: hazlo solo si la misma organización opera las dos instalaciones. Para entregar la instalación a un tercero todavía no hay un paso seguro.
3. Cambiar la dirección en los proveedores que envían avisos (WhatsApp, correo, pagos).

## Límites
- Un solo servidor: si se cae, CX se para hasta que vuelva o se restaure en otro. No hay alta disponibilidad.
- Las actualizaciones paran CX unos minutos.
- El proxy del paquete atiende una sola dirección: los dominios propios de las páginas de captación necesitan su bloque y su certificado.
- El disco del servidor debe estar cifrado (LUKS o el de tu proveedor): `cx.sh` cifra las copias, no los datos en uso.
