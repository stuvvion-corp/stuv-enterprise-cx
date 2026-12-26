package org.stuvvion.cx.notifications.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toSet
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Memberships
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.api.Notices
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.api.LiveView
import org.stuvvion.cx.realtime.api.Signal
import org.stuvvion.cx.realtime.api.Signals
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException

data class Notice(val seq: Long, val text: String, val subjectType: String?, val subjectId: UUID?, val createdAt: Instant, val readAt: Instant?)
data class NoticeBoard(val unread: Long, val notices: List<Notice>)

interface NoticeRepository {
    suspend fun insert(tenantId: UUID, memberIds: Set<UUID>, text: String, subject: NoticeSubject?, at: Instant)
    suspend fun page(tenantId: UUID, memberId: UUID, before: Long?, limit: Int): List<Notice>
    suspend fun unread(tenantId: UUID, memberId: UUID): Long
    suspend fun read(tenantId: UUID, memberId: UUID, upTo: Long, at: Instant)
    suspend fun byEmail(tenantId: UUID, memberId: UUID): Boolean
    suspend fun setByEmail(tenantId: UUID, memberId: UUID, email: Boolean)
    /** De [memberIds], quienes también quieren el correo. */
    suspend fun wantEmail(tenantId: UUID, memberIds: Set<UUID>): Set<UUID>
    /** Correo de la persona, si sigue activa. */
    suspend fun address(tenantId: UUID, memberId: UUID): String?
}

const val NOTICE_EVENT = "member.noticed"

/** Cada quien ve solo sus avisos. Seguir NOTICES en directo equivale a consultar los más recientes. */
class NoticeService(
    private val notices: NoticeRepository, private val memberships: Memberships, private val directory: Directory, private val institutions: Institutions, private val events: EventPublisher,
    private val tx: TenantTransaction, private val clock: Clock, private val signals: Signals,
) : Notices, LiveSource {
    override val topic = Topic.NOTICES
    override val pace: Duration = Duration.ofSeconds(1)

    override suspend fun view(caller: Caller, id: UUID?): LiveView = own(caller) { me -> board(caller.tenantId, me, null, RECENT).let { LiveView(it, it, setOf(me), Duration.ofMinutes(1)) } }
    suspend fun mine(caller: Caller, before: Long?, limit: Int): NoticeBoard = own(caller) { me -> board(caller.tenantId, me, before, limit.coerceIn(1, 100)) }
    suspend fun read(caller: Caller, upTo: Long) = own(caller) { me ->
        notices.read(caller.tenantId, me, upTo, clock.instant())
        signals.changed(caller.tenantId, Signal(Topic.NOTICES, me))
    }
    suspend fun byEmail(caller: Caller): Boolean = own(caller) { me -> notices.byEmail(caller.tenantId, me) }
    suspend fun setByEmail(caller: Caller, email: Boolean) = own(caller) { me -> notices.setByEmail(caller.tenantId, me, email) }

    override suspend fun tell(tenantId: UUID, memberIds: Set<UUID>, text: String, subject: NoticeSubject?) {
        val people = if (memberIds.isEmpty()) return else memberIds intersect directory.present(tenantId)
        if (people.isEmpty()) return
        val short = if (text.length <= 500) text else text.take(499) + "…"
        notices.insert(tenantId, people, short, subject, clock.instant())
        signals.changed(tenantId, *(if (people.size > MANY) listOf(Signal(Topic.NOTICES)) else people.map { Signal(Topic.NOTICES, it) }).toTypedArray())
        for (member in notices.wantEmail(tenantId, people)) events.publish(DomainEvent(tenantId, NOTICE_EVENT, member, "sistema", UUID.randomUUID().toString(), mapOf("text" to short)))
    }

    override suspend fun tellThoseWith(tenantId: UUID, permission: Permission, institutionId: UUID?, text: String, subject: NoticeSubject?) =
        tell(tenantId, directory.peopleWith(tenantId, permission).map { it.id }.toSet() intersect institutions.seenBy(tenantId, institutionId), text, subject)

    private suspend fun board(tenantId: UUID, memberId: UUID, before: Long?, limit: Int) = NoticeBoard(notices.unread(tenantId, memberId), notices.page(tenantId, memberId, before, limit))

    private suspend fun <T> own(caller: Caller, action: suspend (UUID) -> T): T = tx.inTenant(caller.tenantId) {
        action(memberships.standing(caller).actor?.memberId ?: throw ForbiddenOperationException("No tienes acceso activo a este espacio."))
    }

    private companion object {
        const val RECENT = 50
        /** Con más personas sale más barato un aviso para todo el espacio. */
        const val MANY = 50
    }
}

/** El mismo aviso por correo, para quien lo pidió. */
class NoticeMailer(private val notices: NoticeRepository, private val mailer: Mailer, private val appUrl: String) : EventConsumer {
    override val name = "notice-mail"
    override val types = setOf(NOTICE_EVENT)

    override suspend fun handle(event: DomainEvent) {
        if (!mailer.ready(event.tenantId)) return
        val address = notices.address(event.tenantId, event.entityId) ?: return
        val text = event.payload["text"].toString()
        mailer.send(event.tenantId, address, text.lineSequence().first().take(120), "$text\n\nÁbrelo en ${appUrl.ifBlank { "STUV Enterprise CX" }}.\n\nRecibes este correo porque activaste los avisos por correo en tu perfil.")
    }
}
