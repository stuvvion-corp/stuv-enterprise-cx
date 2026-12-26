package org.stuvvion.cx.identity.api

import java.util.UUID
import org.stuvvion.cx.shared.application.Profile
import org.stuvvion.cx.shared.domain.Caller

/** Catálogo de permisos. El código es el que se guarda en los roles: no cambiarlo sin migrar. */
enum class Permission(val code: String, val description: String) {
    MEMBERS_READ("members.read", "Ver las personas y sus roles"),
    MEMBERS_MANAGE("members.manage", "Invitar, suspender y asignar roles a personas"),
    ROLES_READ("roles.read", "Ver los roles y sus permisos"),
    ROLES_MANAGE("roles.manage", "Crear, editar y eliminar roles"),
    ORGANIZATION_READ("organization.read", "Ver la estructura y las instituciones"),
    ORGANIZATION_MANAGE("organization.manage", "Editar la estructura, los equipos y las instituciones"),
    CONFIGURATION_READ("configuration.read", "Ver la configuración y su historial"),
    CONFIGURATION_MANAGE("configuration.manage", "Cambiar y revertir la configuración"),
    CONFIGURATION_APPROVE("configuration.approve", "Aprobar o rechazar cambios de configuración de otras personas"),
    AUDIT_READ("audit.read", "Consultar la auditoría"),
    SECURITY_READ("security.read", "Ver las reglas de acceso y el inicio de sesión de la empresa"),
    SECURITY_MANAGE("security.manage", "Configurar las reglas de acceso y el inicio de sesión de la empresa"),
    INCIDENTS_MANAGE("incidents.manage", "Atender alertas y gestionar incidentes de seguridad"),
    PRIVACY_MANAGE("privacy.manage", "Atender lo que las personas piden sobre sus datos: entregarlos, corregirlos o eliminarlos"),
    LOCKS_READ("locks.read", "Ver quién tiene bloqueado qué y su historial"),
    LOCKS_MANAGE("locks.manage", "Liberar a la fuerza bloqueos de otras personas"),
    INSTITUTIONS_ALL("institutions.all", "Ver los datos comerciales de todas las instituciones"),
    CUSTOMERS_READ("customers.read", "Ver los clientes y su historial"),
    CUSTOMERS_MANAGE("customers.manage", "Crear y editar clientes, consentimientos y segmentos"),
    CUSTOMERS_SENSITIVE("customers.sensitive", "Ver completos los documentos y números de cuenta"),
    CUSTOMERS_MERGE("customers.merge", "Resolver posibles clientes duplicados"),
    GROWTH_READ("growth.read", "Ver campañas, leads, oportunidades, ventas y actividades"),
    CAMPAIGNS_MANAGE("campaigns.manage", "Crear y editar campañas, páginas web, automatizaciones y etapas de venta"),
    LEADS_MANAGE("leads.manage", "Registrar, calificar y convertir leads"),
    SALES_MANAGE("sales.manage", "Gestionar oportunidades, ventas y actividades"),
    EVENTS_MANAGE("events.manage", "Ver y reintentar los eventos internos que fallaron"),
    CONTACT_AGENT("contact.agent", "Atender y hacer llamadas en el Contact Center"),
    CONTACT_SUPERVISE("contact.supervise", "Supervisar agentes, colas e interacciones, y evaluar su calidad"),
    CONTACT_MANAGE("contact.manage", "Configurar colas, tipificaciones, formularios y campañas de contacto"),
    TELEPHONY_READ("telephony.read", "Ver carriers, troncales, números, rutas y el estado de la telefonía"),
    TELEPHONY_MANAGE("telephony.manage", "Configurar carriers, troncales, números y rutas, y hacer llamadas de prueba"),
    CALLS_MONITOR("calls.monitor", "Escuchar llamadas en curso e intervenir en ellas"),
    RECORDINGS_LISTEN("recordings.listen", "Escuchar las grabaciones de las llamadas"),
    CHANNELS_MANAGE("channels.manage", "Configurar los canales de mensajería, sus claves y las plantillas"),
    INGESTION_READ("ingestion.read", "Ver los lotes de archivos, sus registros y las plantillas"),
    INGESTION_OPERATE("ingestion.operate", "Subir archivos, corregir registros y aprobar o descartar lotes"),
    INGESTION_TEMPLATES("ingestion.templates", "Crear y editar plantillas de importación"),
    INGESTION_APPROVE("ingestion.approve", "Aprobar y publicar plantillas de importación"),
    INGESTION_CHANNELS("ingestion.channels", "Configurar los canales de recepción y liberar archivos en cuarentena"),
    BANK_PORTAL("bank.portal", "Portal bancario: consultar los archivos y resultados de su institución"),
    BANK_UPLOAD("bank.upload", "Portal bancario: subir archivos"),
    BANK_CORRECT("bank.correct", "Portal bancario: corregir registros rechazados"),
    BANK_USERS("bank.users", "Portal bancario: gestionar las personas autorizadas de su institución"),
    BANK_BILLING("bank.billing", "Portal bancario: ver los contratos y lo facturado a su institución, y objetar cobros"),
    BACKOFFICE_READ("backoffice.read", "Ver las operaciones de los bancos, sus entregas, excepciones y conciliaciones"),
    BACKOFFICE_OPERATE("backoffice.operate", "Coordinar entregas, resolver excepciones y unir operaciones con ventas"),
    BACKOFFICE_STATUSES("backoffice.statuses", "Definir los estados de las operaciones y a cuál equivale cada estado de un banco"),
    BACKOFFICE_RECONCILE("backoffice.reconcile", "Conciliar las ventas con lo que reporta cada banco"),
    CASES_WORK("cases.work", "Abrir, anotar y resolver casos de los clientes"),
    REVENUE_READ("revenue.read", "Ver contratos, cobros, lotes de facturación y resultados"),
    REVENUE_CONTRACTS("revenue.contracts", "Crear y editar contratos y lo que se cobra en ellos"),
    REVENUE_BILL("revenue.bill", "Preparar lotes de facturación, registrar facturas y pagos, proponer ajustes y abrir objeciones"),
    REVENUE_APPROVE("revenue.approve", "Publicar contratos, aprobar lotes y ajustes, y resolver objeciones"),
    TASKS_WORK("tasks.work", "Recibir tareas y trabajar las de sus colas"),
    TASKS_SUPERVISE("tasks.supervise", "Ver todas las tareas, asignarlas, cambiar su prioridad y consultar la productividad"),
    TASKS_MANAGE("tasks.manage", "Configurar las colas de trabajo, sus plazos y los feriados"),
    INTELLIGENCE_READ("intelligence.read", "Ver los tableros, pronósticos y hallazgos de las áreas a las que ya tiene acceso"),
    INTELLIGENCE_DECIDE("intelligence.decide", "Aceptar o descartar los hallazgos y abrir tareas a partir de ellos"),
    WORKFLOWS_READ("workflows.read", "Ver los flujos y sus ejecuciones"),
    WORKFLOWS_MANAGE("workflows.manage", "Diseñar flujos, y detener o reintentar ejecuciones"),
    WORKFLOWS_PUBLISH("workflows.publish", "Publicar, activar y desactivar flujos"),
    INTEGRATIONS_MANAGE("integrations.manage", "Conectar otros sistemas: avisos por webhook y claves de API"),
    APPROVALS_DECIDE("approvals.decide", "Aprobar o rechazar lo que piden los flujos"),
    BROADCASTS_MANAGE("broadcasts.manage", "Escribir envíos masivos de correo, SMS y WhatsApp"),
    BROADCASTS_SEND("broadcasts.send", "Lanzar, pausar y cancelar envíos masivos"),
    KNOWLEDGE_READ("knowledge.read", "Consultar la base de conocimiento"),
    KNOWLEDGE_MANAGE("knowledge.manage", "Escribir los artículos de la base de conocimiento"),
    KNOWLEDGE_PUBLISH("knowledge.publish", "Publicar, archivar y restaurar los artículos");

