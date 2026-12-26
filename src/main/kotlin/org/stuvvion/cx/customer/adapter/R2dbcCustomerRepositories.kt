package org.stuvvion.cx.customer.adapter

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
import org.stuvvion.cx.customer.api.Audience
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.CustomerRef
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.api.Reach
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.customer.api.Writable
import org.stuvvion.cx.customer.application.CustomerRepository
import org.stuvvion.cx.customer.application.MatchRepository
import org.stuvvion.cx.customer.application.MergeView
import org.stuvvion.cx.customer.application.SegmentRepository
import org.stuvvion.cx.customer.domain.Consent
import org.stuvvion.cx.customer.domain.ContactPoint
import org.stuvvion.cx.customer.domain.ContactType
import org.stuvvion.cx.customer.domain.Customer
import org.stuvvion.cx.customer.domain.Document
import org.stuvvion.cx.customer.domain.DocumentType
import org.stuvvion.cx.customer.domain.Match
import org.stuvvion.cx.customer.domain.MatchStatus
import org.stuvvion.cx.customer.domain.Merge
import org.stuvvion.cx.customer.domain.Product
import org.stuvvion.cx.customer.domain.ProductKind
import org.stuvvion.cx.customer.domain.Relation
import org.stuvvion.cx.customer.domain.Segment
import org.stuvvion.cx.customer.domain.SegmentCriteria
import org.stuvvion.cx.customer.domain.TimelineEntry
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.dateOrNull
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.texts
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.adapter.uuids
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

private fun Readable.toCustomer() = Customer(
    uuid("id"), uuidOrNull("institution_id"), CustomerKind.valueOf(text("kind")), text("name"),
    textOrNull("document_type")?.let { Document(DocumentType.valueOf(it), text("document_number")) }, uuidOrNull("merged_into"), instant("created_at"), text("created_by"), long("version"),
)

