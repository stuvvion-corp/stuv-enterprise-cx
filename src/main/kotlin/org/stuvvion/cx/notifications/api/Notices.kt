package org.stuvvion.cx.notifications.api

import java.util.UUID
import org.stuvvion.cx.identity.api.Permission

/** Registro del que trata un aviso, para poder abrirlo. [type] como en la auditoría: task, workflow_approval, integration… */
data class NoticeSubject(val type: String, val id: UUID)

/** Avisos a personas del equipo. Se llaman dentro de la transacción del tenant. */
interface Notices {
    /** Quien está suspendido no recibe nada. */
    suspend fun tell(tenantId: UUID, memberIds: Set<UUID>, text: String, subject: NoticeSubject? = null)
    /** A todas las personas con [permission] que ven [institutionId]. */
    suspend fun tellThoseWith(tenantId: UUID, permission: Permission, institutionId: UUID?, text: String, subject: NoticeSubject? = null)
}
