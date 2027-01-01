package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.config.KiraClientCatalogProperties
import me.manga.kira.backend.config.KiraClientCatalogProperties.SnapshotPin
import me.manga.kira.backend.sourceconfig.domain.PublishedDocument
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalogRepository
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate

/** Client-only reads with bounded in-memory caching of verified immutable catalog pairs. */
@Service
@Lazy(false)
class ClientCatalogQueryService(
    config: KiraClientCatalogProperties,
    private val documents: PublishedDocumentRepository,
    private val catalogs: PublishedSourceCatalogRepository,
    private val verifier: StoredCatalogPairVerifier,
    transactionManager: PlatformTransactionManager? = null,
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

    fun manifestForClient(appVersions: List<String>?): PublishedSourceCatalog? = if (selection.enabled) {
        selectedPair(appVersions).manifest
    } else {
        latestManifestUnverified()
    }

    /** Startup reads every configured pin and the current pointer in one snapshot, then verifies signatures outside DB. */
    fun validateStartup() {
        if (!selection.enabled) return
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

    /** Evict all cached entries cleanly (used on explicit refresh and between integration tests). */
    fun invalidateCache() = synchronized(cacheLock) {
        verifiedPairs.clear()
        verifiedKeyByRevision.clear()
        cachedDocumentsByRevision.clear()
        cachedManifestsByRevision.clear()
    }

    /** Refresh cache state cleanly after a new catalog revision commits; older immutable revisions stay warm. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) = synchronized(cacheLock) {
        val existingKey = verifiedKeyByRevision.remove(event.revision)
        if (existingKey != null) verifiedPairs.remove(existingKey)
        cachedDocumentsByRevision.remove(event.revision)
        cachedManifestsByRevision.remove(event.revision)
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

    private data class LoadedCatalogPair(val pair: StoredCatalogPair, val revision: Long, val pin: SnapshotPin?)

    private sealed interface ResolvedCatalogPair {
        data class Cached(val pair: StoredCatalogPair) : ResolvedCatalogPair

        data class Loaded(val loaded: LoadedCatalogPair) : ResolvedCatalogPair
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
    val pins: List<SnapshotPin>

    init {
        if (enabled) {
            valid(config.currentVersions.size <= MAX_VERSIONS && config.pinnedVersions.size <= MAX_VERSIONS)
            valid(config.currentVersions.size + config.pinnedVersions.size <= MAX_VERSIONS)
            val baselinePin = checkNotNull(config.baseline) { CONFIGURATION_ERROR }.copy()
            baseline = baselinePin
            val names = config.currentVersions + config.pinnedVersions.map { it.appVersion }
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

    /** Null means the authoritative current pointer; every non-admitted raw query falls back to the explicit baseline. */
    fun pinFor(values: List<String>?): SnapshotPin? {
        val version = values?.singleOrNull()?.takeIf { it.length <= 64 && VERSION.matches(it) }
        if (version == null) return checkNotNull(baseline)
        return if (version in currentVersions) null else pinnedVersions[version] ?: checkNotNull(baseline)
    }

    private fun valid(condition: Boolean) = check(condition) { CONFIGURATION_ERROR }

    private companion object {
        const val MAX_VERSIONS = 32
        const val CONFIGURATION_ERROR = "client catalog delivery configuration is invalid; see docs/SOURCE_CONFIG_LIFECYCLE.md."
        val VERSION = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
        val HASH = Regex("[0-9a-f]{64}")
    }
}
