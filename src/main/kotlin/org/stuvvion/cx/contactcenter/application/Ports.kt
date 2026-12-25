package org.stuvvion.cx.contactcenter.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.contactcenter.domain.Agent
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.Campaign
import org.stuvvion.cx.contactcenter.domain.CampaignContact
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.ConfigVersion
import org.stuvvion.cx.contactcenter.domain.Configured
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.DialStats
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.DispositionResult
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.Interaction
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.contactcenter.domain.PausePlan
import org.stuvvion.cx.contactcenter.domain.QueuePlan
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Guardar devuelve false si la versión ya no es la que se leyó. */
interface CatalogRepository {
    suspend fun queues(tenantId: UUID): List<Configured<QueuePlan>>
    suspend fun insertQueue(tenantId: UUID, queue: Configured<QueuePlan>)
    suspend fun updateQueue(tenantId: UUID, queue: Configured<QueuePlan>): Boolean

    suspend fun forms(tenantId: UUID): List<Configured<FormPlan>>
    suspend fun insertForm(tenantId: UUID, form: Configured<FormPlan>)
    suspend fun updateForm(tenantId: UUID, form: Configured<FormPlan>): Boolean

    suspend fun dispositions(tenantId: UUID): List<Configured<DispositionPlan>>
    suspend fun insertDisposition(tenantId: UUID, disposition: Configured<DispositionPlan>)
    suspend fun updateDisposition(tenantId: UUID, disposition: Configured<DispositionPlan>): Boolean

    suspend fun pauses(tenantId: UUID): List<Configured<PausePlan>>
    suspend fun insertPause(tenantId: UUID, pause: Configured<PausePlan>)
    suspend fun updatePause(tenantId: UUID, pause: Configured<PausePlan>): Boolean

    suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant)
    suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion>
    /** Pone en fila los cambios de configuración que dependen unos de otros. */
    suspend fun lock(tenantId: UUID)
}

/** [contacts] cuenta la base por estado; [successes] y [successesToday], los contactos con éxito, para comparar con las metas. */
data class CampaignView(val campaign: Campaign, val contacts: Map<ContactStatus, Long>, val successes: Long = 0, val successesToday: Long = 0)
data class ContactView(val contact: CampaignContact, val customerName: String, val agentName: String?)

interface ContactCampaignRepository {
    /** [today] = cuándo empezó el día en el espacio. */
    suspend fun all(tenantId: UUID, scope: InstitutionScope, today: Instant): List<CampaignView>
    suspend fun find(tenantId: UUID, id: UUID): Campaign?
    /** Las activas que marcan solas, por prioridad. */
    suspend fun dialers(tenantId: UUID): List<Campaign>
    suspend fun insert(tenantId: UUID, campaign: Campaign)
    suspend fun update(tenantId: UUID, campaign: Campaign): Boolean
    /** Campañas activas que atiende quien pertenece a su cola y tiene sus habilidades. */
    suspend fun workableBy(tenantId: UUID, agent: Agent, scope: InstitutionScope): List<Campaign>

    /** Añade a la base los clientes que no estaban. Devuelve cuántos entraron. */
    suspend fun load(tenantId: UUID, campaignId: UUID, customers: List<UUID>, priority: Int, at: Instant): Long
    suspend fun contacts(tenantId: UUID, campaignId: UUID, status: ContactStatus?, after: UUID?, limit: Int): List<ContactView>
}

data class AgentView(val memberId: UUID, val name: String, val skills: Set<String>)
data class InteractionView(
    val interaction: Interaction, val campaignName: String, val queueName: String, val customerName: String?, val agentName: String?, val dispositionName: String?, val reviewScore: Int?,
)

/** Todo lo que cambia mientras se atiende. Orden de bloqueo: agente, interacción, contacto. */
interface DeskRepository {
    /** Bloquea a la persona; la crea fuera de línea si es su primera vez. */
    suspend fun lockAgent(tenantId: UUID, memberId: UUID, now: Instant): Agent
    /** La primera de [candidates] que sigue disponible y nadie tiene bloqueada, ya bloqueada. No espera a nadie. */
    suspend fun lockFirstFree(tenantId: UUID, candidates: List<UUID>): Agent?
    suspend fun saveSkills(tenantId: UUID, memberId: UUID, skills: Set<String>)
    suspend fun skills(tenantId: UUID): Map<UUID, Set<String>>
    /** Guarda el estado y, si cambió, lo añade al historial. */
    suspend fun saveState(tenantId: UUID, agent: Agent, by: String)
    suspend fun seen(tenantId: UUID, memberId: UUID, now: Instant)
    suspend fun seenSince(tenantId: UUID, since: Instant): Set<UUID>
    /** Bloquea a quienes dejaron de responder o no aceptaron a tiempo lo que se les ofreció. */
    suspend fun lockAbsent(tenantId: UUID, now: Instant): List<Agent>

    /** Quién la está ayudando, o con quién habla. */
    suspend fun helperOf(tenantId: UUID, memberId: UUID): UUID?
    /** Las personas conectadas ahora, por nombre. */
    suspend fun colleagues(tenantId: UUID, seenAfter: Instant): List<Colleague>

