package org.stuvvion.cx.telecom.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.normalizedPhone
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion
import org.stuvvion.cx.telecom.api.CallDesk
import org.stuvvion.cx.telecom.domain.Audio
import org.stuvvion.cx.telecom.domain.CarrierPlan
import org.stuvvion.cx.telecom.domain.ConfigKind
import org.stuvvion.cx.telecom.domain.ConfigVersion
import org.stuvvion.cx.telecom.domain.Configured
import org.stuvvion.cx.telecom.domain.MenuPlan
import org.stuvvion.cx.telecom.domain.NumberPlan
import org.stuvvion.cx.telecom.domain.RoutePlan
import org.stuvvion.cx.telecom.domain.SchedulePlan
import org.stuvvion.cx.telecom.domain.StepKind
import org.stuvvion.cx.telecom.domain.TrunkPlan
import org.stuvvion.cx.telecom.domain.wavSeconds

/** [hasSecret] = tiene contraseña guardada. La contraseña no se devuelve nunca. */
data class TrunkView(val trunk: Configured<TrunkPlan>, val hasSecret: Boolean)

/** [up] null = todavía sin respuesta. [open] = llamadas en este momento; el resto, del periodo pedido. */
data class TrunkStatus(val trunkId: UUID, val name: String, val carrierName: String, val active: Boolean, val health: List<TrunkHealth>, val open: Int, val maxCalls: Int, val totals: TrunkTotals?)
data class TrunkChange(val trunkName: String, val node: String, val up: Boolean, val at: Instant)
/** [ready] = el servidor tiene nodos y clave configurados. */
data class TelephonyOverview(val now: Instant, val ready: Boolean, val nodes: List<VoiceNode>, val trunks: List<TrunkStatus>, val changes: List<TrunkChange>)

