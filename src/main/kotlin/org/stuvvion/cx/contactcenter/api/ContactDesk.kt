package org.stuvvion.cx.contactcenter.api

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

data class QueueRef(val id: UUID, val name: String, val active: Boolean, val agentIds: Set<UUID>)

/** [success] y [optOut] = qué significa, sea cual sea su nombre. [optOut]: la persona pidió que no la contacten. */
data class DispositionRef(val id: UUID, val parentId: UUID?, val name: String, val version: Long, val result: String, val success: Boolean, val optOut: Boolean, val formId: UUID?, val asksReason: Boolean)

/** [type]: TEXT, NUMBER, DATE, YES_NO o CHOICE. */
data class FormFieldRef(val key: String, val label: String, val type: String, val required: Boolean, val options: List<String>)
data class FormRef(val id: UUID, val version: Long, val name: String, val fields: List<FormFieldRef>)

data class ClosingAnswers(val reason: String?, val formId: UUID?, val formVersion: Long?, val answers: Map<String, String>?)

/** Colas, presencia y tipificaciones, para otros contextos que también reparten trabajo. Se llaman dentro de la transacción del tenant. */
interface ContactDesk {
    suspend fun queues(tenantId: UUID): List<QueueRef>
    /** Colas activas a las que pertenece la persona y cuyas habilidades tiene. */
    suspend fun queuesOf(tenantId: UUID, memberId: UUID): Set<UUID>
    /** Bloquea a la persona, renueva su presencia y dice si está disponible: ni en pausa, ni fuera de línea, ni en una llamada. */
    suspend fun checkIn(tenantId: UUID, memberId: UUID, now: Instant): Boolean
    /** Quienes dieron señales hace poco. */
    suspend fun present(tenantId: UUID, now: Instant): Set<UUID>
    suspend fun dispositionRoots(tenantId: UUID): Set<UUID>
    /** Las vigentes ese día dentro de [roots], con sus subtipificaciones. */
    suspend fun dispositions(tenantId: UUID, roots: Set<UUID>, day: LocalDate): List<DispositionRef>
    suspend fun forms(tenantId: UUID, ids: Set<UUID>): List<FormRef>
    /** Comprueba el motivo y las respuestas con las reglas de esa tipificación, y devuelve lo que se guarda. */
    suspend fun closing(tenantId: UUID, dispositionId: UUID, reason: String?, answers: Map<String, String>): ClosingAnswers
}
