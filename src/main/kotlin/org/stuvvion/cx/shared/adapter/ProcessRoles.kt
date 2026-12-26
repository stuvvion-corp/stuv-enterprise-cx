package org.stuvvion.cx.shared.adapter

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebFilter
import org.springframework.web.server.WebFilterChain
import reactor.core.publisher.Mono

/**
 * Lo que hace un proceso. El mismo programa los hace todos o se reparte en varios (`CX_ROLES`), para que un archivo grande o un reporte
 * no le quiten CPU a las llamadas. De cada papel puede haber varias réplicas: PostgreSQL impide que dos hagan el mismo trabajo.
 */
enum class ProcessRole {
    /** Atiende a personas, instituciones y visitas. */
    WEB,
    /** Escucha a los nodos de voz y marca. */
    VOICE,
    /** Eventos, flujos, plazos, envíos, cobros, tableros y transcripción. */
    JOBS,
    /** Lee archivos y buzones, y recibe por SFTP. */
    INGESTION;

    companion object {
        fun parse(text: String): Set<ProcessRole> = text.split(',').filter { it.isNotBlank() }.map { name ->
            requireNotNull(entries.find { it.name.equals(name.trim(), ignoreCase = true) }) { "CX_ROLES: «${name.trim()}» no existe. Valen ${entries.joinToString { it.name.lowercase() }}." }
        }.toSet().also { require(it.isNotEmpty()) { "CX_ROLES está vacío." } }
    }
}

/** El componente solo existe en los procesos con alguno de estos papeles. Obligatorio en todo lo que tenga tareas periódicas. */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@Conditional(RoleCondition::class)
annotation class RunsIn(vararg val value: ProcessRole)

internal class RoleCondition : Condition {
    override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean {
        val wanted = metadata.getAnnotationAttributes(RunsIn::class.java.name)!!["value"] as Array<*>
        return ProcessRole.parse(context.environment.getRequiredProperty("cx.roles")).any { it in wanted }
    }
}

/** Un proceso de segundo plano no atiende a nadie aunque el proxy se equivoque: solo responde a la vigilancia y, si es de voz, a sus nodos. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RoleFilter(@Value("\${cx.roles}") roles: String) : WebFilter {
    private val open = ProcessRole.parse(roles).let { r -> if (ProcessRole.WEB in r) null else listOfNotNull("/actuator/", if (ProcessRole.VOICE in r) "/internal/telephony/" else null) }

    override fun filter(exchange: ServerWebExchange, chain: WebFilterChain): Mono<Void> {
        val path = exchange.request.path.value()
        if (open == null || open.any(path::startsWith)) return chain.filter(exchange)
        exchange.response.statusCode = HttpStatus.NOT_FOUND
        return exchange.response.setComplete()
    }
}
