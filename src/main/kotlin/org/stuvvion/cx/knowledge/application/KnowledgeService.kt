package org.stuvvion.cx.knowledge.application

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.stuvvion.cx.audit.api.AuditEntry
import org.stuvvion.cx.audit.api.AuditTrail
import org.stuvvion.cx.configuration.api.ApprovalPolicy
import org.stuvvion.cx.configuration.api.RegionalPolicy
import org.stuvvion.cx.documents.api.DocumentOwner
import org.stuvvion.cx.documents.api.DocumentSubject
import org.stuvvion.cx.documents.api.SubjectType
import org.stuvvion.cx.identity.api.AccessGate
import org.stuvvion.cx.identity.api.Actor
import org.stuvvion.cx.identity.api.Permission
import org.stuvvion.cx.knowledge.api.ArticleHit
import org.stuvvion.cx.knowledge.api.KnowledgeBase
import org.stuvvion.cx.knowledge.domain.Article
import org.stuvvion.cx.knowledge.domain.ArticleContent
import org.stuvvion.cx.knowledge.domain.ArticleVersion
import org.stuvvion.cx.organization.api.Institutions
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.ConflictException
import org.stuvvion.cx.shared.domain.ForbiddenOperationException
import org.stuvvion.cx.shared.domain.InstitutionScope
import org.stuvvion.cx.shared.domain.NotFoundException
import org.stuvvion.cx.shared.domain.optionalText
import org.stuvvion.cx.shared.domain.staleVersion

/** [changed] = el borrador tiene algo que aún no se publicó. */
data class ArticleView(val article: Article, val current: ArticleVersion?, val changed: Boolean, val helpful: Long, val unhelpful: Long)
data class ArticleComment(val number: Int, val helpful: Boolean, val comment: String?, val by: String, val at: Instant)
/** Lo que ve quien atiende. [helpful] = su propia opinión sobre esta versión. */
data class ReadableArticle(val id: UUID, val version: ArticleVersion, val outdated: Boolean, val helpful: Boolean?)

interface ArticleRepository {
    suspend fun all(tenantId: UUID, scope: InstitutionScope): List<ArticleView>
    suspend fun find(tenantId: UUID, id: UUID): ArticleView?
    suspend fun insert(tenantId: UUID, article: Article)
    suspend fun update(tenantId: UUID, article: Article): Boolean
    /** Guarda la versión y la deja vigente. */
    suspend fun publish(tenantId: UUID, article: Article, version: ArticleVersion)
    suspend fun versions(tenantId: UUID, id: UUID): List<ArticleVersion>
    /** Publicados y sin archivar. [text] vacío = todos, por título; con [any] basta una palabra. */
    suspend fun search(tenantId: UUID, scope: InstitutionScope, text: String, any: Boolean, category: String?, tag: String?, limit: Int): List<ArticleHit>
    suspend fun saveFeedback(tenantId: UUID, id: UUID, number: Int, memberId: UUID, helpful: Boolean, comment: String?, at: Instant)
    suspend fun feedbackOf(tenantId: UUID, id: UUID, number: Int, memberId: UUID): Boolean?
    suspend fun comments(tenantId: UUID, id: UUID): List<ArticleComment>
}

