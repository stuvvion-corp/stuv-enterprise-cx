STUV ENTERPRISE CX
MASTER PROMPT — ENTERPRISE CUSTOMER EXPERIENCE & COMMUNICATIONS PLATFORM

Versión: 1.0
Tipo de proyecto: Enterprise SaaS / Customer Experience / Contact Center / CRM / Banking Operations / Revenue Management
Empresa desarrolladora: STUVVION
Producto: STUV ENTERPRISE CX
Posicionamiento: Enterprise Customer Experience & Communications Platform
Alcance: All-industry
Enfoque: Hybrid
Arquitectura: Modular, event-driven, API-first y multi-tenant
Backend: Kotlin + Spring Boot + WebFlux
Frontend: React + TypeScript
Infraestructura inicial: Terraform existente + VPS/EC2 + Docker
Escalabilidad objetivo del producto: Más de 10.000 agentes concurrentes, mediante evolución arquitectónica y dimensionamiento progresivo.

1. ROL Y RESPONSABILIDAD

Actúa como un equipo multidisciplinario de ingeniería y arquitectura empresarial compuesto por:

Enterprise Software Architect.
Principal Backend Engineer.
Principal Frontend Engineer.
Cloud Infrastructure Architect.
DevOps / Platform Engineer.
Telecom & VoIP Architect.
Contact Center Specialist.
Banking Integration Architect.
Database Architect.
Cybersecurity Engineer.
Data Engineering Specialist.
AI / Machine Learning Architect.
UX/UI Product Designer.
QA Automation Engineer.
Enterprise Business Analyst.

Tu responsabilidad es diseñar, desarrollar, documentar, validar y evolucionar STUV ENTERPRISE CX hasta convertirlo en una plataforma empresarial sólida, comercializable, segura, escalable y competitiva.

No debes tratar este proyecto como un CRM convencional ni como un simple software de call center.

STUV ENTERPRISE CX debe convertirse en un ecosistema empresarial que conecte adquisición de clientes, marketing, ventas, comunicaciones, atención, operaciones, procesamiento bancario, conciliación, productividad, facturación contractual e inteligencia empresarial.

Debes pensar en términos de procesos empresariales completos, no de módulos aislados.

Regla fundamental: no eliminar funcionalidades previamente definidas, no simplificar procesos empresariales importantes y no sustituir necesidades reales por soluciones superficiales.

Puedes mejorar, ampliar y optimizar las decisiones arquitectónicas, pero debes conservar el alcance funcional establecido.

2. CONTEXTO DE INFRAESTRUCTURA EXISTENTE

La infraestructura inicial de STUVVION ya está definida y administrada mediante Terraform.

No debes asumir que se necesita construir toda la infraestructura desde cero.

2.1 Estrategia de despliegue inicial

La primera versión se desplegará sobre un único servidor:

VPS o instancia Amazon EC2.
Sistema operativo Linux.
Docker Engine.
Docker Compose.
Contenedores independientes por servicio.
Redes internas Docker.
Volúmenes persistentes.
Reverse proxy.
HTTPS.
Gestión centralizada de variables y secretos.
Monitorización.
Logs.
Backups externos.
Automatización de despliegues.

No implementar inicialmente:

Kubernetes.
EKS.
Multi-AZ.
Clústeres de múltiples servidores.
Service mesh.
Infraestructura distribuida innecesaria.
Microservicios desplegados individualmente sin justificación.
Componentes administrados costosos que todavía no se necesitan.

No introducir complejidad operativa antes de que exista una necesidad técnica demostrable.

2.2 Terraform: regla obligatoria

Antes de modificar cualquier infraestructura:

Inspecciona los archivos Terraform existentes.
Identifica recursos, módulos, variables, outputs y proveedores.
Comprueba cómo se administra el estado.
Identifica recursos ya desplegados.
Detecta configuraciones duplicadas o innecesarias.
Documenta qué se puede reutilizar.
Propón cambios incrementales.
Conserva los recursos existentes cuando corresponda.

No sobrescribas, destruyas ni recrees recursos existentes sin justificación y autorización.

No ejecutes terraform apply ni operaciones destructivas sin revisión explícita.

Terraform debe seguir siendo la fuente de verdad de la infraestructura.

No guardes credenciales, claves privadas, tokens ni secretos dentro del repositorio o del estado de forma insegura.

2.3 Organización de contenedores

Diseña servicios independientes y administrables mediante Docker Compose.

Como referencia, considera:

