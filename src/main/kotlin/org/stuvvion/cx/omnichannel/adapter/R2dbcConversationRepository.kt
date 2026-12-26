package org.stuvvion.cx.omnichannel.adapter

import io.r2dbc.spi.Readable
import java.nio.ByteBuffer
import java.time.Instant
import java.util.Optional
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.stuvvion.cx.customer.api.Purpose
import org.stuvvion.cx.omnichannel.application.ChannelReport
import org.stuvvion.cx.omnichannel.application.ChannelTotal
import org.stuvvion.cx.omnichannel.application.ConversationAgentTotal
import org.stuvvion.cx.omnichannel.application.ConversationEvent
import org.stuvvion.cx.omnichannel.application.ConversationEventKind
import org.stuvvion.cx.omnichannel.application.ConversationFilter
import org.stuvvion.cx.omnichannel.application.ConversationRepository
import org.stuvvion.cx.omnichannel.application.ConversationView
import org.stuvvion.cx.omnichannel.application.LiveChannel
import org.stuvvion.cx.omnichannel.application.MessageView
import org.stuvvion.cx.omnichannel.application.Notice
import org.stuvvion.cx.omnichannel.application.NoticeKind
import org.stuvvion.cx.omnichannel.domain.Attachment
import org.stuvvion.cx.omnichannel.domain.ChannelKind
import org.stuvvion.cx.omnichannel.domain.Contact
import org.stuvvion.cx.omnichannel.domain.Conversation
import org.stuvvion.cx.omnichannel.domain.ConversationStatus
import org.stuvvion.cx.omnichannel.domain.Message
import org.stuvvion.cx.omnichannel.domain.MessageDirection
import org.stuvvion.cx.omnichannel.domain.MessageStatus
import org.stuvvion.cx.omnichannel.domain.Origin
import org.stuvvion.cx.realtime.api.Signal
import org.stuvvion.cx.realtime.api.Signals
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.bytes
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.jsonOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper

private fun Readable.longOrNull(name: String): Long? = get(name, Long::class.javaObjectType)

@Repository
class R2dbcConversationRepository(private val db: DatabaseClient, private val mapper: JsonMapper, private val signals: Signals) : ConversationRepository {
    // ---- direcciones ----
    override suspend fun lockContact(tenantId: UUID, channelId: UUID, address: String, alias: String?, name: String?, now: Instant): Contact {
        // Quien ya es conocido por cualquiera de sus direcciones es la misma persona. Un teléfono nunca se cambia por un identificador, pero sí al revés.
        val known = db.sql(
            """UPDATE channel_contact SET display_name = coalesce(:name, display_name), alias = coalesce(:alias, alias), address = CASE WHEN :alias::text IS NULL THEN address ELSE :address END
               WHERE tenant_id = :tenant AND id = (SELECT id FROM channel_contact WHERE tenant_id = :tenant AND channel_id = :channel AND (address IN (:address, :alias) OR alias IN (:address, :alias))
                                                   ORDER BY (address = :address) DESC, created_at LIMIT 1 FOR UPDATE) RETURNING *""",
        ).bind("tenant", tenantId).bind("channel", channelId).bind("address", address).bindOrNull("alias", alias).bindOrNull("name", name).map { r -> r.toContact() }.awaitSingleOrNull()
        return known ?: db.sql(
            """INSERT INTO channel_contact (id, tenant_id, channel_id, address, alias, display_name, created_at) VALUES (gen_random_uuid(), :tenant, :channel, :address, :alias, :name, :now)
               ON CONFLICT (tenant_id, channel_id, address) DO UPDATE SET display_name = coalesce(excluded.display_name, channel_contact.display_name) RETURNING *""",
        ).bind("tenant", tenantId).bind("channel", channelId).bind("address", address).bindOrNull("alias", alias).bindOrNull("name", name).bind("now", now.utc()).map { r -> r.toContact() }.awaitOne()
    }

