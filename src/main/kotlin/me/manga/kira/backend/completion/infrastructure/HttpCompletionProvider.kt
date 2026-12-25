package me.manga.kira.backend.completion.infrastructure

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.annotation.PreDestroy
import me.manga.kira.backend.completion.domain.CompletionOutcome
import me.manga.kira.backend.completion.domain.CompletionProvider
import me.manga.kira.backend.completion.domain.InvalidProviderResponseException
import me.manga.kira.backend.completion.domain.ProviderUnavailableException
import me.manga.kira.backend.config.KiraCompletionProperties
import org.springframework.boot.autoconfigure.condition.AllNestedConditions
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.ConfigurationCondition.ConfigurationPhase
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow

/**
 * Production provider adapter for a small HTTPS JSON contract: POST `{model,prompt}` and accept a
 * 2xx `{result}` response. Credentials and payloads are never logged. Transport/5xx/429 failures are
 * retryable provider-unavailable outcomes; other non-2xx responses are sanitized refusals.
 */
@Component
@Conditional(HttpCompletionProvider.EnabledCondition::class)
class HttpCompletionProvider(private val properties: KiraCompletionProperties, private val objectMapper: ObjectMapper) : CompletionProvider {
    override val name: String = "http"
    private val client = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()

    @PreDestroy
    fun shutdown() {
        client.close()
    }

    override fun complete(prompt: String, model: String): CompletionOutcome {
        val endpoint = URI(requireNotNull(properties.endpoint) { "kira.completion.endpoint is required" })
        val apiKey = requireNotNull(properties.apiKey) { "kira.completion.api-key is required" }
        val body = objectMapper.writeValueAsBytes(mapOf("model" to model, "prompt" to prompt))
        val request =
            HttpRequest
                .newBuilder(endpoint)
                .timeout(properties.timeout)
                .header("Authorization", "Bearer $apiKey")
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        val maxBytes = maxResponseBytes()
        val bodyHandler = HttpResponse.BodyHandler { info ->
            if (info.statusCode() in 200..299) {
                BoundedBytesSubscriber(maxBytes)
            } else {
                HttpResponse.BodySubscribers.mapping(HttpResponse.BodySubscribers.discarding()) { BoundedBody.Ignored }
            }
        }
        val started = System.nanoTime()
        val response = try {
            client.send(request, bodyHandler)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ProviderUnavailableException("provider call interrupted", ex)
        } catch (ex: IOException) {
            throw ProviderUnavailableException("provider transport unavailable", ex)
        }
        if (response.statusCode() == 429 || response.statusCode() >= 500) {
            throw ProviderUnavailableException("provider temporarily unavailable")
        }
        if (response.statusCode() !in 200..299) {
            return CompletionOutcome.Failure("provider rejected the request")
        }
        val bounded = extractBoundedBytes(response.body())
        val result = runCatching { objectMapper.readTree(bounded).path("result").takeIf { it.isTextual }?.asText() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: throw InvalidProviderResponseException("provider response did not contain a textual result")
        return CompletionOutcome.Success(result, elapsedMs(started))
    }

    private fun extractBoundedBytes(received: BoundedBody): ByteArray = when (received) {
        is BoundedBody.Bytes -> received.data
        BoundedBody.TooLarge -> throw InvalidProviderResponseException("provider response exceeded the configured bound")
        BoundedBody.Ignored -> throw InvalidProviderResponseException("provider response did not contain a textual result")
    }

    private fun maxResponseBytes(): Int = (properties.maxResultLength.toLong() * UTF8_MAX_BYTES_PER_CHAR + JSON_OVERHEAD_BYTES)
        .coerceAtMost(MAX_RESPONSE_BYTES.toLong())
        .toInt()

    private sealed interface BoundedBody {
        class Bytes(val data: ByteArray) : BoundedBody
        data object TooLarge : BoundedBody
        data object Ignored : BoundedBody
    }

    private class BoundedBytesSubscriber(private val maxBytes: Int) : HttpResponse.BodySubscriber<BoundedBody> {
        private val result = CompletableFuture<BoundedBody>()
        private val buffer = ByteArrayOutputStream()
        private var subscription: Flow.Subscription? = null

        override fun getBody(): CompletionStage<BoundedBody> = result

        override fun onSubscribe(subscription: Flow.Subscription) {
            this.subscription = subscription
            subscription.request(1)
        }

        override fun onNext(items: List<ByteBuffer>) {
            if (result.isDone) return
            for (item in items) {
                val remaining = item.remaining()
                if (remaining == 0) continue
                val allowed = maxBytes - buffer.size()
                if (remaining > allowed) {
                    subscription?.cancel()
                    result.complete(BoundedBody.TooLarge)
                    return
                }
                val chunk = ByteArray(remaining)
                item.get(chunk)
                buffer.write(chunk)
            }
            subscription?.request(1)
        }

        override fun onError(throwable: Throwable) {
            result.completeExceptionally(throwable)
        }

        override fun onComplete() {
            if (!result.isDone) {
                result.complete(BoundedBody.Bytes(buffer.toByteArray()))
            }
        }
    }

    internal class EnabledCondition : AllNestedConditions(ConfigurationPhase.PARSE_CONFIGURATION) {
        @ConditionalOnProperty(prefix = "kira.completion", name = ["enabled"], havingValue = "true")
        class CompletionEnabled

        @ConditionalOnProperty(
            prefix = "kira.completion",
            name = ["provider"],
            havingValue = "http",
            matchIfMissing = true,
        )
        class HttpProviderSelected
    }

    private companion object {
        val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
        const val UTF8_MAX_BYTES_PER_CHAR = 4L
        const val JSON_OVERHEAD_BYTES = 65_536L
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024

        fun elapsedMs(started: Long): Int = ((System.nanoTime() - started) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
