package org.stuvvion.cx.growth.application

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.growth.domain.Activity
import org.stuvvion.cx.growth.domain.Campaign
import org.stuvvion.cx.growth.domain.CampaignResults
import org.stuvvion.cx.growth.domain.HistoryEntry
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.Opportunity
import org.stuvvion.cx.growth.domain.OpportunityStatus
import org.stuvvion.cx.growth.domain.Sale
import org.stuvvion.cx.growth.domain.Stage
import org.stuvvion.cx.shared.domain.InstitutionScope

data class CampaignView(val campaign: Campaign, val results: CampaignResults)
/** [similar] = otros leads sin descartar de la misma institución con el mismo correo o teléfono. */
data class LeadView(val lead: Lead, val campaignName: String?, val ownerName: String?, val pageTitle: String?, val similar: Int)
data class OpportunityView(val opportunity: Opportunity, val customerName: String, val ownerName: String?)
data class SaleView(val sale: Sale, val customerName: String, val campaignName: String?)
data class ActivityView(val activity: Activity, val ownerName: String, val about: String)

data class LeadFilter(val status: LeadStatus? = null, val campaignId: UUID? = null, val ownerId: UUID? = null, val search: String? = null)
data class OpportunityFilter(val status: OpportunityStatus? = null, val stageId: UUID? = null, val ownerId: UUID? = null, val customers: Set<UUID>? = null)
data class ActivityFilter(val ownerId: UUID? = null, val leadId: UUID? = null, val customers: Set<UUID>? = null, val open: Boolean? = null)

interface CampaignRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<CampaignView>
    suspend fun find(tenantId: UUID, id: UUID): Campaign?
    suspend fun insert(tenantId: UUID, campaign: Campaign)
    suspend fun update(tenantId: UUID, campaign: Campaign): Boolean
}

interface LeadRepository {
    suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: LeadFilter, after: UUID?, limit: Int): List<LeadView>
    suspend fun find(tenantId: UUID, id: UUID): LeadView?
    /** false si ese id ya existía: el mismo envío llegó dos veces. */
    suspend fun insert(tenantId: UUID, lead: Lead): Boolean
    suspend fun update(tenantId: UUID, lead: Lead): Boolean
    suspend fun similar(tenantId: UUID, lead: Lead): List<LeadView>
    /** Los repetidos de [from] pasan a serlo de [to]. */
    suspend fun moveDuplicates(tenantId: UUID, from: UUID, to: UUID)
}

interface SalesRepository {
    suspend fun stages(tenantId: UUID): List<Stage>
    suspend fun insert(tenantId: UUID, stage: Stage)
    suspend fun update(tenantId: UUID, stage: Stage): Boolean
    /** Pone en fila los cambios de etapas y de oportunidades que dependen de que una etapa siga activa. */
    suspend fun lockStages(tenantId: UUID)
    suspend fun openInStage(tenantId: UUID, stageId: UUID): Long

    suspend fun opportunities(tenantId: UUID, scope: InstitutionScope, filter: OpportunityFilter, after: UUID?, limit: Int): List<OpportunityView>
    suspend fun opportunity(tenantId: UUID, id: UUID): OpportunityView?
    suspend fun insert(tenantId: UUID, opportunity: Opportunity)
    suspend fun update(tenantId: UUID, opportunity: Opportunity): Boolean

    suspend fun sales(tenantId: UUID, scope: InstitutionScope, customers: Set<UUID>?, after: UUID?, limit: Int): List<SaleView>
    suspend fun sale(tenantId: UUID, id: UUID): SaleView?
    suspend fun saleByReference(tenantId: UUID, institutionId: UUID?, reference: String): Sale?
    suspend fun salesBetween(tenantId: UUID, institutionId: UUID?, from: Instant, to: Instant, limit: Int): List<Sale>
    suspend fun insert(tenantId: UUID, sale: Sale)
    suspend fun update(tenantId: UUID, sale: Sale): Boolean
}

interface ActivityRepository {
    suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: ActivityFilter, after: UUID?, limit: Int): List<ActivityView>
    suspend fun find(tenantId: UUID, id: UUID): ActivityView?
    suspend fun insert(tenantId: UUID, activity: Activity)
    /** false si ya estaba completada. */
    suspend fun complete(tenantId: UUID, id: UUID, outcome: String, at: Instant): Boolean
    /** Cierra las que un lead dejó abiertas y devuelve cuáles eran. */
    suspend fun closeOfLead(tenantId: UUID, leadId: UUID, outcome: String, at: Instant): List<UUID>
}

interface HistoryRepository {
    suspend fun append(tenantId: UUID, entityId: UUID, text: String, at: Instant, actorEmail: String)
    suspend fun of(tenantId: UUID, entityId: UUID): List<HistoryEntry>
}

data class StageTotal(val stageId: UUID, val name: String, val probability: Int, val count: Long, val amount: BigDecimal, val weighted: BigDecimal)

/** [leads] cuenta por estado los leads que entraron en el periodo; el embudo es siempre el de hoy. */
data class Summary(
    val leads: Map<LeadStatus, Long>, val conversionRate: Int?, val pipeline: List<StageTotal>, val won: Long, val lost: Long, val sales: Long, val revenue: BigDecimal, val overdueActivities: Long,
)

interface SummaryRepository {
    suspend fun leads(tenantId: UUID, scope: InstitutionScope, since: Instant?): Map<LeadStatus, Long>
    suspend fun pipeline(tenantId: UUID, scope: InstitutionScope): List<StageTotal>
    suspend fun closed(tenantId: UUID, scope: InstitutionScope, since: Instant?): Map<OpportunityStatus, Long>
    suspend fun sales(tenantId: UUID, scope: InstitutionScope, since: Instant?): Pair<Long, BigDecimal>
    suspend fun overdue(tenantId: UUID, scope: InstitutionScope, today: LocalDate): Long
}