    override suspend fun lockContact(tenantId: UUID, id: UUID): Contact? = db.sql("$CONTACT FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toContact() }.awaitSingleOrNull()
    override suspend fun contact(tenantId: UUID, id: UUID): Contact? = db.sql(CONTACT).bind("tenant", tenantId).bind("id", id).map { r -> r.toContact() }.awaitSingleOrNull()

    override suspend fun insertVisitor(tenantId: UUID, contact: Contact, tokenHash: ByteArray, now: Instant) =
        db.sql("INSERT INTO channel_contact (id, tenant_id, channel_id, address, display_name, email, token_hash, created_at) VALUES (:id, :tenant, :channel, :address, :name, :email, :hash, :now)")
            .bind("id", contact.id).bind("tenant", tenantId).bind("channel", contact.channelId).bind("address", contact.address).bindOrNull("name", contact.name).bindOrNull("email", contact.email)
            .bind("hash", ByteBuffer.wrap(tokenHash)).bind("now", now.utc()).await()

    override suspend fun tokenHash(tenantId: UUID, channelId: UUID, contactId: UUID): ByteArray? =
        db.sql("SELECT token_hash FROM channel_contact WHERE tenant_id = :tenant AND channel_id = :channel AND id = :id AND token_hash IS NOT NULL")
            .bind("tenant", tenantId).bind("channel", channelId).bind("id", contactId).map { r -> r.bytes("token_hash")!! }.awaitSingleOrNull()

    override suspend fun saveContact(tenantId: UUID, contact: Contact) =
        db.sql("UPDATE channel_contact SET customer_id = :customer, opted_out_at = :out WHERE tenant_id = :tenant AND id = :id")
            .bindOrNull("customer", contact.customerId).bindOrNull("out", contact.optedOutAt?.utc()).bind("tenant", tenantId).bind("id", contact.id).await()

    private fun Readable.toContact() = Contact(uuid("id"), uuid("channel_id"), text("address"), textOrNull("display_name"), textOrNull("email"), uuidOrNull("customer_id"), instantOrNull("opted_out_at"))

    // ---- conversaciones ----
    override suspend fun insert(tenantId: UUID, conversation: Conversation) = conversation.let { c ->
        db.sql(
            """INSERT INTO conversation (id, tenant_id, institution_id, channel_id, contact_id, customer_id, queue_id, origin, purpose, subject, status, priority, agent_id, created_at, assigned_at, last_message_at, last_inbound_at)
               VALUES (:id, :tenant, :institution, :channel, :contact, :customer, :queue, :origin, :purpose, :subject, :status, :priority, :agent, :created, :assigned, :created, :inbound)""",
        ).bind("id", c.id).bind("tenant", tenantId).bindOrNull("institution", c.institutionId).bind("channel", c.channelId).bind("contact", c.contactId).bindOrNull("customer", c.customerId).bind("queue", c.queueId)
            .bind("origin", c.origin.name).bind("purpose", c.purpose.name).bindOrNull("subject", c.subject).bind("status", c.status.name).bind("priority", c.priority).bindOrNull("agent", c.agentId)
            .bind("created", c.createdAt.utc()).bindOrNull("assigned", c.assignedAt?.utc()).bindOrNull("inbound", c.lastInboundAt?.utc()).await()
        moved(tenantId, c.id, setOf(place(c.status, c.queueId, c.agentId)))
    }

    override suspend fun update(tenantId: UUID, conversation: Conversation) = conversation.let { c ->
        db.sql(
            """UPDATE conversation c SET customer_id = :customer, queue_id = :queue, status = :status, priority = :priority, agent_id = :agent, assigned_at = :assigned, first_due_at = :first_due, first_reply_at = :first_reply,
               awaiting_since = :awaiting, due_at = :due, escalated_at = :escalated, last_message_at = :last, last_inbound_at = :inbound, seen_seq = :seen, closed_at = :closed, disposition_id = :disposition,
               disposition_version = :disposition_version, result = :result, notes = :notes, end_reason = :reason, close_reason = :close_reason, form_id = :form, form_version = :form_version, answers = :answers
               FROM conversation old WHERE c.tenant_id = :tenant AND c.id = :id AND old.tenant_id = c.tenant_id AND old.id = c.id RETURNING old.status, old.queue_id, old.agent_id""",
        ).bindOrNull("customer", c.customerId).bind("queue", c.queueId).bind("status", c.status.name).bind("priority", c.priority).bindOrNull("agent", c.agentId).bindOrNull("assigned", c.assignedAt?.utc())
            .bindOrNull("first_due", c.firstDueAt?.utc()).bindOrNull("first_reply", c.firstReplyAt?.utc()).bindOrNull("awaiting", c.awaitingSince?.utc()).bindOrNull("due", c.dueAt?.utc())
            .bindOrNull("escalated", c.escalatedAt?.utc()).bind("last", c.lastMessageAt.utc()).bindOrNull("inbound", c.lastInboundAt?.utc()).bind("seen", c.seenSeq).bindOrNull("closed", c.closedAt?.utc())
            .bindOrNull("disposition", c.dispositionId).bindOrNull("disposition_version", c.dispositionVersion).bindOrNull("result", c.result).bindOrNull("notes", c.notes).bindOrNull("reason", c.endReason)
            .bindOrNull("close_reason", c.closeReason).bindOrNull("form", c.formId).bindOrNull("form_version", c.formVersion).bindOrNull("answers", c.answers?.let(mapper::toJson))
            .bind("tenant", tenantId).bind("id", c.id).map { r -> place(ConversationStatus.valueOf(r.text("status")), r.uuid("queue_id"), r.uuidOrNull("agent_id")) }.awaitSingleOrNull()
            .let { before -> moved(tenantId, c.id, setOfNotNull(before, place(c.status, c.queueId, c.agentId))) }
    }

    /** Quién la tiene en su bandeja: toda la cola o quien la atiende. */
    private fun place(status: ConversationStatus, queueId: UUID, agentId: UUID?) = if (status == ConversationStatus.QUEUED) queueId else agentId ?: queueId

    private suspend fun moved(tenantId: UUID, id: UUID, places: Set<UUID>) =
        signals.changed(tenantId, Signal(Topic.CONVERSATION, id), Signal(Topic.CHANNELS), *places.map { Signal(Topic.INBOX, it) }.toTypedArray())

    override suspend fun lock(tenantId: UUID, id: UUID): Conversation? =
        db.sql("SELECT * FROM conversation WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toConversation() }.awaitSingleOrNull()

    override suspend fun find(tenantId: UUID, id: UUID): ConversationView? = db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun lockOpenOf(tenantId: UUID, contactId: UUID): Conversation? =
        db.sql("SELECT * FROM conversation WHERE tenant_id = :tenant AND contact_id = :contact AND status <> 'CLOSED' FOR UPDATE").bind("tenant", tenantId).bind("contact", contactId).map { r -> r.toConversation() }.awaitSingleOrNull()

    override suspend fun lastInbound(tenantId: UUID, contactId: UUID): Instant? =
        db.sql("SELECT max(last_inbound_at) AS at FROM conversation WHERE tenant_id = :tenant AND contact_id = :contact HAVING max(last_inbound_at) IS NOT NULL").bind("tenant", tenantId).bind("contact", contactId)
            .map { r -> r.instant("at") }.awaitSingleOrNull()

    override suspend fun mine(tenantId: UUID, memberId: UUID): List<ConversationView> =
        db.sql("$VIEW WHERE t.tenant_id = :tenant AND t.agent_id = :member AND t.status = 'ASSIGNED' ORDER BY t.due_at NULLS LAST, t.last_message_at DESC, t.id").bind("tenant", tenantId).bind("member", memberId).map { r -> r.toView() }.flow().toList()

    override suspend fun queued(tenantId: UUID, queues: Set<UUID>, scope: InstitutionScope, limit: Int): List<ConversationView> =
        db.sql("$VIEW WHERE t.tenant_id = :tenant AND $QUEUED LIMIT :limit").bind("tenant", tenantId).bind("queues", queues.toTypedArray()).bindScope(scope).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun nextQueued(tenantId: UUID, queues: Set<UUID>, scope: InstitutionScope): Conversation? =
        db.sql("SELECT t.* FROM conversation t WHERE t.tenant_id = :tenant AND $QUEUED LIMIT 1 FOR UPDATE SKIP LOCKED").bind("tenant", tenantId).bind("queues", queues.toTypedArray()).bindScope(scope).map { r -> r.toConversation() }.awaitSingleOrNull()

    override suspend fun page(tenantId: UUID, scope: InstitutionScope, filter: ConversationFilter, after: UUID?, limit: Int): List<ConversationView> = db.sql(
        """$VIEW WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (:status::text IS NULL OR t.status = :status) AND (:channel::uuid IS NULL OR t.channel_id = :channel)
           AND (:agent::uuid IS NULL OR t.agent_id = :agent) AND (:contact::uuid IS NULL OR t.contact_id = :contact) AND (:customers::uuid[] IS NULL OR t.customer_id = ANY(:customers))
           AND (:after::uuid IS NULL OR (t.created_at, t.id) < (SELECT a.created_at, a.id FROM conversation a WHERE a.tenant_id = :tenant AND a.id = :after)) ORDER BY t.created_at DESC, t.id DESC LIMIT :limit""",
    ).bind("tenant", tenantId).bindScope(scope).bindOrNull("status", filter.status?.name).bindOrNull("channel", filter.channelId).bindOrNull("agent", filter.agentId).bindOrNull("contact", filter.contactId)
        .bindOrNull("customers", filter.customers?.toTypedArray()).bindOrNull("after", after).bind("limit", limit).map { r -> r.toView() }.flow().toList()

    override suspend fun attendsRelated(tenantId: UUID, memberId: UUID, conversation: Conversation, family: Set<UUID>): Boolean = db.sql(
        "SELECT EXISTS (SELECT 1 FROM conversation WHERE tenant_id = :tenant AND agent_id = :member AND status = 'ASSIGNED' AND (contact_id = :contact OR customer_id = ANY(:family))) AS yes",
    ).bind("tenant", tenantId).bind("member", memberId).bind("contact", conversation.contactId).bind("family", family.toTypedArray()).map { r -> r.bool("yes") }.awaitOne()

    override suspend fun seen(tenantId: UUID, id: UUID, seq: Long) = db.sql(
        """UPDATE conversation SET seen_seq = greatest(seen_seq, least(:seq, (SELECT coalesce(max(m.seq), 0) FROM conversation_message m WHERE m.tenant_id = :tenant AND m.conversation_id = :id)))
           WHERE tenant_id = :tenant AND id = :id RETURNING agent_id""",
    ).bind("seq", seq).bind("tenant", tenantId).bind("id", id).map { r -> Optional.ofNullable(r.uuidOrNull("agent_id")) }.awaitSingleOrNull()?.orElse(null).let { agent -> if (agent != null) signals.changed(tenantId, Signal(Topic.INBOX, agent)) }

    // ---- mensajes ----
    override suspend fun append(tenantId: UUID, message: Message): Long = message.let { m ->
        db.sql(
            """INSERT INTO conversation_message (id, tenant_id, conversation_id, channel_id, direction, author_id, body, template_id, template_version, template_values, external_id, status, next_attempt_at, created_at)
               VALUES (:id, :tenant, :conversation, :channel, :direction, :author, :body, :template, :template_version, :values, :external, :status, :next, :at) RETURNING seq""",
        ).bind("id", m.id).bind("tenant", tenantId).bind("conversation", m.conversationId).bind("channel", m.channelId).bind("direction", m.direction.name).bindOrNull("author", m.authorId).bind("body", m.body)
            .bindOrNull("template", m.templateId).bindOrNull("template_version", m.templateVersion).bindOrNull("values", m.templateValues?.let(mapper::toJson)).bindOrNull("external", m.externalId)
            .bind("status", m.status.name).bindOrNull("next", m.nextAttemptAt?.utc()).bind("at", m.createdAt.utc()).map { r -> r.long("seq") }.awaitOne().also { signals.changed(tenantId, Signal(Topic.CONVERSATION, m.conversationId)) }
    }

    override suspend fun lastReceived(tenantId: UUID, conversationId: UUID): String? =
        db.sql("SELECT external_id FROM conversation_message WHERE tenant_id = :tenant AND conversation_id = :conversation AND direction = 'IN' AND external_id IS NOT NULL ORDER BY seq DESC LIMIT 1")
            .bind("tenant", tenantId).bind("conversation", conversationId).map { r -> r.text("external_id") }.awaitSingleOrNull()

    override suspend fun alreadyReceived(tenantId: UUID, channelId: UUID, externalId: String): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM conversation_message WHERE tenant_id = :tenant AND channel_id = :channel AND external_id = :external AND direction = 'IN') AS yes")
            .bind("tenant", tenantId).bind("channel", channelId).bind("external", externalId).map { r -> r.bool("yes") }.awaitOne()

    override suspend fun messages(tenantId: UUID, conversationId: UUID, before: Long?, limit: Int): List<MessageView> = withFiles(
        tenantId,
        db.sql("$MESSAGE WHERE m.tenant_id = :tenant AND m.conversation_id = :conversation AND (:before::bigint IS NULL OR m.seq < :before) ORDER BY m.seq DESC LIMIT :limit")
            .bind("tenant", tenantId).bind("conversation", conversationId).bindOrNull("before", before).bind("limit", limit).map { r -> MessageView(r.toMessage(), r.textOrNull("author_name"), emptyList()) }.flow().toList().reversed(),
    )

    override suspend fun visitorMessages(tenantId: UUID, contactId: UUID, after: Long, limit: Int): List<MessageView> = withFiles(
        tenantId,
        db.sql(
            """$MESSAGE JOIN conversation c ON c.tenant_id = m.tenant_id AND c.id = m.conversation_id WHERE m.tenant_id = :tenant AND c.contact_id = :contact AND m.direction <> 'NOTE' AND m.status <> 'FAILED' AND m.seq > :after
               ORDER BY m.seq LIMIT :limit""",
        ).bind("tenant", tenantId).bind("contact", contactId).bind("after", after).bind("limit", limit).map { r -> MessageView(r.toMessage(), null, emptyList()) }.flow().toList(),
    )

    private suspend fun withFiles(tenantId: UUID, messages: List<MessageView>): List<MessageView> {
        if (messages.isEmpty()) return messages
        val files = db.sql("SELECT * FROM message_attachment WHERE tenant_id = :tenant AND message_id = ANY(:messages) ORDER BY created_at, id").bind("tenant", tenantId)
            .bind("messages", messages.map { it.message.id }.toTypedArray()).map { r -> r.toAttachment() }.flow().toList().groupBy { it.messageId }
        return messages.map { it.copy(attachments = files[it.message.id].orEmpty()) }
    }

    override suspend fun deliveredTo(tenantId: UUID, contactId: UUID, upTo: Long) = db.sql(
        """UPDATE conversation_message m SET status = 'DELIVERED' FROM conversation c WHERE c.tenant_id = m.tenant_id AND c.id = m.conversation_id AND m.tenant_id = :tenant AND c.contact_id = :contact
           AND m.direction = 'OUT' AND m.status = 'SENT' AND m.seq <= :seq RETURNING m.conversation_id""",
    ).bind("tenant", tenantId).bind("contact", contactId).bind("seq", upTo).map { r -> r.uuid("conversation_id") }.flow().toList()
        .let { all -> signals.changed(tenantId, *all.distinct().map { Signal(Topic.CONVERSATION, it) }.toTypedArray()) }

    override suspend fun claim(tenantId: UUID, now: Instant, lease: Instant): Message? = db.sql(
        """UPDATE conversation_message SET status = 'SENDING', attempts = attempts + 1, next_attempt_at = :lease WHERE seq = (
               SELECT m.seq FROM conversation_message m WHERE m.tenant_id = :tenant AND m.status IN ('PENDING','SENDING') AND m.next_attempt_at <= :now
               AND NOT EXISTS (SELECT 1 FROM conversation_message p WHERE p.tenant_id = m.tenant_id AND p.conversation_id = m.conversation_id AND p.status IN ('PENDING','SENDING') AND p.seq < m.seq)
               ORDER BY m.next_attempt_at, m.seq LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *""",
    ).bind("lease", lease.utc()).bind("tenant", tenantId).bind("now", now.utc()).map { r -> r.toMessage() }.awaitSingleOrNull()

    override suspend fun lockMessage(tenantId: UUID, id: UUID): Message? =
        db.sql("SELECT * FROM conversation_message WHERE tenant_id = :tenant AND id = :id FOR UPDATE").bind("tenant", tenantId).bind("id", id).map { r -> r.toMessage() }.awaitSingleOrNull()

    override suspend fun optedOut(tenantId: UUID, channelId: UUID, address: String): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM channel_contact WHERE tenant_id = :tenant AND channel_id = :channel AND (address = :address OR alias = :address) AND opted_out_at IS NOT NULL) AS out")
            .bind("tenant", tenantId).bind("channel", channelId).bind("address", address).map { r -> r.bool("out") }.awaitOne()