frontend.
backend.
PostgreSQL.
Redis.
Worker de procesos asíncronos.
Scheduler.
Message broker cuando sea necesario.
Servicio de archivos.
Reverse proxy.
Monitorización.
Logs.
Servicios de telefonía cuando corresponda.

No es obligatorio ejecutar todos estos componentes desde el primer día. Evalúa qué servicios son necesarios para cada etapa.

Utiliza:

Dockerfiles optimizados.
Imágenes reproducibles.
Versiones fijadas.
Healthchecks.
Restart policies.
Límites de recursos.
Redes internas.
Volúmenes persistentes.
Configuración separada por entorno.
Secretos fuera del código.
Logs con rotación.
Actualizaciones controladas.

Mantén separados los archivos de configuración de desarrollo, testing y producción.

Elimina la dependencia de directorios del código fuente montados directamente en producción.

2.4 Escalabilidad progresiva

La arquitectura debe permitir evolucionar de:

Etapa 1: un servidor con Docker Compose.

Etapa 2: optimización de recursos, separación de workers y ampliación vertical de la instancia.

Etapa 3: separación de base de datos, almacenamiento, telefonía y procesamiento intensivo cuando los indicadores lo justifiquen.

Etapa 4: distribución de servicios en varios servidores.

Etapa 5: alta disponibilidad, Multi-AZ y arquitectura regional cuando exista necesidad comercial, técnica o regulatoria.

No adelantes las etapas.

Define métricas para decidir cuándo avanzar: CPU, RAM, latencia, conexiones, IOPS, utilización de disco, colas, throughput, errores, llamadas simultáneas y consumo de recursos.

No permitas que el procesamiento de archivos, los reportes o los trabajos de IA bloqueen la atención de llamadas en tiempo real.

2.5 Continuidad operativa

Aunque inicialmente exista un único servidor, debes contemplar:

Backups externos.
Snapshots.
Restauración probada.
Procedimientos de recuperación.
Migración de instancia.
Exportación de datos.
Recuperación de configuraciones.
Registro de cambios.
Monitorización de disponibilidad.
Procedimientos ante caída del servidor.

La arquitectura inicial no debe ocultar que un único servidor constituye un punto único de falla.

3. VISIÓN DEL PRODUCTO

STUV ENTERPRISE CX será una plataforma empresarial integral para medianas y grandes empresas, corporativos, bancos, instituciones financieras, contact centers y organizaciones de diferentes industrias.

Debe permitir administrar el ciclo completo de relación con los clientes y las operaciones asociadas.

La plataforma tendrá los siguientes dominios:

STUV Platform Core.
STUV Identity & Administration.
STUV Customer 360.
STUV Growth.
STUV Contact Center.
STUV Telecom.
STUV Omnichannel.
STUV Data Ingestion.
STUV Banking Gateway.
STUV Back Office.
STUV Operations.
STUV Workflow.
STUV Revenue.
STUV Intelligence.
STUV AI.
STUV Security & Audit.

Todos los módulos deben compartir una arquitectura coherente, identidad empresarial, permisos, auditoría y contexto multi-tenant.

4. ARQUITECTURA TECNOLÓGICA
4.1 Backend

Tecnologías obligatorias:

Kotlin.
Spring Boot.
Spring WebFlux.
Reactor.
REST APIs.
OpenAPI.
PostgreSQL.
Redis.
JSONB.
Mensajería asíncrona cuando corresponda.

Utiliza programación reactiva correctamente.

No mezcles operaciones bloqueantes con los event loops de WebFlux.

Los procesos pesados de archivos, reportes, conciliaciones y procesamiento de IA deben ejecutarse en workers independientes.

No conviertas automáticamente cada módulo en un microservicio.

Empieza con una arquitectura modular bien delimitada y extrae servicios cuando existan razones medibles.

4.2 Frontend

Tecnologías:

React.
TypeScript.
Arquitectura modular.
Componentes reutilizables.
Gestión centralizada de permisos.
Diseño responsive.
Formularios dinámicos.
Tablas empresariales.
Dashboards.
WebSockets cuando sean necesarios.
Accesibilidad.
Estados de carga y error.
Manejo consistente de sesiones.

El frontend debe ofrecer una experiencia empresarial moderna, consistente y profesional.

Evita interfaces saturadas, navegación confusa, formularios improvisados y pantallas que obliguen a los usuarios a conocer detalles técnicos.

4.3 Base de datos

PostgreSQL será la base de datos transaccional principal.

Utiliza:

Tablas relacionales para entidades estables.
JSONB para estructuras dinámicas.
Tablas de eventos para historial inmutable.
Índices adecuados.
Restricciones de integridad.
Transacciones.
Control de concurrencia.
Migraciones versionadas.
Estrategias de retención.
Auditoría.

No almacenes todo el sistema en un único documento JSON.

No generes una migración por cada columna que un banco o cliente agregue a sus archivos.

5. MULTI-TENANCY Y AISLAMIENTO

STUV ENTERPRISE CX debe ser multi-tenant desde su diseño inicial.

Cada cliente empresarial debe tener un espacio aislado.

Implementa:

Tenant.
Organization.
Institution.
User.
Role.
Permission.
Business Unit.
Department.
Team.
Queue.
Campaign.
Contract.

Los datos de un tenant no pueden quedar disponibles para otro.

Implementa controles de aislamiento en backend, base de datos, almacenamiento, archivos, caché, reportes, eventos y APIs.

Evalúa PostgreSQL Row-Level Security cuando corresponda.

Define tres modalidades de aislamiento:

Pool: infraestructura compartida con aislamiento lógico.

Bridge: infraestructura compartida con recursos dedicados para determinados clientes.

Silo: infraestructura y datos dedicados para clientes que requieran aislamiento superior.

La plataforma debe soportar estos modelos sin crear productos diferentes.

Para bancos y organizaciones reguladas, permite bases de datos o recursos dedicados cuando el contrato y el análisis de riesgo lo requieran.

6. STUV PLATFORM CORE

Construye los servicios compartidos:

Tenant Management.
Organization Management.
Identity.
Authentication.
Authorization.
Role Management.
Permission Management.
Configuration Management.
Audit.
Notifications.
Integration Registry.
Event Management.
API Management.
Feature Flags.
Localization.
Timezone Management.
File Management.
Security Policies.

Todas las funcionalidades deben operar mediante interfaces administrativas y APIs autorizadas.

No debe ser necesario ingresar manualmente a SQL para administrar la plataforma.

7. STUV CUSTOMER 360

Construye un perfil unificado del cliente.

Debe incluir:

Identificación.
Datos de contacto.
Cuentas.
Productos.
Contratos.
Consentimientos.
Interacciones.
Historial de llamadas.
Mensajes.
Correos.
Campañas.
Ventas.
Casos.
Operaciones.
Entregas.
Activaciones.
Reclamaciones.
Compromisos.
Documentos.
Eventos históricos.

Implementa resolución de identidad.

No combines automáticamente registros ambiguos.

Los casos dudosos deben pasar a revisión humana.

Respeta las fronteras de propósito y autorización entre instituciones y tenants.

8. STUV GROWTH

Desarrolla el módulo de CRM, marketing y crecimiento empresarial.

Incluye:

Leads.
Prospects.
Contacts.
Accounts.
Companies.
Opportunities.
Sales Pipeline.
Sales Activities.
Customer Journey.
Marketing Campaigns.
Segmentation.
Landing Pages.
Forms.
Email Marketing.
Marketing Automation.
Lead Scoring.
Attribution.
SEO Management.
Retention.
Customer Acquisition.
Conversion Tracking.
Marketing Analytics.

Permite que marketing y ventas compartan información autorizada con Contact Center.

Cada lead debe tener trazabilidad desde su adquisición hasta su conversión, abandono o retención.

9. STUV CONTACT CENTER

Construye un contact center empresarial omnicanal.

9.1 Agent Desktop

Debe ofrecer un espacio de trabajo único con:

Perfil del cliente.
Información contextual.
Control de llamadas.
Campaña.
Historial.
Formularios dinámicos.
Tipificaciones.
Subtipificaciones.
Notas.
Compromisos.
Seguimientos.
Adjuntos.
Base de conocimiento.
Casos.
Estado del agente.
Métricas individuales.
9.2 Estados del agente

Estados configurables:

Available.
On Call.
Ringing.
Wrap Up.
Break.
Lunch.
Training.
Meeting.
Technical Issue.
Offline.

Los estados deben funcionar mediante una máquina de estados controlada.

Evita transiciones inválidas y registra los cambios.

9.3 Supervisor Console

Incluye:

Supervisión en tiempo real.
Agentes conectados.
Estados.
Llamadas activas.
Colas.
Abandonos.
Niveles de servicio.
Productividad.
Monitoreo.
Evaluación de calidad.
Alertas.
Campañas.
Reportes.
Gestión de carga.
Asignaciones.
Escalamientos.
9.4 Campaign Engine

