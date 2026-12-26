package org.stuvvion.cx.customer.adapter

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.application.CustomerDraft
import org.stuvvion.cx.customer.application.CustomerService
import org.stuvvion.cx.customer.application.InteractionType
import org.stuvvion.cx.customer.application.Profile360
import org.stuvvion.cx.customer.application.SegmentView
import org.stuvvion.cx.customer.domain.Consent
import org.stuvvion.cx.customer.domain.ContactPoint
import org.stuvvion.cx.customer.domain.ContactType
import org.stuvvion.cx.customer.domain.Customer
import org.stuvvion.cx.customer.domain.DocumentType
import org.stuvvion.cx.customer.domain.Product
import org.stuvvion.cx.customer.domain.ProductKind
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.customer.domain.Relation
import org.stuvvion.cx.customer.domain.SegmentCriteria
import org.stuvvion.cx.shared.domain.Caller

data class CustomerResponse(
    val id: UUID, val institutionId: UUID?, val kind: CustomerKind, val name: String, val documentType: DocumentType?, val documentNumber: String?, val createdAt: Instant, val version: Long,
)
data class ProfileResponse(
    val customer: CustomerResponse, val contacts: List<ContactPoint>, val products: List<Product>, val consents: List<Consent>, val relations: List<Relation>,
)
data class MatchResponse(val id: UUID, val reasons: List<String>, val createdAt: Instant, val a: ProfileResponse, val b: ProfileResponse)
data class SegmentResponse(val id: UUID, val name: String, val criteria: SegmentCriteria, val createdBy: String, val customers: Long)

data class UpdateCustomerRequest(val name: String, val documentType: DocumentType? = null, val documentNumber: String? = null, val version: Long)
data class ContactRequest(val type: ContactType, val value: String, val label: String = "")
data class ProductRequest(val kind: ProductKind, val name: String, val reference: String? = null, val openedOn: LocalDate? = null)
data class ProductStatusRequest(val active: Boolean, val version: Long)
data class RelationRequest(val title: String)
data class ConsentRequest(val channel: ContactChannel, val purpose: Purpose, val granted: Boolean, val evidence: String)
data class InteractionRequest(val type: InteractionType, val text: String)
data class MergeRequest(val survivorId: UUID)
data class DismissRequest(val note: String)
data class SegmentRequest(val name: String, val criteria: SegmentCriteria)

private fun Customer.toResponse() = CustomerResponse(id, institutionId, kind, name, document?.type, document?.number, createdAt, version)
private fun Profile360.toResponse() = ProfileResponse(customer.toResponse(), contacts, products, consents, relations)
private fun SegmentView.toResponse() = SegmentResponse(segment.id, segment.name, segment.criteria, segment.createdBy, customers)

@RestController
@RequestMapping("/api/v1/customers")
class CustomerController(private val customers: CustomerService) {
    /** Ordenados por nombre. Para seguir, repite con `after` = último `id` recibido. */
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam search: String?, @RequestParam kind: CustomerKind?, @RequestParam institutionId: UUID?, @RequestParam consentChannel: ContactChannel?,
        @RequestParam consentPurpose: Purpose?, @RequestParam createdFrom: LocalDate?, @RequestParam batchId: UUID?, @RequestParam inactiveDays: Int?, @RequestParam hasProduct: String?, @RequestParam lacksProduct: String?,
        @RequestParam campaignId: UUID?, @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = customers.page(caller, search, SegmentCriteria(kind, institutionId, consentChannel, consentPurpose, createdFrom, batchId, inactiveDays, hasProduct, lacksProduct, campaignId), after, limit).map { it.toResponse() }

    @GetMapping("/{id}")
    suspend fun profile(caller: Caller, @PathVariable id: UUID) = customers.profile(caller, id).toResponse()

