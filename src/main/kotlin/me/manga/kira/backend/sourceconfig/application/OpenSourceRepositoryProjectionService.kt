package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.common.CanonicalJson
import me.manga.kira.backend.sourceconfig.domain.model.OpenSourceRepositoryEntry
import me.manga.kira.backend.sourceconfig.domain.model.OpenSourceRepositoryManifest
import me.manga.kira.backend.sourceconfig.domain.model.OpenSourceRepositoryMetadata
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogV3Manifest
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import org.springframework.stereotype.Service
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

/**
 * Read-only projection building the canonical Open Source Repository Manifest
 * (`kind = "kira-source-repo"`, `formatVersion = 1`) from the latest verified Tier-2 catalog.
 * Only active generic sources are projected, in catalog order, with bounded LRU caching by revision.
 */
@Service
class OpenSourceRepositoryProjectionService(
    private val tierCatalogQueryService: TierCatalogQueryService,
    private val sourceCatalogQueryService: SourceCatalogQueryService,
) {
    private val cacheLock = Any()
    private val cacheByRevision =
        object : LinkedHashMap<Long, OpenSourceRepositoryProjection>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, OpenSourceRepositoryProjection>): Boolean = size > MAX_CACHE_ENTRIES
        }

    fun latest(): OpenSourceRepositoryProjection? {
        val tier2 = tierCatalogQueryService.latestForEngineVersion(SourceCapabilityAnalyzer.ENGINE_TIER_2) ?: return null
        synchronized(cacheLock) {
            cacheByRevision[tier2.catalogRevision]?.takeIf { it.sourceCatalogChecksum == tier2.manifestChecksum }?.let { return it }
        }
        val manifest = SourceConfigParser.strictJson.decodeFromString(SourceCatalogV3Manifest.serializer(), tier2.manifestJson)
        val entries =
            manifest.sources
                .asSequence()
                .filter { it.lifecycle == ACTIVE_LIFECYCLE && it.engine == GENERIC_ENGINE }
                .sortedBy { it.order }
                .mapNotNull { entry ->
                    val artifact = sourceCatalogQueryService.publishedArtifact(entry.api, entry.sourceRevision) ?: return@mapNotNull null
                    val config = SourceConfigParser.parseCompatibleSource(artifact.canonicalJson).copy(lifecycle = ACTIVE_LIFECYCLE)
                    OpenSourceRepositoryEntry(
                        id = entry.api,
                        version = entry.sourceRevision.toString(),
                        nsfw = config.siteState == ADULT_SITE_STATE,
                        minEngineVersion = entry.minEngineVersion,
                        requiredCapabilities = entry.requiredCapabilities,
                        checksum = entry.checksum,
                        config = config,
                    )
                }.toList()
        val openManifest =
            OpenSourceRepositoryManifest(
                formatVersion = FORMAT_VERSION,
                kind = KIND,
                repo =
                OpenSourceRepositoryMetadata(
                    id = OFFICIAL_REPO_ID,
                    name = OFFICIAL_REPO_NAME,
                    description = OFFICIAL_REPO_DESCRIPTION,
                    revision = manifest.catalogRevision,
                    generatedAt = manifest.generatedAt,
                    minEngineVersion = MIN_ENGINE_VERSION,
                ),
                sources = entries,
            )
        val canonicalJson = CanonicalJson.canonicalize(OpenSourceRepositoryManifest.serializer(), openManifest)
        val checksum = CanonicalJson.checksum(canonicalJson)
        val projection =
            OpenSourceRepositoryProjection(
                catalogRevision = manifest.catalogRevision,
                sourceCatalogChecksum = tier2.manifestChecksum,
                checksum = checksum,
                json = canonicalJson,
            )
        synchronized(cacheLock) {
            cacheByRevision[tier2.catalogRevision] = projection
        }
        return projection
    }

    fun invalidateCache() = synchronized(cacheLock) {
        cacheByRevision.clear()
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) = synchronized(cacheLock) {
        cacheByRevision.remove(event.revision)
    }

    companion object {
        const val FORMAT_VERSION = 1
        const val KIND = "kira-source-repo"
        const val OFFICIAL_REPO_ID = "kira.official"
        const val OFFICIAL_REPO_NAME = "Kira Official Catalog"
        const val OFFICIAL_REPO_DESCRIPTION = "Official Kira generic source catalog repository."
        const val MIN_ENGINE_VERSION = "0.2.7"
        private const val ACTIVE_LIFECYCLE = "active"
        private const val GENERIC_ENGINE = "generic"
        private const val ADULT_SITE_STATE = "ADULT_18_PLUS"
        private const val MAX_CACHE_ENTRIES = 16
    }
}

data class OpenSourceRepositoryProjection(val catalogRevision: Long, val sourceCatalogChecksum: String, val checksum: String, val json: String)
