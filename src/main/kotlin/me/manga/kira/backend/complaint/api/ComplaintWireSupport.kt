package me.manga.kira.backend.complaint.api

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.servlet.http.HttpServletRequest
import me.manga.kira.backend.complaint.application.ComplaintMutationResult
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintRecord
import me.manga.kira.backend.complaint.domain.ComplaintStatsSnapshot
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.security.AdminStepUpService
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID

@Component
@Suppress("TooManyFunctions")
class ComplaintWireSupport(baseMapper: ObjectMapper) {
    private val strictMapper: ObjectMapper = baseMapper.copy()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun requireContractHeader(request: HttpServletRequest) {
        val values = request.getHeaders(CONTRACT_HEADER).toList()
        if (values != listOf(CONTRACT_VERSION)) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
    }

    fun requireIdempotencyKey(request: HttpServletRequest): UUID {
        val raw = singleHeader(request, IDEMPOTENCY_HEADER)
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        return ComplaintTextRules.parseUuidV4(raw)
    }

    fun requireIfMatchVersion(request: HttpServletRequest, targetId: UUID): Long {
        val values = request.getHeaders(HttpHeaders.IF_MATCH).toList()
        if (values.isEmpty()) {
            throw ComplaintDomainException(HttpStatus.PRECONDITION_REQUIRED, "PRECONDITION_REQUIRED")
        }
        val raw = values.singleOrNull()
            ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
        return ComplaintTextRules.parseActionTagVersion(targetId, raw)
            ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
    }

    fun singleHeader(request: HttpServletRequest, name: String): String? = request.getHeaders(name).toList().singleOrNull()

    fun readBoundedBytes(request: HttpServletRequest, maxBytes: Int): ByteArray {
        if (request.contentLengthLong > maxBytes) {
            throw ComplaintDomainException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE")
        }
        val bytes = request.inputStream.readNBytes(maxBytes + 1)
        if (bytes.size > maxBytes) {
            throw ComplaintDomainException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE")
        }
        return bytes
    }

    @Suppress("SwallowedException")
    fun parseStrictObject(request: HttpServletRequest, maxBytes: Int): ObjectNode {
        val bytes = readBoundedBytes(request, maxBytes)
        if (bytes.isEmpty()) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val tree = try {
            strictMapper.readTree(text)
        } catch (_: IOException) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        return tree as? ObjectNode ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
    }

    fun requireOnlyKeys(node: ObjectNode, allowed: Set<String>) {
        val fields = node.fieldNames()
        while (fields.hasNext()) {
            if (fields.next() !in allowed) {
                throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            }
        }
    }

    fun requiredString(node: ObjectNode, field: String): String {
        val value = node.get(field) ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        if (!value.isTextual) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        return value.textValue()
    }

    fun optionalNullableString(node: ObjectNode, field: String): String? {
        val value = node.get(field) ?: return null
        if (value.isNull) return null
        if (!value.isTextual) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        return value.textValue()
    }

    fun requiredLong(node: ObjectNode, field: String): Long {
        val value = node.get(field) ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        if (!value.isIntegralNumber || !value.canConvertToLong()) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        return value.longValue()
    }

    fun adminItemNode(record: ComplaintRecord): ObjectNode {
        val node = strictMapper.createObjectNode()
        node.put("id", record.id.toString())
        node.put("kind", record.kind.name)
        node.put("status", record.status.name)
        node.put("createdAt", ComplaintTextRules.truncateMicros(record.createdAt).toString())
        node.put("updatedAt", ComplaintTextRules.truncateMicros(record.updatedAt).toString())
        node.put("version", record.version)
        node.put("ownership", record.ownership.name)
        if (record.kind == ComplaintKind.NOTICE) {
            node.putNull("ownerReference")
            node.put("noticeKey", requireNotNull(record.content.noticeKey))
            return node
        }
        node.put("ownerReference", requireNotNull(record.ownerReference).toString())
        node.put("type", requireNotNull(record.content.type).name)
        node.putNullable("subject", record.content.subject)
        node.put("body", requireNotNull(record.content.body))
        node.put("actionTag", record.actionTag)
        node.putNullable("appVersion", record.device.appVersion)
        node.put("platform", requireNotNull(record.device.platform).name)
        node.put("osVersion", record.device.osVersion.orEmpty())
        node.put("manufacturer", record.device.manufacturer.orEmpty())
        node.put("deviceModel", record.device.deviceModel.orEmpty())
        node.putNullable("closureReason", record.closure?.reason)
        node.putNullable("replyToId", record.content.replyToId?.toString())
        node.putNullable("closedAt", record.closure?.closedAt?.let { ComplaintTextRules.truncateMicros(it).toString() })
        node.putNullable("closureProvenance", record.closure?.provenance?.name)
        node.putNullable("closureActorId", record.closure?.actorId?.toString())
        record.content.noticeKey?.let { node.put("noticeKey", it) }
        return node
    }

