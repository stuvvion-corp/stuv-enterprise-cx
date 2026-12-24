package org.stuvvion.cx.growth.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.shared.domain.InvalidInputException

enum class CampaignChannel { VOICE, WHATSAPP, SMS, EMAIL, WEB, SOCIAL, EVENT, REFERRAL }

enum class CampaignStatus {
    DRAFT, ACTIVE, PAUSED, FINISHED;

    fun canBecome(next: CampaignStatus) = when (this) {
        DRAFT -> next == ACTIVE
        ACTIVE -> next == PAUSED || next == FINISHED
        PAUSED -> next == ACTIVE || next == FINISHED
        FINISHED -> false
    }
}

data class Campaign(
    val id: UUID, val institutionId: UUID?, val code: String, val name: String, val channel: CampaignChannel, val status: CampaignStatus,
    val startsOn: LocalDate?, val endsOn: LocalDate?, val budget: BigDecimal, val version: Long,
)

/** Lo que produjo una campaña. Las ventas anuladas no cuentan. [assisted] = clientes que entraron por otro lado, pero que también respondieron a esta campaña. */
data class CampaignResults(val leads: Long, val converted: Long, val assisted: Long, val sales: Long, val revenue: BigDecimal)

enum class LeadSource { CAMPAIGN, WEB, REFERRAL, CALL, EVENT, OTHER }

enum class LeadStatus {
    NEW, CONTACTED, QUALIFIED, CONVERTED, DISCARDED;

    val closed get() = this == CONVERTED || this == DISCARDED

    /** Convertir no está aquí: exige elegir o crear el cliente. */
    fun canBecome(next: LeadStatus) = when (this) {
        NEW -> next == CONTACTED || next == QUALIFIED || next == DISCARDED
        CONTACTED -> next == QUALIFIED || next == DISCARDED
        QUALIFIED -> next == DISCARDED
        DISCARDED -> next == NEW
        CONVERTED -> false
    }
}

/** De qué página y de qué enlace vino. Los datos utm los escribe quien publica el enlace: orientan, no prueban nada. */
data class LeadOrigin(val pageId: UUID?, val utmSource: String?, val utmMedium: String?, val utmCampaign: String?)

/** [duplicateOf] = se descartó porque era otra entrada de la persona de ese lead. */
data class Lead(
    val id: UUID, val institutionId: UUID?, val name: String, val email: String?, val phone: String?, val company: String?, val interest: String?,
    val source: LeadSource, val campaignId: UUID?, val consentChannels: Set<ContactChannel>, val status: LeadStatus, val discardReason: String?,
    val score: Int, val scoreFactors: List<String>, val ownerId: UUID?, val customerId: UUID?, val createdAt: Instant, val version: Long,
    val origin: LeadOrigin? = null, val consentEvidence: String? = null, val duplicateOf: UUID? = null,
) {
    /** Reglas fijas y visibles: cada factor que cumple suma los puntos configurados, con tope de 100. */
    fun scored(points: Map<String, Int>): Lead {
        val factors = listOf(
            "correo" to (email != null), "telefono" to (phone != null), "empresa" to (company != null), "campana" to (campaignId != null), "referido" to (source == LeadSource.REFERRAL),
            "contactado" to (status == LeadStatus.CONTACTED || status == LeadStatus.QUALIFIED || status == LeadStatus.CONVERTED),
            "calificado" to (status == LeadStatus.QUALIFIED || status == LeadStatus.CONVERTED),
        ).filter { (name, met) -> met && (points[name] ?: 0) > 0 }.map { it.first }
        return copy(score = factors.sumOf { points.getValue(it) }.coerceAtMost(100), scoreFactors = factors.map { "$it=${points[it]}" })
    }
}

data class Stage(val id: UUID, val name: String, val position: Int, val probability: Int, val active: Boolean, val version: Long)

enum class OpportunityStatus { OPEN, WON, LOST }

data class Opportunity(
    val id: UUID, val institutionId: UUID?, val customerId: UUID, val leadId: UUID?, val campaignId: UUID?, val name: String, val stageId: UUID, val amount: BigDecimal,
    val expectedClose: LocalDate?, val ownerId: UUID?, val status: OpportunityStatus, val lostReason: String?, val createdAt: Instant, val closedAt: Instant?, val version: Long,
)

enum class SaleStatus { REGISTERED, CANCELLED }

data class Sale(
    val id: UUID, val institutionId: UUID?, val customerId: UUID, val opportunityId: UUID?, val campaignId: UUID?, val product: String, val amount: BigDecimal,
    val externalReference: String?, val status: SaleStatus, val cancelReason: String?, val soldAt: Instant, val soldBy: String, val version: Long,
)

enum class ActivityType { CALL, MEETING, EMAIL, MESSAGE, TASK }

/** Pertenece a un lead o a un cliente; en el segundo caso puede referirse a una de sus oportunidades. */
data class Activity(
    val id: UUID, val institutionId: UUID?, val leadId: UUID?, val opportunityId: UUID?, val customerId: UUID?, val type: ActivityType, val subject: String,
    val dueOn: LocalDate?, val ownerId: UUID, val outcome: String?, val createdAt: Instant, val completedAt: Instant?,
)

data class HistoryEntry(val seq: Long, val text: String, val occurredAt: Instant, val actorEmail: String)

private val MAX_MONEY = BigDecimal("999999999999.99")

/** Dólares con centavos. */
fun money(value: BigDecimal, field: String): BigDecimal {
    if (value.signum() < 0 || value > MAX_MONEY || value.stripTrailingZeros().scale() > 2) throw InvalidInputException("$field: escribe un valor de 0 en adelante, con hasta dos decimales.")
    return value.setScale(2)
}
