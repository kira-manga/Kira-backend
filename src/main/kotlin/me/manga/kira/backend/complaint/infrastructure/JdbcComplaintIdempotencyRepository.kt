package me.manga.kira.backend.complaint.infrastructure

import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcome
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcomeRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class JdbcComplaintIdempotencyRepository(private val jdbc: JdbcTemplate) : ComplaintIdempotencyRepository {
    override fun find(
        actorKind: ComplaintIdempotencyActorKind,
        actorId: UUID,
        dataScopeId: UUID,
        key: UUID,
    ): ComplaintIdempotencyRecord? = jdbc.query(
        """
        SELECT * FROM complaint_idempotency_records
        WHERE actor_kind = ? AND actor_id = ? AND data_scope_id = ? AND idempotency_key = ?
        """.trimIndent(),
        MAPPER,
        actorKind.name,
        actorId,
        dataScopeId,
        key,
    ).firstOrNull()

    override fun insert(record: ComplaintIdempotencyRecord): Boolean = try {
        jdbc.update(
            """
            INSERT INTO complaint_idempotency_records (
                actor_kind, actor_id, data_scope_id, idempotency_key, operation, fingerprint,
                target_ids_json, outcome, original_status, problem_code, response_location,
                response_etag, response_body, created_at, expires_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            record.actorKind.name,
            record.actorId,
            record.dataScopeId,
            record.idempotencyKey,
            record.operation,
            record.fingerprint,
            record.targetIdsJson,
            record.result.outcome.name,
            record.result.originalStatus,
            record.result.problemCode,
            record.result.responseLocation,
            record.result.responseEtag,
            record.result.responseBody,
            at(record.createdAt),
            at(record.expiresAt),
        ) == 1
    } catch (_: DataIntegrityViolationException) {
        false
    }

    override fun deleteAllForActor(
        actorKind: ComplaintIdempotencyActorKind,
        actorId: UUID,
        dataScopeId: UUID,
    ): Int = jdbc.update(
        "DELETE FROM complaint_idempotency_records WHERE actor_kind = ? AND actor_id = ? AND data_scope_id = ?",
        actorKind.name,
        actorId,
        dataScopeId,
    )

    override fun deleteExpired(now: Instant): Int = jdbc.update(
        "DELETE FROM complaint_idempotency_records WHERE expires_at <= ?",
        at(now),
    )

    private fun at(value: Instant): OffsetDateTime = OffsetDateTime.ofInstant(value, ZoneOffset.UTC)

    private companion object {
        val MAPPER = RowMapper { rs: ResultSet, _: Int ->
            ComplaintIdempotencyRecord(
                actorKind = ComplaintIdempotencyActorKind.valueOf(rs.getString("actor_kind")),
                actorId = rs.getObject("actor_id", UUID::class.java),
                dataScopeId = rs.getObject("data_scope_id", UUID::class.java),
                idempotencyKey = rs.getObject("idempotency_key", UUID::class.java),
                operation = rs.getString("operation"),
                fingerprint = rs.getString("fingerprint"),
                targetIdsJson = rs.getString("target_ids_json"),
                result = ComplaintIdempotencyOutcomeRecord(
                    outcome = ComplaintIdempotencyOutcome.valueOf(rs.getString("outcome")),
                    originalStatus = rs.getInt("original_status"),
                    problemCode = rs.getString("problem_code"),
                    responseLocation = rs.getString("response_location"),
                    responseEtag = rs.getString("response_etag"),
                    responseBody = rs.getString("response_body"),
                ),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                expiresAt = rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
            )
        }
    }
}
