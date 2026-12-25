package org.stuvvion.cx.revenue.application

import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.backoffice.api.OperationHistories
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.revenue.domain.Contract
import org.stuvvion.cx.revenue.domain.ContractPlan
import org.stuvvion.cx.revenue.domain.ContractTerms
import org.stuvvion.cx.revenue.domain.ContractVersion
import org.stuvvion.cx.revenue.domain.RevenueLine
import org.stuvvion.cx.revenue.domain.VersionStatus
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class ContractDraft(val effectiveOn: LocalDate, val plan: ContractPlan)

/** Contratos y sus condiciones. Las publicadas no cambian: para cambiar algo se publica otra versión que rige desde una fecha. */
class ContractService(
    private val contracts: ContractRepository, private val ledger: LedgerRepository, private val rating: RatingService, private val histories: OperationHistories, private val institutions: Institutions, private val approvals: ApprovalPolicy,
    private val gate: AccessGate, private val journal: RevenueJournal, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<ContractView> = viewing(caller) { reach -> contracts.all(caller.tenantId, reach, rating.today()).map { it.shownTo(reach) } }

    suspend fun detail(caller: Caller, id: UUID): ContractDetail = viewing(caller) { reach -> detail(caller, reach, id) }

    /** Los estados que pueden hacer cobrable una operación, además de los hitos. */
    suspend fun statuses(caller: Caller): Map<UUID, String> = gate.allowAny(caller, Reach.STAFF) { histories.statuses(caller.tenantId) }

    suspend fun create(caller: Caller, institutionId: UUID?, code: String, name: String, draft: ContractDraft): ContractDetail = gate.allow(caller, Permission.REVENUE_CONTRACTS) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val contract = Contract(UUID.randomUUID(), institutionId, requiredText(code, "Número de contrato", 60), requiredText(name, "Nombre", 120), 1)
        val version = version(caller, actor, 1, draft)
        contracts.insert(caller.tenantId, contract)
        contracts.insert(caller.tenantId, contract.id, version)
        journal.record(caller, actor, "contract.created", TYPE, contract.id, null, mapOf("institutionId" to institutionId, "code" to contract.code, "name" to contract.name, "effectiveOn" to version.effectiveOn.toString()))
        detail(caller, actor, contract.id)
    }

    suspend fun rename(caller: Caller, id: UUID, code: String, name: String, version: Long): ContractDetail = gate.allow(caller, Permission.REVENUE_CONTRACTS) { actor ->
        val before = visible(caller, actor, id)
        val after = before.copy(code = requiredText(code, "Número de contrato", 60), name = requiredText(name, "Nombre", 120), version = version)
        if (!contracts.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "contract.renamed", TYPE, id, mapOf("code" to before.code, "name" to before.name), mapOf("code" to after.code, "name" to after.name))
        detail(caller, actor, id)
    }

    /** Guarda el borrador: lo crea si no lo hay. Lo que rige no cambia hasta publicarlo. */
    suspend fun save(caller: Caller, id: UUID, draft: ContractDraft, version: Long): ContractDetail = editing(caller, id, version, Permission.REVENUE_CONTRACTS) { actor, _, versions ->
        val before = versions.find { it.status == VersionStatus.DRAFT }
        val after = version(caller, actor, before?.number ?: (versions.maxOf { it.number } + 1), draft)
        if (before == null) contracts.insert(caller.tenantId, id, after) else contracts.update(caller.tenantId, id, after)
        journal.record(caller, actor, "contract.drafted", TYPE, id, null, mapOf("number" to after.number, "effectiveOn" to after.effectiveOn.toString()))
    }

    suspend fun discard(caller: Caller, id: UUID, version: Long): ContractDetail = editing(caller, id, version, Permission.REVENUE_CONTRACTS) { actor, _, versions ->
        val draft = draftOf(versions)
        contracts.update(caller.tenantId, id, draft.copy(status = VersionStatus.DISCARDED, decidedEmail = actor.email, decidedAt = clock.instant()))
        journal.record(caller, actor, "contract.discarded", TYPE, id, null, mapOf("number" to draft.number))
    }

    /** Desde aquí rige, también para lo ya ocurrido desde su fecha: las diferencias se anotan en el libro. */
    suspend fun publish(caller: Caller, id: UUID, version: Long): ContractDetail = editing(caller, id, version, Permission.REVENUE_APPROVE) { actor, contract, versions ->
        val draft = draftOf(versions)
        if (approvals.secondPersonRequired() && draft.createdBy == actor.memberId) throw ForbiddenOperationException("Otra persona tiene que publicar lo que preparaste.")
        val terms = publishable(caller, contract, versions, draft)
        contracts.published(caller.tenantId).find { it.contractId != id && it.overlaps(terms) }?.let { other ->
            val code = contracts.find(caller.tenantId, other.contractId)!!.code
            throw ConflictException("El contrato $code ya cobra esos productos en esas fechas. Una operación no puede cobrarse por dos contratos.")
        }
        contracts.update(caller.tenantId, id, draft.copy(status = VersionStatus.PUBLISHED, decidedEmail = actor.email, decidedAt = clock.instant()))
        ledger.queueInstitution(caller.tenantId, contract.institutionId)
        journal.record(caller, actor, "contract.published", TYPE, id, null, mapOf("number" to draft.number, "effectiveOn" to draft.effectiveOn.toString(), "preparedBy" to draft.createdEmail))
    }

    /** Qué movimientos anotaría el borrador si se publicara ahora. No escribe nada. */
    suspend fun preview(caller: Caller, id: UUID): ContractPreview = gate.allowAny(caller, setOf(Permission.REVENUE_CONTRACTS, Permission.REVENUE_APPROVE)) { actor ->
        val contract = visible(caller, actor, id)
        val versions = contracts.versions(caller.tenantId, id)
        val terms = contracts.published(caller.tenantId).filter { it.contractId != id } + publishable(caller, contract, versions, draftOf(versions))
        val lines = ArrayList<RevenueLine>()
        var examined = 0
        var last: UUID? = null
        while (examined < PREVIEW) {
            val ids = ledger.operationsOf(caller.tenantId, contract.institutionId, last, 500)
            if (ids.isEmpty()) break
            rating.compare(caller.tenantId, ids.toSet(), terms).forEach { r -> lines += r.lines.filter { it.contractId == id } }
            examined += ids.size
            last = ids.last()
        }
        val concepts = lines.groupBy { it.concept }.map { (concept, own) -> ConceptTotal(concept, own.size.toLong(), own.sumOf { it.amount }) }.sortedBy { it.concept }
        ContractPreview(examined, lines.map { it.operationId }.distinct().size, concepts, lines.sumOf { it.amount }.setScale(2), examined < PREVIEW || ledger.operationsOf(caller.tenantId, contract.institutionId, last, 1).isEmpty())
    }

    // ---- interno ----
    private suspend fun version(caller: Caller, actor: Actor, number: Int, draft: ContractDraft): ContractVersion {
        val plan = draft.plan.checked(histories.statuses(caller.tenantId).keys)
        if (draft.effectiveOn.year !in 2000..2100) throw InvalidInputException("La fecha de inicio no es válida.")
        if (plan.endsOn != null && (plan.endsOn < draft.effectiveOn || plan.endsOn.year > 2100)) throw InvalidInputException("El último día tiene que ser posterior al inicio.")
        return ContractVersion(number, draft.effectiveOn, plan, VersionStatus.DRAFT, actor.memberId, actor.email, clock.instant())
    }

    private suspend fun publishable(caller: Caller, contract: Contract, versions: List<ContractVersion>, draft: ContractVersion): ContractTerms {
        draft.plan.checked(histories.statuses(caller.tenantId).keys)
        val published = versions.filter { it.status == VersionStatus.PUBLISHED }
        published.maxOfOrNull { it.effectiveOn }?.let { if (draft.effectiveOn < it) throw ConflictException("Ya hay condiciones que rigen desde el $it. Las nuevas no pueden empezar antes.") }
        return ContractTerms(contract.id, contract.institutionId, published + draft)
    }

    private fun draftOf(versions: List<ContractVersion>) = versions.find { it.status == VersionStatus.DRAFT } ?: throw ConflictException("El contrato no tiene un borrador.")

    private suspend fun editing(caller: Caller, id: UUID, version: Long, permission: Permission, change: suspend (Actor, Contract, List<ContractVersion>) -> Unit): ContractDetail = gate.allow(caller, permission) { actor ->
        ledger.lock(caller.tenantId)
        val contract = visible(caller, actor, id)
        if (!contracts.update(caller.tenantId, contract.copy(version = version))) throw staleVersion()
        change(actor, contract, contracts.versions(caller.tenantId, id))
        detail(caller, actor, id)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Contract =
        contracts.find(caller.tenantId, id)?.takeIf { Reach.of(actor, institutions.scope(caller, actor)).sees(it.institutionId) } ?: throw notFound()

    private suspend fun detail(caller: Caller, actor: Actor, id: UUID) = detail(caller, Reach.of(actor, institutions.scope(caller, actor)), id)

    private suspend fun detail(caller: Caller, reach: Reach, id: UUID): ContractDetail {
        val view = contracts.all(caller.tenantId, reach, rating.today()).find { it.contract.id == id } ?: throw notFound()
        return ContractDetail(view.shownTo(reach), contracts.versions(caller.tenantId, id).filter { reach.staff || it.status == VersionStatus.PUBLISHED }.map { it.shownTo(reach) }.sortedByDescending { it.number })
    }

    private suspend fun <T> viewing(caller: Caller, action: suspend (Reach) -> T): T = gate.allowAny(caller, Reach.READERS) { actor -> action(Reach.of(actor, institutions.scope(caller, actor))) }

    private companion object {
        const val TYPE = "contract"
        const val PREVIEW = 5000
        fun notFound() = NotFoundException("No existe ese contrato.")
        fun ContractView.shownTo(reach: Reach) = if (reach.staff) this else copy(current = current?.shownTo(reach), draft = null)
        /** Al banco no se le dice quién del equipo lo preparó ni las notas internas. */
        fun ContractVersion.shownTo(reach: Reach) = if (reach.staff) this else copy(plan = plan.copy(notes = null), createdBy = null, createdEmail = "", decidedEmail = null)
    }
}
