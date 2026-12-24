package org.stuvvion.cx.growth.adapter

import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.server.reactive.ServerHttpRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.growth.application.AutomationService
import org.stuvvion.cx.growth.application.LandingService
import org.stuvvion.cx.growth.application.PageResults
import org.stuvvion.cx.growth.domain.LandingPage
import org.stuvvion.cx.growth.domain.PageContent
import org.stuvvion.cx.growth.domain.PageStatus
import org.stuvvion.cx.growth.domain.RulePlan
import org.stuvvion.cx.shared.domain.Caller

data class CreatePageRequest(val campaignId: UUID? = null, val institutionId: UUID? = null, val content: PageContent)
data class UpdatePageRequest(val content: PageContent, val version: Long)
data class PageStatusRequest(val status: PageStatus, val version: Long)

/** [url] es la dirección pública completa. */
data class PageResponse(val page: LandingPage, val url: String, val campaignName: String?, val results: PageResults)

data class CreateRuleRequest(val institutionId: UUID? = null, val plan: RulePlan)
data class UpdateRuleRequest(val plan: RulePlan, val version: Long)

@RestController
@RequestMapping("/api/v1/landing-pages")
class LandingPageController(private val pages: LandingService) {
    @GetMapping
    suspend fun all(caller: Caller, request: ServerHttpRequest) = pages.all(caller).map { PageResponse(it.page, publicUrl(request, it.page.slug), it.campaignName, it.results) }

    @PostMapping @ResponseStatus(HttpStatus.CREATED)
    suspend fun create(caller: Caller, @RequestBody b: CreatePageRequest) = pages.create(caller, b.campaignId, b.institutionId, b.content)

    @PutMapping("/{id}")
    suspend fun update(caller: Caller, @PathVariable id: UUID, @RequestBody b: UpdatePageRequest) = pages.update(caller, id, b.content, b.version)

    @PostMapping("/{id}/status")
    suspend fun changeStatus(caller: Caller, @PathVariable id: UUID, @RequestBody b: PageStatusRequest) = pages.changeStatus(caller, id, b.status, b.version)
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

/** Las páginas se sirven desde la misma dirección que la API. */
internal fun publicUrl(request: ServerHttpRequest, slug: String) = "${request.uri.scheme}://${request.uri.rawAuthority}/p/$slug"
