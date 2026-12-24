package org.stuvvion.cx.growth.adapter

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.customer.api.ContactChannel
import org.stuvvion.cx.growth.application.ActivityService
import org.stuvvion.cx.growth.application.ActivitySubject
import org.stuvvion.cx.growth.application.CampaignPlan
import org.stuvvion.cx.growth.application.CampaignService
import org.stuvvion.cx.growth.application.Conversion
import org.stuvvion.cx.growth.application.LeadData
import org.stuvvion.cx.growth.application.LeadFilter
import org.stuvvion.cx.growth.application.LeadService
import org.stuvvion.cx.growth.application.SaleData
import org.stuvvion.cx.growth.application.SalesService
import org.stuvvion.cx.growth.application.SummaryService
import org.stuvvion.cx.growth.domain.ActivityType
import org.stuvvion.cx.growth.domain.CampaignChannel
import org.stuvvion.cx.growth.domain.CampaignStatus
import org.stuvvion.cx.growth.domain.LeadSource
import org.stuvvion.cx.growth.domain.LeadStatus
import org.stuvvion.cx.growth.domain.OpportunityStatus
import org.stuvvion.cx.shared.domain.Caller

data class CreateCampaignRequest(
    val code: String, val institutionId: UUID? = null, val name: String, val channel: CampaignChannel, val startsOn: LocalDate? = null, val endsOn: LocalDate? = null, val budget: BigDecimal = BigDecimal.ZERO,
)
data class UpdateCampaignRequest(val name: String, val channel: CampaignChannel, val startsOn: LocalDate? = null, val endsOn: LocalDate? = null, val budget: BigDecimal, val version: Long)
data class CampaignStatusRequest(val status: CampaignStatus, val version: Long)

data class CreateLeadRequest(
    val source: LeadSource, val campaignId: UUID? = null, val institutionId: UUID? = null, val name: String, val email: String? = null, val phone: String? = null, val company: String? = null,
    val interest: String? = null, val consentChannels: Set<ContactChannel> = emptySet(), val ownerId: UUID? = null,
)
data class UpdateLeadRequest(
    val name: String, val email: String? = null, val phone: String? = null, val company: String? = null, val interest: String? = null, val consentChannels: Set<ContactChannel> = emptySet(),
    val ownerId: UUID? = null, val version: Long,
)
data class LeadStatusRequest(val status: LeadStatus, val reason: String? = null, val version: Long)
data class DuplicateRequest(val originalId: UUID, val version: Long)
data class ConvertLeadRequest(val customerId: UUID? = null, val confirmedNew: Boolean = false, val opportunityName: String? = null, val amount: BigDecimal? = null, val version: Long)

data class CreateStageRequest(val name: String, val position: Int, val probability: Int)
data class UpdateStageRequest(val name: String, val position: Int, val probability: Int, val active: Boolean, val version: Long)
data class CreateOpportunityRequest(val customerId: UUID, val name: String, val amount: BigDecimal, val expectedClose: LocalDate? = null, val stageId: UUID? = null, val ownerId: UUID? = null)
data class UpdateOpportunityRequest(val name: String, val amount: BigDecimal, val expectedClose: LocalDate? = null, val stageId: UUID, val ownerId: UUID? = null, val version: Long)
data class WinRequest(val product: String, val amount: BigDecimal, val externalReference: String? = null, val version: Long)
data class ReasonRequest(val reason: String, val version: Long)
data class SaleRequest(val customerId: UUID, val product: String, val amount: BigDecimal, val externalReference: String? = null)

data class ActivityRequest(
    val leadId: UUID? = null, val opportunityId: UUID? = null, val customerId: UUID? = null, val type: ActivityType, val subject: String, val dueOn: LocalDate? = null, val ownerId: UUID? = null,
)
data class CompleteRequest(val outcome: String)

@RestController
@RequestMapping("/api/v1/campaigns")
class CampaignController(private val campaigns: CampaignService) {
    @GetMapping
    suspend fun all(caller: Caller) = campaigns.all(caller)

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody body: CreateCampaignRequest) =
        campaigns.create(caller, body.code, body.institutionId, CampaignPlan(body.name, body.channel, body.startsOn, body.endsOn, body.budget))

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody body: UpdateCampaignRequest) =
        campaigns.update(caller, id, CampaignPlan(body.name, body.channel, body.startsOn, body.endsOn, body.budget), body.version)

    @PostMapping("/{id}/status")
    suspend fun changeStatus(caller: Caller, @PathVariable id: UUID, @RequestBody body: CampaignStatusRequest) = campaigns.changeStatus(caller, id, body.status, body.version)
}

