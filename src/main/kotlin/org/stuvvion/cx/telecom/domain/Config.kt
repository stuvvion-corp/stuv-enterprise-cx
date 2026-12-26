package org.stuvvion.cx.telecom.domain

import java.net.InetAddress
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.fold
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class ConfigKind { CARRIER, TRUNK, NUMBER, ROUTE, MENU, SCHEDULE }

/** [plan] es el contenido completo de la versión vigente. */
data class Configured<P>(val id: UUID, val plan: P, val version: Long)
data class ConfigVersion(val version: Long, val plan: Any, val createdBy: String, val createdAt: Instant)

/** [notes]: contrato, soporte y lo que haga falta para llamar al carrier cuando algo falla. */
data class CarrierPlan(val name: String, val notes: String? = null, val active: Boolean = true) {
    fun checked(): CarrierPlan {
        val text = notes?.trim()?.takeIf { it.isNotEmpty() }
        if (text != null && text.length > 2000) throw InvalidInputException("Las notas admiten hasta 2000 caracteres.")
        return copy(name = requiredText(name, "Nombre", 80), notes = text)
    }
}

/** TLS: la señalización va cifrada. El certificado del carrier se comprueba. */
enum class Transport { UDP, TCP, TLS }

/** Cómo quiere el carrier los números: +593991234567, 593991234567 o 0991234567. */
enum class NumberFormat { E164, DIGITS, NATIONAL }

/** Un extremo SIP del carrier. [secureAudio] = el audio solo viaja cifrado (SRTP); exige TLS, porque la clave va en la señalización. La contraseña no forma parte del plan: no se devuelve ni queda en las versiones. */
data class TrunkPlan(
    val carrierId: UUID, val name: String, val host: String, val port: Int = 5060, val transport: Transport = Transport.UDP, val domain: String? = null, val username: String? = null,
    val registers: Boolean = false, val sourceIps: Set<String> = emptySet(), val numberFormat: NumberFormat = NumberFormat.E164, val prefix: String? = null, val maxCalls: Int = 10, val active: Boolean = true,
    val secureAudio: Boolean = false,
) {
    /** [allowPrivate] solo donde el carrier llega por una red privada: si no, una troncal serviría para alcanzar servicios internos. */
    fun checked(allowPrivate: Boolean): TrunkPlan {
        val server = host.trim().lowercase()
        if (!HOST.matches(server)) throw InvalidInputException("Escribe el servidor del carrier como un nombre o una IP, sin «sip:».")
        val literal = if (IPV4.matches(server)) address(server) else null
        if (!allowPrivate && (server == "localhost" || (literal != null && internal(literal)))) throw InvalidInputException("El servidor del carrier no puede ser una dirección interna.")
        if (secureAudio && transport != Transport.TLS) throw InvalidInputException("Para cifrar el audio, la troncal debe usar TLS: con otro transporte la clave viajaría a la vista.")
        if (port !in 1..65535) throw InvalidInputException("El puerto va de 1 a 65535.")
        if (maxCalls !in 1..10_000) throw InvalidInputException("El límite de llamadas va de 1 a 10000.")
        if (sourceIps.size > 50) throw InvalidInputException("Máximo 50 direcciones.")
        val realm = domain?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (realm != null && !HOST.matches(realm)) throw InvalidInputException("El dominio SIP no es válido.")
        val user = username?.trim()?.takeIf { it.isNotEmpty() }
        if (user != null && !USER.matches(user)) throw InvalidInputException("El usuario SIP admite letras, números y . _ + - @, hasta 80.")
        if (registers && user == null) throw InvalidInputException("Para registrarse en el carrier hace falta el usuario.")
        val digits = prefix?.trim()?.takeIf { it.isNotEmpty() }
        if (digits != null && !PREFIX.matches(digits)) throw InvalidInputException("El prefijo admite hasta 10 dígitos, * o #.")
        return copy(name = requiredText(name, "Nombre", 80), host = server, domain = realm, username = user, prefix = digits, sourceIps = sourceIps.map { network(it) }.toSortedSet())
    }

    /** ¿Puede venir de [ip] una llamada de este carrier? */
    fun accepts(ip: String): Boolean = ip == host || sourceIps.any { within(ip, it) }

    /** [phone] en formato internacional, como lo espera el carrier. */
    fun dialed(phone: String): String = prefix.orEmpty() + written(phone)
    fun written(phone: String): String = when (numberFormat) {
        NumberFormat.E164 -> phone
        NumberFormat.DIGITS -> phone.drop(1)
        NumberFormat.NATIONAL -> if (phone.startsWith("+593")) "0" + phone.drop(4) else "00" + phone.drop(1)
    }
}

/**
 * [phone] es de un solo espacio. Contesta una campaña de entrada ([campaignId]) o un menú ([menuId]); sin ninguno solo sirve para identificar las llamadas de salida.
 * Fuera del horario ([scheduleId]), o si la campaña no atiende, suena [closedAudioId]; sin audio, la llamada se rechaza sin contestar. Con [voicemail], tras el audio puede dejar un mensaje.
 */
