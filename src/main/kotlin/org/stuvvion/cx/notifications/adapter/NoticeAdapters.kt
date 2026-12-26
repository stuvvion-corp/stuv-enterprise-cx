package org.stuvvion.cx.notifications.adapter

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitOne
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.notifications.api.NoticeSubject
import org.stuvvion.cx.notifications.application.Notice
import org.stuvvion.cx.notifications.application.NoticeRepository
import org.stuvvion.cx.notifications.application.NoticeService
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.instantOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller

@Repository
class R2dbcNoticeRepository(private val db: DatabaseClient) : NoticeRepository {
    override suspend fun insert(tenantId: UUID, memberIds: Set<UUID>, text: String, subject: NoticeSubject?, at: Instant) =
        db.sql("INSERT INTO person_notice (tenant_id, member_id, text, subject_type, subject_id, created_at) SELECT :tenant, unnest(:members::uuid[]), :text, :type, :subject, :at")
            .bind("tenant", tenantId).bind("members", memberIds.toTypedArray()).bind("text", text).bindOrNull("type", subject?.type).bindOrNull("subject", subject?.id).bind("at", at.utc()).await()

    override suspend fun page(tenantId: UUID, memberId: UUID, before: Long?, limit: Int): List<Notice> =
        db.sql("SELECT * FROM person_notice WHERE tenant_id = :tenant AND member_id = :member AND (:before::bigint IS NULL OR seq < :before) ORDER BY seq DESC LIMIT :limit")
            .bind("tenant", tenantId).bind("member", memberId).bindOrNull("before", before).bind("limit", limit)
            .map { r -> Notice(r.long("seq"), r.text("text"), r.textOrNull("subject_type"), r.uuidOrNull("subject_id"), r.instant("created_at"), r.instantOrNull("read_at")) }.flow().toList()

    override suspend fun unread(tenantId: UUID, memberId: UUID): Long =
        db.sql("SELECT count(*) AS n FROM person_notice WHERE tenant_id = :tenant AND member_id = :member AND read_at IS NULL").bind("tenant", tenantId).bind("member", memberId).map { r -> r.long("n") }.awaitOne()

    override suspend fun read(tenantId: UUID, memberId: UUID, upTo: Long, at: Instant) =
        db.sql("UPDATE person_notice SET read_at = :at WHERE tenant_id = :tenant AND member_id = :member AND read_at IS NULL AND seq <= :seq")
            .bind("at", at.utc()).bind("tenant", tenantId).bind("member", memberId).bind("seq", upTo).await()

    override suspend fun byEmail(tenantId: UUID, memberId: UUID): Boolean = memberId in wantEmail(tenantId, setOf(memberId))

    override suspend fun setByEmail(tenantId: UUID, memberId: UUID, email: Boolean) =
        db.sql("INSERT INTO notice_preference (tenant_id, member_id, email) VALUES (:tenant, :member, :email) ON CONFLICT (tenant_id, member_id) DO UPDATE SET email = EXCLUDED.email")
            .bind("tenant", tenantId).bind("member", memberId).bind("email", email).await()

    override suspend fun wantEmail(tenantId: UUID, memberIds: Set<UUID>): Set<UUID> =
        db.sql("SELECT member_id FROM notice_preference WHERE tenant_id = :tenant AND member_id = ANY(:members) AND email").bind("tenant", tenantId).bind("members", memberIds.toTypedArray())
            .map { r -> r.uuid("member_id") }.flow().toSet()

    override suspend fun address(tenantId: UUID, memberId: UUID): String? =
        db.sql("SELECT email FROM member WHERE tenant_id = :tenant AND id = :id AND status = 'ACTIVE'").bind("tenant", tenantId).bind("id", memberId).map { r -> r.text("email") }.awaitSingleOrNull()
}

data class ReadNoticesRequest(val upTo: Long)
data class NoticePreferences(val email: Boolean)

@RestController
@RequestMapping("/api/v1/notices")
class NoticeController(private val notices: NoticeService) {
    @GetMapping suspend fun mine(caller: Caller, @RequestParam(required = false) before: Long?, @RequestParam(defaultValue = "50") limit: Int) = notices.mine(caller, before, limit)
    @PostMapping("/read") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun read(caller: Caller, @RequestBody b: ReadNoticesRequest) = notices.read(caller, b.upTo)
    @GetMapping("/preferences") suspend fun preferences(caller: Caller) = NoticePreferences(notices.byEmail(caller))
    @PutMapping("/preferences") suspend fun prefer(caller: Caller, @RequestBody b: NoticePreferences) = b.also { notices.setByEmail(caller, it.email) }
}
