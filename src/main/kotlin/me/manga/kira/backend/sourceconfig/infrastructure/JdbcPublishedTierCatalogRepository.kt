package me.manga.kira.backend.sourceconfig.infrastructure

import me.manga.kira.backend.sourceconfig.domain.NewPublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset

@Repository
class JdbcPublishedTierCatalogRepository(private val jdbc: JdbcTemplate) : PublishedTierCatalogRepository {

    override fun insert(spec: NewPublishedTierCatalog): PublishedTierCatalog {
        jdbc.update(
            """
            INSERT INTO published_tier_catalogs (
              engine_tier, catalog_revision, schema_version, manifest_json, manifest_checksum,
              previous_catalog_revision, previous_catalog_checksum, signature_base64,
              signing_key_id, generated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            spec.engineTier,
            spec.catalogRevision,
            spec.schemaVersion,
            spec.manifestJson,
            spec.manifestChecksum,
            spec.previousCatalogRevision,
            spec.previousCatalogChecksum,
            spec.signatureBase64,
            spec.signingKeyId,
            OffsetDateTime.ofInstant(spec.generatedAt, ZoneOffset.UTC),
        )
        return requireNotNull(findByTierAndRevision(spec.engineTier, spec.catalogRevision))
    }

    override fun findLatestForTier(engineTier: Int): PublishedTierCatalog? = jdbc
        .query(
            """
            SELECT * FROM published_tier_catalogs
            WHERE engine_tier = ?
            ORDER BY catalog_revision DESC
            LIMIT 1
            """.trimIndent(),
            ROW_MAPPER,
            engineTier,
        ).firstOrNull()

    override fun findByTierAndRevision(engineTier: Int, catalogRevision: Long): PublishedTierCatalog? = jdbc
        .query(
            """
            SELECT * FROM published_tier_catalogs
            WHERE engine_tier = ? AND catalog_revision = ?
            """.trimIndent(),
            ROW_MAPPER,
            engineTier,
            catalogRevision,
        ).firstOrNull()

    private companion object {
        val ROW_MAPPER = { rs: ResultSet, _: Int ->
            PublishedTierCatalog(
                engineTier = rs.getInt("engine_tier"),
                catalogRevision = rs.getLong("catalog_revision"),
                schemaVersion = rs.getInt("schema_version"),
                manifestJson = rs.getString("manifest_json"),
                manifestChecksum = rs.getString("manifest_checksum"),
                previousCatalogRevision = rs.getObject("previous_catalog_revision", java.lang.Long::class.java)?.toLong(),
                previousCatalogChecksum = rs.getString("previous_catalog_checksum"),
                signatureBase64 = rs.getString("signature_base64"),
                signingKeyId = rs.getString("signing_key_id"),
                generatedAt = rs.getObject("generated_at", OffsetDateTime::class.java).toInstant(),
            )
        }
    }
}