@RestController
@RequestMapping("/api/v1/leads")
class LeadController(private val leads: LeadService) {
    /** De más reciente a más antiguo. Para seguir, repite con `after` = último `id` recibido. */
    @GetMapping
    suspend fun page(
        caller: Caller, @RequestParam status: LeadStatus?, @RequestParam campaignId: UUID?, @RequestParam ownerId: UUID?, @RequestParam search: String?,
        @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = leads.page(caller, LeadFilter(status, campaignId, ownerId, search), after, limit)

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: CreateLeadRequest) =
        leads.create(caller, b.source, b.campaignId, b.institutionId, LeadData(b.name, b.email, b.phone, b.company, b.interest, b.consentChannels, b.ownerId))

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateLeadRequest) =
        leads.update(caller, id, LeadData(b.name, b.email, b.phone, b.company, b.interest, b.consentChannels, b.ownerId), b.version)

    @PostMapping("/{id}/status")
    suspend fun changeStatus(caller: Caller, @PathVariable id: UUID, @RequestBody body: LeadStatusRequest) = leads.changeStatus(caller, id, body.status, body.reason, body.version)

    @GetMapping("/{id}/history")
    suspend fun history(caller: Caller, @PathVariable id: UUID) = leads.history(caller, id)

    @GetMapping("/{id}/similar-customers")
    suspend fun similarCustomers(caller: Caller, @PathVariable id: UUID) = leads.similarCustomers(caller, id)

    @GetMapping("/{id}/similar-leads")
    suspend fun similarLeads(caller: Caller, @PathVariable id: UUID) = leads.similarLeads(caller, id)

    @PostMapping("/{id}/duplicate")
    suspend fun markDuplicate(caller: Caller, @PathVariable id: UUID, @RequestBody body: DuplicateRequest) = leads.markDuplicate(caller, id, body.originalId, body.version)

    @PostMapping("/{id}/conversion")
    suspend fun convert(caller: Caller, @PathVariable id: UUID, @RequestBody b: ConvertLeadRequest) =
        leads.convert(caller, id, Conversion(b.customerId, b.confirmedNew, b.opportunityName?.takeIf { it.isNotBlank() }, b.amount, b.version))
}

@RestController
@RequestMapping("/api/v1")
class SalesController(private val sales: SalesService) {
    @GetMapping("/pipeline-stages")
    suspend fun stages(caller: Caller) = sales.stages(caller)

    @PostMapping("/pipeline-stages") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createStage(caller: Caller, @RequestBody body: CreateStageRequest) = sales.createStage(caller, body.name, body.position, body.probability)

    @PostMapping("/pipeline-stages/suggested") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createSuggestedStages(caller: Caller) = sales.createSuggestedStages(caller)

    @PutMapping("/pipeline-stages/{id}")
    suspend fun updateStage(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateStageRequest) = sales.updateStage(caller, id, b.name, b.position, b.probability, b.active, b.version)

    @GetMapping("/opportunities")
    suspend fun opportunities(
        caller: Caller, @RequestParam status: OpportunityStatus?, @RequestParam stageId: UUID?, @RequestParam ownerId: UUID?, @RequestParam customerId: UUID?,
        @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = sales.opportunities(caller, status, stageId, ownerId, customerId, after, limit)

    @PostMapping("/opportunities") @ResponseStatus(HttpStatus.CREATED)
    suspend fun createOpportunity(caller: Caller, @RequestBody b: CreateOpportunityRequest) = sales.createOpportunity(caller, b.customerId, b.name, b.amount, b.expectedClose, b.stageId, b.ownerId)

    @PutMapping("/opportunities/{id}")
    suspend fun updateOpportunity(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateOpportunityRequest) =
        sales.updateOpportunity(caller, id, b.name, b.amount, b.expectedClose, b.stageId, b.ownerId, b.version)

    @GetMapping("/opportunities/{id}/history")
    suspend fun opportunityHistory(caller: Caller, @PathVariable id: UUID) = sales.opportunityHistory(caller, id)

    @PostMapping("/opportunities/{id}/win")
    suspend fun win(caller: Caller, @PathVariable id: UUID, @RequestBody b: WinRequest) = sales.win(caller, id, SaleData(b.product, b.amount, b.externalReference), b.version)

    @PostMapping("/opportunities/{id}/loss")
    suspend fun lose(caller: Caller, @PathVariable id: UUID, @RequestBody body: ReasonRequest) = sales.lose(caller, id, body.reason, body.version)

    @GetMapping("/sales")
    suspend fun sales(caller: Caller, @RequestParam customerId: UUID?, @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int) = sales.sales(caller, customerId, after, limit)

    @PostMapping("/sales") @ResponseStatus(HttpStatus.CREATED)
    suspend fun registerSale(caller: Caller, @RequestBody b: SaleRequest) = sales.registerSale(caller, b.customerId, SaleData(b.product, b.amount, b.externalReference))

    @PostMapping("/sales/{id}/cancellation")
    suspend fun cancelSale(caller: Caller, @PathVariable id: UUID, @RequestBody body: ReasonRequest) = sales.cancelSale(caller, id, body.reason, body.version)
}

@RestController
@RequestMapping("/api/v1")
class ActivityController(private val activities: ActivityService, private val summaries: SummaryService) {
    @GetMapping("/activities")
    suspend fun page(
        caller: Caller, @RequestParam(defaultValue = "false") mine: Boolean, @RequestParam leadId: UUID?, @RequestParam customerId: UUID?, @RequestParam open: Boolean?,
        @RequestParam after: UUID?, @RequestParam(defaultValue = "50") limit: Int,
    ) = activities.page(caller, mine, leadId, customerId, open, after, limit)

    @PostMapping("/activities") @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: ActivityRequest) = activities.create(caller, ActivitySubject(b.leadId, b.opportunityId, b.customerId), b.type, b.subject, b.dueOn, b.ownerId)

    @PostMapping("/activities/{id}/completion")
    suspend fun complete(caller: Caller, @PathVariable id: UUID, @RequestBody body: CompleteRequest) = activities.complete(caller, id, body.outcome)

    /** `days` limita leads, cierres y ventas a los últimos días; sin él, desde siempre. */
    @GetMapping("/growth/summary")
    suspend fun summary(caller: Caller, @RequestParam days: Int?) = summaries.summary(caller, days)
}
