package me.manga.kira.backend.complaint.api

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import me.manga.kira.backend.complaint.application.AdminComplaintService
import me.manga.kira.backend.complaint.application.ComplaintBatchTarget
import me.manga.kira.backend.complaint.application.ComplaintMutationResult
import me.manga.kira.backend.complaint.domain.ComplaintAdminSearchCriteria
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintOwnership
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.security.AuthenticatedUser
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@RequestMapping("/api/v1/admin/complaints")
class AdminComplaintController(private val service: AdminComplaintService, private val stepUp: AdminStepUpService, private val wire: ComplaintWireSupport) {
    @PostMapping("/search")
    fun search(request: HttpServletRequest, @AuthenticationPrincipal admin: AuthenticatedUser): ResponseEntity<ByteArray> = handleAdminCall {
        wire.requireContractHeader(request)
        val body = wire.parseStrictObject(request, MAX_SEARCH_OR_BATCH_BYTES)
        wire.requireOnlyKeys(body, SEARCH_KEYS)
        val parsed = parseSearchRequest(body)
        val page = service.adminSearch(admin.id, parsed.criteria, parsed.cursor)
        val envelope = wire.newObjectNode().apply {
            set<ArrayNode>(
                "items",
                wire.newArrayNode().apply { page.items.forEach { add(wire.adminItemNode(it)) } },
            )
            if (page.nextCursor == null) putNull("nextCursor") else put("nextCursor", page.nextCursor)
        }
        wire.jsonResponse(HttpStatus.OK, envelope)
    }

    @GetMapping("/stats")
    fun stats(request: HttpServletRequest, @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?): ResponseEntity<ByteArray> =
        handleAdminCall {
            wire.requireContractHeader(request)
            val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
            wire.jsonResponse(HttpStatus.OK, wire.statsNode(service.adminStats(scopeId)))
        }

    @GetMapping("/{id}")
    fun detail(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
    ): ResponseEntity<ByteArray> = handleAdminCall {
        wire.requireContractHeader(request)
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val record = service.adminDetail(complaintId, scopeId)
        val etag = if (record.kind == ComplaintKind.NOTICE) null else record.actionTag
        wire.jsonResponse(HttpStatus.OK, wire.adminItemNode(record), etag = etag)
    }

    @PatchMapping("/{id}/content")
    fun editContent(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable id: String,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): ResponseEntity<ByteArray> = handleAdminMutation(request, response) {
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val body = wire.parseStrictObject(request, MAX_SINGLE_MUTATION_BYTES)
        val parsed = parseContentEditBody(body)
        consumeModerationStepUp(request, response, admin)
        service.adminEditContent(
            adminId = admin.id,
            id = complaintId,
            dataScopeId = scopeId,
            idempotencyKey = idempotencyKey,
            expectedVersion = expectedVersion,
            type = parsed.type,
            subject = parsed.subject,
            body = parsed.body,
        )
    }

    @PatchMapping("/{id}/status")
    fun changeStatus(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable id: String,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): ResponseEntity<ByteArray> = handleAdminMutation(request, response) {
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val body = wire.parseStrictObject(request, MAX_SINGLE_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("status"))
        val status = parseEnum<ComplaintStatus>(wire.requiredString(body, "status"))
        if (status !in ComplaintTextRules.ADMIN_MUTABLE_STATUSES) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        consumeModerationStepUp(request, response, admin)
        service.adminChangeStatus(admin.id, complaintId, scopeId, idempotencyKey, expectedVersion, status)
    }

    @PatchMapping("/{id}/closure")
    fun close(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable id: String,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): ResponseEntity<ByteArray> = handleAdminMutation(request, response) {
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val body = wire.parseStrictObject(request, MAX_SINGLE_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("reason"))
        val reason = ComplaintTextRules.normalizeClosureReason(wire.requiredString(body, "reason"))
        consumeModerationStepUp(request, response, admin)
        service.adminClose(admin.id, complaintId, scopeId, idempotencyKey, expectedVersion, reason)
    }

