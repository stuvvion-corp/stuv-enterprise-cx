package org.stuvvion.cx.shared.application

import java.util.UUID
import org.stuvvion.cx.shared.domain.Caller

data class Profile(val userId: UUID, val organizationId: UUID, val organizationName: String, val email: String, val emailVerified: Boolean, val displayName: String)

/** El token no lleva correo ni nombre: se piden a Management con el propio token de quien llama. */
interface ProfileDirectory {
    suspend fun profileOf(caller: Caller): Profile
}
