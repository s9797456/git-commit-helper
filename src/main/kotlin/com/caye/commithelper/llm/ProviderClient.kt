package com.caye.commithelper.llm

import com.caye.commithelper.i18n.CommitHelperBundle
import com.caye.commithelper.settings.ProviderConfig
import com.caye.commithelper.settings.ProviderKind
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import java.net.URI
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class LlmException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A fully built HTTP call. Kept separate from transport so it can be unit-tested. */
data class HttpRequestSpec(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
)

/**
 * One wire protocol. Implementations must be pure (no I/O) so request construction is testable.
 */
interface LlmProtocol {
    val displayName: String

    fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        prompt: String,
        maxTokens: Int,
        temperature: Double,
    ): HttpRequestSpec

    /** Extracts the assistant text, or throws [LlmException] when the payload is unusable. */
    fun parseResponse(responseBody: String): String
}

internal fun joinUrl(baseUrl: String, path: String): String =
    baseUrl.trimEnd('/') + "/" + path.trimStart('/')

object OpenAiCompatProtocol : LlmProtocol {
    override val displayName = "OpenAI-compatible"

    override fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        prompt: String,
        maxTokens: Int,
        temperature: Double,
    ): HttpRequestSpec {
        val body = JsonObject().apply {
            addProperty("model", config.model)
            addProperty("temperature", temperature)
            addProperty("max_tokens", maxTokens)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "system")
                    addProperty("content", prompt)
                })
            })
        }.toString()

        // Ollama / LM Studio need no API key: only send the header when a key is present.
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/json"
        if (apiKey.isNotBlank()) headers["Authorization"] = "Bearer $apiKey"
        return HttpRequestSpec(
            url = joinUrl(config.baseUrl, "chat/completions"),
            headers = headers,
            body = body,
        )
    }

    override fun parseResponse(responseBody: String): String {
        val root = JsonParser.parseString(responseBody)
        val choices = root.asJsonObject.getAsJsonArray("choices")
            ?: throw LlmException(CommitHelperBundle.message("error.llm.openAi.noChoices"))
        if (choices.size() == 0) {
            throw LlmException(CommitHelperBundle.message("error.llm.openAi.emptyChoices"))
        }
        val message = choices[0].asJsonObject.getAsJsonObject("message")
            ?: throw LlmException(CommitHelperBundle.message("error.llm.openAi.noMessage"))
        val content = message.get("content")
        if (content == null || content.isJsonNull) {
            throw LlmException(CommitHelperBundle.message("error.llm.openAi.noContent"))
        }
        return content.asString
    }
}

object AnthropicProtocol : LlmProtocol {
    override val displayName = "Anthropic"

    const val API_VERSION = "2023-06-01"

    override fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        prompt: String,
        maxTokens: Int,
        temperature: Double,
    ): HttpRequestSpec {
        val body = JsonObject().apply {
            addProperty("model", config.model)
            addProperty("max_tokens", maxTokens)
            addProperty("temperature", temperature)
            add("messages", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", prompt)
                })
            })
        }.toString()

        return HttpRequestSpec(
            url = joinUrl(config.baseUrl, "v1/messages"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "x-api-key" to apiKey,
                "anthropic-version" to API_VERSION,
            ),
            body = body,
        )
    }

    override fun parseResponse(responseBody: String): String {
        val content = JsonParser.parseString(responseBody).asJsonObject.getAsJsonArray("content")
            ?: throw LlmException(CommitHelperBundle.message("error.llm.anthropic.noContent"))
        val sb = StringBuilder()
        for (element in content) {
            val obj = element.asJsonObject
            if (obj.get("type")?.asString == "text") {
                sb.append(obj.get("text")?.asString.orEmpty())
            }
        }
        if (sb.isEmpty()) throw LlmException(CommitHelperBundle.message("error.llm.anthropic.noText"))
        return sb.toString()
    }
}

object GeminiProtocol : LlmProtocol {
    override val displayName = "Gemini"

    override fun buildRequest(
        config: ProviderConfig,
        apiKey: String,
        prompt: String,
        maxTokens: Int,
        temperature: Double,
    ): HttpRequestSpec {
        val body = JsonObject().apply {
            add("contents", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    add("parts", com.google.gson.JsonArray().apply {
                        add(JsonObject().apply { addProperty("text", prompt) })
                    })
                })
            })
            add("generationConfig", JsonObject().apply {
                addProperty("temperature", temperature)
                addProperty("maxOutputTokens", maxTokens)
            })
        }.toString()

        return HttpRequestSpec(
            url = joinUrl(config.baseUrl, "v1beta/models/${config.model}:generateContent"),
            headers = mapOf(
                "Content-Type" to "application/json",
                "x-goog-api-key" to apiKey,
            ),
            body = body,
        )
    }

    override fun parseResponse(responseBody: String): String {
        val root = JsonParser.parseString(responseBody).asJsonObject
        val candidates = root.getAsJsonArray("candidates")
            ?: throw LlmException(CommitHelperBundle.message("error.llm.gemini.noCandidates"))
        if (candidates.size() == 0) {
            val blockReason = root.getAsJsonObject("promptFeedback")?.get("blockReason")?.asString
            throw LlmException(
                if (blockReason == null) {
                    CommitHelperBundle.message("error.llm.gemini.noCandidates")
                } else {
                    CommitHelperBundle.message("error.llm.gemini.blocked", blockReason)
                },
            )
        }
        val parts = candidates[0].asJsonObject
            .getAsJsonObject("content")
            ?.getAsJsonArray("parts")
            ?: throw LlmException(CommitHelperBundle.message("error.llm.gemini.noParts"))
        val sb = StringBuilder()
        for (element in parts) {
            element.asJsonObject.get("text")?.let { if (!it.isJsonNull) sb.append(it.asString) }
        }
        if (sb.isEmpty()) throw LlmException(CommitHelperBundle.message("error.llm.gemini.noText"))
        return sb.toString()
    }
}

