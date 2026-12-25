package org.stuvvion.cx.growth.adapter

import io.r2dbc.spi.Readable
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.toList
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
import org.stuvvion.cx.growth.application.LandingRepository
import org.stuvvion.cx.growth.application.PageResults
import org.stuvvion.cx.growth.application.PageView
import org.stuvvion.cx.growth.application.PublicPage
import org.stuvvion.cx.growth.application.RuleView
import org.stuvvion.cx.growth.domain.ActivityType
import org.stuvvion.cx.growth.domain.AutomationRule
import org.stuvvion.cx.growth.domain.LandingPage
import org.stuvvion.cx.growth.domain.PageContent
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.RuleMessage
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.growth.domain.RuleTask
import org.stuvvion.cx.growth.domain.RuleTrigger
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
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

    override suspend fun published(tenantId: UUID, slug: String): PublicPage? = db.sql(
        """SELECT p.*, coalesce(i.name, t.name) AS company FROM landing_page p JOIN tenant t ON t.id = p.tenant_id LEFT JOIN institution i ON i.tenant_id = p.tenant_id AND i.id = p.institution_id
           LEFT JOIN campaign k ON k.tenant_id = p.tenant_id AND k.id = p.campaign_id
           WHERE p.tenant_id = :tenant AND p.slug = :slug AND p.status = 'PUBLISHED' AND (k.id IS NULL OR k.status = 'ACTIVE')""",
    ).bind("tenant", tenantId).bind("slug", slug).map { r -> PublicPage(r.toPage(), r.text("company")) }.awaitSingleOrNull()

    override suspend fun countVisit(tenantId: UUID, pageId: UUID, day: LocalDate) = db.sql(
        """INSERT INTO landing_visit AS v (tenant_id, page_id, day, visits) VALUES (:tenant, :page, :day, 1)
           ON CONFLICT (tenant_id, page_id, day) DO UPDATE SET visits = v.visits + 1""",
    ).bind("tenant", tenantId).bind("page", pageId).bind("day", day).await()

    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<PageView> = db.sql(
        """SELECT p.*, k.name AS campaign_name, v.visits, l.leads, l.converted FROM landing_page p LEFT JOIN campaign k ON k.tenant_id = p.tenant_id AND k.id = p.campaign_id
           CROSS JOIN LATERAL (SELECT coalesce(sum(visits), 0)::bigint AS visits FROM landing_visit WHERE tenant_id = p.tenant_id AND page_id = p.id) v
           CROSS JOIN LATERAL (SELECT count(*) AS leads, count(*) FILTER (WHERE status = 'CONVERTED') AS converted FROM lead WHERE tenant_id = p.tenant_id AND page_id = p.id) l
           WHERE p.tenant_id = :tenant AND ${inScope("p.institution_id")} ORDER BY p.status = 'ARCHIVED', p.created_at DESC, p.id""",
    ).bind("tenant", tenantId).bindScope(scope).map { r -> PageView(r.toPage(), r.textOrNull("campaign_name"), PageResults(r.long("visits"), r.long("leads"), r.long("converted"))) }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): LandingPage? =
        db.sql("SELECT * FROM landing_page WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toPage() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, page: LandingPage, at: Instant) = db.sql(
        """INSERT INTO landing_page (id, tenant_id, institution_id, campaign_id, slug, status, title, body, button, thanks, seo_title, seo_description, indexable, ask_company, ask_interest,
               consent_channels, policy_url, created_at)
           VALUES (:id, :tenant, :institution, :campaign, :slug, :status, :title, :body, :button, :thanks, :seo_title, :seo_description, :indexable, :company, :interest, :consents, :policy, :at)""",
    ).bind("id", page.id).bind("tenant", tenantId).bindOrNull("institution", page.institutionId).bindOrNull("campaign", page.campaignId).bind("slug", page.slug).bind("at", at.utc()).bindData(page).await()

    override suspend fun update(tenantId: UUID, page: LandingPage): Boolean = db.sql(
        """UPDATE landing_page SET status = :status, title = :title, body = :body, button = :button, thanks = :thanks, seo_title = :seo_title, seo_description = :seo_description, indexable = :indexable,
           ask_company = :company, ask_interest = :interest, consent_channels = :consents, policy_url = :policy, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindData(page).bind("tenant", tenantId).bind("id", page.id).bind("version", page.version).fetch().awaitRowsUpdated() == 1L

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
        long("version"),
    )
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
        """INSERT INTO automation_rule (id, tenant_id, institution_id, name, trigger, campaign_id, min_score, assignees, assign_owner, task_type, task_subject, task_days, active, message_channel_id, message_template_id, message_purpose, created_at)
           VALUES (:id, :tenant, :institution, :name, :trigger, :campaign, :score, :assignees, :assign, :type, :subject, :days, :active, :message_channel, :message_template, :message_purpose, :at)""",
    ).bind("id", rule.id).bind("tenant", tenantId).bindOrNull("institution", rule.institutionId).bind("at", at.utc()).bindPlan(rule.plan).await()

    override suspend fun update(tenantId: UUID, rule: AutomationRule): Boolean = db.sql(
        """UPDATE automation_rule SET name = :name, trigger = :trigger, campaign_id = :campaign, min_score = :score, assignees = :assignees, assign_owner = :assign, task_type = :type,
           task_subject = :subject, task_days = :days, active = :active, message_channel_id = :message_channel, message_template_id = :message_template, message_purpose = :message_purpose, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindPlan(rule.plan).bind("tenant", tenantId).bind("id", rule.id).bind("version", rule.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun active(tenantId: UUID, trigger: RuleTrigger, institutionId: UUID?): List<AutomationRule> = db.sql(
        "SELECT * FROM automation_rule WHERE tenant_id = :tenant AND trigger = :trigger AND active AND institution_id IS NOT DISTINCT FROM :institution ORDER BY created_at, id",
    ).bind("tenant", tenantId).bind("trigger", trigger.name).bindOrNull("institution", institutionId).map { r -> r.toRule() }.flow().toList()

    override suspend fun nextTurn(tenantId: UUID, id: UUID): Long =
        db.sql("UPDATE automation_rule SET turn = turn + 1, runs = runs + 1 WHERE tenant_id = :tenant AND id = :id RETURNING turn - 1 AS turn").bind("tenant", tenantId).bind("id", id).map { r -> r.long("turn") }.awaitOne()

    private fun DatabaseClient.GenericExecuteSpec.bindPlan(p: RulePlan) = bind("name", p.name).bind("trigger", p.trigger.name).bindOrNull("campaign", p.campaignId).bindOrNull("score", p.minScore)
        .bind("assignees", p.assignees.toTypedArray()).bind("assign", p.assignOwner).bindOrNull("type", p.task?.type?.name).bindOrNull("subject", p.task?.subject).bindOrNull("days", p.task?.days)
        .bind("active", p.active).bindOrNull("message_channel", p.message?.channelId).bindOrNull("message_template", p.message?.templateId).bindOrNull("message_purpose", p.message?.purpose?.name)

    private fun Readable.toRule() = AutomationRule(
        uuid("id"), uuidOrNull("institution_id"),
        RulePlan(
            text("name"), RuleTrigger.valueOf(text("trigger")), uuidOrNull("campaign_id"), intOrNull("min_score"), uuids("assignees"), bool("assign_owner"),
            textOrNull("task_type")?.let { RuleTask(ActivityType.valueOf(it), text("task_subject"), int("task_days")) }, bool("active"),
            uuidOrNull("message_channel_id")?.let { RuleMessage(it, uuid("message_template_id"), Purpose.valueOf(text("message_purpose"))) },
        ),
        long("runs"), long("version"),
    )
}