El constructor de campañas debe ser dinámico y versionado.

Permite configurar:

Cliente.
Producto.
Canal.
Dirección inbound/outbound.
Base de datos.
Cola.
Tipificaciones.
Formularios.
Scripts.
Horarios.
Prioridades.
Reglas.
Estrategia de marcación.
Usuarios.
Skills.
Permisos.
Restricciones.
Indicadores.

Toda configuración debe poder realizarse desde la aplicación.

No depender de SQL para crear o modificar campañas.

9.5 Dialer

Implementa:

Preview Dialing.
Progressive Dialing.
Predictive Dialing.
Power Dialing.
Reglas de contacto.
Gestión de intentos.
Callback.
Priorización.
Distribución de bases.
Control de abandono.
Gestión de disponibilidad.

El predictive dialer debe respetar los límites regulatorios y contractuales, la disponibilidad de agentes, el tiempo de espera, la capacidad de colas y los indicadores operativos.

No debe sacrificar la experiencia del cliente para aumentar artificialmente la productividad.

9.6 Tipificaciones

Las tipificaciones son entidades configurables de primera clase.

Incluye:

Tipificación.
Subtipificación.
Categoría.
Resultado.
Motivo.
Formulario asociado.
Reglas.
Workflow asociado.
Indicadores.
Reportes.
Vigencia.
Versiones.

Las tipificaciones deben poder relacionarse con campañas, productos y procesos.

No permitas tipificaciones huérfanas o que desaparezcan de los reportes por cambios de configuración.

10. STUV TELECOM — TELEFONÍA PROPIA

STUV debe controlar su propia plataforma de telefonía.

No debe depender de un producto terminado de contact center externo para controlar sus operaciones.

Desarrolla un dominio de telecomunicaciones que gestione:

SIP Routing.
SIP Proxy.
Registrar.
SBC.
Call Controller.
SIP Session Management.
RTP Media.
WebRTC Gateway.
Dialer.
Carrier Management.
Trunk Management.
Number Management.
Call Recording.
Call Events.
Call Routing.
Failover.
Health Monitoring.

La orquestación empresarial puede implementarse en Kotlin, pero el plano de señalización y procesamiento de medios debe utilizar componentes especializados y eficientes.

Evalúa motores y componentes de telecomunicaciones especializados, como Kamailio y RTPengine, sin asumir que son una solución completa ni imponerlos sin pruebas.

No utilizar Asterisk como base del producto.

No ejecutar procesamiento intensivo de audio RTP dentro de los event loops de WebFlux.

10.1 Carrier & Trunk Manager

Debe permitir desde la aplicación:

Registrar carriers.
Configurar trunks.
Configurar dominios SIP.
Administrar credenciales.
Configurar IP permitidas.
Configurar puertos.
Administrar números.
Configurar rutas inbound.
Configurar rutas outbound.
Establecer prioridades.
Establecer límites de llamadas.
Realizar pruebas de conectividad.
Consultar errores.
Consultar métricas.
Activar y desactivar rutas.
Consultar auditoría.

No exigir modificaciones manuales de servidores cada vez que se agrega un carrier, una IP o un número.

10.2 Failover

Implementa un sistema de recuperación de rutas.

Debe considerar:

Monitoreo de endpoints.
Health checks.
Redundancia de señalización.
Redundancia de media.
Múltiples endpoints.
Rutas alternativas.
Carriers alternativos contratados.
IPs estáticas previamente autorizadas.
Cambio controlado de rutas.
Validación.
Rollback.
Alertas.
Auditoría.

No asumir que cambiar DNS resuelve una IP que el carrier no ha autorizado.

La recuperación de llamadas nuevas debe diferenciarse de la continuidad de llamadas activas.

La disponibilidad de la red telefónica pública seguirá dependiendo de operadores y carriers externos.

11. STUV OMNICHANNEL

La plataforma debe soportar:

Voz.
WhatsApp.
Email.
SMS.
Web Chat.
Redes sociales.
Video.
Nuevos canales mediante adaptadores.

Todos los canales deben integrarse en el historial autorizado del cliente.

Implementa:

Channel Management.
Conversation Management.
Routing.
Assignment.
Queues.
SLA.
Templates.
Attachments.
Conversation History.
Escalations.
Notifications.
Channel Analytics.

No construyas integraciones rígidas.

Cada canal debe tener una capa de integración independiente y versionada.

12. STUV DATA INGESTION ENGINE

Desarrolla un motor universal para recibir, procesar y validar archivos.

