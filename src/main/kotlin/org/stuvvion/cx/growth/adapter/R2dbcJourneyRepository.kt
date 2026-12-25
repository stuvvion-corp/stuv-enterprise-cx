package org.stuvvion.cx.growth.adapter

import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.growth.application.AttributionBy
import org.stuvvion.cx.growth.application.AttributionModel
import org.stuvvion.cx.growth.application.AttributionRow
import org.stuvvion.cx.growth.application.FunnelStage
import org.stuvvion.cx.growth.application.FunnelStep
import org.stuvvion.cx.growth.application.JourneyKind
import org.stuvvion.cx.growth.application.JourneyRepository
import org.stuvvion.cx.growth.application.JourneyStep
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.domain.InstitutionScope

@Repository
class R2dbcJourneyRepository(private val db: DatabaseClient) : JourneyRepository {
    override suspend fun leadsOf(tenantId: UUID, leadId: UUID): List<UUID> =
        db.sql("SELECT id FROM lead WHERE tenant_id = :tenant AND (id = :id OR duplicate_of = :id) ORDER BY created_at, id").bind("tenant", tenantId).bind("id", leadId).map { r -> r.uuid("id") }.flow().toList()

    override suspend fun leadsOf(tenantId: UUID, customers: Set<UUID>): List<UUID> = db.sql(
        """SELECT l.id FROM lead l LEFT JOIN lead o ON o.tenant_id = l.tenant_id AND o.id = l.duplicate_of
           WHERE l.tenant_id = :tenant AND (l.customer_id = ANY(:customers) OR o.customer_id = ANY(:customers)) ORDER BY l.created_at, l.id""",
    ).bind("tenant", tenantId).bind("customers", customers.toTypedArray()).map { r -> r.uuid("id") }.flow().toList()

    override suspend fun steps(tenantId: UUID, leads: List<UUID>, customers: Set<UUID>): List<JourneyStep> = db.sql(
        """WITH l AS (SELECT l.*, k.name AS campaign, p.title AS page FROM lead l LEFT JOIN campaign k ON k.tenant_id = l.tenant_id AND k.id = l.campaign_id
               LEFT JOIN landing_page p ON p.tenant_id = l.tenant_id AND p.id = l.page_id WHERE l.tenant_id = :tenant AND l.id = ANY(:leads)),
           o AS (SELECT * FROM opportunity WHERE tenant_id = :tenant AND (customer_id = ANY(:customers) OR lead_id = ANY(:leads))),
           s AS (SELECT * FROM sale WHERE tenant_id = :tenant AND customer_id = ANY(:customers))
           SELECT * FROM (
               SELECT created_at AS at, 'ENTRY' AS kind, id, coalesce(campaign, page, source) AS title, nullif(concat_ws(' · ', CASE WHEN campaign IS NOT NULL THEN page END, utm_source, utm_medium, utm_campaign), '') AS detail, NULL::numeric AS amount FROM l
               UNION ALL SELECT contacted_at, 'CONTACTED', id, NULL, NULL, NULL FROM l
               UNION ALL SELECT qualified_at, 'QUALIFIED', id, NULL, NULL, NULL FROM l
               UNION ALL SELECT converted_at, 'CONVERTED', id, NULL, NULL, NULL FROM l
               UNION ALL SELECT discarded_at, 'DISCARDED', id, NULL, discard_reason, NULL FROM l WHERE duplicate_of IS NULL
               UNION ALL SELECT completed_at, 'ACTIVITY', id, subject, outcome, NULL FROM sales_activity a WHERE tenant_id = :tenant AND (lead_id = ANY(:leads) OR customer_id = ANY(:customers) OR opportunity_id IN (SELECT id FROM o))
               UNION ALL SELECT created_at, 'OPPORTUNITY', id, name, NULL, amount FROM o
               UNION ALL SELECT closed_at, status, id, name, lost_reason, amount FROM o WHERE status <> 'OPEN'
               UNION ALL SELECT sold_at, 'SALE', id, product, NULL, amount FROM s
               UNION ALL SELECT (SELECT max(h.occurred_at) FROM growth_history h WHERE h.tenant_id = s.tenant_id AND h.entity_id = s.id), 'SALE_CANCELLED', id, product, cancel_reason, amount FROM s WHERE status = 'CANCELLED'
           ) x WHERE at IS NOT NULL ORDER BY at, array_position(ARRAY['ENTRY','CONTACTED','QUALIFIED','CONVERTED','OPPORTUNITY','WON','LOST','SALE','SALE_CANCELLED','DISCARDED','ACTIVITY'], kind) LIMIT 1000""",
    ).bind("tenant", tenantId).bind("leads", leads.toTypedArray()).bind("customers", customers.toTypedArray())
        .map { r -> JourneyStep(r.instant("at"), JourneyKind.valueOf(r.text("kind")), r.uuid("id"), r.textOrNull("title"), r.textOrNull("detail"), r.get("amount", BigDecimal::class.java)) }.flow().toList()

