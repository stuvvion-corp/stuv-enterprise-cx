package org.stuvvion.cx.customer.api

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.domain.Document
import org.stuvvion.cx.customer.domain.DocumentType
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

/** De un segmento: cuántos son de la institución y a cuántos se puede escribir. */
data class Audience(val total: Long, val writable: Long)

/** [marketingConsents] son los canales que la persona aceptó en [consentAt]. */
data class NewCustomer(
    val institutionId: UUID?, val kind: CustomerKind, val name: String, val email: String?, val phone: String?,
    val marketingConsents: Set<ContactChannel>, val consentAt: Instant, val consentEvidence: String,
)

/** Tipo de un número de documento por su forma: CEDULA, RUC, PASSPORT, o null si no es válido. Diez o trece dígitos que no cumplen las reglas de Ecuador se rechazan: suelen ser un error al copiar. */
fun documentType(number: String): String? {
    val digits = number.isNotEmpty() && number.all { it in '0'..'9' }
    val type = when { digits && number.length == 10 -> DocumentType.CEDULA; digits && number.length == 13 -> DocumentType.RUC; else -> DocumentType.PASSPORT }
    return type.name.takeIf { runCatching { Document.of(type, number) }.isSuccess }
}

/** Cliente que llega en un archivo. [consents] son permisos (canal y finalidad) que certifica quien lo envió. */
data class ImportedCustomer(
    val institutionId: UUID?, val kind: CustomerKind, val name: String, val document: String?, val email: String?, val phone: String?, val consents: List<Pair<ContactChannel, Purpose>>, val consentEvidence: String?,
)
/** [created] false = la ficha ya existía. */
data class ImportOutcome(val customerId: UUID, val created: Boolean)

/** Algo que pasó con un cliente, sin decir quién del equipo lo hizo. */
data class PastContact(val at: Instant, val type: String, val text: String)

/** Para otros contextos. Se llaman dentro de la transacción del tenant. */
interface Customers {
    /** Crea la ficha o, si su documento ya existe en la misma institución, añade los contactos que falten. Nunca cambia el nombre ni pisa un consentimiento ya registrado. */
    suspend fun import(caller: Caller, actor: Actor, customer: ImportedCustomer): ImportOutcome
    /** Quién tiene ese documento en [institutionId]; null si nadie. */
    suspend fun byDocument(tenantId: UUID, institutionId: UUID?, document: String): CustomerRef?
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
    /** Como [segmentReach], con los clientes que trajo un archivo importado. */
    suspend fun batchReach(caller: Caller, actor: Actor, batchId: UUID, institutionId: UUID?, purpose: Purpose, after: UUID?, limit: Int): List<Reach>
    /** Lo último del historial del cliente, de lo más reciente a lo más antiguo. */
    suspend fun history(tenantId: UUID, id: UUID, limit: Int): List<PastContact>
    /** El cliente pidió que no le llamen para [purposes]. */
    suspend fun revokeCalls(caller: Caller, actor: Actor, customerId: UUID, purposes: Set<Purpose>, evidence: String)
    /** Como [reach], para escribirle por [channel]: sus teléfonos o sus correos. */
    suspend fun writable(tenantId: UUID, id: UUID, channel: ContactChannel, purpose: Purpose): Writable?
    /** Falla si quien actúa no ve el segmento. */
    suspend fun audience(caller: Caller, actor: Actor, segmentId: UUID, institutionId: UUID?, channel: ContactChannel, purpose: Purpose): Audience
    /** Los clientes de un segmento que son de [institutionId], tengan o no permiso, ordenados por id a partir de [after]. null si el segmento ya no existe. */
    suspend fun segmentWritable(tenantId: UUID, segmentId: UUID, institutionId: UUID?, channel: ContactChannel, purpose: Purpose, after: UUID?, limit: Int): List<Writable>?
    /** El propio cliente pidió por [channel] que no le escriban para [purposes]. [evidence] es lo que escribió. */
    suspend fun optOut(tenantId: UUID, customerId: UUID, channel: ContactChannel, purposes: Set<Purpose>, evidence: String, by: String)
}