    /** De más reciente a más antiguo. Para seguir, repite con `before` = último `seq` recibido. */
    @GetMapping("/{id}/timeline")
    suspend fun timeline(caller: Caller, @PathVariable id: UUID, @RequestParam before: Long?, @RequestParam(defaultValue = "50") limit: Int) = customers.timeline(caller, id, before, limit)

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody body: CustomerDraft) = customers.create(caller, body).toResponse()

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody body: UpdateCustomerRequest) =
        customers.update(caller, id, body.name, body.documentType, body.documentNumber, body.version).toResponse()

    @PostMapping("/{id}/contacts")
    suspend fun addContact(caller: Caller, @PathVariable id: UUID, @RequestBody body: ContactRequest) = customers.addContact(caller, id, body.type, body.value, body.label).toResponse()

    @DeleteMapping("/{id}/contacts/{contactId}")
    suspend fun removeContact(caller: Caller, @PathVariable id: UUID, @PathVariable contactId: UUID) = customers.removeContact(caller, id, contactId).toResponse()

    @PostMapping("/{id}/products")
    suspend fun addProduct(caller: Caller, @PathVariable id: UUID, @RequestBody body: ProductRequest) = customers.addProduct(caller, id, body.kind, body.name, body.reference, body.openedOn).toResponse()

    @PutMapping("/{id}/products/{productId}")
    suspend fun setProductActive(caller: Caller, @PathVariable id: UUID, @PathVariable productId: UUID, @RequestBody body: ProductStatusRequest) =
        customers.setProductActive(caller, id, productId, body.active, body.version).toResponse()

    @PutMapping("/{id}/people/{personId}")
    suspend fun relate(caller: Caller, @PathVariable id: UUID, @PathVariable personId: UUID, @RequestBody body: RelationRequest) = customers.relate(caller, id, personId, body.title).toResponse()

    @DeleteMapping("/{id}/people/{personId}")
    suspend fun unrelate(caller: Caller, @PathVariable id: UUID, @PathVariable personId: UUID) = customers.unrelate(caller, id, personId).toResponse()

    @PostMapping("/{id}/consents")
    suspend fun recordConsent(caller: Caller, @PathVariable id: UUID, @RequestBody body: ConsentRequest) = customers.recordConsent(caller, id, body.channel, body.purpose, body.granted, body.evidence).toResponse()

    @PostMapping("/{id}/interactions") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun addInteraction(caller: Caller, @PathVariable id: UUID, @RequestBody body: InteractionRequest) = customers.addInteraction(caller, id, body.type, body.text)
}

@RestController
@RequestMapping("/api/v1/customer-matches")
class CustomerMatchController(private val customers: CustomerService) {
    @GetMapping
    suspend fun pending(caller: Caller) = customers.pendingMatches(caller).map { MatchResponse(it.id, it.reasons, it.createdAt, it.a.toResponse(), it.b.toResponse()) }

    @PostMapping("/{id}/merge")
    suspend fun merge(caller: Caller, @PathVariable id: UUID, @RequestBody body: MergeRequest) = customers.merge(caller, id, body.survivorId).toResponse()

    /** Uniones que se pueden deshacer. */
    @GetMapping("/merged")
    suspend fun merged(caller: Caller) = customers.merges(caller)

    @PostMapping("/{id}/separation")
    suspend fun separate(caller: Caller, @PathVariable id: UUID, @RequestBody body: DismissRequest) = customers.separate(caller, id, body.note).toResponse()

    @PostMapping("/{id}/dismissal") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun dismiss(caller: Caller, @PathVariable id: UUID, @RequestBody body: DismissRequest) = customers.dismiss(caller, id, body.note)
}

@RestController
@RequestMapping("/api/v1/segments")
class SegmentController(private val customers: CustomerService) {
    @GetMapping
    suspend fun all(caller: Caller) = customers.segments(caller).map { it.toResponse() }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody body: SegmentRequest) = customers.createSegment(caller, body.name, body.criteria).toResponse()

    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT)
    suspend fun delete(caller: Caller, @PathVariable id: UUID) = customers.deleteSegment(caller, id)
}
