package org.stuvvion.cx.realtime.application

import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.time.withTimeoutOrNull
import org.stuvvion.cx.realtime.api.LiveSource
import org.stuvvion.cx.realtime.api.LiveView
import org.stuvvion.cx.realtime.api.Signal
import org.stuvvion.cx.realtime.api.Topic
import org.stuvvion.cx.shared.domain.Caller

/** Lo que sigue una conexión. Se escribe `INBOX` o `CONVERSATION:identificador`. */
data class Subject(val topic: Topic, val id: UUID? = null) {
    override fun toString() = if (id == null) topic.name else "${topic.name}:$id"

    companion object {
        fun of(text: String): Subject? = runCatching { Subject(Topic.valueOf(text.substringBefore(':')), text.substringAfter(':', "").takeIf { it.isNotEmpty() }?.let(UUID::fromString)) }.getOrNull()
    }
}

data class TenantSignal(val tenantId: UUID, val signal: Signal)

/** Las conexiones abiertas en este proceso y qué sigue cada una. */
class LiveHub(sources: () -> List<LiveSource>) {
    private val sources by lazy { sources().associateBy { it.topic } }
    private val watches = ConcurrentHashMap<Pair<UUID, Topic>, MutableSet<Watch>>()

    private class Watch(val wake: Channel<Unit> = Channel(Channel.CONFLATED), @Volatile var audiences: Set<UUID>? = null, @Volatile var since: Instant? = null)

    fun deliver(signals: Collection<TenantSignal>) {
        for ((tenant, signal) in signals.toSet()) {
            // Quien todavía está leyendo por primera vez también se despierta: no se sabe qué le interesa.
            val interested = watches[tenant to signal.topic].orEmpty().filter { w -> signal.audience == null || w.audiences?.contains(signal.audience) ?: true }
            val chosen = signal.atMost?.let { most -> interested.sortedWith(compareBy(nullsLast()) { it.since }).take(most) } ?: interested
            chosen.forEach { it.wake.trySend(Unit) }
        }
    }

    /** Se perdieron avisos: que todos vuelvan a mirar. */
    fun wakeAll() = watches.values.forEach { all -> all.forEach { it.wake.trySend(Unit) } }

    /** Envía [subject] ahora y cada vez que cambia, hasta que se cancele. [refresh] lo pide quien mira. */
    suspend fun follow(caller: suspend () -> Caller, subject: Subject, refresh: Channel<Unit>, send: suspend (LiveView) -> Unit): Nothing {
        val source = sources.getValue(subject.topic)
        val watch = Watch(refresh)
        val key = caller().tenantId to subject.topic
        watches.compute(key) { _, all -> (all ?: ConcurrentHashMap.newKeySet()).also { it += watch } }
        try {
            var last: Any? = null
            while (true) {
                val view = source.view(caller(), subject.id)
                watch.audiences = view.audiences
                watch.since = view.since
                if (view.same != last) send(view)
                last = view.same
                delay(source.pace.toMillis())
                withTimeoutOrNull(view.again) { watch.wake.receive() }
            }
        } finally {
            watches.computeIfPresent(key) { _, all -> all.apply { remove(watch) }.takeIf { it.isNotEmpty() } }
        }
    }
}
