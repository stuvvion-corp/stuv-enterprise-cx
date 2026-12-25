package org.stuvvion.cx.knowledge.adapter

import io.r2dbc.postgresql.codec.Json
import io.r2dbc.spi.Readable
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.toList
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.await
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.springframework.r2dbc.core.awaitSingleOrNull
import org.springframework.r2dbc.core.flow
import org.springframework.stereotype.Repository
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.cx.knowledge.api.ArticleHit
import org.stuvvion.cx.knowledge.application.ArticleComment
import org.stuvvion.cx.knowledge.application.ArticleRepository
import org.stuvvion.cx.knowledge.application.ArticleView
import org.stuvvion.cx.knowledge.application.KnowledgeService
import org.stuvvion.cx.knowledge.domain.Article
import org.stuvvion.cx.knowledge.domain.ArticleContent
import org.stuvvion.cx.knowledge.domain.ArticleVersion
import org.stuvvion.cx.knowledge.domain.searchable
import org.stuvvion.cx.shared.adapter.bindOrNull
import org.stuvvion.cx.shared.adapter.bindScope
import org.stuvvion.cx.shared.adapter.bool
import org.stuvvion.cx.shared.adapter.inScope
import org.stuvvion.cx.shared.adapter.instant
import org.stuvvion.cx.shared.adapter.int
import org.stuvvion.cx.shared.adapter.intOrNull
import org.stuvvion.cx.shared.adapter.long
import org.stuvvion.cx.shared.adapter.text
import org.stuvvion.cx.shared.adapter.textOrNull
import org.stuvvion.cx.shared.adapter.toJson
import org.stuvvion.cx.shared.adapter.utc
import org.stuvvion.cx.shared.adapter.uuid
import org.stuvvion.cx.shared.adapter.uuidOrNull
import org.stuvvion.cx.shared.domain.Caller
import org.stuvvion.cx.shared.domain.InstitutionScope
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue

@Repository
class R2dbcArticleRepository(private val db: DatabaseClient, private val mapper: JsonMapper) : ArticleRepository {
    override suspend fun all(tenantId: UUID, scope: InstitutionScope): List<ArticleView> =
        db.sql("$SELECT WHERE a.tenant_id = :tenant AND ${inScope("a.institution_id")} ORDER BY a.archived, a.category, lower(a.title), a.id").bind("tenant", tenantId).bindScope(scope).map { r -> r.toView() }.flow().toList()

    override suspend fun find(tenantId: UUID, id: UUID): ArticleView? = db.sql("$SELECT WHERE a.tenant_id = :tenant AND a.id = :id").bind("tenant", tenantId).bind("id", id).map { r -> r.toView() }.awaitSingleOrNull()

    override suspend fun insert(tenantId: UUID, article: Article) = db.sql(
        """INSERT INTO knowledge_article (id, tenant_id, institution_id, draft, drafted_by, drafted_email, archived, title, category, tags, review_on, created_at)
           VALUES (:id, :tenant, :institution, :draft, :by, :email, :archived, :title, :category, :tags, :review, :at)""",
    ).bind("id", article.id).bind("tenant", tenantId).bindOrNull("institution", article.institutionId).bind("at", article.createdAt.utc()).bindDraft(article).bindListed(article.draft).await()

    /** Mientras no se haya publicado, la lista muestra el borrador. */
    override suspend fun update(tenantId: UUID, article: Article): Boolean = db.sql(
        """UPDATE knowledge_article SET draft = :draft, drafted_by = :by, drafted_email = :email, archived = :archived, title = CASE WHEN published IS NULL THEN :title ELSE title END,
               category = CASE WHEN published IS NULL THEN :category ELSE category END, tags = CASE WHEN published IS NULL THEN :tags ELSE tags END,
               review_on = CASE WHEN published IS NULL THEN :review ELSE review_on END, version = version + 1
           WHERE tenant_id = :tenant AND id = :id AND version = :version""",
    ).bindDraft(article).bindListed(article.draft).bind("tenant", tenantId).bind("id", article.id).bind("version", article.version).fetch().awaitRowsUpdated() == 1L

    override suspend fun publish(tenantId: UUID, article: Article, version: ArticleVersion) {
        db.sql("INSERT INTO knowledge_version (tenant_id, article_id, number, content, drafted_by, published_by, published_at) VALUES (:tenant, :id, :number, :content, :drafted, :by, :at)")
            .bind("tenant", tenantId).bind("id", article.id).bind("number", version.number).bind("content", mapper.toJson(version.content)).bind("drafted", version.draftedBy).bind("by", version.publishedBy)
            .bind("at", version.publishedAt.utc()).await()
        db.sql(
            """UPDATE knowledge_article SET published = :number, title = :title, category = :category, tags = :tags, review_on = :review,
                   search = setweight(to_tsvector('spanish', :s_title), 'A') || setweight(to_tsvector('spanish', :s_tags), 'B') || setweight(to_tsvector('spanish', :s_body), 'C')
               WHERE tenant_id = :tenant AND id = :id""",
        ).bind("number", version.number).bindListed(version.content).bind("s_title", searchable(version.content.title)).bind("s_tags", searchable((version.content.tags + version.content.category).joinToString(" ")))
            .bind("s_body", searchable(version.content.body)).bind("tenant", tenantId).bind("id", article.id).await()
    }

