package org.stuvvion.cx.growth.adapter

import io.r2dbc.spi.Readable
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.dao.DuplicateKeyException
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.growth.application.AutomationRepository
import org.stuvvion.cx.growth.application.DomainRepository
import org.stuvvion.cx.growth.application.DomainTakenException
import org.stuvvion.cx.growth.application.LandingRepository
import org.stuvvion.cx.growth.application.PageResults
import org.stuvvion.cx.growth.application.PageView
import org.stuvvion.cx.growth.application.PublicPage
import org.stuvvion.cx.growth.application.RuleView
import org.stuvvion.cx.growth.application.SitemapEntry
import org.stuvvion.cx.growth.application.StoredImage
import org.stuvvion.cx.growth.domain.ActivityType
import org.stuvvion.cx.growth.domain.AutomationRule
import org.stuvvion.cx.growth.domain.LandingDomain
import org.stuvvion.cx.growth.domain.LandingPage
import org.stuvvion.cx.growth.domain.PageContent
import org.stuvvion.cx.growth.domain.PageImage
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.RuleMessage
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.growth.domain.RuleTask
import org.stuvvion.cx.growth.domain.RuleTrigger
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.InstitutionScope

@Repository
class R2dbcLandingRepository(private val db: DatabaseClient) : LandingRepository {
    override suspend fun tenantOf(slug: String): UUID? = db.sql("SELECT t.id FROM landing_page_tenant(:slug) AS t(id) WHERE t.id IS NOT NULL").bind("slug", slug).map { r -> r.uuid("id") }.awaitSingleOrNull()

    override suspend fun published(tenantId: UUID, slug: String): PublicPage? = publicPage(tenantId, slug, "AND p.status = 'PUBLISHED' AND (k.id IS NULL OR k.status = 'ACTIVE')")
    override suspend fun draft(tenantId: UUID, slug: String): PublicPage? = publicPage(tenantId, slug, "")

    private suspend fun publicPage(tenantId: UUID, slug: String, condition: String): PublicPage? = db.sql(
        """SELECT p.*, coalesce(i.name, t.name) AS company, d.host, d.home_page_id = p.id AS home, $IMAGES FROM landing_page p JOIN tenant t ON t.id = p.tenant_id
           LEFT JOIN institution i ON i.tenant_id = p.tenant_id AND i.id = p.institution_id LEFT JOIN campaign k ON k.tenant_id = p.tenant_id AND k.id = p.campaign_id
           LEFT JOIN landing_domain d ON d.tenant_id = p.tenant_id AND d.id = p.domain_id WHERE p.tenant_id = :tenant AND p.slug = :slug $condition""",
    ).bind("tenant", tenantId).bind("slug", slug).map { r -> PublicPage(r.toPage(), r.text("company"), r.toImages(), r.textOrNull("host"), r.get("home", Boolean::class.javaObjectType) ?: false) }.awaitSingleOrNull()

