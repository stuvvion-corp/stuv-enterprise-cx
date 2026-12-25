package org.stuvvion.cx.intelligence.adapter

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.intelligence.application.Analyst
import org.stuvvion.cx.intelligence.application.DashboardService
import org.stuvvion.cx.intelligence.application.FindingService
import org.stuvvion.cx.intelligence.application.Focus
import org.stuvvion.cx.intelligence.application.FollowUp
import org.stuvvion.cx.intelligence.application.LeadModelView
import org.stuvvion.cx.intelligence.application.PredictionService
import org.stuvvion.cx.intelligence.domain.Area
import org.stuvvion.cx.intelligence.domain.Evidence
import org.stuvvion.cx.intelligence.domain.Finding
import org.stuvvion.cx.intelligence.domain.FindingStatus
import org.stuvvion.cx.intelligence.domain.Kpi
import org.stuvvion.cx.intelligence.domain.Severity
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException

data class AcceptFindingRequest(val note: String? = null, val followUp: FollowUp? = null, val version: Long)
data class DismissFindingRequest(val reason: String, val version: Long)
data class FollowUpQueue(val id: UUID, val name: String)
data class FindingResponse(
    val id: UUID, val kind: String, val label: String, val area: Area, val institutionId: UUID?, val severity: Severity, val title: String, val detail: String, val advice: String, val method: String, val evidence: List<Evidence>, val subjectId: UUID?,
    val firstSeenAt: Instant, val lastSeenAt: Instant, val status: FindingStatus, val note: String?, val taskId: UUID?, val closedAt: Instant?, val closedBy: String?, val version: Long,
)
private fun Finding.response() = FindingResponse(
    id, seen.kind.name, seen.kind.label, seen.kind.area, seen.institutionId, seen.severity, seen.title, seen.detail, seen.advice, seen.method, seen.evidence, seen.subjectId, firstSeenAt, lastSeenAt, status, note, taskId, closedAt, closedBy, version,
)
/** [ready] = se está usando; si no, [verdict] dice por qué. */
data class LeadModelResponse(val number: Int, val institutionId: UUID?, val trainedAt: Instant, val samples: Int, val conversions: Int, val auc: Double?, val ready: Boolean, val verdict: String)
private fun LeadModelView.response() = LeadModelResponse(number, institutionId, trainedAt, training.samples, training.conversions, training.auc, training.model != null, training.verdict)

@RestController
@RequestMapping("/api/v1/intelligence")
class IntelligenceController(private val dashboards: DashboardService, private val findings: FindingService, private val predictions: PredictionService) {
    @GetMapping("/areas") suspend fun areas(caller: Caller) = dashboards.areas(caller)

    /** [area]: EXECUTIVE o una de las de /areas. */
    @GetMapping("/dashboards/{area}")
    suspend fun dashboard(
        caller: Caller, @PathVariable area: String, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?, @RequestParam(required = false) institutionId: UUID?, @RequestParam(defaultValue = "false") own: Boolean,
    ) = dashboards.dashboard(caller, area(area), from, to, Focus(institutionId, own))

    @GetMapping("/dashboards/{area}/report")
    suspend fun report(
        caller: Caller, @PathVariable area: String, @RequestParam(required = false) from: LocalDate?, @RequestParam(required = false) to: LocalDate?, @RequestParam(required = false) institutionId: UUID?, @RequestParam(defaultValue = "false") own: Boolean,
    ): ResponseEntity<ByteArray> = dashboards.report(caller, area(area), from, to, Focus(institutionId, own)).let { (name, content) ->
        ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM).header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString()).body(content.encodeToByteArray())
    }

    @GetMapping("/forecasts/{indicator}")
    suspend fun forecast(caller: Caller, @PathVariable indicator: String, @RequestParam(defaultValue = "28") days: Int, @RequestParam(required = false) institutionId: UUID?, @RequestParam(defaultValue = "false") own: Boolean) =
        dashboards.forecast(caller, Kpi.of(indicator), days, Focus(institutionId, own))

    @GetMapping("/staffing")
    suspend fun staffing(caller: Caller, @RequestParam queueId: UUID, @RequestParam(defaultValue = "8") weeks: Int, @RequestParam(defaultValue = "30") shrinkage: Int) = dashboards.staffing(caller, queueId, weeks, shrinkage)

    // ---- hallazgos ----
    @GetMapping("/findings")
    suspend fun findings(caller: Caller, @RequestParam(required = false) area: Area?, @RequestParam(required = false) status: FindingStatus?, @RequestParam(required = false) after: UUID?, @RequestParam(defaultValue = "50") limit: Int) =
        findings.page(caller, area, status, after, limit).map { it.response() }
    @GetMapping("/findings/{id}") suspend fun finding(caller: Caller, @PathVariable id: UUID) = findings.find(caller, id).response()
    @GetMapping("/findings/queues") suspend fun queues(caller: Caller) = findings.queues(caller).map { (id, name) -> FollowUpQueue(id, name) }.sortedBy { it.name.lowercase() }
    @PostMapping("/findings/{id}/acceptance") suspend fun accept(caller: Caller, @PathVariable id: UUID, @RequestBody b: AcceptFindingRequest) = findings.accept(caller, id, b.note, b.followUp, b.version).response()
    @PostMapping("/findings/{id}/dismissal") suspend fun dismiss(caller: Caller, @PathVariable id: UUID, @RequestBody b: DismissFindingRequest) = findings.dismiss(caller, id, b.reason, b.version).response()

    // ---- leads ----
    @GetMapping("/leads") suspend fun leads(caller: Caller, @RequestParam(defaultValue = "50") limit: Int) = predictions.ranked(caller, limit)
    @GetMapping("/leads/{id}") suspend fun lead(caller: Caller, @PathVariable id: UUID) = predictions.of(caller, id)
    @GetMapping("/lead-models") suspend fun models(caller: Caller) = predictions.models(caller).map { it.response() }

    private fun area(code: String): Area? = if (code == "EXECUTIVE") null else Area.entries.find { it.name == code } ?: throw InvalidInputException("No existe ese tablero.")
}

@Component
@RunsIn(ProcessRole.JOBS)
@ConditionalOnProperty("cx.intelligence.enabled")
class IntelligenceSchedule(private val analyst: Analyst) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(initialDelayString = "\${cx.intelligence.interval}", fixedDelayString = "\${cx.intelligence.interval}")
    suspend fun run() {
        try { analyst.run() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("intelligence step failed: {}", e.javaClass.name) }
    }
}
