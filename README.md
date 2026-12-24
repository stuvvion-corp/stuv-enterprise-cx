# STUV Enterprise CX — backend

Plataforma empresarial de experiencia del cliente y comunicaciones de STUVVION. Kotlin + Spring Boot (WebFlux) + PostgreSQL.
El cliente (Kotlin Multiplatform) está en `stuvvion-corp/stuv-enterprise-cx-app`.

## Estado
Fase 7 (ingesta de datos y portal bancario) y Fase 5 (telefonía propia) sobre el Contact Center (Fase 4), Customer 360 y Growth (Fase 3), la administración y el núcleo (Fases 1 y 2). El plan completo y lo pendiente están en `docs/`.

| Contexto | Qué hace |
|---|---|
| `tenancy` | Espacio de cada organización de Management; alta por su propietaria. |
| `identity` | Personas, invitaciones, roles y permisos comprobados en cada petición. |
| `organization` | Unidades de negocio, departamentos, equipos e instituciones. |
| `configuration` | Ajustes versionados y reversibles, con aprobación de una segunda persona si el espacio la exige. |
| `customer` | Ficha 360, consentimientos, historial, posibles duplicados y segmentos. |
| `growth` | Campañas, leads, embudo, oportunidades, ventas, actividades y resumen comercial. |
| `contactcenter` | Escritorio del agente, colas, campañas de contacto, reparto de llamadas, tipificaciones, formularios, supervisión y calidad. |
| `telecom` | Carriers, troncales, números, rutas, teléfonos de cada persona, control de las llamadas y grabaciones. |
| `ingestion` | Archivos de instituciones: plantillas versionadas, lotes, revisión, canales (aplicación, API, SFTP y correo) y cuarentena. |
| `banking` | Portal bancario: lo que cada institución ve de sí misma y las personas que autoriza. |
| `events` | Eventos de negocio: entrega al menos una vez, reintentos y fallidos. |
| `audit` | Auditoría de solo inserción, incluidos los accesos denegados; con filtros y exportación a CSV. |

El aislamiento entre tenants lo impone PostgreSQL (Row-Level Security) además del código.

La voz va por un nodo aparte (FreeSWITCH) que se explica en [`telephony/`](telephony/README.md). Sin él, CX funciona igual y las llamadas se hacen con teléfonos externos.

## Entrega de archivos por API
Cada institución usa la clave de su canal, que se crea en Archivos → Canales y se muestra una sola vez.

```bash
curl -H "X-Api-Key: $CLAVE" -H "Content-Type: application/octet-stream" --data-binary @respuestas.csv "$CX/intake/v1/files?name=respuestas.csv"
curl -H "X-Api-Key: $CLAVE" "$CX/intake/v1/files/$ID"   # estado y resultado
```

## Desarrollo
Requiere Java 25 (o `-PjavaVersion=21`), Docker y Management en local.

```bash
docker compose up -d                 # PostgreSQL con los dos roles
cp .env.example .env                 # ajusta CX_ALLOWED_ORGANIZATIONS
set -a; . ./.env; set +a
./gradlew bootRun
```

Pruebas: `./gradlew test integrationTest` (las de integración levantan su propio PostgreSQL).
Con `API_DOCS_ENABLED=true`, la API se explora en `/swagger-ui.html`.
