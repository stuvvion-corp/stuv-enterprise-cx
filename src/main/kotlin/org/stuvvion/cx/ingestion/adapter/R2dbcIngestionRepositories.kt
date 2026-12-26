package org.stuvvion.cx.ingestion.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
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
import org.stuvvion.cx.ingestion.application.AcceptedRecord
import org.stuvvion.cx.ingestion.application.BatchFilter
import org.stuvvion.cx.ingestion.application.BatchRepository
import org.stuvvion.cx.ingestion.application.BatchSummary
import org.stuvvion.cx.ingestion.application.Claim
import org.stuvvion.cx.ingestion.application.DataView
import org.stuvvion.cx.ingestion.application.IngestionDirectory
import org.stuvvion.cx.ingestion.application.IngestionWork
import org.stuvvion.cx.ingestion.application.IntakeChannelRepository
import org.stuvvion.cx.ingestion.application.RemoteFile
import org.stuvvion.cx.ingestion.application.TemplateRepository
import org.stuvvion.cx.ingestion.domain.Batch
import org.stuvvion.cx.ingestion.domain.BatchStatus
import org.stuvvion.cx.ingestion.domain.Channel
import org.stuvvion.cx.ingestion.domain.ChannelPlan
import org.stuvvion.cx.ingestion.domain.ImportedRow
import org.stuvvion.cx.ingestion.domain.IntakeChannel
import org.stuvvion.cx.ingestion.domain.Issue
import org.stuvvion.cx.ingestion.domain.LogEntry
import org.stuvvion.cx.ingestion.domain.Quarantine
import org.stuvvion.cx.ingestion.domain.RowCounts
import org.stuvvion.cx.ingestion.domain.RowStatus
import org.stuvvion.cx.ingestion.domain.ScanResult
import org.stuvvion.cx.ingestion.domain.StoredFile
import org.stuvvion.cx.ingestion.domain.Template
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.TemplateStatus
import org.stuvvion.cx.ingestion.domain.TemplateVersion
import org.stuvvion.cx.shared.adapter.Databases
import org.stuvvion.cx.shared.adapter.TenantSearch
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.application.ContentVault
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

private inline fun <reified T : Any> Readable.json(name: String, mapper: JsonMapper): T = mapper.readValue<T>(get(name, Json::class.java)!!.asString())

@Repository
class R2dbcTemplateRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : TemplateRepository {
    override suspend fun all(tenantId: UUID): List<Template> =
        db.sql("SELECT * FROM import_template WHERE tenant_id = :tenant ORDER BY active DESC, lower(name), id").bind("tenant", tenantId).map { r -> r.toTemplate() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID, lock: Boolean): Template? =
        db.sql("SELECT * FROM import_template WHERE tenant_id = :tenant AND id = :id${if (lock) " FOR UPDATE" else ""}").bind("tenant", tenantId).bind("id", id).map { r -> r.toTemplate() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, template: Template) = db.sql("INSERT INTO import_template (id, tenant_id, institution_id, name, active) VALUES (:id, :tenant, :institution, :name, :active)")
        .bind("id", template.id).bind("tenant", tenantId).bindOrNull("institution", template.institutionId).bind("name", template.name).bind("active", template.active).await()

