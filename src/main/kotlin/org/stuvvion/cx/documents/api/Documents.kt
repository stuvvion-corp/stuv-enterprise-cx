package org.stuvvion.cx.documents.api

import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller

/** De qué puede tratar un documento. */
enum class SubjectType { CUSTOMER, CASE, DELIVERY, TASK, CONTRACT, ARTICLE }

/** [customerId] = de quién es, para verlo también en su ficha. */
data class DocumentOwner(val institutionId: UUID?, val customerId: UUID?)

/**
 * Lo implementa cada contexto cuyos registros llevan documentos: solo él sabe quién puede ver o cambiar cada uno. Se llama dentro de la transacción del
 * tenant y con alguno de los permisos comprobado.
 */
interface DocumentSubject {
    val type: SubjectType
    val readers: Set<Permission>
    val writers: Set<Permission>
    /** Falla si no existe o quien actúa no lo alcanza; con [writing], también si ya no admite cambios. */
    suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner
    /** Los registros cuyos documentos también son suyos, como las fichas que se unieron a esta. */
    suspend fun family(tenantId: UUID, id: UUID): Set<UUID> = setOf(id)
    /** Se guardó [name]. [evidence] = quien lo subió dice que demuestra el trabajo hecho. */
    suspend fun attached(caller: Caller, actor: Actor, id: UUID, name: String, evidence: Boolean) {}
}
