package org.stuvvion.cx.knowledge.domain

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.stuvvion.cx.shared.domain.InvalidInputException
import org.stuvvion.cx.shared.domain.requiredText

/** [body] es texto con formato Markdown: la aplicación decide cómo lo pinta y nunca se interpreta como HTML. [reviewOn] = cuándo hay que comprobar que sigue siendo cierto. */
data class ArticleContent(val title: String, val category: String, val body: String, val tags: Set<String> = emptySet(), val reviewOn: LocalDate? = null) {
    fun checked(): ArticleContent {
        val text = body.replace("\r\n", "\n").trim()
        if (text.isEmpty() || text.length > MAX_BODY || text.any { it.isISOControl() && it != '\n' && it != '\t' }) throw InvalidInputException("El artículo lleva entre 1 y $MAX_BODY caracteres.")
        if (tags.size > 20) throw InvalidInputException("Máximo 20 etiquetas.")
        return copy(title = requiredText(title, "Título", 160), category = requiredText(category, "Categoría", 60), body = text, tags = tags.map { requiredText(it, "Etiqueta", 40).lowercase() }.toSortedSet())
    }

    private companion object { const val MAX_BODY = 50_000 }
}

/** [institutionId] null = sirve para todo el espacio. [published] = versión vigente; null si nunca se publicó. */
data class Article(
    val id: UUID, val institutionId: UUID?, val draft: ArticleContent, val draftedBy: UUID, val draftedEmail: String, val published: Int?, val archived: Boolean, val createdAt: Instant, val version: Long,
)

data class ArticleVersion(val number: Int, val content: ArticleContent, val draftedBy: String, val publishedBy: String, val publishedAt: Instant)

/** Sin tildes ni mayúsculas, para que «facturacion» encuentre «Facturación». */
fun searchable(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
