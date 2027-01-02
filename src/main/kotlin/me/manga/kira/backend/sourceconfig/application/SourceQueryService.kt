package me.manga.kira.backend.sourceconfig.application

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.manga.kira.backend.common.CanonicalJson
import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.sourceconfig.domain.PublishedDocument
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.SourceConfigRepository
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfigDocument
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.time.Instant

/**
 * Read side of the public app-facing surface (PLAN §4.1) — the two public controllers call it and stay
 * thin. Every "latest" read resolves through the single authoritative
 * [PublishedDocumentRepository.latestPointer] (PLAN §5 — never `MAX(document_revision)`).
 *
 * Parsed [SourceConfigDocument] models and per-api compact stanza JSON are cached in a bounded LRU
 * map keyed by immutable `documentRevision`, avoiding repeated DB hydration and JSON re-parsing on
 * hot reads while keeping summary metadata consistent inside one `REPEATABLE_READ` snapshot.
 */
@Service
class SourceQueryService(private val publishedDocuments: PublishedDocumentRepository, private val sources: SourceConfigRepository) {
    private val cacheLock = Any()
    private val parsedByRevision =
        object : LinkedHashMap<Long, CachedParsedDocument>(MAX_CACHE_ENTRIES + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, CachedParsedDocument>): Boolean = size > MAX_CACHE_ENTRIES
        }

    /** The latest published snapshot resolved through the authoritative pointer, or null before any publish. */
    @Transactional(readOnly = true)
    fun latestDocument(): PublishedDocument? {
        val pointer = publishedDocuments.latestPointer() ?: return null
        return publishedDocuments.findByRevision(pointer)
    }

    /** Evict all cached parsed documents (used between integration tests). */
    fun invalidateCache() = synchronized(cacheLock) {
        parsedByRevision.clear()
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onCatalogPublished(event: CatalogPublishedEvent) {
        synchronized(cacheLock) {
            parsedByRevision.remove(event.revision)
        }
    }

    /**
     * Summaries of the sources in the selected document (PLAN §4.1), in document order, filtered by the
     * optional app-vocabulary [lifecycles] ({active, disabled, removed}) and [engines] ({generic,
     * legacy}) sets (null = no filter). Draft-only and removed sources never appear (they are not in the
     * document). No document ever published → empty list.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun listSummaries(lifecycles: Set<String>?, engines: Set<String>?): List<SourceSummary> = listSummariesWithEtag(lifecycles, engines).summaries

    /** Summaries plus a deterministic strong ETag token scoped to the document revision and filters. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun listSummariesWithEtag(lifecycles: Set<String>?, engines: Set<String>?): SourceSummaryListResult {
        val snapshot = latestParsedDocument() ?: return SourceSummaryListResult(EMPTY_LIST_ETAG, emptyList())
        val metadata = sources.findPublishedRevisionMetadata().associateBy { it.api }
        val summaries =
            snapshot.document.sources
                .filter { lifecycles == null || it.lifecycle in lifecycles }
                .filter { engines == null || it.engine in engines }
                .map { stanza ->
                    // Invariant: every selected stanza has published-revision metadata in the same snapshot.
                    val meta =
                        checkNotNull(metadata[stanza.api]) {
                            "served source '${stanza.api}' has no published-revision metadata (inconsistent state)"
                        }
                    SourceSummary(
                        api = stanza.api,
                        displayName = stanza.displayName,
                        language = stanza.language,
                        engine = stanza.engine,
                        lifecycle = stanza.lifecycle,
                        siteState = stanza.siteState,
                        adult = stanza.siteState == ADULT_SITE_STATE,
                        baseUrl = stanza.baseUrl,
                        iconRemoteUrl = stanza.icon?.remoteUrl?.takeIf { it.isNotBlank() },
                        revisionNumber = meta.revisionNumber,
                        publishedAt = meta.publishedAt,
                    )
                }
        val etagToken =
            if (lifecycles == null && engines == null) {
                snapshot.checksum
            } else {
                Sha256.hexUtf8(
                    "${snapshot.checksum}|l=${lifecycles?.sorted()?.joinToString(",").orEmpty()}|e=${engines?.sorted()?.joinToString(",").orEmpty()}",
                )
            }
        return SourceSummaryListResult(etagToken, summaries)
    }

    /**
     * The single published stanza for [api], served CONSISTENT with the document content (PLAN §4.1):
     * the stanza's JsonObject is extracted verbatim from the latest snapshot and re-serialized compactly
     * (so an active stanza keeps its shape — NO injected `lifecycle:"active"`). Absent from the document:
     * a terminally `removed` source → [SourceStanzaResult.Gone] (410); an unknown or draft-only (never
     * published) source → [SourceStanzaResult.NotFound] (404), decided by the source head row's status.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun sourceStanza(api: String): SourceStanzaResult {
        val snapshot = latestParsedDocument()
        if (snapshot != null) {
            val stanza = snapshot.stanzasByApi[api]
            if (stanza != null) {
                return SourceStanzaResult.Found(stanza.json, stanza.checksum)
            }
        }
        return when (sources.findByApi(api)?.status) {
            SourceLifecycleStatus.REMOVED -> SourceStanzaResult.Gone
            else -> SourceStanzaResult.NotFound
        }
    }

    private fun latestParsedDocument(): CachedParsedDocument? {
        val pointer = publishedDocuments.latestPointer() ?: return null
        synchronized(cacheLock) { parsedByRevision[pointer] }?.let { return it }
        val document = publishedDocuments.findByRevision(pointer) ?: return null
        val parsed = SourceConfigParser.parseCompatibleDocument(document.documentJson)
        val stanzasByApi = extractStanzas(document.documentJson)
        val cached = CachedParsedDocument(document.checksum, parsed, stanzasByApi)
        synchronized(cacheLock) { parsedByRevision[pointer] = cached }
        return cached
    }

    private fun extractStanzas(documentJson: String): Map<String, CachedStanza> {
        val root = CanonicalJson.json.parseToJsonElement(documentJson) as? JsonObject ?: return emptyMap()
        val array = root["sources"] as? JsonArray ?: return emptyMap()
        val byApi = LinkedHashMap<String, CachedStanza>(array.size)
        for (element in array) {
            val obj = element as? JsonObject ?: continue
            val api = (obj["api"] as? JsonPrimitive)?.content ?: continue
            val compact = CanonicalJson.json.encodeToString(JsonElement.serializer(), obj)
            byApi[api] = CachedStanza(compact, Sha256.hexUtf8(compact))
        }
        return byApi
    }

    private data class CachedStanza(val json: String, val checksum: String)

    private data class CachedParsedDocument(val checksum: String, val document: SourceConfigDocument, val stanzasByApi: Map<String, CachedStanza>)

    private companion object {
        const val ADULT_SITE_STATE = "ADULT_18_PLUS"
        const val MAX_CACHE_ENTRIES = 64
        val EMPTY_LIST_ETAG: String = Sha256.hexUtf8("[]")
    }
}

/** Summaries paired with their strong ETag token for conditional GET handling. */
data class SourceSummaryListResult(val etagToken: String, val summaries: List<SourceSummary>)

/**
 * One `GET /sources` summary row (PLAN §4.1). [lifecycle] is the app-vocabulary value already present in
 * the served stanza (`active`/`disabled`/retired-as-`removed`); [iconRemoteUrl] is null when the stanza
 * carries no `icon.remoteUrl`; [revisionNumber]/[publishedAt] identify the source revision and its
 * publish time in the selected generation.
 */
data class SourceSummary(
    val api: String,
    val displayName: String,
    val language: String,
    val engine: String,
    val lifecycle: String,
    val siteState: String,
    val adult: Boolean,
    val baseUrl: String,
    val iconRemoteUrl: String?,
    val revisionNumber: Int,
    val publishedAt: Instant,
)

/** Outcome of a by-api stanza lookup (PLAN §4.1 status mapping): 200 / 410 / 404. */
sealed interface SourceStanzaResult {
    /** 200 — the compact stanza JSON, exactly as it appears in the served document, plus its SHA-256 ETag token. */
    data class Found(val json: String, val checksum: String) : SourceStanzaResult

    /** 410 — the source is terminally removed (dropped from the document). */
    data object Gone : SourceStanzaResult

    /** 404 — unknown api or a draft-only source that has never been published. */
    data object NotFound : SourceStanzaResult
}