    override suspend fun update(tenantId: UUID, template: Template): Boolean =
        db.sql("UPDATE import_template SET name = :name, active = :active, published_version = :published, version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version")
            .bind("name", template.name).bind("active", template.active).bindOrNull("published", template.publishedVersion).bind("tenant", tenantId).bind("id", template.id).bind("version", template.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun versions(tenantId: UUID, templateId: UUID): List<TemplateVersion> =
        db.sql("SELECT * FROM import_template_version WHERE tenant_id = :tenant AND template_id = :id ORDER BY number DESC").bind("tenant", tenantId).bind("id", templateId).map { r -> r.toVersion() }.flow().toList()

    override suspend fun version(tenantId: UUID, templateId: UUID, number: Int): TemplateVersion? =
        db.sql("SELECT * FROM import_template_version WHERE tenant_id = :tenant AND template_id = :id AND number = :number").bind("tenant", tenantId).bind("id", templateId).bind("number", number)
            .map { r -> r.toVersion() }.awaitSingleOrNull()

    override suspend fun append(tenantId: UUID, templateId: UUID, version: TemplateVersion) = db.sql(
        """INSERT INTO import_template_version (tenant_id, template_id, number, plan, status, restored_from, created_by, created_email, created_at)
           VALUES (:tenant, :template, :number, :plan, :status, :restored, :by, :email, :at)""",
    ).bind("tenant", tenantId).bind("template", templateId).bind("number", version.number).bind("plan", mapper.toJson(version.plan)).bind("status", version.status.name).bindOrNull("restored", version.restoredFrom)
        .bind("by", version.createdBy).bind("email", version.createdEmail).bind("at", version.createdAt.utc()).await()

    override suspend fun decide(tenantId: UUID, templateId: UUID, number: Int, status: TemplateStatus, by: UUID?, email: String?, at: Instant?, note: String?) = db.sql(
        """UPDATE import_template_version SET status = :status, decided_by = :by, decided_email = :email, decided_at = :at, note = :note
           WHERE tenant_id = :tenant AND template_id = :template AND number = :number""",
    ).bind("status", status.name).bindOrNull("by", by).bindOrNull("email", email).bindOrNull("at", at?.utc()).bindOrNull("note", note).bind("tenant", tenantId).bind("template", templateId).bind("number", number).await()

    override suspend fun published(tenantId: UUID, institutionId: UUID?): List<Pair<Template, TemplateVersion>> =
        all(tenantId).filter { it.active && it.institutionId == institutionId && it.publishedVersion != null }.map { it to version(tenantId, it.id, it.publishedVersion!!)!! }

    private fun Readable.toTemplate() = Template(uuid("id"), uuidOrNull("institution_id"), text("name"), bool("active"), intOrNull("published_version"), long("version"))
    private fun Readable.toVersion() = TemplateVersion(
        int("number"), json<TemplatePlan>("plan", mapper), TemplateStatus.valueOf(text("status")), intOrNull("restored_from"), uuid("created_by"), text("created_email"), instant("created_at"),
        uuidOrNull("decided_by"), textOrNull("decided_email"), instantOrNull("decided_at"), textOrNull("note"),
    )
}

@Repository
class R2dbcBatchRepository(private val db: DatabaseClient, private val mapper: JsonMapper, private val vault: ContentVault) : BatchRepository {
    // ---- archivos ----
    override suspend fun insert(tenantId: UUID, file: StoredFile) = db.sql(
        "INSERT INTO import_file (id, tenant_id, institution_id, name, size, sha256, received_at) VALUES (:id, :tenant, :institution, :name, :size, :sha, :at)",
    ).bind("id", file.id).bind("tenant", tenantId).bindOrNull("institution", file.institutionId).bind("name", file.name).bind("size", file.size).bind("sha", file.sha256).bind("at", file.receivedAt.utc()).await()

    override suspend fun appendChunk(tenantId: UUID, fileId: UUID, position: Int, data: ByteArray) =
        db.sql("INSERT INTO import_file_chunk (tenant_id, file_id, position, data) VALUES (:tenant, :file, :position, :data)").bind("tenant", tenantId).bind("file", fileId).bind("position", position)
            .bind("data", vault.seal(tenantId, "$fileId/$position", data)).await()

    override suspend fun chunk(tenantId: UUID, fileId: UUID, position: Int): ByteArray? =
        db.sql("SELECT data FROM import_file_chunk WHERE tenant_id = :tenant AND file_id = :file AND position = :position").bind("tenant", tenantId).bind("file", fileId).bind("position", position)
            .map { r -> r.get("data", ByteArray::class.java)!! }.awaitSingleOrNull()?.let { vault.open(tenantId, "$fileId/$position", it) }

