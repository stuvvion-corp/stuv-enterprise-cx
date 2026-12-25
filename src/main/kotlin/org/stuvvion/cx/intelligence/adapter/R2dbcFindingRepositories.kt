package org.stuvvion.cx.intelligence.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.intelligence.application.FindingRepository
import org.stuvvion.cx.intelligence.application.LeadModelRepository
import org.stuvvion.cx.intelligence.application.LeadModelView
import org.stuvvion.cx.intelligence.application.LeadPrediction
import org.stuvvion.cx.intelligence.domain.ConversionModel
import org.stuvvion.cx.intelligence.domain.Evidence
import org.stuvvion.cx.intelligence.domain.Finding
import org.stuvvion.cx.intelligence.domain.FindingKind
import org.stuvvion.cx.intelligence.domain.FindingStatus
import org.stuvvion.cx.intelligence.domain.LeadFacts
import org.stuvvion.cx.intelligence.domain.Observation
import org.stuvvion.cx.intelligence.domain.Severity
import org.stuvvion.cx.intelligence.domain.Training
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.decimal
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcFindingRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : FindingRepository {
    override suspend fun open(tenantId: UUID): List<Finding> = db.sql("SELECT * FROM finding WHERE tenant_id = :tenant AND status = 'OPEN'").bind("tenant", tenantId).map { r -> r.toFinding() }.flow().toList()

    override suspend fun decided(tenantId: UUID, since: Instant): List<Finding> =
        db.sql("SELECT * FROM finding WHERE tenant_id = :tenant AND status IN ('ACCEPTED','DISMISSED') AND closed_at >= :since").bind("tenant", tenantId).bind("since", since.utc()).map { r -> r.toFinding() }.flow().toList()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, kinds: Set<FindingKind>, status: FindingStatus?, after: UUID?, limit: Int): List<Finding> = db.sql(
        """SELECT * FROM finding WHERE tenant_id = :tenant AND ${inScope("institution_id")} AND kind = ANY(:kinds) AND (:status::text IS NULL OR status = :status)
           AND (:after::uuid IS NULL OR (first_seen_at, id) < (SELECT a.first_seen_at, a.id FROM finding a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY first_seen_at DESC, id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("kinds", kinds.map { it.name }.toTypedArray()).bindOrNull("status", status?.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toFinding() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): Finding? = db.sql("SELECT * FROM finding WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toFinding() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, finding: Finding) = db.sql(
        """INSERT INTO finding (id, tenant_id, institution_id, kind, key, severity, title, detail, advice, method, evidence, subject_id, first_seen_at, last_seen_at, status)
           VALUES (:id, :tenant, :institution, :kind, :key, :severity, :title, :detail, :advice, :method, :evidence, :subject, :first, :last, 'OPEN')""",
    ).bind("id", finding.id).bind("tenant", tenantId).bindOrNull("institution", finding.seen.institutionId).bind("kind", finding.seen.kind.name).bind("key", finding.seen.key).bind("method", finding.seen.method)
        .bindOrNull("subject", finding.seen.subjectId).bind("first", finding.firstSeenAt.utc()).bindSeen(finding).await()

    override suspend fun update(tenantId: UUID, finding: Finding): Boolean = db.sql(
        """UPDATE finding SET severity = :severity, title = :title, detail = :detail, advice = :advice, evidence = :evidence, last_seen_at = :last, status = :status, note = :note, task_id = :task, closed_at = :closed, closed_by = :by,
           version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version AND status = 'OPEN'""",
    ).bind("tenant", tenantId).bind("id", finding.id).bind("version", finding.version).bindSeen(finding).bind("status", finding.status.name).bindOrNull("note", finding.note).bindOrNull("task", finding.taskId)
        .bindOrNull<OffsetDateTime>("closed", finding.closedAt?.utc()).bindOrNull("by", finding.closedBy).fetch().awaitRowsUpdated() == 1L

    private fun DatabaseClient.GenericExecuteSpec.bindSeen(f: Finding) = bind("severity", f.seen.severity.name).bind("title", f.seen.title).bind("detail", f.seen.detail).bind("advice", f.seen.advice)
        .bind("evidence", mapper.toJson(f.seen.evidence)).bind("last", f.lastSeenAt.utc())

    private fun Readable.toFinding() = Finding(
        uuid("id"),
        Observation(
            FindingKind.valueOf(text("kind")), uuidOrNull("institution_id"), text("key"), Severity.valueOf(text("severity")), text("title"), text("detail"), text("advice"), text("method"),
            mapper.readValue<List<Evidence>>(get("evidence", Json::class.java)!!.asString()), uuidOrNull("subject_id"),
        ),
        instant("first_seen_at"), instant("last_seen_at"), FindingStatus.valueOf(text("status")), textOrNull("note"), uuidOrNull("task_id"), instantOrNull("closed_at"), textOrNull("closed_by"), long("version"),
    )
}

private const val FACTS = """l.id, l.version, l.source, l.campaign_id, l.email IS NOT NULL AS email, l.phone IS NOT NULL AS phone, l.company IS NOT NULL AS company, l.interest IS NOT NULL AS interest, l.page_id IS NOT NULL AS page,
    cardinality(l.consent_channels) > 0 AS consent, l.status = 'CONVERTED' AS converted"""

@Repository
class R2dbcLeadModelRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : LeadModelRepository {
    override suspend fun owners(tenantId: UUID): List<UUID?> =
        db.sql("SELECT DISTINCT institution_id FROM lead WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> listOf(r.uuidOrNull("institution_id")) }.flow().toList().map { it.single() }

    override suspend fun current(tenantId: UUID): List<LeadModelView> =
        db.sql("SELECT DISTINCT ON (institution_id) * FROM lead_model WHERE tenant_id = :tenant ORDER BY institution_id, number DESC").bind("tenant", tenantId).map { r ->
            val model = r.get("plan", Json::class.java)?.let { mapper.readValue<ConversionModel>(it.asString()) }
            LeadModelView(r.int("number"), r.uuidOrNull("institution_id"), r.instant("trained_at"), Training(r.int("samples"), r.int("conversions"), r.get("auc", BigDecimal::class.java)?.toDouble(), model, r.text("verdict")))
        }.flow().toList()

    override suspend fun finished(tenantId: UUID, institutionId: UUID?, since: Instant): List<LeadFacts> = db.sql(
        """SELECT $FACTS FROM lead l WHERE l.tenant_id = :tenant AND l.institution_id IS NOT DISTINCT FROM :institution AND l.status IN ('CONVERTED','DISCARDED') AND l.duplicate_of IS NULL AND l.created_at >= :since
           ORDER BY l.created_at DESC, l.id LIMIT 20000""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("since", since.utc()).map { r -> r.toFacts() }.flow().toList().reversed()

    override suspend fun insert(tenantId: UUID, institutionId: UUID?, training: Training, at: Instant) = db.sql(
        """INSERT INTO lead_model (tenant_id, number, institution_id, trained_at, samples, conversions, auc, plan, verdict)
           SELECT :tenant, coalesce(max(number), 0) + 1, :institution, :at, :samples, :conversions, :auc, :plan, :verdict FROM lead_model WHERE tenant_id = :tenant""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("at", at.utc()).bind("samples", training.samples).bind("conversions", training.conversions).bindOrNull("auc", training.auc?.rounded())
        .bindOrNull("plan", training.model?.let { mapper.toJson(it) }).bind("verdict", training.verdict).await()

    override suspend fun unscored(tenantId: UUID, institutionId: UUID?, model: Int, limit: Int): List<LeadFacts> = db.sql(
        """SELECT $FACTS FROM lead l LEFT JOIN lead_prediction p ON p.tenant_id = l.tenant_id AND p.lead_id = l.id WHERE l.tenant_id = :tenant AND l.institution_id IS NOT DISTINCT FROM :institution
           AND l.status IN ('NEW','CONTACTED','QUALIFIED') AND (p.lead_id IS NULL OR p.model <> :model OR p.lead_version <> l.version) ORDER BY l.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("model", model).bind("limit", limit).map { r -> r.toFacts() }.flow().toList()

    override suspend fun save(tenantId: UUID, model: Int, scored: List<Triple<LeadFacts, Double, List<String>>>, at: Instant) {
        for ((lead, probability, reasons) in scored) db.sql(
            """INSERT INTO lead_prediction (tenant_id, lead_id, model, lead_version, probability, reasons, computed_at) VALUES (:tenant, :lead, :model, :version, :probability, :reasons, :at)
               ON CONFLICT (tenant_id, lead_id) DO UPDATE SET model = excluded.model, lead_version = excluded.lead_version, probability = excluded.probability, reasons = excluded.reasons, computed_at = excluded.computed_at""",
        ).bind("tenant", tenantId).bind("lead", lead.id).bind("model", model).bind("version", lead.version).bind("probability", probability.rounded()).bind("reasons", reasons.toTypedArray()).bind("at", at.utc()).await()
    }

    override suspend fun forget(tenantId: UUID, unusable: List<UUID?>) = db.sql(
        """DELETE FROM lead_prediction p USING lead l WHERE p.tenant_id = :tenant AND l.tenant_id = p.tenant_id AND l.id = p.lead_id
           AND (l.status IN ('CONVERTED','DISCARDED') OR l.institution_id = ANY(:unusable) OR (:own AND l.institution_id IS NULL))""",
    ).bind("tenant", tenantId).bind("unusable", unusable.filterNotNull().toTypedArray()).bind("own", null in unusable).await()

    override suspend fun ranked(tenantId: UUID, scope: InstitutionScope, limit: Int): List<LeadPrediction> =
        db.sql("$PREDICTION AND ${inScope("l.institution_id")} AND l.status IN ('NEW','CONTACTED','QUALIFIED') ORDER BY p.probability DESC, l.created_at DESC, l.id LIMIT :limit").bind("tenant", tenantId).bindScope(scope).bind("limit", limit)
            .map { r -> r.toPrediction() }.flow().toList()

    override suspend fun of(tenantId: UUID, leadId: UUID): LeadPrediction? = db.sql("$PREDICTION AND l.id = :id").bind("tenant", tenantId).bind("id", leadId).map { r -> r.toPrediction() }.awaitSingleOrNull()

    override suspend fun campaignNames(tenantId: UUID): Map<UUID, String> =
        db.sql("SELECT id, name FROM campaign WHERE tenant_id = :tenant").bind("tenant", tenantId).map { r -> r.uuid("id") to r.text("name") }.flow().toList().toMap()

    private fun Double.rounded(): BigDecimal = BigDecimal(this).setScale(4, RoundingMode.HALF_UP)
    private fun Readable.toFacts() = LeadFacts(uuid("id"), long("version"), text("source"), uuidOrNull("campaign_id"), bool("email"), bool("phone"), bool("company"), bool("interest"), bool("page"), bool("consent"), bool("converted"))
    private fun Readable.toPrediction() = LeadPrediction(
        uuid("id"), text("name"), uuidOrNull("institution_id"), text("status"), textOrNull("owner"), int("score"), decimal("probability").toDouble(), texts("reasons"), int("model"), instant("computed_at"),
    )

    private companion object {
        const val PREDICTION = """SELECT l.id, l.name, l.institution_id, l.status, m.display_name AS owner, l.score, p.probability, p.reasons, p.model, p.computed_at FROM lead_prediction p JOIN lead l ON l.tenant_id = p.tenant_id AND l.id = p.lead_id
            LEFT JOIN member m ON m.tenant_id = l.tenant_id AND m.id = l.owner_id WHERE p.tenant_id = :tenant"""
    }
}
