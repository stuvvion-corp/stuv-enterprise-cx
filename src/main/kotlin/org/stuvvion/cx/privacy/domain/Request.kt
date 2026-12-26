package org.stuvvion.cx.privacy.domain

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

/** Los derechos de la LOPDP: acceso (art. 13), portabilidad (17), rectificación (14), eliminación (15) y oposición (16). */
enum class RequestKind { ACCESS, PORTABILITY, RECTIFICATION, ERASURE, OPPOSITION }
enum class SubjectType { CUSTOMER, LEAD, CONTACT }
/** RECEIVED: falta comprobar quién lo pide. VERIFIED: se puede atender; una eliminación espera además la aprobación. */
enum class RequestStatus { RECEIVED, VERIFIED, APPROVED, DONE, REJECTED }

/** [replyTo]: a dónde responderle. */
data class RequestDraft(val kind: RequestKind, val subjectType: SubjectType, val subjectId: UUID, val requester: String, val replyTo: String, val detail: String? = null, val receivedOn: LocalDate) {
    fun checked(today: LocalDate): RequestDraft {
        if (receivedOn > today || receivedOn < today.minusYears(1)) throw InvalidInputException("Revisa la fecha en que se recibió la solicitud.")
        return copy(requester = requiredText(requester, "Quién lo pide", 160), replyTo = requiredText(replyTo, "Dónde responderle", 254), detail = optionalText(detail, "Detalle", 2000))
    }
}

data class PrivacyRequest(
    val id: UUID, val number: Int, val draft: RequestDraft, val institutionId: UUID?, val dueOn: LocalDate, val status: RequestStatus, val identityProof: String?, val verifiedBy: UUID?, val approvedBy: UUID?,
    val response: String?, val result: Any?, val closedAt: Instant?, val openedBy: UUID, val openedAt: Instant, val version: Long,
) {
    fun verified(proof: String, by: UUID): PrivacyRequest {
        if (status != RequestStatus.RECEIVED) throw ConflictException("La identidad ya está comprobada.")
        return copy(status = RequestStatus.VERIFIED, identityProof = requiredText(proof, "Cómo se comprobó la identidad", 500), verifiedBy = by)
    }

    fun approved(by: UUID): PrivacyRequest {
        if (draft.kind != RequestKind.ERASURE) throw ConflictException("Solo las eliminaciones necesitan aprobación.")
        if (status != RequestStatus.VERIFIED) throw ConflictException(if (status == RequestStatus.RECEIVED) "Primero comprueba la identidad de quien lo pide." else "La solicitud ya se resolvió.")
        return copy(status = RequestStatus.APPROVED, approvedBy = by)
    }

    /** Falta comprobar la identidad, aprobar una eliminación, o ya terminó. */
    fun requireReady() {
        when (status) {
            RequestStatus.RECEIVED -> throw ConflictException("Primero comprueba la identidad de quien lo pide.")
            RequestStatus.VERIFIED -> if (draft.kind == RequestKind.ERASURE) throw ConflictException("La eliminación todavía no está aprobada.")
            RequestStatus.DONE, RequestStatus.REJECTED -> throw ConflictException("La solicitud ya se resolvió.")
            RequestStatus.APPROVED -> Unit
        }
    }

    fun done(answer: String, result: Any?, now: Instant) = copy(status = RequestStatus.DONE, response = requiredText(answer, "Respuesta", 4000), result = result, closedAt = now)

    /** Negarse también se responde, con su motivo legal. */
    fun rejected(why: String, now: Instant): PrivacyRequest {
        if (closedAt != null) throw ConflictException("La solicitud ya se resolvió.")
        return copy(status = RequestStatus.REJECTED, response = requiredText(why, "Motivo", 4000), closedAt = now)
    }

    companion object { const val DAYS = 15L }
}

data class RequestEntry(val at: Instant, val by: String, val text: String)

/** [waiting]: filas en curso que impiden eliminar, por [busyReason]. [treatment]: DELETE, ANONYMIZE o KEEP. [kept]: qué se conserva y por qué. */
data class InventoryLine(val table: String, val label: String, val total: Long, val waiting: Long, val busyReason: String?, val treatment: String, val kept: String?)
