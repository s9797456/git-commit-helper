package com.caye.commithelper.llm

import com.caye.commithelper.settings.ProviderConfig
import com.caye.commithelper.settings.ProviderKind
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorBase
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LocalProviderTest {

    private fun config(baseUrl: String, model: String = "m") = ProviderConfig().apply {
        this.baseUrl = baseUrl
        this.model = model
        timeoutSeconds = 1
    }

    @Test
    fun `ollama and lm studio presets use the documented loopback urls`() {
        assertEquals("http://127.0.0.1:11434/v1", ProviderKind.OLLAMA.defaultBaseUrl)
        assertEquals("http://127.0.0.1:1234/v1", ProviderKind.LM_STUDIO.defaultBaseUrl)
        assertTrue(ProviderKind.OLLAMA.isLocalServer)
        assertTrue(ProviderKind.LM_STUDIO.isLocalServer)
        assertFalse(ProviderKind.OLLAMA.requiresApiKey)
        assertFalse(ProviderKind.LM_STUDIO.requiresApiKey)
        assertTrue(ProviderKind.OPENAI_COMPATIBLE.requiresApiKey)
    }

    @Test
    fun `local providers reuse the openai compatible protocol`() {
        assertTrue(LlmProtocols.of(ProviderKind.OLLAMA) === OpenAiCompatProtocol)
        assertTrue(LlmProtocols.of(ProviderKind.LM_STUDIO) === OpenAiCompatProtocol)
    }

    @Test
    fun `url policy allows https and loopback http only`() {
        assertTrue(UrlPolicy.isAllowed("https://api.example.com/v1"))
        assertTrue(UrlPolicy.isAllowed("http://127.0.0.1:11434/v1"))
        assertTrue(UrlPolicy.isAllowed("http://localhost:1234/v1"))
        assertTrue(UrlPolicy.isAllowed("http://[::1]:1234/v1"))
        assertFalse(UrlPolicy.isAllowed("http://example.com/v1"))
        assertFalse(UrlPolicy.isAllowed("http://127.evil.example/v1"))
        assertFalse(UrlPolicy.isAllowed("http://127.0.0.999/v1"))
        assertTrue(UrlPolicy.isAllowed("http://127.0.0.2:11434/v1"))
        assertFalse(UrlPolicy.isAllowed("ftp://localhost/v1"))
        assertFalse(UrlPolicy.isAllowed("not a url"))
    }

    @Test
    fun `an insecure base url is rejected before any request`() {
        val thrown = assertThrows(LlmException::class.java) {
            LlmClient(OpenAiCompatProtocol, config("http://example.com/v1"), "").complete("prompt")
        }
        assertTrue(thrown.message!!.contains("https"))
    }

    @Test
    fun `model discovery parses openai and ollama payloads`() {
        assertEquals(
            listOf("llama3", "qwen2"),
            ModelDiscovery.parseModelIds("""{"data":[{"id":"llama3"},{"id":"qwen2"}]}"""),
        )
        assertEquals(
            listOf("llama3:latest"),
            ModelDiscovery.parseModelIds("""{"models":[{"name":"llama3:latest"}]}"""),
        )
        assertEquals(emptyList<String>(), ModelDiscovery.parseModelIds("""{"data":[]}"""))
    }

    @Test
    fun `the openai compatible request omits authorization when the api key is blank`() {
        val spec = OpenAiCompatProtocol.buildRequest(config("http://127.0.0.1:11434/v1"), "", "p", 10, 0.2)
        assertFalse(spec.headers.containsKey("Authorization"))
        assertEquals("http://127.0.0.1:11434/v1/chat/completions", spec.url)
    }

    @Test
    fun `list models rejects a missing base url`() {
        val thrown = assertThrows(LlmException::class.java) {
            LlmClient(OpenAiCompatProtocol, config(""), "").listModels()
        }
        assertTrue(thrown.message!!.contains("Base URL"))
    }

    @Test
    fun `complete aborts an in-flight request when the indicator is cancelled`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                Thread.sleep(3000)
            } catch (_: InterruptedException) {
            }
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        try {
            val port = server.address.port
            val client = LlmClient(OpenAiCompatProtocol, config("http://127.0.0.1:$port/v1"), "key")
            val indicator = ProgressIndicatorBase()
            val future = CompletableFuture.supplyAsync { client.complete("prompt", indicator = indicator) }
            Thread.sleep(300)
            indicator.cancel()
            val thrown = assertThrows(ExecutionException::class.java) { future.get(5, TimeUnit.SECONDS) }
            assertTrue(thrown.cause is ProcessCanceledException)
        } finally {
            server.stop(0)
        }
    }
}
