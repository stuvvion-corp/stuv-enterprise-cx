# STUV Enterprise CX — backend

Plataforma empresarial de experiencia del cliente y comunicaciones de STUVVION. Kotlin + Spring Boot (WebFlux) + PostgreSQL.
El cliente (Kotlin Multiplatform) está en `stuvvion-corp/stuv-enterprise-cx-app`.

## Estado
Inteligencia (Fase 11), ingresos (Fase 10), back office y conciliación (Fase 8), tareas y workflow (Fase 9), ingesta de datos y portal bancario (Fase 7) y omnicanal (Fase 6) sobre la telefonía propia (Fase 5), el Contact Center (Fase 4), Customer 360 y Growth (Fase 3), la administración y el núcleo (Fases 1 y 2). El plan completo y lo pendiente están en `docs/`.

| Contexto | Qué hace |
|---|---|
| `tenancy` | Espacio de cada organización de Management; alta por su propietaria. |
| `identity` | Personas, invitaciones, roles y permisos comprobados en cada petición; verificación en dos pasos, reglas de acceso e inicio de sesión con el proveedor de cada empresa. |
| `organization` | Unidades de negocio, departamentos, equipos e instituciones. |
| `configuration` | Ajustes versionados y reversibles, con aprobación de una segunda persona si el espacio la exige. |
| `customer` | Ficha 360, consentimientos, historial, posibles duplicados y segmentos. |
| `growth` | Campañas, páginas web de captación, leads, automatización, embudo, oportunidades, ventas, actividades y resumen comercial. |
| `contactcenter` | Escritorio del agente, colas, campañas de contacto, reparto de llamadas, tipificaciones, formularios, supervisión y calidad. |
| `telecom` | Carriers, troncales, números, rutas, teléfonos de cada persona, control de las llamadas y grabaciones. |
| `omnichannel` | Canales con adaptadores versionados, plantillas, conversaciones, reparto, plazos, escalamiento, adjuntos, avisos y chat web propio. |
| `operations` | Tareas, colas de trabajo, reparto, plazos en horario de atención, evidencias, escalado y resumen por cola y persona. |
| `workflow` | Flujos por pasos que inician los eventos de negocio o una persona: decisiones, tareas, aprobaciones, esperas y versiones. |
| `ingestion` | Archivos de instituciones: plantillas versionadas, lotes, revisión, canales (aplicación, API, SFTP y correo) y cuarentena. |
| `banking` | Portal bancario: lo que cada institución ve de sí misma y las personas que autoriza. |
| `backoffice` | Operaciones de los bancos con sus estados, equivalencias, excepciones, entregas, casos y conciliación con las ventas. |
| `revenue` | Contratos versionados, qué se cobra de cada operación y por qué no, lotes de facturación, facturas y pagos registrados, ajustes y objeciones. |
| `intelligence` | Tableros por área, pronósticos, personal necesario, hallazgos con su evidencia, probabilidad de conversión de los leads, asistencia al agente, transcripción, temas y calidad ([detalle](docs/inteligencia.md)). |
| `events` | Eventos de negocio: entrega al menos una vez, reintentos y fallidos. |
| `locks` | Reservas de trabajo con caducidad, y procesos que corren en una sola réplica. |
| `security` | Alertas e incidentes de seguridad con sus plazos de aviso. |
| `privacy` | Solicitudes de las personas sobre sus datos, exportación, eliminación y plazos de conservación. |
| `audit` | Auditoría de solo inserción, incluidos los accesos denegados; con filtros y exportación a CSV. |

El aislamiento entre tenants lo impone PostgreSQL (Row-Level Security) además del código.

La voz va por un nodo aparte (FreeSWITCH) que se explica en [`telephony/`](telephony/README.md). Sin él, CX funciona igual y las llamadas se hacen con teléfonos externos.

