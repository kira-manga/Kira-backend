package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ConcurrentHashMap

/**
 * Serves immutable signed tiered manifests (`/api/v3/source-config/manifest`) with a bounded
 * in-memory cache so conditional `If-None-Match` 304 checks complete with zero DB body reads.
 */
@Service
class TierCatalogQueryService(private val tierCatalogs: PublishedTierCatalogRepository) {
    private val latestByTier = ConcurrentHashMap<Int, PublishedTierCatalog>()

    @Transactional(readOnly = true)
    fun latestForEngineVersion(engineVersion: Int): PublishedTierCatalog? {
        val tier = resolveTier(engineVersion)
        latestByTier[tier]?.let { return it }
        return tierCatalogs.findLatestForTier(tier)?.also { loaded ->
            latestByTier[tier] = loaded
        }
    }

    fun invalidateCache() {
        latestByTier.clear()
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) {
        if (event.revision > 0) {
            latestByTier.clear()
        }
    }

    companion object {
        const val MIN_ENGINE_VERSION = 1
        const val MAX_ENGINE_VERSION = 100
        private const val MAX_MATERIALIZED_TIER = SourceCapabilityAnalyzer.ENGINE_TIER_2

        fun resolveTier(engineVersion: Int): Int = engineVersion.coerceIn(MIN_ENGINE_VERSION, MAX_MATERIALIZED_TIER)
    }
}