    /** Pensado para personas de una institución externa. */
    val portal get() = code.startsWith("bank.")

    /** Da acceso a datos delicados o permite cambiar quién puede qué: son los que protege el segundo paso cuando no se exige a todos. */
    val privileged get() = this in PRIVILEGED

    companion object {
        private val PRIVILEGED by lazy {
            setOf(
                MEMBERS_MANAGE, ROLES_MANAGE, CONFIGURATION_MANAGE, CONFIGURATION_APPROVE, SECURITY_MANAGE, PRIVACY_MANAGE, AUDIT_READ, CUSTOMERS_SENSITIVE, TELEPHONY_MANAGE, CALLS_MONITOR, RECORDINGS_LISTEN,
                CHANNELS_MANAGE, INGESTION_OPERATE, INGESTION_APPROVE, INGESTION_CHANNELS, BANK_UPLOAD, BANK_CORRECT, BANK_USERS, BACKOFFICE_RECONCILE, REVENUE_APPROVE, WORKFLOWS_PUBLISH,
            )
        }
        private val byCode = entries.associateBy { it.code }
        fun of(code: String): Permission? = byCode[code]
    }
}

/** Persona activa en CX, con sus permisos vigentes en esta transacción. */
data class Actor(val memberId: UUID, val email: String, val displayName: String, val permissions: Set<Permission>)

