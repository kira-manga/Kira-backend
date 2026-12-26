package me.manga.kira.backend.complaint.application

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcome
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcomeRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.config.KiraComplaintProperties
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.time.Clock
import java.util.UUID

data class ComplaintMutationAck(val id: UUID, val version: Long) {
    val etag: String get() = "\"complaint-$id-v$version\""
}

data class ComplaintMutationResult(val status: Int, val location: String? = null, val etag: String? = null, val bodyJson: String? = null)

data class IdempotencyContext(
    val actorKind: ComplaintIdempotencyActorKind,
    val actorId: UUID,
    val dataScopeId: UUID,
    val key: UUID,
    val operation: String,
    val fingerprint: String,
    val targetIds: List<String>,
)

@Component
class ComplaintIdempotencyExecutor(
    private val idempotency: ComplaintIdempotencyRepository,
    private val properties: KiraComplaintProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    fun execute(context: IdempotencyContext, action: () -> ComplaintMutationResult): ComplaintMutationResult {
        val targetJson = objectMapper.writeValueAsString(context.targetIds)
        val lookupAt = ComplaintTextRules.truncateMicros(clock.instant())
        val existing = idempotency.find(context.actorKind, context.actorId, context.dataScopeId, context.key, lookupAt)
        if (existing != null) {
            if (existing.operation != context.operation || existing.fingerprint != context.fingerprint || existing.targetIdsJson != targetJson) {
                throw ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            }
            if (existing.result.outcome == ComplaintIdempotencyOutcome.REJECTED) {
                throw ComplaintDomainException(HttpStatus.valueOf(existing.result.originalStatus), existing.result.problemCode ?: "VALIDATION_FAILED")
            }
            return ComplaintMutationResult(
                status = existing.result.originalStatus,
                location = existing.result.responseLocation,
                etag = existing.result.responseEtag,
                bodyJson = existing.result.responseBody,
            )
        }
        val result = action()
        val now = ComplaintTextRules.truncateMicros(clock.instant())
        val record = ComplaintIdempotencyRecord(
            actorKind = context.actorKind,
            actorId = context.actorId,
            dataScopeId = context.dataScopeId,
            idempotencyKey = context.key,
            operation = context.operation,
            fingerprint = context.fingerprint,
            targetIdsJson = targetJson,
            result = ComplaintIdempotencyOutcomeRecord(
                outcome = ComplaintIdempotencyOutcome.APPLIED,
                originalStatus = result.status,
                problemCode = null,
                responseLocation = result.location,
                responseEtag = result.etag,
                responseBody = result.bodyJson,
            ),
            createdAt = now,
            expiresAt = now.plus(properties.idempotencyTtl),
        )
        if (!idempotency.insert(record, now)) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS", retryAfterSeconds = 1L)
        }
        return result
    }

    fun ackResult(status: Int, id: UUID, version: Long, location: String? = null): ComplaintMutationResult {
        val ack = ComplaintMutationAck(id, version)
        val body = """{"id":"${ack.id}","version":${ack.version}}"""
        return ComplaintMutationResult(status = status, location = location, etag = ack.etag, bodyJson = body)
    }
}