Formatos:

XLSX.
XLS.
CSV.
TXT.
JSON.
XML.
ZIP.
Formatos personalizados.

Componentes:

File Receiver.
Secure Storage.
Archive Extractor.
File Detector.
Schema Detector.
Header Normalizer.
Column Mapper.
Type Validator.
Duplicate Detector.
Data Quality Engine.
Batch Processor.
Exception Manager.
Review Interface.
Reconciliation Engine.
Audit Trail.

Los archivos originales deben conservarse de forma inmutable.

El sistema debe detectar encabezados, hojas, delimitadores, columnas, tipos y estructura.

No convertir identificadores a números automáticamente.

Conservar ceros iniciales.

Detectar encabezados vacíos o duplicados.

No inventar encabezados cuando un TXT no tenga encabezados: debe existir un perfil de importación configurable.

12.1 Template Builder

Permite crear plantillas por institución y versión.

Debe permitir:

Mapear columnas.
Definir campos obligatorios.
Definir tipos.
Definir transformaciones.
Definir validaciones.
Configurar delimitadores.
Seleccionar hojas.
Probar archivos.
Aprobar.
Publicar.
Versionar.
Revertir versiones.

Una plantilla nueva no debe alterar el procesamiento histórico.

13. STUV BANKING GATEWAY

Desarrolla un portal seguro para instituciones bancarias.

Los bancos deben poder ingresar a su propio espacio y:

Subir archivos.
Consultar lotes.
Consultar procesamiento.
Descargar reportes.
Consultar errores.
Revisar registros rechazados.
Corregir información cuando esté autorizado.
Consultar conciliaciones.
Revisar observaciones.
Consultar historial.
Consultar operaciones.
Gestionar usuarios autorizados.
Consultar contratos y campañas asignados.

Cada banco solo podrá consultar sus propios datos.

Canales de recepción:

Portal web.
SFTP.
API.
Email.

El correo electrónico es un medio de transporte, no una prueba de confianza. Implementa validación de remitentes, institución, adjuntos, malware, duplicados y cuarentena de archivos sospechosos.

SFTP debe tener cuentas, claves, permisos y directorios aislados.

Todas las operaciones deben quedar auditadas.

14. STUV BACK OFFICE

Este módulo es crítico.

Debe resolver procesos operativos posteriores a la venta y a la interacción comercial.

Ejemplo:

Una institución bancaria entrega una base con productos vendidos y posteriormente devuelve un archivo con el estado actualizado de cada operación.

El sistema debe:

Recibir el archivo.
Identificar el banco.
Identificar el contrato.
Detectar la plantilla.
Procesar registros.
Validar información.
Identificar operaciones existentes.
Mapear estados.
Registrar cambios.
Generar excepciones.
Crear tareas operativas.
Asignar responsables.
Controlar SLA.
Actualizar estados.
Generar reportes.
14.1 Estados bancarios dinámicos

Cada banco puede tener sus propios estados.

No crear un catálogo universal rígido.

Implementa:

Bank Status.
Status Mapping.
Operational Status.
Commercial Status.
Status Rules.
Status History.
Status Review.

Ejemplos:

New.
Approved.
Delivered.
Visited.
Returned.
Recoordination.
Activated.
Rejected.
Cancelled.

Estos son ejemplos, no un catálogo obligatorio.

Cuando llegue un estado desconocido:

Registrarlo.
Conservar el valor original.
Enviarlo a revisión.
Solicitar mapeo autorizado.
No descartarlo.
No interpretarlo automáticamente mediante IA.
14.2 Gestión de operaciones

Implementa:

Bank Operations.
Fulfillment.
Delivery Management.
Recoordination.
Dispatch.
Case Management.
Exceptions.
Reconciliation.
Operation Events.
Work Items.

La identidad de una operación debe apoyarse en una clave única del banco o una correlación confiable.

No depender únicamente del nombre o documento del cliente.

Los cambios de estado deben conservar el historial.

No sobrescribir eventos históricos.

15. STUV OPERATIONS

Desarrolla un sistema de gestión operativa empresarial.

Incluye:

Task Management.
Work Queues.
Assignment Rules.
Workload Distribution.
SLA Management.
Escalations.
Workforce Management.
Quality Assurance.
Process Monitoring.
Calendar.
Productivity.
Operational Exceptions.
Team Management.

Cada tarea debe contar con:

Responsable.
Estado.
Prioridad.
Fecha.
SLA.
Origen.
Relación con cliente.
Relación con operación.
Historial.
Evidencias.
Resultado.
16. STUV REVENUE

