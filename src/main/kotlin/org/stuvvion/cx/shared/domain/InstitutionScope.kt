package org.stuvvion.cx.shared.domain

import java.util.UUID

/** Instituciones cuyos datos puede ver una persona. Lo que no es de ninguna institución es del propio espacio y no se restringe. */
data class InstitutionScope(val all: Boolean, val ids: Set<UUID>) {
    fun sees(institutionId: UUID?) = institutionId == null || all || institutionId in ids
}
