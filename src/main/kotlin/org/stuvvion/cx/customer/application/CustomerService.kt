package org.stuvvion.cx.customer.application

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.customer.api.Audience
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.CustomerRef
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.ImportOutcome
import org.stuvvion.cx.customer.api.ImportedCustomer
import org.stuvvion.cx.customer.api.NewCustomer
import org.stuvvion.cx.customer.api.PastContact
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.api.Reach
import org.stuvvion.cx.customer.api.SimilarCustomer
import org.stuvvion.cx.customer.api.Writable
import org.stuvvion.cx.customer.api.documentType
import org.stuvvion.cx.customer.domain.Consent
import org.stuvvion.cx.customer.domain.ContactPoint
import org.stuvvion.cx.customer.domain.ContactType
import org.stuvvion.cx.customer.domain.Customer
import org.stuvvion.cx.customer.domain.Document
import org.stuvvion.cx.customer.domain.DocumentType
import org.stuvvion.cx.customer.domain.Match
import org.stuvvion.cx.customer.domain.MatchStatus
import org.stuvvion.cx.customer.domain.Product
import org.stuvvion.cx.customer.domain.ProductKind
import org.stuvvion.cx.customer.domain.Relation
import org.stuvvion.cx.customer.domain.Segment
import org.stuvvion.cx.customer.domain.SegmentCriteria
import org.stuvvion.cx.customer.domain.TimelineEntry
import org.stuvvion.cx.customer.domain.masked
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

/** Todo lo que se sabe del cliente, salvo su historial, que se pide por páginas. */
data class Profile360(val customer: Customer, val contacts: List<ContactPoint>, val products: List<Product>, val consents: List<Consent>, val relations: List<Relation>)

data class CustomerDraft(
    val institutionId: UUID?, val kind: CustomerKind, val name: String, val documentType: DocumentType?, val documentNumber: String?, val email: String?, val phone: String?,
)

data class MatchView(val id: UUID, val reasons: List<String>, val createdAt: Instant, val a: Profile360, val b: Profile360)
data class SegmentView(val segment: Segment, val customers: Long)

/** Lo que una persona puede anotar a mano en el historial. El resto de tipos llega por eventos. */
enum class InteractionType { NOTE, CALL, EMAIL, MESSAGE, MEETING, COMPLAINT }