    /** Quien saltó un paso también lo superó, pero sin hora: no entra en su mediana. */
    override suspend fun funnel(tenantId: UUID, scope: InstitutionScope, since: Instant?, campaignId: UUID?): List<FunnelStep> = db.sql(
        """WITH l AS (SELECT l.*, (SELECT min(s.sold_at) FROM sale s JOIN customer c ON c.tenant_id = s.tenant_id AND c.id = s.customer_id JOIN customer m ON m.tenant_id = l.tenant_id AND m.id = l.customer_id
                   WHERE s.tenant_id = l.tenant_id AND s.status = 'REGISTERED' AND s.sold_at >= l.created_at AND ${canonical("c")} = ${canonical("m")}) AS bought_at
               FROM lead l WHERE l.tenant_id = :tenant AND l.duplicate_of IS NULL AND ${inScope("l.institution_id")} AND (:since::timestamptz IS NULL OR l.created_at >= :since) AND (:campaign::uuid IS NULL OR l.campaign_id = :campaign)),
           r AS (SELECT 'CONTACTED' AS stage, created_at, contacted_at AS at, coalesce(contacted_at, qualified_at, converted_at) IS NOT NULL OR status IN ('CONTACTED','QUALIFIED','CONVERTED') AS reached FROM l
               UNION ALL SELECT 'QUALIFIED', created_at, qualified_at, coalesce(qualified_at, converted_at) IS NOT NULL OR status IN ('QUALIFIED','CONVERTED') FROM l
               UNION ALL SELECT 'CONVERTED', created_at, converted_at, status = 'CONVERTED' FROM l
               UNION ALL SELECT 'BOUGHT', created_at, bought_at, bought_at IS NOT NULL FROM l)
           SELECT 'ENTERED' AS stage, count(*) AS n, NULL::numeric AS hours FROM l
           UNION ALL SELECT stage, count(*) FILTER (WHERE reached), (percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM at - created_at) / 3600) FILTER (WHERE reached AND at IS NOT NULL))::numeric(12,1) FROM r GROUP BY stage""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull<OffsetDateTime>("since", since?.utc()).bindOrNull("campaign", campaignId)
        .map { r -> FunnelStep(FunnelStage.valueOf(r.text("stage")), r.long("n"), r.get("hours", BigDecimal::class.java)) }.flow().toList()
        .let { found -> FunnelStage.entries.map { stage -> found.find { it.stage == stage } ?: FunnelStep(stage, 0, null) } }

    /** Una venta se reconoce a las entradas de su cliente anteriores a ella, contando las repetidas y las fichas unidas. */
    override suspend fun attribution(tenantId: UUID, scope: InstitutionScope, by: AttributionBy, model: AttributionModel, since: Instant?): List<AttributionRow> {
        val (key, name) = when (by) {
            AttributionBy.SOURCE -> "l.source" to "l.source"
            AttributionBy.CAMPAIGN -> "l.campaign_id::text" to "k.name"
            AttributionBy.PAGE -> "l.page_id::text" to "p.title"
            AttributionBy.UTM_SOURCE -> "lower(l.utm_source)" to "lower(l.utm_source)"
            AttributionBy.UTM_MEDIUM -> "lower(l.utm_medium)" to "lower(l.utm_medium)"
            AttributionBy.UTM_CAMPAIGN -> "lower(l.utm_campaign)" to "lower(l.utm_campaign)"
        }
        val weight = when (model) { AttributionModel.FIRST -> "(first = 1)::int::numeric"; AttributionModel.LAST -> "(last = 1)::int::numeric"; AttributionModel.LINEAR -> "1.0 / touches" }
        return db.sql(
            """WITH touch AS (SELECT l.id, l.created_at, l.status, $key AS key, $name AS name, ${canonical("c")} AS customer FROM lead l LEFT JOIN lead o ON o.tenant_id = l.tenant_id AND o.id = l.duplicate_of
                   LEFT JOIN customer c ON c.tenant_id = l.tenant_id AND c.id = coalesce(l.customer_id, o.customer_id) LEFT JOIN campaign k ON k.tenant_id = l.tenant_id AND k.id = l.campaign_id
                   LEFT JOIN landing_page p ON p.tenant_id = l.tenant_id AND p.id = l.page_id WHERE l.tenant_id = :tenant AND ${inScope("l.institution_id")}),
               sold AS (SELECT s.id, s.amount, s.sold_at, ${canonical("c")} AS customer FROM sale s JOIN customer c ON c.tenant_id = s.tenant_id AND c.id = s.customer_id
                   WHERE s.tenant_id = :tenant AND s.status = 'REGISTERED' AND ${inScope("s.institution_id")} AND (:since::timestamptz IS NULL OR s.sold_at >= :since)),
               share AS (SELECT s.id, s.amount, t.key, t.name, count(t.id) OVER w AS touches, row_number() OVER (PARTITION BY s.id ORDER BY t.created_at, t.id) AS first, row_number() OVER (PARTITION BY s.id ORDER BY t.created_at DESC, t.id DESC) AS last
                   FROM sold s LEFT JOIN touch t ON t.customer = s.customer AND t.created_at <= s.sold_at WINDOW w AS (PARTITION BY s.id)),
               credit AS (SELECT key, name, sum(w) AS sales, sum(w * amount) AS revenue FROM (SELECT key, name, amount, CASE WHEN touches = 0 THEN 1 ELSE $weight END AS w FROM share) x GROUP BY key, name),
               entered AS (SELECT key, name, count(*) AS leads, count(*) FILTER (WHERE status = 'CONVERTED') AS converted FROM touch WHERE :since::timestamptz IS NULL OR created_at >= :since GROUP BY key, name)
               SELECT coalesce(e.key, c.key) AS key, coalesce(e.name, c.name) AS name, coalesce(e.leads, 0) AS leads, coalesce(e.converted, 0) AS converted, coalesce(c.sales, 0)::numeric(14,2) AS sales, coalesce(c.revenue, 0)::numeric(20,2) AS revenue,
                   ${if (by == AttributionBy.CAMPAIGN) "(SELECT b.budget FROM campaign b WHERE b.tenant_id = :tenant AND b.id::text = coalesce(e.key, c.key))" else "NULL::numeric"} AS budget
               FROM entered e FULL JOIN credit c ON coalesce(c.key, '') = coalesce(e.key, '') WHERE coalesce(e.leads, 0) > 0 OR c.sales > 0 ORDER BY revenue DESC, leads DESC, name LIMIT 200""",
        ).bind("tenant", tenantId).bindScope(scope).bindOrNull<OffsetDateTime>("since", since?.utc())
            .map { r -> AttributionRow(r.textOrNull("key"), r.textOrNull("name"), r.long("leads"), r.long("converted"), r.decimal("sales"), r.decimal("revenue"), r.get("budget", BigDecimal::class.java)) }.flow().toList()
    }

    /** La ficha que sobrevive si se unió a otra. */
    private fun canonical(alias: String) = "CASE WHEN $alias.merged_into IS NULL THEN $alias.id ELSE $alias.merged_into END"
}
