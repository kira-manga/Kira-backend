package me.manga.kira.backend.sourceconfig.infrastructure

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import me.manga.kira.backend.common.CanonicalJson
import me.manga.kira.backend.sourceconfig.domain.HistoryWindow
import me.manga.kira.backend.sourceconfig.domain.NewRevision
import me.manga.kira.backend.sourceconfig.domain.RevisionRepository
import me.manga.kira.backend.sourceconfig.domain.RevisionStatus
import me.manga.kira.backend.sourceconfig.domain.SourceRevision
import me.manga.kira.backend.sourceconfig.domain.SourceRevisionSummary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Adapts [SpringDataRevisionRepository] to the pure-Kotlin [RevisionRepository] port (PLAN §2).
 * Detail reads return immutable content; history reads project only bounded metadata. The adapter
 * flips only the status column (never rewrites content). [nextRevisionNumber] is `max+1` — correct
 * only because the caller holds the source head `FOR UPDATE` lock, which serializes concurrent creations (PLAN §5).
 */
@Repository
class JpaRevisionRepositoryAdapter(private val jpa: SpringDataRevisionRepository, private val jdbcTemplate: JdbcTemplate) : RevisionRepository {

    override fun findById(id: UUID): SourceRevision? = jpa.findById(id).map { it.toDomain() }.orElse(null)

    override fun findBySourceAndNumber(sourceConfigId: UUID, revisionNumber: Int): SourceRevision? =
        jpa.findBySourceConfigIdAndRevisionNumber(sourceConfigId, revisionNumber)?.toDomain()

    override fun create(spec: NewRevision): SourceRevision {
        val entity =
            SourceConfigRevisionEntity(
                sourceConfigId = spec.sourceConfigId,
                revisionNumber = spec.revisionNumber,
                configCanonicalJson = spec.configCanonicalJson,
                checksum = spec.checksum,
                canonVersion = spec.canonVersion,
                status = spec.status,
                createdBy = spec.createdBy,
                notes = spec.notes,
                minEngineVersion = spec.minEngineVersion,
                requiredCapabilities = encodeCapabilities(spec.requiredCapabilities),
                sourceSignature = spec.sourceSignature,
                sourceSigningKeyId = spec.sourceSigningKeyId,
            )
        return jpa.save(entity).toDomain()
    }

    override fun nextRevisionNumber(sourceConfigId: UUID): Int = (jpa.maxRevisionNumber(sourceConfigId) ?: 0) + 1

    override fun latestRevisionNumber(sourceConfigId: UUID): Int? = jpa.maxRevisionNumber(sourceConfigId)

    override fun findSummaryWindow(sourceConfigId: UUID, beforeRevision: Int?, limit: Int): List<SourceRevisionSummary> {
        require(limit in 1..HistoryWindow.MAX_SIZE + 1)
        val sql =
            "SELECT page.revision_number, page.status, page.checksum, page.created_by, page.created_at, page.published_at, " +
                "(SELECT v.valid FROM source_validation_results v WHERE v.revision_id = page.id " +
                "ORDER BY v.validated_at DESC LIMIT 1) AS valid " +
                "FROM (SELECT id, revision_number, status, checksum, created_by, created_at, published_at " +
                "FROM source_config_revisions WHERE source_config_id = ? " +
                (if (beforeRevision == null) "" else "AND revision_number < ? ") +
                "ORDER BY revision_number DESC LIMIT ?) page ORDER BY page.revision_number DESC"
        return if (beforeRevision == null) {
            jdbcTemplate.query(sql, SUMMARY_MAPPER, sourceConfigId, limit)
        } else {
            jdbcTemplate.query(sql, SUMMARY_MAPPER, sourceConfigId, beforeRevision, limit)
        }
    }

    override fun markSuperseded(revisionId: UUID) = jpa.markSuperseded(revisionId)

    override fun markPublished(revisionId: UUID, publishedAt: Instant) = jpa.markPublished(revisionId, publishedAt)

