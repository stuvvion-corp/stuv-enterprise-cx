package org.stuvvion.cx.shared.adapter

import java.time.Duration
import kotlinx.coroutines.reactor.awaitSingle
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.bodyToMono
import org.stuvvion.cx.shared.application.Profile
import org.stuvvion.cx.shared.application.ProfileDirectory
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.IdentityUnavailableException

@Component
class ManagementProfileDirectory(builder: WebClient.Builder, @Value("\${cx.management.url}") url: String) : ProfileDirectory {
    private val log = LoggerFactory.getLogger(javaClass)
    private val web = builder.clone().baseUrl(url.trimEnd('/')).build()

    override suspend fun profileOf(caller: Caller): Profile {
        val profile = try {
            web.get().uri("/api/v1/tenant/me").headers { it.setBearerAuth(caller.accessToken) }
                .retrieve().bodyToMono<Profile>().timeout(Duration.ofSeconds(5)).awaitSingle()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            log.warn("management profile failed: {}", e.javaClass.simpleName)
            throw IdentityUnavailableException()
        }
        if (profile.userId != caller.subject || profile.organizationId != caller.tenantId) throw ForbiddenOperationException("El perfil no corresponde a la sesión.")
        return profile
    }
}