/** Executes a protocol request. The only place that performs network I/O. */
class LlmClient(
    private val protocol: LlmProtocol,
    private val config: ProviderConfig,
    private val apiKey: String,
    private val httpClient: HttpClient = defaultClient(config.timeoutSeconds),
) {

    fun complete(
        prompt: String,
        maxTokens: Int = config.maxTokens,
        temperature: Double = config.temperature,
        indicator: ProgressIndicator? = null,
    ): String {
        if (config.baseUrl.isBlank()) throw LlmException(CommitHelperBundle.message("error.llm.baseUrlMissing"))
        if (config.model.isBlank()) throw LlmException(CommitHelperBundle.message("error.llm.modelMissing"))
        UrlPolicy.requireAllowed(config.baseUrl)

        val spec = protocol.buildRequest(config, apiKey, prompt, maxTokens, temperature)
        val request = HttpRequest.newBuilder(URI.create(spec.url))
            .timeout(Duration.ofSeconds(config.timeoutSeconds.toLong().coerceAtLeast(1)))
            .apply { spec.headers.forEach { (k, v) -> header(k, v) } }
            .POST(HttpRequest.BodyPublishers.ofString(spec.body))
            .build()

        val response = send(request, indicator)
        val status = response.statusCode()
        if (status !in 200..299) {
            throw LlmException(
                CommitHelperBundle.message(
                    "error.llm.httpStatus",
                    protocol.displayName,
                    status,
                    sanitize(response.body()),
                ),
            )
        }
        return protocol.parseResponse(response.body())
    }

    /**
     * GET /models for model discovery (Ollama: /v1/models, LM Studio: /v1/models).
     * Only the base URL and the URL policy are required; the model field may still be empty.
     */
    fun listModels(indicator: ProgressIndicator? = null): List<String> {
        if (config.baseUrl.isBlank()) throw LlmException(CommitHelperBundle.message("error.llm.baseUrlMissing"))
        UrlPolicy.requireAllowed(config.baseUrl)
        val builder = HttpRequest.newBuilder(URI.create(joinUrl(config.baseUrl, "models")))
            .timeout(Duration.ofSeconds(config.timeoutSeconds.toLong().coerceAtLeast(1)))
            .GET()
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        val response = send(builder.build(), indicator)
        val status = response.statusCode()
        if (status !in 200..299) {
            throw LlmException(
                CommitHelperBundle.message("error.llm.httpStatus", "models", status, sanitize(response.body())),
            )
        }
        return ModelDiscovery.parseModelIds(response.body())
    }

    /**
     * Sends one request. When a ProgressIndicator is given the in-flight HTTP call can be
     * cancelled (cancel generation in the message flow): the future is aborted and
     * ProcessCanceledException propagates so the caller shows the cancelled notice.
     */
    private fun send(request: HttpRequest, indicator: ProgressIndicator?): HttpResponse<String> {
        if (indicator == null) {
            return try {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: ProcessCanceledException) {
                throw e
            } catch (e: Exception) {
                throw LlmException(CommitHelperBundle.message("error.llm.requestFailed", e.message.orEmpty()), e)
            }
        }
        indicator.checkCanceled()
        val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        try {
            while (true) {
                indicator.checkCanceled()
                try {
                    return future.get(100, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // keep polling until the answer arrives or the user cancels
                }
            }
        } catch (e: ProcessCanceledException) {
            future.cancel(true)
            throw e
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw LlmException(CommitHelperBundle.message("error.llm.requestFailed", "cancelled"), e)
        } catch (e: ExecutionException) {
            future.cancel(true)
            val cause = e.cause ?: e
            throw LlmException(CommitHelperBundle.message("error.llm.requestFailed", cause.message.orEmpty()), cause)
        } catch (e: Exception) {
            future.cancel(true)
            throw LlmException(CommitHelperBundle.message("error.llm.requestFailed", e.message.orEmpty()), e)
        }
    }

    /** Never echo the API key back into a user-visible message. */
    private fun sanitize(body: String): String {
        val masked = if (apiKey.isBlank()) body else body.replace(apiKey, "***")
        val clipped = masked.trim()
        return if (clipped.length > 400) clipped.take(400) + "..." else clipped
    }

    companion object {
        fun defaultClient(timeoutSeconds: Int): HttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }
}

object LlmProtocols {
    fun of(kind: ProviderKind): LlmProtocol? = when (kind) {
        ProviderKind.OPENAI_COMPATIBLE -> OpenAiCompatProtocol
        ProviderKind.ANTHROPIC -> AnthropicProtocol
        ProviderKind.GEMINI -> GeminiProtocol
        ProviderKind.OLLAMA -> OpenAiCompatProtocol
        ProviderKind.LM_STUDIO -> OpenAiCompatProtocol
        ProviderKind.LOCAL_ONLY -> null
    }
}
