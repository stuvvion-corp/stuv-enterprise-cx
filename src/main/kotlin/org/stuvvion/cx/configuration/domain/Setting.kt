package org.stuvvion.cx.configuration.domain

import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.configuration.api.Module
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
    APPROVAL_REQUIRED("configuration.approvalRequired", "Los cambios de configuración y de accesos, los flujos, los contratos, la facturación y los artículos necesitan a otra persona", false, { value ->
        value as? Boolean ?: throw InvalidInputException("Envía true o false.")
    }),
    DISABLED_MODULES("platform.disabledModules", "Módulos apagados: nadie los usa y dejan de verse", emptyList<String>(), { value ->
        val list = value as? List<*> ?: throw InvalidInputException("Envía una lista de módulos.")
        list.map { item -> (item as? String)?.let(Module::of)?.code ?: throw InvalidInputException("Módulos: ${Module.entries.joinToString { it.code }}.") }.distinct().sorted()
    }),
    LEAD_SCORING("growth.leadScoring", "Puntos de cada factor en el puntaje de un lead, sobre 100", DEFAULT_SCORING, { value ->
        val list = value as? List<*> ?: throw InvalidInputException("Envía una lista, por ejemplo correo=15.")
        val points = list.map { item ->
            val match = (item as? String)?.let { FACTOR.matchEntire(it.trim().lowercase()) } ?: throw InvalidInputException("Escribe cada factor como correo=15, con 0 a 100 puntos.")
            val (name, number) = match.destructured
            if (name !in SCORING_FACTORS) throw InvalidInputException("No existe el factor «$name». Factores: ${SCORING_FACTORS.joinToString()}.")
            if (number.toInt() > 100) throw InvalidInputException("Cada factor vale entre 0 y 100 puntos.")
            name to number.toInt()
        }
        if (points.map { it.first }.toSet().size != points.size) throw InvalidInputException("Hay un factor repetido.")
        points.sortedBy { it.first }.map { "${it.first}=${it.second}" }
    }),
    RECORDING_DAYS("telephony.recordingDays", "Días que se conservan las grabaciones de las llamadas", 90, { value ->
        (value as? Int)?.takeIf { it in 1..3650 } ?: throw InvalidInputException("Escribe de 1 a 3650 días.")
    }),
    CONVERSATIONS_PER_AGENT("omnichannel.conversationsPerAgent", "Conversaciones escritas que una persona recibe a la vez", 5, { value ->
        (value as? Int)?.takeIf { it in 1..50 } ?: throw InvalidInputException("Escribe de 1 a 50 conversaciones.")
    }),
    SECOND_STEP("security.secondStep", "A quién se exige la verificación en dos pasos: optional = a quien la active, privileged = a quien tiene permisos delicados, all = a todos", "optional", { value ->
        (value as? String)?.takeIf { it in setOf("optional", "privileged", "all") } ?: throw InvalidInputException("Valores admitidos: optional, privileged, all.")
    }),
    SECOND_STEP_HOURS("security.secondStepHours", "Horas que vale la verificación en dos pasos en una sesión", 12, { value ->
        (value as? Int)?.takeIf { it in 1..720 } ?: throw InvalidInputException("Escribe de 1 a 720 horas.")
    }),
    RETENTION_DAYS("privacy.retentionDays", "Días que se conserva cada clase de datos, por ejemplo conversations=730. La que no está se conserva sin límite", emptyList<String>(), { value ->
        val list = value as? List<*> ?: throw InvalidInputException("Envía una lista, por ejemplo conversations=730.")
        val days = list.map { item ->
            val (name, number) = (item as? String)?.let { FACTOR.matchEntire(it.trim().lowercase()) }?.destructured ?: throw InvalidInputException("Escribe cada plazo como conversations=730.")
            val minimum = RETENTION_MINIMUMS[name] ?: throw InvalidInputException("No existe la clase «$name». Clases: ${RETENTION_MINIMUMS.keys.joinToString()}.")
            if (number.toInt() !in minimum..7300) throw InvalidInputException("El plazo de «$name» va de $minimum a 7300 días.")
            name to number.toInt()
        }
        if (days.map { it.first }.toSet().size != days.size) throw InvalidInputException("Hay una clase repetida.")
        days.sortedBy { it.first }.map { "${it.first}=${it.second}" }
    }),
    AI("intelligence.ai", "El proveedor de IA del servidor puede leer las conversaciones, con los datos personales ocultos, para sugerir respuestas, resumir y valorar la calidad", false, { value ->
        value as? Boolean ?: throw InvalidInputException("Envía true o false.")
    }),
    AI_DAILY("intelligence.aiDailyRequests", "Consultas a la IA que se admiten cada día", 500, { value ->
        (value as? Int)?.takeIf { it in 1..100_000 } ?: throw InvalidInputException("Escribe de 1 a 100000 consultas.")
    }),
    TRANSCRIPTION("intelligence.transcription", "Las grabaciones de las llamadas se transcriben para analizarlas", false, { value ->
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

private val DEFAULT_SCORING = listOf("calificado=20", "campana=10", "contactado=10", "correo=15", "empresa=10", "referido=20", "telefono=15")
private val SCORING_FACTORS = DEFAULT_SCORING.map { it.substringBefore('=') }
/** Archivos importados, conversaciones, llamadas, leads descartados, flujos, eventos internos y auditoría. El mínimo también lo impone la base. */
private val RETENTION_MINIMUMS = sortedMapOf("audit" to 365, "calls" to 30, "conversations" to 30, "events" to 30, "files" to 30, "leads" to 30, "workflows" to 30)
private val FACTOR = Regex("([a-z]+)\\s*=\\s*([0-9]{1,4})")
private val DOMAIN = Regex("([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}")

data class SettingVersion(val key: String, val version: Int, val value: Any, val restoredFrom: Int?, val createdBy: String, val createdAt: Instant, val approvedBy: String? = null)

enum class ChangeStatus { PENDING, APPROVED, REJECTED, WITHDRAWN }

/** Cambio propuesto que no rige hasta que otra persona lo apruebe. */
data class ConfigChange(
    val id: UUID, val key: String, val value: Any, val baseVersion: Int, val restoredFrom: Int?, val status: ChangeStatus,
    val requestedBy: UUID, val requestedByEmail: String, val requestedAt: Instant,
    val decidedByEmail: String? = null, val decidedAt: Instant? = null, val note: String? = null,
)
