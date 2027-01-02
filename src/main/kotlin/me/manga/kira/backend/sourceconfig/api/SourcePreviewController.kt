package me.manga.kira.backend.sourceconfig.api

import jakarta.annotation.PreDestroy
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import kotlinx.coroutines.runBlocking
import me.manga.kira.backend.common.ApiFieldError
import me.manga.kira.backend.common.exception.ApiException
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.common.exception.GatewayTimeoutException
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.common.exception.ValidationFailedException
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import me.manga.kira.backend.sourceconfig.validation.Findings
import me.manga.kira.backend.sourceconfig.validation.PackagedIconCatalog
import me.manga.kira.backend.sourceconfig.validation.RuleContext
import me.manga.kira.backend.sourceconfig.validation.ServerStrategyCatalog
import me.manga.kira.backend.sourceconfig.validation.rules.ComplexityRules
import me.manga.kira.backend.sourceconfig.validation.rules.FieldRules
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceDetails
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourceHeaderProvider
import me.manga.kira.source.contracts.SourceMangaRef
import me.manga.kira.source.contracts.SourceRequest
import me.manga.kira.source.contracts.SourceResponse
import me.manga.kira.source.contracts.SourceTransport
import me.manga.kira.source.engine.GenericSourceEngine
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import me.manga.kira.source.contracts.SourceConfigParser as SharedSourceConfigParser
import me.manga.kira.source.contracts.model.EndpointSpec as SharedEndpointSpec
import me.manga.kira.source.contracts.model.SourceConfig as SharedSourceConfig

/**
 * Deterministic backend preview powered by the exact shared engine artifact used by app adapters.
 * The caller supplies a saved response fixture; preview never performs server-side network access,
 * so an authored URL cannot turn the admin surface into an SSRF primitive.
 */