    fun ownerNoticeNode(record: ComplaintRecord): ObjectNode = strictMapper.createObjectNode().apply {
        put("id", record.id.toString())
        put("kind", ComplaintKind.NOTICE.name)
        put("noticeKey", requireNotNull(record.content.noticeKey))
        put("status", record.status.name)
        put("createdAt", ComplaintTextRules.truncateMicros(record.createdAt).toString())
        put("updatedAt", ComplaintTextRules.truncateMicros(record.updatedAt).toString())
        put("version", record.version)
    }

    fun ownerItemNode(record: ComplaintRecord): ObjectNode {
        val node = strictMapper.createObjectNode()
        node.put("id", record.id.toString())
        node.put("kind", record.kind.name)
        node.put("type", requireNotNull(record.content.type).name)
        node.putNullable("subject", record.content.subject)
        node.put("body", requireNotNull(record.content.body))
        node.put("status", record.status.name)
        node.put("createdAt", ComplaintTextRules.truncateMicros(record.createdAt).toString())
        node.put("updatedAt", ComplaintTextRules.truncateMicros(record.updatedAt).toString())
        node.put("version", record.version)
        node.put("actionTag", record.actionTag)
        node.putNullable("appVersion", record.device.appVersion)
        node.put("platform", requireNotNull(record.device.platform).name)
        node.putNullable("osVersion", record.device.osVersion)
        node.putNullable("manufacturer", record.device.manufacturer)
        node.putNullable("deviceModel", record.device.deviceModel)
        node.putNullable("closureReason", record.closure?.reason)
        node.putNullable("replyToId", record.content.replyToId?.toString())
        record.content.noticeKey?.let { node.put("noticeKey", it) }
        return node
    }

    fun statsNode(stats: ComplaintStatsSnapshot): ObjectNode = strictMapper.createObjectNode().apply {
        put("dataScopeId", stats.dataScopeId.toString())
        put("total", stats.total)
        set<ArrayNode>(
            "byStatus",
            strictMapper.createArrayNode().apply {
                stats.byStatus.forEach { entry ->
                    addObject().put("status", entry.status.name).put("count", entry.count)
                }
            },
        )
        set<ArrayNode>(
            "byType",
            strictMapper.createArrayNode().apply {
                stats.byType.forEach { entry ->
                    addObject().apply {
                        putNullable("type", entry.type?.name)
                        put("count", entry.count)
                    }
                }
            },
        )
        set<ArrayNode>(
            "byOwnership",
            strictMapper.createArrayNode().apply {
                stats.byOwnership.forEach { entry ->
                    addObject().put("ownership", entry.ownership.name).put("count", entry.count)
                }
            },
        )
        set<ObjectNode>(
            "appVersions",
            strictMapper.createObjectNode().apply {
                set<ArrayNode>(
                    "buckets",
                    strictMapper.createArrayNode().apply {
                        stats.appVersions.buckets.forEach { bucket ->
                            addObject().apply {
                                putNullable("appVersion", bucket.appVersion)
                                put("count", bucket.count)
                            }
                        }
                    },
                )
                put("otherCount", stats.appVersions.otherCount)
            },
        )
    }

    fun jsonResponse(
        status: HttpStatus,
        node: JsonNode,
        etag: String? = null,
        location: String? = null,
        consumedGrantId: UUID? = null,
    ): ResponseEntity<ByteArray> = rawJsonResponse(
        status = status.value(),
        json = strictMapper.writeValueAsString(node),
        etag = etag,
        location = location,
        consumedGrantId = consumedGrantId,
    )

