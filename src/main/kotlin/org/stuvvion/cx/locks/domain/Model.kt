package org.stuvvion.cx.locks.domain

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.shared.domain.InvalidInputException

enum class LockStatus { HELD, RELEASED, EXPIRED, FORCED }
enum class LockAction { ACQUIRED, RENEWED, RELEASED, EXPIRED, FORCED }

/** Orden fijo: dos personas que piden los mismos recursos los toman igual, y ninguna espera a la otra. */
data class LockResource(val type: String, val id: String) : Comparable<LockResource> {
    override fun compareTo(other: LockResource) = compareValuesBy(this, other, { it.type }, { it.id })
}

data class ResourceLock(
    val id: UUID, val kind: LockKind, val resource: LockResource, val label: String, val service: String, val process: String, val memberId: UUID?, val requester: String, val reason: String,
    val fence: Long, val acquiredAt: Instant, val expiresAt: Instant, val renewals: Int = 0, val status: LockStatus = LockStatus.HELD, val endedAt: Instant? = null, val endedBy: String? = null, val endReason: String? = null,
) {
    /** Uno caducado deja de proteger en ese instante, aunque la vigilancia no haya pasado todavía. */
    fun holds(now: Instant) = status == LockStatus.HELD && expiresAt.isAfter(now)

    /** Nadie se queda con algo todo el día por renovar sin parar. */
    fun renewedUntil(now: Instant, minutes: Int): Instant {
        val limit = acquiredAt + LONGEST
        if (!limit.isAfter(now)) throw InvalidInputException("El bloqueo ya duró el máximo de ${LONGEST.toHours()} horas. Libéralo y vuelve a tomarlo.")
        return minOf(now + length(minutes), limit)
    }

    companion object {
        val LONGEST: Duration = Duration.ofHours(12)
        const val MAX_RESOURCES = 50
        fun length(minutes: Int): Duration = if (minutes in 1..120) Duration.ofMinutes(minutes.toLong()) else throw InvalidInputException("Un bloqueo dura de 1 a 120 minutos, y se puede renovar.")
    }
}

data class LockEvent(val action: LockAction, val at: Instant, val by: String, val detail: String?)
