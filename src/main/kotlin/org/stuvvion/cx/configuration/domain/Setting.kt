package org.stuvvion.cx.configuration.domain

import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Catálogo cerrado: solo existen claves que alguna parte del producto usa. Cada una valida y normaliza su valor. */
enum class SettingKey(val key: String, val description: String, val defaultValue: Any, private val parse: (Any?) -> Any) {
    TIMEZONE("platform.timezone", "Zona horaria del espacio", "America/Guayaquil", { value ->
        val text = value as? String ?: throw InvalidInputException("La zona horaria es un texto, por ejemplo America/Guayaquil.")
        try { ZoneId.of(text).id } catch (e: DateTimeException) { throw InvalidInputException("No existe esa zona horaria.") }
    }),
    LOCALE("platform.locale", "Idioma y formato regional", "es-EC", { value ->
        (value as? String)?.takeIf { it in setOf("es-EC", "es-ES", "en-US") } ?: throw InvalidInputException("Valores admitidos: es-EC, es-ES, en-US.")
    }),
    APPROVAL_REQUIRED("configuration.approvalRequired", "Los cambios de configuración necesitan la aprobación de otra persona", false, { value ->
        value as? Boolean ?: throw InvalidInputException("Envía true o false.")
    }),
    ALLOWED_EMAIL_DOMAINS("security.allowedEmailDomains", "Dominios de correo que pueden tener acceso (vacío = cualquiera)", emptyList<String>(), { value ->
        val list = value as? List<*> ?: throw InvalidInputException("Envía una lista de dominios.")
        if (list.size > 50) throw InvalidInputException("Máximo 50 dominios.")
        list.map { item ->
            (item as? String)?.trim()?.lowercase()?.takeIf { it.length <= 253 && DOMAIN.matches(it) } ?: throw InvalidInputException("Hay un dominio que no es válido.")
        }.distinct().sorted()
    });

    fun normalize(value: Any?): Any = parse(value)

    companion object {
        private val byKey by lazy { entries.associateBy { it.key } }
        fun of(key: String): SettingKey? = byKey[key]
    }
}

private val DOMAIN = Regex("([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}")

data class SettingVersion(val key: String, val version: Int, val value: Any, val restoredFrom: Int?, val createdBy: String, val createdAt: Instant, val approvedBy: String? = null)

enum class ChangeStatus { PENDING, APPROVED, REJECTED, WITHDRAWN }

/** Cambio propuesto que no rige hasta que otra persona lo apruebe. */
data class ConfigChange(
    val id: UUID, val key: String, val value: Any, val baseVersion: Int, val restoredFrom: Int?, val status: ChangeStatus,
    val requestedBy: UUID, val requestedByEmail: String, val requestedAt: Instant,
    val decidedByEmail: String? = null, val decidedAt: Instant? = null, val note: String? = null,
)
