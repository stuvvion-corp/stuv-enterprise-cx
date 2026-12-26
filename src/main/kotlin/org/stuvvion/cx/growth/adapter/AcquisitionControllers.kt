package org.stuvvion.cx.growth.adapter

import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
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
import org.stuvvion.cx.growth.application.AttributionBy
import org.stuvvion.cx.growth.application.AttributionModel
import org.stuvvion.cx.growth.application.AutomationService
import org.stuvvion.cx.growth.application.DomainService
import org.stuvvion.cx.growth.application.IdleLeads
import org.stuvvion.cx.growth.application.JourneyService
import org.stuvvion.cx.growth.application.LandingService
import org.stuvvion.cx.growth.application.PageResults
import org.stuvvion.cx.growth.domain.LandingPage
import org.stuvvion.cx.growth.domain.PageContent
import org.stuvvion.cx.growth.domain.PageImage
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.shared.adapter.ProcessRole
import org.stuvvion.cx.shared.adapter.RunsIn
import org.stuvvion.cx.shared.adapter.joined
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.FileType
import reactor.core.publisher.Flux

data class CreatePageRequest(val campaignId: UUID? = null, val institutionId: UUID? = null, val content: PageContent)
data class UpdatePageRequest(val content: PageContent, val version: Long)
data class PageStatusRequest(val status: PageStatus, val version: Long)

data class PageDomainRequest(val domainId: UUID? = null, val version: Long)
data class ArrangeImagesRequest(val images: List<PageImage>)
data class PreviewResponse(val url: String, val expiresInMinutes: Int)
data class AddDomainRequest(val host: String, val institutionId: UUID? = null)
data class DomainHomeRequest(val pageId: UUID? = null, val version: Long)

/** [url] es la dirección pública completa. */
data class PageResponse(val page: LandingPage, val url: String, val campaignName: String?, val results: PageResults, val images: List<PageImage>)

data class CreateRuleRequest(val institutionId: UUID? = null, val plan: RulePlan)
data class UpdateRuleRequest(val plan: RulePlan, val version: Long)

@RestController
@RequestMapping("/api/v1/landing-pages")
class LandingPageController(private val pages: LandingService) {
    @GetMapping
    suspend fun all(caller: Caller, request: ServerHttpRequest) = pages.all(caller).map { PageResponse(it.page, publicUrl(request, it.page.slug, it.host, it.home), it.campaignName, it.results, it.images) }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: CreatePageRequest) = pages.create(caller, b.campaignId, b.institutionId, b.content)

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdatePageRequest) = pages.update(caller, id, b.content, b.version)

    @PostMapping("/{id}/status")
    suspend fun changeStatus(caller: Caller, @PathVariable id: UUID, @RequestBody b: PageStatusRequest) = pages.changeStatus(caller, id, b.status, b.version)

    @PutMapping("/{id}/domain")
    suspend fun publishOn(caller: Caller, @PathVariable id: UUID, @RequestBody b: PageDomainRequest) = pages.publishOn(caller, id, b.domainId, b.version)

    /** Enlace para ver la página en el navegador sin publicarla. */
    @PostMapping("/{id}/preview")
    suspend fun preview(caller: Caller, @PathVariable id: UUID, request: ServerHttpRequest) = pages.preview(caller, id).let { (page, token) -> PreviewResponse("${publicUrl(request, page.slug)}?preview=$token", 60) }

    /** El cuerpo es la imagen tal cual, con su Content-Type. */
    @PostMapping("/{id}/images") @ResponseStatus(HttpStatus.CREATED)
    suspend fun addImage(caller: Caller, @PathVariable id: UUID, @RequestParam alt: String, @RequestHeader(HttpHeaders.CONTENT_TYPE) type: String, @RequestBody body: Flux<DataBuffer>) =
        pages.addImage(caller, id, alt, type, body.joined(FileType.MAX_BYTES))

    @PutMapping("/{id}/images")
    suspend fun arrangeImages(caller: Caller, @PathVariable id: UUID, @RequestBody b: ArrangeImagesRequest) = pages.arrangeImages(caller, id, b.images)

    @GetMapping("/{id}/images/{image}")
    suspend fun image(caller: Caller, @PathVariable id: UUID, @PathVariable image: UUID): ResponseEntity<ByteArray> =
        pages.image(caller, id, image).let { ResponseEntity.ok().contentType(MediaType.parseMediaType(it.contentType)).header("X-Content-Type-Options", "nosniff").body(it.content) }
}

@RestController
@RequestMapping("/api/v1/landing-domains")
class LandingDomainController(private val domains: DomainService) {
    @GetMapping suspend fun all(caller: Caller) = domains.all(caller)
    @PostMapping @ResponseStatus(HttpStatus.CREATED) suspend fun add(caller: Caller, @RequestBody b: AddDomainRequest) = domains.add(caller, b.institutionId, b.host)
    @PostMapping("/{id}/verification") suspend fun verify(caller: Caller, @PathVariable id: UUID) = domains.verify(caller, id)
    @PutMapping("/{id}/home") suspend fun setHome(caller: Caller, @PathVariable id: UUID, @RequestBody b: DomainHomeRequest) = domains.setHome(caller, id, b.pageId, b.version)
    @DeleteMapping("/{id}") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun remove(caller: Caller, @PathVariable id: UUID) = domains.remove(caller, id)
}

@RestController
@RequestMapping("/api/v1")
class JourneyController(private val journeys: JourneyService) {
    @GetMapping("/leads/{id}/journey") suspend fun ofLead(caller: Caller, @PathVariable id: UUID) = journeys.ofLead(caller, id)
    @GetMapping("/customers/{id}/journey") suspend fun ofCustomer(caller: Caller, @PathVariable id: UUID) = journeys.ofCustomer(caller, id)
    /** Sin `days`, desde siempre. */
    @GetMapping("/growth/funnel") suspend fun funnel(caller: Caller, @RequestParam days: Int?, @RequestParam campaignId: UUID?) = journeys.funnel(caller, days, campaignId)
    @GetMapping("/growth/attribution")
    suspend fun attribution(caller: Caller, @RequestParam(defaultValue = "SOURCE") by: AttributionBy, @RequestParam(defaultValue = "LINEAR") model: AttributionModel, @RequestParam days: Int?) = journeys.attribution(caller, by, model, days)
}

@Component
@RunsIn(ProcessRole.JOBS)
class IdleLeadSchedule(private val idle: IdleLeads) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${cx.growth.idle-interval}", initialDelayString = "\${cx.growth.idle-interval}")
    suspend fun sweep() {
        try { idle.sweep() } catch (e: CancellationException) { throw e } catch (e: Exception) { log.error("idle lead sweep failed: {}", e.javaClass.name) }
    }
}

@RestController
@RequestMapping("/api/v1/automation-rules")
class AutomationController(private val rules: AutomationService) {
    @GetMapping
    suspend fun all(caller: Caller) = rules.all(caller)

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: CreateRuleRequest) = rules.create(caller, b.institutionId, b.plan)

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdateRuleRequest) = rules.update(caller, id, b.plan, b.version)
}

/** Sin dominio propio ([host]), las páginas se sirven desde la misma dirección que la API. */
internal fun publicUrl(request: ServerHttpRequest, slug: String, host: String? = null, home: Boolean = false) =
    (if (host == null) "${request.uri.scheme}://${request.uri.rawAuthority}" else "https://$host") + (if (host != null && home) "/" else "/p/$slug")
