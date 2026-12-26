package org.stuvvion.cx.knowledge.api

import java.util.UUID
import org.stuvvion.cx.shared.domain.InstitutionScope

/** [excerpt] = el trozo que más se parece a lo buscado. */
data class ArticleHit(val id: UUID, val number: Int, val title: String, val category: String, val excerpt: String, val rank: Double)

/** Para otros contextos. Se llama dentro de la transacción del tenant. */
interface KnowledgeBase {
    /** Artículos publicados que tratan de [text], del más parecido al menos. Basta con que coincida alguna palabra. */
    suspend fun suggest(tenantId: UUID, scope: InstitutionScope, text: String, limit: Int): List<ArticleHit>
}
