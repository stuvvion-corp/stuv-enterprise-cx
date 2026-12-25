package org.stuvvion.cx.intelligence.adapter

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import java.time.Duration
import kotlin.reflect.KClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import org.slf4j.LoggerFactory
import org.stuvvion.cx.intelligence.application.Completion
import org.stuvvion.cx.intelligence.application.LanguageModel
import org.stuvvion.cx.intelligence.application.Prompt
import tools.jackson.databind.json.JsonMapper

/** Claude, con el SDK oficial. Sin clave queda apagado y nada sale de CX. [url] vacía = la API de Anthropic. */
class ClaudeModel(key: String, override val name: String, url: String, private val mapper: JsonMapper) : LanguageModel {
    private val log = LoggerFactory.getLogger(javaClass)
    override val ready = key.isNotBlank()
    private val client by lazy {
        AnthropicOkHttpClient.builder().apiKey(key).timeout(Duration.ofSeconds(90)).maxRetries(1).apply { if (url.isNotBlank()) baseUrl(url) }.build().async()
    }

    override suspend fun <T : Any> ask(prompt: Prompt, type: KClass<T>): Completion<T> {
        val schema = BetaJsonOutputFormat.Schema.builder().apply { prompt.schema.forEach { (name, value) -> putAdditionalProperty(name, JsonValue.from(value)) } }.build()
        val params = MessageCreateParams.builder().model(name).maxTokens(MAX_TOKENS).system(prompt.instructions).addUserMessage(prompt.material)
            .outputConfig(BetaOutputConfig.builder().effort(if (prompt.thorough) BetaOutputConfig.Effort.MEDIUM else BetaOutputConfig.Effort.LOW).format(BetaJsonOutputFormat.builder().schema(schema).build()).build())
        // Si el modelo se niega por precaución, Anthropic repite la consulta con otro suyo. Haiku no lo admite.
        if (!name.startsWith("claude-haiku")) params.addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01).fallbacksDefault()
        val reply = try {
            client.beta().messages().create(params.build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Solo el tipo: el mensaje podría repetir lo enviado.
            log.warn("ai request failed: {}", e.javaClass.simpleName)
            throw e
        }
        val stop = reply.stopReason().orElse(null)
        fun completion(value: T?) = Completion(value, reply.model().asString(), reply.usage().inputTokens(), reply.usage().outputTokens())
        if (stop == BetaStopReason.REFUSAL) return completion(null)
        // Cortada o fuera del formato pedido: no se usa a medias.
        check(stop == BetaStopReason.END_TURN) { "respuesta incompleta: $stop" }
        val json = reply.content().mapNotNull { it.text().orElse(null)?.text() }.lastOrNull() ?: error("respuesta vacía")
        return completion(mapper.readValue(json, type.java))
    }

    private companion object { const val MAX_TOKENS = 16_000L }
}