    override suspend fun countVisit(tenantId: UUID, pageId: UUID, day: LocalDate) = db.sql(
        """INSERT INTO landing_visit AS v (tenant_id, page_id, day, visits) VALUES (:tenant, :page, :day, 1)
           ON CONFLICT (tenant_id, page_id, day) DO UPDATE SET visits = v.visits + 1""",
    ).bind("tenant", tenantId).bind("page", pageId).bind("day", day).await()

    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<PageView> = db.sql(
        """SELECT p.*, k.name AS campaign_name, v.visits, l.leads, l.converted, d.host, d.home_page_id = p.id AS home, $IMAGES FROM landing_page p LEFT JOIN campaign k ON k.tenant_id = p.tenant_id AND k.id = p.campaign_id
           LEFT JOIN landing_domain d ON d.tenant_id = p.tenant_id AND d.id = p.domain_id
           CROSS JOIN LATERAL (SELECT coalesce(sum(visits), 0)::bigint AS visits FROM landing_visit WHERE tenant_id = p.tenant_id AND page_id = p.id) v
           CROSS JOIN LATERAL (SELECT count(*) AS leads, count(*) FILTER (WHERE status = 'CONVERTED') AS converted FROM lead WHERE tenant_id = p.tenant_id AND page_id = p.id) l
           WHERE p.tenant_id = :tenant AND ${inScope("p.institution_id")} ORDER BY p.status = 'ARCHIVED', p.created_at DESC, p.id""",
    ).bind("tenant", tenantId).bindScope(scope).map { r ->
        PageView(r.toPage(), r.textOrNull("campaign_name"), PageResults(r.long("visits"), r.long("leads"), r.long("converted")), r.toImages(), r.textOrNull("host"), r.get("home", Boolean::class.javaObjectType) ?: false)
    }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): LandingPage? =
        db.sql("SELECT * FROM landing_page WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toPage() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, page: LandingPage, at: Instant) = db.sql(
        """INSERT INTO landing_page (id, tenant_id, institution_id, campaign_id, slug, status, title, body, button, thanks, seo_title, seo_description, indexable, ask_company, ask_interest,
               consent_channels, policy_url, created_at)
           VALUES (:id, :tenant, :institution, :campaign, :slug, :status, :title, :body, :button, :thanks, :seo_title, :seo_description, :indexable, :company, :interest, :consents, :policy, :at)""",
    ).bind("id", page.id).bind("tenant", tenantId).bindOrNull("institution", page.institutionId).bindOrNull("campaign", page.campaignId).bind("slug", page.slug).bind("at", at.utc()).bindData(page).await()

    override suspend fun update(tenantId: UUID, page: LandingPage): Boolean = db.sql(
        """UPDATE landing_page SET status = :status, title = :title, body = :body, button = :button, thanks = :thanks, seo_title = :seo_title, seo_description = :seo_description, indexable = :indexable,
           ask_company = :company, ask_interest = :interest, consent_channels = :consents, policy_url = :policy, domain_id = :domain, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindData(page).bindOrNull("domain", page.domainId).bind("tenant", tenantId).bind("id", page.id).bind("version", page.version).fetch().awaitRowsUpdated() == 1L

    // ---- imágenes ----
    override suspend fun images(tenantId: UUID, pageId: UUID): List<PageImage> =
        db.sql("SELECT id, alt FROM landing_image WHERE tenant_id = :tenant AND page_id = :page ORDER BY position").bind("tenant", tenantId).bind("page", pageId).map { r -> PageImage(r.uuid("id"), r.text("alt")) }.flow().toList()

    override suspend fun image(tenantId: UUID, pageId: UUID, id: UUID): StoredImage? =
        db.sql("SELECT content_type, content FROM landing_image WHERE tenant_id = :tenant AND page_id = :page AND id = :id").bind("tenant", tenantId).bind("page", pageId).bind("id", id)
            .map { r -> StoredImage(r.text("content_type"), r.get("content", ByteArray::class.java)!!) }.awaitSingleOrNull()

    override suspend fun addImage(tenantId: UUID, pageId: UUID, image: PageImage, position: Int, content: StoredImage, at: Instant) =
        db.sql("INSERT INTO landing_image (id, tenant_id, page_id, position, alt, content_type, content, created_at) VALUES (:id, :tenant, :page, :position, :alt, :type, :content, :at)")
            .bind("id", image.id).bind("tenant", tenantId).bind("page", pageId).bind("position", position).bind("alt", image.alt).bind("type", content.contentType).bind("content", content.content).bind("at", at.utc()).await()

    override suspend fun arrange(tenantId: UUID, pageId: UUID, images: List<PageImage>) {
        val ids = images.map { it.id }.toTypedArray()
        db.sql("DELETE FROM landing_image WHERE tenant_id = :tenant AND page_id = :page AND id <> ALL(:ids)").bind("tenant", tenantId).bind("page", pageId).bind("ids", ids).await()
        db.sql("UPDATE landing_image i SET position = n.position - 1, alt = n.alt FROM unnest(:ids::uuid[], :alts::text[]) WITH ORDINALITY AS n(id, alt, position) WHERE i.tenant_id = :tenant AND i.page_id = :page AND i.id = n.id")
            .bind("ids", ids).bind("alts", images.map { it.alt }.toTypedArray()).bind("tenant", tenantId).bind("page", pageId).await()
    }

    private fun Readable.toImages() = uuids("image_ids").zip(texts("image_alts"), ::PageImage)

    private fun DatabaseClient.GenericExecuteSpec.bindData(page: LandingPage) = page.content.let { c ->
        bind("status", page.status.name).bind("title", c.title).bind("body", c.body).bind("button", c.button).bind("thanks", c.thanks).bindOrNull("seo_title", c.seoTitle)
            .bindOrNull("seo_description", c.seoDescription).bind("indexable", c.indexable).bind("company", c.askCompany).bind("interest", c.askInterest)
            .bind("consents", c.consentChannels.map { it.name }.sorted().toTypedArray()).bind("policy", c.policyUrl)
    }

    private fun Readable.toPage() = LandingPage(
        uuid("id"), uuidOrNull("institution_id"), uuidOrNull("campaign_id"), text("slug"), PageStatus.valueOf(text("status")),
        PageContent(
            text("title"), text("body"), text("button"), text("thanks"), textOrNull("seo_title"), textOrNull("seo_description"), bool("indexable"), bool("ask_company"), bool("ask_interest"),
            texts("consent_channels").map(ContactChannel::valueOf).toSet(), text("policy_url"),
        ),
        long("version"), uuidOrNull("domain_id"),
    )

    private companion object {
        const val IMAGES = """ARRAY(SELECT g.id FROM landing_image g WHERE g.tenant_id = p.tenant_id AND g.page_id = p.id ORDER BY g.position) AS image_ids,
            ARRAY(SELECT g.alt FROM landing_image g WHERE g.tenant_id = p.tenant_id AND g.page_id = p.id ORDER BY g.position) AS image_alts"""
    }
}

@Repository
class R2dbcDomainRepository(private val db: DatabaseClient) : DomainRepository {
    override suspend fun tenantOf(host: String): UUID? = db.sql("SELECT t.id FROM landing_domain_tenant(:host) AS t(id) WHERE t.id IS NOT NULL").bind("host", host).map { r -> r.uuid("id") }.awaitSingleOrNull()

    override suspend fun homeOf(tenantId: UUID, host: String): String? =
        db.sql("SELECT p.slug FROM landing_domain d JOIN landing_page p ON p.tenant_id = d.tenant_id AND p.id = d.home_page_id WHERE d.tenant_id = :tenant AND d.host = :host")
            .bind("tenant", tenantId).bind("host", host).map { r -> r.text("slug") }.awaitSingleOrNull()

    override suspend fun sitemap(tenantId: UUID, host: String): List<SitemapEntry> = db.sql(
        """SELECT p.slug, coalesce(d.home_page_id = p.id, false) AS home FROM landing_domain d JOIN landing_page p ON p.tenant_id = d.tenant_id AND p.domain_id = d.id
           LEFT JOIN campaign k ON k.tenant_id = p.tenant_id AND k.id = p.campaign_id
           WHERE d.tenant_id = :tenant AND d.host = :host AND p.status = 'PUBLISHED' AND p.indexable AND (k.id IS NULL OR k.status = 'ACTIVE') ORDER BY home DESC, p.created_at LIMIT 5000""",
    ).bind("tenant", tenantId).bind("host", host).map { r -> SitemapEntry(r.text("slug"), r.bool("home")) }.flow().toList()

    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Pair<LandingDomain, Int>> = db.sql(
        """SELECT d.*, (SELECT count(*)::int FROM landing_page p WHERE p.tenant_id = d.tenant_id AND p.domain_id = d.id AND p.status = 'PUBLISHED') AS pages
           FROM landing_domain d WHERE d.tenant_id = :tenant AND ${inScope("d.institution_id")} ORDER BY d.host""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> r.toDomain() to r.int("pages") }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): LandingDomain? =
        db.sql("SELECT * FROM landing_domain WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toDomain() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, domain: LandingDomain, at: Instant): Boolean = db.sql(
        "INSERT INTO landing_domain (id, tenant_id, institution_id, host, proof, created_at) VALUES (:id, :tenant, :institution, :host, :proof, :at) ON CONFLICT (tenant_id, host) DO NOTHING",
    ).bind("id", domain.id).bind("tenant", tenantId).bindOrNull("institution", domain.institutionId).bind("host", domain.host).bind("proof", domain.proof).bind("at", at.utc()).fetch().awaitRowsUpdated() == 1L

    override suspend fun update(tenantId: UUID, domain: LandingDomain): Boolean = try {
        db.sql("UPDATE landing_domain SET home_page_id = :home, verified_at = :verified, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bindOrNull("home", domain.homePageId).bindOrNull<OffsetDateTime>("verified", domain.verifiedAt?.utc()).bind("tenant", tenantId).bind("id", domain.id).bind("version", domain.version).fetch().awaitRowsUpdated() == 1L
    } catch (e: DuplicateKeyException) { throw DomainTakenException() }

    override suspend fun leaveHome(tenantId: UUID, id: UUID, pageId: UUID) =
        db.sql("UPDATE landing_domain SET home_page_id = NULL, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND home_page_id = :page").bind("tenant", tenantId).bind("id", id).bind("page", pageId).await()

    override suspend fun delete(tenantId: UUID, id: UUID) {
        db.sql("UPDATE landing_page SET domain_id = NULL, version = version + 1 WHERE tenant_id = :tenant AND domain_id = :id").bind("tenant", tenantId).bind("id", id).await()
        db.sql("DELETE FROM landing_domain WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).await()
    }

    private fun Readable.toDomain() = LandingDomain(uuid("id"), uuidOrNull("institution_id"), text("host"), text("proof"), uuidOrNull("home_page_id"), instantOrNull("verified_at"), long("version"))
}

@Repository
class R2dbcAutomationRepository(private val db: DatabaseClient) : AutomationRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<RuleView> = db.sql(
        """SELECT r.*, k.name AS campaign_name, ARRAY(SELECT m.display_name FROM unnest(r.assignees) WITH ORDINALITY AS a(id, n) JOIN member m ON m.tenant_id = r.tenant_id AND m.id = a.id ORDER BY a.n) AS names
           FROM automation_rule r LEFT JOIN campaign k ON k.tenant_id = r.tenant_id AND k.id = r.campaign_id
           WHERE r.tenant_id = :tenant AND ${inScope("r.institution_id")} ORDER BY r.active DESC, r.created_at, r.id""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> RuleView(r.toRule(), r.textOrNull("campaign_name"), r.texts("names")) }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): AutomationRule? =
        db.sql("SELECT * FROM automation_rule WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toRule() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, rule: AutomationRule, at: Instant) = db.sql(
        """INSERT INTO automation_rule (id, tenant_id, institution_id, name, trigger, campaign_id, min_score, assignees, assign_owner, task_type, task_subject, task_days, active, message_channel_id, message_template_id, message_purpose, idle_days, created_at)
           VALUES (:id, :tenant, :institution, :name, :trigger, :campaign, :score, :assignees, :assign, :type, :subject, :days, :active, :message_channel, :message_template, :message_purpose, :idle, :at)""",
    ).bind("id", rule.id).bind("tenant", tenantId).bindOrNull("institution", rule.institutionId).bind("at", at.utc()).bindPlan(rule.plan).await()

    override suspend fun update(tenantId: UUID, rule: AutomationRule): Boolean = db.sql(
        """UPDATE automation_rule SET name = :name, trigger = :trigger, campaign_id = :campaign, min_score = :score, assignees = :assignees, assign_owner = :assign, task_type = :type,
           task_subject = :subject, task_days = :days, active = :active, message_channel_id = :message_channel, message_template_id = :message_template, message_purpose = :message_purpose, idle_days = :idle, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindPlan(rule.plan).bind("tenant", tenantId).bind("id", rule.id).bind("version", rule.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun active(tenantId: UUID, trigger: RuleTrigger, institutionId: UUID?): List<AutomationRule> = db.sql(
        "SELECT * FROM automation_rule WHERE tenant_id = :tenant AND trigger = :trigger AND active AND institution_id IS NOT DISTINCT FROM :institution ORDER BY created_at, id",
    ).bind("tenant", tenantId).bind("trigger", trigger.name).bindOrNull("institution", institutionId).map { r -> r.toRule() }.flow().toList()

    override suspend fun nextTurn(tenantId: UUID, id: UUID): Long =
        db.sql("UPDATE automation_rule SET turn = turn + 1, runs = runs + 1 WHERE tenant_id = :tenant AND id = :id RETURNING turn - 1 AS turn").bind("tenant", tenantId).bind("id", id).map { r -> r.long("turn") }.awaitOne()

    override suspend fun tenantsWithIdleRules(): List<UUID> = db.sql("SELECT t.id FROM tenants_with_idle_rules() AS t(id)").map { r -> r.uuid("id") }.flow().toList()

    override suspend fun idleRules(tenantId: UUID): List<AutomationRule> =
        db.sql("SELECT * FROM automation_rule WHERE tenant_id = :tenant AND trigger = 'LEAD_IDLE' AND active ORDER BY created_at, id").bind("tenant", tenantId).map { r -> r.toRule() }.flow().toList()

    /** Lo que escriben las propias automatizaciones no cuenta como atención. */
    override suspend fun claimIdle(tenantId: UUID, rule: AutomationRule, at: Instant, limit: Int): List<UUID> = db.sql(
        """INSERT INTO automation_mark (tenant_id, rule_id, lead_id, at)
           SELECT l.tenant_id, :rule, l.id, :at FROM lead l
           CROSS JOIN LATERAL (SELECT greatest(l.created_at, (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = l.tenant_id AND h.entity_id = l.id AND h.actor_email NOT LIKE 'automatización%'),
               (SELECT max(a.completed_at) FROM sales_activity a WHERE a.tenant_id = l.tenant_id AND a.lead_id = l.id)) AS moved) m
           LEFT JOIN automation_mark k ON k.tenant_id = l.tenant_id AND k.rule_id = :rule AND k.lead_id = l.id
           WHERE l.tenant_id = :tenant AND l.institution_id IS NOT DISTINCT FROM :institution::uuid AND l.status NOT IN ('CONVERTED','DISCARDED') AND m.moved < :since AND (k.at IS NULL OR k.at < m.moved)
               AND (:campaign::uuid IS NULL OR l.campaign_id = :campaign) AND (:score::int IS NULL OR l.score >= :score)
           ORDER BY m.moved, l.id LIMIT :limit
           ON CONFLICT (tenant_id, rule_id, lead_id) DO UPDATE SET at = excluded.at RETURNING lead_id""",
    ).bind("tenant", tenantId).bind("rule", rule.id).bind("at", at.utc()).bindOrNull("institution", rule.institutionId).bind("since", (at - Duration.ofDays(rule.plan.idleDays!!.toLong())).utc())
        .bindOrNull("campaign", rule.plan.campaignId).bindOrNull("score", rule.plan.minScore).bind("limit", limit).map { r -> r.uuid("lead_id") }.flow().toList()

    private fun DatabaseClient.GenericExecuteSpec.bindPlan(p: RulePlan) = bind("name", p.name).bind("trigger", p.trigger.name).bindOrNull("campaign", p.campaignId).bindOrNull("score", p.minScore)
        .bind("assignees", p.assignees.toTypedArray()).bind("assign", p.assignOwner).bindOrNull("type", p.task?.type?.name).bindOrNull("subject", p.task?.subject).bindOrNull("days", p.task?.days)
        .bind("active", p.active).bindOrNull("message_channel", p.message?.channelId).bindOrNull("message_template", p.message?.templateId).bindOrNull("message_purpose", p.message?.purpose?.name).bindOrNull("idle", p.idleDays)

    private fun Readable.toRule() = AutomationRule(
        uuid("id"), uuidOrNull("institution_id"),
        RulePlan(
            text("name"), RuleTrigger.valueOf(text("trigger")), uuidOrNull("campaign_id"), intOrNull("min_score"), uuids("assignees"), bool("assign_owner"),
            textOrNull("task_type")?.let { RuleTask(ActivityType.valueOf(it), text("task_subject"), int("task_days")) }, bool("active"),
            uuidOrNull("message_channel_id")?.let { RuleMessage(it, uuid("message_template_id"), Purpose.valueOf(text("message_purpose"))) }, intOrNull("idle_days"),
        ),
        long("runs"), long("version"),
    )
}