    fun mutationResponse(result: ComplaintMutationResult, consumedGrantId: UUID? = null): ResponseEntity<ByteArray> {
        if (result.status == HttpStatus.NO_CONTENT.value()) {
            return noContentResponse(consumedGrantId)
        }
        return rawJsonResponse(
            status = result.status,
            json = requireNotNull(result.bodyJson),
            etag = result.etag,
            location = result.location,
            consumedGrantId = consumedGrantId,
        )
    }

    fun noContentResponse(consumedGrantId: UUID? = null): ResponseEntity<ByteArray> {
        val headers = baseHeaders(consumedGrantId)
        return ResponseEntity.status(HttpStatus.NO_CONTENT).headers(headers).build()
    }

    fun problemResponse(
        ex: ComplaintDomainException,
        consumedGrantId: UUID? = null,
    ): ResponseEntity<ByteArray> {
        val includeConsumed = consumedGrantId != null && (ex.code in CONSUMED_RECEIPT_CODES || ex.status.is5xxServerError)
        val headers = baseHeaders(if (includeConsumed) consumedGrantId else null)
        headers.contentType = PROBLEM_UTF8
        if (ex.status == HttpStatus.UNAUTHORIZED) {
            headers.set(HttpHeaders.WWW_AUTHENTICATE, BEARER_CHALLENGE)
        }
        ex.retryAfterSeconds?.let { headers.set(HttpHeaders.RETRY_AFTER, it.toString()) }
        val payload = strictMapper.createObjectNode().apply {
            put("type", "about:blank")
            put("title", ex.status.reasonPhrase)
            put("status", ex.status.value())
            set<ArrayNode>(
                "errors",
                strictMapper.createArrayNode().apply {
                    addObject().put("code", ex.code).put("message", ex.messageText)
                },
            )
        }
        return ResponseEntity.status(ex.status)
            .headers(headers)
            .body(strictMapper.writeValueAsBytes(payload))
    }

    fun newObjectNode(): ObjectNode = strictMapper.createObjectNode()

    fun newArrayNode(): ArrayNode = strictMapper.createArrayNode()

    fun readTree(json: String): JsonNode = strictMapper.readTree(json)

    private fun rawJsonResponse(
        status: Int,
        json: String,
        etag: String?,
        location: String?,
        consumedGrantId: UUID?,
    ): ResponseEntity<ByteArray> {
        val headers = baseHeaders(consumedGrantId)
        headers.contentType = JSON_UTF8
        etag?.let { headers.set(HttpHeaders.ETAG, it) }
        location?.let { headers.set(HttpHeaders.LOCATION, it) }
        return ResponseEntity.status(status)
            .headers(headers)
            .body(json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun baseHeaders(consumedGrantId: UUID?): HttpHeaders = HttpHeaders().apply {
        set(CONTRACT_HEADER, CONTRACT_VERSION)
        set(HttpHeaders.CACHE_CONTROL, NO_STORE_CACHE_CONTROL)
        set("X-Content-Type-Options", "nosniff")
        if (consumedGrantId != null) {
            set(AdminStepUpService.CONSUMED_HEADER, "true")
            set(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, consumedGrantId.toString())
        }
    }

    private fun ObjectNode.putNullable(field: String, value: String?) {
        if (value == null) putNull(field) else put(field, value)
    }

    companion object {
        const val CONTRACT_HEADER = "X-Kira-Complaint-Contract"
        const val CONTRACT_VERSION = "1"
        const val IDEMPOTENCY_HEADER = "X-Kira-Idempotency-Key"
        const val BEARER_CHALLENGE = "Bearer realm=\"kira-complaints\""
        const val NO_STORE_CACHE_CONTROL = "no-store, no-transform"
        val JSON_UTF8: MediaType = MediaType.parseMediaType("application/json;charset=UTF-8")
        val PROBLEM_UTF8: MediaType = MediaType.parseMediaType("application/problem+json;charset=UTF-8")
        private val CONSUMED_RECEIPT_CODES = setOf(
            "COMPLAINT_NOT_FOUND",
            "COMPLAINT_INVALID_TRANSITION",
            "COMPLAINT_NO_CHANGE",
            "COMPLAINT_DELETION_PENDING",
            "PRECONDITION_FAILED",
        )
    }
}
