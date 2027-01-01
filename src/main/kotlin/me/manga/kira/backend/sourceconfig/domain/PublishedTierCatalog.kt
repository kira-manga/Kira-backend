package me.manga.kira.backend.sourceconfig.domain

import java.time.Instant

/** Immutable signed tier manifest stored in `published_tier_catalogs`. */
data class PublishedTierCatalog(
    val engineTier: Int,
    val catalogRevision: Long,
    val schemaVersion: Int,
    val manifestJson: String,
    val manifestChecksum: String,
    val previousCatalogRevision: Long?,
    val previousCatalogChecksum: String?,
    val signatureBase64: String,
    val signingKeyId: String,
    val generatedAt: Instant,
)

data class NewPublishedTierCatalog(
    val engineTier: Int,
    val catalogRevision: Long,
    val schemaVersion: Int,
    val manifestJson: String,
    val manifestChecksum: String,
    val previousCatalogRevision: Long?,
    val previousCatalogChecksum: String?,
    val signatureBase64: String,
    val signingKeyId: String,
    val generatedAt: Instant,
)