    override fun findHighestPublishedCompatibleRevision(sourceConfigId: UUID, maxEngineVersion: Int): SourceRevision? = jdbcTemplate
        .query(
            """
            SELECT r.id, r.source_config_id, r.revision_number, r.config_canonical_json, r.checksum, r.canon_version,
                   r.status, r.created_by, r.notes, r.created_at, r.published_at, r.min_engine_version,
                   r.required_capabilities::text AS required_capabilities, r.source_signature, r.source_signing_key_id
            FROM source_config_revisions r
            WHERE r.source_config_id = ?
              AND r.published_at IS NOT NULL
              AND r.min_engine_version <= ?
              AND EXISTS (
                  SELECT 1 FROM published_source_catalog_entries e
                  WHERE e.source_revision_id = r.id AND e.engine = 'generic'
              )
            ORDER BY r.revision_number DESC
            LIMIT 1
            """.trimIndent(),
            REVISION_MAPPER,
            sourceConfigId,
            maxEngineVersion,
        ).firstOrNull()

    override fun updateSourceSignature(revisionId: UUID, signingKeyId: String, signatureBase64: String) {
        jdbcTemplate.update(
            "UPDATE source_config_revisions SET source_signing_key_id = ?, source_signature = ? WHERE id = ?",
            signingKeyId,
            signatureBase64,
            revisionId,
        )
    }

    override fun updateCapabilities(revisionId: UUID, minEngineVersion: Int, requiredCapabilities: List<String>) {
        jdbcTemplate.update(
            "UPDATE source_config_revisions SET min_engine_version = ?, required_capabilities = CAST(? AS jsonb) WHERE id = ?",
            minEngineVersion,
            encodeCapabilities(requiredCapabilities),
            revisionId,
        )
    }

    private fun SourceConfigRevisionEntity.toDomain(): SourceRevision = SourceRevision(
        id = requireNotNull(id) { "persisted SourceConfigRevisionEntity must have an id" },
        sourceConfigId = requireNotNull(sourceConfigId),
        revisionNumber = revisionNumber,
        configCanonicalJson = configCanonicalJson,
        checksum = checksum,
        canonVersion = canonVersion,
        status = status,
        createdBy = requireNotNull(createdBy),
        notes = notes,
        createdAt = createdAt,
        publishedAt = publishedAt,
        minEngineVersion = minEngineVersion,
        requiredCapabilities = decodeCapabilities(requiredCapabilities),
        sourceSignature = sourceSignature,
        sourceSigningKeyId = sourceSigningKeyId,
    )

    private companion object {
        val CAPABILITIES_SERIALIZER = ListSerializer(String.serializer())

        fun encodeCapabilities(capabilities: List<String>): String = CanonicalJson.json.encodeToString(CAPABILITIES_SERIALIZER, capabilities)

        fun decodeCapabilities(raw: String?): List<String> = if (raw.isNullOrBlank()) {
            emptyList()
        } else {
            CanonicalJson.json.decodeFromString(CAPABILITIES_SERIALIZER, raw)
        }

        val SUMMARY_MAPPER =
            RowMapper { rs, _ ->
                SourceRevisionSummary(
                    revisionNumber = rs.getInt("revision_number"),
                    status = RevisionStatus.fromWire(rs.getString("status")),
                    checksum = rs.getString("checksum"),
                    createdBy = rs.getObject("created_by", UUID::class.java),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    publishedAt = rs.getObject("published_at", OffsetDateTime::class.java)?.toInstant(),
                    valid = rs.getObject("valid", Boolean::class.javaObjectType),
                )
            }

        val REVISION_MAPPER =
            RowMapper { rs, _ ->
                SourceRevision(
                    id = rs.getObject("id", UUID::class.java),
                    sourceConfigId = rs.getObject("source_config_id", UUID::class.java),
                    revisionNumber = rs.getInt("revision_number"),
                    configCanonicalJson = rs.getString("config_canonical_json"),
                    checksum = rs.getString("checksum"),
                    canonVersion = rs.getString("canon_version"),
                    status = RevisionStatus.fromWire(rs.getString("status")),
                    createdBy = rs.getObject("created_by", UUID::class.java),
                    notes = rs.getString("notes"),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    publishedAt = rs.getObject("published_at", OffsetDateTime::class.java)?.toInstant(),
                    minEngineVersion = rs.getInt("min_engine_version"),
                    requiredCapabilities = decodeCapabilities(rs.getString("required_capabilities")),
                    sourceSignature = rs.getString("source_signature"),
                    sourceSigningKeyId = rs.getString("source_signing_key_id"),
                )
            }
    }
}
