package me.manga.kira.backend.complaint.infrastructure

import me.manga.kira.backend.complaint.domain.ComplaintInstallation
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.InstallationStatus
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
class JdbcComplaintInstallationRepository(private val jdbc: JdbcTemplate) : ComplaintInstallationRepository {
    override fun findById(installationId: UUID, lock: Boolean): ComplaintInstallation? = jdbc.query(
        "SELECT * FROM complaint_installations WHERE installation_id = ?" + if (lock) " FOR UPDATE" else "",
        MAPPER,
        installationId,
    ).firstOrNull()

    override fun findByIds(installationIds: Collection<UUID>): Map<UUID, ComplaintInstallation> {
        val distinct = installationIds.distinct()
        if (distinct.isEmpty()) return emptyMap()
        val slots = distinct.joinToString(",") { "?" }
        return jdbc.query(
            "SELECT * FROM complaint_installations WHERE installation_id IN ($slots)",
            MAPPER,
            *distinct.toTypedArray(),
        ).associateBy { it.installationId }
    }

    override fun insert(installation: ComplaintInstallation): Boolean = try {
        jdbc.update(
            """
            INSERT INTO complaint_installations
                (installation_id, data_scope_id, platform, secret_hash, credential_version, status, created_at, updated_at, deleted_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            installation.installationId,
            installation.dataScopeId,
            installation.platform.name,
            installation.secretHash,
            installation.credentialVersion,
            installation.status.name,
            at(installation.createdAt),
            at(installation.updatedAt),
            installation.deletedAt?.let(::at),
        ) == 1
    } catch (_: DataIntegrityViolationException) {
        false
    }

    override fun markDeleted(installationId: UUID, now: Instant): Boolean = jdbc.update(
        """
        UPDATE complaint_installations
        SET status = 'DELETED', deleted_at = ?, updated_at = ?
        WHERE installation_id = ? AND status IN ('ACTIVE', 'DELETION_PENDING')
        """.trimIndent(),
        at(now),
        at(now),
        installationId,
    ) == 1

    private fun at(value: Instant): OffsetDateTime = OffsetDateTime.ofInstant(value, ZoneOffset.UTC)

    private companion object {
        val MAPPER = RowMapper { rs: ResultSet, _: Int ->
            ComplaintInstallation(
                installationId = rs.getObject("installation_id", UUID::class.java),
                dataScopeId = rs.getObject("data_scope_id", UUID::class.java),
                platform = ComplaintPlatform.valueOf(rs.getString("platform")),
                secretHash = rs.getString("secret_hash"),
                credentialVersion = rs.getLong("credential_version"),
                status = InstallationStatus.valueOf(rs.getString("status")),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                deletedAt = rs.getObject("deleted_at", OffsetDateTime::class.java)?.toInstant(),
            )
        }
    }
}
