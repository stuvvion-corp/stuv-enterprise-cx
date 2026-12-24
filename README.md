# STUV Enterprise CX — backend

Plataforma empresarial de experiencia del cliente y comunicaciones de STUVVION. Kotlin + Spring Boot (WebFlux) + PostgreSQL.
El cliente (Kotlin Multiplatform) está en `stuvvion-corp/stuv-enterprise-cx-app`.

## Estado
Tareas y workflow (Fase 9, la parte que no depende del back office) y telefonía propia (Fase 5) sobre el Contact Center (Fase 4), Customer 360 y Growth (Fase 3), la administración y el núcleo (Fases 1 y 2). El plan completo y lo pendiente están en `docs/`.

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
| `operations` | Tareas, colas de trabajo, reparto, plazos en horario de atención, evidencias, escalado y resumen por cola y persona. |
| `workflow` | Flujos por pasos que inician los eventos de negocio o una persona: decisiones, tareas, aprobaciones, esperas y versiones. |
| `events` | Eventos de negocio: entrega al menos una vez, reintentos y fallidos. |
| `audit` | Auditoría de solo inserción, incluidos los accesos denegados; con filtros y exportación a CSV. |

El aislamiento entre tenants lo impone PostgreSQL (Row-Level Security) además del código.

La voz va por un nodo aparte (FreeSWITCH) que se explica en [`telephony/`](telephony/README.md). Sin él, CX funciona igual y las llamadas se hacen con teléfonos externos.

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
