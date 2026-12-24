package org.stuvvion.cx.tenancy.domain

import java.time.Instant
import java.util.UUID

/** Un cliente empresarial: la organización de Management con su espacio en CX. */
data class Tenant(val id: UUID, val name: String, val createdAt: Instant)