/** Carriers, troncales, números y rutas. Nada se borra: se desactiva. Un cambio rige desde la siguiente llamada, sin tocar servidores. */
class TelecomConfigService(
    private val config: TelecomConfigRepository, private val calls: CallRepository, private val telephony: TelephonyService, private val desk: CallDesk, private val switch: VoiceSwitch, private val box: SecretBox,
    private val directory: VoiceDirectory, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock, private val allowPrivateCarriers: Boolean,
    private val store: RecordingStore, private val speech: SpeechMaker,
) {
    // ---- carriers ----
    suspend fun carriers(caller: Caller) = gate.allow(caller, Permission.TELEPHONY_READ) { config.carriers(caller.tenantId) }

    suspend fun saveCarrier(caller: Caller, id: UUID?, plan: CarrierPlan, version: Long): Configured<CarrierPlan> =
        save(caller, ConfigKind.CARRIER, id, version, { config.carriers(caller.tenantId) }, { plan.checked() }, { it.name }, { config.insertCarrier(caller.tenantId, it) }, { config.updateCarrier(caller.tenantId, it) })

    // ---- troncales ----
    suspend fun trunks(caller: Caller): List<TrunkView> = gate.allow(caller, Permission.TELEPHONY_READ) {
        val secrets = config.trunkSecrets(caller.tenantId).keys
        config.trunks(caller.tenantId).map { TrunkView(it, it.id in secrets) }
    }

    /** [secret] null = deja la contraseña como está; vacía = la quita. */
    suspend fun saveTrunk(caller: Caller, id: UUID?, plan: TrunkPlan, version: Long, secret: String?): TrunkView {
        if (secret != null && (secret.length > 200 || secret.any { it.isISOControl() })) throw InvalidInputException("La contraseña admite hasta 200 caracteres.")
        if (!secret.isNullOrEmpty() && !box.ready) throw ConflictException("El servidor no tiene clave para guardar contraseñas de carriers. Falta configurarla.")
        return gate.allow(caller, Permission.TELEPHONY_MANAGE) { actor ->
            val saved = store(
                caller, actor, ConfigKind.TRUNK, id, version, { config.trunks(caller.tenantId) },
                { before ->
                    if (before != null && before.carrierId != plan.carrierId) throw InvalidInputException("Una troncal no cambia de carrier. Crea otra y desactiva esta.")
                    if (config.carriers(caller.tenantId).none { it.id == plan.carrierId }) throw InvalidInputException("No existe ese carrier.")
                    plan.checked(allowPrivateCarriers)
                },
                { it.name }, { config.insertTrunk(caller.tenantId, it) }, { config.updateTrunk(caller.tenantId, it) },
            )
            if (secret != null) {
                config.saveTrunkSecret(caller.tenantId, saved.id, secret.takeIf { it.isNotEmpty() }?.let { box.seal(it, saved.id) })
                record(caller, actor, "telephony_trunk.secret_changed", "telephony_trunk", saved.id, after = mapOf("hasSecret" to secret.isNotEmpty()))
            }
            val dropped = if (id == null) emptySet() else setOf(gatewayName(saved.copy(version = saved.version - 1)))
            switch.nodes().filter { it.up }.forEach { switch.order(it.name, Order.ReloadTrunks(dropped)) }
            TrunkView(saved, saved.id in config.trunkSecrets(caller.tenantId))
        }
    }

    /** Llama a [phone] solo por esta troncal. El resultado aparece en los intentos. */
    suspend fun testTrunk(caller: Caller, id: UUID, phone: String): AttemptView = gate.allow(caller, Permission.TELEPHONY_MANAGE) { actor ->
        val trunk = config.trunks(caller.tenantId).find { it.id == id } ?: throw NotFoundException("No existe esa troncal.")
        if (!trunk.plan.active) throw ConflictException("Activa la troncal para probarla.")
        // Una troncal de respaldo no suele tener números propios: usa el de una ruta que pasa por ella.
        val numbers = config.numbers(caller.tenantId).filter { it.plan.active }
        val borrowed = config.routes(caller.tenantId).filter { it.plan.active && id in it.plan.trunkIds }.map { it.plan.numberId }
        val own = numbers.find { it.plan.trunkId == id } ?: numbers.find { it.id in borrowed } ?: throw ConflictException("La troncal necesita un número activo, propio o de una de sus rutas, con el que llamar.")
        val number = normalizedPhone(phone)
        val call = telephony.test(caller.tenantId, trunk, own.plan.phone, number)
        record(caller, actor, "telephony_trunk.tested", "telephony_trunk", id, after = mapOf("callId" to call.id))
        calls.attempts(caller.tenantId, id, false, 1).single()
    }

    // ---- números ----
    suspend fun numbers(caller: Caller) = gate.allow(caller, Permission.TELEPHONY_READ) { config.numbers(caller.tenantId) }

    suspend fun saveNumber(caller: Caller, id: UUID?, plan: NumberPlan, version: Long): Configured<NumberPlan> = save(
        caller, ConfigKind.NUMBER, id, version, { config.numbers(caller.tenantId) },
        { before ->
            val checked = plan.checked()
            if (before != null && before.phone != checked.phone) throw InvalidInputException("El número no se cambia. Añade el nuevo y desactiva este.")
            // Puede ser de otro espacio: no se dice de cuál.
            if (before == null && directory.ofNumber(checked.phone) != null) throw ConflictException("Ese número ya está registrado en la plataforma.")
            if (config.trunks(caller.tenantId).none { it.id == checked.trunkId }) throw InvalidInputException("No existe esa troncal.")
            if (checked.active) checked.campaignId?.let { c -> desk.whyNotInbound(caller.tenantId, c)?.let { throw InvalidInputException(it) } }
            if (checked.menuId != null && config.menus(caller.tenantId).none { it.id == checked.menuId && (it.plan.active || !checked.active) }) throw InvalidInputException("El menú no existe o está desactivado.")
            if (checked.scheduleId != null && config.schedules(caller.tenantId).none { it.id == checked.scheduleId && (it.plan.active || !checked.active) }) throw InvalidInputException("El horario no existe o está desactivado.")
            checked.closedAudioId?.let { requireAudio(caller.tenantId, it) }
            if (!checked.active && config.routes(caller.tenantId).any { it.plan.active && it.plan.numberId == id }) throw ConflictException("Hay rutas activas que llaman con este número.")
            checked
        },
        { it.phone }, { config.insertNumber(caller.tenantId, it) }, { config.updateNumber(caller.tenantId, it) },
    )

    // ---- rutas ----
    suspend fun routes(caller: Caller) = gate.allow(caller, Permission.TELEPHONY_READ) { config.routes(caller.tenantId) }

    suspend fun saveRoute(caller: Caller, id: UUID?, plan: RoutePlan, version: Long): Configured<RoutePlan> = save(
        caller, ConfigKind.ROUTE, id, version, { config.routes(caller.tenantId) },
        {
            val checked = plan.checked()
            val trunks = config.trunks(caller.tenantId).associateBy { it.id }
            if (!trunks.keys.containsAll(checked.trunkIds)) throw InvalidInputException("Alguna de las troncales no existe.")
            val number = config.numbers(caller.tenantId).find { it.id == checked.numberId } ?: throw InvalidInputException("Elige con qué número propio se llama.")
            if (checked.active && !number.plan.active) throw InvalidInputException("El número de la ruta está desactivado.")
            if (checked.active && checked.trunkIds.none { trunks.getValue(it).plan.active }) throw InvalidInputException("La ruta necesita al menos una troncal activa.")
            checked
        },
        { it.name }, { config.insertRoute(caller.tenantId, it) }, { config.updateRoute(caller.tenantId, it) },
    )

    // ---- menús, horarios y audios ----
    suspend fun menus(caller: Caller) = gate.allow(caller, Permission.TELEPHONY_READ) { config.menus(caller.tenantId) }

    suspend fun saveMenu(caller: Caller, id: UUID?, plan: MenuPlan, version: Long): Configured<MenuPlan> = save(
        caller, ConfigKind.MENU, id, version, { config.menus(caller.tenantId) },
        {
            val checked = plan.checked()
            val tenant = caller.tenantId
            requireAudio(tenant, checked.audioId)
            val menus = config.menus(tenant).filter { it.id != id }
            if (checked.active) for (step in checked.steps.distinct()) when (step.kind) {
                StepKind.CAMPAIGN -> desk.whyNotInbound(tenant, step.id!!)?.let { throw InvalidInputException(it) }
                StepKind.MENU -> if (step.id != id && menus.none { it.id == step.id && it.plan.active }) throw InvalidInputException("Una opción lleva a un menú que no existe o está desactivado.")
                StepKind.MESSAGE, StepKind.VOICEMAIL -> requireAudio(tenant, step.id!!)
                StepKind.HANGUP -> Unit
            }
            if (!checked.active && (config.numbers(tenant).any { it.plan.active && it.plan.menuId == id } || menus.any { m -> m.plan.active && m.plan.steps.any { it.kind == StepKind.MENU && it.id == id } }))
                throw ConflictException("Hay números u otros menús activos que llevan a este.")
            checked
        },
        { it.name }, { config.insertMenu(caller.tenantId, it) }, { config.updateMenu(caller.tenantId, it) },
    )

    suspend fun schedules(caller: Caller) = gate.allow(caller, Permission.TELEPHONY_READ) { config.schedules(caller.tenantId) }

    suspend fun saveSchedule(caller: Caller, id: UUID?, plan: SchedulePlan, version: Long): Configured<SchedulePlan> = save(
        caller, ConfigKind.SCHEDULE, id, version, { config.schedules(caller.tenantId) },
        {
            val checked = plan.checked()
            if (!checked.active && config.numbers(caller.tenantId).any { it.plan.active && it.plan.scheduleId == id }) throw ConflictException("Hay números activos con este horario.")
            checked
        },
        { it.name }, { config.insertSchedule(caller.tenantId, it) }, { config.updateSchedule(caller.tenantId, it) },
    )

    suspend fun audios(caller: Caller): List<Audio> = gate.allow(caller, Permission.TELEPHONY_READ) { config.audios(caller.tenantId) }

    suspend fun addAudio(caller: Caller, name: String, content: ByteArray): Audio = gate.allow(caller, Permission.TELEPHONY_MANAGE) { actor ->
        if (!store.ready) throw ConflictException("El servidor no tiene la carpeta que comparte con el nodo de voz. Falta configurarla.")
        val audio = Audio(UUID.randomUUID(), requiredText(name, "Nombre", 80), wavSeconds(content), actor.email, clock.instant())
        config.lock(caller.tenantId)
        val others = config.audios(caller.tenantId)
        if (others.size >= MAX_AUDIOS) throw ConflictException("El espacio admite hasta $MAX_AUDIOS audios.")
        if (others.any { it.name.equals(audio.name, ignoreCase = true) }) throw ConflictException("Ya hay un audio con ese nombre.")
        config.insertAudio(caller.tenantId, audio, content)
        record(caller, actor, "telephony_audio.created", "telephony_audio", audio.id, after = mapOf("name" to audio.name, "seconds" to audio.seconds))
        audio
    }

    /** Crea el audio a partir de un texto. Antes de pagar por la voz se comprueba el permiso. */
    suspend fun speak(caller: Caller, name: String, text: String): Audio {
        gate.allow(caller, Permission.TELEPHONY_MANAGE) { }
        if (!speech.ready) throw ConflictException("Falta configurar el servicio de voz sintética. Mientras tanto, sube el audio grabado.")
        return addAudio(caller, requiredText(name, "Nombre", 80), speech.speak(requiredText(text, "Texto", 2000)))
    }

    /** Qué eligió la gente en cada menú en los últimos [days] días. */
    suspend fun menuReport(caller: Caller, days: Int): List<MenuReport> = gate.allow(caller, Permission.TELEPHONY_READ) {
        if (days !in 1..366) throw InvalidInputException("El periodo va de 1 a 366 días.")
        val now = clock.instant()
        val names = config.menus(caller.tenantId).associate { it.id to it.plan.name }
        calls.choices(caller.tenantId, now - Duration.ofDays(days.toLong()), now).map { it.copy(name = names.getValue(it.menuId)) }.sortedByDescending { it.entries + it.hungUp }
    }

    suspend fun audio(caller: Caller, id: UUID): ByteArray = gate.allow(caller, Permission.TELEPHONY_READ) { config.audioContent(caller.tenantId, id) ?: throw NotFoundException("No existe ese audio.") }

    private suspend fun requireAudio(tenantId: UUID, id: UUID) { if (config.audios(tenantId).none { it.id == id }) throw InvalidInputException("No existe ese audio.") }

    // ---- estado ----
    suspend fun versions(caller: Caller, kind: ConfigKind, id: UUID): List<ConfigVersion> =
        gate.allow(caller, Permission.TELEPHONY_READ) { config.versions(caller.tenantId, kind, id).ifEmpty { throw NotFoundException("No existe esa configuración.") } }

    suspend fun overview(caller: Caller, days: Int): TelephonyOverview = gate.allow(caller, Permission.TELEPHONY_READ) {
        if (days !in 1..90) throw InvalidInputException("El periodo va de 1 a 90 días.")
        val now = clock.instant()
        val carriers = config.carriers(caller.tenantId).associate { it.id to it.plan.name }
        val trunks = config.trunks(caller.tenantId)
        val names = trunks.associate { it.id to it.plan.name }
        val health = calls.health(caller.tenantId).groupBy { it.trunkId }
        val open = calls.openByTrunk(caller.tenantId)
        val totals = calls.totals(caller.tenantId, now - Duration.ofDays(days.toLong())).associateBy { it.trunkId }
        val nodes = switch.nodes()
        TelephonyOverview(
            now, box.ready && nodes.isNotEmpty(), nodes,
            trunks.map { t -> TrunkStatus(t.id, t.plan.name, carriers.getValue(t.plan.carrierId), t.plan.active, health[t.id].orEmpty(), open[t.id] ?: 0, t.plan.maxCalls, totals[t.id]) },
            calls.healthLog(caller.tenantId, 50).map { TrunkChange(names.getValue(it.trunkId), it.node, it.up, it.since) },
        )
    }

    suspend fun attempts(caller: Caller, trunkId: UUID?, failures: Boolean, limit: Int): List<AttemptView> =
        gate.allow(caller, Permission.TELEPHONY_READ) { calls.attempts(caller.tenantId, trunkId, failures, limit.coerceIn(1, 200)) }

    // ---- interno ----
    private suspend fun <P : Any> save(
        caller: Caller, kind: ConfigKind, id: UUID?, version: Long, all: suspend () -> List<Configured<P>>, check: suspend (P?) -> P, name: (P) -> String, insert: suspend (Configured<P>) -> Unit,
        update: suspend (Configured<P>) -> Boolean,
    ): Configured<P> = gate.allow(caller, Permission.TELEPHONY_MANAGE) { actor -> store(caller, actor, kind, id, version, all, check, name, insert, update) }

    private suspend fun <P : Any> store(
        caller: Caller, actor: Actor, kind: ConfigKind, id: UUID?, version: Long, all: suspend () -> List<Configured<P>>, check: suspend (P?) -> P, name: (P) -> String, insert: suspend (Configured<P>) -> Unit,
        update: suspend (Configured<P>) -> Boolean,
    ): Configured<P> {
        config.lock(caller.tenantId)
        val before = id?.let { all().find { c -> c.id == it } ?: throw NotFoundException("No existe esa configuración.") }
        val plan = check(before?.plan)
        val saved = Configured(id ?: UUID.randomUUID(), plan, if (before == null) 1 else version + 1)
        if (before == null) insert(saved) else if (!update(saved.copy(version = version))) throw staleVersion()
        config.appendVersion(caller.tenantId, kind, saved.id, saved.version, plan, actor.email, clock.instant())
        val type = "telephony_${kind.name.lowercase()}"
        record(caller, actor, "$type.${if (before == null) "created" else "updated"}", type, saved.id, before?.let { mapOf("version" to it.version) }, mapOf("name" to name(plan), "version" to saved.version))
        return saved
    }

    private suspend fun record(caller: Caller, actor: Actor, action: String, type: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, type, id.toString(), before, after))

    private companion object { const val MAX_AUDIOS = 200 }
}
