package org.stuvvion.cx.growth.adapter

import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.growth.application.ActivityFilter
import org.stuvvion.cx.growth.application.ActivityRepository
import org.stuvvion.cx.growth.application.ActivityView
import org.stuvvion.cx.growth.application.CampaignRepository
import org.stuvvion.cx.growth.application.CampaignView
import org.stuvvion.cx.growth.application.HistoryRepository
import org.stuvvion.cx.growth.application.LeadFilter
import org.stuvvion.cx.growth.application.LeadRepository
import org.stuvvion.cx.growth.application.LeadView
import org.stuvvion.cx.growth.application.OpportunityFilter
import org.stuvvion.cx.growth.application.OpportunityView
import org.stuvvion.cx.growth.application.SaleView
import org.stuvvion.cx.growth.application.SalesRepository
import org.stuvvion.cx.growth.application.StageTotal
import org.stuvvion.cx.growth.application.SummaryRepository
import org.stuvvion.cx.growth.domain.Activity
import org.stuvvion.cx.growth.domain.ActivityType
import org.stuvvion.cx.growth.domain.Campaign
import org.stuvvion.cx.growth.domain.CampaignChannel
import org.stuvvion.cx.growth.domain.CampaignResults
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.HistoryEntry
import org.stuvvion.cx.growth.domain.Lead
import org.stuvvion.cx.growth.domain.LeadOrigin
import org.stuvvion.cx.growth.domain.LeadSource
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.Opportunity
import org.stuvvion.cx.growth.domain.OpportunityStatus
import org.stuvvion.cx.growth.domain.Sale
import org.stuvvion.cx.growth.domain.SaleStatus
import org.stuvvion.cx.growth.domain.Stage
import org.stuvvion.cx.organization.api.AssignedCampaign
import org.stuvvion.cx.organization.api.AssignedCampaigns
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Nombre vigente del cliente: si su ficha se unió a otra, el de la que sobrevive. */
private fun customerJoin(column: String) =
    "JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = $column JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"

@Repository
class R2dbcCampaignRepository(private val db: DatabaseClient) : CampaignRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<CampaignView> = db.sql(
        """SELECT t.*, l.leads, l.converted, h.assisted, s.sales, s.revenue FROM campaign t
           CROSS JOIN LATERAL (SELECT count(*) AS leads, count(*) FILTER (WHERE status = 'CONVERTED') AS converted FROM lead WHERE tenant_id = t.tenant_id AND campaign_id = t.id) l
           CROSS JOIN LATERAL (SELECT count(DISTINCT o.id) AS assisted FROM lead d JOIN lead o ON o.tenant_id = d.tenant_id AND o.id = d.duplicate_of
               WHERE d.tenant_id = t.tenant_id AND d.campaign_id = t.id AND o.status = 'CONVERTED' AND o.campaign_id IS DISTINCT FROM t.id) h
           CROSS JOIN LATERAL (SELECT count(*) AS sales, coalesce(sum(amount), 0)::numeric(20,2) AS revenue FROM sale WHERE tenant_id = t.tenant_id AND campaign_id = t.id AND status = 'REGISTERED') s
           WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} ORDER BY t.status = 'FINISHED', lower(t.name)""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> CampaignView(r.toCampaign(), CampaignResults(r.long("leads"), r.long("converted"), r.long("assisted"), r.long("sales"), r.decimal("revenue"))) }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Campaign? =
        db.sql("SELECT * FROM campaign WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toCampaign() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, campaign: Campaign) = db.sql(
        """INSERT INTO campaign (id, tenant_id, institution_id, code, name, channel, status, starts_on, ends_on, budget)
           VALUES (:id, :tenant, :institution, :code, :name, :channel, :status, :starts, :ends, :budget)""",
    ).bind("id", campaign.id).bind("tenant", tenantId).bindOrNull("institution", campaign.institutionId).bind("code", campaign.code).bind("name", campaign.name)
        .bind("channel", campaign.channel.name).bind("status", campaign.status.name).bindOrNull("starts", campaign.startsOn).bindOrNull("ends", campaign.endsOn).bind("budget", campaign.budget).await()

    override suspend fun update(tenantId: UUID, campaign: Campaign): Boolean = db.sql(
        """UPDATE campaign SET name = :name, channel = :channel, status = :status, starts_on = :starts, ends_on = :ends, budget = :budget, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("name", campaign.name).bind("channel", campaign.channel.name).bind("status", campaign.status.name).bindOrNull("starts", campaign.startsOn).bindOrNull("ends", campaign.endsOn)
        .bind("budget", campaign.budget).bind("tenant", tenantId).bind("id", campaign.id).bind("version", campaign.version).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toCampaign() = Campaign(
        uuid("id"), uuidOrNull("institution_id"), text("code"), text("name"), CampaignChannel.valueOf(text("channel")), CampaignStatus.valueOf(text("status")),
        dateOrNull("starts_on"), dateOrNull("ends_on"), decimal("budget"), long("version"),
    )
}

