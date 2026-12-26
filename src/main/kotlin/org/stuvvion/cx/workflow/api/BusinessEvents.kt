package org.stuvvion.cx.workflow.api

import org.stuvvion.cx.workflow.domain.Triggers

/** Los hechos de negocio que otros contextos pueden escuchar, con su nombre para las personas. */
object BusinessEvents {
    val labels: Map<String, String> = (Triggers.all.map { it.type to it.label }).toMap() - setOf(Triggers.MANUAL, Triggers.SCHEDULE)
}
