package me.manga.kira.backend.complaint.infrastructure

import me.manga.kira.backend.complaint.domain.AppVersionBucket
import me.manga.kira.backend.complaint.domain.AppVersionStats
import me.manga.kira.backend.complaint.domain.ComplaintAdminSearchCriteria
import me.manga.kira.backend.complaint.domain.ComplaintClosure
import me.manga.kira.backend.complaint.domain.ComplaintClosureProvenance
import me.manga.kira.backend.complaint.domain.ComplaintContent
import me.manga.kira.backend.complaint.domain.ComplaintDeviceMetadata
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintOwnership
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.ComplaintRecord
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.ComplaintStatsSnapshot
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.complaint.domain.OwnershipCount
import me.manga.kira.backend.complaint.domain.StatusCount
import me.manga.kira.backend.complaint.domain.TypeCount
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
@Suppress("TooManyFunctions")
class JdbcComplaintRepository(private val jdbc: JdbcTemplate) : ComplaintRepository {
    override fun findByIdInScope(id: UUID, dataScopeId: UUID, lock: Boolean): ComplaintRecord? = jdbc.query(
        "SELECT * FROM complaints WHERE id = ? AND data_scope_id = ?" + if (lock) " FOR UPDATE" else "",
        MAPPER,
        id,
        dataScopeId,
    ).firstOrNull()

    override fun findById(id: UUID): ComplaintRecord? = jdbc.query(
        "SELECT * FROM complaints WHERE id = ?",
        MAPPER,
        id,
    ).firstOrNull()

    override fun findByIdsInScopeForUpdate(ids: List<UUID>, dataScopeId: UUID): List<ComplaintRecord> {
        if (ids.isEmpty()) return emptyList()
        val sorted = ids.distinct().sortedBy { it.toString() }
        val slots = sorted.joinToString(",") { "?" }
        val args = (listOf<Any>(dataScopeId) + sorted).toTypedArray()
        return jdbc.query(
            "SELECT * FROM complaints WHERE data_scope_id = ? AND id IN ($slots) ORDER BY id ASC FOR UPDATE",
            MAPPER,
            *args,
        )
    }

    override fun searchAdmin(
        criteria: ComplaintAdminSearchCriteria,
        cursorUpdatedAt: Instant?,
        cursorId: UUID?,
    ): List<ComplaintRecord> {
        val conditions = mutableListOf("data_scope_id = ?")
        val args = mutableListOf<Any>(criteria.dataScopeId)
        if (criteria.text.isNotEmpty()) {
            val pattern = "%${escapeLike(criteria.text)}%"
            conditions += "(subject ILIKE ? ESCAPE '\\' OR body ILIKE ? ESCAPE '\\' OR " +
                "notice_key ILIKE ? ESCAPE '\\' OR closure_reason ILIKE ? ESCAPE '\\')"
            repeat(4) { args += pattern }
        }
        criteria.status?.let {
            conditions += "status = ?"
            args += it.name
        }
        criteria.type?.let {
            conditions += "type = ?"
            args += it.name
        }
        criteria.ownership?.let {
            conditions += "ownership = ?"
            args += it.name
        }
        criteria.updatedFrom?.let {
            conditions += "updated_at >= ?"
            args += at(it)
        }
        criteria.updatedBefore?.let {
            conditions += "updated_at < ?"
            args += at(it)
        }
        if (cursorUpdatedAt != null && cursorId != null) {
            conditions += "(updated_at < ? OR (updated_at = ? AND id < ?))"
            args += at(cursorUpdatedAt)
            args += at(cursorUpdatedAt)
            args += cursorId
        }
        args += criteria.limit + 1
        val sql = "SELECT * FROM complaints WHERE ${conditions.joinToString(" AND ")} ORDER BY updated_at DESC, id DESC LIMIT ?"
        return jdbc.query(sql, MAPPER, *args.toTypedArray())
    }

