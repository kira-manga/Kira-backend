package me.manga.kira.backend.sourceconfig.api

import jakarta.servlet.http.HttpServletResponse
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.sourceconfig.application.NoPublishedDocumentException
import me.manga.kira.backend.sourceconfig.application.OpenSourceRepositoryProjectionService
import me.manga.kira.backend.sourceconfig.application.SourceCatalogQueryService
import me.manga.kira.backend.sourceconfig.application.SourceNotFoundException
import me.manga.kira.backend.sourceconfig.application.TierCatalogQueryService
import me.manga.kira.backend.sourceconfig.signing.DocumentSignatureCodec
import me.manga.kira.backend.sourceconfig.signing.SourceCatalogSignatureCodec
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets

/**
 * Dedicated Catalog v3 endpoint (`/api/v3/source-config/manifest`) so `/api/v2/` stays strictly
 * `schemaVersion = 1` forever and CDN caches can never mix v2 and v3 schemas.
 */
@RestController
@RequestMapping("/api/v3/source-config")
class SourceCatalogV3Controller(
    private val tierCatalogQueryService: TierCatalogQueryService,
    private val sourceCatalogQueryService: SourceCatalogQueryService,
    private val openRepositoryProjectionService: OpenSourceRepositoryProjectionService,
    private val v2Writer: SourceCatalogV2ResponseWriter,
) {
    @GetMapping("/manifest")
    fun manifest(
        @RequestParam(name = "engineVersion", required = false, defaultValue = "2") rawEngineVersion: String,
        @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
        response: HttpServletResponse,
    ) {
        val engineVersion =
            rawEngineVersion.toIntOrNull()?.takeIf {
                it in TierCatalogQueryService.MIN_ENGINE_VERSION..TierCatalogQueryService.MAX_ENGINE_VERSION
            } ?: throw BadRequestException(
                "the 'engineVersion' query parameter must be an integer between " +
                    "${TierCatalogQueryService.MIN_ENGINE_VERSION} and ${TierCatalogQueryService.MAX_ENGINE_VERSION}.",
                code = "INVALID_ENGINE_VERSION",
            )

        val catalog = tierCatalogQueryService.latestForEngineVersion(engineVersion)
            ?: throw NoPublishedDocumentException()

        response.setHeader(HttpHeaders.ETAG, "\"${catalog.manifestChecksum}\"")
        response.setHeader(HttpHeaders.CACHE_CONTROL, V3_MANIFEST_CACHE_CONTROL)
        response.setHeader(DocumentResponseWriter.NOSNIFF_HEADER, DocumentResponseWriter.NOSNIFF_VALUE)
        response.setHeader(DocumentResponseWriter.HEADER_CONFIG_REVISION, catalog.catalogRevision.toString())
        response.setHeader(DocumentResponseWriter.HEADER_CONFIG_CHECKSUM, catalog.manifestChecksum)
        response.setHeader(DocumentResponseWriter.HEADER_SIGNATURE_FORMAT, SourceCatalogSignatureCodec.MANIFEST_FORMAT)
        response.setHeader(DocumentResponseWriter.HEADER_SIGNATURE_ALGORITHM, DocumentSignatureCodec.ALGORITHM)
        response.setHeader(DocumentResponseWriter.HEADER_SIGNING_KEY_ID, catalog.signingKeyId)
        response.setHeader(DocumentResponseWriter.HEADER_SIGNATURE, catalog.signatureBase64)
        catalog.previousCatalogRevision?.let { response.setHeader(DocumentResponseWriter.HEADER_PREVIOUS_REVISION, it.toString()) }
        catalog.previousCatalogChecksum?.let { response.setHeader(DocumentResponseWriter.HEADER_PREVIOUS_CHECKSUM, it) }
        response.setHeader(DocumentResponseWriter.HEADER_CREATED_AT, catalog.generatedAt.toString())
        response.setHeader(HEADER_CONFIG_ENGINE_TIER, catalog.engineTier.toString())

        // Early If-None-Match 304 fast-path — no body serialization or write on cache hit.
        if (IfNoneMatchMatcher.matches(ifNoneMatch, catalog.manifestChecksum)) {
            response.status = HttpStatus.NOT_MODIFIED.value()
            return
        }

        val bytes = catalog.manifestJson.toByteArray(StandardCharsets.UTF_8)
        response.status = HttpStatus.OK.value()
        response.contentType = DocumentResponseWriter.JSON_UTF8.toString()
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.outputStream.flush()
    }

    @GetMapping("/open-repository.json")
    fun openRepository(
        @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
        response: HttpServletResponse,
    ) {
        val projection = openRepositoryProjectionService.latest() ?: throw NoPublishedDocumentException()
        response.setHeader(HttpHeaders.ETAG, "\"${projection.checksum}\"")
        response.setHeader(HttpHeaders.CACHE_CONTROL, DocumentResponseWriter.CACHE_CONTROL_VALUE)
        response.setHeader(DocumentResponseWriter.NOSNIFF_HEADER, DocumentResponseWriter.NOSNIFF_VALUE)
        response.setHeader(DocumentResponseWriter.HEADER_CONFIG_REVISION, projection.catalogRevision.toString())
        response.setHeader(DocumentResponseWriter.HEADER_CONFIG_CHECKSUM, projection.checksum)

        if (IfNoneMatchMatcher.matches(ifNoneMatch, projection.checksum)) {
            response.status = HttpStatus.NOT_MODIFIED.value()
            return
        }

        val bytes = projection.json.toByteArray(StandardCharsets.UTF_8)
        response.status = HttpStatus.OK.value()
        response.contentType = DocumentResponseWriter.JSON_UTF8.toString()
        response.setContentLength(bytes.size)
        response.outputStream.write(bytes)
        response.outputStream.flush()
    }

    @GetMapping("/sources/{api}/revisions/{revision}")
    fun sourceRevision(
        @PathVariable api: String,
        @PathVariable revision: Int,
        @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
        response: HttpServletResponse,
    ) {
        val artifact = sourceCatalogQueryService.publishedArtifact(api, revision) ?: throw SourceNotFoundException(api)
        v2Writer.writeSource(artifact, ifNoneMatch, response)
    }

    companion object {
        const val V3_MANIFEST_CACHE_CONTROL = "public, max-age=60, stale-while-revalidate=300, no-transform"
        const val HEADER_CONFIG_ENGINE_TIER = "X-Config-Engine-Tier"
    }
}
