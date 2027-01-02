package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.common.CanonicalJson
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.config.KiraClientCatalogProperties
import me.manga.kira.backend.config.KiraClientCatalogProperties.SnapshotPin
import me.manga.kira.backend.sourceconfig.domain.PublishedDocument
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalogRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import me.manga.kira.backend.sourceconfig.signing.DocumentSignatureCodec
import me.manga.kira.backend.sourceconfig.signing.SourceCatalogSignatureCodec
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** Client-only reads with bounded in-memory caching of verified immutable catalog pairs and tier manifests. */
@Service
@Lazy(false)
class ClientCatalogQueryService(
    config: KiraClientCatalogProperties,
    private val documents: PublishedDocumentRepository,
    private val catalogs: PublishedSourceCatalogRepository,
    private val verifier: StoredCatalogPairVerifier,
    transactionManager: PlatformTransactionManager? = null,
    private val tierCatalogs: PublishedTierCatalogRepository? = null,
) {
    private val selection = ClientCatalogSelection(config)
    private val readOnlyTransactions = transactionManager?.let {
        TransactionTemplate(it).apply {
            isReadOnly = true
            isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        }
    }
    private val cacheLock = Any()
    private val verifiedPairs = lruMap<VerifiedCatalogKey, StoredCatalogPair>(MAX_CACHE_ENTRIES)
    private val verifiedKeyByRevision = lruMap<Long, VerifiedCatalogKey>(MAX_CACHE_ENTRIES)
    private val cachedDocumentsByRevision = lruMap<Long, PublishedDocument>(MAX_CACHE_ENTRIES)
    private val cachedManifestsByRevision = lruMap<Long, PublishedSourceCatalog>(MAX_CACHE_ENTRIES)
    private val verifiedTierManifests = lruMap<VerifiedTierKey, PublishedSourceCatalog>(MAX_CACHE_ENTRIES)
    private val verifiedTierKeyByTierAndRevision = lruMap<Pair<Int, Long>, VerifiedTierKey>(MAX_CACHE_ENTRIES)

    fun documentForClient(appVersions: List<String>?): PublishedDocument? {
        if (selection.enabled) return selectedPair(appVersions).document
        validateLegacyVersion(appVersions)
        return latestDocumentUnverified()
    }

    fun documentMetaForClient(appVersions: List<String>?): PublishedDocument? = if (selection.enabled) {
        selectedPair(appVersions).document
    } else {
        latestDocumentUnverified()
    }

    fun manifestForClient(appVersions: List<String>?): PublishedSourceCatalog? {
        val routedTier = selection.tierFor(appVersions)
        if (routedTier != null) {
            return selectedTierManifest(routedTier, appVersions)
        }
        return if (selection.enabled) {
            selectedPair(appVersions).manifest
        } else {
            latestManifestUnverified()
        }
    }

    /** Startup reads every configured pin and the current pointer in one snapshot, then verifies signatures outside DB. */
    fun validateStartup() {
        if (selection.enabled) {
            guarded {
                val loaded = readOnlyRepeatableRead {
                    val pointer = validatedPointer()
                    val currentPin = selection.pins.firstOrNull { it.revision == pointer }
                    val targets = listOf(pointer to currentPin) +
                        selection.pins.filter { it.revision != pointer }.map { it.revision to it }
                    targets.map { (revision, pin) -> LoadedCatalogPair(loadPair(revision), revision, pin) }
                }
                loaded.forEach {
                    verifier.verify(it.pair, it.revision, it.pin)
                    putVerifiedPair(it.pair)
                }
            }
        }
        verifyExistingTierCatalogOnStartup()
    }

    private fun verifyExistingTierCatalogOnStartup() {
        if (!selection.hasTierVersions || tierCatalogs == null) return
        guarded {
            val existingTier1 = readOnlyRepeatableRead { tierCatalogs.findLatestForTier(SourceCapabilityAnalyzer.ENGINE_TIER_1) }
            if (existingTier1 != null) {
                verifier.verifyTierCatalog(existingTier1, expectedSchemaVersion = DocumentAssemblyService.CATALOG_SCHEMA_VERSION)
                putVerifiedTierManifest(existingTier1)
            }
        }
    }

    /** Evict all cached entries cleanly (used on explicit refresh and between integration tests). */
    fun invalidateCache() = synchronized(cacheLock) {
        verifiedPairs.clear()
        verifiedKeyByRevision.clear()
        cachedDocumentsByRevision.clear()
        cachedManifestsByRevision.clear()
        verifiedTierManifests.clear()
        verifiedTierKeyByTierAndRevision.clear()
    }

    /** Refresh cache state cleanly after a new catalog revision commits; older immutable revisions stay warm. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) = synchronized(cacheLock) {
        val existingKey = verifiedKeyByRevision.remove(event.revision)
        if (existingKey != null) verifiedPairs.remove(existingKey)
        cachedDocumentsByRevision.remove(event.revision)
        cachedManifestsByRevision.remove(event.revision)
        val tierKey = verifiedTierKeyByTierAndRevision.remove(SourceCapabilityAnalyzer.ENGINE_TIER_1 to event.revision)
        if (tierKey != null) verifiedTierManifests.remove(tierKey)
    }

    private fun selectedTierManifest(engineTier: Int, appVersions: List<String>?): PublishedSourceCatalog? {
        val repo = tierCatalogs ?: return fallbackV2ManifestForTier(appVersions)
        val outcome = guarded {
            val resolved = readOnlyRepeatableRead {
                val pointer = documents.latestPointer() ?: return@readOnlyRepeatableRead ResolvedTierManifest.None
                val cached = cachedVerifiedTierManifest(engineTier, pointer)
                if (cached != null) {
                    ResolvedTierManifest.Cached(cached)
                } else {
                    val loaded = repo.findByTierAndRevision(engineTier, pointer) ?: repo.findLatestForTier(engineTier)
                    when {
                        loaded == null -> ResolvedTierManifest.Missing

                        else -> {
                            val alreadyVerified = cachedVerifiedTierByKey(loaded)
                            if (alreadyVerified != null) {
                                ResolvedTierManifest.Cached(alreadyVerified)
                            } else {
                                ResolvedTierManifest.Loaded(loaded)
                            }
                        }
                    }
                }
            }
            when (resolved) {
                ResolvedTierManifest.None -> TierResolution.Empty

                ResolvedTierManifest.Missing -> TierResolution.FallbackV2

                is ResolvedTierManifest.Cached -> TierResolution.Found(resolved.manifest)

                is ResolvedTierManifest.Loaded -> {
                    verifier.verifyTierCatalog(resolved.tierCatalog, expectedSchemaVersion = DocumentAssemblyService.CATALOG_SCHEMA_VERSION)
                    TierResolution.Found(putVerifiedTierManifest(resolved.tierCatalog))
                }
            }
        }
        return when (outcome) {
            TierResolution.Empty -> null
            TierResolution.FallbackV2 -> fallbackV2ManifestForTier(appVersions)
            is TierResolution.Found -> outcome.manifest
        }
    }

    /** Pre-first-publish V17 rollout fallback: serve the verified v2 manifest until Tier-1 is first materialized. */
    private fun fallbackV2ManifestForTier(appVersions: List<String>?): PublishedSourceCatalog? {
        if (selection.enabled) return selectedPair(appVersions).manifest
        return guarded {
            val loaded = readOnlyRepeatableRead {
                val pointer = documents.latestPointer() ?: return@readOnlyRepeatableRead null
                val cached = cachedVerifiedPair(pointer, pin = null)
                if (cached != null) {
                    ResolvedCatalogPair.Cached(cached)
                } else {
                    ResolvedCatalogPair.Loaded(LoadedCatalogPair(loadPair(pointer), pointer, pin = null))
                }
            } ?: return@guarded null
            when (loaded) {
                is ResolvedCatalogPair.Cached -> loaded.pair.manifest

                is ResolvedCatalogPair.Loaded -> {
                    verifier.verify(loaded.loaded.pair, loaded.loaded.revision, pin = null)
                    putVerifiedPair(loaded.loaded.pair)
                    loaded.loaded.pair.manifest
                }
            }
        }
    }

    private fun selectedPair(appVersions: List<String>?): StoredCatalogPair = guarded {
        val resolved = readOnlyRepeatableRead {
            val pointer = validatedPointer()
            val pin = selection.pinFor(appVersions)
            val targetRevision = pin?.revision ?: pointer
            val targetPin = pin ?: selection.pins.firstOrNull { it.revision == pointer }
            val cached = cachedVerifiedPair(targetRevision, targetPin)
            if (cached != null) {
                ResolvedCatalogPair.Cached(cached)
            } else {
                ResolvedCatalogPair.Loaded(LoadedCatalogPair(loadPair(targetRevision), targetRevision, targetPin))
            }
        }
        when (resolved) {
            is ResolvedCatalogPair.Cached -> resolved.pair

            is ResolvedCatalogPair.Loaded -> {
                verifier.verify(resolved.loaded.pair, resolved.loaded.revision, resolved.loaded.pin)
                putVerifiedPair(resolved.loaded.pair)
                resolved.loaded.pair
            }
        }
    }

    private fun latestDocumentUnverified(): PublishedDocument? = readOnlyRepeatableRead {
        val pointer = documents.latestPointer() ?: return@readOnlyRepeatableRead null
        synchronized(cacheLock) { cachedDocumentsByRevision[pointer] }?.let { return@readOnlyRepeatableRead it }
        documents.findByRevision(pointer)?.also { loaded ->
            synchronized(cacheLock) { cachedDocumentsByRevision[pointer] = loaded }
        }
    }

    private fun latestManifestUnverified(): PublishedSourceCatalog? = readOnlyRepeatableRead {
        val pointer = documents.latestPointer() ?: return@readOnlyRepeatableRead null
        synchronized(cacheLock) { cachedManifestsByRevision[pointer] }?.let { return@readOnlyRepeatableRead it }
        catalogs.findByRevision(pointer)?.also { loaded ->
            synchronized(cacheLock) { cachedManifestsByRevision[pointer] = loaded }
        }
    }

    private fun cachedVerifiedPair(revision: Long, pin: SnapshotPin?): StoredCatalogPair? = synchronized(cacheLock) {
        val key = verifiedKeyByRevision[revision] ?: return null
        val pinMatches = pin == null || (
            key.revision == pin.revision &&
                key.documentChecksum == pin.documentChecksum &&
                key.manifestChecksum == pin.manifestChecksum
            )
        if (!pinMatches) return null
        verifiedPairs[key]
    }

    private fun putVerifiedPair(pair: StoredCatalogPair) = synchronized(cacheLock) {
        val key = VerifiedCatalogKey(pair.document.documentRevision, pair.document.checksum, pair.manifest.checksum)
        verifiedPairs[key] = pair
        verifiedKeyByRevision[pair.document.documentRevision] = key
    }

    private fun cachedVerifiedTierManifest(engineTier: Int, revision: Long): PublishedSourceCatalog? = synchronized(cacheLock) {
        val key = verifiedTierKeyByTierAndRevision[engineTier to revision] ?: return null
        verifiedTierManifests[key]
    }

    private fun cachedVerifiedTierByKey(tierCatalog: PublishedTierCatalog): PublishedSourceCatalog? = synchronized(cacheLock) {
        val key = VerifiedTierKey(tierCatalog.engineTier, tierCatalog.catalogRevision, tierCatalog.manifestChecksum)
        verifiedTierManifests[key]
    }

    private fun putVerifiedTierManifest(tierCatalog: PublishedTierCatalog): PublishedSourceCatalog {
        val view = tierCatalog.toPublishedSourceCatalog()
        synchronized(cacheLock) {
            val key = VerifiedTierKey(tierCatalog.engineTier, tierCatalog.catalogRevision, tierCatalog.manifestChecksum)
            verifiedTierManifests[key] = view
            verifiedTierKeyByTierAndRevision[tierCatalog.engineTier to tierCatalog.catalogRevision] = key
        }
        return view
    }

    private fun PublishedTierCatalog.toPublishedSourceCatalog(): PublishedSourceCatalog = PublishedSourceCatalog(
        id = UUID(engineTier.toLong(), catalogRevision),
        catalogRevision = catalogRevision,
        schemaVersion = schemaVersion,
        sourceSchemaVersion = DocumentAssemblyService.SCHEMA_VERSION,
        manifestJson = manifestJson,
        checksum = manifestChecksum,
        canonVersion = CanonicalJson.CANON_VERSION,
        sourceCount = 0,
        createdBy = ZERO_UUID,
        createdAt = generatedAt,
        signatureFormat = SourceCatalogSignatureCodec.MANIFEST_FORMAT,
        signatureAlgorithm = DocumentSignatureCodec.ALGORITHM,
        signingKeyId = signingKeyId,
        signatureBase64 = signatureBase64,
        previousCatalogRevision = previousCatalogRevision,
        previousCatalogChecksum = previousCatalogChecksum,
    )

    private fun validatedPointer(): Long {
        val pointer = checkNotNull(documents.latestPointer())
        check(pointer > 0 && selection.pins.all { it.revision <= pointer })
        return pointer
    }

    private fun loadPair(revision: Long): StoredCatalogPair =
        StoredCatalogPair(checkNotNull(documents.findByRevision(revision)), checkNotNull(catalogs.findByRevision(revision)))

    private fun <T> readOnlyRepeatableRead(block: () -> T): T = if (readOnlyTransactions != null) {
        @Suppress("UNCHECKED_CAST")
        readOnlyTransactions.execute { block() } as T
    } else {
        block()
    }

    private data class VerifiedCatalogKey(val revision: Long, val documentChecksum: String, val manifestChecksum: String)

    private data class VerifiedTierKey(val engineTier: Int, val revision: Long, val checksum: String)

    private data class LoadedCatalogPair(val pair: StoredCatalogPair, val revision: Long, val pin: SnapshotPin?)

    private sealed interface ResolvedCatalogPair {
        data class Cached(val pair: StoredCatalogPair) : ResolvedCatalogPair

        data class Loaded(val loaded: LoadedCatalogPair) : ResolvedCatalogPair
    }

    private sealed interface ResolvedTierManifest {
        data object None : ResolvedTierManifest

        data object Missing : ResolvedTierManifest

        data class Cached(val manifest: PublishedSourceCatalog) : ResolvedTierManifest

        data class Loaded(val tierCatalog: PublishedTierCatalog) : ResolvedTierManifest
    }

    private sealed interface TierResolution {
        data object Empty : TierResolution

        data object FallbackV2 : TierResolution

        data class Found(val manifest: PublishedSourceCatalog) : TierResolution
    }

    private fun <T> guarded(read: () -> T): T = try {
        read()
    } catch (_: Exception) {
        // No submitted version, stored bytes, key material or provider/DB cause crosses this boundary.
        throw ServiceUnavailableException("signed client catalog is unavailable.", code = "CLIENT_CATALOG_UNAVAILABLE")
    }

    private fun validateLegacyVersion(values: List<String>?) {
        if (values == null) return
        val value = values.singleOrNull()
        if (value == null || value.length > 64 || !LEGACY_VERSION.matches(value)) {
            throw BadRequestException("the 'appVersion' query parameter is not a valid version string.", code = "INVALID_APP_VERSION")
        }
    }

    private fun <K, V> lruMap(maxEntries: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > maxEntries
    }

    internal fun cachedVerifiedPairCount(): Int = synchronized(cacheLock) { verifiedPairs.size }

    private companion object {
        const val MAX_CACHE_ENTRIES = 64
        val ZERO_UUID = UUID(0, 0)
        val LEGACY_VERSION = Regex("""\d+(\.\d+){0,3}([-+][A-Za-z0-9.-]+)?""")
    }
}