## Canales
Cada canal usa un adaptador con proveedor y versión. Hoy hay tres, y **ningún proveedor real de WhatsApp, SMS, correo o redes está integrado**:

| Adaptador | Canales | Qué necesita |
|---|---|---|
| `stuvvion-webchat` 1 | Chat web | Nada. Se pega `<script src="https://SERVIDOR/public/webchat/CANAL/widget.js" defer></script>` en la página. |
| `video-link` 1 | Video | La dirección de un servicio donde abrir un enlace nuevo cree la sala, como Jitsi Meet. |
| `simulated` 1 | WhatsApp, SMS, correo y redes | `CX_CHANNEL_SIMULATOR=true`. No envía nada: solo para desarrollo, pruebas y formación. |

Para añadir un proveedor se implementa `MessagingAdapter` y se suma a `channelAdapters` en `WiringConfig`. Sus avisos llegan a `/webhooks/channels/{canal}` y el adaptador comprueba la firma con la clave guardada en el canal.
Hacen falta `CX_ATTACHMENTS_DIR` para admitir adjuntos (una carpeta que compartan todas las réplicas y entre en la copia de seguridad) y `CX_TELEPHONY_KEY` para guardar claves de canales y cifrar los archivos.

Lo que hay que decidir y configurar antes de cargar datos reales está en [`docs/seguridad.md`](docs/seguridad.md).

## Entrega de archivos por API
Cada institución usa la clave de su canal, que se crea en Archivos → Canales y se muestra una sola vez.

```bash
curl -H "X-Api-Key: $CLAVE" -H "Content-Type: application/octet-stream" --data-binary @respuestas.csv "$CX/intake/v1/files?name=respuestas.csv"
curl -H "X-Api-Key: $CLAVE" "$CX/intake/v1/files/$ID"   # estado y resultado
```

## Operaciones de los bancos
Una plantilla de archivo con destino «Operaciones del banco» lleva cada fila al back office. La columna que identifica el registro es el número de operación; CX reconoce además `estado`, `fecha_estado`, `motivo`, `producto`, `monto`, `documento` y `nombre`.
Un estado que CX no conoce espera a que alguien con `backoffice.statuses` diga a qué equivale. `BACKOFFICE_INTERVAL` (2 s) es cada cuánto se aplican las equivalencias decididas.

## Ingresos
Una operación aprobada no es un ingreso: cada contrato dice qué hito o estado se cobra, cuánto y qué lo anula. CX no trae condiciones de ningún banco.
Lo que cambia (un archivo, una venta anulada, un contrato publicado) deja la operación por evaluar, y un proceso la evalúa cada `REVENUE_INTERVAL` (5 s). Los importes no llevan impuestos y la factura se emite en el sistema contable: aquí se registra cuál fue y cómo se pagó. `GET /api/v1/revenue/lines/report` da el detalle en CSV.

## Desarrollo
Requiere Java 25 (o `-PjavaVersion=21`), Docker y Management en local.

```bash
docker compose up -d                 # PostgreSQL con los dos roles
cp .env.example .env                 # ajusta CX_ALLOWED_ORGANIZATIONS
set -a; . ./.env; set +a
./gradlew bootRun
```

Pruebas: `./gradlew test integrationTest` (las de integración levantan su propio PostgreSQL).
Carga: `./gradlew loadTest`, con resultados y límites en [`docs/capacidad.md`](docs/capacidad.md).
Con `API_DOCS_ENABLED=true`, la API se explora en `/swagger-ui.html`.

## Producción
Una etiqueta `vX.Y.Z` prueba, construye la imagen y la publica. El servidor se prepara una vez con `servidor-app/STUVCX-DESPLIEGUE.md` de `stuvvion-infra`; ahí están también el respaldo y la recuperación.
El recorrido completo del MVP es `MvpFlow`: corre con las pruebas de integración y, con `./gradlew mvpFlow`, contra un servidor de ensayo (crea datos, nunca en producción).
