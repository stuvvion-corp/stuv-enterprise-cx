package org.stuvvion.cx.customer.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class DocumentType { CEDULA, RUC, PASSPORT, OTHER }

/** El número es texto: conserva los ceros iniciales. */
data class Document(val type: DocumentType, val number: String) {
    companion object {
        fun of(type: DocumentType, raw: String): Document {
            val number = raw.trim().uppercase()
            val valid = when (type) {
                DocumentType.CEDULA -> isCedula(number)
                // El SRI ya no garantiza el dígito verificador en todos los RUC: solo se comprueba la forma.
                DocumentType.RUC -> number.length == 13 && number.all { it in '0'..'9' } && hasProvince(number) && !number.endsWith("000")
                DocumentType.PASSPORT, DocumentType.OTHER -> OTHER.matches(number)
            }
            if (!valid) throw InvalidInputException("El número de documento no es válido.")
            return Document(type, number)
        }

        private fun hasProvince(number: String) = number.take(2).toInt().let { it in 1..24 || it == 30 }

        private fun isCedula(number: String): Boolean {
            if (number.length != 10 || number.any { it !in '0'..'9' } || !hasProvince(number)) return false
            val sum = number.take(9).mapIndexed { i, c -> (c - '0').let { d -> if (i % 2 == 0) (d * 2).let { if (it > 9) it - 9 else it } else d } }.sum()
            return (10 - sum % 10) % 10 == number.last() - '0'
        }

        private val OTHER = Regex("[A-Z0-9-]{3,30}")
    }
}

data class Customer(
    val id: UUID, val institutionId: UUID?, val kind: CustomerKind, val name: String, val document: Document?,
    val mergedInto: UUID?, val createdAt: Instant, val createdBy: String, val version: Long,
)

enum class ContactType { EMAIL, PHONE, ADDRESS }
data class ContactPoint(val id: UUID, val type: ContactType, val value: String, val label: String, val active: Boolean)

enum class ProductKind { ACCOUNT, PRODUCT, CONTRACT }
data class Product(val id: UUID, val kind: ProductKind, val name: String, val reference: String?, val openedOn: LocalDate?, val active: Boolean, val version: Long)

data class Consent(val channel: ContactChannel, val purpose: Purpose, val granted: Boolean, val evidence: String, val occurredAt: Instant, val recordedBy: String)

/** Persona de contacto de una empresa, vista desde cualquiera de los dos lados. */
data class Relation(val companyId: UUID, val companyName: String, val personId: UUID, val personName: String, val title: String)

data class TimelineEntry(val seq: Long, val type: String, val text: String, val occurredAt: Instant, val actorEmail: String)

enum class MatchStatus { PENDING, MERGED, DISMISSED, SUPERSEDED, SEPARATED }
/** Unión hecha, con lo que cambió: [moved] = fichas que ya estaban unidas a [source]; [documentTaken] = la que se conservó tomó su documento. */
data class Merge(val matchId: UUID, val source: UUID, val survivor: UUID, val moved: Set<UUID>, val documentTaken: Boolean)

data class Match(val id: UUID, val customerA: UUID, val customerB: UUID, val reasons: List<String>, val status: MatchStatus, val createdAt: Instant)

/** Filtro guardado sobre los clientes. [batchId] = los que trajo ese archivo importado, creados o que ya estaban. Se evalúa al consultarlo: siempre refleja los datos y consentimientos de hoy. */
data class SegmentCriteria(
    val kind: CustomerKind? = null, val institutionId: UUID? = null, val consentChannel: ContactChannel? = null, val consentPurpose: Purpose? = null, val createdFrom: LocalDate? = null,
    val batchId: UUID? = null,
    /** Sin nada nuevo en su historial en estos días. */
    val inactiveDays: Int? = null,
    /** Parte del nombre de un producto que tiene o compró. */
    val hasProduct: String? = null,
    /** Lo mismo, pero no lo tiene: a quién ofrecérselo. */
    val lacksProduct: String? = null,
    /** Llegó como lead de esta campaña. */
    val campaignId: UUID? = null,
) {
    fun checked() = copy(hasProduct = optionalText(hasProduct, "Producto", 80), lacksProduct = optionalText(lacksProduct, "Producto", 80)).also {
        if ((consentChannel == null) != (consentPurpose == null)) throw InvalidInputException("Para filtrar por consentimiento elige canal y finalidad.")
        if (inactiveDays != null && inactiveDays !in 1..3650) throw InvalidInputException("Los días sin actividad van de 1 a 3650.")
    }
}

data class Segment(val id: UUID, val name: String, val criteria: SegmentCriteria, val createdBy: String, val createdAt: Instant) {
    companion object {
        fun of(name: String, criteria: SegmentCriteria, by: String, at: Instant) = Segment(UUID.randomUUID(), requiredText(name, "Nombre", 80), criteria.checked(), by, at)
    }
}

/** Deja ver solo el final, suficiente para confirmar con el cliente sin exponer el dato. */
fun masked(value: String) = if (value.length <= 4) "•".repeat(value.length) else "•".repeat(value.length - 4) + value.takeLast(4)