/** Transactional domain event emitted when a new document/catalog revision is materialized. */
data class CatalogPublishedEvent(val revision: Long)

/** Bounded, immutable configuration projection; equality is exact, never a semantic-version range. */
private class ClientCatalogSelection(config: KiraClientCatalogProperties) {
    val enabled = config.enabled
    private val baseline: SnapshotPin?
    private val currentVersions: Set<String>
    private val pinnedVersions: Map<String, SnapshotPin>
    private val tierVersions: Map<String, Int>
    val pins: List<SnapshotPin>
    val hasTierVersions: Boolean get() = tierVersions.isNotEmpty()

    init {
        validateTierSeed(config.tier1SeedRevision, config.tier1SeedChecksum)
        tierVersions = buildTierVersions(config.tierVersions)

        if (enabled) {
            valid(config.currentVersions.size <= MAX_VERSIONS && config.pinnedVersions.size <= MAX_VERSIONS)
            valid(config.currentVersions.size + config.pinnedVersions.size + config.tierVersions.size <= MAX_VERSIONS)
            val baselinePin = checkNotNull(config.baseline) { CONFIGURATION_ERROR }.copy()
            baseline = baselinePin
            val names = config.currentVersions + config.pinnedVersions.map { it.appVersion } + tierVersions.keys
            valid(names.all { it.length <= 64 && VERSION.matches(it) } && names.distinct().size == names.size)
            currentVersions = config.currentVersions.toSet()
            pinnedVersions = config.pinnedVersions.associate { it.appVersion to it.snapshot.copy() }
            val selectedPins = listOf(baselinePin) + pinnedVersions.values
            valid(selectedPins.all { it.revision > 0 && HASH.matches(it.documentChecksum) && HASH.matches(it.manifestChecksum) })
            valid(selectedPins.all { it.revision >= baselinePin.revision })
            valid(selectedPins.groupBy { it.revision }.values.all { it.distinct().size == 1 })
            pins = selectedPins.distinct().sortedBy { it.revision }
        } else {
            baseline = null
            currentVersions = emptySet()
            pinnedVersions = emptyMap()
            pins = emptyList()
        }
    }

