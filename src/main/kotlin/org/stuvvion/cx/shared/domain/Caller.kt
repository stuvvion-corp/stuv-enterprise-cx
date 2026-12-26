package org.stuvvion.cx.shared.domain

import java.util.UUID

/** Desde dónde y cómo entró la persona. [key] identifica su sesión sin revelar el token. [company] = sesión abierta con el proveedor de su empresa. */
data class Session(val key: String, val address: String?, val company: UUID? = null)

/** Quién hace la petición según su token. Que exista aquí no significa que tenga acceso a CX. [session] null = no es una petición, sino un proceso interno. */
class Caller(val tenantId: UUID, val subject: UUID, val owner: Boolean, val correlationId: String, val accessToken: String, val session: Session? = null)