    @DeleteMapping("/{id}")
    fun delete(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @PathVariable id: String,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): ResponseEntity<ByteArray> = handleAdminMutation(request, response) {
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val rawBody = wire.readBoundedBytes(request, 0)
        if (rawBody.isNotEmpty()) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        consumeModerationStepUp(request, response, admin)
        service.adminDelete(admin.id, complaintId, scopeId, idempotencyKey, expectedVersion)
    }

    @PostMapping("/batch")
    fun batch(
        request: HttpServletRequest,
        response: HttpServletResponse,
        @RequestParam(name = "dataScopeId", required = false) rawScopeId: String?,
        @AuthenticationPrincipal admin: AuthenticatedUser,
    ): ResponseEntity<ByteArray> = handleAdminMutation(request, response) {
        if (request.getHeaders(HttpHeaders.IF_MATCH).hasMoreElements()) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val scopeId = ComplaintTextRules.parseScopeId(rawScopeId.orEmpty())
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val body = wire.parseStrictObject(request, MAX_SEARCH_OR_BATCH_BYTES)
        val parsed = parseBatchRequest(body)
        consumeModerationStepUp(request, response, admin)
        if (parsed.action == "STATUS") {
            service.adminBatchStatus(admin.id, scopeId, idempotencyKey, requireNotNull(parsed.status), parsed.targets)
        } else {
            service.adminBatchDelete(admin.id, scopeId, idempotencyKey, parsed.targets)
        }
    }

    private fun handleAdminCall(block: () -> ResponseEntity<ByteArray>): ResponseEntity<ByteArray> = try {
        block()
    } catch (ex: ComplaintDomainException) {
        wire.problemResponse(ex)
    }

    private fun handleAdminMutation(
        request: HttpServletRequest,
        response: HttpServletResponse,
        execute: () -> ComplaintMutationResult,
    ): ResponseEntity<ByteArray> = try {
        wire.requireContractHeader(request)
        val result = execute()
        wire.mutationResponse(
            result,
            includeContractHeader = !response.containsHeader(ComplaintWireSupport.CONTRACT_HEADER),
        )
    } catch (ex: ComplaintDomainException) {
        wire.problemResponse(
            ex,
            includeContractHeader = !response.containsHeader(ComplaintWireSupport.CONTRACT_HEADER),
        )
    }

    private fun consumeModerationStepUp(request: HttpServletRequest, response: HttpServletResponse, admin: AuthenticatedUser): UUID {
        val grantId = stepUp.consumeComplaintModerationMutation(admin.id, wire.singleHeader(request, AdminStepUpService.HEADER))
            ?: throw ComplaintDomainException(HttpStatus.UNAUTHORIZED, "ADMIN_STEP_UP_REQUIRED")
        response.setHeader(ComplaintWireSupport.CONTRACT_HEADER, ComplaintWireSupport.CONTRACT_VERSION)
        response.setHeader(AdminStepUpService.CONSUMED_HEADER, "true")
        response.setHeader(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, grantId.toString())
        return grantId
    }

    private fun parseSearchRequest(body: ObjectNode): ParsedSearch {
        val scopeId = ComplaintTextRules.parseScopeId(wire.requiredString(body, "dataScopeId"))
        val rawText = if (body.has("text")) wire.requiredString(body, "text") else ""
        val text = ComplaintTextRules.normalizeSearchText(rawText)
        val status = wire.optionalNullableString(body, "status")?.let { parseEnum<ComplaintStatus>(it) }
        val type = wire.optionalNullableString(body, "type")?.let { parseEnum<ComplaintType>(it) }
        val ownership = wire.optionalNullableString(body, "ownership")?.let { parseEnum<ComplaintOwnership>(it) }
        val updatedFrom = wire.optionalNullableString(body, "updatedFrom")?.let(ComplaintTextRules::parseUtcInstant)
        val updatedBefore = wire.optionalNullableString(body, "updatedBefore")?.let(ComplaintTextRules::parseUtcInstant)
        if (updatedFrom != null && updatedBefore != null && !updatedFrom.isBefore(updatedBefore)) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val sort = if (body.has("sort")) wire.requiredString(body, "sort") else "UPDATED_DESC"
        if (sort != "UPDATED_DESC") throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val limit = if (body.has("limit")) {
            val value = wire.requiredLong(body, "limit")
            if (value !in 1L..50L) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            value.toInt()
        } else {
            50
        }
        val cursor = wire.optionalNullableString(body, "cursor")
        return ParsedSearch(
            criteria = ComplaintAdminSearchCriteria(scopeId, text, status, type, ownership, updatedFrom, updatedBefore, limit),
            cursor = cursor,
        )
    }

