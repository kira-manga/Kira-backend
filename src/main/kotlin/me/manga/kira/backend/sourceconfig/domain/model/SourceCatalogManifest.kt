package me.manga.kira.backend.sourceconfig.domain.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** Exact schema-v1 wire model for the lightweight signed source catalog (`/api/v2/` and Tier-1). */
@Serializable
data class SourceCatalogManifest(
    val schemaVersion: Int,
    val sourceSchemaVersion: Int,
    val catalogRevision: Long,
    val generatedAt: String,
    val sources: List<SourceCatalogEntry>,
    val removedSources: List<RemovedSourceEntry> = emptyList(),
)

@Serializable
data class SourceCatalogEntry(
    val api: String,
    val sourceRevision: Int,
    val checksum: String,
    val order: Int,
    val lifecycle: String,
    val engine: String,
    val sourceSigningKeyId: String,
    val sourceSignature: String,
)

/**
 * Schema-v2 wire model for Catalog v3 (`/api/v3/source-config/manifest`), carrying explicit
 * per-source capability gates (`minEngineVersion`, `requiredCapabilities`) and optional signed
 * Tier-1 `fallback` metadata whenever `minEngineVersion > 1`.
 */
@Serializable
data class SourceCatalogV3Manifest(
    val schemaVersion: Int,
    val sourceSchemaVersion: Int,
    val catalogRevision: Long,
    val generatedAt: String,
    val sources: List<SourceCatalogV3Entry>,
    val removedSources: List<RemovedSourceEntry> = emptyList(),
)

@Serializable
data class SourceCatalogV3Entry(
    val api: String,
    val sourceRevision: Int,
    val checksum: String,
    val order: Int,
    val lifecycle: String,
    val engine: String,
    val sourceSigningKeyId: String,
    val sourceSignature: String,
    val minEngineVersion: Int,
    val requiredCapabilities: List<String>,
    val fallback: SourceCatalogFallbackEntry? = null,
)

@Serializable
data class SourceCatalogFallbackEntry(
    val sourceRevision: Int,
    val minEngineVersion: Int,
    val checksum: String,
    val sourceSigningKeyId: String,
    val sourceSignature: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RemovedSourceEntry(val api: String, @EncodeDefault(EncodeDefault.Mode.ALWAYS) val lifecycle: String = "removed")
