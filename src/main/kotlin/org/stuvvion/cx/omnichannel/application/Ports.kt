package org.stuvvion.cx.omnichannel.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.Channel
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.ConfigKind
import org.stuvvion.cx.omnichannel.domain.ConfigVersion
import org.stuvvion.cx.omnichannel.domain.Configured
import org.stuvvion.cx.omnichannel.domain.Contact
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Message
import org.stuvvion.cx.omnichannel.domain.TemplatePlan
import org.stuvvion.cx.shared.domain.InstitutionScope

/** Guardar devuelve false si la versión ya no es la que se leyó. */
interface ChannelRepository {
    suspend fun channels(tenantId: UUID): List<Channel>
    suspend fun channel(tenantId: UUID, id: UUID): Channel?
    suspend fun insert(tenantId: UUID, channel: Channel)
    suspend fun update(tenantId: UUID, channel: Channel): Boolean
    /** Claves cifradas, por canal. */
    suspend fun secrets(tenantId: UUID): Map<UUID, ByteArray>
    suspend fun saveSecret(tenantId: UUID, channelId: UUID, secret: ByteArray?)

    // ---- lectura periódica de los proveedores que no avisan ----
    /** Reserva el turno de lectura hasta [next]. null = no toca o lo tiene otra réplica. */
    suspend fun takePoll(tenantId: UUID, channelId: UUID, now: Instant, next: Instant): PollState?
    suspend fun savePoll(tenantId: UUID, channelId: UUID, state: PollState, at: Instant)
    suspend fun polls(tenantId: UUID): Map<UUID, PollState>

    suspend fun templates(tenantId: UUID): List<Configured<TemplatePlan>>
    suspend fun insertTemplate(tenantId: UUID, template: Configured<TemplatePlan>)
    suspend fun updateTemplate(tenantId: UUID, template: Configured<TemplatePlan>): Boolean

    suspend fun appendVersion(tenantId: UUID, kind: ConfigKind, id: UUID, version: Long, plan: Any, by: String, at: Instant)
    suspend fun versions(tenantId: UUID, kind: ConfigKind, id: UUID): List<ConfigVersion>
    /** Pone en fila los cambios de configuración que dependen unos de otros. */
    suspend fun lock(tenantId: UUID)
}

/** [error] = por qué falló la última lectura, para quien configura el canal. */
data class PollState(val cursor: String?, val error: String?, val checkedAt: Instant?)

enum class ChannelWork { DELIVERY, CARE }

/** Lo único que se consulta fuera de un espacio. */
interface ChannelDirectory {
    suspend fun ofChannel(channelId: UUID): UUID?
    suspend fun tenantsWith(work: ChannelWork): List<UUID>
    /** Espacios con algún canal activo de esos proveedores. */
    suspend fun tenantsUsing(providers: Set<String>): List<UUID>
}

interface AttachmentStore {
    /** false = el servidor no tiene dónde guardar archivos. */
    val ready: Boolean
    /** Devuelve el nombre con que queda guardado. */
    suspend fun save(tenantId: UUID, bytes: ByteArray): String
    suspend fun read(tenantId: UUID, file: String): ByteArray?
    suspend fun delete(file: String)
}

/** [unread] = mensajes de la persona que quien atiende no ha visto. */
data class ConversationView(
    val conversation: Conversation, val kind: ChannelKind, val channelName: String, val queueName: String, val address: String, val contactName: String?, val customerName: String?, val agentName: String?,
    val dispositionName: String?, val lastText: String?, val unread: Long,
)
data class MessageView(val message: Message, val authorName: String?, val attachments: List<Attachment>)

enum class ConversationEventKind { CREATED, ASSIGNED, TRANSFERRED, RETURNED, ESCALATED, IDENTIFIED, OPTED_OUT, CLOSED }
data class ConversationEvent(val kind: ConversationEventKind, val detail: String?, val by: String, val at: Instant)

enum class NoticeKind { ASSIGNED, ESCALATED, DELIVERY_FAILED }
data class Notice(val seq: Long, val kind: NoticeKind, val conversationId: UUID, val text: String, val createdAt: Instant)

data class ConversationFilter(
    val status: ConversationStatus? = null, val channelId: UUID? = null, val agentId: UUID? = null, val customers: Set<UUID>? = null, val contactId: UUID? = null,
)

/** Lo que cambia mientras se conversa. Orden de bloqueo: persona del equipo, dirección, conversación, mensaje. */
interface ConversationRepository {
    // ---- direcciones ----
    /** Bloquea la dirección; la crea si escribe por primera vez. [alias] = otra dirección de la misma persona: si ya se la conocía por ella, es el mismo contacto. */
    suspend fun lockContact(tenantId: UUID, channelId: UUID, address: String, alias: String?, name: String?, now: Instant): Contact
    suspend fun lockContact(tenantId: UUID, id: UUID): Contact?
    suspend fun contact(tenantId: UUID, id: UUID): Contact?
    suspend fun insertVisitor(tenantId: UUID, contact: Contact, tokenHash: ByteArray, now: Instant)
    suspend fun tokenHash(tenantId: UUID, channelId: UUID, contactId: UUID): ByteArray?
    suspend fun saveContact(tenantId: UUID, contact: Contact)

