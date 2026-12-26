package org.stuvvion.cx.config

import java.nio.file.Files
import java.time.Clock
import java.util.UUID
import kotlinx.coroutines.withContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.stuvvion.cx.audit.application.AuditRecorder
import org.stuvvion.cx.backoffice.application.CaseDocuments
import org.stuvvion.cx.backoffice.application.CaseRepository
import org.stuvvion.cx.backoffice.application.DeliveryDocuments
import org.stuvvion.cx.backoffice.application.DeliveryRepository
import org.stuvvion.cx.backoffice.application.OperationRepository
import org.stuvvion.cx.configuration.adapter.R2dbcSettingRepository
import org.stuvvion.cx.customer.api.Customers
import org.stuvvion.cx.customer.application.CustomerDocuments
import org.stuvvion.cx.customer.application.CustomerRepository
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.application.DocumentRepository
import org.stuvvion.cx.documents.application.DocumentService
import org.stuvvion.cx.documents.application.DocumentStore
import org.stuvvion.cx.events.api.EventPublisher
import org.stuvvion.cx.identity.application.AccessService
import org.stuvvion.cx.ingestion.application.MalwareScanner
import org.stuvvion.cx.ingestion.application.Scan
import org.stuvvion.cx.ingestion.application.Spool
import org.stuvvion.cx.knowledge.application.ArticleRepository
import org.stuvvion.cx.knowledge.application.KnowledgeService
import org.stuvvion.cx.omnichannel.application.AttachmentStore
import org.stuvvion.cx.operations.application.TaskDocuments
import org.stuvvion.cx.operations.application.TaskService
import org.stuvvion.cx.operations.application.WorkItemRepository
import org.stuvvion.cx.organization.application.OrganizationService
import org.stuvvion.cx.revenue.application.ContractDocuments
import org.stuvvion.cx.revenue.application.ContractRepository
import org.stuvvion.cx.shared.application.FileGuard
import org.stuvvion.cx.shared.application.FileScan
import org.stuvvion.cx.shared.application.infected

/** Documentos de los registros y base de conocimiento. */
@Configuration
class ContentWiring {
    /** El mismo antivirus que revisa los archivos de las instituciones. */
    @Bean fun fileGuard(scanner: MalwareScanner, spool: Spool) = FileGuard { bytes ->
        spool.temporary { path ->
            withContext(spool.files) { Files.write(path, bytes) }
            when (scanner.scan(path)) { is Scan.Clean -> FileScan.CLEAN; is Scan.NotScanned -> FileScan.UNSCANNED; is Scan.Infected -> throw infected() }
        }
    }
    /** La misma carpeta que los adjuntos de las conversaciones: un solo sitio que respaldar. */
    @Bean fun documentStore(attachments: AttachmentStore) = object : DocumentStore {
        override val ready get() = attachments.ready
        override suspend fun save(tenantId: UUID, bytes: ByteArray) = attachments.save(tenantId, bytes)
        override suspend fun read(tenantId: UUID, file: String) = attachments.read(tenantId, file)
        override suspend fun delete(file: String) = attachments.delete(file)
    }
    @Bean fun documentService(
        subjects: List<DocumentSubject>, documents: DocumentRepository, store: DocumentStore, guard: FileGuard, customers: Customers, institutions: OrganizationService, access: AccessService, audit: AuditRecorder, clock: Clock,
    ) = DocumentService(subjects, documents, store, guard, customers, institutions, access, audit, clock)

    @Bean fun customerDocuments(customers: CustomerRepository, institutions: OrganizationService, events: EventPublisher) = CustomerDocuments(customers, institutions, events)
    @Bean fun caseDocuments(cases: CaseRepository, institutions: OrganizationService, clock: Clock) = CaseDocuments(cases, institutions, clock)
    @Bean fun deliveryDocuments(deliveries: DeliveryRepository, operations: OperationRepository, institutions: OrganizationService) = DeliveryDocuments(deliveries, operations, institutions)
    @Bean fun contractDocuments(contracts: ContractRepository, institutions: OrganizationService) = ContractDocuments(contracts, institutions)
    @Bean fun taskDocuments(tasks: TaskService, items: WorkItemRepository, clock: Clock) = TaskDocuments(tasks, items, clock)

    @Bean fun knowledgeService(articles: ArticleRepository, institutions: OrganizationService, settings: R2dbcSettingRepository, access: AccessService, audit: AuditRecorder, clock: Clock) =
        KnowledgeService(articles, institutions, settings, settings, access, audit, clock)
}
