package org.stuvvion.cx.contactcenter.adapter

import java.time.LocalDateTime
import java.util.UUID
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.contactcenter.application.CatalogService
import org.stuvvion.cx.contactcenter.application.Closing
import org.stuvvion.cx.contactcenter.application.ContactCampaignService
import org.stuvvion.cx.contactcenter.application.DeskService
import org.stuvvion.cx.contactcenter.application.InteractionFilter
import org.stuvvion.cx.contactcenter.application.SupervisionService
import org.stuvvion.cx.contactcenter.domain.AgentState
import org.stuvvion.cx.contactcenter.domain.CampaignPlan
import org.stuvvion.cx.contactcenter.domain.CampaignStatus
import org.stuvvion.cx.contactcenter.domain.ConfigKind
import org.stuvvion.cx.contactcenter.domain.ContactStatus
import org.stuvvion.cx.contactcenter.domain.DispositionPlan
import org.stuvvion.cx.contactcenter.domain.FormPlan
import org.stuvvion.cx.contactcenter.domain.InteractionStatus
import org.stuvvion.cx.contactcenter.domain.PausePlan
import org.stuvvion.cx.contactcenter.domain.QueuePlan
import org.stuvvion.cx.shared.adapter.served
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.telecom.api.MonitorMode
import reactor.core.publisher.Flux

data class SaveQueueRequest(val plan: QueuePlan, val version: Long)
data class SaveFormRequest(val plan: FormPlan, val version: Long)
data class SaveDispositionRequest(val plan: DispositionPlan, val version: Long)
data class SavePauseRequest(val plan: PausePlan, val version: Long)
data class SkillsRequest(val skills: Set<String>)
data class CreateContactCampaignRequest(val code: String, val institutionId: UUID? = null, val plan: CampaignPlan)
data class SaveCampaignRequest(val plan: CampaignPlan, val version: Long)
data class ContactCampaignStatusRequest(val status: CampaignStatus, val version: Long)
/** Un segmento o un archivo ya importado (`batchId`), no los dos. */
data class LoadRequest(val segmentId: UUID? = null, val batchId: UUID? = null, val priority: Int = 5)
data class IncomingCallRequest(val phone: String, val customerId: UUID? = null)

data class AgentStateRequest(val state: AgentState, val pauseId: UUID? = null)
data class RegisterCallRequest(val campaignId: UUID, val phone: String, val customerId: UUID? = null)
data class IdentifyRequest(val customerId: UUID)
data class ExplanationRequest(val reason: String)
data class CloseRequest(
    val dispositionId: UUID, val answers: Map<String, String> = emptyMap(), val notes: String? = null, val callbackAt: LocalDateTime? = null, val callbackMine: Boolean = false, val pauseId: UUID? = null, val reason: String? = null,
)
data class HoldRequest(val held: Boolean)
data class DigitsRequest(val digits: String)
data class PauseRecordingRequest(val paused: Boolean)
/** A la cola de una campaña o a una persona, una de las dos. */
data class TransferRequest(val campaignId: UUID? = null, val memberId: UUID? = null)
data class ConsultRequest(val memberId: UUID)
data class MonitorRequest(val mode: MonitorMode)
data class QueueRequest(val queueId: UUID)
data class ReviewRequest(val score: Int, val comment: String)

/** Configuración. Para restaurar una versión anterior se guarda de nuevo su `plan`. */
@RestController
@RequestMapping("/api/v1/contact-center")
class ContactCatalogController(private val catalog: CatalogService) {
    @GetMapping("/queues") suspend fun queues(caller: Caller) = catalog.queues(caller)
    @PostMapping("/queues") @ResponseStatus(HttpStatus.CREATED) suspend fun createQueue(caller: Caller, @RequestBody plan: QueuePlan) = catalog.createQueue(caller, plan)
    @PutMapping("/queues/{id}") suspend fun updateQueue(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveQueueRequest) = catalog.updateQueue(caller, id, b.plan, b.version)

    @GetMapping("/agents") suspend fun agents(caller: Caller) = catalog.agents(caller)
    @PutMapping("/agents/{id}/skills") suspend fun changeSkills(caller: Caller, @PathVariable id: UUID, @RequestBody b: SkillsRequest) = catalog.changeSkills(caller, id, b.skills)

    @GetMapping("/forms") suspend fun forms(caller: Caller) = catalog.forms(caller)
    @PostMapping("/forms") @ResponseStatus(HttpStatus.CREATED) suspend fun createForm(caller: Caller, @RequestBody plan: FormPlan) = catalog.createForm(caller, plan)
    @PutMapping("/forms/{id}") suspend fun updateForm(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveFormRequest) = catalog.updateForm(caller, id, b.plan, b.version)

