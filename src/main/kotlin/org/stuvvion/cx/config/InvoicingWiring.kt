package org.stuvvion.cx.config

import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.revenue.adapter.StuvvionInvoicing
import org.stuvvion.cx.revenue.application.BillingRepository
import org.stuvvion.cx.revenue.application.ContractRepository
import org.stuvvion.cx.revenue.application.ElectronicCourier
import org.stuvvion.cx.revenue.application.ElectronicInvoicingService
import org.stuvvion.cx.revenue.application.ElectronicIssuer
import org.stuvvion.cx.revenue.application.ElectronicRepository
import org.stuvvion.cx.revenue.application.LedgerRepository
import org.stuvvion.cx.revenue.application.RatingService
import org.stuvvion.cx.revenue.application.RevenueJournal
import org.stuvvion.cx.shared.adapter.ProviderHttp
import org.stuvvion.cx.shared.application.SecretBox
import org.stuvvion.cx.shared.application.TenantTransaction
import tools.jackson.databind.json.JsonMapper

/** Factura electrónica. */
@Configuration
class InvoicingWiring {
    @Bean fun electronicIssuer(web: WebClient.Builder, mapper: JsonMapper, @Value("\${cx.revenue.invoicing-url}") url: String): ElectronicIssuer = StuvvionInvoicing(ProviderHttp(web), mapper, url)
    @Bean fun electronicInvoicingService(
        electronic: ElectronicRepository, billing: BillingRepository, ledger: LedgerRepository, contracts: ContractRepository, issuer: ElectronicIssuer, rating: RatingService, institutions: OrganizationService, box: SecretBox, access: AccessService, journal: RevenueJournal,
        tx: TenantTransaction, clock: Clock,
    ) = ElectronicInvoicingService(electronic, billing, ledger, contracts, issuer, rating, institutions, box, access, journal, tx, clock)
    @Bean fun electronicCourier(
        electronic: ElectronicRepository, billing: BillingRepository, ledger: LedgerRepository, issuer: ElectronicIssuer, rating: RatingService, box: SecretBox, journal: RevenueJournal, tx: TenantTransaction, clock: Clock,
    ) = ElectronicCourier(electronic, billing, ledger, issuer, rating, box, journal, tx, clock)
}
