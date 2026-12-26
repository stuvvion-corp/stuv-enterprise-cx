package org.stuvvion.cx.identity.domain

import java.net.InetAddress
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.UUID
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/**
 * Condiciones para usar [permissions]. Una condición vacía no limita. [roles] vacío = para todas las personas.
 * [networks] en notación CIDR; [days] de 1 (lunes) a 7; [from] y [to] en la hora del espacio, y si [to] es menor que [from] el horario cruza la medianoche.
 */
data class AccessRulePlan(
    val permissions: Set<String> = emptySet(), val roles: Set<UUID> = emptySet(), val networks: List<String> = emptyList(), val days: Set<Int> = emptySet(),
    val from: String? = null, val to: String? = null, val secondStepMinutes: Int? = null, val companyOnly: Boolean = false,
) {
    fun checked(): AccessRulePlan {
        if (permissions.isEmpty()) throw InvalidInputException("Elige al menos un permiso.")
        permissions.firstOrNull { Permission.of(it) == null }?.let { throw InvalidInputException("No existe el permiso «${it.take(60)}».") }
        if (networks.size > 100) throw InvalidInputException("Máximo 100 redes.")
        if (days.any { it !in 1..7 }) throw InvalidInputException("Los días van de 1 (lunes) a 7 (domingo).")
        if ((from == null) != (to == null)) throw InvalidInputException("Escribe la hora de inicio y la de fin.")
        val hours = listOf(from, to).map { it?.let { text -> runCatching { LocalTime.parse(text) }.getOrNull() ?: throw InvalidInputException("Escribe las horas como 08:00.") } }
        if (from != null && hours[0] == hours[1]) throw InvalidInputException("La hora de inicio y la de fin no pueden ser iguales.")
        if (secondStepMinutes != null && secondStepMinutes !in 1..1440) throw InvalidInputException("El segundo paso reciente va de 1 a 1440 minutos.")
        if (networks.isEmpty() && days.isEmpty() && from == null && secondStepMinutes == null && !companyOnly) throw InvalidInputException("Pon al menos una condición.")
        return copy(networks = networks.map { Network.parse(it).text }.distinct())
    }
}

data class AccessRule(val id: UUID, val name: String, val plan: AccessRulePlan, val active: Boolean, val version: Long) {
    fun checked() = copy(name = requiredText(name, "Nombre"), plan = plan.checked())

    fun covers(member: Member) = plan.roles.isEmpty() || member.roles.any { it.id in plan.roles }

    /** Lo que impide usar los permisos ahora, sin contar el segundo paso. null = nada. */
    fun obstacle(address: String?, company: Boolean, at: ZonedDateTime): String? = when {
        plan.networks.isNotEmpty() && plan.networks.none { Network.parse(it).contains(address) } -> "Solo desde las redes autorizadas."
        plan.companyOnly && !company -> "Solo entrando con la cuenta de tu empresa."
        !withinHours(at) -> "Fuera del horario permitido."
        else -> null
    }

    private fun withinHours(at: ZonedDateTime): Boolean {
        val start = plan.from?.let(LocalTime::parse)
        val end = plan.to?.let(LocalTime::parse)
        val time = at.toLocalTime()
        val overnight = start != null && end != null && end < start
        // La madrugada de un turno que cruza la medianoche pertenece al día en que empezó.
        val day = if (overnight && time < end) at.minusDays(1).dayOfWeek.value else at.dayOfWeek.value
        if (plan.days.isNotEmpty() && day !in plan.days) return false
        if (start == null || end == null) return true
        return if (overnight) time >= start || time < end else time >= start && time < end
    }
}

/** Red IPv4 o IPv6. */
class Network private constructor(private val base: ByteArray, private val size: Int, val text: String) {
    fun contains(address: String?): Boolean {
        val bytes = address?.let(::literal) ?: return false
        return bytes.size == base.size && (0 until size).all { bit(bytes, it) == bit(base, it) }
    }

    companion object {
        private val IPV4 = Regex("(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}")
        private val IPV6 = Regex("[0-9a-fA-F:]*:[0-9a-fA-F:.]*")

        private fun bit(bytes: ByteArray, at: Int) = (bytes[at / 8].toInt() shr (7 - at % 8)) and 1

        /** Solo direcciones escritas: un nombre haría una consulta de DNS. */
        private fun literal(text: String): ByteArray? = if (IPV4.matches(text) || IPV6.matches(text)) runCatching { InetAddress.getByName(text).address }.getOrNull() else null

        fun parse(text: String): Network {
            val parts = text.trim().split('/')
            val base = literal(parts[0]) ?: throw InvalidInputException("«${text.take(60)}» no es una red válida. Escribe, por ejemplo, 203.0.113.0/24.")
            val size = if (parts.size == 1) base.size * 8 else parts[1].toIntOrNull()?.takeIf { parts.size == 2 && it in 1..base.size * 8 } ?: throw InvalidInputException("«${text.take(60)}» no es una red válida.")
            return Network(base, size, "${parts[0].lowercase()}/$size")
        }
    }
}
