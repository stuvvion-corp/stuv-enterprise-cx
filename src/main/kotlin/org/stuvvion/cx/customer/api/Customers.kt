package org.stuvvion.cx.customer.api

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.shared.domain.Caller

enum class CustomerKind { PERSON, COMPANY }
enum class ContactChannel { VOICE, WHATSAPP, SMS, EMAIL }
enum class Purpose { MARKETING, SALES, SERVICE, DATA_SHARING }

data class CustomerRef(val id: UUID, val name: String, val institutionId: UUID?)

/** Ficha existente que podría ser la misma persona o empresa, y por qué. */
data class SimilarCustomer(val id: UUID, val name: String, val reasons: List<String>)

/** Cómo se puede llamar a un cliente. [consent] = lo último que dijo sobre esa finalidad; null si nunca se registró. */
data class Reach(val customer: CustomerRef, val phones: List<String>, val consent: Boolean?)

/** Cómo se puede escribir a un cliente por un canal. [consent] = como en [Reach]. */
data class Writable(val customer: CustomerRef, val addresses: List<String>, val consent: Boolean?)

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
    /** Como [find], con lo necesario para llamarle. */
    suspend fun reach(tenantId: UUID, id: UUID, purpose: Purpose): Reach?
    /** Clientes de un segmento que son de [institutionId], ordenados por id a partir de [after]. Falla si quien actúa no ve el segmento. */
    suspend fun segmentReach(caller: Caller, actor: Actor, segmentId: UUID, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach>
    /** El cliente pidió que no le llamen para [purposes]. */
    suspend fun revokeCalls(caller: Caller, actor: Actor, customerId: UUID, purposes: Set<Purpose>, evidence: String)
    /** Como [reach], para escribirle por [channel]: sus teléfonos o sus correos. */
    suspend fun writable(tenantId: UUID, id: UUID, channel: ContactChannel, purpose: Purpose): Writable?
    /** El propio cliente pidió por [channel] que no le escriban para [purposes]. [evidence] es lo que escribió. */
    suspend fun optOut(tenantId: UUID, customerId: UUID, channel: ContactChannel, purposes: Set<Purpose>, evidence: String, by: String)
}