    override suspend fun file(tenantId: UUID, id: UUID): StoredFile? = db.sql("SELECT * FROM import_file WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id)
        .map { r -> StoredFile(r.uuid("id"), r.uuidOrNull("institution_id"), r.text("name"), r.long("size"), r.text("sha256"), r.instant("received_at")) }.awaitSingleOrNull()

    override suspend fun arrivedBefore(tenantId: UUID, file: StoredFile): Boolean = db.sql(
        """SELECT EXISTS (SELECT 1 FROM import_file f JOIN import_batch b ON b.tenant_id = f.tenant_id AND b.file_id = f.id JOIN import_file me ON me.tenant_id = f.tenant_id AND me.id = :id
           WHERE f.tenant_id = :tenant AND f.sha256 = :sha AND f.institution_id IS NOT DISTINCT FROM :institution::uuid AND (f.received_at, f.id) < (me.received_at, me.id)
           AND b.status NOT IN ('DISCARDED','FAILED')) AS found""",
    ).bind("id", file.id).bind("tenant", tenantId).bind("sha", file.sha256).bindOrNull("institution", file.institutionId).map { r -> r.bool("found") }.awaitOne()

    // ---- lotes ----
    override suspend fun insert(tenantId: UUID, batch: Batch) = db.sql(
        """INSERT INTO import_batch (id, tenant_id, institution_id, file_id, parent_id, channel, channel_id, sender, actor_id, actor_email, created_at, status, template_id, released, quarantine, detail)
           VALUES (:id, :tenant, :institution, :file, :parent, :channel, :channel_id, :sender, :actor, :email, :at, :status, :template, :released, :quarantine, :detail)""",
    ).bind("id", batch.id).bind("tenant", tenantId).bindOrNull("institution", batch.institutionId).bind("file", batch.fileId).bindOrNull("parent", batch.parentId).bind("channel", batch.channel.name)
        .bindOrNull("channel_id", batch.channelId).bind("sender", batch.sender).bind("actor", batch.actorId).bind("email", batch.actorEmail).bind("at", batch.createdAt.utc()).bind("status", batch.status.name)
        .bindOrNull("template", batch.templateId).bind("released", batch.released).bindOrNull("quarantine", batch.quarantine?.name).bindOrNull("detail", batch.detail).await()

    override suspend fun find(tenantId: UUID, id: UUID, lock: Boolean): Batch? =
        db.sql("SELECT * FROM import_batch WHERE tenant_id = :tenant AND id = :id${if (lock) " FOR UPDATE" else ""}").bind("tenant", tenantId).bind("id", id).map { r -> r.toBatch() }.awaitSingleOrNull()

    override suspend fun summary(tenantId: UUID, id: UUID): BatchSummary? = db.sql("$SUMMARY WHERE b.tenant_id = :tenant AND b.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toSummary() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, view: DataView, filter: BatchFilter, after: UUID?, limit: Int): List<BatchSummary> = db.sql(
        """$SUMMARY WHERE b.tenant_id = :tenant AND $VISIBLE AND (:status::text IS NULL OR b.status = :status) AND (:institution::uuid IS NULL OR b.institution_id = :institution)
           AND (:after::uuid IS NULL OR (b.created_at, b.id) < (SELECT a.created_at, a.id FROM import_batch a WHERE a.tenant_id = :tenant AND a.id = :after))
           ORDER BY b.created_at DESC, b.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindView(view).bindOrNull("status", filter.status?.name).bindOrNull("institution", filter.institutionId).bindOrNull("after", after).bind("limit", limit).map { r -> r.toSummary() }.flow().toList()

    override suspend fun children(tenantId: UUID, id: UUID): List<BatchSummary> =
        db.sql("$SUMMARY WHERE b.tenant_id = :tenant AND b.parent_id = :id ORDER BY b.created_at, f.name, b.id").bind("tenant", tenantId).bind("id", id).map { r -> r.toSummary() }.flow().toList()

    override suspend fun totals(tenantId: UUID, view: DataView): Map<BatchStatus, Long> = db.sql("SELECT b.status, count(*) AS n FROM import_batch b WHERE b.tenant_id = :tenant AND $VISIBLE GROUP BY b.status")
        .bind("tenant", tenantId).bindView(view).map { r -> BatchStatus.valueOf(r.text("status")) to r.long("n") }.flow().toList().toMap()

    override suspend fun save(tenantId: UUID, batch: Batch) = db.sql(
        """UPDATE import_batch SET status = :status, template_id = :template, template_version = :version, released = :released, quarantine = :quarantine, detail = :detail, scan = :scan, total = :total, valid = :valid,
           rejected = :rejected, applied = :applied, existing = :existing, failed = :failed, decided_id = :decided, decided_email = :decided_email, finished_at = :finished, lease_until = NULL, attempts = 0
           WHERE tenant_id = :tenant AND id = :id""",
    ).bind("status", batch.status.name).bindOrNull("template", batch.templateId).bindOrNull("version", batch.templateVersion).bind("released", batch.released).bindOrNull("quarantine", batch.quarantine?.name)
        .bindOrNull("detail", batch.detail).bind("scan", batch.scan.name).bind("total", batch.counts.total).bind("valid", batch.counts.valid).bind("rejected", batch.counts.rejected).bind("applied", batch.counts.applied)
        .bind("existing", batch.counts.existing).bind("failed", batch.counts.failed).bindOrNull("decided", batch.decidedId).bindOrNull("decided_email", batch.decidedEmail).bindOrNull("finished", batch.finishedAt?.utc())
        .bind("tenant", tenantId).bind("id", batch.id).await()

    // ---- reserva ----
    override suspend fun claim(tenantId: UUID, now: Instant, until: Instant): Claim? = db.sql(
        """UPDATE import_batch SET lease_until = :until, lease_token = lease_token + 1, attempts = attempts + 1 WHERE tenant_id = :tenant AND id = (
               SELECT id FROM import_batch WHERE tenant_id = :tenant AND status IN ('RECEIVED','VALIDATING','APPLYING') AND (lease_until IS NULL OR lease_until < :now)
               ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("until", until.utc()).bind("tenant", tenantId).bind("now", now.utc()).map { r -> Claim(r.toBatch(), r.long("lease_token"), r.int("attempts")) }.awaitSingleOrNull()

    override suspend fun renew(tenantId: UUID, batchId: UUID, token: Long, until: Instant): Boolean =
        db.sql("UPDATE import_batch SET lease_until = :until WHERE tenant_id = :tenant AND id = :id AND lease_token = :token AND status IN ('RECEIVED','VALIDATING','APPLYING')")
            .bind("until", until.utc()).bind("tenant", tenantId).bind("id", batchId).bind("token", token).fetch().awaitRowsUpdated() == 1L

    // ---- registros ----
    /** Viaja como texto y no como jsonb, que reordenaría las columnas de la fila original. */
    override suspend fun insertRows(tenantId: UUID, batchId: UUID, rows: List<ImportedRow>) = db.sql(
        """INSERT INTO import_row (tenant_id, batch_id, number, raw, data, key, status, issues)
           SELECT :tenant, :batch, r.number, r.raw, r.data, r.key, r.status, r.issues
           FROM json_to_recordset(:rows::json) AS r(number int, raw json, data jsonb, key text, status text, issues jsonb) ON CONFLICT DO NOTHING""",
    ).bind("tenant", tenantId).bind("batch", batchId)
        .bind("rows", mapper.writeValueAsString(rows.map { mapOf("number" to it.number, "raw" to it.raw.cleaned(), "data" to it.data, "key" to it.key, "status" to it.status.name, "issues" to it.issues) })).await()

    /** PostgreSQL no admite el carácter nulo en un texto. */
    private fun Map<String, String?>.cleaned() = entries.associate { (k, v) -> k.replace("\u0000", "") to v?.replace("\u0000", "\uFFFD") }

    override suspend fun rows(tenantId: UUID, batchId: UUID, status: RowStatus?, after: Int, limit: Int): List<ImportedRow> =
        db.sql("SELECT * FROM import_row WHERE tenant_id = :tenant AND batch_id = :batch AND number > :after AND (:status::text IS NULL OR status = :status) ORDER BY number LIMIT :limit")
            .bind("tenant", tenantId).bind("batch", batchId).bind("after", after).bindOrNull("status", status?.name).bind("limit", limit).map { r -> r.toRow() }.flow().toList()

    override suspend fun row(tenantId: UUID, batchId: UUID, number: Int): ImportedRow? =
        db.sql("SELECT * FROM import_row WHERE tenant_id = :tenant AND batch_id = :batch AND number = :number").bind("tenant", tenantId).bind("batch", batchId).bind("number", number).map { r -> r.toRow() }.awaitSingleOrNull()

    override suspend fun update(tenantId: UUID, batchId: UUID, row: ImportedRow): Boolean = db.sql(
        """UPDATE import_row SET fixes = :fixes, data = :data, key = :key, status = :status, issues = :issues, customer_id = :customer, version = version + 1
           WHERE tenant_id = :tenant AND batch_id = :batch AND number = :number AND version = :version""",
    ).bind("fixes", mapper.toJson(row.fixes)).bind("data", mapper.toJson(row.data)).bindOrNull("key", row.key).bind("status", row.status.name).bind("issues", mapper.toJson(row.issues)).bindOrNull("customer", row.customerId)
        .bind("tenant", tenantId).bind("batch", batchId).bind("number", row.number).bind("version", row.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun appendChange(tenantId: UUID, batchId: UUID, number: Int, before: Map<String, String?>, after: Map<String, String?>, at: Instant, by: String) =
        db.sql("INSERT INTO import_row_change (tenant_id, batch_id, number, before, after, occurred_at, actor_email) VALUES (:tenant, :batch, :number, :before, :after, :at, :by)")
            .bind("tenant", tenantId).bind("batch", batchId).bind("number", number).bind("before", mapper.toJson(before)).bind("after", mapper.toJson(after)).bind("at", at.utc()).bind("by", by).await()

    override suspend fun keyTaken(tenantId: UUID, batchId: UUID, key: String, except: Int): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM import_row WHERE tenant_id = :tenant AND batch_id = :batch AND key = :key AND number <> :except AND status = 'VALID') AS found")
            .bind("tenant", tenantId).bind("batch", batchId).bind("key", key).bind("except", except).map { r -> r.bool("found") }.awaitOne()

    override suspend fun acceptAll(tenantId: UUID, batchId: UUID) =
        db.sql("UPDATE import_row SET status = 'APPLIED', version = version + 1 WHERE tenant_id = :tenant AND batch_id = :batch AND status = 'VALID'").bind("tenant", tenantId).bind("batch", batchId).await()

    override suspend fun count(tenantId: UUID, batchId: UUID): RowCounts = db.sql("SELECT status, count(*)::int AS n FROM import_row WHERE tenant_id = :tenant AND batch_id = :batch GROUP BY status")
        .bind("tenant", tenantId).bind("batch", batchId).map { r -> RowStatus.valueOf(r.text("status")) to r.int("n") }.flow().toList().toMap().let { n ->
            // valid = superaron la validación, se hayan aplicado ya o no.
            RowCounts(n.values.sum(), n.values.sum() - (n[RowStatus.REJECTED] ?: 0), n[RowStatus.REJECTED] ?: 0, n[RowStatus.APPLIED] ?: 0, n[RowStatus.EXISTING] ?: 0, n[RowStatus.FAILED] ?: 0)
        }

    override suspend fun records(tenantId: UUID, view: DataView, search: String, limit: Int): List<AcceptedRecord> = db.sql(
        """SELECT r.*, b.id AS found_batch, b.template_id, b.template_version, b.created_at AS arrived, f.name AS file_name, i.name AS institution_name FROM import_row r
           JOIN import_batch b ON b.tenant_id = r.tenant_id AND b.id = r.batch_id JOIN import_file f ON f.tenant_id = b.tenant_id AND f.id = b.file_id
           LEFT JOIN institution i ON i.tenant_id = b.tenant_id AND i.id = b.institution_id
           WHERE r.tenant_id = :tenant AND r.status = 'APPLIED' AND r.key LIKE :search AND $VISIBLE ORDER BY b.created_at DESC, r.key, r.number LIMIT :limit""",
    ).bind("tenant", tenantId).bindView(view).bind("search", search.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%").bind("limit", limit)
        .map { r -> AcceptedRecord(r.uuid("found_batch"), r.int("number"), r.textOrNull("institution_name"), r.text("file_name"), r.instant("arrived"), r.toRow(), r.uuid("template_id"), r.int("template_version")) }.flow().toList()

    // ---- historial ----
    override suspend fun log(tenantId: UUID, batchId: UUID, note: Boolean, text: String, at: Instant, by: String) =
        db.sql("INSERT INTO import_log (tenant_id, batch_id, note, text, occurred_at, actor_email) VALUES (:tenant, :batch, :note, :text, :at, :by)")
            .bind("tenant", tenantId).bind("batch", batchId).bind("note", note).bind("text", text).bind("at", at.utc()).bind("by", by).await()

    override suspend fun history(tenantId: UUID, batchId: UUID): List<LogEntry> = db.sql("SELECT * FROM import_log WHERE tenant_id = :tenant AND batch_id = :batch ORDER BY seq").bind("tenant", tenantId).bind("batch", batchId)
        .map { r -> LogEntry(r.long("seq"), r.bool("note"), r.text("text"), r.instant("occurred_at"), r.text("actor_email")) }.flow().toList()

    private fun Readable.toBatch() = Batch(
        uuid("id"), uuidOrNull("institution_id"), uuid("file_id"), uuidOrNull("parent_id"), Channel.valueOf(text("channel")), uuidOrNull("channel_id"), text("sender"), uuid("actor_id"), text("actor_email"), instant("created_at"),
        BatchStatus.valueOf(text("status")), uuidOrNull("template_id"), intOrNull("template_version"), bool("released"), textOrNull("quarantine")?.let(Quarantine::valueOf), textOrNull("detail"), ScanResult.valueOf(text("scan")),
        RowCounts(int("total"), int("valid"), int("rejected"), int("applied"), int("existing"), int("failed")), uuidOrNull("decided_id"), textOrNull("decided_email"), instantOrNull("finished_at"),
    )
    private fun Readable.toSummary() = BatchSummary(toBatch(), text("file_name"), long("file_size"), textOrNull("template_name"), textOrNull("institution_name"))
    private fun Readable.toRow() = ImportedRow(int("number"), json("raw", mapper), json("fixes", mapper), json("data", mapper), textOrNull("key"), RowStatus.valueOf(text("status")), json<List<Issue>>("issues", mapper), uuidOrNull("customer_id"), long("version"))

    private fun DatabaseClient.GenericExecuteSpec.bindView(view: DataView) = bindScope(view.scope).bind("own", view.own)

    private companion object {
        const val SUMMARY = """SELECT b.*, f.name AS file_name, f.size AS file_size, t.name AS template_name, i.name AS institution_name FROM import_batch b
            JOIN import_file f ON f.tenant_id = b.tenant_id AND f.id = b.file_id LEFT JOIN import_template t ON t.tenant_id = b.tenant_id AND t.id = b.template_id
            LEFT JOIN institution i ON i.tenant_id = b.tenant_id AND i.id = b.institution_id"""
        /** Lo mismo que [DataView.sees], en la consulta. */
        const val VISIBLE = "((b.institution_id IS NULL AND :own) OR (b.institution_id IS NOT NULL AND (:scope_all OR b.institution_id = ANY(:scope_ids))))"
    }
}

@Repository
class R2dbcIntakeChannelRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : IntakeChannelRepository {
    override suspend fun all(tenantId: UUID): List<IntakeChannel> =
        db.sql("SELECT * FROM intake_channel WHERE tenant_id = :tenant ORDER BY active DESC, kind, id").bind("tenant", tenantId).map { r -> r.toChannel() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): IntakeChannel? =
        db.sql("SELECT * FROM intake_channel WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toChannel() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, channel: IntakeChannel, secret: ByteArray?) = db.sql(
        """INSERT INTO intake_channel (id, tenant_id, institution_id, kind, plan, active, handle, secret, owner_id, owner_email, next_poll_at)
           VALUES (:id, :tenant, :institution, :kind, :plan, :active, :handle, :secret, :owner, :email, now())""",
    ).bind("id", channel.id).bind("tenant", tenantId).bind("institution", channel.institutionId).bind("kind", channel.kind.name).bind("plan", mapper.toJson(channel.plan)).bind("active", channel.active)
        .bindOrNull("handle", channel.handle).bindOrNull("secret", secret).bind("owner", channel.ownerId).bind("email", channel.ownerEmail).await()

    override suspend fun update(tenantId: UUID, channel: IntakeChannel, secret: ByteArray?): Boolean = db.sql(
        """UPDATE intake_channel SET plan = :plan, active = :active, handle = :handle, secret = coalesce(:secret, secret), owner_id = :owner, owner_email = :email, next_poll_at = now(), last_error = NULL,
           version = version + 1 WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bind("plan", mapper.toJson(channel.plan)).bind("active", channel.active).bindOrNull("handle", channel.handle).bindOrNull("secret", secret).bind("owner", channel.ownerId).bind("email", channel.ownerEmail)
        .bind("tenant", tenantId).bind("id", channel.id).bind("version", channel.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun secret(tenantId: UUID, id: UUID): ByteArray? = db.sql("SELECT secret FROM intake_channel WHERE tenant_id = :tenant AND id = :id AND secret IS NOT NULL").bind("tenant", tenantId).bind("id", id)
        .map { r -> r.get("secret", ByteArray::class.java)!! }.awaitSingleOrNull()

    override suspend fun used(tenantId: UUID, id: UUID, at: Instant, error: String?) =
        db.sql("UPDATE intake_channel SET last_used_at = CASE WHEN :error::text IS NULL THEN :at ELSE last_used_at END, last_error = :error WHERE tenant_id = :tenant AND id = :id")
            .bindOrNull("error", error).bind("at", at.utc()).bind("tenant", tenantId).bind("id", id).await()

    override suspend fun unseen(tenantId: UUID, id: UUID, files: List<RemoteFile>): List<RemoteFile> {
        if (files.isEmpty()) return files
        val seen = db.sql("SELECT name, size, modified_at FROM intake_fetched WHERE tenant_id = :tenant AND channel_id = :channel AND name = ANY(:names)").bind("tenant", tenantId).bind("channel", id)
            .bind("names", files.map { it.name }.toTypedArray()).map { r -> RemoteFile(r.text("name"), r.long("size"), r.instant("modified_at")) }.flow().toList().toSet()
        return files.filter { it !in seen }
    }

    override suspend fun fetched(tenantId: UUID, id: UUID, file: RemoteFile, at: Instant) =
        db.sql("INSERT INTO intake_fetched (tenant_id, channel_id, name, size, modified_at, fetched_at) VALUES (:tenant, :channel, :name, :size, :modified, :at) ON CONFLICT DO NOTHING")
            .bind("tenant", tenantId).bind("channel", id).bind("name", file.name).bind("size", file.size).bind("modified", file.modifiedAt.utc()).bind("at", at.utc()).await()

    override suspend fun takeDue(tenantId: UUID, kind: Channel, now: Instant, next: Instant): List<IntakeChannel> = db.sql(
        """UPDATE intake_channel SET next_poll_at = :next WHERE tenant_id = :tenant AND id IN (
               SELECT id FROM intake_channel WHERE tenant_id = :tenant AND kind = :kind AND active AND secret IS NOT NULL AND next_poll_at <= :now FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("next", next.utc()).bind("kind", kind.name).bind("tenant", tenantId).bind("now", now.utc()).map { r -> r.toChannel() }.flow().toList()

    private fun Readable.toChannel() = IntakeChannel(
        uuid("id"), uuid("institution_id"), Channel.valueOf(text("kind")), json<ChannelPlan>("plan", mapper), bool("active"), textOrNull("handle"), get("secret", ByteArray::class.java) != null, uuid("owner_id"), text("owner_email"),
        instantOrNull("last_used_at"), textOrNull("last_error"), long("version"),
    )
}

@Repository
class R2dbcIngestionDirectory(private val db: DatabaseClient, private val databases: Databases, private val search: TenantSearch) : IngestionDirectory {
    override suspend fun tenantsWith(work: IngestionWork): List<UUID> = search.withWork("ingestion_tenants(:key)", work.name)
    override suspend fun channel(kind: Channel, handle: String): Pair<UUID, UUID>? =
        databases.everywhere({ it.first }, complete = true) {
            db.sql("SELECT tenant_id, id FROM ingestion_channel(:kind, :handle) WHERE tenant_open(tenant_id)").bind("kind", kind.name).bind("handle", handle).map { r -> r.uuid("tenant_id") to r.uuid("id") }.flow().toList()
        }.firstOrNull()
}
