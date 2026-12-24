# Plan por fases

Se respeta el orden y el alcance de la especificación (`especificacion.md`, sección 24). Cada fase se cierra con backend, cliente KMP, persistencia, permisos, auditoría, pruebas y documentación. No se comprometen fechas hasta medir el ritmo de las Fases 1 y 2.

| Fase | Contenido | Depende de | Estado |
|---|---|---|---|
| 0 | Diagnóstico, arquitectura, plan | — | Hecha (lo desplegado sin verificar) |
| 1 | Núcleo: tenancy, identidad, autorización, organización, configuración, auditoría | Management | Fusionada (CI en verde) |
| 2 | Administración empresarial sin SQL | 1, cliente KMP | Fusionada (CI del backend en verde; la del cliente, sin ejecutar por facturación) |
| 3 | Customer 360 y Growth | 2 | En revisión |
| 4 | Contact Center | 3; decisión de capacidad | Pendiente |
| 5 | Telefonía nativa | 4; carrier, puertos | Pendiente |
| 6 | Omnicanal | 4; proveedores de canal | Pendiente |
| 7 | Ingesta de datos y portal bancario | 2; formatos de bancos | Pendiente |
| 8 | Back office y conciliación | 7 | Pendiente |
| 9 | Operaciones y workflow | 8 | Pendiente |
| 10 | Revenue | 8, 9 | Pendiente |
| 11 | Inteligencia e IA | datos de 3–10 | Pendiente |
| 12 | Escala empresarial | métricas reales | Pendiente |
| 13 | Nube privada / on-premise | 12 | Pendiente |

Gestiones que conviene iniciar ya por su plazo externo: carrier SIP, WhatsApp Business y formatos de archivo de los bancos.

## Fase 1: completado y pendiente
Completado: alta del espacio, invitaciones y activación sin SQL, roles y permisos, estructura e instituciones, configuración versionada, auditoría, aislamiento por RLS, pruebas.

Pendiente: correo de invitación; contratos, colas y campañas (llegan con sus fases); registro de integraciones, notificaciones, feature flags, gestión de archivos y claves de API; límite de peticiones; MFA (en Management); SSO/OIDC externo; despliegue en `stuvvion-infra`; pruebas de carga y de respaldo/restauración.

## Fase 2: completado y pendiente
Completado: renombrar el espacio y a las personas; filtrar personas por estado y rol; mover unidades y asignarles responsable; aprobación opcional de cambios de configuración (quien propone no aprueba); auditoría filtrable y exportable.

Pendiente: alta masiva de personas, correo de invitación y aprobación para cambios de roles. El resto de entidades del centro de administración (sección 19) llega con la fase que las introduce.

## Fase 3: completado y pendiente
Completado:
- **Customer 360:** ficha con identificación, contactos, cuentas/productos/contratos, consentimientos con evidencia, personas de cada empresa e historial; revisión humana de duplicados; segmentos; documentos y cuentas enmascarados sin `customers.sensitive`.
- **Growth:** campañas de adquisición con resultados, leads con puntaje configurable y recorrido, conversión a cliente, embudo con etapas propias, oportunidades, ventas (con anulación, sin borrado), actividades y resumen comercial.
- **Eventos:** outbox, inbox, reintentos y eventos fallidos visibles en Auditoría.
- **Autorización por institución** en todo lo anterior.

Pendiente de las secciones 7 y 8 de la especificación:
- Landing pages y formularios públicos: necesitan límite de peticiones y protección contra abuso.
- Email marketing y automatización: necesitan proveedor de correo.
- SEO, customer journey visual, atribución multicontacto (hoy cuenta la campaña de origen del lead) y retención.
- Aviso de leads repetidos entre sí (hoy se comparan con los clientes al convertir) y deshacer una unión de fichas.
- Importación de bases (Fase 7). Llamadas, mensajes, casos, entregas, activaciones y documentos se suman al historial con sus fases.
- Retención y purga de eventos entregados. Búsqueda por texto sin índice: medir con volumen real antes de cargar bases grandes.