    override suspend fun versions(tenantId: UUID, id: UUID): List<ArticleVersion> =
        db.sql("SELECT number, content, drafted_by, published_by, published_at FROM knowledge_version WHERE tenant_id = :tenant AND article_id = :id ORDER BY number DESC").bind("tenant", tenantId).bind("id", id)
            .map { r -> r.toVersion() }.flow().toList()

    override suspend fun search(tenantId: UUID, scope: InstitutionScope, text: String, any: Boolean, category: String?, tag: String?, limit: Int): List<ArticleHit> {
        val clean = searchable(text)
        val words = if (any) clean.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 2 }.distinct().take(40).joinToString(" or ") else clean
        return db.sql(
            """SELECT a.id, a.published, a.title, a.category, left(v.content ->> 'body', 5000) AS body, CASE WHEN :words = '' THEN 0 ELSE ts_rank(a.search, websearch_to_tsquery('spanish', :words)) END::float8 AS rank
               FROM knowledge_article a JOIN knowledge_version v ON v.tenant_id = a.tenant_id AND v.article_id = a.id AND v.number = a.published
               WHERE a.tenant_id = :tenant AND NOT a.archived AND ${inScope("a.institution_id")} AND (:words = '' OR a.search @@ websearch_to_tsquery('spanish', :words))
                 AND (:category::text IS NULL OR a.category = :category) AND (:tag::text IS NULL OR :tag = ANY(a.tags)) ORDER BY rank DESC, lower(a.title), a.id LIMIT :limit""",
        ).bind("tenant", tenantId).bindScope(scope).bind("words", words).bindOrNull("category", category).bindOrNull("tag", tag).bind("limit", limit)
            .map { r -> ArticleHit(r.uuid("id"), r.int("published"), r.text("title"), r.text("category"), excerpt(r.text("body"), words), r.get("rank", Double::class.javaObjectType)!!) }.flow().toList()
    }

    override suspend fun saveFeedback(tenantId: UUID, id: UUID, number: Int, memberId: UUID, helpful: Boolean, comment: String?, at: Instant) = db.sql(
        """INSERT INTO knowledge_feedback (tenant_id, article_id, number, member_id, helpful, comment, at) VALUES (:tenant, :id, :number, :member, :helpful, :comment, :at)
           ON CONFLICT (tenant_id, article_id, number, member_id) DO UPDATE SET helpful = :helpful, comment = :comment, at = :at""",
    ).bind("tenant", tenantId).bind("id", id).bind("number", number).bind("member", memberId).bind("helpful", helpful).bindOrNull("comment", comment).bind("at", at.utc()).await()

    override suspend fun feedbackOf(tenantId: UUID, id: UUID, number: Int, memberId: UUID): Boolean? =
        db.sql("SELECT helpful FROM knowledge_feedback WHERE tenant_id = :tenant AND article_id = :id AND number = :number AND member_id = :member").bind("tenant", tenantId).bind("id", id).bind("number", number)
            .bind("member", memberId).map { r -> r.bool("helpful") }.awaitSingleOrNull()

    override suspend fun comments(tenantId: UUID, id: UUID): List<ArticleComment> = db.sql(
        """SELECT f.*, m.display_name FROM knowledge_feedback f JOIN member m ON m.tenant_id = f.tenant_id AND m.id = f.member_id WHERE f.tenant_id = :tenant AND f.article_id = :id ORDER BY f.at DESC LIMIT 200""",
    ).bind("tenant", tenantId).bind("id", id).map { r -> ArticleComment(r.int("number"), r.bool("helpful"), r.textOrNull("comment"), r.text("display_name"), r.instant("at")) }.flow().toList()

    private fun DatabaseClient.GenericExecuteSpec.bindDraft(a: Article) = bind("draft", mapper.toJson(a.draft)).bind("by", a.draftedBy).bind("email", a.draftedEmail).bind("archived", a.archived)
    private fun DatabaseClient.GenericExecuteSpec.bindListed(c: ArticleContent) = bind("title", c.title).bind("category", c.category).bind("tags", c.tags.toTypedArray()).bindOrNull("review", c.reviewOn)

    private fun Readable.content(name: String) = mapper.readValue(get(name, Json::class.java)!!.asString(), ArticleContent::class.java)
    private fun Readable.toVersion() = ArticleVersion(int("number"), content("content"), text("drafted_by"), text("published_by"), instant("published_at"))
    private fun Readable.toView(): ArticleView {
        val article = Article(
            uuid("id"), uuidOrNull("institution_id"), content("draft"), uuid("article_by"), text("article_email"), intOrNull("published"), bool("archived"), instant("created_at"), long("version"),
        )
        val current = article.published?.let { toVersion() }
        return ArticleView(article, current, current?.content != article.draft, long("helpful"), long("unhelpful"))
    }

    /** Alrededor de la primera palabra buscada. */
    private fun excerpt(body: String, words: String): String {
        val plain = body.replace(Regex("[#*_>`|\\[\\]]+"), "").replace(Regex("\\s+"), " ").trim()
        val at = words.split(' ').filter { it.length > 2 }.map { searchable(plain).indexOf(it.take(5)) }.filter { it >= 0 }.minOrNull() ?: 0
        val from = (at - 60).coerceIn(0, maxOf(0, plain.length - 1))
        return (if (from > 0) "…" else "") + plain.drop(from).take(200) + (if (plain.length > from + 200) "…" else "")
    }

    private companion object {
        const val SELECT = """SELECT a.id, a.institution_id, a.draft, a.drafted_by AS article_by, a.drafted_email AS article_email, a.published, a.archived, a.created_at, a.version,
               v.number, v.content, v.drafted_by, v.published_by, v.published_at, f.helpful, f.unhelpful
            FROM knowledge_article a LEFT JOIN knowledge_version v ON v.tenant_id = a.tenant_id AND v.article_id = a.id AND v.number = a.published
            CROSS JOIN LATERAL (SELECT count(*) FILTER (WHERE helpful) AS helpful, count(*) FILTER (WHERE NOT helpful) AS unhelpful FROM knowledge_feedback WHERE tenant_id = a.tenant_id AND article_id = a.id) f"""
    }
}

