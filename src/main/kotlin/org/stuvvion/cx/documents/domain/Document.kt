package org.stuvvion.cx.documents.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.documents.api.SubjectType

data class Document(
    val id: UUID, val institutionId: UUID?, val subject: SubjectType, val subjectId: UUID, val customerId: UUID?, val name: String, val note: String?, val contentType: String, val bytes: Long, val sha256: String,
    val scanned: Boolean, val uploadedBy: String, val uploadedAt: Instant,
)
