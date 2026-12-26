package org.stuvvion.cx.omnichannel.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.normalizedEmail
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText

enum class ConfigKind { CHANNEL, TEMPLATE }

/** Lo que una persona configura: [plan] es el contenido completo de la versión vigente. */
data class Configured<P>(val id: UUID, val plan: P, val version: Long)

/** Para restaurar una versión se guarda su [plan] de nuevo, con las mismas validaciones. */
data class ConfigVersion(val version: Long, val plan: Any, val createdBy: String, val createdAt: Instant)

/**
 * Lo propio de cada tipo de canal, sea cual sea su proveedor. [window] = solo admite texto libre durante las 24 horas siguientes al último mensaje de la persona.
 * [consent] = canal del consentimiento; null = la conversación solo la puede empezar la persona. VIDEO no lleva conversaciones: da enlaces a una sala.
 */
enum class ChannelKind(val maxText: Int, val attachments: Boolean, val window: Boolean, val consent: ContactChannel?) {
    WHATSAPP(4096, true, true, ContactChannel.WHATSAPP),
    SMS(480, false, false, ContactChannel.SMS),
    EMAIL(20_000, true, false, ContactChannel.EMAIL),
    WEB_CHAT(4000, true, false, null),
    SOCIAL(1000, true, true, null),
    VIDEO(0, false, false, null);

    fun address(raw: String): String = when (this) {
        WHATSAPP -> raw.trim().takeIf(BUSINESS_ID::matches) ?: normalizedPhone(raw)
        SMS -> normalizedPhone(raw)
        EMAIL -> normalizedEmail(raw)
        else -> requiredText(raw, "Dirección", 200)
    }

    companion object {
        /** Identificador con que WhatsApp nombra a quien no da su teléfono: país, punto y letras o números. */
        val BUSINESS_ID = Regex("[A-Z]{2}(\\.ENT)?\\.[A-Za-z0-9]{1,128}")
    }
}

/** Horario de atención en la zona del espacio. [days] van de 1 (lunes) a 7. */
data class Hours(val days: Set<Int>, val opensAt: LocalTime, val closesAt: LocalTime) {
    fun checked(): Hours {
        if (days.isEmpty() || days.any { it !in 1..7 }) throw InvalidInputException("Elige al menos un día de atención.")
        if (closesAt <= opensAt) throw InvalidInputException("La hora de cierre debe ser posterior a la de apertura.")
        return copy(days = days.toSortedSet())
    }

    fun openAt(at: Instant, zone: ZoneId) = at.atZone(zone).let { it.dayOfWeek.value in days && it.toLocalTime() >= opensAt && it.toLocalTime() < closesAt }
}

/** Cuándo se cumplen [minutes] de atención desde [from]. Sin horario, el reloj no se detiene nunca. */
fun Hours?.deadline(from: Instant, minutes: Int, zone: ZoneId): Instant {
    var left = Duration.ofMinutes(minutes.toLong())
    if (this == null) return from + left
    var day = from.atZone(zone).toLocalDate()
    while (true) {
        if (day.dayOfWeek.value in days) {
            val start = maxOf(from, day.atTime(opensAt).atZone(zone).toInstant())
            val end = day.atTime(closesAt).atZone(zone).toInstant()
            if (start < end) {
                val span = Duration.between(start, end)
                if (left <= span) return start + left
                left -= span
            }
        }
        day = day.plusDays(1)
    }
}

/** Si el primer mensaje contiene alguna de [keywords], la conversación va a [queueId]. */
data class RoutingRule(val keywords: Set<String>, val queueId: UUID, val priority: Int = 5) {
    fun checked(): RoutingRule {
        if (keywords.size !in 1..20) throw InvalidInputException("Cada regla lleva entre 1 y 20 palabras.")
        within(priority, 1..10, "La prioridad va de 1 a 10.")
        return copy(keywords = keywords.map { plain(requiredText(it, "Palabra", 40)) }.toSortedSet())
    }

    /** Palabras completas, sin distinguir tildes ni mayúsculas. */
    fun matches(text: String): Boolean = " ${words(text)} ".let { all -> keywords.any { " ${words(it)} " in all } }
}

private fun words(text: String) = plain(text).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.joinToString(" ")
private fun plain(text: String) = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

/** Quien escribe solo una de estas palabras pide que no le envíen más publicidad ni ofertas. */
fun asksToStop(text: String) = words(text) in setOf("baja", "stop", "alto", "cancelar suscripcion", "no enviar mas", "unsubscribe")

/**
 * [provider] y [providerVersion] eligen el adaptador; [settings] son los datos que ese adaptador pide, nunca secretos. [hours] null = se atiende siempre.
 * [firstReplyMinutes] y [nextReplyMinutes]: cuánto puede esperar la persona su primera respuesta y las siguientes. Si se vence en la cola, pasa a [escalationQueueId].
 * [dispositionIds] son tipificaciones principales; con alguna, cerrar exige elegir. [closeAfterHours] cierra lo que la persona dejó de contestar; null = nunca.
 */
