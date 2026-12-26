package org.stuvvion.cx.backoffice.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.stuvvion.cx.backoffice.api.BankOperations
import org.stuvvion.cx.backoffice.api.Milestone
import org.stuvvion.cx.backoffice.api.Reported
import org.stuvvion.cx.backoffice.api.ReportedOperation
import org.stuvvion.cx.backoffice.domain.BankOperation
import org.stuvvion.cx.backoffice.domain.BankStatus
import org.stuvvion.cx.backoffice.domain.ExceptionKind
import org.stuvvion.cx.backoffice.domain.OperationEvent
import org.stuvvion.cx.backoffice.domain.OperationException
import org.stuvvion.cx.backoffice.domain.OperationStatus
import org.stuvvion.cx.backoffice.domain.Proposal
import org.stuvvion.cx.backoffice.domain.Verdict
import org.stuvvion.cx.backoffice.domain.bankAmount
import org.stuvvion.cx.backoffice.domain.judge
import org.stuvvion.cx.backoffice.domain.statusCode
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.customer.api.CustomerKind
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.api.ImportedCustomer
import org.stuvvion.cx.events.api.DomainEvent
import org.stuvvion.cx.events.api.EventConsumer
import org.stuvvion.cx.growth.api.SaleRef
import org.stuvvion.cx.growth.api.Sales
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.locks.api.LockKind
import org.stuvvion.cx.locks.api.LockTarget
import org.stuvvion.cx.locks.api.Lockable
import org.stuvvion.cx.locks.api.Locks
import org.stuvvion.cx.locks.api.lockId
import org.stuvvion.cx.locks.api.requireToLock
import org.stuvvion.cx.operations.api.NewTask
import org.stuvvion.cx.operations.api.Priority
import org.stuvvion.cx.operations.api.Tasks
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.CxException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

const val OPERATION = "bank_operation"

/** De un cambio a varios registros: cuántos se hicieron y cuáles no, con el motivo. */
data class BulkResult(val done: Int, val failures: List<BulkFailure>)
data class BulkFailure(val id: UUID, val message: String)

