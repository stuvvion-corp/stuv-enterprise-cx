package org.stuvvion.cx.backoffice.domain

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** Qué representa un estado para el resto de CX. Los nombres los pone cada espacio; esto es lo único fijo. */
enum class Milestone { NONE, APPROVED, DELIVERED, RETURNED, ACTIVATED, REJECTED, CANCELLED }

/** Qué significa para la venta: sigue en curso, se concretó o se perdió. */
enum class Commercial { PENDING, WON, LOST }

/** [closes] = de aquí no se sale. [next] = a qué estados puede pasar; vacío = a cualquiera. */
data class StatusPlan(
    val name: String, val milestone: Milestone = Milestone.NONE, val commercial: Commercial = Commercial.PENDING, val position: Int = 1, val closes: Boolean = false, val next: Set<UUID> = emptySet(), val active: Boolean = true,
) {
    fun checked(known: Set<UUID>): StatusPlan {
        if (position !in 1..100) throw InvalidInputException("La posición va de 1 a 100.")
        if (!known.containsAll(next)) throw InvalidInputException("Alguno de los estados siguientes no existe.")
        return copy(name = requiredText(name, "Nombre", 60), next = if (closes) emptySet() else next)
    }
}

data class OperationStatus(val id: UUID, val plan: StatusPlan, val version: Long) {
    fun canBecome(other: OperationStatus) = id == other.id || (!plan.closes && (plan.next.isEmpty() || other.id in plan.next))
}

/** Un estado tal como lo escribe un banco. [statusId] null = falta decir a qué equivale. [proposedId] espera a que otra persona lo confirme. */
data class BankStatus(
    val id: UUID, val institutionId: UUID?, val code: String, val original: String, val statusId: UUID?, val proposedId: UUID?, val proposedBy: UUID?, val proposedEmail: String?,
    val decidedEmail: String?, val decidedAt: Instant?, val firstSeenAt: Instant, val version: Long,
)

private val MARKS = Regex("\\p{M}+")
private val SPACES = Regex("[\\s\\u00a0]+")

/** «Entregada», «ENTREGADA » y «entregáda» son el mismo estado. No se interpreta nada más: un estado parecido es otro estado. */
fun statusCode(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(MARKS, "").uppercase().replace(SPACES, " ").trim()

enum class Verdict { ACCEPTED, SAME, LATE, NOT_ALLOWED }

/** Qué hacer con un estado ya reconocido. [bankOn] es la fecha de lo último que dijo el banco: algo anterior se anota, pero no cambia nada. */
fun judge(from: OperationStatus?, bankOn: LocalDate?, to: OperationStatus, on: LocalDate): Verdict = when {
    bankOn != null && on < bankOn -> Verdict.LATE
    from?.id == to.id -> Verdict.SAME
    from != null && !from.canBecome(to) -> Verdict.NOT_ALLOWED
    else -> Verdict.ACCEPTED
}
