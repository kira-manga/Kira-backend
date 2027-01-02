package me.manga.kira.backend.sourceconfig.api

import kotlinx.coroutines.runBlocking
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.common.exception.GatewayTimeoutException
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.common.exception.ValidationFailedException
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.domain.model.FieldSpec
import me.manga.kira.backend.sourceconfig.domain.model.TransformSpec
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import me.manga.kira.backend.sourceconfig.validation.ValidationCodes
import me.manga.kira.backend.sourceconfig.validation.rules.ComplexityRules
import me.manga.kira.backend.sourceconfig.validation.rules.FieldRules
import me.manga.kira.source.contracts.SourceChapter
import me.manga.kira.source.contracts.SourceDetails
import me.manga.kira.source.contracts.SourceEngineResult
import me.manga.kira.source.contracts.SourcePage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Timeout(10)
class SourcePreviewControllerTest {
    @Test
    fun `preview rejects over-complex source before invoking the engine`() {
        val headers = (1..(ComplexityRules.MAX_COLLECTION_ENTRIES + 1)).associate { "X-Header-$it" to "v" }
        val complex = SourceConfigFixtures.validGenericSource("OverComplex").copy(headers = headers)
        val invoked = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        val controller =
            SourcePreviewController(
                timeout = Duration.ofSeconds(1),
                executor = executor,
                executeEngine = { _, _ ->
                    invoked.set(true)
                    SourcePreviewController.PreviewExecution(SourceEngineResult.Success(emptyList<Any>()), null)
                },
            )
        try {
            val failure =
                assertThrows<ValidationFailedException> {
                    runBlocking {
                        controller.preview(
                            SourcePreviewRequest(
                                sourceJson = SourceConfigParser.canonicalSource(complex),
                                operation = "home",
                            ),
                        )
                    }
                }
            assertEquals(422, failure.status.value())
            assertTrue(failure.errors.any { it.code == ValidationCodes.SOURCE_COMPLEXITY_EXCEEDED })
            assertFalse(invoked.get())
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `preview rejects invalid or oversized regex transforms via FieldRules before invoking the engine`() {
        val oversizedPattern = "a".repeat(FieldRules.MAX_REGEX_PATTERN_LENGTH + 1)
        val badRegexSource =
            SourceConfigFixtures.validGenericSource("BadRegexPreview").copy(
                fields =
                mapOf(
                    "item.title" to
                        FieldSpec(
                            path = "title",
                            transform = listOf(TransformSpec(fn = "regex-replace", args = mapOf("pattern" to oversizedPattern, "replacement" to ""))),
                        ),
                ),
            )
        val invoked = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor()
        val controller =
            SourcePreviewController(
                timeout = Duration.ofSeconds(1),
                executor = executor,
                executeEngine = { _, _ ->
                    invoked.set(true)
                    SourcePreviewController.PreviewExecution(SourceEngineResult.Success(emptyList<Any>()), null)
                },
            )
        try {
            val failure =
                assertThrows<ValidationFailedException> {
                    runBlocking {
                        controller.preview(
                            SourcePreviewRequest(
                                sourceJson = SourceConfigParser.canonicalSource(badRegexSource),
                                operation = "home",
                            ),
                        )
                    }
                }
            assertEquals(422, failure.status.value())
            assertTrue(failure.errors.any { it.code == ValidationCodes.FIELD_REGEX_INVALID })
            assertFalse(invoked.get())
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `preview cancels worker task and returns 504 on timeout`() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-preview-timeout").apply { isDaemon = true }
        }
        val controller =
            SourcePreviewController(
                timeout = Duration.ofMillis(100),
                executor = executor,
                executeEngine = { _, _ ->
                    started.countDown()
                    try {
                        Thread.sleep(5_000)
                    } catch (_: InterruptedException) {
                        interrupted.countDown()
                        Thread.currentThread().interrupt()
                    }
                    SourcePreviewController.PreviewExecution(SourceEngineResult.Success(emptyList<Any>()), null)
                },
            )
        try {
            val source = SourceConfigFixtures.validGenericSource("SlowPreview")
            val failure =
                assertThrows<GatewayTimeoutException> {
                    runBlocking {
                        controller.preview(
                            SourcePreviewRequest(
                                sourceJson = SourceConfigParser.canonicalSource(source),
                                operation = "home",
                            ),
                        )
                    }
                }
            assertEquals(504, failure.status.value())
            assertEquals("PREVIEW_TIMEOUT", failure.code)
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(interrupted.await(2, TimeUnit.SECONDS), "timed-out preview worker must be cancelled")
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun `preview returns 503 when bounded executor capacity is exhausted`() {
        val release = CountDownLatch(1)
        val executor =
            ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(1),
                ThreadPoolExecutor.AbortPolicy(),
            )
        val controller =
            SourcePreviewController(
                timeout = Duration.ofSeconds(1),
                executor = executor,
                executeEngine = { _, _ ->
                    SourcePreviewController.PreviewExecution(SourceEngineResult.Success(emptyList<Any>()), null)
                },
            )
        try {
            executor.submit { release.await(5, TimeUnit.SECONDS) }
            executor.submit { release.await(5, TimeUnit.SECONDS) }
            val source = SourceConfigFixtures.validGenericSource("SaturatedPreview")
            val failure =
                assertThrows<ServiceUnavailableException> {
                    runBlocking {
                        controller.preview(
                            SourcePreviewRequest(
                                sourceJson = SourceConfigParser.canonicalSource(source),
                                operation = "home",
                            ),
                        )
                    }
                }
            assertEquals(503, failure.status.value())
            assertEquals("PREVIEW_CAPACITY_EXHAUSTED", failure.code)
        } finally {
            release.countDown()
            controller.shutdown()
        }
    }

    @Test
    fun `preview executes details chapters and pages offline against caller-supplied responseBody`() {
        val controller = SourcePreviewController()
        try {
            val base = SourceConfigFixtures.validGenericSource("OfflinePreview")
            val source =
                base.copy(
                    endpoints =
                    base.endpoints +
                        mapOf(
                            "details" to EndpointSpec(url = "{baseUrl}/api/manga/{id}", format = "json"),
                            "chapters" to EndpointSpec(url = "{baseUrl}/api/manga/{id}/chapters", format = "json", root = "chapters"),
                            "pages" to EndpointSpec(url = "{baseUrl}/api/chapters/{chapterId}/pages", format = "json", root = "pages"),
                        ),
                    fields =
                    mapOf(
                        "detail.title" to FieldSpec(path = "title"),
                        "detail.description" to FieldSpec(path = "synopsis"),
                        "chapter.number" to FieldSpec(path = "num"),
                        "chapter.url" to FieldSpec(path = "url"),
                        "page.image" to FieldSpec(path = "img"),
                    ),
                )
            val sourceJson = SourceConfigParser.canonicalSource(source)

            val detailsResp =
                runBlocking {
                    controller.preview(
                        SourcePreviewRequest(
                            sourceJson = sourceJson,
                            operation = "details",
                            itemUrl = "https://example.com/manga/42",
                            responseBody = """{"title":"Solo Sample","synopsis":"Offline test"}""",
                        ),
                    )
                }
            assertTrue(detailsResp.success)
            val details = detailsResp.output as SourceDetails
            assertEquals("Solo Sample", details.title)
            assertEquals("Offline test", details.description)
            assertEquals("https://example.com/api/manga/42", detailsResp.request?.url)

            val chaptersResp =
                runBlocking {
                    controller.preview(
                        SourcePreviewRequest(
                            sourceJson = sourceJson,
                            operation = "chapters",
                            itemUrl = "https://example.com/manga/42",
                            responseBody = """{"chapters":[{"num":"1","url":"https://example.com/ch/101"}]}""",
                        ),
                    )
                }
            assertTrue(chaptersResp.success)
            @Suppress("UNCHECKED_CAST")
            val chapters = chaptersResp.output as List<SourceChapter>
            assertEquals(1, chapters.size)
            assertEquals("1", chapters.single().number)
            assertEquals("https://example.com/api/manga/42/chapters", chaptersResp.request?.url)

            val pagesResp =
                runBlocking {
                    controller.preview(
                        SourcePreviewRequest(
                            sourceJson = sourceJson,
                            operation = "pages",
                            itemUrl = "https://example.com/manga/42",
                            chapterUrl = "https://example.com/ch/101",
                            responseBody = """{"pages":[{"img":"https://img.example.com/1.jpg"},{"img":"https://img.example.com/2.jpg"}]}""",
                        ),
                    )
                }
            assertTrue(pagesResp.success)
            @Suppress("UNCHECKED_CAST")
            val pages = pagesResp.output as List<SourcePage>
            assertEquals(listOf("https://img.example.com/1.jpg", "https://img.example.com/2.jpg"), pages.map { it.url })
            assertEquals("https://example.com/api/chapters/101/pages", pagesResp.request?.url)

            val unsupported =
                assertThrows<BadRequestException> {
                    runBlocking {
                        controller.preview(
                            SourcePreviewRequest(sourceJson = sourceJson, operation = "unknown-op"),
                        )
                    }
                }
            assertEquals("INVALID_PREVIEW_OPERATION", unsupported.code)
        } finally {
            controller.shutdown()
        }
    }
}