    override suspend fun lockSent(tenantId: UUID, channelId: UUID, reference: String): Message? = db.sql(
        "SELECT * FROM conversation_message WHERE tenant_id = :tenant AND channel_id = :channel AND direction = 'OUT' AND (external_id = :reference OR id = :id::uuid) LIMIT 1 FOR UPDATE",
    ).bind("tenant", tenantId).bind("channel", channelId).bind("reference", reference).bindOrNull("id", runCatching { UUID.fromString(reference) }.getOrNull()).map { r -> r.toMessage() }.awaitSingleOrNull()

    override suspend fun saveDelivery(tenantId: UUID, message: Message) = message.let { m ->
        db.sql("UPDATE conversation_message SET status = :status, attempts = :attempts, next_attempt_at = :next, error = :error, external_id = :external, sent_at = :sent WHERE tenant_id = :tenant AND id = :id")
            .bind("status", m.status.name).bind("attempts", m.attempts).bindOrNull("next", m.nextAttemptAt?.utc()).bindOrNull("error", m.error).bindOrNull("external", m.externalId).bindOrNull("sent", m.sentAt?.utc())
            .bind("tenant", tenantId).bind("id", m.id).await()
        signals.changed(tenantId, Signal(Topic.CONVERSATION, m.conversationId))
    }