class CustomerService(
    private val customers: CustomerRepository, private val matches: MatchRepository, private val segments: SegmentRepository,
    private val institutions: Institutions, private val locks: Locks, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) : Customers, LockTarget {
    // ---- consulta ----
    /** Un documento completo o un dato de contacto en la búsqueda encuentra la ficha; el documento nunca se busca por partes. */
    suspend fun page(caller: Caller, search: String?, criteria: SegmentCriteria, after: UUID?, limit: Int): List<Customer> = gate.allow(caller, Permission.CUSTOMERS_READ) { actor ->
        customers.page(caller.tenantId, institutions.scope(caller, actor), search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }, criteria.checked(), after, limit.coerceIn(1, 200)).map { it.visibleTo(actor) }
    }

    suspend fun profile(caller: Caller, id: UUID): Profile360 = gate.allow(caller, Permission.CUSTOMERS_READ) { actor -> profileOf(caller, actor, visible(caller, actor, id)) }

    suspend fun timeline(caller: Caller, id: UUID, before: Long?, limit: Int): List<TimelineEntry> = gate.allow(caller, Permission.CUSTOMERS_READ) { actor ->
        customers.timeline(caller.tenantId, customers.family(caller.tenantId, visible(caller, actor, id).id), before, limit.coerceIn(1, 200))
    }

    // ---- ficha ----
    suspend fun create(caller: Caller, draft: CustomerDraft): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, draft.institutionId)
        profileOf(caller, actor, add(caller, actor, draft))
    }

    /** [documentNumber] null conserva el documento actual: quien lo ve enmascarado puede editar el resto. */
    suspend fun update(caller: Caller, id: UUID, name: String, documentType: DocumentType?, documentNumber: String?, version: Long): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val before = editable(caller, actor, id)
        val after = before.copy(name = requiredText(name, "Nombre", 160), document = document(documentType, documentNumber) ?: before.document, version = version)
        if (!customers.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, "customer.updated", before.id, snapshot(before), snapshot(after))
        if (after.document != before.document) proposeMatches(caller, after, null, null)
        profileOf(caller, actor, after.copy(version = version + 1))
    }

    suspend fun addContact(caller: Caller, id: UUID, type: ContactType, value: String, label: String): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = editable(caller, actor, id)
        val contact = contact(type, value, label)
        customers.saveContact(caller.tenantId, customer.id, contact)
        record(caller, actor, "customer.contact_added", customer.id, after = mapOf("type" to type.name, "value" to masked(contact.value)))
        proposeMatches(caller, customer, contact.value.takeIf { type == ContactType.EMAIL }, contact.value.takeIf { type == ContactType.PHONE })
        profileOf(caller, actor, customer)
    }

    suspend fun removeContact(caller: Caller, id: UUID, contactId: UUID): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = editable(caller, actor, id)
        val removed = customers.deactivateContact(caller.tenantId, customers.family(caller.tenantId, customer.id), contactId) ?: throw NotFoundException("No existe ese dato de contacto.")
        record(caller, actor, "customer.contact_removed", customer.id, before = mapOf("type" to removed.type.name, "value" to masked(removed.value)))
        profileOf(caller, actor, customer)
    }

    suspend fun addProduct(caller: Caller, id: UUID, kind: ProductKind, name: String, reference: String?, openedOn: LocalDate?): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = editable(caller, actor, id)
        val product = Product(UUID.randomUUID(), kind, requiredText(name, "Nombre"), optionalText(reference, "Referencia", 60), openedOn, true, 1)
        customers.insert(caller.tenantId, customer.id, product)
        record(caller, actor, "customer.product_added", customer.id, after = mapOf("kind" to kind.name, "name" to product.name, "reference" to product.reference?.let(::masked)))
        profileOf(caller, actor, customer)
    }

    suspend fun setProductActive(caller: Caller, id: UUID, productId: UUID, active: Boolean, version: Long): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = editable(caller, actor, id)
        val family = customers.family(caller.tenantId, customer.id)
        val before = customers.products(caller.tenantId, family).find { it.id == productId } ?: throw NotFoundException("No existe ese producto.")
        if (!customers.setProductActive(caller.tenantId, family, productId, active, version)) throw staleVersion()
        record(caller, actor, "customer.product_changed", customer.id, mapOf("name" to before.name, "active" to before.active), mapOf("name" to before.name, "active" to active))
        profileOf(caller, actor, customer)
    }

    suspend fun relate(caller: Caller, companyId: UUID, personId: UUID, title: String): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val company = visible(caller, actor, companyId)
        val person = visible(caller, actor, personId)
        if (company.kind != CustomerKind.COMPANY || person.kind != CustomerKind.PERSON) throw InvalidInputException("Se relaciona una empresa con una persona.")
        if (company.institutionId != person.institutionId) throw InvalidInputException("La empresa y la persona pertenecen a instituciones distintas.")
        val role = requiredText(title, "Cargo", 80)
        // Reemplaza la relación anterior, también si se registró con una ficha que luego se unió a estas.
        customers.deleteRelation(caller.tenantId, customers.family(caller.tenantId, company.id), customers.family(caller.tenantId, person.id))
        customers.saveRelation(caller.tenantId, company.id, person.id, role)
        record(caller, actor, "customer.contact_person_set", company.id, after = mapOf("personId" to person.id, "title" to role))
        profileOf(caller, actor, company)
    }

    suspend fun unrelate(caller: Caller, companyId: UUID, personId: UUID): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val company = visible(caller, actor, companyId)
        val removed = customers.deleteRelation(caller.tenantId, customers.family(caller.tenantId, company.id), customers.family(caller.tenantId, personId))
        if (!removed) throw NotFoundException("Esa persona no es contacto de la empresa.")
        record(caller, actor, "customer.contact_person_removed", company.id, before = mapOf("personId" to personId))
        profileOf(caller, actor, company)
    }

    /** Conceder o retirar añade un registro; los anteriores quedan como evidencia. */
    suspend fun recordConsent(caller: Caller, id: UUID, channel: ContactChannel, purpose: Purpose, granted: Boolean, evidence: String): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = visible(caller, actor, id)
        append(caller, actor, customer.id, Consent(channel, purpose, granted, requiredText(evidence, "Evidencia", 300), clock.instant(), actor.email))
        profileOf(caller, actor, customer)
    }

    suspend fun addInteraction(caller: Caller, id: UUID, type: InteractionType, text: String) = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val customer = visible(caller, actor, id)
        customers.append(caller.tenantId, customer.id, type.name, requiredText(text, "Detalle", 1000), clock.instant(), actor.email)
        record(caller, actor, "customer.interaction_added", customer.id, after = mapOf("type" to type.name))
    }

    // ---- posibles duplicados ----
    suspend fun pendingMatches(caller: Caller): List<MatchView> = gate.allow(caller, Permission.CUSTOMERS_MERGE) { actor ->
        matches.pending(caller.tenantId, institutions.scope(caller, actor), 50).map {
            MatchView(it.id, it.reasons, it.createdAt, profileOf(caller, actor, visible(caller, actor, it.customerA)), profileOf(caller, actor, visible(caller, actor, it.customerB)))
        }
    }

    /** Une las dos fichas y conserva [survivorId]. Nada se borra: la otra queda enlazada y su historia se lee desde la que sobrevive. */
    suspend fun merge(caller: Caller, matchId: UUID, survivorId: UUID): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MERGE) { actor ->
        matches.lock(caller.tenantId)
        val match = pendingMatch(caller, matchId)
        if (survivorId != match.customerA && survivorId != match.customerB) throw InvalidInputException("Elige una de las dos fichas.")
        val survivor = editable(caller, actor, survivorId)
        val source = editable(caller, actor, if (survivorId == match.customerA) match.customerB else match.customerA)
        if (survivor.kind != source.kind) throw ConflictException("Una persona y una empresa no se pueden unir. Descarta la coincidencia o corrige la ficha.")
        val (kept, other) = survivor.document to source.document
        if (kept != null && other != null && kept.type == other.type && kept != other) throw ConflictException("Tienen documentos distintos del mismo tipo: no son el mismo cliente.")
        val takesDocument = kept == null && other != null
        matches.merge(caller.tenantId, matchId, source.id, survivor.id, takesDocument, actor.email, clock.instant())
        var merged = survivor
        if (takesDocument) {
            merged = survivor.copy(document = other)
            if (!customers.update(caller.tenantId, merged)) throw staleVersion()
            merged = merged.copy(version = survivor.version + 1)
        }
        customers.append(caller.tenantId, survivor.id, "MERGED", "Se unió con la ficha duplicada «${source.name}»", clock.instant(), actor.email)
        record(caller, actor, "customer.merged", survivor.id, snapshot(source), snapshot(merged) + ("mergedId" to source.id))
        profileOf(caller, actor, merged)
    }

    suspend fun merges(caller: Caller): List<MergeView> = gate.allow(caller, Permission.CUSTOMERS_MERGE) { actor -> matches.merged(caller.tenantId, institutions.scope(caller, actor), 50) }

    /** Deshace una unión. Lo que se registró después de unirlas se queda en la ficha que se conservó: no hay forma de saber de quién era. */
    suspend fun separate(caller: Caller, matchId: UUID, note: String): Profile360 = gate.allow(caller, Permission.CUSTOMERS_MERGE) { actor ->
        matches.lock(caller.tenantId)
        val merge = matches.mergeOf(caller.tenantId, matchId) ?: throw NotFoundException("No existe esa unión o ya no se puede deshacer.")
        val source = customers.find(caller.tenantId, merge.source)!!
        val survivor = visible(caller, actor, merge.survivor)
        if (survivor.id != merge.survivor || source.mergedInto != survivor.id) throw ConflictException("La ficha que se conservó se unió después a otra. Separa primero esa unión.")
        val reason = requiredText(note, "Motivo", 300)
        // Antes de devolver la ficha, para que el documento no esté en las dos.
        if (merge.documentTaken && survivor.document == source.document && !customers.update(caller.tenantId, survivor.copy(document = null))) throw staleVersion()
        matches.separate(caller.tenantId, merge, actor.email, clock.instant(), reason)
        customers.append(caller.tenantId, survivor.id, "SEPARATED", "Se separó de la ficha «${source.name}»: $reason", clock.instant(), actor.email)
        customers.append(caller.tenantId, source.id, "SEPARATED", "Se separó de la ficha «${survivor.name}»: $reason", clock.instant(), actor.email)
        record(caller, actor, "customer.separated", survivor.id, after = mapOf("separatedId" to source.id, "note" to reason))
        profileOf(caller, actor, visible(caller, actor, source.id))
    }

    suspend fun dismiss(caller: Caller, matchId: UUID, note: String) = gate.allow(caller, Permission.CUSTOMERS_MERGE) { actor ->
        matches.lock(caller.tenantId)
        val match = pendingMatch(caller, matchId)
        visible(caller, actor, match.customerA)
        val reason = requiredText(note, "Motivo", 300)
        matches.decide(caller.tenantId, matchId, MatchStatus.DISMISSED, actor.email, clock.instant(), reason)
        record(caller, actor, "customer.match_dismissed", match.customerA, after = mapOf("otherId" to match.customerB, "note" to reason))
    }

    // ---- segmentos ----
    suspend fun segments(caller: Caller): List<SegmentView> = gate.allow(caller, Permission.CUSTOMERS_READ) { actor ->
        val scope = institutions.scope(caller, actor)
        segments.all(caller.tenantId).filter { scope.sees(it.criteria.institutionId) }.map { SegmentView(it, customers.count(caller.tenantId, scope, it.criteria)) }
    }

    suspend fun createSegment(caller: Caller, name: String, criteria: SegmentCriteria): SegmentView = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, criteria.institutionId)
        val segment = Segment.of(name, criteria, actor.email, clock.instant())
        segments.insert(caller.tenantId, segment)
        record(caller, actor, "segment.created", segment.id, after = mapOf("name" to segment.name, "criteria" to segment.criteria), type = "segment")
        SegmentView(segment, customers.count(caller.tenantId, institutions.scope(caller, actor), segment.criteria))
    }

    suspend fun deleteSegment(caller: Caller, id: UUID) = gate.allow(caller, Permission.CUSTOMERS_MANAGE) { actor ->
        val scope = institutions.scope(caller, actor)
        val segment = segments.all(caller.tenantId).find { it.id == id && scope.sees(it.criteria.institutionId) } ?: throw NotFoundException("No existe ese segmento.")
        segments.delete(caller.tenantId, id)
        record(caller, actor, "segment.deleted", id, before = mapOf("name" to segment.name, "criteria" to segment.criteria), type = "segment")
    }

    // ---- para otros contextos ----
    override suspend fun find(tenantId: UUID, id: UUID): CustomerRef? = current(tenantId, id)?.let { CustomerRef(it.id, it.name, it.institutionId) }

    override suspend fun byDocument(tenantId: UUID, institutionId: UUID?, document: String): CustomerRef? {
        val type = documentType(document) ?: return null
        return customers.findByDocument(tenantId, institutionId, Document.of(DocumentType.valueOf(type), document))?.let { find(tenantId, it.id) }
    }

    override suspend fun family(tenantId: UUID, id: UUID) = customers.family(tenantId, id)

    override suspend fun similar(tenantId: UUID, institutionId: UUID?, email: String?, phone: String?): List<SimilarCustomer> = matches.similar(tenantId, institutionId, email, phone, null, null)

    override suspend fun register(caller: Caller, actor: Actor, customer: NewCustomer): CustomerRef {
        val created = add(caller, actor, CustomerDraft(customer.institutionId, customer.kind, customer.name, null, null, customer.email, customer.phone))
        recordConsents(caller, actor, created.id, customer.marketingConsents, customer.consentAt, customer.consentEvidence)
        return CustomerRef(created.id, created.name, created.institutionId)
    }

    override suspend fun import(caller: Caller, actor: Actor, customer: ImportedCustomer): ImportOutcome {
        val document = customer.document?.let { Document.of(DocumentType.valueOf(documentType(it) ?: throw InvalidInputException("El número de documento no es válido.")), it) }
        val existing = document?.let { customers.findByDocument(caller.tenantId, customer.institutionId, it) }
        val target = existing ?: add(caller, actor, CustomerDraft(customer.institutionId, customer.kind, customer.name, document?.type, document?.number, customer.email, customer.phone))
        val family = customers.family(caller.tenantId, target.id)
        if (existing != null) {
            val email = customer.email?.let(::normalizedEmail)
            val phone = customer.phone?.let(::normalizedPhone)
            val added = listOfNotNull(email?.let { ContactType.EMAIL to it }, phone?.let { ContactType.PHONE to it })
                .filter { (type, value) -> customers.addContactIfNew(caller.tenantId, family, target.id, ContactPoint(UUID.randomUUID(), type, value, "Importado", true)) }.toMap()
            added.forEach { (type, value) -> record(caller, actor, "customer.contact_added", target.id, after = mapOf("type" to type.name, "value" to masked(value))) }
            if (added.isNotEmpty()) proposeMatches(caller, target, added[ContactType.EMAIL], added[ContactType.PHONE])
        }
        val decided = if (customer.consents.isEmpty()) emptySet() else customers.consents(caller.tenantId, family).map { it.channel to it.purpose }.toSet()
        customer.consents.filter { it !in decided }.forEach { (channel, purpose) -> append(caller, actor, target.id, Consent(channel, purpose, true, customer.consentEvidence!!, clock.instant(), actor.email)) }
        return ImportOutcome(target.id, existing == null)
    }

    override suspend fun recordConsents(caller: Caller, actor: Actor, customerId: UUID, channels: Set<ContactChannel>, at: Instant, evidence: String) =
        channels.forEach { append(caller, actor, customerId, Consent(it, Purpose.MARKETING, true, evidence, at, actor.email)) }

    override suspend fun reach(tenantId: UUID, id: UUID, purpose: Purpose): Reach? = current(tenantId, id)?.let { customers.reach(tenantId, it.id, purpose) }

    override suspend fun segmentReach(caller: Caller, actor: Actor, segmentId: UUID, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach> {
        val scope = institutions.scope(caller, actor)
        val segment = segments.all(caller.tenantId).find { it.id == segmentId && scope.sees(it.criteria.institutionId) } ?: throw InvalidInputException("No existe ese segmento.")
        return customers.reach(caller.tenantId, scope, segment.criteria, institutionId, purpose, after, limit)
    }

    override suspend fun revokeCalls(caller: Caller, actor: Actor, customerId: UUID, purposes: Set<Purpose>, evidence: String) =
        purposes.forEach { append(caller, actor, customerId, Consent(ContactChannel.VOICE, it, false, evidence, clock.instant(), actor.email)) }

    override suspend fun writable(tenantId: UUID, id: UUID, channel: ContactChannel, purpose: Purpose): Writable? {
        val customer = current(tenantId, id) ?: return null
        val family = customers.family(tenantId, customer.id)
        val type = if (channel == ContactChannel.EMAIL) ContactType.EMAIL else ContactType.PHONE
        val addresses = customers.contacts(tenantId, family).filter { it.active && it.type == type }.sortedBy { it.label != "Principal" }.map { it.value }.distinct()
        return Writable(CustomerRef(customer.id, customer.name, customer.institutionId), addresses, customers.consents(tenantId, family).find { it.channel == channel && it.purpose == purpose }?.granted)
    }

    override suspend fun batchReach(caller: Caller, actor: Actor, batchId: UUID, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach> =
        customers.reach(caller.tenantId, institutions.scope(caller, actor), SegmentCriteria(batchId = batchId), institutionId, purpose, after, limit)

    override suspend fun history(tenantId: UUID, id: UUID, limit: Int): List<PastContact> =
        customers.timeline(tenantId, customers.family(tenantId, id), null, limit).map { PastContact(it.occurredAt, it.type, it.text) }

    override suspend fun audience(caller: Caller, actor: Actor, segmentId: UUID, institutionId: UUID?, channel: ContactChannel, purpose: Purpose): Audience {
        val scope = institutions.scope(caller, actor)
        val segment = segments.all(caller.tenantId).find { it.id == segmentId && scope.sees(it.criteria.institutionId) } ?: throw InvalidInputException("No existe ese segmento.")
        return customers.audience(caller.tenantId, scope, segment.criteria, institutionId, channel, purpose)
    }

    override suspend fun segmentWritable(tenantId: UUID, segmentId: UUID, institutionId: UUID?, channel: ContactChannel, purpose: Purpose, after: UUID?, limit: Int): List<Writable>? =
        segments.all(tenantId).find { it.id == segmentId }?.let { customers.writable(tenantId, it.criteria, institutionId, channel, purpose, after, limit) }

    override suspend fun optOut(tenantId: UUID, customerId: UUID, channel: ContactChannel, purposes: Set<Purpose>, evidence: String, by: String) =
        purposes.forEach { customers.append(tenantId, customerId, Consent(channel, it, false, evidence, clock.instant(), by)) }

    // ---- interno ----
    private suspend fun add(caller: Caller, actor: Actor, draft: CustomerDraft): Customer {
        val customer = Customer(
            UUID.randomUUID(), draft.institutionId, draft.kind, requiredText(draft.name, "Nombre", 160), document(draft.documentType, draft.documentNumber),
            null, clock.instant(), actor.email, 1,
        )
        val email = draft.email?.takeIf { it.isNotBlank() }?.let(::normalizedEmail)
        val phone = draft.phone?.takeIf { it.isNotBlank() }?.let(::normalizedPhone)
        customers.insert(caller.tenantId, customer)
        email?.let { customers.saveContact(caller.tenantId, customer.id, ContactPoint(UUID.randomUUID(), ContactType.EMAIL, it, "Principal", true)) }
        phone?.let { customers.saveContact(caller.tenantId, customer.id, ContactPoint(UUID.randomUUID(), ContactType.PHONE, it, "Principal", true)) }
        customers.append(caller.tenantId, customer.id, "CREATED", "Se creó la ficha", customer.createdAt, actor.email)
        record(caller, actor, "customer.created", customer.id, after = snapshot(customer))
        proposeMatches(caller, customer, email, phone)
        return customer
    }

    /** Nunca une por su cuenta: solo deja la coincidencia en la cola de revisión. */
    private suspend fun proposeMatches(caller: Caller, customer: Customer, email: String?, phone: String?) {
        // El RUC de una persona natural es su cédula más un sufijo.
        val cedula = customer.document?.takeIf { it.type == DocumentType.CEDULA || it.type == DocumentType.RUC }?.number?.take(10)
        matches.similar(caller.tenantId, customer.institutionId, email, phone, cedula, customer.id).forEach { matches.propose(caller.tenantId, customer.id, it.id, it.reasons, clock.instant()) }
    }

    private suspend fun current(tenantId: UUID, id: UUID): Customer? {
        val found = customers.find(tenantId, id) ?: return null
        return found.mergedInto?.let { customers.find(tenantId, it) } ?: found
    }

    /** Lo que no se puede ver no existe: así no se revela que un cliente está en otra institución. */
    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Customer =
        current(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese cliente.")

    /** Un consentimiento o una nota se registran aunque otra persona tenga la ficha: retirar un permiso no espera a nadie. */
    private suspend fun editable(caller: Caller, actor: Actor, id: UUID): Customer = visible(caller, actor, id).also { locks.requireFree(caller, actor, lockType, it.id) }

    override val lockKind get() = LockKind.RECORD
    override val lockType get() = "customer"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.CUSTOMERS_MANAGE)
        return visible(caller, actor, lockId(id)).let { Lockable(it.id.toString(), it.name) }
    }

    private suspend fun pendingMatch(caller: Caller, id: UUID): Match {
        val match = matches.find(caller.tenantId, id) ?: throw NotFoundException("No existe esa coincidencia.")
        if (match.status != MatchStatus.PENDING) throw ConflictException("La coincidencia ya se resolvió.")
        return match
    }

    private suspend fun profileOf(caller: Caller, actor: Actor, customer: Customer): Profile360 {
        val family = customers.family(caller.tenantId, customer.id)
        val clear = Permission.CUSTOMERS_SENSITIVE in actor.permissions
        return Profile360(
            customer.visibleTo(actor), customers.contacts(caller.tenantId, family),
            customers.products(caller.tenantId, family).map { if (clear) it else it.copy(reference = it.reference?.let(::masked)) },
            customers.consents(caller.tenantId, family), customers.relations(caller.tenantId, family),
        )
    }

    private fun Customer.visibleTo(actor: Actor) =
        if (Permission.CUSTOMERS_SENSITIVE in actor.permissions) this else copy(document = document?.let { it.copy(number = masked(it.number)) })

    private suspend fun append(caller: Caller, actor: Actor, customerId: UUID, consent: Consent) {
        customers.append(caller.tenantId, customerId, consent)
        record(caller, actor, if (consent.granted) "customer.consent_granted" else "customer.consent_revoked", customerId, after = mapOf("channel" to consent.channel.name, "purpose" to consent.purpose.name, "evidence" to consent.evidence))
    }

    private fun document(type: DocumentType?, number: String?): Document? {
        if (number.isNullOrBlank()) return null
        return Document.of(type ?: throw InvalidInputException("Elige el tipo de documento."), number)
    }

    private fun contact(type: ContactType, value: String, label: String) = ContactPoint(
        UUID.randomUUID(), type,
        when (type) { ContactType.EMAIL -> normalizedEmail(value); ContactType.PHONE -> normalizedPhone(value); ContactType.ADDRESS -> requiredText(value, "Dirección", 300) },
        optionalText(label, "Etiqueta", 60) ?: "Otro", true,
    )

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null, type: String = "customer") =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    /** Documentos y contactos van enmascarados: consultar la auditoría no concede ver datos sensibles. */
    private fun snapshot(c: Customer) = mapOf("name" to c.name, "kind" to c.kind.name, "institutionId" to c.institutionId, "documentType" to c.document?.type?.name, "documentNumber" to c.document?.number?.let(::masked))
}