    @GetMapping("/dispositions") suspend fun dispositions(caller: Caller) = catalog.dispositions(caller)
    @PostMapping("/dispositions") @ResponseStatus(HttpStatus.CREATED) suspend fun createDisposition(caller: Caller, @RequestBody plan: DispositionPlan) = catalog.createDisposition(caller, plan)
    @PutMapping("/dispositions/{id}") suspend fun updateDisposition(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveDispositionRequest) = catalog.updateDisposition(caller, id, b.plan, b.version)

    @GetMapping("/pauses") suspend fun pauses(caller: Caller) = catalog.pauses(caller)
    @PostMapping("/pauses") @ResponseStatus(HttpStatus.CREATED) suspend fun createPause(caller: Caller, @RequestBody plan: PausePlan) = catalog.createPause(caller, plan)
    @PutMapping("/pauses/{id}") suspend fun updatePause(caller: Caller, @PathVariable id: UUID, @RequestBody b: SavePauseRequest) = catalog.updatePause(caller, id, b.plan, b.version)

    @PostMapping("/suggested") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun createSuggested(caller: Caller) = catalog.createSuggested(caller)
    @GetMapping("/versions/{kind}/{id}") suspend fun versions(caller: Caller, @PathVariable kind: ConfigKind, @PathVariable id: UUID) = catalog.versions(caller, kind, id)
}

@RestController
@RequestMapping("/api/v1/contact-center/campaigns")
class ContactCampaignController(private val campaigns: ContactCampaignService) {
    @GetMapping suspend fun all(caller: Caller) = campaigns.all(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateContactCampaignRequest) = campaigns.create(caller, b.code, b.institutionId, b.plan)
    @PutMapping("/{id}") suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveCampaignRequest) = campaigns.update(caller, id, b.plan, b.version)
    @PostMapping("/{id}/status") suspend fun changeStatus(caller: Caller, @PathVariable id: UUID, @RequestBody b: ContactCampaignStatusRequest) = campaigns.changeStatus(caller, id, b.status, b.version)
    @GetMapping("/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = campaigns.versions(caller, id)

    /** Por fecha del próximo intento. Para seguir, repite con `after` = último `id` recibido. */
    @GetMapping("/{id}/contacts")
    suspend fun contacts(caller: Caller, @PathVariable id: UUID, @RequestParam status: ContactStatus?, @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int) =
        campaigns.contacts(caller, id, status, after, limit)

    @PostMapping("/{id}/contacts") suspend fun load(caller: Caller, @PathVariable id: UUID, @RequestBody b: LoadRequest) = campaigns.load(caller, id, b.segmentId, b.batchId, b.priority)
    @PostMapping("/{id}/waiting") @ResponseStatus(HttpStatus.CREATED) suspend fun enqueue(caller: Caller, @PathVariable id: UUID, @RequestBody b: IncomingCallRequest) = campaigns.enqueue(caller, id, b.phone, b.customerId)
}