    private fun validateTierSeed(seedRev: Long?, seedChecksum: String?) {
        val bothNull = seedRev == null && seedChecksum == null
        val bothValid = seedRev != null && seedRev > 0 && seedChecksum != null && HASH.matches(seedChecksum)
        valid(bothNull || bothValid)
    }

    private fun buildTierVersions(bindings: List<KiraClientCatalogProperties.TierVersionBinding>): Map<String, Int> {
        valid(bindings.size <= MAX_VERSIONS)
        val tierNames = bindings.map { it.appVersion }
        valid(tierNames.all { it.length <= 64 && VERSION.matches(it) } && tierNames.distinct().size == tierNames.size)
        valid(bindings.all { it.engineTier == SourceCapabilityAnalyzer.ENGINE_TIER_1 })
        return bindings.associate { it.appVersion to it.engineTier }
    }

    /** Null means the authoritative current pointer; every non-admitted raw query falls back to the explicit baseline. */
    fun pinFor(values: List<String>?): SnapshotPin? {
        val version = values?.singleOrNull()?.takeIf { it.length <= 64 && VERSION.matches(it) }
        if (version == null) return checkNotNull(baseline)
        return if (version in currentVersions) null else pinnedVersions[version] ?: checkNotNull(baseline)
    }

    /** Returns the bound engine tier (e.g. Tier 1) when [values] matches an explicit `tierVersions` entry. */
    fun tierFor(values: List<String>?): Int? {
        if (tierVersions.isEmpty()) return null
        val version = values?.singleOrNull()?.takeIf { it.length <= 64 && VERSION.matches(it) } ?: return null
        return tierVersions[version]
    }

    private fun valid(condition: Boolean) = check(condition) { CONFIGURATION_ERROR }

    private companion object {
        const val MAX_VERSIONS = 32
        const val CONFIGURATION_ERROR = "client catalog delivery configuration is invalid; see docs/SOURCE_CONFIG_LIFECYCLE.md."
        val VERSION = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
        val HASH = Regex("[0-9a-f]{64}")
    }
}