    // ---- adjuntos ----
    override suspend fun insert(tenantId: UUID, attachment: Attachment, by: UUID?, at: Instant) = attachment.let { a ->
        db.sql("INSERT INTO message_attachment (id, tenant_id, conversation_id, message_id, file, name, content_type, bytes, uploaded_by, created_at) VALUES (:id, :tenant, :conversation, :message, :file, :name, :type, :bytes, :by, :at)")
            .bind("id", a.id).bind("tenant", tenantId).bind("conversation", a.conversationId).bindOrNull("message", a.messageId).bind("file", a.file).bind("name", a.name).bind("type", a.contentType).bind("bytes", a.bytes)
            .bindOrNull("by", by).bind("at", at.utc()).await()
    }

    override suspend fun attachments(tenantId: UUID, conversationId: UUID, ids: Set<UUID>): List<Attachment> =
        db.sql("SELECT * FROM message_attachment WHERE tenant_id = :tenant AND conversation_id = :conversation AND id = ANY(:ids)").bind("tenant", tenantId).bind("conversation", conversationId).bind("ids", ids.toTypedArray())
            .map { r -> r.toAttachment() }.flow().toList()

    override suspend fun attach(tenantId: UUID, messageId: UUID, ids: Set<UUID>) =
        db.sql("UPDATE message_attachment SET message_id = :message WHERE tenant_id = :tenant AND id = ANY(:ids) AND message_id IS NULL").bind("message", messageId).bind("tenant", tenantId).bind("ids", ids.toTypedArray()).await()

