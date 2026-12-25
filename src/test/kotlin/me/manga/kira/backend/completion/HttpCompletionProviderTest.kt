package me.manga.kira.backend.completion

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import me.manga.kira.backend.completion.domain.CompletionOutcome
import me.manga.kira.backend.completion.domain.InvalidProviderResponseException
import me.manga.kira.backend.completion.domain.ProviderUnavailableException
import me.manga.kira.backend.completion.infrastructure.HttpCompletionProvider
import me.manga.kira.backend.config.KiraCompletionProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.test.util.ReflectionTestUtils
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

class HttpCompletionProviderTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { it.start() }

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun `posts bounded JSON with bearer credential and parses result`() {
        val requestBody = AtomicReference<String>()
        val authorization = AtomicReference<String>()
        server.createContext("/complete") { exchange ->
            requestBody.set(exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8))
            authorization.set(exchange.requestHeaders.getFirst("Authorization"))
            val response = "{\"result\":\"provider answer\"}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        val provider = provider(maxResultLength = 100)
        try {
            val outcome = provider.complete("sensitive prompt", "model-1") as CompletionOutcome.Success

            assertEquals("provider answer", outcome.result)
            assertEquals("Bearer unit-test-provider-key", authorization.get())
            assertEquals("model-1", ObjectMapper().readTree(requestBody.get()).path("model").asText())
            assertFalse(requestBody.get().contains("unit-test-provider-key"))
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `oversized or malformed provider responses are rejected`() {
        server.createContext("/complete") { exchange ->
            val response = "{\"result\":\"${"x".repeat(70_000)}\"}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val provider = provider(maxResultLength = 1)
        try {
            assertThrows<InvalidProviderResponseException> { provider.complete("prompt", "model") }
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `truncated response body IOException maps to ProviderUnavailableException`() {
        server.createContext("/complete") { exchange ->
            exchange.sendResponseHeaders(200, 1024L)
            exchange.responseBody.write("{\"result\":\"partial".toByteArray(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            exchange.close()
        }

        val provider = provider(maxResultLength = 100)
        try {
            assertThrows<ProviderUnavailableException> { provider.complete("prompt", "model") }
        } finally {
            provider.shutdown()
        }
    }

    @Test
    fun `stalled response body times out within configured timeout and maps to ProviderUnavailableException`() {
        val release = CountDownLatch(1)
        server.createContext("/complete") { exchange ->
            exchange.sendResponseHeaders(200, 1024L)
            exchange.responseBody.write("{\"result\":\"".toByteArray(StandardCharsets.UTF_8))
            exchange.responseBody.flush()
            release.await(5, TimeUnit.SECONDS)
            exchange.close()
        }

        val provider = provider(maxResultLength = 100, timeout = Duration.ofMillis(300))
        try {
            assertThrows<ProviderUnavailableException> { provider.complete("prompt", "model") }
        } finally {
            release.countDown()
            provider.shutdown()
        }
    }

    @Test
    fun `bean is registered only when completions are enabled with http provider and closes client on destroy`() {
        val runner =
            ApplicationContextRunner()
                .withBean(KiraCompletionProperties::class.java, Supplier { KiraCompletionProperties() })
                .withBean(ObjectMapper::class.java, Supplier { ObjectMapper() })
                .withUserConfiguration(HttpCompletionProvider::class.java)

        runner.withPropertyValues("kira.completion.enabled=false").run { context ->
            assertTrue(context.getBeansOfType(HttpCompletionProvider::class.java).isEmpty())
        }
        runner.withPropertyValues("kira.completion.enabled=true", "kira.completion.provider=echo").run { context ->
            assertTrue(context.getBeansOfType(HttpCompletionProvider::class.java).isEmpty())
        }

        lateinit var httpClient: HttpClient
        runner.withPropertyValues("kira.completion.enabled=true").run { context ->
            val bean = context.getBean(HttpCompletionProvider::class.java)
            httpClient = ReflectionTestUtils.getField(bean, "client") as HttpClient
            assertFalse(httpClient.isTerminated)
        }
        assertTrue(httpClient.isTerminated, "context shutdown must invoke @PreDestroy and close HttpClient")
    }

    private fun provider(maxResultLength: Int, timeout: Duration = Duration.ofSeconds(5)): HttpCompletionProvider = HttpCompletionProvider(
        KiraCompletionProperties(
            endpoint = "http://127.0.0.1:${server.address.port}/complete",
            apiKey = "unit-test-provider-key",
            maxResultLength = maxResultLength,
            timeout = timeout,
        ),
        ObjectMapper(),
    )
}
