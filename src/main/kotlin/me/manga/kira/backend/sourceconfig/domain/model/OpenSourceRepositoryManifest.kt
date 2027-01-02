package me.manga.kira.backend.sourceconfig.domain.model

import kotlinx.serialization.Serializable

/**
 * Canonical read-only Open Repository Manifest projection (`formatVersion = 1`,
 * `kind = "kira-source-repo"`), served at `GET /api/v3/source-config/open-repository.json`.
 * Uses the exact `kira-source-engine` [SourceConfig] schema so open clients can consume the
 * official catalog alongside third-party repositories.
 */
@Serializable
data class OpenSourceRepositoryManifest(
    val formatVersion: Int,
    val kind: String,
    val repo: OpenSourceRepositoryMetadata,
    val sources: List<OpenSourceRepositoryEntry>,
)

@Serializable
data class OpenSourceRepositoryMetadata(
    val id: String,
    val name: String,
    val description: String,
    val revision: Long,
    val generatedAt: String,
    val minEngineVersion: String,
)

@Serializable
data class OpenSourceRepositoryEntry(
    val id: String,
    val version: String,
    val nsfw: Boolean,
    val minEngineVersion: Int,
    val requiredCapabilities: List<String>,
    val checksum: String,
    val config: SourceConfig,
)