    override fun computeStats(dataScopeId: UUID): ComplaintStatsSnapshot {
        val statusMap = mutableMapOf<ComplaintStatus, Long>()
        jdbc.query(
            "SELECT status, count(*) AS cnt FROM complaints WHERE data_scope_id = ? GROUP BY status",
            { rs -> statusMap[ComplaintStatus.valueOf(rs.getString("status"))] = rs.getLong("cnt") },
            dataScopeId,
        )
        val typeMap = mutableMapOf<ComplaintType?, Long>()
        jdbc.query(
            "SELECT type, count(*) AS cnt FROM complaints WHERE data_scope_id = ? GROUP BY type",
            { rs ->
                val raw = rs.getString("type")
                typeMap[raw?.let(ComplaintType::valueOf)] = rs.getLong("cnt")
            },
            dataScopeId,
        )
        val ownershipMap = mutableMapOf<ComplaintOwnership, Long>()
        jdbc.query(
            "SELECT ownership, count(*) AS cnt FROM complaints WHERE data_scope_id = ? GROUP BY ownership",
            { rs -> ownershipMap[ComplaintOwnership.valueOf(rs.getString("ownership"))] = rs.getLong("cnt") },
            dataScopeId,
        )
        val allVersions = jdbc.query(
            """
            SELECT app_version, count(*) AS cnt
            FROM complaints
            WHERE data_scope_id = ?
            GROUP BY app_version
            ORDER BY cnt DESC, app_version COLLATE "C" ASC NULLS FIRST
            """.trimIndent(),
            { rs, _ -> AppVersionBucket(rs.getString("app_version"), rs.getLong("cnt")) },
            dataScopeId,
        )
        val buckets = allVersions.take(MAX_VERSION_BUCKETS)
        val otherCount = allVersions.drop(MAX_VERSION_BUCKETS).sumOf { it.count }
        val byStatus = ORDERED_STATUSES.map { StatusCount(it, statusMap[it] ?: 0L) }
        val byType = ORDERED_TYPES.map { TypeCount(it, typeMap[it] ?: 0L) }
        val byOwnership = ORDERED_OWNERSHIPS.map { OwnershipCount(it, ownershipMap[it] ?: 0L) }
        val total = byOwnership.sumOf { it.count }
        return ComplaintStatsSnapshot(
            dataScopeId = dataScopeId,
            total = total,
            byStatus = byStatus,
            byType = byType,
            byOwnership = byOwnership,
            appVersions = AppVersionStats(buckets, otherCount),
        )
    }

    override fun listNotices(dataScopeId: UUID, limit: Int): List<ComplaintRecord> = jdbc.query(
        "SELECT * FROM complaints WHERE data_scope_id = ? AND kind = 'NOTICE' ORDER BY updated_at DESC, id DESC LIMIT ?",
        MAPPER,
        dataScopeId,
        limit,
    )

    override fun listByOwner(
        ownerId: UUID,
        dataScopeId: UUID,
        limit: Int,
        cursorUpdatedAt: Instant?,
        cursorId: UUID?,
    ): List<ComplaintRecord> {
        val args = mutableListOf<Any>(ownerId, dataScopeId)
        val cursorClause = if (cursorUpdatedAt != null && cursorId != null) {
            args += at(cursorUpdatedAt)
            args += at(cursorUpdatedAt)
            args += cursorId
            " AND (updated_at < ? OR (updated_at = ? AND id < ?))"
        } else {
            ""
        }
        args += limit + 1
        return jdbc.query(
            "SELECT * FROM complaints WHERE owner_reference = ? AND data_scope_id = ? AND kind IN ('REPORT', 'REPLY')" +
                "$cursorClause ORDER BY updated_at DESC, id DESC LIMIT ?",
            MAPPER,
            *args.toTypedArray(),
        )
    }

    override fun countByOwner(ownerId: UUID, dataScopeId: UUID): Long = jdbc.queryForObject(
        "SELECT count(*) FROM complaints WHERE owner_reference = ? AND data_scope_id = ?",
        Long::class.java,
        ownerId,
        dataScopeId,
    ) ?: 0L