    private fun parseContentEditBody(body: ObjectNode): ParsedContentEdit {
        val keys = body.fieldNames().asSequence().toSet()
        return when (keys) {
            setOf("body") -> ParsedContentEdit(
                type = null,
                subject = null,
                body = ComplaintTextRules.normalizeBody(wire.requiredString(body, "body")),
            )

            setOf("type", "subject", "body") -> ParsedContentEdit(
                type = parseEnum<ComplaintType>(wire.requiredString(body, "type")),
                subject = ComplaintTextRules.normalizeSubject(wire.requiredString(body, "subject")),
                body = ComplaintTextRules.normalizeBody(wire.requiredString(body, "body")),
            )

            else -> throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
    }

    private fun parseBatchRequest(body: ObjectNode): ParsedBatch {
        wire.requireOnlyKeys(body, setOf("action", "status", "targets"))
        val (action, status) = parseBatchAction(body)
        val targetsNode = body.get("targets") as? ArrayNode
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        if (targetsNode.size() !in 1..AdminComplaintService.MAX_BATCH_TARGETS) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val rawTargets = parseRawBatchTargets(targetsNode)
        if (rawTargets.any { it.second == null }) {
            throw ComplaintDomainException(HttpStatus.PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED")
        }
        val checked = rawTargets.map { (targetId, tag) ->
            val version = ComplaintTextRules.parseActionTagVersion(targetId, requireNotNull(tag))
                ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            ComplaintBatchTarget(targetId, version)
        }
        return ParsedBatch(action, status, checked)
    }

    private fun parseBatchAction(body: ObjectNode): Pair<String, ComplaintStatus?> {
        val action = wire.requiredString(body, "action")
        val status = when (action) {
            "STATUS" -> {
                val parsed = parseEnum<ComplaintStatus>(wire.requiredString(body, "status"))
                if (parsed !in ComplaintTextRules.ADMIN_MUTABLE_STATUSES) {
                    throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
                }
                parsed
            }

            "DELETE" -> {
                if (body.has("status")) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
                null
            }

            else -> throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        return action to status
    }

    private fun parseRawBatchTargets(targetsNode: ArrayNode): List<Pair<UUID, String?>> {
        val seen = HashSet<UUID>(targetsNode.size())
        return targetsNode.map { element ->
            val obj = element as? ObjectNode ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            wire.requireOnlyKeys(obj, setOf("id", "actionTag"))
            val id = ComplaintTextRules.parseCanonicalUuid(wire.requiredString(obj, "id"))
            if (!seen.add(id)) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            val tagNode = obj.get("actionTag")
            val tag = when {
                tagNode == null -> null
                tagNode.isTextual -> tagNode.textValue()
                else -> throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            }
            id to tag
        }
    }

    private inline fun <reified E : Enum<E>> parseEnum(raw: String): E = enumValues<E>().firstOrNull { it.name == raw }
        ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")

    private data class ParsedSearch(val criteria: ComplaintAdminSearchCriteria, val cursor: String?)

    private data class ParsedContentEdit(val type: ComplaintType?, val subject: String?, val body: String)

    private data class ParsedBatch(val action: String, val status: ComplaintStatus?, val targets: List<ComplaintBatchTarget>)

    private companion object {
        const val MAX_SINGLE_MUTATION_BYTES = 16 * 1024
        const val MAX_SEARCH_OR_BATCH_BYTES = 32 * 1024
        val SEARCH_KEYS = setOf(
            "dataScopeId",
            "text",
            "status",
            "type",
            "ownership",
            "updatedFrom",
            "updatedBefore",
            "sort",
            "limit",
            "cursor",
        )
    }
}
