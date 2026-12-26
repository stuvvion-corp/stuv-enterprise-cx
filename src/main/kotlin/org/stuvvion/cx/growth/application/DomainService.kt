package org.stuvvion.cx.growth.application

import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import org.stuvvion.cx.growth.domain.LandingDomain
import org.stuvvion.cx.growth.domain.hostName
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.application.TenantTransaction
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.staleVersion

/** [pages] = cuántas páginas se publican en él. [records] = lo que hay que escribir en el DNS del dominio. */
data class DomainView(val domain: LandingDomain, val pages: Int, val records: List<DomainRecord>)
data class DomainRecord(val type: String, val name: String, val value: String?, val purpose: String)

interface DomainRepository {
    /** Se consulta sin tenant. null si nadie demostró que [host] es suyo. */
    suspend fun tenantOf(host: String): UUID?
    suspend fun homeOf(tenantId: UUID, host: String): String?
    suspend fun sitemap(tenantId: UUID, host: String): List<SitemapEntry>
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<Pair<LandingDomain, Int>>
    suspend fun find(tenantId: UUID, id: UUID): LandingDomain?
    /** false si el espacio ya lo tenía. */
    suspend fun insert(tenantId: UUID, domain: LandingDomain, at: Instant): Boolean
    /** Falla con [DomainTakenException] si otro espacio ya demostró que es suyo. */
    suspend fun update(tenantId: UUID, domain: LandingDomain): Boolean
    /** [pageId] deja de ser la portada del dominio, si lo era. */
    suspend fun leaveHome(tenantId: UUID, id: UUID, pageId: UUID)
    /** Sus páginas vuelven a la dirección común. */
    suspend fun delete(tenantId: UUID, id: UUID)
}
class DomainTakenException : RuntimeException()

/** Lo que dice el DNS público. */
interface DnsRecords {
    /** Textos escritos en [name]; vacío si no hay. Falla con [DnsUnavailableException] si no se pudo preguntar. */
    suspend fun texts(name: String): List<String>
}
class DnsUnavailableException : RuntimeException()

/** Dominios de la empresa para sus páginas de captación. */
class DomainService(
    private val domains: DomainRepository, private val pages: LandingRepository, private val dns: DnsRecords, private val institutions: Institutions, private val gate: AccessGate, private val journal: GrowthJournal,
    private val tx: TenantTransaction, private val clock: Clock,
) {
    suspend fun all(caller: Caller): List<DomainView> = gate.allow(caller, Permission.GROWTH_READ) { actor -> domains.all(caller.tenantId, institutions.scope(caller, actor)).map { (domain, pages) -> view(domain, pages) } }

    suspend fun add(caller: Caller, institutionId: UUID?, host: String): DomainView = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val proof = "stuvcx-" + HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))
        val domain = LandingDomain(UUID.randomUUID(), institutionId, hostName(host), proof, null, null, 1)
        if (!domains.insert(caller.tenantId, domain, clock.instant())) throw ConflictException("Ese dominio ya está en la lista.")
        journal.record(caller, actor, "landing_domain.added", "landing_domain", domain.id, null, snapshot(domain), "Se añadió ${domain.host}")
        view(domain, 0)
    }

    /** Busca el texto en el DNS. Preguntar puede tardar, así que se hace fuera de la transacción. */
    suspend fun verify(caller: Caller, id: UUID): DomainView {
        val domain = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor -> visible(caller, actor, id) }
        val found = try { dns.texts(domain.proofName) } catch (e: DnsUnavailableException) { throw ConflictException("No se pudo consultar el DNS. Vuelve a intentarlo en unos minutos.") }
        if (domain.proof !in found.map { it.trim() }) throw ConflictException("Todavía no aparece el registro TXT de ${domain.proofName}. Un cambio de DNS puede tardar horas en verse.")
        return gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
            val before = visible(caller, actor, id)
            val after = before.copy(verifiedAt = clock.instant())
            val saved = try { domains.update(caller.tenantId, after) } catch (e: DomainTakenException) { throw ConflictException("Otro espacio ya usa ese dominio. Tiene que quitarlo antes.") }
            if (!saved) throw staleVersion()
            journal.record(caller, actor, "landing_domain.verified", "landing_domain", id, snapshot(before), snapshot(after), "Se comprobó ${after.host}")
            viewOf(caller, actor, id)
        }
    }

    /** [pageId] null = el dominio no muestra nada sin una dirección. */
    suspend fun setHome(caller: Caller, id: UUID, pageId: UUID?, version: Long): DomainView = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val before = visible(caller, actor, id)
        if (pageId != null && pages.find(caller.tenantId, pageId)?.domainId != id) throw InvalidInputException("Elige una página publicada en este dominio.")
        val after = before.copy(homePageId = pageId, version = version)
        if (!domains.update(caller.tenantId, after)) throw staleVersion()
        journal.record(caller, actor, "landing_domain.home_changed", "landing_domain", id, snapshot(before), snapshot(after), "Se cambió la portada")
        viewOf(caller, actor, id)
    }

    suspend fun remove(caller: Caller, id: UUID) = gate.allow(caller, Permission.CAMPAIGNS_MANAGE) { actor ->
        val domain = visible(caller, actor, id)
        domains.delete(caller.tenantId, id)
        journal.record(caller, actor, "landing_domain.removed", "landing_domain", id, snapshot(domain), null, "Se quitó ${domain.host}")
    }

    private suspend fun viewOf(caller: Caller, actor: Actor, id: UUID) = domains.all(caller.tenantId, institutions.scope(caller, actor)).first { it.first.id == id }.let { (domain, pages) -> view(domain, pages) }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID) =
        domains.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.institutionId) } ?: throw NotFoundException("No existe ese dominio.")

    private fun view(d: LandingDomain, pages: Int) = DomainView(
        d, pages,
        listOf(DomainRecord("TXT", d.proofName, d.proof, "Demuestra que el dominio es de la empresa"), DomainRecord("CNAME", d.host, null, "Trae las visitas a este servicio")),
    )

    private fun snapshot(d: LandingDomain) = mapOf("host" to d.host, "institutionId" to d.institutionId, "homePageId" to d.homePageId, "verified" to (d.verifiedAt != null))
    private companion object { val random = SecureRandom() }
}