/** Escritorio de quien atiende. Cada paso devuelve cómo queda el escritorio. */
@RestController
@RequestMapping("/api/v1/contact-center/desk")
class DeskController(private val desk: DeskService) {
    /** Se repite cada pocos segundos mientras el escritorio está abierto: mantiene la presencia y entrega trabajo. */
    @PostMapping("/sync") suspend fun sync(caller: Caller) = desk.sync(caller)
    @GetMapping("/options") suspend fun options(caller: Caller) = desk.options(caller)
    @GetMapping("/promises") suspend fun promises(caller: Caller) = desk.promises(caller)
    @GetMapping("/work") suspend fun work(caller: Caller) = desk.work(caller)
    @PutMapping("/state") suspend fun changeState(caller: Caller, @RequestBody b: AgentStateRequest) = desk.changeState(caller, b.state, b.pauseId)
    @PostMapping("/calls") suspend fun register(caller: Caller, @RequestBody b: RegisterCallRequest) = desk.register(caller, b.campaignId, b.phone, b.customerId)
    @PostMapping("/calls/{id}/start") suspend fun start(caller: Caller, @PathVariable id: UUID) = desk.start(caller, id)
    @PostMapping("/calls/{id}/skip") suspend fun skip(caller: Caller, @PathVariable id: UUID, @RequestBody b: ExplanationRequest) = desk.skip(caller, id, b.reason)
    @PostMapping("/calls/{id}/end") suspend fun end(caller: Caller, @PathVariable id: UUID) = desk.end(caller, id)
    @PutMapping("/calls/{id}/hold") suspend fun hold(caller: Caller, @PathVariable id: UUID, @RequestBody b: HoldRequest) = desk.hold(caller, id, b.held)
    @PostMapping("/calls/{id}/digits") suspend fun digits(caller: Caller, @PathVariable id: UUID, @RequestBody b: DigitsRequest) = desk.digits(caller, id, b.digits)
    @PutMapping("/calls/{id}/recording") suspend fun pauseRecording(caller: Caller, @PathVariable id: UUID, @RequestBody b: PauseRecordingRequest) = desk.pauseRecording(caller, id, b.paused)
    @PostMapping("/calls/{id}/transfer") suspend fun transfer(caller: Caller, @PathVariable id: UUID, @RequestBody b: TransferRequest) = when {
        (b.campaignId == null) == (b.memberId == null) -> throw InvalidInputException("Elige una campaña o una persona.")
        b.campaignId != null -> desk.transfer(caller, id, b.campaignId)
        else -> desk.transferTo(caller, id, b.memberId!!)
    }
    /** Con quién se puede hablar. */
    @GetMapping("/colleagues") suspend fun colleagues(caller: Caller) = desk.colleagues(caller)
    /** Sin cliente: una llamada entre compañeros. */
    @PostMapping("/colleague") suspend fun call(caller: Caller, @RequestBody b: ConsultRequest) = desk.consult(caller, null, b.memberId)
    @DeleteMapping("/colleague") suspend fun dismiss(caller: Caller) = desk.dismiss(caller)
    @PostMapping("/calls/{id}/consultation") suspend fun consult(caller: Caller, @PathVariable id: UUID, @RequestBody b: ConsultRequest) = desk.consult(caller, id, b.memberId)
    @PostMapping("/calls/{id}/conference") suspend fun conference(caller: Caller, @PathVariable id: UUID) = desk.conference(caller, id)
    @PutMapping("/calls/{id}/customer") suspend fun identify(caller: Caller, @PathVariable id: UUID, @RequestBody b: IdentifyRequest) = desk.identify(caller, id, b.customerId)
    @PostMapping("/calls/{id}/close")
    suspend fun close(caller: Caller, @PathVariable id: UUID, @RequestBody b: CloseRequest) = desk.close(caller, id, Closing(b.dispositionId, b.answers, b.notes, b.callbackAt, b.callbackMine, b.pauseId, b.reason))
}

@RestController
@RequestMapping("/api/v1/contact-center")
class SupervisionController(private val supervision: SupervisionService) {
    @GetMapping("/live") suspend fun live(caller: Caller) = supervision.live(caller)
    @GetMapping("/report") suspend fun report(caller: Caller, @RequestParam(defaultValue = "7") days: Int) = supervision.report(caller, days)
    @PostMapping("/agents/{id}/release") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun release(caller: Caller, @PathVariable id: UUID, @RequestBody b: ExplanationRequest) = supervision.release(caller, id, b.reason)

    @GetMapping("/interactions")
    suspend fun interactions(
        caller: Caller, @RequestParam status: InteractionStatus?, @RequestParam campaignId: UUID?, @RequestParam agentId: UUID?, @RequestParam dispositionId: UUID?, @RequestParam customerId: UUID?,
        @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = supervision.interactions(caller, InteractionFilter(status, campaignId, agentId, dispositionId), customerId, after, limit)

    @GetMapping("/interactions/{id}") suspend fun interaction(caller: Caller, @PathVariable id: UUID) = supervision.interaction(caller, id)
    @PutMapping("/interactions/{id}/queue") suspend fun moveToQueue(caller: Caller, @PathVariable id: UUID, @RequestBody b: QueueRequest) = supervision.moveToQueue(caller, id, b.queueId)
    @PostMapping("/interactions/{id}/abandonment") suspend fun abandon(caller: Caller, @PathVariable id: UUID) = supervision.abandon(caller, id)
    @PostMapping("/interactions/{id}/monitor") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun monitor(caller: Caller, @PathVariable id: UUID, @RequestBody b: MonitorRequest) = supervision.monitor(caller, id, b.mode)
    @DeleteMapping("/monitor") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun stopMonitoring(caller: Caller) = supervision.stopMonitoring(caller)
    @GetMapping("/interactions/{id}/recordings/{recordingId}")
    suspend fun recording(caller: Caller, @PathVariable id: UUID, @PathVariable recordingId: UUID, @RequestHeader headers: HttpHeaders): ResponseEntity<Flux<DataBuffer>> =
        supervision.recording(caller, id, recordingId).served(MediaType("audio", "wav"), headers)
    @PostMapping("/interactions/{id}/review") suspend fun review(caller: Caller, @PathVariable id: UUID, @RequestBody b: ReviewRequest) = supervision.review(caller, id, b.score, b.comment)
}