/** Puerta de toda operación: abre la transacción del tenant, comprueba a la persona y su permiso y ejecuta. */
interface AccessGate {
    suspend fun <T> allow(caller: Caller, permission: Permission, action: suspend (Actor) -> T): T
    /** Basta con uno de [permissions]. */
    suspend fun <T> allowAny(caller: Caller, permissions: Set<Permission>, action: suspend (Actor) -> T): T
}

enum class Membership { NONE, INVITED, ACTIVE, SUSPENDED }

enum class SecondStepNeed { NONE, ENROLL, VERIFY }

/** [actor] solo existe cuando la persona está activa. [companyCode] = debe entrar con el proveedor de su empresa, y todavía no lo hizo. */
data class Standing(val membership: Membership, val actor: Actor? = null, val secondStep: SecondStepNeed = SecondStepNeed.NONE, val companyCode: String? = null)

data class PersonRef(val id: UUID, val name: String)

data class Invitee(val email: String, val displayName: String)

/** Tipo del evento que pide avisar a una persona invitada. */
const val INVITATION_EVENT = "member.invited"

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Directory {
    /** La persona, solo mientras su invitación siga pendiente. */
    suspend fun pendingInvitation(tenantId: UUID, memberId: UUID): Invitee?
    /** Personas activas, distintas de [except], que tienen [permission]. */
    suspend fun othersWith(tenantId: UUID, permission: Permission, except: UUID): Int
    /** Permisos de la persona, o null si no existe o está suspendida. */
    suspend fun permissionsOf(tenantId: UUID, memberId: UUID): Set<Permission>?
    /** Personas no suspendidas que tienen [permission], por nombre. */
    suspend fun peopleWith(tenantId: UUID, permission: Permission): List<PersonRef>
    /** Personas no suspendidas. */
    suspend fun present(tenantId: UUID): Set<UUID>
    /** La persona tiene activa la verificación en dos pasos. */
    suspend fun secondStepActive(tenantId: UUID, memberId: UUID): Boolean
    /** La persona existe y no está suspendida. */
    suspend fun canLead(tenantId: UUID, memberId: UUID): Boolean
}

data class PortalRole(val id: UUID, val name: String, val permissions: List<String>)
data class PortalPerson(val id: UUID, val email: String, val displayName: String, val status: Membership, val roles: List<PersonRef>, val version: Long)

/** Personas de instituciones externas: las que solo tienen permisos del portal bancario. Quien llama ya comprobó el permiso y la institución, dentro de la transacción del tenant. */
interface PortalPeople {
    /** Roles hechos solo de permisos del portal que quien actúa puede conceder. */
    suspend fun portalRoles(caller: Caller, actor: Actor): List<PortalRole>
    /** De [ids], las que son del portal. */
    suspend fun portalPeople(tenantId: UUID, ids: Set<UUID>): List<PortalPerson>
    suspend fun invitePortalPerson(caller: Caller, actor: Actor, email: String, displayName: String, roleIds: Set<UUID>): PortalPerson
    suspend fun setPortalAccess(caller: Caller, actor: Actor, id: UUID, enabled: Boolean, version: Long): PortalPerson
}

/** Para el contexto de tenants. Se llama dentro de su transacción. */
interface Memberships {
    suspend fun standing(caller: Caller): Standing
    suspend fun isInvited(tenantId: UUID, email: String): Boolean
    suspend fun enrollFirstAdministrator(caller: Caller, profile: Profile): Actor
}
