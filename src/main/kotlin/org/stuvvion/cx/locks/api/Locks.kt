package org.stuvvion.cx.locks.api

import java.time.Duration
import java.util.UUID
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.NotFoundException

enum class LockKind { RECORD, OPERATION, CAMPAIGN, IMPORT, RECONCILIATION, USER, RESOURCE, DISTRIBUTED }

/** Lo que una persona puede reservar. Lo implementa el servicio dueño del dato, que es quien sabe si esa persona puede cambiarlo. */
interface LockTarget {
    val lockKind: LockKind
    /** El mismo nombre que en la auditoría. */
    val lockType: String
    /** Rechaza si no existe o si la persona no puede cambiarlo. Dentro de la transacción del tenant. */
    suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable
}

/** [id]: el que usa el servicio al cambiarlo, que puede no ser el que escribió la persona. [label]: cómo se llama en las listas. */
data class Lockable(val id: String, val label: String)

/** Para recursos que se identifican con un UUID. */
fun lockId(id: String): UUID = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException("No existe ese recurso.")

/** Rechaza a quien no podría cambiarlo. */
fun Actor.requireToLock(permission: Permission) { if (permission !in permissions) throw ForbiddenOperationException("Te falta el permiso «${permission.description}».") }

/** Mientras dura un trabajo exclusivo. */
interface Lease {
    /** Rechaza si el bloqueo caducó o ya es de otro. Se llama dentro de la transacción de cada paso que escribe: hasta que termine, nadie más lo puede tomar. */
    suspend fun check()
}

/**
 * Reservas de trabajo. No reemplazan a las transacciones ni a las versiones, que siguen protegiendo cada cambio: sirven para avisar de que alguien
 * trabaja largo rato en algo, o para que un proceso periódico corra en una sola réplica.
 */
interface Locks {
    /** Rechaza el cambio si otra persona reservó ese recurso. Dentro de la transacción del cambio, antes de escribir. */
    suspend fun requireFree(caller: Caller, actor: Actor, type: String, id: Any)
    /** Ejecuta [action] si ningún otro proceso la está ejecutando; si no, null. Fuera de una transacción. Si el servidor se cae, otro puede seguir al pasar [length]. */
    suspend fun <T : Any> exclusively(tenantId: UUID, process: String, reason: String, length: Duration, action: suspend (Lease) -> T): T?
}
