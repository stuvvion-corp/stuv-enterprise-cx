package org.stuvvion.cx.ingestion.application

import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Directory
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.ingestion.domain.Issue
import org.stuvvion.cx.ingestion.domain.RowValidator
import org.stuvvion.cx.ingestion.domain.Template
import org.stuvvion.cx.ingestion.domain.TemplatePlan
import org.stuvvion.cx.ingestion.domain.TemplateStatus
import org.stuvvion.cx.ingestion.domain.TemplateVersion
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.requiredText
import org.stuvvion.cx.shared.domain.staleVersion

data class TestedRow(val number: Int, val values: Map<String, String?>, val issues: List<Issue>)
/** [problems] impide usar el archivo con la plantilla. Se prueban como mucho [TemplateService.TEST_ROWS] filas. */
data class TemplateTest(val problems: List<String>, val notices: List<String>, val total: Int, val valid: Int, val rejected: Int, val rows: List<TestedRow>)

/**
 * Plantillas por institución. Guardar crea siempre una versión nueva en borrador; solo rige la publicada, y la publica otra persona.
 * Cada lote recuerda con qué versión se leyó, así que una versión nueva no altera nada de lo ya procesado.
 */
class TemplateService(
    private val templates: TemplateRepository, private val files: FileTools, private val spool: Spool, private val institutions: Institutions, private val directory: Directory, private val gate: AccessGate,
    private val audit: AuditTrail, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<Template> = gate.allowAny(caller, READERS) { actor ->
        val view = DataView.of(actor, institutions.scope(caller, actor))
        templates.all(caller.tenantId).filter { view.sees(it.institutionId) && (view.own || (it.active && it.publishedVersion != null)) }
    }

    suspend fun versions(caller: Caller, id: UUID): List<TemplateVersion> = gate.allowAny(caller, STAFF) { actor -> visible(caller, actor, id); templates.versions(caller.tenantId, id) }

    suspend fun create(caller: Caller, institutionId: UUID?, name: String, plan: TemplatePlan): Template = gate.allow(caller, Permission.INGESTION_TEMPLATES) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val template = Template(UUID.randomUUID(), institutionId, requiredText(name, "Nombre", 80), true, null, 1)
        val checked = plan.checked()
        templates.insert(caller.tenantId, template)
        append(caller, actor, template, 1, checked, null)
        record(caller, actor, "import_template.created", template.id, after = mapOf("name" to template.name, "institutionId" to institutionId))
        template
    }

    /** Añade un borrador. La versión publicada sigue rigiendo hasta que se publique otra. */
    suspend fun draft(caller: Caller, id: UUID, plan: TemplatePlan): TemplateVersion = gate.allow(caller, Permission.INGESTION_TEMPLATES) { actor ->
        val template = visible(caller, actor, id, lock = true)
        val number = templates.versions(caller.tenantId, id).maxOf { it.number } + 1
        append(caller, actor, template, number, plan.checked(), null).also { record(caller, actor, "import_template.version_created", id, after = mapOf("name" to template.name, "version" to number)) }
    }

    suspend fun update(caller: Caller, id: UUID, name: String, active: Boolean, version: Long): Template = gate.allow(caller, Permission.INGESTION_TEMPLATES) { actor ->
        val before = visible(caller, actor, id, lock = true)
        val after = before.copy(name = requiredText(name, "Nombre", 80), active = active, version = version)
        if (!templates.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, "import_template.updated", id, mapOf("name" to before.name, "active" to before.active), mapOf("name" to after.name, "active" to active))
        after.copy(version = version + 1)
    }

    /** Aprobar publica. Quien escribió la versión no la aprueba, salvo que en el espacio nadie más pueda hacerlo. */
    suspend fun publish(caller: Caller, id: UUID, number: Int): Template = gate.allow(caller, Permission.INGESTION_APPROVE) { actor ->
        val template = visible(caller, actor, id, lock = true)
        val draft = drafted(caller, id, number)
        if (draft.createdBy == actor.memberId && directory.othersWith(caller.tenantId, Permission.INGESTION_APPROVE, actor.memberId) > 0) throw ForbiddenOperationException("Otra persona debe aprobar la versión que tú escribiste.")
        makeCurrent(caller, actor, template, number, "import_template.published")
    }

    suspend fun reject(caller: Caller, id: UUID, number: Int, note: String): TemplateVersion = gate.allow(caller, Permission.INGESTION_APPROVE) { actor ->
        visible(caller, actor, id, lock = true)
        val draft = drafted(caller, id, number)
        val reason = requiredText(note, "Motivo", 300)
        templates.decide(caller.tenantId, id, number, TemplateStatus.REJECTED, actor.memberId, actor.email, clock.instant(), reason)
        record(caller, actor, "import_template.rejected", id, after = mapOf("version" to number, "note" to reason))
        draft.copy(status = TemplateStatus.REJECTED, decidedBy = actor.memberId, decidedEmail = actor.email, decidedAt = clock.instant(), note = reason)
    }

    /** Vuelve a una versión que ya se aprobó en su día: crea otra con ese contenido y la publica. */
    suspend fun restore(caller: Caller, id: UUID, number: Int): Template = gate.allow(caller, Permission.INGESTION_APPROVE) { actor ->
        val template = visible(caller, actor, id, lock = true)
        val old = templates.version(caller.tenantId, id, number) ?: throw NotFoundException("No existe esa versión.")
        if (old.status != TemplateStatus.RETIRED) throw ConflictException("Solo se vuelve a una versión que estuvo publicada.")
        val next = templates.versions(caller.tenantId, id).maxOf { it.number } + 1
        append(caller, actor, template, next, old.plan.checked(), number)
        makeCurrent(caller, actor, template, next, "import_template.restored")
    }

    // ---- sin guardar nada ----
    /** Qué contiene un archivo y qué plantilla se podría empezar con él. */
    suspend fun inspect(caller: Caller, name: String, content: Flow<ByteArray>): Inspection {
        gate.allow(caller, Permission.INGESTION_TEMPLATES) { }
        return spool.receive(content) { file -> withContext(spool.files) { files.inspect(file.path, IntakeService.safeName(name)) } }
    }

    suspend fun test(caller: Caller, id: UUID, number: Int, name: String, content: Flow<ByteArray>): TemplateTest {
        val version = gate.allowAny(caller, setOf(Permission.INGESTION_TEMPLATES, Permission.INGESTION_APPROVE)) { actor ->
            visible(caller, actor, id)
            templates.version(caller.tenantId, id, number) ?: throw NotFoundException("No existe esa versión.")
        }
        return spool.receive(content) { file -> test(version.plan, name, file) }
    }

    private suspend fun test(plan: TemplatePlan, name: String, file: SpooledFile): TemplateTest = withContext(spool.files) {
        val kind = files.detect(file.path, IntakeService.safeName(name)).kind
        plan.mismatch(kind)?.let { return@withContext TemplateTest(listOf(it), emptyList(), 0, 0, 0, emptyList()) }
        val validator = RowValidator(plan)
        var problems = emptyList<String>()
        var notices = emptyList<String>()
        var valid = 0
        var total = 0
        val keys = HashSet<String>()
        val shown = ArrayList<TestedRow>()
        files.read(file.path, kind, plan.reading(), { headers -> if (plan.headerRow != null) { problems = validator.headerProblems(headers); notices = validator.headerNotices(headers) } }) { raw ->
            if (problems.isNotEmpty()) return@read false
            val row = validator.check(raw).unrepeated(keys)
            total++
            if (row.valid) valid++
            // Primero los errores: son lo que se busca al probar.
            if (shown.size < 50 || (!row.valid && shown.count { it.issues.isNotEmpty() } < 50)) shown += TestedRow(raw.number, row.values, row.issues)
            total < TEST_ROWS
        }
        TemplateTest(problems, notices, total, valid, total - valid, shown.sortedByDescending { it.issues.isNotEmpty() }.take(50))
    }

    // ---- interno ----
    private suspend fun append(caller: Caller, actor: Actor, template: Template, number: Int, plan: TemplatePlan, restoredFrom: Int?): TemplateVersion {
        val version = TemplateVersion(number, plan, TemplateStatus.DRAFT, restoredFrom, actor.memberId, actor.email, clock.instant())
        templates.append(caller.tenantId, template.id, version)
        return version
    }

    private suspend fun makeCurrent(caller: Caller, actor: Actor, template: Template, number: Int, action: String): Template {
        template.publishedVersion?.let { old ->
            val v = templates.version(caller.tenantId, template.id, old)!!
            templates.decide(caller.tenantId, template.id, old, TemplateStatus.RETIRED, v.decidedBy, v.decidedEmail, v.decidedAt, v.note)
        }
        templates.decide(caller.tenantId, template.id, number, TemplateStatus.PUBLISHED, actor.memberId, actor.email, clock.instant(), null)
        val after = template.copy(publishedVersion = number)
        if (!templates.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, action, template.id, mapOf("version" to template.publishedVersion), mapOf("name" to template.name, "version" to number))
        return after.copy(version = template.version + 1)
    }

    private suspend fun drafted(caller: Caller, id: UUID, number: Int): TemplateVersion {
        val version = templates.version(caller.tenantId, id, number) ?: throw NotFoundException("No existe esa versión.")
        if (version.status != TemplateStatus.DRAFT) throw ConflictException("Esa versión ya se decidió.")
        return version
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID, lock: Boolean = false): Template =
        templates.find(caller.tenantId, id, lock)?.takeIf { DataView.of(actor, institutions.scope(caller, actor)).sees(it.institutionId) } ?: throw NotFoundException("No existe esa plantilla.")

    private suspend fun record(caller: Caller, actor: Actor, action: String, id: UUID, before: Map<String, Any?>? = null, after: Map<String, Any?>? = null) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "import_template", id.toString(), before, after))

    companion object {
        const val TEST_ROWS = 2_000
        private val STAFF = setOf(Permission.INGESTION_READ, Permission.INGESTION_TEMPLATES, Permission.INGESTION_APPROVE, Permission.INGESTION_OPERATE, Permission.INGESTION_CHANNELS)
        private val READERS = STAFF + Permission.BANK_UPLOAD
    }
}

/** Por qué un archivo de tipo [kind] no se puede leer con esta plantilla. */
internal fun TemplatePlan.mismatch(kind: FileKind): String? {
    val sheet = kind == FileKind.XLSX || kind == FileKind.XLS
    val text = kind == FileKind.TEXT || kind == FileKind.JSON || kind == FileKind.XML
    return if ((format.spreadsheet && sheet) || (!format.spreadsheet && text)) null else "La plantilla espera ${if (format.spreadsheet) "una hoja de cálculo" else "un archivo de texto"} y llegó otra cosa."
}

/** La segunda fila con la misma clave se rechaza: no se adivina cuál vale. */
internal fun org.stuvvion.cx.ingestion.domain.CheckedRow.unrepeated(keys: MutableSet<String>) =
    if (!valid || key == null || keys.add(key)) this else copy(issues = listOf(Issue(null, REPEATED)))
internal const val REPEATED = "Ya hay otra fila en el archivo con el mismo identificador."
