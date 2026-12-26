package org.stuvvion.cx.contactcenter.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.contactcenter.domain.Campaign
import org.stuvvion.cx.contactcenter.domain.CampaignPlan
import org.stuvvion.cx.contactcenter.domain.CampaignStatus
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.ConfigVersion
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.Direction
import org.stuvvion.cx.contactcenter.domain.Interaction
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.contactcenter.domain.checkPriority
import org.stuvvion.cx.contactcenter.domain.mayCall
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.staleVersion
import org.stuvvion.cx.telecom.api.Telephony

/** Qué pasó con cada cliente del segmento. [already] = ya estaban en la base. */
data class LoadResult(val added: Long, val already: Long, val withoutPhone: Long, val withoutConsent: Long)

/** Campañas de contacto: a quién se llama, quién lo hace, cuándo y cómo se registra. Las de captación de leads son de Growth. */
class ContactCampaignService(
    private val campaigns: ContactCampaignRepository, private val catalog: CatalogRepository, private val desk: DeskRepository, private val customers: Customers,
    private val institutions: Institutions, private val locks: Locks, private val gate: AccessGate, private val journal: ContactJournal, private val telephony: Telephony, private val region: RegionalPolicy, private val clock: Clock,
) : LockTarget {
    suspend fun all(caller: Caller): List<CampaignView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor -> campaigns.all(caller.tenantId, institutions.scope(caller, actor), startOfDay(region, clock.instant())) }

    /** La institución y el código no cambian después: identifican de quién son los datos y los reportes. */
    suspend fun create(caller: Caller, code: String, institutionId: UUID?, plan: CampaignPlan): Campaign = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val normalized = code.trim().uppercase()
        if (!CODE.matches(normalized)) throw InvalidInputException("El código admite de 2 a 30 letras, números, guion o guion bajo.")
        catalog.lock(caller.tenantId)
        val campaign = Campaign(UUID.randomUUID(), institutionId, normalized, CampaignStatus.DRAFT, checked(caller, plan), 1)
        campaigns.insert(caller.tenantId, campaign)
        journal.configured(caller, actor, ConfigKind.CAMPAIGN, campaign.id, campaign.plan.name, campaign.plan, 1, created = true)
        campaign
    }

    suspend fun update(caller: Caller, id: UUID, plan: CampaignPlan, version: Long): Campaign = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        catalog.lock(caller.tenantId)
        val before = visible(caller, actor, id)
        if (before.status == CampaignStatus.FINISHED) throw ConflictException("La campaña ya terminó.")
        if (before.status != CampaignStatus.DRAFT && (plan.direction != before.plan.direction || plan.purpose != before.plan.purpose)) {
            throw ConflictException("La dirección y la finalidad solo se cambian en borrador. Crea otra campaña.")
        }
        val after = before.copy(plan = checked(caller, plan), version = version)
        if (before.status == CampaignStatus.ACTIVE) requireReady(caller, after)
        if (!campaigns.update(caller.tenantId, after)) throw staleVersion()
        journal.configured(caller, actor, ConfigKind.CAMPAIGN, id, after.plan.name, after.plan, version + 1, created = false)
        after.copy(version = version + 1)
    }

    suspend fun changeStatus(caller: Caller, id: UUID, status: CampaignStatus, version: Long): Campaign = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        locks.requireFree(caller, actor, lockType, id)
        catalog.lock(caller.tenantId)
        val before = visible(caller, actor, id)
        if (!before.status.canBecome(status)) throw ConflictException("La campaña no puede pasar a ese estado desde el actual.")
        val after = before.copy(status = status, version = version)
        if (status == CampaignStatus.ACTIVE) requireReady(caller, after)
        if (!campaigns.update(caller.tenantId, after)) throw staleVersion()
        // El estado también cuenta como versión, para que el número siga siendo único.
        journal.configured(caller, actor, ConfigKind.CAMPAIGN, id, after.plan.name, after.plan, version + 1, created = false)
        journal.record(caller, actor, "contact_campaign.status_changed", "contact_campaign", id, mapOf("status" to before.status.name), mapOf("status" to status.name))
        after.copy(version = version + 1)
    }

    suspend fun versions(caller: Caller, id: UUID): List<ConfigVersion> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        catalog.versions(caller.tenantId, ConfigKind.CAMPAIGN, visible(caller, actor, id).id)
    }

    // ---- base ----
    /** Añade los clientes de un segmento, o los de un archivo ya importado ([batchId]), que se pueden llamar para la finalidad de la campaña. Repetirlo solo añade los nuevos. */
    suspend fun load(caller: Caller, id: UUID, segmentId: UUID?, batchId: UUID?, priority: Int): LoadResult = gate.allow(caller, Permission.CONTACT_MANAGE) { actor ->
        if (Permission.CUSTOMERS_READ !in actor.permissions) throw ForbiddenOperationException("Para cargar la base necesitas ver los clientes.")
        val campaign = visible(caller, actor, id)
        if (campaign.plan.direction != Direction.OUTBOUND) throw ConflictException("Solo las campañas de salida tienen base de clientes.")
        if (campaign.status == CampaignStatus.FINISHED) throw ConflictException("La campaña ya terminó.")
        if ((segmentId == null) == (batchId == null)) throw InvalidInputException("Elige un segmento o un archivo importado.")
        checkPriority(priority)
        locks.requireFree(caller, actor, lockType, id)
        val now = clock.instant()
        var result = LoadResult(0, 0, 0, 0)
        var after: UUID? = null
        do {
            val page = if (segmentId != null) customers.segmentReach(caller, actor, segmentId, campaign.institutionId, campaign.plan.purpose, after, PAGE)
            else customers.batchReach(caller, actor, batchId!!, campaign.institutionId, campaign.plan.purpose, after, PAGE)
            val (reachable, silent) = page.partition { it.phones.isNotEmpty() }
            val (allowed, refused) = reachable.partition { mayCall(campaign.plan.purpose, it.consent) }
            val added = if (allowed.isEmpty()) 0 else campaigns.load(caller.tenantId, id, allowed.map { it.customer.id }, priority, now)
            result = LoadResult(result.added + added, result.already + allowed.size - added, result.withoutPhone + silent.size, result.withoutConsent + refused.size)
            after = page.lastOrNull()?.customer?.id
        } while (page.size == PAGE)
        journal.record(caller, actor, "contact_campaign.contacts_loaded", "contact_campaign", id, after = mapOf("segmentId" to segmentId, "batchId" to batchId, "result" to result))
        result
    }

    suspend fun contacts(caller: Caller, id: UUID, status: ContactStatus?, after: UUID?, limit: Int): List<ContactView> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        campaigns.contacts(caller.tenantId, visible(caller, actor, id).id, status, after, limit.coerceIn(1, 200))
    }

    /** Pone una llamada entrante en la cola de la campaña. Para las que atiende un teléfono externo; las de la central entran solas. */
    suspend fun enqueue(caller: Caller, id: UUID, phone: String, customerId: UUID?): InteractionView = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val campaign = visible(caller, actor, id)
        if (campaign.plan.direction != Direction.INBOUND || campaign.status != CampaignStatus.ACTIVE) throw ConflictException("Solo una campaña de entrada activa recibe llamadas.")
        val customer = customerId?.let { customers.find(caller.tenantId, it)?.takeIf { c -> c.institutionId == campaign.institutionId } ?: throw InvalidInputException("No existe ese cliente en la misma institución.") }
        val interaction = Interaction(
            UUID.randomUUID(), campaign.institutionId, id, campaign.plan.queueId, Direction.INBOUND, null, customer?.id, normalizedPhone(phone), InteractionStatus.WAITING, null, clock.instant(), queued = true,
        )
        desk.insert(caller.tenantId, interaction)
        journal.record(caller, actor, "interaction.enqueued", "interaction", interaction.id, after = mapOf("campaignId" to id))
        desk.find(caller.tenantId, interaction.id)!!
    }

    // ---- interno ----
    override val lockKind get() = LockKind.CAMPAIGN
    override val lockType get() = "contact_campaign"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.CONTACT_MANAGE)
        return visible(caller, actor, lockId(id)).let { Lockable(it.id.toString(), it.plan.name) }
    }

    private suspend fun checked(caller: Caller, plan: CampaignPlan): CampaignPlan {
        if (catalog.queues(caller.tenantId).none { it.id == plan.queueId }) throw InvalidInputException("No existe esa cola.")
        val roots = catalog.dispositions(caller.tenantId).filter { it.plan.parentId == null }.map { it.id }.toSet()
        if (!roots.containsAll(plan.dispositionIds)) throw InvalidInputException("Elige tipificaciones principales que existan.")
        return plan.checked()
    }

    /** Sin esto, quien atiende no podría recibir o cerrar una llamada. */
    private suspend fun requireReady(caller: Caller, campaign: Campaign) {
        val plan = campaign.plan
        if (plan.direction == Direction.OUTBOUND && plan.strategy.needsTelephony && !telephony.hasRoute(caller.tenantId, campaign.id)) {
            throw ConflictException("Esa forma de marcar necesita la telefonía propia. Configura antes una ruta de salida o usa vista previa o progresiva.")
        }
        val queue = catalog.queues(caller.tenantId).first { it.id == plan.queueId }.plan
        if (!queue.active || queue.agentIds.isEmpty()) throw ConflictException("La cola de la campaña debe estar activa y tener al menos una persona.")
        if (catalog.dispositions(caller.tenantId).none { it.id in plan.dispositionIds && it.plan.active }) throw ConflictException("La campaña necesita al menos una tipificación activa.")
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Campaign =
        campaigns.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe esa campaña.")

    private companion object {
        val CODE = Regex("[A-Z0-9_-]{2,30}")
        const val PAGE = 1000
    }
}