    override suspend fun attachmentsOf(tenantId: UUID, messageId: UUID): List<Attachment> =
        db.sql("SELECT * FROM message_attachment WHERE tenant_id = :tenant AND message_id = :message ORDER BY created_at, id").bind("tenant", tenantId).bind("message", messageId).map { r -> r.toAttachment() }.flow().toList()

    override suspend fun purgeUnsent(tenantId: UUID, before: Instant): List<String> =
        db.sql("DELETE FROM message_attachment WHERE tenant_id = :tenant AND message_id IS NULL AND created_at < :before RETURNING file").bind("tenant", tenantId).bind("before", before.utc()).map { r -> r.text("file") }.flow().toList()

    private fun Readable.toAttachment() = Attachment(uuid("id"), uuid("conversation_id"), uuidOrNull("message_id"), text("file"), text("name"), text("content_type"), long("bytes"))

    // ---- historial y avisos ----
    override suspend fun append(tenantId: UUID, conversationId: UUID, event: ConversationEvent) =
        db.sql("INSERT INTO conversation_event (tenant_id, conversation_id, kind, detail, by_email, at) VALUES (:tenant, :conversation, :kind, :detail, :by, :at)").bind("tenant", tenantId).bind("conversation", conversationId)
            .bind("kind", event.kind.name).bindOrNull("detail", event.detail).bind("by", event.by).bind("at", event.at.utc()).await().also { signals.changed(tenantId, Signal(Topic.CONVERSATION, conversationId)) }