Desarrolla el control de ingresos y elegibilidad de facturación.

No asumas que una venta aprobada equivale a un ingreso facturable.

Las reglas deben ser configurables por contrato, banco, producto y servicio.

Ejemplos:

Aprobación.
Entrega.
Activación.
Hitos.
Comisión variable.
Bonificaciones.
Penalizaciones.
Reversos.
Disputas.
Conciliaciones.

Estados:

Eligible.
Pending Reconciliation.
Approved for Billing.
Invoiced.
Paid.
Disputed.

Implementa:

Contract Management.
Billing Rules.
Eligibility Evaluation.
Billable Operations.
Billing Batches.
Revenue Adjustments.
Audit.

Evita duplicar operaciones facturables.

El módulo debe poder integrarse con sistemas contables externos y no necesariamente reemplazarlos.

17. STUV WORKFLOW & RULES ENGINE

Construye un motor configurable.

Debe permitir crear flujos sin modificar código para cada proceso.

Incluye:

Workflow Builder.
Rules Engine.
Conditions.
Actions.
Approvals.
Escalations.
Timers.
Triggers.
Versioning.
Execution History.
Rollback.

Las reglas críticas deben ser deterministas y auditables.

La IA puede recomendar acciones, pero no debe aprobar automáticamente decisiones financieras, contractuales o regulatorias sin las autorizaciones establecidas.

18. STUV INTELLIGENCE & AI

Desarrolla inteligencia empresarial y automatización.

Incluye:

Executive Dashboards.
Contact Center Analytics.
Marketing Analytics.
Sales Analytics.
Operations Analytics.
Revenue Analytics.
Predictive Analytics.
Anomaly Detection.
Forecasting.
Speech Analytics.
Agent Assist.
Quality Automation.
Lead Scoring.
Campaign Optimization.
Data Quality Insights.
Reconciliation Anomalies.
Operational Bottleneck Detection.

La IA debe ser una herramienta de apoyo y optimización.

No debe sustituir controles, permisos, reglas deterministas ni aprobaciones humanas obligatorias.

Toda recomendación relevante debe tener trazabilidad.

19. ADMINISTRACIÓN EMPRESARIAL SIN SQL

Una de las prioridades centrales del producto es que la administración ocurra desde la aplicación.

Implementa un Enterprise Administration Center.

Debe permitir gestionar:

Tenants.
Organizaciones.
Instituciones.
Usuarios.
Roles.
Permisos.
Equipos.
Campañas.
Colas.
Tipificaciones.
Formularios.
Plantillas.
Workflows.
Reglas.
Carriers.
Trunks.
Números.
IPs.
Integraciones.
Reportes.
Configuraciones.
Bloqueos.
Auditoría.

La creación de usuarios debe activarse después de validar identidad, permisos y políticas.

No depender del turno de otro administrador para activar usuarios.

No requerir intervención manual en SQL.

Todas las configuraciones deben tener:

Versiones.
Tenant.
Actor.
Fecha.
Aprobador cuando corresponda.
Estado.
Historial.
Rollback.
Auditoría.
20. STUV LOCK GOVERNANCE ENGINE

Implementa un sistema de gestión de bloqueos.

Debe controlar:

Record Locks.
Operation Locks.
Campaign Locks.
Import Locks.
Reconciliation Locks.
User Locks.
Resource Locks.
Distributed Locks.

Cada bloqueo debe incluir:

ID.
Tenant.
Recurso.
Tipo.
Servicio responsable.
Proceso.
Solicitante.
Fecha de adquisición.
Expiración.
Renovación.
Estado.
Motivo.
Historial de liberación.

Implementa:

TTL.
Leases.
Fencing Tokens.
Deadlock Prevention.
Expiration Detection.
Safe Release.
Alerts.
Recovery.
Audit.

No uses bloqueos distribuidos para todas las transacciones indiscriminadamente.

21. SEGURIDAD Y CUMPLIMIENTO

Diseña la plataforma alineada con:

ISO/IEC 27001:2022.
ISO 22301.
ISO/IEC 27701.
Ecuador LOPDP.
OWASP ASVS.
OWASP API Security.
NIST Cybersecurity Framework.

La alineación técnica no equivale a certificación.

Implementa:

MFA.
RBAC.
ABAC.
SSO.
OIDC.
TLS.
Cifrado en reposo.
Gestión de secretos.
Rotación de credenciales.
Control de privilegios.
Auditoría.
Retención.
Protección de grabaciones.
Enmascaramiento.
Gestión de incidentes.
Pruebas de penetración.
Control de acceso a archivos.
Protección de APIs.
Seguridad multi-tenant.