@Repository
class R2dbcCustomerRepository(private val db: DatabaseClient) : CustomerRepository {
    override suspend fun find(tenantId: UUID, id: UUID): Customer? =
        db.sql("SELECT * FROM customer WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toCustomer() }.awaitSingleOrNull()

    override suspend fun findByDocument(tenantId: UUID, institutionId: UUID?, document: Document): Customer? = db.sql(
        """SELECT * FROM customer WHERE tenant_id = :tenant AND institution_id IS NOT DISTINCT FROM :institution::uuid AND document_type = :type AND document_number = :number AND merged_into IS NULL""",
    ).bind("tenant", tenantId).bindOrNull("institution", institutionId).bind("type", document.type.name).bind("number", document.number).map { r -> r.toCustomer() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, search: String?, criteria: SegmentCriteria, after: UUID?, limit: Int): List<Customer> = db.sql(
        """SELECT c.* FROM customer c WHERE $FILTER
           AND (:after::uuid IS NULL OR (lower(c.name), c.id) > (SELECT lower(a.name), a.id FROM customer a WHERE a.tenant_id = :tenant AND a.id = :after))
           AND (:search::text IS NULL OR position(:search in lower(c.name)) > 0 OR lower(c.document_number) = :search OR EXISTS (
               SELECT 1 FROM customer_contact p JOIN customer f ON f.tenant_id = p.tenant_id AND f.id = p.customer_id
               WHERE p.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id) AND p.active AND p.type <> 'ADDRESS' AND position(:contact in p.value) > 0))
           ORDER BY lower(c.name), c.id LIMIT :limit""",
        // Un teléfono se guarda como +5939…: quien busca 099… lo encuentra igual.
    ).bind("tenant", tenantId).bindCriteria(scope, criteria).bindOrNull("after", after).bindOrNull("search", search).bindOrNull("contact", search?.let(::contactTerm)).bind("limit", limit)
        .map { r -> r.toCustomer() }.flow().toList()

    override suspend fun count(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria): Long =
        db.sql("SELECT count(*) AS n FROM customer c WHERE $FILTER").bind("tenant", tenantId).bindCriteria(scope, criteria).map { r -> r.long("n") }.awaitOne()

    override suspend fun reach(tenantId: UUID, id: UUID, purpose: Purpose): Reach? =
        db.sql("$REACH WHERE c.tenant_id = :tenant AND c.id = :id").bind("tenant", tenantId).bind("reach_purpose", purpose.name).bind("id", id).map { r -> r.toReach() }.awaitSingleOrNull()

    override suspend fun reach(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach> = db.sql(
        "$REACH WHERE $FILTER AND c.institution_id IS NOT DISTINCT FROM :own::uuid AND (:after::uuid IS NULL OR c.id > :after) ORDER BY c.id LIMIT :limit",
    ).bind("tenant", tenantId).bindCriteria(scope, criteria).bindOrNull("own", institutionId).bind("reach_purpose", purpose.name).bindOrNull("after", after).bind("limit", limit).map { r -> r.toReach() }.flow().toList()

    override suspend fun audience(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria, institutionId: UUID?, channel: ContactChannel, purpose: Purpose): Audience = db.sql(
        """SELECT count(*) AS total, count(*) FILTER (WHERE cardinality(addresses) > 0 AND CASE WHEN :w_purpose = 'SERVICE' THEN consent IS DISTINCT FROM false ELSE consent IS TRUE END) AS writable
           FROM ($WRITABLE WHERE $FILTER AND c.institution_id IS NOT DISTINCT FROM :own::uuid) w""",
    ).bind("tenant", tenantId).bindCriteria(scope, criteria).bindOrNull("own", institutionId).bindWritable(channel, purpose).map { r -> Audience(r.long("total"), r.long("writable")) }.awaitOne()

    override suspend fun writable(tenantId: UUID, criteria: SegmentCriteria, institutionId: UUID?, channel: ContactChannel, purpose: Purpose, after: UUID?, limit: Int): List<Writable> = db.sql(
        "$WRITABLE WHERE $FILTER AND c.institution_id IS NOT DISTINCT FROM :own::uuid AND (:after::uuid IS NULL OR c.id > :after) ORDER BY c.id LIMIT :limit",
    ).bind("tenant", tenantId).bindCriteria(InstitutionScope(true, emptySet()), criteria).bindOrNull("own", institutionId).bindWritable(channel, purpose).bindOrNull("after", after).bind("limit", limit)
        .map { r -> Writable(CustomerRef(r.uuid("id"), r.text("name"), r.uuidOrNull("institution_id")), r.texts("addresses"), r.get("consent", Boolean::class.javaObjectType)) }.flow().toList()

    private fun DatabaseClient.GenericExecuteSpec.bindWritable(channel: ContactChannel, purpose: Purpose) =
        bind("w_type", if (channel == ContactChannel.EMAIL) "EMAIL" else "PHONE").bind("w_channel", channel.name).bind("w_purpose", purpose.name)

    private fun Readable.toReach() = Reach(CustomerRef(uuid("id"), text("name"), uuidOrNull("institution_id")), texts("phones"), get("consent", Boolean::class.javaObjectType))

    private fun DatabaseClient.GenericExecuteSpec.bindCriteria(scope: InstitutionScope, c: SegmentCriteria) = bindScope(scope)
        .bindOrNull("kind", c.kind?.name).bindOrNull("institution", c.institutionId).bindOrNull("channel", c.consentChannel?.name).bindOrNull("purpose", c.consentPurpose?.name).bindOrNull("from", c.createdFrom).bindOrNull("batch", c.batchId).bindOrNull("inactive", c.inactiveDays)
        .bindOrNull("has", c.hasProduct?.lowercase()).bindOrNull("lacks", c.lacksProduct?.lowercase()).bindOrNull("campaign", c.campaignId)

    private fun contactTerm(search: String): String {
        val digits = search.filterNot { it in " -()" }
        return if (digits.isNotEmpty() && digits.all { it.isDigit() } && digits.startsWith("0")) digits.drop(1) else if (digits.drop(1).all { it.isDigit() }) digits else search
    }

    override suspend fun insert(tenantId: UUID, customer: Customer) = db.sql(
        """INSERT INTO customer (id, tenant_id, institution_id, kind, name, document_type, document_number, created_at, created_by)
           VALUES (:id, :tenant, :institution, :kind, :name, :type, :number, :at, :by)""",
    ).bind("id", customer.id).bind("tenant", tenantId).bindOrNull("institution", customer.institutionId).bind("kind", customer.kind.name).bind("name", customer.name)
        .bindOrNull("type", customer.document?.type?.name).bindOrNull("number", customer.document?.number).bind("at", customer.createdAt.utc()).bind("by", customer.createdBy).await()

    override suspend fun update(tenantId: UUID, customer: Customer): Boolean = db.sql(
        """UPDATE customer SET name = :name, document_type = :type, document_number = :number, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version AND merged_into IS NULL""",
    ).bind("name", customer.name).bindOrNull("type", customer.document?.type?.name).bindOrNull("number", customer.document?.number)
        .bind("tenant", tenantId).bind("id", customer.id).bind("version", customer.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun family(tenantId: UUID, id: UUID): Set<UUID> =
        db.sql("SELECT id FROM customer WHERE tenant_id = :tenant AND (id = :id OR merged_into = :id)").bind("tenant", tenantId).bind("id", id).map { r -> r.uuid("id") }.flow().toList().toSet()

    // ---- contacto ----
    override suspend fun contacts(tenantId: UUID, family: Set<UUID>): List<ContactPoint> = db.sql(
        "SELECT DISTINCT ON (type, value) * FROM customer_contact WHERE tenant_id = :tenant AND customer_id = ANY(:family) AND active ORDER BY type, value, id",
    ).bind("tenant", tenantId).bind("family", family.toTypedArray()).map { r -> r.toContact() }.flow().toList()

    override suspend fun saveContact(tenantId: UUID, customerId: UUID, contact: ContactPoint) = db.sql(
        """INSERT INTO customer_contact (id, tenant_id, customer_id, type, value, label, active) VALUES (:id, :tenant, :customer, :type, :value, :label, true)
           ON CONFLICT (tenant_id, customer_id, type, value) DO UPDATE SET label = excluded.label, active = true""",
    ).bind("id", contact.id).bind("tenant", tenantId).bind("customer", customerId).bind("type", contact.type.name).bind("value", contact.value).bind("label", contact.label).await()

    override suspend fun addContactIfNew(tenantId: UUID, family: Set<UUID>, customerId: UUID, contact: ContactPoint): Boolean = db.sql(
        """INSERT INTO customer_contact (id, tenant_id, customer_id, type, value, label, active) SELECT :id, :tenant, :customer, :type, :value, :label, true
           WHERE NOT EXISTS (SELECT 1 FROM customer_contact WHERE tenant_id = :tenant AND customer_id = ANY(:family) AND type = :type AND value = :value)""",
    ).bind("id", contact.id).bind("tenant", tenantId).bind("customer", customerId).bind("type", contact.type.name).bind("value", contact.value).bind("label", contact.label)
        .bind("family", family.toTypedArray()).fetch().awaitRowsUpdated() == 1L

    /** Si dos fichas unidas tenían el mismo dato, se retira de las dos. */
    override suspend fun deactivateContact(tenantId: UUID, family: Set<UUID>, id: UUID): ContactPoint? = db.sql(
        """UPDATE customer_contact c SET active = false FROM customer_contact t WHERE t.tenant_id = :tenant AND t.id = :id AND t.active AND t.customer_id = ANY(:family)
           AND c.tenant_id = t.tenant_id AND c.customer_id = ANY(:family) AND c.type = t.type AND c.value = t.value RETURNING c.*""",
    ).bind("tenant", tenantId).bind("id", id).bind("family", family.toTypedArray()).map { r -> r.toContact() }.flow().toList().firstOrNull()

    private fun Readable.toContact() = ContactPoint(uuid("id"), ContactType.valueOf(text("type")), text("value"), text("label"), bool("active"))

    // ---- productos ----
    override suspend fun products(tenantId: UUID, family: Set<UUID>): List<Product> =
        db.sql("SELECT * FROM customer_product WHERE tenant_id = :tenant AND customer_id = ANY(:family) ORDER BY active DESC, lower(name), id").bind("tenant", tenantId).bind("family", family.toTypedArray())
            .map { r -> Product(r.uuid("id"), ProductKind.valueOf(r.text("kind")), r.text("name"), r.textOrNull("reference"), r.dateOrNull("opened_on"), r.bool("active"), r.long("version")) }.flow().toList()

    override suspend fun insert(tenantId: UUID, customerId: UUID, product: Product) = db.sql(
        "INSERT INTO customer_product (id, tenant_id, customer_id, kind, name, reference, opened_on, active) VALUES (:id, :tenant, :customer, :kind, :name, :reference, :opened, :active)",
    ).bind("id", product.id).bind("tenant", tenantId).bind("customer", customerId).bind("kind", product.kind.name).bind("name", product.name)
        .bindOrNull("reference", product.reference).bindOrNull("opened", product.openedOn).bind("active", product.active).await()

    override suspend fun setProductActive(tenantId: UUID, family: Set<UUID>, id: UUID, active: Boolean, version: Long): Boolean = db.sql(
        "UPDATE customer_product SET active = :active, version = version + 1 WHERE tenant_id = :tenant AND customer_id = ANY(:family) AND id = :id AND version = :version",
    ).bind("active", active).bind("tenant", tenantId).bind("family", family.toTypedArray()).bind("id", id).bind("version", version).fetch().awaitRowsUpdated() == 1L

    // ---- relaciones ----
    override suspend fun relations(tenantId: UUID, family: Set<UUID>): List<Relation> = db.sql(
        """SELECT DISTINCT ON (lower(p.name), p.id, c.id) c.id AS company_id, c.name AS company_name, p.id AS person_id, p.name AS person_name, r.title FROM customer_relation r
           JOIN customer rc ON rc.tenant_id = r.tenant_id AND rc.id = r.company_id JOIN customer c ON c.tenant_id = rc.tenant_id AND c.id = CASE WHEN rc.merged_into IS NULL THEN rc.id ELSE rc.merged_into END
           JOIN customer rp ON rp.tenant_id = r.tenant_id AND rp.id = r.person_id JOIN customer p ON p.tenant_id = rp.tenant_id AND p.id = CASE WHEN rp.merged_into IS NULL THEN rp.id ELSE rp.merged_into END
           WHERE r.tenant_id = :tenant AND (r.company_id = ANY(:family) OR r.person_id = ANY(:family)) ORDER BY lower(p.name), p.id, c.id""",
    ).bind("tenant", tenantId).bind("family", family.toTypedArray())
        .map { r -> Relation(r.uuid("company_id"), r.text("company_name"), r.uuid("person_id"), r.text("person_name"), r.text("title")) }.flow().toList()

    override suspend fun saveRelation(tenantId: UUID, companyId: UUID, personId: UUID, title: String) =
        db.sql("INSERT INTO customer_relation (tenant_id, company_id, person_id, title) VALUES (:tenant, :company, :person, :title)")
            .bind("tenant", tenantId).bind("company", companyId).bind("person", personId).bind("title", title).await()

    override suspend fun deleteRelation(tenantId: UUID, company: Set<UUID>, person: Set<UUID>): Boolean =
        db.sql("DELETE FROM customer_relation WHERE tenant_id = :tenant AND company_id = ANY(:company) AND person_id = ANY(:person)")
            .bind("tenant", tenantId).bind("company", company.toTypedArray()).bind("person", person.toTypedArray()).fetch().awaitRowsUpdated() > 0

    // ---- consentimientos e historial ----
    override suspend fun consents(tenantId: UUID, family: Set<UUID>): List<Consent> = db.sql(
        "SELECT DISTINCT ON (channel, purpose) * FROM consent_event WHERE tenant_id = :tenant AND customer_id = ANY(:family) ORDER BY channel, purpose, occurred_at DESC, seq DESC",
    ).bind("tenant", tenantId).bind("family", family.toTypedArray()).map { r ->
        Consent(ContactChannel.valueOf(r.text("channel")), Purpose.valueOf(r.text("purpose")), r.bool("granted"), r.text("evidence"), r.instant("occurred_at"), r.text("recorded_by"))
    }.flow().toList()

    override suspend fun append(tenantId: UUID, customerId: UUID, consent: Consent) = db.sql(
        """INSERT INTO consent_event (tenant_id, customer_id, channel, purpose, granted, evidence, occurred_at, recorded_by)
           VALUES (:tenant, :customer, :channel, :purpose, :granted, :evidence, :at, :by)""",
    ).bind("tenant", tenantId).bind("customer", customerId).bind("channel", consent.channel.name).bind("purpose", consent.purpose.name).bind("granted", consent.granted)
        .bind("evidence", consent.evidence).bind("at", consent.occurredAt.utc()).bind("by", consent.recordedBy).await()

    override suspend fun timeline(tenantId: UUID, family: Set<UUID>, before: Long?, limit: Int): List<TimelineEntry> = db.sql(
        """SELECT * FROM customer_timeline WHERE tenant_id = :tenant AND customer_id = ANY(:family)
           AND (:before::bigint IS NULL OR (occurred_at, seq) < (SELECT b.occurred_at, b.seq FROM customer_timeline b WHERE b.tenant_id = :tenant AND b.seq = :before))
           ORDER BY occurred_at DESC, seq DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bind("family", family.toTypedArray()).bindOrNull("before", before).bind("limit", limit)
        .map { r -> TimelineEntry(r.long("seq"), r.text("type"), r.text("text"), r.instant("occurred_at"), r.text("actor_email")) }.flow().toList()

    override suspend fun append(tenantId: UUID, customerId: UUID, type: String, text: String, at: Instant, actorEmail: String) =
        db.sql("INSERT INTO customer_timeline (tenant_id, customer_id, type, text, occurred_at, actor_email) VALUES (:tenant, :customer, :type, :text, :at, :actor)")
            .bind("tenant", tenantId).bind("customer", customerId).bind("type", type).bind("text", text).bind("at", at.utc()).bind("actor", actorEmail).await()

    private companion object {
        /** Teléfonos y consentimiento para llamadas, sumando las fichas unidas. El teléfono principal va primero. */
        const val REACH = """SELECT c.id, c.name, c.institution_id,
            ARRAY(SELECT p.value FROM customer_contact p JOIN customer f ON f.tenant_id = p.tenant_id AND f.id = p.customer_id WHERE p.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id)
                AND p.active AND p.type = 'PHONE' GROUP BY p.value ORDER BY bool_and(p.label <> 'Principal'), p.value) AS phones,
            (SELECT e.granted FROM consent_event e JOIN customer f ON f.tenant_id = e.tenant_id AND f.id = e.customer_id WHERE e.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id)
                AND e.channel = 'VOICE' AND e.purpose = :reach_purpose ORDER BY e.occurred_at DESC, e.seq DESC LIMIT 1) AS consent
            FROM customer c"""

        /** Como [REACH], para escribir por un canal. */
        const val WRITABLE = """SELECT c.id, c.name, c.institution_id,
            ARRAY(SELECT p.value FROM customer_contact p JOIN customer f ON f.tenant_id = p.tenant_id AND f.id = p.customer_id WHERE p.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id)
                AND p.active AND p.type = :w_type GROUP BY p.value ORDER BY bool_and(p.label <> 'Principal'), p.value) AS addresses,
            (SELECT e.granted FROM consent_event e JOIN customer f ON f.tenant_id = e.tenant_id AND f.id = e.customer_id WHERE e.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id)
                AND e.channel = :w_channel AND e.purpose = :w_purpose ORDER BY e.occurred_at DESC, e.seq DESC LIMIT 1) AS consent
            FROM customer c"""

        /** El consentimiento que cuenta es el último, sumando las fichas unidas. */
        /** Quién tiene un producto vigente, o una venta sin anular, cuyo nombre contiene [name]. */
        private fun owners(name: String) = """SELECT CASE WHEN f.merged_into IS NULL THEN f.id ELSE f.merged_into END FROM (
                   SELECT customer_id FROM customer_product WHERE tenant_id = :tenant AND active AND position($name in lower(name)) > 0
                   UNION SELECT customer_id FROM sale WHERE tenant_id = :tenant AND status <> 'CANCELLED' AND position($name in lower(product)) > 0) o
               JOIN customer f ON f.tenant_id = :tenant AND f.id = o.customer_id"""
        val FILTER = """c.tenant_id = :tenant AND c.merged_into IS NULL AND ${inScope("c.institution_id")}
           AND (:kind::text IS NULL OR c.kind = :kind) AND (:institution::uuid IS NULL OR c.institution_id = :institution) AND (:from::date IS NULL OR c.created_at >= :from::date)
           AND (:channel::text IS NULL OR coalesce((SELECT e.granted FROM consent_event e JOIN customer f ON f.tenant_id = e.tenant_id AND f.id = e.customer_id
               WHERE e.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id) AND e.channel = :channel AND e.purpose = :purpose ORDER BY e.occurred_at DESC, e.seq DESC LIMIT 1), false))
           AND (:batch::uuid IS NULL OR c.id IN (SELECT CASE WHEN f.merged_into IS NULL THEN f.id ELSE f.merged_into END FROM import_row r JOIN customer f ON f.tenant_id = r.tenant_id AND f.id = r.customer_id
               WHERE r.tenant_id = :tenant AND r.batch_id = :batch AND r.status IN ('APPLIED','EXISTING')))
           AND (:inactive::int IS NULL OR (c.created_at < now() - make_interval(days => :inactive) AND NOT EXISTS (SELECT 1 FROM customer_timeline h JOIN customer f ON f.tenant_id = h.tenant_id AND f.id = h.customer_id
               WHERE h.tenant_id = c.tenant_id AND (f.id = c.id OR f.merged_into = c.id) AND h.occurred_at >= now() - make_interval(days => :inactive))))
           AND (:has::text IS NULL OR c.id IN (${owners(":has")})) AND (:lacks::text IS NULL OR c.id NOT IN (${owners(":lacks")}))
           AND (:campaign::uuid IS NULL OR c.id IN (SELECT CASE WHEN f.merged_into IS NULL THEN f.id ELSE f.merged_into END FROM lead l JOIN customer f ON f.tenant_id = l.tenant_id AND f.id = l.customer_id
               WHERE l.tenant_id = :tenant AND l.campaign_id = :campaign))"""
    }
}

@Repository
class R2dbcMatchRepository(private val db: DatabaseClient) : MatchRepository {
    override suspend fun similar(tenantId: UUID, institutionId: UUID?, email: String?, phone: String?, cedula: String?, except: UUID?): List<SimilarCustomer> = db.sql(
        """SELECT c.id, c.name, array_agg(DISTINCT m.reason) AS reasons FROM (
               SELECT p.customer_id AS id, CASE p.type WHEN 'EMAIL' THEN 'correo' ELSE 'teléfono' END AS reason FROM customer_contact p
                   WHERE p.tenant_id = :tenant AND p.active AND ((p.type = 'EMAIL' AND p.value = :email) OR (p.type = 'PHONE' AND p.value = :phone))
               UNION ALL SELECT d.id, 'documento' FROM customer d WHERE d.tenant_id = :tenant AND d.document_type IN ('CEDULA','RUC') AND left(d.document_number, 10) = :cedula
           ) m JOIN customer f ON f.tenant_id = :tenant AND f.id = m.id JOIN customer c ON c.tenant_id = :tenant AND c.id = CASE WHEN f.merged_into IS NULL THEN f.id ELSE f.merged_into END
           WHERE c.institution_id IS NOT DISTINCT FROM :institution::uuid AND c.id IS DISTINCT FROM :except::uuid GROUP BY c.id, c.name ORDER BY lower(c.name), c.id LIMIT 20""",
    ).bind("tenant", tenantId).bindOrNull("email", email).bindOrNull("phone", phone).bindOrNull("cedula", cedula).bindOrNull("institution", institutionId).bindOrNull("except", except)
        .map { r -> SimilarCustomer(r.uuid("id"), r.text("name"), r.texts("reasons")) }.flow().toList()

    override suspend fun propose(tenantId: UUID, one: UUID, other: UUID, reasons: List<String>, at: Instant) = db.sql(
        """INSERT INTO customer_match (id, tenant_id, customer_a, customer_b, reasons, status, created_at)
           VALUES (gen_random_uuid(), :tenant, least(:one::uuid, :other::uuid), greatest(:one::uuid, :other::uuid), :reasons, 'PENDING', :at) ON CONFLICT DO NOTHING""",
    ).bind("tenant", tenantId).bind("one", one).bind("other", other).bind("reasons", reasons.toTypedArray()).bind("at", at.utc()).await()

    override suspend fun find(tenantId: UUID, id: UUID): Match? =
        db.sql("SELECT * FROM customer_match WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toMatch() }.awaitSingleOrNull()

    override suspend fun pending(tenantId: UUID, scope: InstitutionScope, limit: Int): List<Match> = db.sql(
        """SELECT m.* FROM customer_match m JOIN customer c ON c.tenant_id = m.tenant_id AND c.id = m.customer_a
           WHERE m.tenant_id = :tenant AND m.status = 'PENDING' AND ${inScope("c.institution_id")} ORDER BY m.created_at, m.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("limit", limit).map { r -> r.toMatch() }.flow().toList()

    override suspend fun decide(tenantId: UUID, id: UUID, status: MatchStatus, by: String, at: Instant, note: String?): Boolean =
        db.sql("UPDATE customer_match SET status = :status, decided_by = :by, decided_at = :at, note = :note WHERE tenant_id = :tenant AND id = :id AND status = 'PENDING'")
            .bind("status", status.name).bind("by", by).bind("at", at.utc()).bindOrNull("note", note).bind("tenant", tenantId).bind("id", id).fetch().awaitRowsUpdated() == 1L

    override suspend fun lock(tenantId: UUID) {
        db.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))").bind("key", "customer-merge:$tenantId").fetch().awaitRowsUpdated()
    }

    override suspend fun merge(tenantId: UUID, match: UUID, source: UUID, survivor: UUID, documentTaken: Boolean, by: String, at: Instant) {
        val moved = db.sql("UPDATE customer SET merged_into = :survivor, version = version + 1 WHERE tenant_id = :tenant AND (id = :source OR merged_into = :source) RETURNING id")
            .bind("survivor", survivor).bind("tenant", tenantId).bind("source", source).map { r -> r.uuid("id") }.flow().toList() - source
        db.sql(
            """UPDATE customer_match SET status = 'MERGED', survivor_id = :survivor, moved = :moved, document_taken = :taken, decided_by = :by, decided_at = :at
               WHERE tenant_id = :tenant AND id = :match""",
        ).bind("survivor", survivor).bind("moved", moved.toTypedArray()).bind("taken", documentTaken).bind("by", by).bind("at", at.utc()).bind("tenant", tenantId).bind("match", match).await()
        db.sql(
            """WITH moved AS (UPDATE customer_match SET status = 'SUPERSEDED', decided_at = :at WHERE tenant_id = :tenant AND status = 'PENDING' AND :source IN (customer_a, customer_b)
                   AND :survivor NOT IN (customer_a, customer_b) RETURNING CASE WHEN customer_a = :source THEN customer_b ELSE customer_a END AS other, reasons)
               INSERT INTO customer_match (id, tenant_id, customer_a, customer_b, reasons, status, created_at)
               SELECT gen_random_uuid(), :tenant, least(other, :survivor), greatest(other, :survivor), reasons, 'PENDING', :at FROM moved ON CONFLICT DO NOTHING""",
        ).bind("at", at.utc()).bind("tenant", tenantId).bind("source", source).bind("survivor", survivor).await()
    }

    override suspend fun merged(tenantId: UUID, scope: InstitutionScope, limit: Int): List<MergeView> = db.sql(
        """SELECT m.id, m.decided_at, m.decided_by, s.id AS survivor_id, s.name AS survivor_name, o.name AS merged_name FROM customer_match m
           JOIN customer s ON s.tenant_id = m.tenant_id AND s.id = m.survivor_id
           JOIN customer o ON o.tenant_id = m.tenant_id AND o.id = CASE WHEN m.customer_a = m.survivor_id THEN m.customer_b ELSE m.customer_a END
           WHERE m.tenant_id = :tenant AND m.status = 'MERGED' AND ${inScope("s.institution_id")} ORDER BY m.decided_at DESC, m.id LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bind("limit", limit)
        .map { r -> MergeView(r.uuid("id"), r.uuid("survivor_id"), r.text("survivor_name"), r.text("merged_name"), r.instant("decided_at"), r.text("decided_by")) }.flow().toList()

    override suspend fun mergeOf(tenantId: UUID, matchId: UUID): Merge? =
        db.sql("SELECT * FROM customer_match WHERE tenant_id = :tenant AND id = :id AND status = 'MERGED' AND survivor_id IS NOT NULL").bind("tenant", tenantId).bind("id", matchId).map { r ->
            val survivor = r.uuid("survivor_id")
            Merge(matchId, r.uuid("customer_a").takeIf { it != survivor } ?: r.uuid("customer_b"), survivor, r.uuids("moved").toSet(), r.bool("document_taken"))
        }.awaitSingleOrNull()

    override suspend fun separate(tenantId: UUID, merge: Merge, by: String, at: Instant, note: String) {
        db.sql("UPDATE customer SET merged_into = CASE WHEN id = :source THEN NULL ELSE :source::uuid END, version = version + 1 WHERE tenant_id = :tenant AND merged_into = :survivor AND (id = :source OR id = ANY(:moved))")
            .bind("source", merge.source).bind("tenant", tenantId).bind("survivor", merge.survivor).bind("moved", merge.moved.toTypedArray()).await()
        db.sql("UPDATE customer_match SET status = 'SEPARATED', decided_by = :by, decided_at = :at, note = :note WHERE tenant_id = :tenant AND id = :id")
            .bind("by", by).bind("at", at.utc()).bind("note", note).bind("tenant", tenantId).bind("id", merge.matchId).await()
    }

    private fun Readable.toMatch() = Match(uuid("id"), uuid("customer_a"), uuid("customer_b"), texts("reasons"), MatchStatus.valueOf(text("status")), instant("created_at"))
}

@Repository
class R2dbcSegmentRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : SegmentRepository {
    override suspend fun all(tenantId: UUID): List<Segment> = db.sql("SELECT * FROM segment WHERE tenant_id = :tenant ORDER BY lower(name)").bind("tenant", tenantId).map { r ->
        val criteria = mapper.readValue(r.get("criteria", io.r2dbc.postgresql.codec.Json::class.java)!!.asString(), SegmentCriteria::class.java)
        Segment(r.uuid("id"), r.text("name"), criteria, r.text("created_by"), r.instant("created_at"))
    }.flow().toList()

    override suspend fun insert(tenantId: UUID, segment: Segment) = db.sql("INSERT INTO segment (id, tenant_id, name, criteria, created_by, created_at) VALUES (:id, :tenant, :name, :criteria, :by, :at)")
        .bind("id", segment.id).bind("tenant", tenantId).bind("name", segment.name).bind("criteria", mapper.toJson(segment.criteria)).bind("by", segment.createdBy).bind("at", segment.createdAt.utc()).await()

    override suspend fun delete(tenantId: UUID, id: UUID): Boolean =
        db.sql("DELETE FROM segment WHERE tenant_id = :tenant AND id = :id").bind("tenant", tenantId).bind("id", id).fetch().awaitRowsUpdated() == 1L
}
