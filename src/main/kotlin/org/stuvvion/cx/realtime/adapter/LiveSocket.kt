package org.stuvvion.cx.realtime.adapter

import io.micrometer.core.instrument.MeterRegistry
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.toSet
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactor.asFlux
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers
import org.springframework.stereotype.Component
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping
import org.springframework.web.reactive.socket.CloseStatus
import org.springframework.web.reactive.socket.WebSocketHandler
import org.springframework.web.reactive.socket.WebSocketMessage
import org.springframework.web.reactive.socket.WebSocketSession
import org.stuvvion.cx.realtime.application.LiveHub
import org.stuvvion.cx.realtime.application.Subject
import org.stuvvion.cx.shared.adapter.ApiExceptionHandler
import org.stuvvion.cx.shared.adapter.ClientAddress
import org.stuvvion.cx.shared.adapter.toCaller
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.CxException
import reactor.core.publisher.Mono
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Todo lo que manda el servidor. `type`: ready, view, error, pong. */
data class LiveMessage(val type: String, val topic: String? = null, val body: Any? = null, val status: Int? = null, val code: String? = null, val message: String? = null)

@Configuration
class RealtimeConfig {
    @Bean fun realtimeMapping(socket: LiveSocket): HandlerMapping = SimpleUrlHandlerMapping(mapOf(LiveSocket.PATH to socket), -1)

    /** El navegador no puede mandar el token en la cabecera: va en el primer mensaje y lo comprueba [LiveSocket]. Así tampoco queda en la dirección ni en los registros. */
    @Bean @Order(0)
    fun realtimeChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers(LiveSocket.PATH))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange { it.anyExchange().permitAll() }.build()
}

/**
 * Tiempo real en una sola conexión. Quien se conecta manda, en JSON:
 *  - `{"type":"auth","token":"…"}` antes de 10 s, y otra vez con el token nuevo antes de que caduque el anterior;
 *  - `{"type":"watch","topics":["DESK","INBOX","CONVERSATION:id"]}`: lo que quiere seguir, en lugar de lo anterior;
 *  - `{"type":"refresh","topic":"DESK"}`: volver a mirar ya;
 *  - `{"type":"ping"}` cada 15 s, y se le contesta `pong`: así nota que la red se cortó. Tras 40 s de silencio se cierra: de esta conexión depende la presencia en el Contact Center.
 *
 * Seguir DESK o INBOX equivale a consultar `desk/sync` o la bandeja: mantiene la presencia y reparte trabajo.
 */
@Component
class LiveSocket(private val hub: LiveHub, private val decoder: ReactiveJwtDecoder, private val addresses: ClientAddress, private val mapper: JsonMapper, private val clock: Clock, meters: MeterRegistry) : WebSocketHandler, SmartLifecycle {
    private val sessions = ConcurrentHashMap.newKeySet<WebSocketSession>()
    private val perPerson = ConcurrentHashMap<UUID, AtomicInteger>()
    private val errors = ApiExceptionHandler()
    @Volatile private var running = false

    init { meters.gaugeCollectionSize("cx.realtime.connections", emptyList(), sessions) }

    override fun start() { running = true }
    /** Antes de que el servidor web empiece a esperar: estas conexiones no terminan solas. */
    override fun stop() { running = false; sessions.forEach { it.close(CloseStatus.SERVICE_RESTARTED).subscribe({}, {}) } }
    override fun isRunning() = running

    override fun handle(session: WebSocketSession): Mono<Void> {
        val out = Channel<LiveMessage>(OUTGOING)
        val sending = session.send(out.consumeAsFlow().asFlux().map { session.textMessage(mapper.writeValueAsString(it)) })
        val serving = mono {
            sessions += session
            try { Connection(session, out).serve() } finally { sessions -= session; out.close() }
        }.then()
        // Termina cuando acaba cualquiera de las dos partes: la otra se cancela. Que se corte la red no es un error.
        return Mono.firstWithSignal(serving, sending).onErrorComplete()
    }

