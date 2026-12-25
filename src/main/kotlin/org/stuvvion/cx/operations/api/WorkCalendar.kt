package org.stuvvion.cx.operations.api

import java.time.LocalDate
import java.util.UUID

/** Se consulta dentro de la transacción del tenant. */
fun interface WorkCalendar {
    /** Los feriados del espacio. */
    suspend fun closedDays(tenantId: UUID): Set<LocalDate>
}