data class NumberPlan(
    val phone: String, val label: String? = null, val trunkId: UUID, val campaignId: UUID? = null, val active: Boolean = true, val menuId: UUID? = null, val scheduleId: UUID? = null, val closedAudioId: UUID? = null, val voicemail: Boolean = false,
) {
    fun checked(): NumberPlan {
        if (campaignId != null && menuId != null) throw InvalidInputException("Contesta una campaña o un menú, no los dos.")
        if (campaignId == null && menuId == null && (scheduleId != null || closedAudioId != null)) throw InvalidInputException("El horario solo sirve si el número contesta llamadas.")
        if (voicemail && closedAudioId == null) throw InvalidInputException("El buzón necesita un audio que invite a dejar el mensaje.")
        return copy(phone = normalizedPhone(phone), label = optionalText(label, "Etiqueta", 80))
    }

    val answer: Step? get() = campaignId?.let { Step(StepKind.CAMPAIGN, it) } ?: menuId?.let { Step(StepKind.MENU, it) }
}

/** Por dónde salen las llamadas a los destinos que empiezan por [prefixes] (vacío = todos), en el orden de [trunkIds]. [numberId] = el número que ve quien recibe la llamada. */
data class RoutePlan(
    val name: String, val prefixes: Set<String> = emptySet(), val trunkIds: List<UUID>, val numberId: UUID, val campaignId: UUID? = null, val priority: Int = 50, val active: Boolean = true,
) {
    fun checked(): RoutePlan {
        if (trunkIds.isEmpty() || trunkIds.size > 10 || trunkIds.toSet().size != trunkIds.size) throw InvalidInputException("Elige de 1 a 10 troncales distintas, en el orden en que se intentan.")
        if (priority !in 1..100) throw InvalidInputException("La prioridad va de 1 a 100.")
        if (prefixes.size > 50) throw InvalidInputException("Máximo 50 destinos.")
        val clean = prefixes.map { p -> p.filterNot { it == ' ' }.takeIf(DESTINATION::matches) ?: throw InvalidInputException("Escribe cada destino con su código de país, por ejemplo +593 o +5939.") }
        return copy(name = requiredText(name, "Nombre", 80), prefixes = clean.toSortedSet())
    }

    /** Dígitos del destino que coinciden; null si la ruta no sirve. */
    fun match(phone: String, campaign: UUID?): Int? = when {
        !active || (campaignId != null && campaignId != campaign) -> null
        prefixes.isEmpty() -> 0
        else -> prefixes.filter { phone.startsWith(it) }.maxOfOrNull { it.length }
    }
}

/** Primero las de la campaña, luego el destino más concreto y luego la prioridad más alta. */
fun List<Configured<RoutePlan>>.bestFor(phone: String, campaignId: UUID?): Configured<RoutePlan>? = mapNotNull { r -> r.plan.match(phone, campaignId)?.let { r to it } }
    .maxWithOrNull(compareBy({ it.first.plan.campaignId != null }, { it.second }, { it.first.plan.priority }))?.first

/** El número marcado tal como lo manda un carrier, en formato internacional. */
fun arrivingPhone(raw: String): String? {
    val text = raw.filterNot { it in " -().\t" }
    val candidate = if (text.startsWith("+") || text.startsWith("0")) text else "+$text"
    return runCatching { normalizedPhone(candidate) }.getOrNull()
}

private val HOST = Regex("(?=.{1,253}$)[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*")
private val IPV4 = Regex("[0-9.]+")
private val USER = Regex("[A-Za-z0-9._+@-]{1,80}")
private val PREFIX = Regex("[0-9*#]{1,10}")
private val DESTINATION = Regex("\\+[1-9][0-9]{0,11}")
private val OCTETS = Regex("(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}")

private fun address(ip: String): InetAddress = if (OCTETS.matches(ip)) InetAddress.getByName(ip) else throw InvalidInputException("«$ip» no es una IP válida.")
private fun internal(a: InetAddress) = a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress
private fun bits(ip: String) = address(ip).address.fold(0L) { n, b -> (n shl 8) or (b.toLong() and 0xff) }

/** 203.0.113.0/24 o 203.0.113.7. Rangos de hasta 256 direcciones: autorizar redes enteras anularía el control. */
private fun network(text: String): String {
    val (ip, size) = text.trim().split('/', limit = 2).let { it[0] to (it.getOrElse(1) { "32" }.toIntOrNull() ?: 0) }
    if (size !in 24..32) throw InvalidInputException("Los rangos van de /24 a /32.")
    address(ip)
    return if (size == 32) ip else "$ip/$size"
}

private fun within(ip: String, network: String): Boolean {
    if (!OCTETS.matches(ip)) return false
    val size = network.substringAfter('/', "32").toInt()
    return (bits(ip) xor bits(network.substringBefore('/'))) shr (32 - size) == 0L
}
