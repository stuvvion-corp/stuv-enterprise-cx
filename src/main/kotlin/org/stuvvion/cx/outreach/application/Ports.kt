package org.stuvvion.cx.outreach.application

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.outreach.domain.Broadcast
import org.stuvvion.cx.outreach.domain.MessageState
import org.stuvvion.cx.outreach.domain.Notice
import org.stuvvion.cx.outreach.domain.NoticeEvent
import org.stuvvion.cx.outreach.domain.OutreachItem
import org.stuvvion.cx.shared.domain.InstitutionScope

/** De los que ya tienen mensaje: cuántos en cada estado. [clicked] y [unsubscribed] cuentan personas. */
data class Progress(val pending: Long, val sent: Long, val delivered: Long, val read: Long, val failed: Long, val skipped: Long, val clicked: Long, val unsubscribed: Long)
data class LinkClicks(val number: Int, val clicks: Long, val people: Long)
data class BroadcastView(val broadcast: Broadcast, val channelName: String, val kind: ContactChannel, val segmentName: String?, val campaignName: String?, val progress: Progress)
data class ItemView(val item: OutreachItem, val customerName: String?, val channelName: String, val broadcastName: String?)
data class NoticeView(val notice: Notice, val channelName: String, val templateName: String)
enum class BlockReason { OPTOUT, BOUNCE }

interface BroadcastRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<BroadcastView>
    suspend fun view(tenantId: UUID, id: UUID): BroadcastView?
    suspend fun find(tenantId: UUID, id: UUID): Broadcast?
    /** Bloqueado, para que la preparación y una pausa no se pisen. */
    suspend fun lock(tenantId: UUID, id: UUID): Broadcast?
    suspend fun insert(tenantId: UUID, broadcast: Broadcast)
    /** false si la versión ya no es la que se leyó. */
    suspend fun update(tenantId: UUID, broadcast: Broadcast): Boolean
    /** Lo que mueve el propio envío: no cambia la versión que ven las personas. */
    suspend fun advance(tenantId: UUID, broadcast: Broadcast)
    /** Por preparar o enviándose, y los programados cuya hora llegó. */
    suspend fun working(tenantId: UUID, now: Instant): List<Broadcast>
    suspend fun clicks(tenantId: UUID, id: UUID): List<LinkClicks>
    suspend fun sentSince(tenantId: UUID, id: UUID, since: Instant): Int
}

interface OutreachRepository {
    /** false = ya existía (misma clave, o mismo cliente en el mismo envío). */
    suspend fun insert(tenantId: UUID, item: OutreachItem): Boolean
    /** El siguiente por enviar, reservado hasta [lease]. De los envíos masivos, solo los de [broadcasts]. Primero los individuales. */
    suspend fun claim(tenantId: UUID, broadcasts: Set<UUID>, now: Instant, lease: Instant): OutreachItem?
    suspend fun lock(tenantId: UUID, id: UUID): OutreachItem?
    suspend fun lockSent(tenantId: UUID, channelId: UUID, reference: String): OutreachItem?
    suspend fun save(tenantId: UUID, item: OutreachItem)
    /** Anota una visita a un enlace. */
    suspend fun clicked(tenantId: UUID, item: OutreachItem, number: Int, at: Instant)
    /** Lo pendiente de un envío ya no saldrá. */
    suspend fun skipPending(tenantId: UUID, broadcastId: UUID, reason: String)
    suspend fun page(tenantId: UUID, scope: InstitutionScope, broadcastId: UUID?, customers: Set<UUID>?, status: MessageState?, after: UUID?, limit: Int): List<ItemView>

    suspend fun block(tenantId: UUID, channel: ContactChannel, address: String, reason: BlockReason, at: Instant)
    suspend fun blocked(tenantId: UUID, channel: ContactChannel, address: String): BlockReason?
    /** La institución o, si no hay, la empresa del espacio. */
    suspend fun company(tenantId: UUID, institutionId: UUID?): String

    suspend fun notices(tenantId: UUID, scope: InstitutionScope): List<NoticeView>
    suspend fun notice(tenantId: UUID, id: UUID): Notice?
    suspend fun activeNotices(tenantId: UUID, event: NoticeEvent, institutionId: UUID?): List<Notice>
    suspend fun insert(tenantId: UUID, notice: Notice)
    suspend fun update(tenantId: UUID, notice: Notice): Boolean

    // ---- fuera de un espacio ----
    suspend fun tenantsWithWork(): List<UUID>
    suspend fun tenantOf(itemId: UUID): UUID?
}
