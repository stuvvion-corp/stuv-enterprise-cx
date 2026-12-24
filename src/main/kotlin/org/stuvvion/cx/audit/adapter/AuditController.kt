package org.stuvvion.cx.audit.adapter

import java.time.Instant
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.audit.application.AuditEvent
import org.stuvvion.cx.audit.application.AuditFilter
import org.stuvvion.cx.audit.application.AuditService
import org.stuvvion.cx.shared.domain.Caller

@RestController
@RequestMapping("/api/v1/audit-events")
class AuditController(private val audit: AuditService) {
    /** De más reciente a más antiguo. Para seguir, repite con `before` = último `seq` recibido. */
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam before: Long?, @RequestParam action: String?, @RequestParam actor: String?, @RequestParam entityType: String?,
        @RequestParam from: Instant?, @RequestParam to: Instant?, @RequestParam(defaultValue = "50") limit: Int,
    ): List<AuditEvent> = audit.page(caller, AuditFilter(action, actor, entityType, from, to), before, limit)

    /** El tipo va fijado en la respuesta, no en `produces`: así no rechaza con 406 a un cliente que pide JSON por defecto. */
    @GetMapping("/export")
    suspend fun export(
        caller: Caller, @RequestParam action: String?, @RequestParam actor: String?, @RequestParam entityType: String?,
        @RequestParam from: Instant?, @RequestParam to: Instant?,
    ): ResponseEntity<String> = ResponseEntity.ok().contentType(CSV).body(audit.export(caller, AuditFilter(action, actor, entityType, from, to)))

    private companion object { val CSV = MediaType.parseMediaType("text/csv;charset=UTF-8") }
}