    private inner class Connection(private val session: WebSocketSession, private val out: Channel<LiveMessage>) {
        private val opened = clock.instant()
        @Volatile private var heard = opened
        @Volatile private var caller: Caller? = null
        @Volatile private var expires: Instant = Instant.EPOCH
        private val following = HashMap<Subject, Pair<Job, Channel<Unit>>>()
        private lateinit var work: Job

        suspend fun serve() = try {
            coroutineScope {
                work = launch {
                    val guard = launch { while (true) { delay(5_000); check(clock.instant()) } }
                    // El texto se copia aquí: después de este paso Netty libera el mensaje.
                    session.receive().map { if (it.type == WebSocketMessage.Type.TEXT) it.payloadAsText else "" }.asFlow().collect { text ->
                        heard = clock.instant()
                        if (text.isNotEmpty()) receive(this, text)
                    }
                    guard.cancel()
                    following.values.forEach { it.first.cancel() }
                }
            }
        } finally {
            caller?.let { c -> perPerson.computeIfPresent(c.subject) { _, n -> n.takeIf { it.decrementAndGet() > 0 } } }
        }

        private suspend fun check(now: Instant) = when {
            caller == null -> if (now > opened + SIGN_IN) close(UNAUTHORIZED) else Unit
            now >= expires -> close(UNAUTHORIZED)
            now > heard + SILENCE -> close(CloseStatus.GOING_AWAY.withReason("silence"))
            else -> Unit
        }

        private suspend fun receive(scope: CoroutineScope, text: String) {
            val json = runCatching { mapper.readTree(text) }.getOrNull() ?: return close(CloseStatus.BAD_DATA)
            when (json.string("type")) {
                "auth" -> signIn(json.string("token").orEmpty())
                "ping" -> out.send(LiveMessage("pong"))
                "watch" -> if (caller == null) close(UNAUTHORIZED) else watch(scope, json["topics"]?.toList().orEmpty().mapNotNull { t -> Subject.of(t.stringValue("")) }.toSet())
                "refresh" -> Subject.of(json.string("topic").orEmpty())?.let { following[it]?.second?.trySend(Unit) }
            }
        }

        private suspend fun signIn(token: String) {
            val jwt: Jwt = try { decoder.decode(token).awaitSingleOrNull() } catch (_: JwtException) { null } ?: return close(UNAUTHORIZED)
            val next = jwt.toCaller(UUID.randomUUID().toString(), session.handshakeInfo.let { addresses.of(it.headers, it.remoteAddress) })
            val before = caller
            if (before == null) {
                val open = perPerson.compute(next.subject) { _, n -> (n ?: AtomicInteger()).apply { incrementAndGet() } }!!.get()
                caller = next
                if (open > PER_PERSON) return close(CloseStatus.POLICY_VIOLATION.withReason("too many connections"))
            } else {
                // Renovar el token no cambia de persona ni de espacio.
                if (before.subject != next.subject || before.tenantId != next.tenantId) return close(UNAUTHORIZED)
                caller = next
            }
            expires = jwt.expiresAt ?: Instant.EPOCH
            out.send(LiveMessage("ready"))
        }

        private fun watch(scope: CoroutineScope, subjects: Set<Subject>) {
            (following.keys - subjects).forEach { following.remove(it)!!.first.cancel() }
            for (subject in (subjects - following.keys).take(MOST - following.size)) {
                val refresh = Channel<Unit>(Channel.CONFLATED)
                following[subject] = scope.launch { follow(subject, refresh) } to refresh
            }
        }

        /** Un fallo no corta la conexión: se avisa y se sigue intentando con calma. */
        private suspend fun follow(subject: Subject, refresh: Channel<Unit>) {
            while (true) {
                try {
                    hub.follow({ caller!! }, subject, refresh) { out.send(LiveMessage("view", subject.toString(), it.body)) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val reply = if (e is CxException) errors.business(e) else errors.other(e)
                    val error = reply.body!!
                    out.send(LiveMessage("error", subject.toString(), status = reply.statusCode.value(), code = error.code, message = error.message))
                }
                delay(AFTER_ERROR.toMillis())
            }
        }

        /** Sin esperar a que salga: al cerrar termina la lectura y con ella esta tarea, y cancelar la espera libera el mensaje antes de que Netty lo escriba. El otro lado no recibiría el código. */
        private fun close(status: CloseStatus) { session.close(status).subscribe({}, {}); work.cancel() }

        private fun JsonNode.string(field: String): String? = get(field)?.stringValue("")
    }

    companion object {
        const val PATH = "/api/v1/realtime"
        /** El cliente debe renovar su token y volver a conectarse. */
        val UNAUTHORIZED = CloseStatus(4401, "unauthorized")
        private const val OUTGOING = 64
        private const val PER_PERSON = 10
        /** Temas a la vez en una conexión. */
        private const val MOST = 12
        private val SIGN_IN: Duration = Duration.ofSeconds(10)
        private val SILENCE: Duration = Duration.ofSeconds(40)
        private val AFTER_ERROR: Duration = Duration.ofSeconds(10)
    }
}