    override suspend fun events(tenantId: UUID, conversationId: UUID): List<ConversationEvent> =
        db.sql("SELECT * FROM conversation_event WHERE tenant_id = :tenant AND conversation_id = :conversation ORDER BY seq").bind("tenant", tenantId).bind("conversation", conversationId)
            .map { r -> ConversationEvent(ConversationEventKind.valueOf(r.text("kind")), r.textOrNull("detail"), r.text("by_email"), r.instant("at")) }.flow().toList()

    override suspend fun notify(tenantId: UUID, members: Collection<UUID>, conversationId: UUID, kind: NoticeKind, text: String, at: Instant) =
        db.sql("INSERT INTO member_notice (tenant_id, member_id, conversation_id, kind, text, created_at) SELECT :tenant, unnest(:members::uuid[]), :conversation, :kind, :text, :at").bind("tenant", tenantId)
            .bind("members", members.toTypedArray()).bind("conversation", conversationId).bind("kind", kind.name).bind("text", text).bind("at", at.utc()).await().also { signals.changed(tenantId, Signal(Topic.CHANNELS), *members.map { Signal(Topic.INBOX, it) }.toTypedArray()) }

    override suspend fun notices(tenantId: UUID, memberId: UUID, limit: Int): List<Notice> =
        db.sql("SELECT * FROM member_notice WHERE tenant_id = :tenant AND member_id = :member AND read_at IS NULL ORDER BY seq DESC LIMIT :limit").bind("tenant", tenantId).bind("member", memberId).bind("limit", limit)
            .map { r -> Notice(r.long("seq"), NoticeKind.valueOf(r.text("kind")), r.uuid("conversation_id"), r.text("text"), r.instant("created_at")) }.flow().toList()

    override suspend fun readNotices(tenantId: UUID, memberId: UUID, upTo: Long, at: Instant) =
        db.sql("UPDATE member_notice SET read_at = :at WHERE tenant_id = :tenant AND member_id = :member AND read_at IS NULL AND seq <= :seq").bind("at", at.utc()).bind("tenant", tenantId).bind("member", memberId).bind("seq", upTo).await().also { signals.changed(tenantId, Signal(Topic.INBOX, memberId), Signal(Topic.CHANNELS)) }

