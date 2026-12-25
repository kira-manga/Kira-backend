package me.manga.kira.backend.tutorial.api

import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import me.manga.kira.backend.common.ApiError
import me.manga.kira.backend.common.ApiFieldError
import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.sourceconfig.api.DocumentResponseWriter
import me.manga.kira.backend.sourceconfig.api.IfNoneMatchMatcher
import me.manga.kira.backend.tutorial.application.TutorialMediaNotFoundException
import me.manga.kira.backend.tutorial.application.TutorialMediaService
import me.manga.kira.backend.tutorial.application.TutorialService
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1")
class PublicTutorialController(private val tutorials: TutorialService, private val media: TutorialMediaService, private val objectMapper: ObjectMapper) {
    @GetMapping("/tutorial-categories")
    fun categories(request: HttpServletRequest): ResponseEntity<*> = cached(
        tutorials.publicCategories().map(PublicCategoryResponse::of),
        request,
    )

    @GetMapping("/tutorials")
    fun tutorials(
        @RequestParam(required = false) category: String?,
        @RequestParam(required = false) featured: Boolean?,
        request: HttpServletRequest,
    ): ResponseEntity<*> = cached(tutorials.publicTutorials(category, featured).map(PublicTutorialResponse::of), request)

    @GetMapping("/tutorials/{slug}")
    fun tutorial(@PathVariable slug: String, request: HttpServletRequest): ResponseEntity<*> =
        cached(PublicTutorialResponse.of(tutorials.publicTutorial(slug)), request)

    @GetMapping("/tutorial-media/{id}")
    fun media(@PathVariable id: UUID, request: HttpServletRequest): ResponseEntity<*> {
        // Authorization and integrity verification have already produced these exact bounded
        // bytes, even for a matching validator. Do not reopen a path after checking its hash.
        val (metadata, bytes) = media.loadForDelivery(id)
        val cacheControl = if (metadata.published) IMMUTABLE_CACHE else "private, no-store"
        val etag = "\"${metadata.sha256}\""
        if (matches(request, metadata.sha256)) {
            return ResponseEntity.status(304).eTag(etag).header(HttpHeaders.CACHE_CONTROL, cacheControl).build<Any>()
        }
        return ResponseEntity.ok()
            .eTag(etag)
            .header(HttpHeaders.CACHE_CONTROL, cacheControl)
            .contentType(MediaType.parseMediaType(metadata.contentType))
            .contentLength(metadata.byteSize)
            .body(bytes)
    }

    @ExceptionHandler(TutorialMediaNotFoundException::class)
    fun mediaUnavailable(ex: TutorialMediaNotFoundException): ResponseEntity<ApiError> = ResponseEntity.status(ex.status)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(
            ApiError(
                title = ex.status.reasonPhrase,
                status = ex.status.value(),
                detail = ex.detail,
                errors = listOf(ApiFieldError(code = ex.code, message = ex.detail)),
            ),
        )

    private fun cached(body: Any, request: HttpServletRequest): ResponseEntity<*> {
        val bytes = objectMapper.writeValueAsBytes(body)
        val hash = Sha256.hex(bytes)
        val etag = "\"$hash\""
        if (matches(request, hash)) {
            return ResponseEntity.status(304).eTag(etag).header(HttpHeaders.CACHE_CONTROL, PUBLIC_CACHE).build<Any>()
        }
        return ResponseEntity.ok()
            .eTag(etag)
            .header(HttpHeaders.CACHE_CONTROL, PUBLIC_CACHE)
            .contentType(DocumentResponseWriter.JSON_UTF8)
            .contentLength(bytes.size.toLong())
            .body(bytes)
    }

    private fun matches(request: HttpServletRequest, opaqueTag: String): Boolean {
        val values = request.getHeaders(HttpHeaders.IF_NONE_MATCH)?.toList().orEmpty()
        val combined = if (values.isEmpty()) null else values.joinToString(", ")
        return IfNoneMatchMatcher.matches(combined, opaqueTag)
    }

    companion object {
        const val PUBLIC_CACHE = "public, max-age=60, stale-if-error=86400"
        const val IMMUTABLE_CACHE = "public, max-age=31536000, immutable"
    }
}
