package org.stuvvion.cx.customer.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.api.Audience
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.api.Reach
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.customer.api.Writable
import org.stuvvion.cx.customer.domain.Consent
import org.stuvvion.cx.customer.domain.ContactPoint
import org.stuvvion.cx.customer.domain.Customer
import org.stuvvion.cx.customer.domain.Document
import org.stuvvion.cx.customer.domain.Match
import org.stuvvion.cx.customer.domain.MatchStatus
import org.stuvvion.cx.customer.domain.Merge
import org.stuvvion.cx.customer.domain.Product
import org.stuvvion.cx.customer.domain.Relation
import org.stuvvion.cx.customer.domain.Segment
import org.stuvvion.cx.customer.domain.SegmentCriteria
import org.stuvvion.cx.customer.domain.TimelineEntry
import org.stuvvion.cx.shared.domain.InstitutionScope

interface CustomerRepository {
    /** La ficha tal cual está guardada, aunque se haya unido a otra. */
    suspend fun find(tenantId: UUID, id: UUID): Customer?
    /** La ficha vigente con ese documento en esa institución. */
    suspend fun findByDocument(tenantId: UUID, institutionId: UUID?, document: Document): Customer?
    suspend fun page(tenantId: UUID, scope: InstitutionScope, search: String?, criteria: SegmentCriteria, after: UUID?, limit: Int): List<Customer>
    suspend fun count(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria): Long
    suspend fun reach(tenantId: UUID, id: UUID, purpose: Purpose): Reach?
    suspend fun reach(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach>
    suspend fun insert(tenantId: UUID, customer: Customer)
    suspend fun update(tenantId: UUID, customer: Customer): Boolean
    suspend fun audience(tenantId: UUID, scope: InstitutionScope, criteria: SegmentCriteria, institutionId: UUID?, channel: ContactChannel, purpose: Purpose): Audience
    suspend fun writable(tenantId: UUID, criteria: SegmentCriteria, institutionId: UUID?, channel: ContactChannel, purpose: Purpose, after: UUID?, limit: Int): List<Writable>
    suspend fun family(tenantId: UUID, id: UUID): Set<UUID>

    suspend fun contacts(tenantId: UUID, family: Set<UUID>): List<ContactPoint>
    /** Añade el dato o reactiva el que ya existía. */
    suspend fun saveContact(tenantId: UUID, customerId: UUID, contact: ContactPoint)
    /** Añade el dato solo si nunca estuvo: el que una persona retiró no vuelve. */
    suspend fun addContactIfNew(tenantId: UUID, family: Set<UUID>, customerId: UUID, contact: ContactPoint): Boolean
    suspend fun deactivateContact(tenantId: UUID, family: Set<UUID>, id: UUID): ContactPoint?

    suspend fun products(tenantId: UUID, family: Set<UUID>): List<Product>
    suspend fun insert(tenantId: UUID, customerId: UUID, product: Product)
    suspend fun setProductActive(tenantId: UUID, family: Set<UUID>, id: UUID, active: Boolean, version: Long): Boolean

    suspend fun relations(tenantId: UUID, family: Set<UUID>): List<Relation>
    suspend fun saveRelation(tenantId: UUID, companyId: UUID, personId: UUID, title: String)
    suspend fun deleteRelation(tenantId: UUID, company: Set<UUID>, person: Set<UUID>): Boolean

    /** Lo vigente por canal y finalidad. */
    suspend fun consents(tenantId: UUID, family: Set<UUID>): List<Consent>
    suspend fun append(tenantId: UUID, customerId: UUID, consent: Consent)

    suspend fun timeline(tenantId: UUID, family: Set<UUID>, before: Long?, limit: Int): List<TimelineEntry>
    suspend fun append(tenantId: UUID, customerId: UUID, type: String, text: String, at: Instant, actorEmail: String)
}

data class MergeView(val id: UUID, val survivorId: UUID, val survivorName: String, val mergedName: String, val mergedAt: Instant, val mergedBy: String)

interface MatchRepository {
    /** Fichas vigentes de la misma institución que comparten correo, teléfono o documento equivalente. */
    suspend fun similar(tenantId: UUID, institutionId: UUID?, email: String?, phone: String?, cedula: String?, except: UUID?): List<SimilarCustomer>
    /** No hace nada si el par ya se propuso alguna vez: lo que una persona descartó no vuelve a aparecer. */
    suspend fun propose(tenantId: UUID, one: UUID, other: UUID, reasons: List<String>, at: Instant)
    suspend fun find(tenantId: UUID, id: UUID): Match?
    suspend fun pending(tenantId: UUID, scope: InstitutionScope, limit: Int): List<Match>
    suspend fun decide(tenantId: UUID, id: UUID, status: MatchStatus, by: String, at: Instant, note: String?): Boolean
    /** Pone en fila las uniones del tenant. */
    suspend fun lock(tenantId: UUID)
    /** Une [source] a [survivor], junto con las que ya se habían unido a ella, y traslada sus otros pares pendientes. */
    suspend fun merge(tenantId: UUID, match: UUID, source: UUID, survivor: UUID, documentTaken: Boolean, by: String, at: Instant)
    /** Las que se pueden deshacer, de la más reciente a la más antigua. */
    suspend fun merged(tenantId: UUID, scope: InstitutionScope, limit: Int): List<MergeView>
    suspend fun mergeOf(tenantId: UUID, matchId: UUID): Merge?
    /** Devuelve [merge].source y las que llegaron con ella a como estaban. */
    suspend fun separate(tenantId: UUID, merge: Merge, by: String, at: Instant, note: String)
}

interface SegmentRepository {
    suspend fun all(tenantId: UUID): List<Segment>
    suspend fun insert(tenantId: UUID, segment: Segment)
    suspend fun delete(tenantId: UUID, id: UUID): Boolean
}