data class ChannelPlan(
    val name: String, val provider: String, val providerVersion: Int = 1, val settings: Map<String, String> = emptyMap(), val queueId: UUID? = null, val rules: List<RoutingRule> = emptyList(),
    val escalationQueueId: UUID? = null, val firstReplyMinutes: Int = 15, val nextReplyMinutes: Int = 60, val hours: Hours? = null, val welcome: String? = null, val away: String? = null,
    val closeAfterHours: Int? = null, val dispositionIds: Set<UUID> = emptySet(), val active: Boolean = true,
) {
    fun checked(kind: ChannelKind): ChannelPlan {
        val common = copy(name = requiredText(name, "Nombre", 80), settings = settings.filterValues { it.isNotBlank() }.mapValues { requiredText(it.value, it.key, 300) })
        if (kind == ChannelKind.VIDEO) return ChannelPlan(name = common.name, provider = provider, providerVersion = providerVersion, settings = common.settings, active = active)
        if (queueId == null) throw InvalidInputException("Elige la cola que atiende el canal.")
        if (rules.size > 20) throw InvalidInputException("Máximo 20 reglas por canal.")
        within(firstReplyMinutes, 1..10_080, "El plazo de la primera respuesta va de 1 minuto a 7 días.")
        within(nextReplyMinutes, 1..10_080, "El plazo de las siguientes respuestas va de 1 minuto a 7 días.")
        closeAfterHours?.let { within(it, 1..720, "El cierre automático va de 1 a 720 horas.") }
        return common.copy(rules = rules.map { it.checked() }, hours = hours?.checked(), welcome = message(welcome, "Bienvenida", kind.maxText), away = message(away, "Fuera de horario", kind.maxText))
    }

    fun route(text: String): RoutingRule? = rules.firstOrNull { it.matches(text) }
}

/** [institutionId] y [kind] no cambian: las conversaciones ya son de esa institución y de ese canal. */
data class Channel(val id: UUID, val institutionId: UUID?, val kind: ChannelKind, val plan: ChannelPlan, val version: Long)

/** [externalName] = cómo se llama en el proveedor. WhatsApp exige plantillas aprobadas para escribir fuera de la ventana de 24 horas. */
data class TemplatePlan(
    val name: String, val kinds: Set<ChannelKind>, val language: String = "es", val subject: String? = null, val body: String, val externalName: String? = null, val approved: Boolean = false, val active: Boolean = true,
) {
    fun checked(): TemplatePlan {
        if (kinds.isEmpty() || ChannelKind.VIDEO in kinds) throw InvalidInputException("Elige en qué canales se usa la plantilla.")
        if (!LANGUAGE.matches(language)) throw InvalidInputException("El idioma se escribe como es o es_EC.")
        val text = message(body, "Texto", kinds.minOf { it.maxText }) ?: throw InvalidInputException("Escribe el texto de la plantilla.")
        if (approved && ChannelKind.WHATSAPP in kinds && externalName.isNullOrBlank()) throw InvalidInputException("Escribe el nombre con que el proveedor aprobó la plantilla.")
        if (text.replace(VARIABLE, "").let { "{{" in it || "}}" in it }) throw InvalidInputException("Las variables se escriben {{nombre}}, con minúsculas, números o guion bajo.")
        return copy(name = requiredText(name, "Nombre", 80), subject = optionalText(subject, "Asunto", 150), body = text, externalName = optionalText(externalName, "Nombre en el proveedor", 100))
    }

    /** En el orden en que aparecen. */
    val variables: List<String> get() = VARIABLE.findAll(body).map { it.groupValues[1] }.distinct().toList()

    fun render(values: Map<String, String>): String {
        if (values.keys.any { it !in variables }) throw InvalidInputException("Hay datos que no son de esta plantilla.")
        val clean = variables.associateWith { requiredText(values[it].orEmpty(), it, 300) }
        return VARIABLE.replace(body) { clean.getValue(it.groupValues[1]) }
    }

    private companion object {
        val VARIABLE = Regex("\\{\\{([a-z0-9_]{1,40})}}")
        val LANGUAGE = Regex("[a-z]{2}(_[A-Z]{2})?")
    }
}

/** Texto de varias líneas; null si está en blanco. */
fun message(text: String?, field: String, max: Int): String? = text?.replace("\r\n", "\n")?.trim()?.takeIf { it.isNotEmpty() }?.also {
    if (it.length > max || it.any { c -> c.isISOControl() && c != '\n' && c != '\t' }) throw InvalidInputException("$field: admite hasta $max caracteres en este canal.")
}

private fun within(value: Int, range: IntRange, message: String) { if (value !in range) throw InvalidInputException(message) }