/** Operaciones de los bancos: qué dicen los archivos, qué se acepta de ello y qué tiene que decidir una persona. */
class OperationService(
    private val operations: OperationRepository, private val statuses: StatusRepository, private val deliveries: DeliveryRepository, private val sales: Sales, private val customers: Customers, private val tasks: Tasks,
    private val institutions: Institutions, private val region: RegionalPolicy, private val locks: Locks, private val gate: AccessGate, private val journal: BackofficeJournal, private val tx: TenantTransaction, private val clock: Clock,
) : BankOperations, EventConsumer, LockTarget {
    // ---- consulta ----
    suspend fun page(caller: Caller, filter: OperationFilter, customerId: UUID?, after: UUID?, limit: Int): List<OperationView> = viewing(caller) { _, reach ->
        val full = filter.copy(search = optionalText(filter.search, "Búsqueda", 200), customers = customerId?.let { customers.family(caller.tenantId, it) })
        operations.page(caller.tenantId, reach, full, after, limit.coerceIn(1, 200)).map { it.shownTo(reach) }
    }

    suspend fun detail(caller: Caller, id: UUID): OperationDetail = viewing(caller) { _, reach -> detail(caller, reach, id) }

    suspend fun summary(caller: Caller): BackofficeSummary = gate.allowAny(caller, Reach.STAFF) { actor -> operations.summary(caller.tenantId, institutions.scope(caller, actor), today()) }

    suspend fun exceptions(caller: Caller): List<ExceptionView> = gate.allowAny(caller, Reach.STAFF) { actor -> operations.exceptions(caller.tenantId, institutions.scope(caller, actor), 200) }

    /** Colas a las que se puede enviar una tarea. */
    suspend fun queues(caller: Caller): Map<UUID, String> = gate.allowAny(caller, setOf(Permission.BACKOFFICE_OPERATE, Permission.CASES_WORK)) { tasks.queues(caller.tenantId) }

    // ---- lo que llega en los archivos ----
    override suspend fun report(caller: Caller, actor: Actor, operation: ReportedOperation): Reported {
        val r = operation.copy(
            reference = requiredText(operation.reference, "Número de operación", 200), status = optionalText(operation.status, "Estado", 120), reason = optionalText(operation.reason, "Motivo", 300),
            product = optionalText(operation.product, "Producto", 160), amount = operation.amount?.let(::bankAmount),
        )
        val day = r.receivedAt.atZone(zone()).toLocalDate()
        val source = Source(caller.tenantId, actor.email, caller.correlationId, r.batchId, r.row)
        val existing = operations.lock(caller.tenantId, r.institutionId, r.reference)
        if (existing == null) {
            val sale = freeSale(caller.tenantId, r, null)
            val fresh = BankOperation(
                UUID.randomUUID(), r.institutionId, r.reference, r.product, r.amount, null, null, null, null, null, null, null, null, null, r.data, day, clock.instant(), 1,
            )
            if (operations.insert(caller.tenantId, fresh)) {
                note(source, fresh, day, "Llegó por primera vez")
                val owned = own(caller, actor, source, fresh, r, sale, day)
                journal.publish(caller.tenantId, "BankOperationReported", owned, source.by, source.correlation, listOfNotNull("operación recibida del banco", r.product).joinToString(". "), mapOf("bankStatus" to r.status))
                operations.update(caller.tenantId, status(source, owned, r, day), clock.instant())
                return Reported.NEW
            }
        }
        val before = existing ?: operations.lock(caller.tenantId, r.institutionId, r.reference)!!
        var after = before
        if (before.saleId == null) freeSale(caller.tenantId, r, before.rejectedSaleId)?.let { after = own(caller, actor, source, after, r, it, day) }
        // Los archivos siguientes también pueden decir de quién es.
        if (after.customerId == null) after = own(caller, actor, source, after, r, null, day)
        after = status(source, facts(source, after, r, day), r, day)
        if (after == before) return Reported.SAME
        operations.update(caller.tenantId, after, clock.instant())
        return Reported.CHANGED
    }

    /** La venta de esa referencia, si está libre y nadie separó antes la operación de ella. */
    private suspend fun freeSale(tenantId: UUID, r: ReportedOperation, rejected: UUID?): SaleRef? =
        sales.byReference(tenantId, r.institutionId, r.reference)?.takeUnless { it.id == rejected || operations.saleTaken(tenantId, it.id) }

    /** De quién es: de la venta con ese número de operación o, si no hay, de la persona que trae el archivo. El documento nunca decide de qué operación se trata. */
    private suspend fun own(caller: Caller, actor: Actor, source: Source, operation: BankOperation, r: ReportedOperation, sale: SaleRef?, day: LocalDate): BankOperation {
        if (sale != null) return link(source, operation, sale, r.document?.let { customers.byDocument(caller.tenantId, r.institutionId, it)?.id } ?: operation.customerId, day)
        if (r.document == null || r.customerName == null) return operation
        val person = customers.import(caller, actor, ImportedCustomer(r.institutionId, CustomerKind.PERSON, r.customerName, r.document, null, null, emptyList(), null))
        return operation.copy(customerId = person.customerId)
    }

    private suspend fun link(source: Source, operation: BankOperation, sale: SaleRef, reported: UUID?, day: LocalDate): BankOperation {
        val linked = operation.copy(saleId = sale.id, customerId = sale.customerId, rejectedSaleId = null)
        note(source, linked, day, "Se unió a la venta de ${sale.product}")
        if (reported != null && reported !in customers.family(source.tenantId, sale.customerId)) {
            val name = customers.find(source.tenantId, reported)?.name
            raise(source, linked, ExceptionKind.OTHER_CUSTOMER, "El documento que envió el banco es de $name, no de quien compró", Proposal(customerId = reported))
        }
        return linked
    }

    /** Un dato nuevo se añade; un producto o un monto distinto lo decide una persona. */
    private suspend fun facts(source: Source, operation: BankOperation, r: ReportedOperation, day: LocalDate): BankOperation {
        val product = r.product?.takeIf { operation.product != null && !it.equals(operation.product, ignoreCase = true) }
        val amount = r.amount?.takeIf { operation.amount != null && it.compareTo(operation.amount) != 0 }
        if (product != null || amount != null) {
            val changes = listOfNotNull(product?.let { "el producto «${operation.product}» pasó a «$it»" }, amount?.let { "el monto ${operation.amount!!.toPlainString()} pasó a ${it.toPlainString()}" })
            raise(source, operation, ExceptionKind.DATA_CHANGED, "Según el banco, ${changes.joinToString(" y ")}", Proposal(product = product, amount = amount))
        }
        val changed = r.data.filter { (k, v) -> operation.data[k] != v }.keys
        val after = operation.copy(product = operation.product ?: r.product, amount = operation.amount ?: r.amount, data = operation.data + r.data)
        if (after != operation) note(source, operation, day, "El banco actualizó datos" + if (changed.isEmpty()) "" else ": ${changed.sorted().joinToString()}")
        return after
    }

    // ---- estados ----
    /** Lo que dice el banco se anota siempre tal cual; solo cambia el estado si se sabe a qué equivale y las reglas lo permiten. */
    private suspend fun status(source: Source, operation: BankOperation, r: ReportedOperation, day: LocalDate): BankOperation {
        val text = r.status ?: return operation
        val on = r.statusOn ?: day
        // Los archivos repiten el estado de las operaciones que no cambiaron.
        if (operation.bankText != null && statusCode(operation.bankText) == statusCode(text)) return operation
        if (operation.bankOn != null && on < operation.bankOn) {
            append(source, operation, OperationEvent(text, null, false, on, "Llegó tarde: ya había un estado del ${operation.bankOn}", source.batchId, source.row, clock.instant(), source.by))
            return operation
        }
        val known = recognize(source, operation, text)
        if (known.statusId == null) {
            append(source, operation, OperationEvent(text, null, false, on, "Falta decir a qué equivale este estado", source.batchId, source.row, clock.instant(), source.by))
            return operation.copy(bankText = text, bankOn = on, waitingId = known.id)
        }
        return decide(source, operation, text, on, known.statusId, r.reason)
    }

    private suspend fun recognize(source: Source, operation: BankOperation, text: String): BankStatus {
        val code = statusCode(text)
        statuses.bankStatus(source.tenantId, operation.institutionId, code)?.let { return it }
        val unknown = BankStatus(UUID.randomUUID(), operation.institutionId, code, text, null, null, null, null, null, null, clock.instant(), 1)
        if (!statuses.insert(source.tenantId, unknown)) return statuses.bankStatus(source.tenantId, operation.institutionId, code)!!
        journal.publish(source.tenantId, "BankStatusUnknown", unknown.id, operation.institutionId, null, source.by, source.correlation, text, mapOf("bankStatus" to text))
        return unknown
    }

    private suspend fun decide(source: Source, operation: BankOperation, text: String, on: LocalDate, statusId: UUID, reason: String?): BankOperation {
        val all = statuses.all(source.tenantId)
        val from = all.find { it.id == operation.statusId }
        val to = all.first { it.id == statusId }
        val heard = operation.copy(bankText = text, bankOn = on, waitingId = null)
        return when (judge(from, operation.bankOn, to, on)) {
            Verdict.NOT_ALLOWED -> {
                val why = "De «${from!!.plan.name}» no se puede pasar a «${to.plan.name}»"
                append(source, operation, OperationEvent(text, to.id, false, on, why, source.batchId, source.row, clock.instant(), source.by))
                raise(source, operation, ExceptionKind.UNEXPECTED_STATUS, why, Proposal(statusId = to.id, on = on))
                heard
            }
            Verdict.SAME -> heard.copy(statusOn = on).also { append(source, operation, OperationEvent(text, to.id, true, on, "Sigue en «${to.plan.name}»", source.batchId, source.row, clock.instant(), source.by, milestone = to.plan.milestone)) }
            Verdict.ACCEPTED -> accept(source, heard, from, to, on, listOfNotNull("Pasó a «${to.plan.name}»", reason).joinToString(". "), reason)
            Verdict.LATE -> error("ya se comprobó la fecha")
        }
    }

    private suspend fun accept(source: Source, operation: BankOperation, from: OperationStatus?, to: OperationStatus, on: LocalDate, text: String, reason: String?): BankOperation {
        append(source, operation, OperationEvent(operation.bankText, to.id, true, on, text, source.batchId, source.row, clock.instant(), source.by, milestone = to.plan.milestone))
        var after = operation.copy(statusId = to.id, statusOn = on)
        journal.publish(
            source.tenantId, "OperationStatusChanged", after, source.by, source.correlation, text,
            mapOf("bankStatus" to operation.bankText, "previous" to from?.plan?.name, "status" to to.plan.name, "milestone" to to.plan.milestone.name, "commercial" to to.plan.commercial.name, "reason" to reason),
        )
        if (to.plan.milestone == Milestone.DELIVERED) after = delivered(source.tenantId, after, on, source.by, source.correlation)
        if (to.plan.milestone == Milestone.ACTIVATED && after.activatedOn == null) {
            after = after.copy(activatedOn = on)
            journal.publish(source.tenantId, "ProductActivated", after, source.by, source.correlation, "producto activado")
        }
        return after
    }

    /** Solo la primera vez que se sabe, lo diga el banco o quien la entregó. */
    internal suspend fun delivered(tenantId: UUID, operation: BankOperation, on: LocalDate, by: String, correlation: String): BankOperation {
        if (operation.deliveredOn != null) return operation
        val after = operation.copy(deliveredOn = on)
        journal.publish(tenantId, "ProductDelivered", after, by, correlation, "producto entregado")
        return after
    }

    /** Aplica a las operaciones que esperaban las equivalencias ya decididas. Cada grupo en su transacción: el fallo de un espacio no detiene a los demás. */
    suspend fun drain() {
        var failure: Exception? = null
        for (tenant in operations.tenantsWithDecided()) try {
            var rounds = 0
            while (rounds++ < MAX_ROUNDS && tx.inTenant(tenant) { applyDecided(tenant) } == BATCH) Unit
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
        }
        failure?.let { throw it }
    }

    private suspend fun applyDecided(tenantId: UUID): Int {
        val waiting = operations.lockDecided(tenantId, BATCH)
        for ((operation, bank) in waiting) {
            val source = Source(tenantId, bank.decidedEmail!!, "equivalencia-${bank.id}", null, null)
            operations.update(tenantId, decide(source, operation, operation.bankText!!, operation.bankOn!!, bank.statusId!!, null), clock.instant())
        }
        return waiting.size
    }

    // ---- ventas ----
    override val name = "backoffice.sales"
    override val types = setOf("SaleRegistered")

    /** La venta puede registrarse después de que el banco envió su archivo. */
    override suspend fun handle(event: DomainEvent) {
        val sale = sales.find(event.tenantId, event.entityId) ?: return
        val operation = operations.lock(event.tenantId, sale.institutionId, sale.reference ?: return)?.takeIf { it.saleId == null && it.rejectedSaleId != sale.id } ?: return
        if (operations.saleTaken(event.tenantId, sale.id)) return
        operations.update(event.tenantId, link(Source(event.tenantId, event.actorEmail, event.correlationId, null, null), operation, sale, operation.customerId, today()), clock.instant())
    }

    /** Une a mano una operación con una venta que se registró sin su número, o con otro. */
    suspend fun linkSale(caller: Caller, id: UUID, saleId: UUID, version: Long): OperationDetail = operating(caller, id) { actor, operation ->
        if (operation.version != version) throw staleVersion()
        if (operation.saleId != null) throw ConflictException("La operación ya está unida a una venta.")
        val sale = sales.find(caller.tenantId, saleId)?.takeIf { it.institutionId == operation.institutionId } ?: throw InvalidInputException("No existe esa venta en la misma institución.")
        if (operations.saleTaken(caller.tenantId, saleId)) throw ConflictException("Esa venta ya está unida a otra operación.")
        journal.record(caller, actor, "bank_operation.sale_linked", OPERATION, id, null, mapOf("saleId" to saleId))
        link(Source(caller, actor), operation, sale, operation.customerId, today())
    }

    /** Deshace una unión equivocada. La operación vuelve a ser de quien dijo el banco, si lo dijo, y sus archivos no la unen otra vez a esa venta. */
    suspend fun separateSale(caller: Caller, id: UUID, reason: String, version: Long): OperationDetail = operating(caller, id) { actor, operation ->
        if (operation.version != version) throw staleVersion()
        val saleId = operation.saleId ?: throw ConflictException("La operación no está unida a ninguna venta.")
        val why = requiredText(reason, "Motivo", 300)
        val now = clock.instant()
        val other = operations.lastException(caller.tenantId, id, ExceptionKind.OTHER_CUSTOMER)
        if (other != null && other.closedAt == null) operations.update(caller.tenantId, other.copy(accepted = true, note = why, closedAt = now, closedBy = actor.email))
        val after = operation.copy(saleId = null, customerId = other?.proposal?.customerId, rejectedSaleId = saleId)
        note(Source(caller, actor), after, today(), "Se separó de la venta. Motivo: $why")
        journal.record(caller, actor, "bank_operation.sale_separated", OPERATION, id, mapOf("saleId" to saleId, "customerId" to operation.customerId), mapOf("customerId" to after.customerId, "reason" to why))
        after
    }

    // ---- varias a la vez ----
    /** Una tarea por cada operación. Cada una se guarda por su cuenta: el error de una no detiene a las demás. */
    suspend fun createTasks(caller: Caller, ids: Set<UUID>, queueId: UUID, title: String, detail: String?, priority: Priority): BulkResult = each(ids) { createTask(caller, it, queueId, title, detail, priority) }

    suspend fun resolveAll(caller: Caller, exceptionIds: Set<UUID>, accept: Boolean, note: String): BulkResult = each(exceptionIds) { resolve(caller, it, accept, note) }

    private suspend fun each(ids: Set<UUID>, action: suspend (UUID) -> Unit): BulkResult {
        if (ids.size !in 1..MAX_BULK) throw InvalidInputException("Elige entre 1 y $MAX_BULK.")
        val failures = ids.mapNotNull { id -> try { action(id); null } catch (e: ForbiddenOperationException) { throw e } catch (e: CxException) { BulkFailure(id, e.message.orEmpty()) } }
        return BulkResult(ids.size - failures.size, failures)
    }

    // ---- excepciones ----
    private suspend fun raise(source: Source, operation: BankOperation, kind: ExceptionKind, detail: String, proposal: Proposal) {
        val last = operations.lastException(source.tenantId, operation.id, kind)
        // El banco repite lo mismo en cada archivo: lo que una persona ya decidió no se vuelve a preguntar.
        if (last?.proposal == proposal) return
        if (last != null && last.closedAt == null) return operations.update(source.tenantId, last.copy(detail = detail, proposal = proposal))
        operations.insert(source.tenantId, OperationException(UUID.randomUUID(), operation.id, kind, detail, proposal, clock.instant()))
        journal.publish(source.tenantId, "OperationExceptionOpened", operation, source.by, source.correlation, detail, mapOf("kind" to kind.name, "problem" to detail))
    }

    /** [accept] = aplicar lo que dice el banco; si no, la operación se queda como estaba. */
    suspend fun resolve(caller: Caller, exceptionId: UUID, accept: Boolean, note: String): OperationDetail = gate.allow(caller, Permission.BACKOFFICE_OPERATE) { actor ->
        val operationId = operations.exception(caller.tenantId, exceptionId)?.operationId ?: throw NotFoundException("No existe esa excepción.")
        operating(caller, actor, operationId) { operation ->
            val exception = operations.exception(caller.tenantId, exceptionId)!!
            if (exception.closedAt != null) throw ConflictException("La excepción ya está resuelta.")
            val why = requiredText(note, "Motivo", 300)
            val source = Source(caller, actor)
            operations.update(caller.tenantId, exception.copy(accepted = accept, note = why, closedAt = clock.instant(), closedBy = actor.email))
            journal.record(caller, actor, if (accept) "operation_exception.accepted" else "operation_exception.dismissed", OPERATION, operationId, mapOf("kind" to exception.kind.name, "detail" to exception.detail), mapOf("note" to why))
            if (accept) apply(source, operation, exception, why) else operation.also { note(source, it, today(), "Se mantuvo como estaba. ${exception.detail}. Motivo: $why") }
        }
    }

    private suspend fun apply(source: Source, operation: BankOperation, exception: OperationException, why: String): BankOperation {
        val p = exception.proposal
        return when (exception.kind) {
            ExceptionKind.UNEXPECTED_STATUS -> {
                if (operation.statusOn != null && p.on!! < operation.statusOn) throw ConflictException("Después llegó otro estado, del ${operation.statusOn}. Mantén el actual.")
                val all = statuses.all(source.tenantId)
                val to = all.first { it.id == p.statusId }
                accept(source, operation, all.find { it.id == operation.statusId }, to, p.on!!, "Se aceptó el paso a «${to.plan.name}». Motivo: $why", why)
            }
            ExceptionKind.DATA_CHANGED -> operation.copy(product = p.product ?: operation.product, amount = p.amount ?: operation.amount).also { note(source, it, today(), "Se aceptó el cambio. ${exception.detail}. Motivo: $why") }
            ExceptionKind.OTHER_CUSTOMER -> operation.copy(customerId = p.customerId).also { note(source, it, today(), "Se cambió de cliente. ${exception.detail}. Motivo: $why") }
        }
    }

    // ---- tareas ----
    suspend fun createTask(caller: Caller, id: UUID, queueId: UUID, title: String, detail: String?, priority: Priority): OperationDetail = operating(caller, id) { actor, operation ->
        tasks.open(caller.tenantId, NewTask(operation.institutionId, queueId, title, detail, priority, operation.customerId, OPERATION, id, null, actor.email, caller.correlationId))
        journal.record(caller, actor, "bank_operation.task_created", OPERATION, id, null, mapOf("queueId" to queueId))
        operation
    }

    // ---- interno ----
    /** Quién lo dice y de dónde sale. */
    private class Source(val tenantId: UUID, val by: String, val correlation: String, val batchId: UUID?, val row: Int?) {
        constructor(caller: Caller, actor: Actor) : this(caller.tenantId, actor.email, caller.correlationId, null, null)
    }

    private suspend fun append(source: Source, operation: BankOperation, event: OperationEvent) = operations.append(source.tenantId, operation.id, event)

    private suspend fun note(source: Source, operation: BankOperation, day: LocalDate, text: String) =
        append(source, operation, OperationEvent(null, null, true, day, text, source.batchId, source.row, clock.instant(), source.by))

    internal suspend fun operating(caller: Caller, id: UUID, change: suspend (Actor, BankOperation) -> BankOperation): OperationDetail =
        gate.allow(caller, Permission.BACKOFFICE_OPERATE) { actor -> operating(caller, actor, id) { change(actor, it) } }

    /** Dentro de una transacción ya autorizada: bloquea la operación, aplica el cambio y devuelve cómo quedó. */
    internal suspend fun operating(caller: Caller, actor: Actor, id: UUID, change: suspend (BankOperation) -> BankOperation): OperationDetail {
        val reach = Reach.of(actor, institutions.scope(caller, actor))
        locks.requireFree(caller, actor, lockType, id)
        val before = operations.lock(caller.tenantId, id)?.takeIf { reach.sees(it.institutionId) } ?: throw notFound()
        val after = change(before)
        if (after != before) operations.update(caller.tenantId, after, clock.instant())
        return detail(caller, reach, id)
    }

    override val lockKind get() = LockKind.OPERATION
    override val lockType get() = "bank_operation"
    override suspend fun lockable(caller: Caller, actor: Actor, id: String): Lockable {
        actor.requireToLock(Permission.BACKOFFICE_OPERATE)
        return (operations.find(caller.tenantId, lockId(id))?.operation?.takeIf { Reach.of(actor, institutions.scope(caller, actor)).sees(it.institutionId) } ?: throw notFound()).let { Lockable(it.id.toString(), it.reference) }
    }

    private suspend fun detail(caller: Caller, reach: Reach, id: UUID): OperationDetail {
        val view = operations.find(caller.tenantId, id)?.takeIf { reach.sees(it.operation.institutionId) } ?: throw notFound()
        return OperationDetail(
            view.shownTo(reach), operations.events(caller.tenantId, id).map { it.shownTo(reach) }, deliveries.of(caller.tenantId, id),
            if (reach.staff) operations.exceptionsOf(caller.tenantId, id) else emptyList(), if (reach.staff) tasks.about(caller.tenantId, id) else emptyList(),
        )
    }

    private suspend fun <T> viewing(caller: Caller, action: suspend (Actor, Reach) -> T): T =
        gate.allowAny(caller, Reach.STAFF + Permission.BANK_PORTAL) { actor -> action(actor, Reach.of(actor, institutions.scope(caller, actor))) }

    private suspend fun zone() = ZoneId.of(region.timezone())
    private suspend fun today() = clock.instant().atZone(zone()).toLocalDate()

    private companion object {
        const val BATCH = 100
        const val MAX_ROUNDS = 20
        const val MAX_BULK = 200
        fun notFound() = NotFoundException("No existe esa operación.")
        /** Al banco no se le dice quién del equipo hizo cada cosa ni qué hay por revisar. */
        fun OperationView.shownTo(reach: Reach) = if (reach.staff) this else copy(openExceptions = 0)
        fun EventView.shownTo(reach: Reach) = if (reach.staff) this else copy(event = event.copy(actor = ""))
    }
}
