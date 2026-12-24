package org.stuvvion.cx.organization.domain

import java.util.UUID

/** Jerarquía: unidad de negocio → departamento → equipo. Los niveles intermedios se pueden omitir, nunca invertir. */
enum class UnitKind { BUSINESS_UNIT, DEPARTMENT, TEAM }

data class OrgUnit(val id: UUID, val parentId: UUID?, val kind: UnitKind, val name: String, val active: Boolean, val version: Long, val memberIds: List<UUID>, val leaderId: UUID? = null) {
    fun canContain(child: UnitKind) = child.ordinal > kind.ordinal
}

enum class InstitutionKind { BANK, COOPERATIVE, INSURER, COMPANY, PUBLIC }

data class Institution(val id: UUID, val code: String, val name: String, val kind: InstitutionKind, val active: Boolean, val version: Long, val memberIds: List<UUID> = emptyList())