@RestController
@RequestMapping("/api/v1/admin/source-preview")
class SourcePreviewController internal constructor(
    private val timeout: Duration,
    private val executor: ExecutorService,
    private val executeEngine: suspend (SharedSourceConfig, SourcePreviewRequest) -> PreviewExecution,
) {
    @Autowired
    constructor() : this(
        timeout = DEFAULT_TIMEOUT,
        executor = defaultExecutor(),
        executeEngine = { config, request -> runPreview(config, request) },
    )

    @PreDestroy
    fun shutdown() {
        executor.shutdownNow()
    }

    @PostMapping
    suspend fun preview(@Valid @RequestBody request: SourcePreviewRequest): SourcePreviewResponse {
        requireByteLimit(request.sourceJson, MAX_SOURCE_JSON_BYTES, "sourceJson")
        requireByteLimit(request.responseBody, MAX_RESPONSE_BODY_BYTES, "responseBody")
        val config =
            when (val parsed = SharedSourceConfigParser.parseSource(request.sourceJson)) {
                is SourceEngineResult.Success -> parsed.value

                is SourceEngineResult.Failure ->
                    throw BadRequestException("preview source JSON is invalid.", code = "INVALID_PREVIEW_SOURCE")
            }
        if (config.engine != "generic") {
            throw BadRequestException("only generic sources can be previewed.", code = "NON_GENERIC_PREVIEW_FORBIDDEN")
        }
        validateComplexity(request.sourceJson)
        if (request.operation !in SUPPORTED_OPERATIONS) {
            throw BadRequestException("unsupported preview operation.", code = "INVALID_PREVIEW_OPERATION")
        }
        val execution = runBounded(config, request)
        return when (val result = execution.result) {
            is SourceEngineResult.Success ->
                SourcePreviewResponse(
                    success = true,
                    output = result.value,
                    error = null,
                    request =
                    execution.outgoing?.let {
                        PreviewRequestMetadata(
                            url = it.url,
                            method = it.method.name,
                            headerNames = it.headers.keys.sorted(),
                            hasFormBody = it.formBody != null,
                            hasJsonBody = it.jsonBody != null,
                        )
                    },
                )

            is SourceEngineResult.Failure ->
                SourcePreviewResponse(
                    success = false,
                    output = null,
                    error = result.error::class.simpleName ?: "SourceEngineError",
                    request = null,
                )
        }
    }

    private fun validateComplexity(sourceJson: String) {
        val backendSource = SourceConfigParser.parseCompatibleSource(sourceJson)
        val findings = Findings()
        if (!ComplexityRules.source(backendSource, findings)) {
            throw ValidationFailedException(
                findings.errors.map { ApiFieldError(code = it.code, path = it.path, message = it.message) },
                detail = "Preview source exceeds complexity limits.",
            )
        }
        FieldRules.check(backendSource, PREVIEW_RULE_CONTEXT, findings)
        if (findings.errors.isNotEmpty()) {
            throw ValidationFailedException(
                findings.errors.map { ApiFieldError(code = it.code, path = it.path, message = it.message) },
                detail = "Preview source contains invalid field rules.",
            )
        }
    }

    @Suppress("SwallowedException")
    private fun runBounded(config: SharedSourceConfig, request: SourcePreviewRequest): PreviewExecution {
        val future =
            try {
                executor.submit(Callable { runBlocking { executeEngine(config, request) } })
            } catch (_: RejectedExecutionException) {
                throw ServiceUnavailableException(
                    "Source preview capacity is temporarily exhausted.",
                    code = "PREVIEW_CAPACITY_EXHAUSTED",
                )
            }
        return try {
            future.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            throw GatewayTimeoutException(
                "Source preview timed out after ${timeout.toMillis()} ms.",
                code = "PREVIEW_TIMEOUT",
            )
        } catch (_: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw GatewayTimeoutException(
                "Source preview execution was interrupted.",
                code = "PREVIEW_TIMEOUT",
            )
        } catch (ex: ExecutionException) {
            val cause = ex.cause
            if (cause is ApiException) throw cause
            throw (cause ?: ex)
        }
    }

    private fun requireByteLimit(value: String, limit: Int, field: String) {
        if (value.toByteArray(Charsets.UTF_8).size > limit) {
            throw BadRequestException("$field exceeds its preview limit.", code = "PREVIEW_PAYLOAD_TOO_LARGE")
        }
    }

    internal data class PreviewExecution(val result: SourceEngineResult<*>, val outgoing: SourceRequest?)

    companion object {
        val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)
        private const val MAX_SOURCE_JSON_BYTES = 512 * 1024
        private const val MAX_RESPONSE_BODY_BYTES = 2 * 1024 * 1024
        private const val PREVIEW_THREADS = 4
        private const val PREVIEW_QUEUE_CAPACITY = 16
        private val SUPPORTED_OPERATIONS = setOf("home", "featured", "search", "details", "chapters", "pages")
        private val PREVIEW_RULE_CONTEXT =
            RuleContext(
                strategies = ServerStrategyCatalog(),
                iconCatalog = PackagedIconCatalog(),
                publicHeaderPlaceholderValues = emptySet(),
            )

        private fun defaultExecutor(): ExecutorService {
            val counter = AtomicInteger(1)
            val factory = ThreadFactory { runnable ->
                Thread(runnable, "source-preview-${counter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
            return ThreadPoolExecutor(
                PREVIEW_THREADS,
                PREVIEW_THREADS,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(PREVIEW_QUEUE_CAPACITY),
                factory,
                ThreadPoolExecutor.AbortPolicy(),
            )
        }

        private suspend fun runPreview(config: SharedSourceConfig, request: SourcePreviewRequest): PreviewExecution {
            val itemUrl = request.itemUrl.ifBlank { "${config.baseUrl.trimEnd('/')}/manga/1" }
            val chapterUrl = request.chapterUrl.ifBlank { "${config.baseUrl.trimEnd('/')}/chapter/1" }
            val mangaRef = SourceMangaRef(config.api, config.language, title = "", url = itemUrl, coverUrl = "")
            val chapterRef = SourceChapter(number = "1", name = "", url = chapterUrl, date = null)
            return when (request.operation) {
                "home" -> runSingleRequest(config, request) { it.home(request.page) }
                "featured" -> runSingleRequest(config, request) { it.featured(request.page) }
                "search" -> runSingleRequest(config, request) { it.search(request.query, request.page) }
                "details" -> runSingleRequest(config.copy(endpoints = config.endpoints - "chapters"), request) { it.details(mangaRef) }
                "chapters" -> runChaptersPreview(config, request, mangaRef)
                "pages" -> runSingleRequest(config, request) { it.pages(mangaRef, chapterRef) }
                else -> throw BadRequestException("unsupported preview operation.", code = "INVALID_PREVIEW_OPERATION")
            }
        }

        private suspend fun runSingleRequest(
            config: SharedSourceConfig,
            request: SourcePreviewRequest,
            invoke: suspend (GenericSourceEngine) -> SourceEngineResult<*>,
        ): PreviewExecution {
            var generated: SourceRequest? = null
            val transport =
                SourceTransport { outgoing ->
                    generated = outgoing
                    SourceResponse(
                        status = request.responseStatus,
                        body = request.responseBody,
                        finalUrl = request.finalUrl,
                    )
                }
            val engine = GenericSourceEngine(config, transport, SourceHeaderProvider { emptyMap() })
            return PreviewExecution(invoke(engine), generated)
        }

        private suspend fun runChaptersPreview(config: SharedSourceConfig, request: SourcePreviewRequest, mangaRef: SourceMangaRef): PreviewExecution {
            val chaptersEndpoint = config.endpoints["chapters"]
            if (chaptersEndpoint == null) {
                val execution = runSingleRequest(config, request) { it.details(mangaRef) }
                val mapped =
                    when (val result = execution.result) {
                        is SourceEngineResult.Success -> SourceEngineResult.Success((result.value as SourceDetails).chapters)
                        is SourceEngineResult.Failure -> result
                    }
                return PreviewExecution(mapped, execution.outgoing)
            }
            var generated: SourceRequest? = null
            var callCount = 0
            val detailsEmptyBody = emptyBodyFor(config.endpoints["details"])
            val chaptersEmptyBody = emptyBodyFor(chaptersEndpoint)
            val transport =
                SourceTransport { outgoing ->
                    callCount++
                    when (callCount) {
                        1 -> SourceResponse(status = 200, body = detailsEmptyBody, finalUrl = null)

                        2 -> {
                            generated = outgoing
                            SourceResponse(
                                status = request.responseStatus,
                                body = request.responseBody,
                                finalUrl = request.finalUrl,
                            )
                        }

                        else -> SourceResponse(status = 200, body = chaptersEmptyBody, finalUrl = null)
                    }
                }
            val engine = GenericSourceEngine(config, transport, SourceHeaderProvider { emptyMap() })
            val mapped =
                when (val result = engine.details(mangaRef)) {
                    is SourceEngineResult.Success -> SourceEngineResult.Success(result.value.chapters)
                    is SourceEngineResult.Failure -> result
                }
            return PreviewExecution(mapped, generated)
        }

        private fun emptyBodyFor(endpoint: SharedEndpointSpec?): String {
            if (endpoint == null) return "{}"
            return when {
                endpoint.format == "script-json" -> "<script id=\"${endpoint.scriptId.ifEmpty { "__NEXT_DATA__" }}\">{}</script>"
                endpoint.format == "html" || (endpoint.format.isEmpty() && endpoint.listSelector.isNotEmpty()) -> "<html></html>"
                else -> "{}"
            }
        }
    }
}

data class SourcePreviewRequest(
    @field:NotBlank val sourceJson: String = "",
    @field:NotBlank val operation: String = "",
    @field:Min(1) @field:Max(10_000) val page: Int = 1,
    @field:Size(max = 500) val query: String = "",
    @field:Min(100) @field:Max(599) val responseStatus: Int = 200,
    val responseBody: String = "",
    @field:Size(max = 2048) val finalUrl: String? = null,
    @field:Size(max = 2048) val itemUrl: String = "",
    @field:Size(max = 2048) val chapterUrl: String = "",
)

data class SourcePreviewResponse(val success: Boolean, val output: Any?, val error: String?, val request: PreviewRequestMetadata?)

data class PreviewRequestMetadata(val url: String, val method: String, val headerNames: List<String>, val hasFormBody: Boolean, val hasJsonBody: Boolean)