    /** Lo que la persona tiene entre manos, bloqueado. */
    suspend fun lockWorkOf(tenantId: UUID, memberId: UUID): Interaction?
    /** Lo mismo, solo para mostrarlo. */
    suspend fun workOf(tenantId: UUID, memberId: UUID): InteractionView?
    suspend fun nameOf(tenantId: UUID, memberId: UUID): String
    suspend fun lock(tenantId: UUID, interactionId: UUID): Interaction?
    suspend fun find(tenantId: UUID, interactionId: UUID): InteractionView?
    suspend fun insert(tenantId: UUID, interaction: Interaction)
    suspend fun update(tenantId: UUID, interaction: Interaction)

    /** Siguiente llamada en espera para esta persona. La toma una sola persona. Las que pasan por la central solo las recibe quien tiene su línea en el mismo [node]. */
    suspend fun nextWaiting(tenantId: UUID, agent: Agent, scope: InstitutionScope, node: String?): Interaction?
    /** false = otra réplica está marcando ahora para este espacio. */
    suspend fun lockDialer(tenantId: UUID): Boolean
    /** Las que el sistema está marcando en una campaña. */
    suspend fun dialing(tenantId: UUID, campaignId: UUID): Int
    /** Las que se marcaron por la central, a mano o solas. */
    suspend fun dialedSince(tenantId: UUID, campaignId: UUID, since: Instant): Int
    suspend fun dialStats(tenantId: UUID, campaignId: UUID, since: Instant): DialStats
    /** Disponibles de la cola, de quien lleva más tiempo esperando a quien menos. */
    suspend fun available(tenantId: UUID, queueId: UUID, seenAfter: Instant): List<UUID>
    /** Compromiso más antiguo que toca cumplir ahora en alguna de [campaigns]. */
    suspend fun nextPromise(tenantId: UUID, memberId: UUID, campaigns: Set<UUID>, now: Instant): CampaignContact?
    /** Siguiente contacto de la base que toca llamar ahora, por prioridad. */
    suspend fun nextContact(tenantId: UUID, campaignId: UUID, now: Instant): CampaignContact?
    suspend fun lockContact(tenantId: UUID, id: UUID): CampaignContact?
    suspend fun lockContact(tenantId: UUID, campaignId: UUID, customerId: UUID): CampaignContact?
    suspend fun insert(tenantId: UUID, contact: CampaignContact)
    suspend fun update(tenantId: UUID, contact: CampaignContact)
    /** Compromisos pendientes de la persona, por fecha. */
    suspend fun promises(tenantId: UUID, memberId: UUID, limit: Int): List<ContactView>
    suspend fun day(tenantId: UUID, memberId: UUID, since: Instant): AgentDay
}

data class Colleague(val memberId: UUID, val name: String, val state: AgentState)

/** Tiempos en segundos; null = todavía no hay nada que promediar. */
data class AgentDay(val closed: Long, val successes: Long, val averageTalk: Long?, val averageWrapUp: Long?)

/** [onSwitch] = su llamada pasa por la central, así que se puede escuchar. */
data class LiveAgent(
    val memberId: UUID, val name: String, val state: AgentState, val pauseName: String?, val pauseMaxMinutes: Int?, val since: Instant, val interactionId: UUID?, val campaignName: String?, val customerName: String?,
    val onSwitch: Boolean,
)
/** Lo de hoy, salvo [waiting] y [oldest], que son de este momento. [inTime] = atendidas dentro del nivel de servicio. */
data class LiveQueue(val queueId: UUID, val name: String, val slaSeconds: Int, val slaTarget: Int, val waiting: Long, val oldest: Instant?, val answered: Long, val inTime: Long, val abandoned: Long)

data class InteractionFilter(
    val status: InteractionStatus? = null, val campaignId: UUID? = null, val agentId: UUID? = null, val dispositionId: UUID? = null, val customers: Set<UUID>? = null,
)

data class DispositionTotal(val dispositionId: UUID, val name: String, val parentName: String?, val category: String?, val active: Boolean, val count: Long)
data class AgentTotal(val memberId: UUID, val name: String, val closed: Long, val successes: Long, val averageTalk: Long?, val averageWrapUp: Long?, val quality: Long?)
data class CampaignTotal(val campaignId: UUID, val name: String, val direction: Direction, val closed: Long, val results: Map<DispositionResult, Long>, val abandoned: Long)
data class StateTotal(val memberId: UUID, val name: String, val state: AgentState, val pauseName: String?, val seconds: Long)

data class Report(val campaigns: List<CampaignTotal>, val dispositions: List<DispositionTotal>, val agents: List<AgentTotal>, val states: List<StateTotal>)

data class Review(val score: Int, val comment: String, val reviewedBy: String, val reviewedAt: Instant)

interface SupervisionRepository {
    suspend fun agents(tenantId: UUID, scope: InstitutionScope): List<LiveAgent>
    suspend fun queues(tenantId: UUID, scope: InstitutionScope, since: Instant): List<LiveQueue>
    suspend fun interactions(tenantId: UUID, scope: InstitutionScope, filter: InteractionFilter, after: UUID?, limit: Int): List<InteractionView>
    suspend fun review(tenantId: UUID, interactionId: UUID): Review?
    suspend fun insertReview(tenantId: UUID, interactionId: UUID, review: Review)
    suspend fun report(tenantId: UUID, scope: InstitutionScope, since: Instant, now: Instant): Report
}