    // ---- conversaciones ----
    suspend fun insert(tenantId: UUID, conversation: Conversation)
    suspend fun update(tenantId: UUID, conversation: Conversation)
    suspend fun lock(tenantId: UUID, id: UUID): Conversation?
    suspend fun find(tenantId: UUID, id: UUID): ConversationView?
    suspend fun lockOpenOf(tenantId: UUID, contactId: UUID): Conversation?
    suspend fun lastInbound(tenantId: UUID, contactId: UUID): Instant?
    /** Abiertas a cargo de la persona; primero las que esperan respuesta y vencen antes. */
    suspend fun mine(tenantId: UUID, memberId: UUID): List<ConversationView>
    /** En espera en alguna de [queues], en el orden en que se reparten. */
    suspend fun queued(tenantId: UUID, queues: Set<UUID>, scope: InstitutionScope, limit: Int): List<ConversationView>
    /** La siguiente por repartir, bloqueada. La toma una sola persona. */
    suspend fun nextQueued(tenantId: UUID, queues: Set<UUID>, scope: InstitutionScope): Conversation?
    /** De más reciente a más antigua. */
    suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: ConversationFilter, after: UUID?, limit: Int): List<ConversationView>
    /** ¿Atiende [memberId] ahora algo de la misma dirección o del mismo cliente? */
    suspend fun attendsRelated(tenantId: UUID, memberId: UUID, conversation: Conversation, family: Set<UUID>): Boolean
    suspend fun seen(tenantId: UUID, id: UUID, seq: Long)

    // ---- mensajes ----
    suspend fun append(tenantId: UUID, message: Message): Long
    /** Identificador del proveedor de lo último que escribió la persona. */
    suspend fun lastReceived(tenantId: UUID, conversationId: UUID): String?
    suspend fun alreadyReceived(tenantId: UUID, channelId: UUID, externalId: String): Boolean
    /** Los [limit] anteriores a [before], en orden de llegada. */
    suspend fun messages(tenantId: UUID, conversationId: UUID, before: Long?, limit: Int): List<MessageView>
    /** Lo que ve quien escribe por el chat web: todo lo suyo desde [after], sin notas internas. */
    suspend fun visitorMessages(tenantId: UUID, contactId: UUID, after: Long, limit: Int): List<MessageView>
    suspend fun deliveredTo(tenantId: UUID, contactId: UUID, upTo: Long)
    /** Siguiente mensaje por enviar, reservado hasta [lease]. Respeta el orden dentro de cada conversación. */
    suspend fun claim(tenantId: UUID, now: Instant, lease: Instant): Message?
    suspend fun lockMessage(tenantId: UUID, id: UUID): Message?
    suspend fun optedOut(tenantId: UUID, channelId: UUID, address: String): Boolean
    suspend fun lockSent(tenantId: UUID, channelId: UUID, reference: String): Message?
    suspend fun saveDelivery(tenantId: UUID, message: Message)

    // ---- adjuntos ----
    suspend fun insert(tenantId: UUID, attachment: Attachment, by: UUID?, at: Instant)
    suspend fun attachments(tenantId: UUID, conversationId: UUID, ids: Set<UUID>): List<Attachment>
    suspend fun attach(tenantId: UUID, messageId: UUID, ids: Set<UUID>)
    suspend fun attachmentsOf(tenantId: UUID, messageId: UUID): List<Attachment>
    /** Borra los que se subieron antes de [before] y nunca se enviaron. Devuelve sus archivos. */
    suspend fun purgeUnsent(tenantId: UUID, before: Instant): List<String>

    // ---- historial y avisos ----
    suspend fun append(tenantId: UUID, conversationId: UUID, event: ConversationEvent)
    suspend fun events(tenantId: UUID, conversationId: UUID): List<ConversationEvent>
    suspend fun notify(tenantId: UUID, members: Collection<UUID>, conversationId: UUID, kind: NoticeKind, text: String, at: Instant)
    suspend fun notices(tenantId: UUID, memberId: UUID, limit: Int): List<Notice>
    suspend fun readNotices(tenantId: UUID, memberId: UUID, upTo: Long, at: Instant)

    // ---- cuidado ----
    /** false = otra réplica ya se ocupa de este espacio. */
    suspend fun lockCare(tenantId: UUID): Boolean
    /** Con el plazo vencido y sin avisar, bloqueadas. */
    suspend fun lockOverdue(tenantId: UUID, now: Instant, limit: Int): List<Conversation>
    /** Asignadas a quien no está en [present] mientras la persona espera desde antes de [before], bloqueadas. */
    suspend fun lockUnattended(tenantId: UUID, present: Set<UUID>, before: Instant, limit: Int): List<Conversation>
    /** Contestadas y sin respuesta de la persona durante el plazo de su canal, bloqueadas. */
    suspend fun lockIdle(tenantId: UUID, now: Instant, limit: Int): List<Conversation>

    // ---- supervisión ----
    suspend fun live(tenantId: UUID, scope: InstitutionScope, now: Instant): List<LiveChannel>
    suspend fun report(tenantId: UUID, scope: InstitutionScope, since: Instant): ChannelReport
}

/** Lo de este momento. [overdue] = con el plazo de respuesta vencido. */
data class LiveChannel(val channelId: UUID, val name: String, val kind: ChannelKind, val active: Boolean, val queued: Long, val oldest: Instant?, val assigned: Long, val awaiting: Long, val overdue: Long)

/** Tiempos en segundos; null = nada que promediar. [inTime] de [replied] tuvieron su primera respuesta a tiempo; [unanswered] terminaron sin ninguna. */
data class ChannelTotal(
    val channelId: UUID, val name: String, val kind: ChannelKind, val started: Long, val closed: Long, val replied: Long, val inTime: Long, val unanswered: Long, val averageFirstReply: Long?, val averageDuration: Long?,
    val received: Long, val sent: Long, val failed: Long,
)
data class ConversationAgentTotal(val memberId: UUID, val name: String, val closed: Long, val messages: Long, val averageFirstReply: Long?)
data class ChannelReport(val channels: List<ChannelTotal>, val agents: List<ConversationAgentTotal>)