@Repository
class R2dbcLeadRepository(private val db: DatabaseClient) : LeadRepository {
    override suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: LeadFilter, after: UUID?, limit: Int): List<LeadView> = db.sql(
        """$SELECT WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:status::text IS NULL OR t.status = :status)
           AND (:campaign::uuid IS NULL OR t.campaign_id = :campaign) AND (:owner::uuid IS NULL OR t.owner_id = :owner)
           AND (:search::text IS NULL OR position(:search in lower(concat_ws(' ', t.name, t.company, t.email, t.phone))) > 0)
           AND (:after::uuid IS NULL OR (t.created_at, t.id) < (SELECT a.created_at, a.id FROM lead a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY t.created_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("status", filter.status?.name).bindOrNull("campaign", filter.campaignId).bindOrNull("owner", filter.ownerId)
        .bindOrNull("search", filter.search).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): LeadView? =
        db.sql("$SELECT WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, lead: Lead): Boolean = db.sql(
        """INSERT INTO lead (id, tenant_id, institution_id, name, email, phone, company, interest, source, campaign_id, consent_channels, status, score, score_factors, owner_id, created_at,
               page_id, utm_source, utm_medium, utm_campaign, consent_evidence)
           VALUES (:id, :tenant, :institution, :name, :email, :phone, :company, :interest, :source, :campaign, :consents, :status, :score, :factors, :owner, :at,
               :page, :utm_source, :utm_medium, :utm_campaign, :evidence) ON CONFLICT (id) DO NOTHING""",
    ).bind("id", lead.id).bind("tenant", tenantId).bindOrNull("institution", lead.institutionId).bind("source", lead.source.name).bindOrNull("campaign", lead.campaignId).bind("at", lead.createdAt.utc())
        .bindOrNull("page", lead.origin?.pageId).bindOrNull("utm_source", lead.origin?.utmSource).bindOrNull("utm_medium", lead.origin?.utmMedium).bindOrNull("utm_campaign", lead.origin?.utmCampaign)
        .bindData(lead).fetch().awaitRowsUpdated() == 1L

    override suspend fun update(tenantId: UUID, lead: Lead): Boolean = db.sql(
        """UPDATE lead SET name = :name, email = :email, phone = :phone, company = :company, interest = :interest, consent_channels = :consents, status = :status, score = :score,
           score_factors = :factors, owner_id = :owner, discard_reason = :discard, customer_id = :customer, duplicate_of = :duplicate, consent_evidence = :evidence, version = version + 1,
           contacted_at = CASE :status WHEN 'NEW' THEN NULL WHEN 'CONTACTED' THEN coalesce(contacted_at, now()) ELSE contacted_at END,
           qualified_at = CASE :status WHEN 'NEW' THEN NULL WHEN 'QUALIFIED' THEN coalesce(qualified_at, now()) ELSE qualified_at END,
           converted_at = CASE :status WHEN 'CONVERTED' THEN coalesce(converted_at, now()) END, discarded_at = CASE :status WHEN 'DISCARDED' THEN coalesce(discarded_at, now()) END
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindData(lead).bindOrNull("discard", lead.discardReason).bindOrNull("customer", lead.customerId).bindOrNull("duplicate", lead.duplicateOf)
        .bind("tenant", tenantId).bind("id", lead.id).bind("version", lead.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun similar(tenantId: UUID, lead: Lead): List<LeadView> = db.sql(
        """$SELECT WHERE t.tenant_id = :tenant AND t.id <> :id AND t.status <> 'DISCARDED' AND t.institution_id IS NOT DISTINCT FROM :institution AND (t.email = :email OR t.phone = :phone)
           ORDER BY t.created_at, t.id LIMIT 20""",
    ).bind("tenant", tenantId).bind("id", lead.id).bindOrNull("institution", lead.institutionId).bindOrNull("email", lead.email).bindOrNull("phone", lead.phone).map { r -> r.toView() }.flow().toList()

    override suspend fun moveDuplicates(tenantId: UUID, from: UUID, to: UUID) =
        db.sql("UPDATE lead SET duplicate_of = :to, version = version + 1 WHERE tenant_id = :tenant AND duplicate_of = :from").bind("to", to).bind("tenant", tenantId).bind("from", from).await()

    private fun DatabaseClient.GenericExecuteSpec.bindData(lead: Lead) = bind("name", lead.name).bindOrNull("email", lead.email).bindOrNull("phone", lead.phone).bindOrNull("company", lead.company)
        .bindOrNull("interest", lead.interest).bind("consents", lead.consentChannels.map { it.name }.sorted().toTypedArray()).bind("status", lead.status.name)
        .bind("score", lead.score).bind("factors", lead.scoreFactors.toTypedArray()).bindOrNull("owner", lead.ownerId)
        .bindOrNull("evidence", lead.consentEvidence)

    private fun Readable.toView() = LeadView(
        Lead(
            uuid("id"), uuidOrNull("institution_id"), text("name"), textOrNull("email"), textOrNull("phone"), textOrNull("company"), textOrNull("interest"), LeadSource.valueOf(text("source")),
            uuidOrNull("campaign_id"), texts("consent_channels").map(ContactChannel::valueOf).toSet(), LeadStatus.valueOf(text("status")), textOrNull("discard_reason"), int("score"),
            texts("score_factors"), uuidOrNull("owner_id"), uuidOrNull("customer_id"), instant("created_at"), long("version"),
            LeadOrigin(uuidOrNull("page_id"), textOrNull("utm_source"), textOrNull("utm_medium"), textOrNull("utm_campaign")).takeIf { it != LeadOrigin(null, null, null, null) },
            textOrNull("consent_evidence"), uuidOrNull("duplicate_of"),
        ),
        textOrNull("campaign_name"), textOrNull("owner_name"), textOrNull("page_title"), int("similar"),
    )

    private companion object {
        const val SELECT = """SELECT t.*, k.name AS campaign_name, m.display_name AS owner_name, p.title AS page_title,
            (SELECT count(*)::int FROM lead x WHERE x.tenant_id = t.tenant_id AND x.id <> t.id AND x.status <> 'DISCARDED' AND x.institution_id IS NOT DISTINCT FROM t.institution_id
                AND (x.email = t.email OR x.phone = t.phone)) AS similar
            FROM lead t LEFT JOIN campaign k ON k.tenant_id = t.tenant_id AND k.id = t.campaign_id LEFT JOIN landing_page p ON p.tenant_id = t.tenant_id AND p.id = t.page_id
            LEFT JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.owner_id"""
    }
}

@Repository
class R2dbcSalesRepository(private val db: DatabaseClient) : SalesRepository {
    override suspend fun stages(tenantId: UUID): List<Stage> =
        db.sql("SELECT * FROM pipeline_stage WHERE tenant_id = :tenant ORDER BY position, lower(name)").bind("tenant", tenantId)
            .map { r -> Stage(r.uuid("id"), r.text("name"), r.int("position"), r.int("probability"), r.bool("active"), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, stage: Stage) = db.sql("INSERT INTO pipeline_stage (id, tenant_id, name, position, probability, active) VALUES (:id, :tenant, :name, :position, :probability, :active)")
        .bind("id", stage.id).bind("tenant", tenantId).bind("name", stage.name).bind("position", stage.position).bind("probability", stage.probability).bind("active", stage.active).await()

    override suspend fun update(tenantId: UUID, stage: Stage): Boolean = db.sql(
        """UPDATE pipeline_stage SET name = :name, position = :position, probability = :probability, active = :active, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("name", stage.name).bind("position", stage.position).bind("probability", stage.probability).bind("active", stage.active)
        .bind("tenant", tenantId).bind("id", stage.id).bind("version", stage.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun lockStages(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "pipeline:$tenantId").fetch().awaitRowsUpdated()
    }

    override suspend fun openInStage(tenantId: UUID, stageId: UUID): Long =
        db.sql("SELECT count(*) AS n FROM opportunity WHERE tenant_id = :tenant AND stage_id = :stage AND status = 'OPEN'").bind("tenant", tenantId).bind("stage", stageId).map { r -> r.long("n") }.awaitOne()

    // ---- oportunidades ----
    override suspend fun opportunities(tenantId: UUID, scope: InstitutionScope, filter: OpportunityFilter, after: UUID?, limit: Int): List<OpportunityView> = db.sql(
        """$OPPORTUNITY WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:status::text IS NULL OR t.status = :status)
           AND (:stage::uuid IS NULL OR t.stage_id = :stage) AND (:owner::uuid IS NULL OR t.owner_id = :owner) AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:after::uuid IS NULL OR (t.created_at, t.id) < (SELECT a.created_at, a.id FROM opportunity a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY t.created_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("status", filter.status?.name).bindOrNull("stage", filter.stageId).bindOrNull("owner", filter.ownerId)
        .bindIds("customers", filter.customers).bindOrNull("after", after).bind("limit", limit).map { r -> r.toOpportunity() }.flow().toList()

    override suspend fun opportunity(tenantId: UUID, id: UUID): OpportunityView? =
        db.sql("$OPPORTUNITY WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toOpportunity() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, opportunity: Opportunity) = db.sql(
        """INSERT INTO opportunity (id, tenant_id, institution_id, customer_id, lead_id, campaign_id, name, stage_id, amount, expected_close, owner_id, status, created_at)
           VALUES (:id, :tenant, :institution, :customer, :lead, :campaign, :name, :stage, :amount, :close, :owner, :status, :at)""",
    ).bind("id", opportunity.id).bind("tenant", tenantId).bindOrNull("institution", opportunity.institutionId).bind("customer", opportunity.customerId).bindOrNull("lead", opportunity.leadId)
        .bindOrNull("campaign", opportunity.campaignId).bind("name", opportunity.name).bind("stage", opportunity.stageId).bind("amount", opportunity.amount).bindOrNull("close", opportunity.expectedClose)
        .bindOrNull("owner", opportunity.ownerId).bind("status", opportunity.status.name).bind("at", opportunity.createdAt.utc()).await()

    override suspend fun update(tenantId: UUID, opportunity: Opportunity): Boolean = db.sql(
        """UPDATE opportunity SET name = :name, stage_id = :stage, amount = :amount, expected_close = :close, owner_id = :owner, status = :status, lost_reason = :lost, closed_at = :closed,
           version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version AND status = 'OPEN'""",
    ).bind("name", opportunity.name).bind("stage", opportunity.stageId).bind("amount", opportunity.amount).bindOrNull("close", opportunity.expectedClose).bindOrNull("owner", opportunity.ownerId)
        .bind("status", opportunity.status.name).bindOrNull("lost", opportunity.lostReason).bindOrNull<OffsetDateTime>("closed", opportunity.closedAt?.utc())
        .bind("tenant", tenantId).bind("id", opportunity.id).bind("version", opportunity.version).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toOpportunity() = OpportunityView(
        Opportunity(
            uuid("id"), uuidOrNull("institution_id"), uuid("customer_id"), uuidOrNull("lead_id"), uuidOrNull("campaign_id"), text("name"), uuid("stage_id"), decimal("amount"), dateOrNull("expected_close"),
            uuidOrNull("owner_id"), OpportunityStatus.valueOf(text("status")), textOrNull("lost_reason"), instant("created_at"), instantOrNull("closed_at"), long("version"),
        ),
        text("customer_name"), textOrNull("owner_name"),
    )

    // ---- ventas ----
    override suspend fun sales(tenantId: UUID, scope: InstitutionScope, customers: Set<UUID>?, after: UUID?, limit: Int): List<SaleView> = db.sql(
        """$SALE WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:after::uuid IS NULL OR (t.sold_at, t.id) < (SELECT a.sold_at, a.id FROM sale a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY t.sold_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindIds("customers", customers).bindOrNull("after", after).bind("limit", limit).map { r -> r.toSale() }.flow().toList()

    override suspend fun sale(tenantId: UUID, id: UUID): SaleView? =
        db.sql("$SALE WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toSale() }.awaitSingleOrNull()

    override suspend fun saleByReference(tenantId: UUID, institutionId: UUID?, reference: String): Sale? =
        db.sql("$SALE WHERE t.tenant_id = :tenant AND t.institution_id IS NOT DISTINCT FROM :institution::uuid AND t.external_reference = :reference")
            .bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("reference", reference).map { r -> r.toSale().sale }.awaitSingleOrNull()

    override suspend fun salesBetween(tenantId: UUID, institutionId: UUID?, from: Instant, to: Instant, limit: Int): List<Sale> =
        db.sql("$SALE WHERE t.tenant_id = :tenant AND t.institution_id IS NOT DISTINCT FROM :institution::uuid AND t.sold_at >= :from AND t.sold_at < :to ORDER BY t.sold_at, t.id LIMIT :limit")
            .bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("from", from.utc()).bind("to", to.utc()).bind("limit", limit).map { r -> r.toSale().sale }.flow().toList()

    override suspend fun insert(tenantId: UUID, sale: Sale) = db.sql(
        """INSERT INTO sale (id, tenant_id, institution_id, customer_id, opportunity_id, campaign_id, product, amount, external_reference, status, sold_at, sold_by)
           VALUES (:id, :tenant, :institution, :customer, :opportunity, :campaign, :product, :amount, :reference, :status, :at, :by)""",
    ).bind("id", sale.id).bind("tenant", tenantId).bindOrNull("institution", sale.institutionId).bind("customer", sale.customerId).bindOrNull("opportunity", sale.opportunityId)
        .bindOrNull("campaign", sale.campaignId).bind("product", sale.product).bind("amount", sale.amount).bindOrNull("reference", sale.externalReference).bind("status", sale.status.name)
        .bind("at", sale.soldAt.utc()).bind("by", sale.soldBy).await()

    /** De una venta registrada solo cambia su anulación. */
    override suspend fun update(tenantId: UUID, sale: Sale): Boolean = db.sql(
        "UPDATE sale SET status = :status, cancel_reason = :reason, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version AND status = 'REGISTERED'",
    ).bind("status", sale.status.name).bindOrNull("reason", sale.cancelReason).bind("tenant", tenantId).bind("id", sale.id).bind("version", sale.version).fetch().awaitRowsUpdated() == 1L

    private fun Readable.toSale() = SaleView(
        Sale(
            uuid("id"), uuidOrNull("institution_id"), uuid("customer_id"), uuidOrNull("opportunity_id"), uuidOrNull("campaign_id"), text("product"), decimal("amount"), textOrNull("external_reference"),
            SaleStatus.valueOf(text("status")), textOrNull("cancel_reason"), instant("sold_at"), text("sold_by"), long("version"),
        ),
        text("customer_name"), textOrNull("campaign_name"),
    )

    private companion object {
        val OPPORTUNITY = """SELECT t.*, c.name AS customer_name, m.display_name AS owner_name FROM opportunity t ${customerJoin("t.customer_id")}
            LEFT JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.owner_id"""
        val SALE = """SELECT t.*, c.name AS customer_name, k.name AS campaign_name FROM sale t ${customerJoin("t.customer_id")}
            LEFT JOIN campaign k ON k.tenant_id = t.tenant_id AND k.id = t.campaign_id"""
    }
}

private fun DatabaseClient.GenericExecuteSpec.bindIds(name: String, ids: Set<UUID>?) =
    if (ids == null) bindNull(name, Array<UUID>::class.java) else bind(name, ids.toTypedArray())

@Repository
class R2dbcActivityRepository(private val db: DatabaseClient) : ActivityRepository {
    /** Las de un cliente incluyen las que se hicieron cuando todavía era un lead. Sin fecha van al final. */
    override suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: ActivityFilter, after: UUID?, limit: Int): List<ActivityView> = db.sql(
        """$SELECT WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:owner::uuid IS NULL OR t.owner_id = :owner) AND (:lead::uuid IS NULL OR t.lead_id = :lead)
           AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers) OR l.customer_id = ANY(:customers)) AND (:open::boolean IS NULL OR (t.completed_at IS NULL) = :open)
           AND (:after::uuid IS NULL OR ($ORDER) > (SELECT ${ORDER.replace("t.", "a.")} FROM sales_activity a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY $ORDER LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("owner", filter.ownerId).bindOrNull("lead", filter.leadId).bindIds("customers", filter.customers).bindOrNull("open", filter.open)
        .bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): ActivityView? =
        db.sql("$SELECT WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, activity: Activity) = db.sql(
        """INSERT INTO sales_activity (id, tenant_id, institution_id, lead_id, opportunity_id, customer_id, type, subject, due_on, owner_id, created_at)
           VALUES (:id, :tenant, :institution, :lead, :opportunity, :customer, :type, :subject, :due, :owner, :at)""",
    ).bind("id", activity.id).bind("tenant", tenantId).bindOrNull("institution", activity.institutionId).bindOrNull("lead", activity.leadId).bindOrNull("opportunity", activity.opportunityId)
        .bindOrNull("customer", activity.customerId).bind("type", activity.type.name).bind("subject", activity.subject).bindOrNull("due", activity.dueOn).bind("owner", activity.ownerId)
        .bind("at", activity.createdAt.utc()).await()

    override suspend fun complete(tenantId: UUID, id: UUID, outcome: String, at: Instant): Boolean =
        db.sql("UPDATE sales_activity SET outcome = :outcome, completed_at = :at WHERE tenant_id = :tenant AND id = :id AND completed_at IS NULL")
            .bind("outcome", outcome).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun closeOfLead(tenantId: UUID, leadId: UUID, outcome: String, at: Instant): List<UUID> =
        db.sql("UPDATE sales_activity SET outcome = :outcome, completed_at = :at WHERE tenant_id = :tenant AND lead_id = :lead AND completed_at IS NULL RETURNING id")
            .bind("outcome", outcome).bind("at", at.utc()).bind("tenant", tenantId).bind("lead", leadId).map { r -> r.uuid("id") }.flow().toList()

    private fun Readable.toView() = ActivityView(
        Activity(
            uuid("id"), uuidOrNull("institution_id"), uuidOrNull("lead_id"), uuidOrNull("opportunity_id"), uuidOrNull("customer_id"), ActivityType.valueOf(text("type")), text("subject"),
            dateOrNull("due_on"), uuid("owner_id"), textOrNull("outcome"), instant("created_at"), instantOrNull("completed_at"),
        ),
        text("owner_name"), text("about"),
    )

    private companion object {
        const val ORDER = "t.completed_at IS NOT NULL, coalesce(t.due_on, 'infinity'::date), t.id"
        val SELECT = """SELECT t.*, m.display_name AS owner_name, coalesce(o.name || ' · ', '') || coalesce(l.name, c.name) AS about FROM sales_activity t
            JOIN member m ON m.tenant_id = t.tenant_id AND m.id = t.owner_id LEFT JOIN lead l ON l.tenant_id = t.tenant_id AND l.id = t.lead_id
            LEFT JOIN opportunity o ON o.tenant_id = t.tenant_id AND o.id = t.opportunity_id
            LEFT JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = t.customer_id LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END"""
    }
}

@Repository
class R2dbcHistoryRepository(private val db: DatabaseClient) : HistoryRepository {
    override suspend fun append(tenantId: UUID, entityId: UUID, text: String, at: Instant, actorEmail: String) =
        db.sql("INSERT INTO growth_history (tenant_id, entity_id, text, occurred_at, actor_email) VALUES (:tenant, :entity, :text, :at, :actor)")
            .bind("tenant", tenantId).bind("entity", entityId).bind("text", text).bind("at", at.utc()).bind("actor", actorEmail).await()

    override suspend fun of(tenantId: UUID, entityId: UUID): List<HistoryEntry> =
        db.sql("SELECT * FROM growth_history WHERE tenant_id = :tenant AND entity_id = :entity ORDER BY seq").bind("tenant", tenantId).bind("entity", entityId)
            .map { r -> HistoryEntry(r.long("seq"), r.text("text"), r.instant("occurred_at"), r.text("actor_email")) }.flow().toList()
}

@Repository
class R2dbcSummaryRepository(private val db: DatabaseClient) : SummaryRepository {
    override suspend fun leads(tenantId: UUID, scope: InstitutionScope, since: Instant?): Map<LeadStatus, Long> = db.sql(
        "SELECT status, count(*) AS n FROM lead WHERE tenant_id = :tenant AND ${inScope("institution_id")} AND (:since::timestamptz IS NULL OR created_at >= :since) GROUP BY status",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull<OffsetDateTime>("since", since?.utc()).map { r -> LeadStatus.valueOf(r.text("status")) to r.long("n") }.flow().toList().toMap()

    override suspend fun pipeline(tenantId: UUID, scope: InstitutionScope): List<StageTotal> = db.sql(
        """SELECT s.id, s.name, s.probability, count(o.id) AS n, coalesce(sum(o.amount), 0)::numeric(20,2) AS amount, coalesce(sum(o.amount) * s.probability / 100, 0)::numeric(20,2) AS weighted
           FROM pipeline_stage s LEFT JOIN opportunity o ON o.tenant_id = s.tenant_id AND o.stage_id = s.id AND o.status = 'OPEN' AND ${inScope("o.institution_id")}
           WHERE s.tenant_id = :tenant AND s.active GROUP BY s.id, s.name, s.probability, s.position ORDER BY s.position, lower(s.name)""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> StageTotal(r.uuid("id"), r.text("name"), r.int("probability"), r.long("n"), r.decimal("amount"), r.decimal("weighted")) }.flow().toList()

    override suspend fun closed(tenantId: UUID, scope: InstitutionScope, since: Instant?): Map<OpportunityStatus, Long> = db.sql(
        """SELECT status, count(*) AS n FROM opportunity WHERE tenant_id = :tenant AND status <> 'OPEN' AND ${inScope("institution_id")}
           AND (:since::timestamptz IS NULL OR closed_at >= :since) GROUP BY status""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull<OffsetDateTime>("since", since?.utc()).map { r -> OpportunityStatus.valueOf(r.text("status")) to r.long("n") }.flow().toList().toMap()

    override suspend fun sales(tenantId: UUID, scope: InstitutionScope, since: Instant?): Pair<Long, BigDecimal> = db.sql(
        """SELECT count(*) AS n, coalesce(sum(amount), 0)::numeric(20,2) AS amount FROM sale WHERE tenant_id = :tenant AND status = 'REGISTERED' AND ${inScope("institution_id")}
           AND (:since::timestamptz IS NULL OR sold_at >= :since)""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull<OffsetDateTime>("since", since?.utc()).map { r -> r.long("n") to r.decimal("amount") }.awaitOne()

    override suspend fun overdue(tenantId: UUID, scope: InstitutionScope, today: LocalDate): Long =
        db.sql("SELECT count(*) AS n FROM sales_activity WHERE tenant_id = :tenant AND completed_at IS NULL AND due_on < :today AND ${inScope("institution_id")}")
            .bind("tenant", tenantId).bindScope(scope).bind("today", today).map { r -> r.long("n") }.awaitOne()
}

@Repository
class R2dbcAssignedGrowthCampaigns(private val db: DatabaseClient) : AssignedCampaigns {
    override suspend fun assignedTo(tenantId: UUID, institutionIds: Set<UUID>): List<AssignedCampaign> =
        db.sql("SELECT id, institution_id, name, status FROM campaign WHERE tenant_id = :tenant AND institution_id = ANY(:ids) AND status <> 'DRAFT'").bind("tenant", tenantId).bind("ids", institutionIds.toTypedArray())
            .map { r -> AssignedCampaign(r.uuid("id"), r.uuid("institution_id"), r.text("name"), r.text("status") == "ACTIVE") }.flow().toList()
}
