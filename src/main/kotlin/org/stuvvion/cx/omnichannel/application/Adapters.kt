package org.stuvvion.cx.omnichannel.application

import java.util.UUID
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException

/** Dato que un proveedor necesita. */
data class SettingField(val key: String, val label: String, val required: Boolean)
/** Dato que se guarda cifrado y no se devuelve nunca. */
data class SecretField(val key: String, val label: String, val required: Boolean, val minLength: Int = 1)

/** Las claves de un canal, por nombre. Se cifran juntas; un canal con una sola clave antigua la conserva como [MAIN]. */
class ChannelKeys(private val values: Map<String, String>) {
    val names: Set<String> get() = values.keys
    operator fun get(key: String): String? = values[key]
    fun require(key: String): String = values[key] ?: throw ForbiddenOperationException("Al canal le falta una de sus claves.")
    /** Un valor vacío quita la clave; lo que no se nombra se queda como está. */
    fun with(changes: Map<String, String>) = ChannelKeys((values + changes).filterValues { it.isNotEmpty() })
    fun packed(): String = values.entries.joinToString(NEXT) { it.key + IS + it.value }
    override fun toString() = "ChannelKeys$names"

    companion object {
        const val MAIN = "secret"
        // Ninguna clave admite caracteres de control: estos no pueden formar parte de una.
        private const val IS = "\u001F"
        private const val NEXT = "\u001E"
        val NONE = ChannelKeys(emptyMap())
        fun unpack(text: String) = ChannelKeys(if (IS in text) text.split(NEXT).associate { it.substringBefore(IS) to it.substringAfter(IS) } else mapOf(MAIN to text))
    }
}

/** Cómo habla CX con un proveedor. Cada versión de su contrato es otro adaptador: los canales siguen con la suya hasta que alguien los cambia. */
interface ChannelAdapter {
    val provider: String
    val version: Int
    val label: String
    val kinds: Set<ChannelKind>
    val fields: List<SettingField>
    /** true = nada sale de CX. */
    val simulated: Boolean get() = false
    /** true = recibe avisos en /webhooks/channels y necesita una clave para comprobarlos. */
    val webhook: Boolean get() = false
    val secrets: List<SecretField> get() = if (webhook) listOf(SecretField(ChannelKeys.MAIN, "Clave de los avisos", true, 16)) else emptyList()

    fun check(settings: Map<String, String>) {
        fields.find { it.required && settings[it.key].isNullOrBlank() }?.let { throw InvalidInputException("Falta «${it.label}».") }
        if (settings.keys.any { key -> fields.none { it.key == key } }) throw InvalidInputException("Hay datos que este proveedor no usa.")
    }

    /** Lo que depende de lo que haya en el espacio. Dentro de su transacción, después de [check]. */
    suspend fun verify(site: ChannelSite, settings: Map<String, String>) {}
}

/** Dónde está un canal. [institutionId] null = de todo el espacio. */
data class ChannelSite(val tenantId: UUID, val institutionId: UUID?)

data class OutgoingFile(val name: String, val contentType: String, val bytes: ByteArray)
data class OutgoingTemplate(val externalName: String, val language: String, val values: List<String>)

/**
 * [reference] identifica el mensaje también si se envía otra vez: el proveedor que lo admita evitará duplicarlo. [replyTo] = lo último que escribió la persona, con el identificador
 * del proveedor. [html] y [unsubscribe] (enlace de baja) solo los usa el correo.
 */
class Outgoing(
    val site: ChannelSite, val reference: UUID, val kind: ChannelKind, val channelId: UUID, val settings: Map<String, String>, val keys: ChannelKeys, val to: String, val subject: String?, val text: String, val template: OutgoingTemplate? = null,
    val files: List<OutgoingFile> = emptyList(), val html: String? = null, val replyTo: String? = null, val unsubscribe: String? = null,
)

sealed interface Delivery {
    data class Accepted(val externalId: String?, val status: MessageStatus = MessageStatus.SENT) : Delivery
    /** [retry] = puede funcionar más tarde. [reason] se muestra a quien atiende. */
    data class Rejected(val reason: String, val retry: Boolean) : Delivery
}

/** Petición que llega de un proveedor, sin interpretar. Los nombres de [headers] van en minúsculas. [url] = la dirección pública a la que llamó. */
class Webhook(val headers: Map<String, String>, val body: ByteArray, val url: String = "", val settings: Map<String, String> = emptyMap())

class IncomingFile(val name: String, val contentType: String, val bytes: ByteArray)

sealed interface Signal {
    /** [alias] = otra dirección de la misma persona en el canal: WhatsApp puede dejar de dar el teléfono y dar solo su identificador. */
    class Incoming(val from: String, val name: String?, val text: String, val subject: String? = null, val externalId: String? = null, val files: List<IncomingFile> = emptyList(), val alias: String? = null) : Signal
    /** [reference] = el identificador del proveedor o el que se le dio en [Outgoing.reference]. */
    data class StatusChanged(val reference: String, val status: MessageStatus, val error: String?) : Signal
}

interface MessagingAdapter : ChannelAdapter {
    suspend fun send(message: Outgoing): Delivery
    /** Falla si [request] no viene firmada con las claves del canal. */
    suspend fun receive(request: Webhook, keys: ChannelKeys): List<Signal> = emptyList()
    /** Lo que hay que contestar cuando el proveedor comprueba que la dirección de avisos es nuestra; null = no se contesta. */
    fun challenge(query: Map<String, String>, keys: ChannelKeys): String? = null
}

/** [cursor] = hasta dónde se leyó; se guarda solo si todo lo leído quedó guardado. */
class Polled(val signals: List<Signal>, val cursor: String)

/** Proveedor que no avisa: hay que ir a buscar lo que llega. */
interface PolledAdapter : MessagingAdapter {
    /** [cursor] null = la primera vez: se empieza desde ahora, sin traer lo antiguo. Un fallo que la persona puede arreglar es una InvalidInputException. */
    suspend fun poll(site: ChannelSite, settings: Map<String, String>, keys: ChannelKeys, cursor: String?): Polled
}

interface VideoAdapter : ChannelAdapter {
    /** Dirección de una sala nueva. */
    fun room(settings: Map<String, String>): String
}

class ChannelAdapters(val all: List<ChannelAdapter>) {
    init { require(all.map { it.provider to it.version }.toSet().size == all.size) { "Hay dos adaptadores con el mismo proveedor y versión" } }

    fun find(provider: String, version: Int): ChannelAdapter? = all.find { it.provider == provider && it.version == version }

    fun require(kind: ChannelKind, provider: String, version: Int): ChannelAdapter =
        find(provider, version)?.takeIf { kind in it.kinds } ?: throw InvalidInputException("Ese proveedor no está disponible para este canal.")
}