    override fun insert(record: ComplaintRecord): Boolean = try {
        jdbc.update(
            """
            INSERT INTO complaints (
                id, data_scope_id, kind, status, ownership, owner_reference, type, subject, body,
                notice_key, reply_to_id, app_version, platform, os_version, manufacturer, device_model,
                closure_reason, closed_at, closure_provenance, closure_actor_id, version, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            record.id,
            record.dataScopeId,
            record.kind.name,
            record.status.name,
            record.ownership.name,
            record.ownerReference,
            record.content.type?.name,
            record.content.subject,
            record.content.body,
            record.content.noticeKey,
            record.content.replyToId,
            record.device.appVersion,
            record.device.platform?.name,
            record.device.osVersion,
            record.device.manufacturer,
            record.device.deviceModel,
            record.closure?.reason,
            record.closure?.closedAt?.let(::at),
            record.closure?.provenance?.name,
            record.closure?.actorId,
            record.version,
            at(record.createdAt),
            at(record.updatedAt),
        ) == 1
    } catch (_: DataIntegrityViolationException) {
        false
    }

    override fun updateContent(
        id: UUID,
        dataScopeId: UUID,
        expectedVersion: Long,
        type: ComplaintType,
        subject: String?,
        body: String,
        now: Instant,
    ): Long? = jdbc.query(
        """
        UPDATE complaints
        SET type = ?, subject = ?, body = ?, version = version + 1, updated_at = ?
        WHERE id = ? AND data_scope_id = ? AND version = ?
        RETURNING version
        """.trimIndent(),
        { rs, _ -> rs.getLong("version") },
        type.name,
        subject,
        body,
        at(now),
        id,
        dataScopeId,
        expectedVersion,
    ).singleOrNull()

    override fun updateStatus(
        id: UUID,
        dataScopeId: UUID,
        expectedVersion: Long,
        status: ComplaintStatus,
        now: Instant,
    ): Long? = jdbc.query(
        """
        UPDATE complaints
        SET status = ?, closure_reason = NULL, closed_at = NULL, closure_provenance = NULL,
            closure_actor_id = NULL, version = version + 1, updated_at = ?
        WHERE id = ? AND data_scope_id = ? AND version = ?
        RETURNING version
        """.trimIndent(),
        { rs, _ -> rs.getLong("version") },
        status.name,
        at(now),
        id,
        dataScopeId,
        expectedVersion,
    ).singleOrNull()

    override fun close(
        id: UUID,
        dataScopeId: UUID,
        expectedVersion: Long,
        reason: String,
        actorId: UUID,
        now: Instant,
    ): Long? = jdbc.query(
        """
        UPDATE complaints
        SET status = 'CLOSED', closure_reason = ?, closed_at = ?, closure_provenance = 'ADMIN',
            closure_actor_id = ?, version = version + 1, updated_at = ?
        WHERE id = ? AND data_scope_id = ? AND version = ?
        RETURNING version
        """.trimIndent(),
        { rs, _ -> rs.getLong("version") },
        reason,
        at(now),
        actorId,
        at(now),
        id,
        dataScopeId,
        expectedVersion,
    ).singleOrNull()

    override fun deleteById(id: UUID, dataScopeId: UUID, expectedVersion: Long): Boolean = jdbc.update(
        "DELETE FROM complaints WHERE id = ? AND data_scope_id = ? AND version = ?",
        id,
        dataScopeId,
        expectedVersion,
    ) == 1

    override fun deleteAllByOwner(ownerId: UUID, dataScopeId: UUID): Int = jdbc.update(
        "DELETE FROM complaints WHERE owner_reference = ? AND data_scope_id = ?",
        ownerId,
        dataScopeId,
    )

    private fun at(value: Instant): OffsetDateTime = OffsetDateTime.ofInstant(value, ZoneOffset.UTC)

    private fun escapeLike(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    private companion object {
        const val MAX_VERSION_BUCKETS = 50
        val ORDERED_STATUSES = listOf(
            ComplaintStatus.OPEN,
            ComplaintStatus.IN_PROGRESS,
            ComplaintStatus.RESOLVED,
            ComplaintStatus.CLOSED,
            ComplaintStatus.PLANNED,
            ComplaintStatus.PINNED,
            ComplaintStatus.NOT_PLANNED,
        )
        val ORDERED_TYPES: List<ComplaintType?> = listOf(
            ComplaintType.TECHNICAL,
            ComplaintType.LANGUAGES,
            ComplaintType.SITES_ADD,
            ComplaintType.SITE_ERROR,
            ComplaintType.FEATURES,
            ComplaintType.CUSTOM,
            null,
        )
        val ORDERED_OWNERSHIPS = listOf(ComplaintOwnership.INSTALLATION, ComplaintOwnership.SYSTEM)
        val MAPPER = RowMapper { rs: ResultSet, _: Int ->
            val closureReason = rs.getString("closure_reason")
            val closure = if (closureReason != null) {
                ComplaintClosure(
                    reason = closureReason,
                    closedAt = rs.getObject("closed_at", OffsetDateTime::class.java).toInstant(),
                    provenance = ComplaintClosureProvenance.valueOf(rs.getString("closure_provenance")),
                    actorId = rs.getObject("closure_actor_id", UUID::class.java),
                )
            } else {
                null
            }
            ComplaintRecord(
                id = rs.getObject("id", UUID::class.java),
                dataScopeId = rs.getObject("data_scope_id", UUID::class.java),
                kind = ComplaintKind.valueOf(rs.getString("kind")),
                status = ComplaintStatus.valueOf(rs.getString("status")),
                ownership = ComplaintOwnership.valueOf(rs.getString("ownership")),
                ownerReference = rs.getObject("owner_reference", UUID::class.java),
                content = ComplaintContent(
                    type = rs.getString("type")?.let(ComplaintType::valueOf),
                    subject = rs.getString("subject"),
                    body = rs.getString("body"),
                    noticeKey = rs.getString("notice_key"),
                    replyToId = rs.getObject("reply_to_id", UUID::class.java),
                ),
                device = ComplaintDeviceMetadata(
                    appVersion = rs.getString("app_version"),
                    platform = rs.getString("platform")?.let(ComplaintPlatform::valueOf),
                    osVersion = rs.getString("os_version"),
                    manufacturer = rs.getString("manufacturer"),
                    deviceModel = rs.getString("device_model"),
                ),
                closure = closure,
                version = rs.getLong("version"),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
            )
        }
    }
}