    // ---- cuidado ----
    override suspend fun lockCare(tenantId: UUID): Boolean =
        db.sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0)) AS mine").bind("key", "conversation-care:$tenantId").map { r -> r.bool("mine") }.awaitOne()

    override suspend fun lockOverdue(tenantId: UUID, now: Instant, limit: Int): List<Conversation> =
        db.sql("SELECT * FROM conversation WHERE tenant_id = :tenant AND status <> 'CLOSED' AND due_at <= :now AND escalated_at IS NULL ORDER BY due_at LIMIT :limit FOR UPDATE SKIP LOCKED")
            .bind("tenant", tenantId).bind("now", now.utc()).bind("limit", limit).map { r -> r.toConversation() }.flow().toList()

    override suspend fun lockUnattended(tenantId: UUID, present: Set<UUID>, before: Instant, limit: Int): List<Conversation> =
        db.sql("SELECT * FROM conversation WHERE tenant_id = :tenant AND status = 'ASSIGNED' AND awaiting_since < :before AND assigned_at < :before AND NOT agent_id = ANY(:present) ORDER BY awaiting_since LIMIT :limit FOR UPDATE SKIP LOCKED")
            .bind("tenant", tenantId).bind("before", before.utc()).bind("present", present.toTypedArray()).bind("limit", limit).map { r -> r.toConversation() }.flow().toList()

    override suspend fun lockIdle(tenantId: UUID, now: Instant, limit: Int): List<Conversation> = db.sql(
        """SELECT t.* FROM conversation t JOIN channel_account a ON a.tenant_id = t.tenant_id AND a.id = t.channel_id WHERE t.tenant_id = :tenant AND t.status <> 'CLOSED' AND t.awaiting_since IS NULL
           AND t.last_message_at < :now::timestamptz - make_interval(hours => (a.plan->>'closeAfterHours')::int) ORDER BY t.last_message_at LIMIT :limit FOR UPDATE OF t SKIP LOCKED""",
    ).bind("tenant", tenantId).bind("now", now.utc()).bind("limit", limit).map { r -> r.toConversation() }.flow().toList()

    // ---- supervisión ----
    override suspend fun live(tenantId: UUID, scope: InstitutionScope, now: Instant): List<LiveChannel> = db.sql(
        """SELECT a.id, a.name, a.kind, a.active, count(t.id) FILTER (WHERE t.status = 'QUEUED') AS queued, min(t.created_at) FILTER (WHERE t.status = 'QUEUED') AS oldest, count(t.id) FILTER (WHERE t.status = 'ASSIGNED') AS assigned,
               count(t.awaiting_since) AS awaiting, count(t.id) FILTER (WHERE t.due_at <= :now) AS overdue
           FROM channel_account a LEFT JOIN conversation t ON t.tenant_id = a.tenant_id AND t.channel_id = a.id AND t.status <> 'CLOSED'
           WHERE a.tenant_id = :tenant AND a.kind <> 'VIDEO' AND ${inScope("a.institution_id")} GROUP BY a.id, a.name, a.kind, a.active HAVING a.active OR count(t.id) > 0 ORDER BY lower(a.name)""",
    ).bind("now", now.utc()).bind("tenant", tenantId).bindScope(scope).map { r ->
        LiveChannel(r.uuid("id"), r.text("name"), ChannelKind.valueOf(r.text("kind")), r.bool("active"), r.long("queued"), r.instantOrNull("oldest"), r.long("assigned"), r.long("awaiting"), r.long("overdue"))
    }.flow().toList()

    /** Conversaciones empezadas y mensajes escritos en el periodo; las cerradas, por su fecha de cierre. */
    override suspend fun report(tenantId: UUID, scope: InstitutionScope, since: Instant): ChannelReport {
        fun query(sql: String) = db.sql(sql).bind("tenant", tenantId).bindScope(scope).bind("since", since.utc())
        val channels = query(
            """SELECT a.id, a.name, a.kind, c.*, m.* FROM channel_account a CROSS JOIN LATERAL (
                   SELECT count(*) FILTER (WHERE t.created_at >= :since) AS started, count(*) FILTER (WHERE t.closed_at >= :since) AS closed,
                       count(*) FILTER (WHERE t.created_at >= :since AND t.first_due_at IS NOT NULL AND t.first_reply_at IS NOT NULL) AS replied,
                       count(*) FILTER (WHERE t.created_at >= :since AND t.first_reply_at <= t.first_due_at) AS in_time,
                       count(*) FILTER (WHERE t.closed_at >= :since AND t.first_due_at IS NOT NULL AND t.first_reply_at IS NULL) AS unanswered,
                       avg(extract(epoch FROM t.first_reply_at - t.created_at)) FILTER (WHERE t.created_at >= :since AND t.origin = 'INBOUND')::bigint AS first_reply,
                       avg(extract(epoch FROM t.closed_at - t.created_at)) FILTER (WHERE t.closed_at >= :since)::bigint AS duration
                   FROM conversation t WHERE t.tenant_id = a.tenant_id AND t.channel_id = a.id) c CROSS JOIN LATERAL (
                   SELECT count(*) FILTER (WHERE x.direction = 'IN') AS received, count(*) FILTER (WHERE x.direction = 'OUT' AND x.status IN ('SENT','DELIVERED','READ')) AS sent, count(*) FILTER (WHERE x.status = 'FAILED') AS failed
                   FROM conversation_message x WHERE x.tenant_id = a.tenant_id AND x.channel_id = a.id AND x.created_at >= :since) m
               WHERE a.tenant_id = :tenant AND a.kind <> 'VIDEO' AND ${inScope("a.institution_id")} AND (a.active OR c.started + c.closed + m.received + m.sent > 0) ORDER BY lower(a.name)""",
        ).map { r ->
            ChannelTotal(
                r.uuid("id"), r.text("name"), ChannelKind.valueOf(r.text("kind")), r.long("started"), r.long("closed"), r.long("replied"), r.long("in_time"), r.long("unanswered"), r.longOrNull("first_reply"),
                r.longOrNull("duration"), r.long("received"), r.long("sent"), r.long("failed"),
            )
        }.flow().toList()
        val agents = query(
            """SELECT p.id, p.display_name, count(DISTINCT t.id) FILTER (WHERE t.closed_at >= :since AND t.agent_id = p.id) AS closed, count(*) FILTER (WHERE x.author_id = p.id AND x.direction = 'OUT' AND x.created_at >= :since) AS messages,
                   (SELECT avg(extract(epoch FROM f.first_reply_at - f.created_at))::bigint FROM conversation f WHERE f.tenant_id = p.tenant_id AND f.agent_id = p.id AND f.origin = 'INBOUND' AND f.created_at >= :since AND ${inScope("f.institution_id")}) AS first_reply
               FROM conversation t JOIN conversation_message x ON x.tenant_id = t.tenant_id AND x.conversation_id = t.id JOIN member p ON p.tenant_id = t.tenant_id AND (p.id = x.author_id OR p.id = t.agent_id)
               WHERE t.tenant_id = :tenant AND ${inScope("t.institution_id")} AND (t.closed_at >= :since OR x.created_at >= :since) GROUP BY p.tenant_id, p.id, p.display_name ORDER BY closed DESC, lower(p.display_name)""",
        ).map { r -> ConversationAgentTotal(r.uuid("id"), r.text("display_name"), r.long("closed"), r.long("messages"), r.longOrNull("first_reply")) }.flow().toList().filter { it.closed + it.messages > 0 }
        return ChannelReport(channels, agents)
    }

    // ---- lectura ----
    private fun Readable.toConversation() = Conversation(
        uuid("id"), uuidOrNull("institution_id"), uuid("channel_id"), uuid("contact_id"), uuidOrNull("customer_id"), uuid("queue_id"), Origin.valueOf(text("origin")), Purpose.valueOf(text("purpose")), textOrNull("subject"),
        ConversationStatus.valueOf(text("status")), int("priority"), uuidOrNull("agent_id"), instant("created_at"), instantOrNull("assigned_at"), instantOrNull("first_due_at"), instantOrNull("first_reply_at"),
        instantOrNull("awaiting_since"), instantOrNull("due_at"), instantOrNull("escalated_at"), instant("last_message_at"), instantOrNull("last_inbound_at"), long("seen_seq"), instantOrNull("closed_at"),
        uuidOrNull("disposition_id"), longOrNull("disposition_version"), textOrNull("result"), textOrNull("notes"), textOrNull("end_reason"),
        textOrNull("close_reason"), uuidOrNull("form_id"), longOrNull("form_version"), (jsonOrNull("answers", mapper) as Map<*, *>?)?.entries?.associate { (k, v) -> k.toString() to v.toString() },
    )

    private fun Readable.toView() = ConversationView(
        toConversation(), ChannelKind.valueOf(text("kind")), text("channel_name"), text("queue_name"), text("address"), textOrNull("contact_name"), textOrNull("customer_name"), textOrNull("agent_name"),
        textOrNull("disposition_name")?.takeIf { it.isNotEmpty() }, textOrNull("last_text"), long("unread"),
    )

    private fun Readable.toMessage(): Message {
        @Suppress("UNCHECKED_CAST") val values = jsonOrNull("template_values", mapper) as Map<String, String>?
        return Message(
            uuid("id"), uuid("conversation_id"), uuid("channel_id"), MessageDirection.valueOf(text("direction")), uuidOrNull("author_id"), text("body"), MessageStatus.valueOf(text("status")), instant("created_at"),
            uuidOrNull("template_id"), longOrNull("template_version"), values, textOrNull("external_id"), int("attempts"), instantOrNull("next_attempt_at"), textOrNull("error"), instantOrNull("sent_at"), long("seq"),
        )
    }

    private companion object {
        const val CONTACT = "SELECT * FROM channel_contact WHERE tenant_id = :tenant AND id = :id"
        const val MESSAGE = "SELECT m.*, p.display_name AS author_name FROM conversation_message m LEFT JOIN member p ON p.tenant_id = m.tenant_id AND p.id = m.author_id"
        /** El nombre es el de la ficha vigente si la de entonces se unió a otra. */
        const val VIEW = """SELECT t.*, a.kind, a.name AS channel_name, q.name AS queue_name, k.address, k.display_name AS contact_name, c.name AS customer_name, p.display_name AS agent_name,
            concat_ws(' · ', dp.name, d.name) AS disposition_name, (SELECT left(x.body, 140) FROM conversation_message x WHERE x.tenant_id = t.tenant_id AND x.conversation_id = t.id AND x.direction <> 'NOTE' ORDER BY x.seq DESC LIMIT 1) AS last_text,
            (SELECT count(*) FROM conversation_message x WHERE x.tenant_id = t.tenant_id AND x.conversation_id = t.id AND x.direction = 'IN' AND x.seq > t.seen_seq) AS unread
            FROM conversation t JOIN channel_account a ON a.tenant_id = t.tenant_id AND a.id = t.channel_id JOIN contact_queue q ON q.tenant_id = t.tenant_id AND q.id = t.queue_id
            JOIN channel_contact k ON k.tenant_id = t.tenant_id AND k.id = t.contact_id LEFT JOIN customer cf ON cf.tenant_id = t.tenant_id AND cf.id = t.customer_id
            LEFT JOIN customer c ON c.tenant_id = cf.tenant_id AND c.id = CASE WHEN cf.merged_into IS NULL THEN cf.id ELSE cf.merged_into END LEFT JOIN member p ON p.tenant_id = t.tenant_id AND p.id = t.agent_id
            LEFT JOIN disposition d ON d.tenant_id = t.tenant_id AND d.id = t.disposition_id LEFT JOIN disposition dp ON dp.tenant_id = d.tenant_id AND dp.id = d.parent_id"""
        /** Primero la prioridad; después, a quien antes hay que contestar. */
        val QUEUED = "t.status = 'QUEUED' AND t.queue_id = ANY(:queues) AND ${inScope("t.institution_id")} ORDER BY t.priority DESC, t.due_at NULLS LAST, t.created_at, t.id"
    }
}
