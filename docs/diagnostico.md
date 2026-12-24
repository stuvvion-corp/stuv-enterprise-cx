# Fase 0 — Diagnóstico inicial

Fecha: 2026-12-24. Basado en la lectura de los repositorios; no hubo acceso a AWS ni al servidor, así que **lo desplegado no está verificado**.

## Estado encontrado

| Área | Estado |
|---|---|
| Repositorio de CX | No existía. Creados `stuv-enterprise-cx` (backend) y `stuv-enterprise-cx-app` (cliente KMP). |
| Terraform | `stuvvion-infra/infra-terraform`: VPC, EC2 `t4g.large` ARM64 (8 GB, 80 GB), EIP, S3 (respaldos, medios), ECR, IAM/SSM, OIDC de GitHub, presupuestos. Segundo nodo de BD definido y apagado (`enable_db_node = false`). |
| Estado de Terraform | Remoto en S3 (`stuvvion-tfstate`, cifrado, bloqueo nativo). `prevent_destroy` en instancias y buckets. |
| Despliegue Docker | `servidor-app/docker-compose.yml`: Nginx, Management, Commerce, Facturación, Payments, StuvGraph, Redis, PostgreSQL 17, Uptime Kuma. |
| Identidad | Management es la única autoridad (ADR-006): tokens RS256 con `org_id`, `sub`, `role` (OWNER/MEMBER) y JWKS. |
| Backend de CX | No existía. Plantilla de la casa: `stuvpayments-api` (WebFlux, R2DBC, Flyway con rol migrador, hexagonal, ArchUnit). |
| Frontend de CX | No existía. Referencia KMP: `stuverp-app` y `manager`. |
| Base de datos | PostgreSQL compartido, una base y roles por aplicación. CX añade `stuvcx`. |
| Contact center / telefonía previos | No se encontró código reutilizable. `stuvvion/crm` es un fork público de Krayin (PHP): no encaja con la pila obligatoria. |

## Se reutiliza
Cuenta AWS, red, nodo, ECR, respaldos, SSM para secretos, Nginx/TLS, identidad de Management, patrones de CI/CD.

## Riesgos
1. **Capacidad del servidor.** Los límites de memoria de los servicios activos del compose suman 4,96 GB sobre 8 GB (sin CMS heredado). Cabe la API de CX (~640 MB), no la telefonía ni workers pesados junto al resto. Hay que medir antes de la Fase 4 y decidir nodo propio para medios.
2. **Punto único de falla.** Un solo servidor y PostgreSQL en su disco raíz. RPO/RTO no definidos ni restauración de CX probada.
3. **MFA.** La especificación lo exige y el inicio de sesión de clientes en Management no tiene TOTP. Debe añadirse en Management antes de tratar datos bancarios.
4. **Telefonía.** Requiere puertos UDP/TCP nuevos (SIP/RTP) en el Security Group, contrato con carrier e IP autorizada. Plazos externos.
5. **ARM64.** Todas las imágenes, incluidas las de telecomunicaciones, deben compilar para ARM64.
6. **Datos personales y bancarios.** LOPDP: finalidad, retención, encargado de tratamiento y contratos con cada banco antes de cargar datos reales.
7. **Plazo.** Las 14 fases (0 a 13) no tienen una estimación que respalde terminarlas en enero.

## Dependencias externas pendientes
- Registrar CX en el catálogo de Management (aplicación y planes); mientras tanto, lista `CX_ALLOWED_ORGANIZATIONS`.
- Base, roles, secretos, servicio en compose, host en Nginx y repositorio ECR en `stuvvion-infra` (PR aparte; `terraform plan` debe mostrar solo el ECR nuevo).
- Orígenes de CX en `CORS_ALLOWED_ORIGINS` de Management.
- Carriers SIP, WhatsApp Business, proveedor SMS y formatos de archivo de los bancos.
