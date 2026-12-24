package org.stuvvion.cx.shared.application

import java.util.UUID

/** Única forma de tocar la base: una transacción ligada a un tenant. Fuera de ella, RLS no deja ver ni escribir nada. */
interface TenantTransaction {
    suspend fun <T> inTenant(tenantId: UUID, block: suspend () -> T): T
}