/** Base de conocimiento: se escribe en borrador, otra persona lo publica si el espacio lo exige, y cada publicación queda como versión. */
class KnowledgeService(
    private val articles: ArticleRepository, private val institutions: Institutions, private val approvals: ApprovalPolicy, private val region: RegionalPolicy, private val gate: AccessGate, private val audit: AuditTrail, private val clock: Clock,
) : KnowledgeBase, DocumentSubject {
    // ---- consultar ----
    suspend fun search(caller: Caller, text: String, category: String?, tag: String?, limit: Int): List<ArticleHit> = gate.allowAny(caller, READERS) { actor ->
        articles.search(caller.tenantId, institutions.scope(caller, actor), text.trim().take(200), false, category, tag?.lowercase(), limit.coerceIn(1, 100))
    }

    suspend fun read(caller: Caller, id: UUID): ReadableArticle = gate.allowAny(caller, READERS) { actor ->
        val view = visible(caller, actor, id)
        val current = view.current?.takeIf { !view.article.archived } ?: throw missing()
        ReadableArticle(id, current, current.content.reviewOn?.let { it < today() } ?: false, articles.feedbackOf(caller.tenantId, id, current.number, actor.memberId))
    }

    suspend fun rate(caller: Caller, id: UUID, helpful: Boolean, comment: String?) = gate.allowAny(caller, READERS) { actor ->
        val number = visible(caller, actor, id).article.takeIf { !it.archived }?.published ?: throw missing()
        articles.saveFeedback(caller.tenantId, id, number, actor.memberId, helpful, optionalText(comment, "Comentario", 500), clock.instant())
    }

    override suspend fun suggest(tenantId: UUID, scope: InstitutionScope, text: String, limit: Int): List<ArticleHit> =
        if (text.isBlank()) emptyList() else articles.search(tenantId, scope, text.trim().take(500), true, null, null, limit)

    // ---- escribir ----
    suspend fun all(caller: Caller): List<ArticleView> = gate.allowAny(caller, EDITORS) { actor -> articles.all(caller.tenantId, institutions.scope(caller, actor)) }

    suspend fun detail(caller: Caller, id: UUID): ArticleView = gate.allowAny(caller, EDITORS) { actor -> visible(caller, actor, id) }

    suspend fun versions(caller: Caller, id: UUID): List<ArticleVersion> = gate.allowAny(caller, EDITORS) { actor -> visible(caller, actor, id); articles.versions(caller.tenantId, id) }

    suspend fun comments(caller: Caller, id: UUID): List<ArticleComment> = gate.allowAny(caller, EDITORS) { actor -> visible(caller, actor, id); articles.comments(caller.tenantId, id) }

    suspend fun create(caller: Caller, institutionId: UUID?, content: ArticleContent): ArticleView = gate.allow(caller, Permission.KNOWLEDGE_MANAGE) { actor ->
        institutions.requireUsable(caller, actor, institutionId)
        val article = Article(UUID.randomUUID(), institutionId, content.checked(), actor.memberId, actor.email, null, false, clock.instant(), 1)
        articles.insert(caller.tenantId, article)
        record(caller, actor, "knowledge.drafted", article)
        visible(caller, actor, article.id)
    }

    /** Para restaurar una versión anterior se guarda de nuevo su contenido y se publica. */
    suspend fun save(caller: Caller, id: UUID, content: ArticleContent, version: Long): ArticleView = editing(caller, id, version, Permission.KNOWLEDGE_MANAGE, "knowledge.drafted") { actor, view ->
        view.article.copy(draft = content.checked(), draftedBy = actor.memberId, draftedEmail = actor.email)
    }

    suspend fun publish(caller: Caller, id: UUID, version: Long): ArticleView = gate.allow(caller, Permission.KNOWLEDGE_PUBLISH) { actor ->
        val view = visible(caller, actor, id)
        val article = view.article
        if (!view.changed) throw ConflictException("No hay cambios por publicar.")
        if (approvals.secondPersonRequired() && article.draftedBy == actor.memberId) throw ForbiddenOperationException("Otra persona tiene que publicar lo que escribiste.")
        val next = ArticleVersion((articles.versions(caller.tenantId, id).maxOfOrNull { it.number } ?: 0) + 1, article.draft, article.draftedEmail, actor.email, clock.instant())
        if (!articles.update(caller.tenantId, article.copy(archived = false, version = version))) throw staleVersion()
        articles.publish(caller.tenantId, article, next)
        record(caller, actor, "knowledge.published", article, mapOf("number" to next.number))
        visible(caller, actor, id)
    }

    suspend fun setArchived(caller: Caller, id: UUID, archived: Boolean, version: Long): ArticleView =
        editing(caller, id, version, Permission.KNOWLEDGE_PUBLISH, if (archived) "knowledge.archived" else "knowledge.restored") { _, view -> view.article.copy(archived = archived) }

    // ---- documentos del artículo ----
    override val type = SubjectType.ARTICLE
    override val readers = READERS
    override val writers = setOf(Permission.KNOWLEDGE_MANAGE)
    override suspend fun open(caller: Caller, actor: Actor, id: UUID, writing: Boolean): DocumentOwner {
        val article = visible(caller, actor, id).article
        if (actor.permissions.none { it in EDITORS } && (article.published == null || article.archived)) throw missing()
        return DocumentOwner(article.institutionId, null)
    }

    // ---- interno ----
    private suspend fun editing(caller: Caller, id: UUID, version: Long, permission: Permission, action: String, change: (Actor, ArticleView) -> Article): ArticleView = gate.allow(caller, permission) { actor ->
        val after = change(actor, visible(caller, actor, id)).copy(version = version)
        if (!articles.update(caller.tenantId, after)) throw staleVersion()
        record(caller, actor, action, after)
        visible(caller, actor, id)
    }

    private suspend fun visible(caller: Caller, actor: Actor, id: UUID): ArticleView =
        articles.find(caller.tenantId, id)?.takeIf { institutions.scope(caller, actor).sees(it.article.institutionId) } ?: throw missing()

    private suspend fun today() = clock.instant().atZone(ZoneId.of(region.timezone())).toLocalDate()

    private suspend fun record(caller: Caller, actor: Actor, action: String, a: Article, extra: Map<String, Any?> = emptyMap()) =
        audit.record(AuditEntry(caller.tenantId, actor.memberId, actor.email, caller.correlationId, action, "knowledge_article", a.id.toString(), after = mapOf("title" to a.draft.title, "category" to a.draft.category) + extra))

    private companion object {
        val EDITORS = setOf(Permission.KNOWLEDGE_MANAGE, Permission.KNOWLEDGE_PUBLISH)
        /** Quien atiende la consulta sin otro permiso. */
        val READERS = EDITORS + Permission.KNOWLEDGE_READ + Permission.CONTACT_AGENT + Permission.CONTACT_SUPERVISE + Permission.CASES_WORK
        fun missing() = NotFoundException("No existe ese artículo.")
    }
}
