package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.StoredContent
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.telecom.domain.Voicemail

/** Los mensajes que dejó quien llamó. Los oye y los da por atendidos quien supervisa. */
class VoicemailService(
    private val calls: CallRepository, private val store: RecordingStore, private val institutions: Institutions, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun all(caller: Caller, pending: Boolean, limit: Int): List<Voicemail> = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        calls.voicemails(caller.tenantId, institutions.scope(caller, actor), pending, limit.coerceIn(1, 200))
    }

    suspend fun listen(caller: Caller, id: UUID): StoredContent = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        val left = visible(caller, actor, id)
        val file = left.takeIf { !it.deleted }?.let { store.recording(caller.tenantId, it.file) } ?: throw NotFoundException("Ese mensaje ya no se conserva.")
        record(caller, actor, "voicemail.listened", id)
        file
    }

    /** [note]: qué se hizo, por ejemplo a quién se le pidió devolver la llamada. */
    suspend fun attend(caller: Caller, id: UUID, note: String?): Voicemail = gate.allow(caller, Permission.CONTACT_SUPERVISE) { actor ->
        visible(caller, actor, id)
        val text = optionalText(note, "Nota", 500)
        if (!calls.attendVoicemail(caller.tenantId, id, actor.email, text, clock.instant())) throw ConflictException("Otra persona ya atendió este mensaje.")
        record(caller, actor, "voicemail.attended", id, mapOf("note" to text))
        calls.voicemail(caller.tenantId, id)!!
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): Voicemail =
        calls.voicemail(caller.tenantId, id)?.takeIf { it.seconds != null && institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese mensaje.")

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "voicemail", id.toString(), null, after))
}
