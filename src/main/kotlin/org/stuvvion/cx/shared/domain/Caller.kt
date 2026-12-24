package org.stuvvion.cx.shared.domain

import java.util.UUID

/** Quién hace la petición según su token de Management. Que exista aquí no significa que tenga acceso a CX. */
class Caller(val tenantId: UUID, val subject: UUID, val owner: Boolean, val correlationId: String, val accessToken: String)
