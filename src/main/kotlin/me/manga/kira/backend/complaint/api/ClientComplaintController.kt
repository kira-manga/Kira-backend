package me.manga.kira.backend.complaint.api

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import me.manga.kira.backend.complaint.application.ComplaintMetadataInput
import me.manga.kira.backend.complaint.application.ComplaintService
import me.manga.kira.backend.complaint.application.InstallationAuthService
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcome
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.complaint.domain.ComplaintType
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1")
class ClientComplaintController(
    private val authService: InstallationAuthService,
    private val service: ComplaintService,
    private val wire: ComplaintWireSupport,
) {
    @GetMapping("/complaints")
    fun history(
        request: HttpServletRequest,
        @RequestParam(name = "limit", required = false) rawLimit: String?,
        @RequestParam(name = "cursor", required = false) cursor: String?,
    ): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val limit = parseLimit(rawLimit)
        val page = service.ownerHistory(installation, limit, cursor)
        val root = wire.newObjectNode().apply {
            set<ArrayNode>(
                "notices",
                wire.newArrayNode().apply { page.notices.forEach { add(wire.ownerNoticeNode(it)) } },
            )
            set<ArrayNode>(
                "items",
                wire.newArrayNode().apply { page.items.forEach { add(wire.ownerItemNode(it)) } },
            )
            if (page.nextCursor == null) putNull("nextCursor") else put("nextCursor", page.nextCursor)
        }
        wire.jsonResponse(HttpStatus.OK, root)
    }

    @GetMapping("/complaints/{id}")
    fun detail(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val complaintId = ComplaintTextRules.parseCanonicalUuid(id)
        val record = service.ownerDetail(installation, complaintId)
        if (record.kind == ComplaintKind.NOTICE) {
            wire.jsonResponse(HttpStatus.OK, wire.ownerNoticeNode(record))
        } else {
            wire.jsonResponse(HttpStatus.OK, wire.ownerItemNode(record), etag = record.actionTag)
        }
    }

    @PostMapping("/complaints")
    fun createReport(request: HttpServletRequest): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val body = wire.parseStrictObject(request, MAX_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("id", "type", "subject", "body", "metadata"))
        val clientId = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "id"))
        val type = parseType(wire.requiredString(body, "type"))
        val subject = ComplaintTextRules.normalizeSubject(wire.requiredString(body, "subject"))
        val text = ComplaintTextRules.normalizeBody(wire.requiredString(body, "body"))
        val metadata = parseMetadata(body)
        val result = service.ownerCreateReport(installation, idempotencyKey, clientId, type, subject, text, metadata)
        wire.mutationResponse(result)
    }

    @PostMapping("/complaints/{id}/replies")
    fun createReply(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val parentId = ComplaintTextRules.parseCanonicalUuid(id)
        val body = wire.parseStrictObject(request, MAX_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("id", "body", "metadata"))
        val clientId = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "id"))
        val text = ComplaintTextRules.normalizeBody(wire.requiredString(body, "body"))
        val metadata = parseMetadata(body)
        val result = service.ownerCreateReply(installation, idempotencyKey, parentId, clientId, text, metadata)
        wire.mutationResponse(result)
    }

    @PatchMapping("/complaints/{id}/content")
    fun editContent(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val complaintId = ComplaintTextRules.parseUuidV4(id)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val body = wire.parseStrictObject(request, MAX_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("subject", "body"))
        val subject = if (body.has("subject")) {
            ComplaintTextRules.normalizeSubject(wire.requiredString(body, "subject"))
        } else {
            null
        }
        val text = ComplaintTextRules.normalizeBody(wire.requiredString(body, "body"))
        val result = service.ownerEditContent(installation, idempotencyKey, complaintId, expectedVersion, subject, text)
        wire.mutationResponse(result)
    }

    @DeleteMapping("/complaints/{id}")
    fun delete(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val idempotencyKey = wire.requireIdempotencyKey(request)
        val complaintId = ComplaintTextRules.parseUuidV4(id)
        val expectedVersion = wire.requireIfMatchVersion(request, complaintId)
        val rawBody = wire.readBoundedBytes(request, 0)
        if (rawBody.isNotEmpty()) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val result = service.ownerDelete(installation, idempotencyKey, complaintId, expectedVersion)
        wire.mutationResponse(result)
    }

    @PostMapping("/complaint-operations/status")
    fun operationStatus(request: HttpServletRequest): ResponseEntity<ByteArray> = handle {
        val installation = authService.authenticateBearer(wire.singleHeader(request, HttpHeaders.AUTHORIZATION))
        val body = wire.parseStrictObject(request, MAX_MUTATION_BYTES)
        wire.requireOnlyKeys(body, setOf("operation", "key", "targetIds", "fingerprint"))
        val operation = wire.requiredString(body, "operation")
        if (operation !in ALLOWED_OPERATIONS) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val key = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "key"))
        val targetsNode = body.get("targetIds") as? ArrayNode
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val targetIds = targetsNode.map { elem ->
            if (!elem.isTextual) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            ComplaintTextRules.parseCanonicalUuid(elem.textValue()).toString()
        }
        val fingerprint = wire.requiredString(body, "fingerprint")
        val record = service.ownerOperationStatus(installation, operation, key, targetIds, fingerprint)
        val outcome = record.result
        val responseNode = wire.newObjectNode().apply {
            put("outcome", outcome.outcome.name)
            put("originalStatus", outcome.originalStatus)
            if (outcome.outcome == ComplaintIdempotencyOutcome.REJECTED) {
                put("problemCode", requireNotNull(outcome.problemCode))
            } else {
                outcome.responseLocation?.let { put("location", it) }
                outcome.responseEtag?.let { put("etag", it) }
                outcome.responseBody?.let { set<com.fasterxml.jackson.databind.JsonNode>("body", wire.readTree(it)) }
            }
        }
        wire.jsonResponse(HttpStatus.OK, responseNode)
    }

    private fun parseLimit(raw: String?): Int {
        if (raw == null) return 50
        if (raw.isEmpty() || raw.any { it !in '0'..'9' }) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val parsed = raw.toIntOrNull() ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        if (parsed !in 1..50) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        return parsed
    }

    private fun parseType(raw: String): ComplaintType =
        ComplaintType.entries.firstOrNull { it.name == raw }
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")

    private fun parseMetadata(body: ObjectNode): ComplaintMetadataInput {
        val meta = body.get("metadata") as? ObjectNode
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        wire.requireOnlyKeys(meta, setOf("appVersion", "osVersion", "manufacturer", "deviceModel"))
        val appVersion = wire.optionalNullableString(meta, "appVersion")?.let(ComplaintTextRules::normalizeAppVersion)
        val osVersion = ComplaintTextRules.normalizeDeviceDetail(wire.requiredString(meta, "osVersion"))
        val manufacturer = ComplaintTextRules.normalizeDeviceDetail(wire.requiredString(meta, "manufacturer"))
        val deviceModel = ComplaintTextRules.normalizeDeviceDetail(wire.requiredString(meta, "deviceModel"))
        return ComplaintMetadataInput(appVersion, osVersion, manufacturer, deviceModel)
    }

    private fun handle(block: () -> ResponseEntity<ByteArray>): ResponseEntity<ByteArray> = try {
        block()
    } catch (ex: ComplaintDomainException) {
        wire.problemResponse(ex)
    }

    private companion object {
        const val MAX_MUTATION_BYTES = 16 * 1024
        val ALLOWED_OPERATIONS = setOf("OWNER_CREATE", "OWNER_REPLY", "OWNER_EDIT", "OWNER_DELETE")
    }
}
