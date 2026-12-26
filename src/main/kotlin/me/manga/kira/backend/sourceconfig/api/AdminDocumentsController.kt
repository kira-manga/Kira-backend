package me.manga.kira.backend.sourceconfig.api

import jakarta.servlet.http.HttpServletResponse
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.security.AuthenticatedUser
import me.manga.kira.backend.sourceconfig.api.dto.DocumentSummaryResponse
import me.manga.kira.backend.sourceconfig.api.dto.DocumentValidationResponse
import me.manga.kira.backend.sourceconfig.api.dto.PublishResponse
import me.manga.kira.backend.sourceconfig.application.NoPublishedDocumentException
import me.manga.kira.backend.sourceconfig.application.SourceAdminService
import me.manga.kira.backend.sourceconfig.application.SourceCatalogQueryService
import org.springframework.http.HttpHeaders
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.util.MultiValueMap
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Admin document-snapshot endpoints (PLAN §4.3) — `ROLE_ADMIN` only. `GET /{revision}` returns the EXACT
 * stored canonical bytes as the body (the same raw-bytes contract as the public endpoint) with metadata
 * in headers only — deliberately NOT a JSON envelope, which would break the serve-stored-bytes/checksum
 * guarantee (PLAN §4.3/§S3). `GET /latest/manifest` returns the authoritative latest published signed
 * manifest bypassing public client cohort pinning.
 */
@RestController
@RequestMapping("/api/v1/admin/documents")
class AdminDocumentsController(
    private val sourceAdminService: SourceAdminService,
    private val documentResponseWriter: DocumentResponseWriter,
    private val stepUp: AdminStepUpService,
    private val sourceCatalogQueryService: SourceCatalogQueryService,
    private val sourceCatalogV2ResponseWriter: SourceCatalogV2ResponseWriter,
) {

    @GetMapping
    fun list(@RequestParam parameters: MultiValueMap<String, String>, response: HttpServletResponse): List<DocumentSummaryResponse> {
        val page = AdminHistoryParameters.parse(parameters, Long.MAX_VALUE)
        val window = sourceAdminService.listDocuments(page.size, page.beforeRevision)
        window.nextBeforeRevision?.let { response.setHeader(AdminHistoryParameters.NEXT_BEFORE_HEADER, it.toString()) }
        return window.items.map { DocumentSummaryResponse.of(it) }
    }

    @GetMapping("/latest/manifest")
    fun getLatestManifest(
        @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
        response: HttpServletResponse,
    ) {
        val catalog = sourceCatalogQueryService.latestManifest() ?: throw NoPublishedDocumentException()
        sourceCatalogV2ResponseWriter.writeManifest(catalog, ifNoneMatch, response, cacheable = false)
    }

    @GetMapping("/{revision}")
    fun getRaw(
        @PathVariable revision: Long,
        @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) ifNoneMatch: String?,
        response: HttpServletResponse,
    ) = documentResponseWriter.write(sourceAdminService.getDocument(revision), ifNoneMatch, cacheable = false, response = response)

    @PostMapping("/validate")
    fun validateCandidate(): DocumentValidationResponse = DocumentValidationResponse.of(sourceAdminService.validateCandidateDocument())

    @PostMapping("/republish")
    fun republish(
        @RequestHeader(name = AdminStepUpService.HEADER, required = false) proof: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): PublishResponse {
        stepUp.requireSourceMutation(admin.id, proof)
        return PublishResponse.of(sourceAdminService.republish(admin.id))
    }
}
