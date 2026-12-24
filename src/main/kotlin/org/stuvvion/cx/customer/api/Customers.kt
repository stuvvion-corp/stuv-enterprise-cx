package org.stuvvion.cx.customer.api

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

enum class CustomerKind { PERSON, COMPANY }
enum class ContactChannel { VOICE, WHATSAPP, SMS, EMAIL }

data class CustomerRef(val id: UUID, val name: String, val institutionId: UUID?)

/** Ficha existente que podría ser la misma persona o empresa, y por qué. */
data class SimilarCustomer(val id: UUID, val name: String, val reasons: List<String>)

/** [marketingConsents] son los canales que la persona aceptó en [consentAt]. */
data class NewCustomer(
    val institutionId: UUID?, val kind: CustomerKind, val name: String, val email: String?, val phone: String?,
    val marketingConsents: Set<ContactChannel>, val consentAt: Instant, val consentEvidence: String,
)

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Customers {
    /** Si la ficha se unió a otra, devuelve la que sobrevive. */
    suspend fun find(tenantId: UUID, id: UUID): CustomerRef?
    /** La ficha y las que se unieron a ella: lo registrado con cualquiera de esos identificadores es suyo. */
    suspend fun family(tenantId: UUID, id: UUID): Set<UUID>
    suspend fun similar(tenantId: UUID, institutionId: UUID?, email: String?, phone: String?): List<SimilarCustomer>
    suspend fun register(caller: Caller, actor: Actor, customer: NewCustomer): CustomerRef
    suspend fun recordConsents(caller: Caller, actor: Actor, customerId: UUID, channels: Set<ContactChannel>, at: Instant, evidence: String)
}
