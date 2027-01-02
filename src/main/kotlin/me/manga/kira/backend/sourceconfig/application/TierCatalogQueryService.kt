package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate

/**
 * Serves immutable signed tiered manifests (`/api/v3/source-config/manifest`) with a pointer-keyed
 * bounded LRU cache and Ed25519 signature verification outside the DB transaction. Every read checks
 * `documents.latestPointer()` so multi-replica deployments never serve stale cached revisions.
 */
@Service
class TierCatalogQueryService(
    private val documents: PublishedDocumentRepository,
    private val tierCatalogs: PublishedTierCatalogRepository,
    private val verifier: StoredCatalogPairVerifier,
    transactionManager: PlatformTransactionManager? = null,
) {
    private val readOnlyTransactions = transactionManager?.let {
        TransactionTemplate(it).apply {
            isReadOnly = true
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }
    }
    private val cacheLock = Any()
    private val verifiedByTierAndRevision = lruMap<Pair<Int, Long>, PublishedTierCatalog>(MAX_CACHE_ENTRIES)
    private val verifiedFallbackByKey = lruMap<Triple<Int, Long, String>, PublishedTierCatalog>(MAX_CACHE_ENTRIES)

    fun latestForEngineVersion(engineVersion: Int): PublishedTierCatalog? {
        val tier = resolveTier(engineVersion)
        return guarded {
            val resolved = readOnlyRepeatableRead {
                val pointer = documents.latestPointer() ?: return@readOnlyRepeatableRead Resolved.None
                val exactCached = synchronized(cacheLock) { verifiedByTierAndRevision[tier to pointer] }
                if (exactCached != null) {
                    Resolved.Cached(exactCached)
                } else {
                    val loaded = tierCatalogs.findByTierAndRevision(tier, pointer) ?: tierCatalogs.findLatestForTier(tier)
                    when {
                        loaded == null -> Resolved.None

                        loaded.catalogRevision != pointer -> {
                            val key = Triple(tier, loaded.catalogRevision, loaded.manifestChecksum)
                            val fallbackCached = synchronized(cacheLock) { verifiedFallbackByKey[key] }
                            if (fallbackCached != null) Resolved.Cached(fallbackCached) else Resolved.Loaded(pointer, loaded)
                        }

                        else -> Resolved.Loaded(pointer, loaded)
                    }
                }
            }
            when (resolved) {
                Resolved.None -> null

                is Resolved.Cached -> resolved.catalog

                is Resolved.Loaded -> {
                    verifier.verifyTierCatalog(resolved.catalog, expectedSchemaVersion = expectedSchemaForTier(tier))
                    synchronized(cacheLock) {
                        if (resolved.catalog.catalogRevision == resolved.pointer) {
                            verifiedByTierAndRevision[tier to resolved.pointer] = resolved.catalog
                        } else {
                            verifiedFallbackByKey[Triple(tier, resolved.catalog.catalogRevision, resolved.catalog.manifestChecksum)] = resolved.catalog
                        }
                    }
                    resolved.catalog
                }
            }
        }
    }

    fun invalidateCache() = synchronized(cacheLock) {
        verifiedByTierAndRevision.clear()
        verifiedFallbackByKey.clear()
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) = synchronized(cacheLock) {
        verifiedByTierAndRevision.keys.removeIf { it.second == event.revision }
        verifiedFallbackByKey.keys.removeIf { it.second == event.revision }
    }

    private fun <T> readOnlyRepeatableRead(block: () -> T): T = if (readOnlyTransactions != null) {
        @Suppress("UNCHECKED_CAST")
        readOnlyTransactions.execute { block() } as T
    } else {
        block()
    }

    private fun <T> guarded(read: () -> T): T = try {
        read()
    } catch (_: Exception) {
        throw ServiceUnavailableException("signed client catalog is unavailable.", code = "CLIENT_CATALOG_UNAVAILABLE")
    }

    private fun <K, V> lruMap(maxEntries: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > maxEntries
    }

    private sealed interface Resolved {
        data object None : Resolved

        data class Cached(val catalog: PublishedTierCatalog) : Resolved

        data class Loaded(val pointer: Long, val catalog: PublishedTierCatalog) : Resolved
    }

    companion object {
        const val MIN_ENGINE_VERSION = 1
        const val MAX_ENGINE_VERSION = 100
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_MATERIALIZED_TIER = SourceCapabilityAnalyzer.ENGINE_TIER_2

        fun resolveTier(engineVersion: Int): Int = engineVersion.coerceIn(MIN_ENGINE_VERSION, MAX_MATERIALIZED_TIER)

        fun expectedSchemaForTier(tier: Int): Int = if (tier <= SourceCapabilityAnalyzer.ENGINE_TIER_1) {
            DocumentAssemblyService.CATALOG_SCHEMA_VERSION
        } else {
            DocumentAssemblyService.CATALOG_V3_SCHEMA_VERSION
        }
    }
}