data class CreateArticleRequest(val institutionId: UUID? = null, val content: ArticleContent)
data class SaveArticleRequest(val content: ArticleContent, val version: Long)
data class ArticleVersionRequest(val version: Long)
data class ArchiveArticleRequest(val archived: Boolean, val version: Long)
data class RateArticleRequest(val helpful: Boolean, val comment: String? = null)

/** `/articles` es para quien atiende: solo lo publicado. `/drafts` es para quien escribe. */
@RestController
@RequestMapping("/api/v1/knowledge")
class KnowledgeController(private val knowledge: KnowledgeService) {
    @GetMapping("/articles")
    suspend fun search(
        caller: Caller, @RequestParam(defaultValue = "") search: String, @RequestParam(required = false) category: String?, @RequestParam(required = false) tag: String?, @RequestParam(defaultValue = "50") limit: Int,
    ) = knowledge.search(caller, search, category, tag, limit)
    @GetMapping("/articles/{id}") suspend fun read(caller: Caller, @PathVariable id: UUID) = knowledge.read(caller, id)
    @PostMapping("/articles/{id}/feedback") @ResponseStatus(HttpStatus.NO_CONTENT) suspend fun rate(caller: Caller, @PathVariable id: UUID, @RequestBody b: RateArticleRequest) = knowledge.rate(caller, id, b.helpful, b.comment)

    @GetMapping("/drafts") suspend fun all(caller: Caller) = knowledge.all(caller)
    @PostMapping("/drafts") @ResponseStatus(HttpStatus.CREATED) suspend fun create(caller: Caller, @RequestBody b: CreateArticleRequest) = knowledge.create(caller, b.institutionId, b.content)
    @GetMapping("/drafts/{id}") suspend fun detail(caller: Caller, @PathVariable id: UUID) = knowledge.detail(caller, id)
    @PutMapping("/drafts/{id}") suspend fun save(caller: Caller, @PathVariable id: UUID, @RequestBody b: SaveArticleRequest) = knowledge.save(caller, id, b.content, b.version)
    @PostMapping("/drafts/{id}/publication") suspend fun publish(caller: Caller, @PathVariable id: UUID, @RequestBody b: ArticleVersionRequest) = knowledge.publish(caller, id, b.version)
    @PostMapping("/drafts/{id}/archive") suspend fun archive(caller: Caller, @PathVariable id: UUID, @RequestBody b: ArchiveArticleRequest) = knowledge.setArchived(caller, id, b.archived, b.version)
    @GetMapping("/drafts/{id}/versions") suspend fun versions(caller: Caller, @PathVariable id: UUID) = knowledge.versions(caller, id)
    @GetMapping("/drafts/{id}/feedback") suspend fun comments(caller: Caller, @PathVariable id: UUID) = knowledge.comments(caller, id)
}