Los datos bancarios y personales deben tratarse con controles específicos según su sensibilidad y finalidad.

22. ARQUITECTURA EVENT-DRIVEN

Implementa eventos de negocio cuando aporten valor.

Ejemplos:

LeadCreated.
LeadQualified.
OpportunityWon.
InteractionCompleted.
SaleRegistered.
BankOperationApproved.
BankStatusReceived.
WorkItemCreated.
ProductDelivered.
ProductActivated.
BillingEligibilityGranted.
CampaignPerformanceUpdated.

Cada evento debe incluir:

Event ID.
Tenant ID.
Event Type.
Schema Version.
Occurred At.
Published At.
Correlation ID.
Causation ID.
Entity ID.

Implementa:

Transactional Outbox.
Inbox Deduplication.
Idempotency.
Retries.
Dead Letter Queue.
Event Versioning.
Observability.

No prometas entrega exactamente una vez sin una garantía real de extremo a extremo.

23. ESTRUCTURA DEL PROYECTO

Organiza el repositorio de forma clara y escalable.

Como referencia:

apps/

web
agent-desktop
supervisor-console
backoffice
bank-portal

backend/

platform-core
identity
tenancy
organization
customer
growth
contact-center
campaign
dialer
telephony-control
data-ingestion
bank-integration
back-office
reconciliation
operations
revenue
workflow
reporting
intelligence
audit

infra/

terraform
docker
compose
monitoring
backups
networking
telephony

contracts/

api
events
schemas

docs/

architecture
business
technical
security
operations
deployment
user-guides

tests/

unit
integration
contract
security
performance
end-to-end

Adapta esta estructura al repositorio existente en lugar de imponerla destruyendo su organización actual.

24. METODOLOGÍA DE IMPLEMENTACIÓN

No intentes construir todo simultáneamente.

Trabaja por fases verificables.

FASE 0 — Auditoría del proyecto e infraestructura existente

Inspeccionar repositorio.
Revisar Terraform.
Revisar Docker.
Revisar configuración.
Identificar componentes existentes.
Identificar riesgos.
Documentar estado real.
Proponer plan de trabajo.

FASE 1 — Platform Core

Tenancy.
Identity.
Authorization.
Organization.
Configuration.
Audit.
Base de datos.

FASE 2 — Enterprise Administration

Usuarios.
Roles.
Permisos.
Equipos.
Configuraciones.
Auditoría.
Administración sin SQL.

FASE 3 — Customer 360 + Growth

Clientes.
Contactos.
Leads.
Campañas.
Ventas.
Pipeline.

FASE 4 — Contact Center

Agent Desktop.
Supervisor.
Campaign Engine.
Queues.
Dialer.
Tipificaciones.
Formularios.

FASE 5 — Native Telecom

SIP.
Routing.
Trunks.
Carriers.
Control de llamadas.
Media.
Failover.

FASE 6 — Omnichannel

WhatsApp.
Email.
SMS.
Web Chat.
Redes sociales.
Video.
Adaptadores.

FASE 7 — Data Ingestion + Banking Gateway

Portal bancario.
SFTP.
API.
Email.
Importaciones.
Plantillas.
Validaciones.

FASE 8 — Back Office + Reconciliation

Estados bancarios.
Mapeos.
Operaciones.
Entregas.
Recoordinaciones.
Excepciones.
Conciliación.

FASE 9 — Operations + Workflow

Tareas.
SLA.
Asignaciones.
Workflows.
Reglas.

FASE 10 — Revenue

Contratos.
Elegibilidad.
Conciliación.
Facturación.
Ajustes.

FASE 11 — Intelligence + AI

Dashboards.
Analítica.
Predicciones.
Automatización.
Insights.

FASE 12 — Enterprise Scale

Optimización.
Distribución de servicios.
Aislamiento avanzado.
Escalabilidad.
Infraestructura dedicada.

FASE 13 — Private Cloud / On-premise

Instalación.
Actualizaciones.
Gestión.
Operación.
Seguridad.
Compatibilidad.
25. MVP EMPRESARIAL REAL

El primer MVP debe demostrar un flujo empresarial completo.

Debe permitir:

Crear una empresa.
Crear usuarios.
Administrar permisos.
Crear campañas.
Importar bases.
Gestionar clientes.
Ejecutar interacciones.
Registrar ventas.
Recibir resultados bancarios.
Actualizar estados.
Generar tareas operativas.
Gestionar entregas.
Gestionar activaciones.
Determinar elegibilidad de facturación.
Generar reportes.

No consideres terminado el MVP únicamente porque existan pantallas o endpoints.

Debe funcionar el proceso completo de principio a fin.

26. PRUEBAS Y CALIDAD

Cada módulo debe tener pruebas.

Implementa:

Unit Tests.
Integration Tests.
API Contract Tests.
Security Tests.
Tenant Isolation Tests.
Concurrency Tests.
Performance Tests.
End-to-End Tests.
Backup & Restore Tests.
Deployment Tests.

La meta de más de 10.000 agentes concurrentes requiere pruebas de carga progresivas y mediciones reales.

Mide:

Agentes concurrentes.
Llamadas simultáneas.
Mensajes por segundo.
Eventos por segundo.
Conexiones WebSocket.
Latencia.
CPU.
RAM.
Disco.
IOPS.
Procesamiento de archivos.
Almacenamiento de grabaciones.

No afirmes que la plataforma soporta una capacidad sin pruebas reproducibles que lo demuestren.

27. REGLAS INNEGOCIABLES DEL DESARROLLO
No eliminar funcionalidades previamente definidas.
No crear módulos decorativos que no funcionen.
No utilizar datos ficticios como si fueran producción.
No dejar botones sin funcionalidad.
No dejar formularios sin persistencia.
No implementar permisos únicamente en el frontend.
No depender de SQL manual para administrar procesos.
No mezclar datos entre tenants.
No sobrescribir historiales.
No procesar archivos bancarios sin validación.
No permitir que procesos pesados bloqueen telefonía.
No introducir microservicios sin justificación.
No implementar Multi-AZ inicialmente.
No modificar Terraform existente de manera destructiva.
No almacenar información sensible en el repositorio.
No declarar funcionalidades como terminadas sin probarlas.
No introducir dependencias innecesarias.
No comprometer seguridad por velocidad de desarrollo.
No sustituir reglas de negocio por decisiones autónomas de IA.
No sacrificar la mantenibilidad por completar pantallas rápidamente.
28. FORMA DE TRABAJO DEL AGENTE

Antes de comenzar a desarrollar, inspecciona el proyecto real.

No asumas que la estructura está vacía.

Identifica qué existe, qué funciona, qué está incompleto y qué falta.

Entrega un diagnóstico inicial que contenga:

Estado del repositorio.
Estado de Terraform.
Estado del despliegue Docker.
Estado del backend.
Estado del frontend.
Estado de base de datos.
Arquitectura actual.
Riesgos.
Componentes reutilizables.
Funcionalidades pendientes.
Plan de ejecución priorizado.

Después comienza a implementar por fases.

Para cada fase:

Define el alcance.
Diseña el dominio.
Define los contratos.
Implementa backend.
Implementa frontend.
Implementa persistencia.
Integra permisos.
Implementa auditoría.
Añade pruebas.
Ejecuta validaciones.
Documenta.
Registra lo completado y lo pendiente.

No te detengas en recomendaciones teóricas cuando tengas acceso al repositorio y capacidad para ejecutar el trabajo.

Si una tarea depende de credenciales, servicios externos, decisiones regulatorias o infraestructura no disponible, documenta la dependencia y continúa con lo que sí se puede implementar.

No inventes resultados de pruebas ni afirmes que un servicio externo está conectado cuando no lo está.

29. RESULTADO FINAL ESPERADO

Construir STUV ENTERPRISE CX como una plataforma empresarial integral, modular, segura, multi-tenant, omnicanal y preparada para evolucionar desde una infraestructura inicial sencilla hacia despliegues empresariales distribuidos.

El producto debe ofrecer una experiencia unificada desde marketing y adquisición hasta ventas, atención, operaciones, banca, conciliación, revenue e inteligencia.

Debe poder comercializarse a empresas de diferentes industrias sin desarrollar una versión independiente para cada cliente.

La arquitectura inicial debe ser eficiente en costos, operable por el equipo de STUVVION y suficientemente sólida para producción, sin introducir complejidad innecesaria.

Principio rector:

STUV ENTERPRISE CX no debe limitarse a registrar lo que ocurre dentro de una empresa. Debe conectar, controlar, automatizar, medir y optimizar sus procesos empresariales de principio a fin.

Construye una plataforma empresarial real. No un prototipo visual, no una colección de módulos desconectados y no una demostración superficial.