package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.common.CanonicalJson
import me.manga.kira.backend.config.KiraClientCatalogProperties
import me.manga.kira.backend.sourceconfig.domain.AssemblySource
import me.manga.kira.backend.sourceconfig.domain.InitialSourceCatalogPhase
import me.manga.kira.backend.sourceconfig.domain.InitialSourceCatalogPolicy
import me.manga.kira.backend.sourceconfig.domain.InitialSourceCatalogPolicyRejected
import me.manga.kira.backend.sourceconfig.domain.NewPublishedDocument
import me.manga.kira.backend.sourceconfig.domain.NewPublishedSourceCatalog
import me.manga.kira.backend.sourceconfig.domain.NewPublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedCatalogEntry
import me.manga.kira.backend.sourceconfig.domain.PublishedDocument
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalogRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalog
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import me.manga.kira.backend.sourceconfig.domain.RevisionRepository
import me.manga.kira.backend.sourceconfig.domain.SourceConfigRepository
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import me.manga.kira.backend.sourceconfig.domain.SourceRevision
import me.manga.kira.backend.sourceconfig.domain.model.RemovedSourceEntry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogEntry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogFallbackEntry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogManifest
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogV3Entry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogV3Manifest
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfigDocument
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import me.manga.kira.backend.sourceconfig.signing.DetachedSignature
import me.manga.kira.backend.sourceconfig.signing.DocumentSigner
import me.manga.kira.backend.sourceconfig.signing.DocumentSigningInput
import me.manga.kira.backend.sourceconfig.signing.SourceCatalogSignatureCodec
import me.manga.kira.backend.sourceconfig.validation.SourceConfigValidator
import me.manga.kira.backend.sourceconfig.validation.ValidationResult
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Materializes the served whole-document snapshot, v2 incremental catalog, and automated cohort-safe
 * tiered catalogs (Tier-1 strict `schemaVersion = 1` and Tier-2/Catalog v3 `schemaVersion = 2`) in
 * the same publication transaction (PLAN §9 steps 4–9 + Phase 3 OTA).
 */
@Service
@Suppress("LongParameterList")
class DocumentAssemblyService(
    private val sources: SourceConfigRepository,
    private val publishedDocuments: PublishedDocumentRepository,
    private val publishedCatalogs: PublishedSourceCatalogRepository,
    private val publishedTierCatalogs: PublishedTierCatalogRepository,
    private val revisions: RevisionRepository,
    private val validator: SourceConfigValidator,
    private val documentSigner: DocumentSigner,
    private val clock: Clock,
    private val initialCatalogPolicy: InitialSourceCatalogPolicy,
    private val clientCatalogProperties: KiraClientCatalogProperties,
    private val eventPublisher: ApplicationEventPublisher? = null,
) {

    /**
     * Materialize + persist a new snapshot from the current published state (PLAN §9 steps 4–9). MUST
     * run inside the caller's transaction (which holds the global lock) — [Propagation.MANDATORY]
     * asserts it. Returns the stored snapshot ([PublishedDocument.createdAt] is the shared instant).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun materialize(actorId: UUID): PublishedDocument {
        // MANDATORY proves a transaction, not G ownership. Reassert the exact-one singleton lock.
        publishedDocuments.lockPublicationState()
        if (!publishedDocuments.initialSourceCatalogState().publicationAdmitted) {
            throw GenericV2CutoverRejected("initial catalog bootstrap must be complete before ordinary publication")
        }
        val assemblySources = sources.findSourcesForAssembly()
        val publication = materializeLocked(assemblySources, actorId, clock.instant().truncatedTo(ChronoUnit.SECONDS))
        publishedDocuments.updatePointer(publication.document.documentRevision, publication.document.createdAt)
        return publication.document
    }

    /**
     * Only the initial transaction may use this entry. Revalidate actual effective state under G,
     * insert both artifacts, but leave the PENDING/null pointer untouched for the final receipt CAS.
     * [instant] is the initial orchestrator's one shared publication/audit/receipt clock sample.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun materializeInitialBootstrap(actorId: UUID, instant: Instant): MaterializedPublication {
        publishedDocuments.lockPublicationState()
        if (publishedDocuments.initialSourceCatalogState().phase != InitialSourceCatalogPhase.PENDING) {
            throw GenericV2CutoverRejected("initial materialization requires pending bootstrap state")
        }
        check(publishedDocuments.snapshotCount() == 0L) { "pending bootstrap has unexpected publication history" }
        val assemblySources = sources.findSourcesForAssembly()
        try {
            initialCatalogPolicy.requirePublicationInventory(sources.findAll(null), assemblySources)
        } catch (ex: InitialSourceCatalogPolicyRejected) {
            throw GenericV2CutoverRejected(ex.message ?: "initial publication inventory was rejected", ex)
        }
        check(instant.nano == 0) { "initial publication instant must use whole UTC seconds" }
        return materializeLocked(assemblySources, actorId, instant)
    }

    private fun materializeLocked(assemblySources: List<AssemblySource>, actorId: UUID, instant: Instant): MaterializedPublication {
        // ONE instant for generatedAt / all created_at values / audit / receipt.
        val generatedAt = DateTimeFormatter.ISO_INSTANT.format(instant)

        // Step 8 (part) — consume the monotonic revision (before building, since it is part of the bytes).
        val revision = publishedDocuments.nextDocumentRevision()

        // Step 5 — assemble the candidate (ordered, lifecycle injected).
        val document = buildDocument(assemblySources, generatedAt, revision)

        // Step 6 — validate the whole candidate (PLAN §8 rule 29 — defense in depth over the per-source gate).
        val validation = validator.validate(document)
        check(validation.isValid) {
            "assembled candidate document failed whole-document validation (PLAN §8 rule 29): " +
                validation.errors.joinToString { "${it.code}@${it.path}" }
        }

        // Step 7 — canonicalize + checksum the exact served bytes.
        val canonical = SourceConfigParser.canonicalDocument(document)
        val checksum = CanonicalJson.checksum(canonical)
        val previousRevision = publishedDocuments.latestPointer()
        val previousChecksum = previousRevision?.let { publishedDocuments.findChecksumByRevision(it) }
        check(previousRevision == null || previousChecksum != null) { "latest document pointer has no snapshot" }
        val signature =
            documentSigner.sign(
                DocumentSigningInput(
                    revision = revision,
                    checksum = checksum,
                    createdAt = instant,
                    previousRevision = previousRevision,
                    previousChecksum = previousChecksum,
                    documentJson = canonical,
                ),
            )

        // Step 8 — insert the snapshot with created_at = the shared instant (no DB default).
        val snapshot =
            publishedDocuments.insertSnapshot(
                NewPublishedDocument(
                    documentRevision = revision,
                    schemaVersion = SCHEMA_VERSION,
                    documentJson = canonical,
                    checksum = checksum,
                    canonVersion = CanonicalJson.CANON_VERSION,
                    sourceCount = document.sources.size,
                    createdBy = actorId,
                    createdAt = instant,
                    notes = null,
                    signatureFormat = signature?.format,
                    signatureAlgorithm = signature?.algorithm,
                    signingKeyId = signature?.keyId,
                    signatureBase64 = signature?.signatureBase64,
                    previousDocumentRevision = signature?.previousRevision,
                    previousDocumentChecksum = signature?.previousChecksum,
                ),
            )

        // Source-catalog v2 AND cohort-safe Tier-1 / Tier-2 (Catalog v3) manifests are materialized
        // in the SAME transaction and share this revision. Capabilities are recomputed dynamically
        // from stored canonical JSON so pre-V17 or stale-analyzer revisions never stay pinned at Tier 1.
        val sortedAssembly =
            assemblySources
                .sortedWith(compareBy({ it.position }, { it.api }))
                .map(::refreshCapabilities)
        val catalogResult =
            materializeCatalog(
                sortedAssembly = sortedAssembly,
                catalogRevision = revision,
                generatedAt = generatedAt,
                instant = instant,
                actorId = actorId,
                previousDocumentRevision = previousRevision,
            )
        materializeTier1Catalog(
            sortedAssembly = sortedAssembly,
            catalogRevision = revision,
            generatedAt = generatedAt,
            instant = instant,
            v2RemovedApis = catalogResult.removedApis,
            previousCatalog = catalogResult.previousCatalog,
        )
        materializeTier2Catalog(
            sortedAssembly = sortedAssembly,
            catalogRevision = revision,
            generatedAt = generatedAt,
            instant = instant,
            removedApis = catalogResult.removedApis,
        )

        eventPublisher?.publishEvent(CatalogPublishedEvent(snapshot.documentRevision))
        return MaterializedPublication(snapshot, catalogResult.catalog)
    }

    /**
     * Validate the CANDIDATE document assembled from current published state WITHOUT publishing (admin
     * `POST /documents/validate`, PLAN §4.3). Read-only preview; `generatedAt`/`revision` are placeholders
     * because validation is independent of them.
     */
    @Transactional(readOnly = true)
    fun validateCandidate(): ValidationResult {
        val document = buildDocument(sources.findSourcesForAssembly(), PLACEHOLDER_GENERATED_AT, revision = 0)
        return validator.validate(document)
    }

    /**
     * Build the document model from [assemblySources] (PLAN §9 step 5). Re-sorts by `(position ASC,
     * api ASC)` so the canonical bytes are deterministic regardless of the order the repository returned.
     */
    fun buildDocument(assemblySources: List<AssemblySource>, generatedAt: String, revision: Long): SourceConfigDocument {
        val stanzas =
            assemblySources
                .sortedWith(compareBy({ it.position }, { it.api }))
                .map { it.toStanza() }
        return SourceConfigDocument(
            schemaVersion = SCHEMA_VERSION,
            generatedAt = generatedAt,
            revision = revision,
            sources = stanzas,
        )
    }

    private fun AssemblySource.toStanza(): SourceConfig {
        val neutral = SourceConfigParser.parseCompatibleSource(canonicalContent)
        return neutral.copy(lifecycle = servedLifecycle(status))
    }

    private fun servedLifecycle(status: SourceLifecycleStatus): String = when (status) {
        SourceLifecycleStatus.ACTIVE -> "active"

        SourceLifecycleStatus.DISABLED -> "disabled"

        SourceLifecycleStatus.RETIRED -> "removed"

        SourceLifecycleStatus.DRAFT, SourceLifecycleStatus.WITHHELD, SourceLifecycleStatus.REMOVED ->
            error("status $status must never reach document assembly (PLAN §9)")
    }

    private fun materializeCatalog(
        sortedAssembly: List<AssemblySource>,
        catalogRevision: Long,
        generatedAt: String,
        instant: Instant,
        actorId: UUID,
        previousDocumentRevision: Long?,
    ): CatalogMaterialization {
        val previousCatalog = previousDocumentRevision?.let(publishedCatalogs::findByRevision)
        val currentApis = sortedAssembly.mapTo(linkedSetOf()) { it.api }
        val removedApis =
            (
                previousCatalog?.let { publishedCatalogs.removedApis(it.catalogRevision) }.orEmpty() +
                    (publishedCatalogs.previouslyPublishedApis() - currentApis)
                ).toSortedSet()

        val persistedEntries =
            sortedAssembly.mapIndexed { order, source ->
                require(source.engine == GENERIC_ENGINE) {
                    "non-generic source '${source.api}' must never enter public catalog assembly"
                }
                val (keyId, sig) = resolveSourceSignature(source)
                PublishedCatalogEntry(
                    sourceConfigId = source.sourceConfigId,
                    sourceRevisionId = source.sourceRevisionId,
                    api = source.api,
                    sourceRevision = source.revisionNumber,
                    checksum = source.checksum,
                    order = order,
                    lifecycle = catalogLifecycle(source.status),
                    engine = source.engine,
                    sourceSigningKeyId = keyId,
                    sourceSignature = sig,
                )
            }
        val manifest =
            SourceCatalogManifest(
                schemaVersion = CATALOG_SCHEMA_VERSION,
                sourceSchemaVersion = SCHEMA_VERSION,
                catalogRevision = catalogRevision,
                generatedAt = generatedAt,
                sources =
                persistedEntries.map { entry ->
                    SourceCatalogEntry(
                        api = entry.api,
                        sourceRevision = entry.sourceRevision,
                        checksum = entry.checksum,
                        order = entry.order,
                        lifecycle = entry.lifecycle,
                        engine = entry.engine,
                        sourceSigningKeyId = entry.sourceSigningKeyId,
                        sourceSignature = entry.sourceSignature,
                    )
                },
                removedSources = removedApis.map(::RemovedSourceEntry),
            )
        val canonical = CanonicalJson.canonicalize(SourceCatalogManifest.serializer(), manifest)
        val checksum = CanonicalJson.checksum(canonical)
        val manifestSignature =
            signManifest(
                catalogRevision = catalogRevision,
                previousCatalogRevision = previousCatalog?.catalogRevision,
                previousCatalogChecksum = previousCatalog?.checksum,
                checksum = checksum,
                instant = instant,
                canonicalJson = canonical,
            )
        val catalog =
            publishedCatalogs.insert(
                NewPublishedSourceCatalog(
                    catalogRevision = catalogRevision,
                    schemaVersion = CATALOG_SCHEMA_VERSION,
                    sourceSchemaVersion = SCHEMA_VERSION,
                    manifestJson = canonical,
                    checksum = checksum,
                    canonVersion = CanonicalJson.CANON_VERSION,
                    createdBy = actorId,
                    createdAt = instant,
                    signatureFormat = SourceCatalogSignatureCodec.MANIFEST_FORMAT,
                    signatureAlgorithm = manifestSignature.algorithm,
                    signingKeyId = manifestSignature.keyId,
                    signatureBase64 = manifestSignature.signatureBase64,
                    previousCatalogRevision = previousCatalog?.catalogRevision,
                    previousCatalogChecksum = previousCatalog?.checksum,
                    entries = persistedEntries,
                    removedApis = removedApis.toList(),
                ),
            )
        return CatalogMaterialization(catalog, previousCatalog, removedApis)
    }

    /**
     * Materialize Tier-1 strict `schemaVersion = 1` manifest:
     * - Chains strictly to Tier-1's OWN latest `(catalog_revision, manifest_checksum)` (or configured
     *   `tier1SeedRevision`/`tier1SeedChecksum`, or prior v2 `previousCatalog` on first V17 rollout).
     * - ZERO TOMBSTONING: any active/disabled/retired source upgraded to `minEngineVersion > 1` resolves
     *   its highest previously published Tier-1-compatible revision (keeping its lifecycle), or if none
     *   exists and it was previously in Tier-1, emits `lifecycle = "disabled"` at its last Tier-1 revision.
     */
    private fun materializeTier1Catalog(
        sortedAssembly: List<AssemblySource>,
        catalogRevision: Long,
        generatedAt: String,
        instant: Instant,
        v2RemovedApis: Set<String>,
        previousCatalog: PublishedSourceCatalog?,
    ) {
        val previousTier1 = publishedTierCatalogs.findLatestForTier(SourceCapabilityAnalyzer.ENGINE_TIER_1)
        val (previousRevision, previousChecksum) = resolveTier1Chain(previousTier1, previousCatalog, catalogRevision)
        val previousManifest =
            previousTier1?.let {
                SourceConfigParser.strictJson.decodeFromString(SourceCatalogManifest.serializer(), it.manifestJson)
            }
        val previousEntriesByApi = previousManifest?.sources?.associateBy { it.api }.orEmpty()
        val previousRemovedApis = previousManifest?.removedSources?.mapTo(linkedSetOf()) { it.api }.orEmpty()

        val tier1Entries = mutableListOf<SourceCatalogEntry>()
        for (source in sortedAssembly) {
            val entry = resolveTier1Entry(source, previousEntriesByApi[source.api], tier1Entries.size)
            if (entry != null) {
                tier1Entries += entry
            }
        }

        val currentApis = sortedAssembly.mapTo(linkedSetOf()) { it.api }
        val removedApis =
            (
                previousRemovedApis +
                    (previousEntriesByApi.keys - currentApis) +
                    if (previousTier1 == null) v2RemovedApis else emptySet()
                ).toSortedSet()

        val manifest =
            SourceCatalogManifest(
                schemaVersion = CATALOG_SCHEMA_VERSION,
                sourceSchemaVersion = SCHEMA_VERSION,
                catalogRevision = catalogRevision,
                generatedAt = generatedAt,
                sources = tier1Entries,
                removedSources = removedApis.map(::RemovedSourceEntry),
            )
        val canonical = CanonicalJson.canonicalize(SourceCatalogManifest.serializer(), manifest)
        val checksum = CanonicalJson.checksum(canonical)
        val signature = signManifest(catalogRevision, previousRevision, previousChecksum, checksum, instant, canonical)
        publishedTierCatalogs.insert(
            NewPublishedTierCatalog(
                engineTier = SourceCapabilityAnalyzer.ENGINE_TIER_1,
                catalogRevision = catalogRevision,
                schemaVersion = CATALOG_SCHEMA_VERSION,
                manifestJson = canonical,
                manifestChecksum = checksum,
                previousCatalogRevision = previousRevision,
                previousCatalogChecksum = previousChecksum,
                signatureBase64 = signature.signatureBase64,
                signingKeyId = signature.keyId,
                generatedAt = instant,
            ),
        )
    }

    /**
     * Materialize Catalog v3 (`schemaVersion = 2`) manifest for Tier-2+ clients, chaining strictly
     * to Tier-2's own latest revision and embedding per-source capability gates + signed Tier-1 fallback.
     */
    private fun materializeTier2Catalog(
        sortedAssembly: List<AssemblySource>,
        catalogRevision: Long,
        generatedAt: String,
        instant: Instant,
        removedApis: Set<String>,
    ) {
        val previousTier2 = publishedTierCatalogs.findLatestForTier(SourceCapabilityAnalyzer.ENGINE_TIER_2)
        val entries =
            sortedAssembly.mapIndexed { order, source ->
                val (keyId, sig) = resolveSourceSignature(source)
                val fallback =
                    if (source.minEngineVersion > SourceCapabilityAnalyzer.ENGINE_TIER_1) {
                        resolveTier1Fallback(source)
                    } else {
                        null
                    }
                SourceCatalogV3Entry(
                    api = source.api,
                    sourceRevision = source.revisionNumber,
                    checksum = source.checksum,
                    order = order,
                    lifecycle = catalogLifecycle(source.status),
                    engine = source.engine,
                    sourceSigningKeyId = keyId,
                    sourceSignature = sig,
                    minEngineVersion = source.minEngineVersion,
                    requiredCapabilities = source.requiredCapabilities,
                    fallback = fallback,
                )
            }
        val manifest =
            SourceCatalogV3Manifest(
                schemaVersion = CATALOG_V3_SCHEMA_VERSION,
                sourceSchemaVersion = SCHEMA_VERSION,
                catalogRevision = catalogRevision,
                generatedAt = generatedAt,
                sources = entries,
                removedSources = removedApis.map(::RemovedSourceEntry),
            )
        val canonical = CanonicalJson.canonicalize(SourceCatalogV3Manifest.serializer(), manifest)
        val checksum = CanonicalJson.checksum(canonical)
        val signature =
            signManifest(
                catalogRevision = catalogRevision,
                previousCatalogRevision = previousTier2?.catalogRevision,
                previousCatalogChecksum = previousTier2?.manifestChecksum,
                checksum = checksum,
                instant = instant,
                canonicalJson = canonical,
            )
        publishedTierCatalogs.insert(
            NewPublishedTierCatalog(
                engineTier = SourceCapabilityAnalyzer.ENGINE_TIER_2,
                catalogRevision = catalogRevision,
                schemaVersion = CATALOG_V3_SCHEMA_VERSION,
                manifestJson = canonical,
                manifestChecksum = checksum,
                previousCatalogRevision = previousTier2?.catalogRevision,
                previousCatalogChecksum = previousTier2?.manifestChecksum,
                signatureBase64 = signature.signatureBase64,
                signingKeyId = signature.keyId,
                generatedAt = instant,
            ),
        )
    }

    private fun resolveTier1Chain(previousTier1: PublishedTierCatalog?, previousCatalog: PublishedSourceCatalog?, catalogRevision: Long): Pair<Long?, String?> {
        if (previousTier1 != null) {
            return previousTier1.catalogRevision to previousTier1.manifestChecksum
        }
        val seedRev = clientCatalogProperties.tier1SeedRevision
        val seedChecksum = clientCatalogProperties.tier1SeedChecksum
        if (seedRev != null && seedChecksum != null && seedRev < catalogRevision) {
            return seedRev to seedChecksum
        }
        if (previousCatalog != null && previousCatalog.catalogRevision < catalogRevision) {
            return previousCatalog.catalogRevision to previousCatalog.checksum
        }
        return null to null
    }

    private fun resolveTier1Entry(source: AssemblySource, previousEntry: SourceCatalogEntry?, order: Int): SourceCatalogEntry? {
        if (source.minEngineVersion <= SourceCapabilityAnalyzer.ENGINE_TIER_1) {
            val (keyId, sig) = resolveSourceSignature(source)
            return SourceCatalogEntry(
                api = source.api,
                sourceRevision = source.revisionNumber,
                checksum = source.checksum,
                order = order,
                lifecycle = catalogLifecycle(source.status),
                engine = source.engine,
                sourceSigningKeyId = keyId,
                sourceSignature = sig,
            )
        }
        val fallbackRev = resolveTier1FallbackRevision(source.sourceConfigId)
        if (fallbackRev != null) {
            val (keyId, sig) =
                resolveRevisionSignature(
                    revisionId = fallbackRev.id,
                    api = source.api,
                    sourceRevision = fallbackRev.revisionNumber,
                    checksum = fallbackRev.checksum,
                    canonicalContent = fallbackRev.configCanonicalJson,
                    storedKeyId = fallbackRev.sourceSigningKeyId,
                    storedSignature = fallbackRev.sourceSignature,
                )
            return SourceCatalogEntry(
                api = source.api,
                sourceRevision = fallbackRev.revisionNumber,
                checksum = fallbackRev.checksum,
                order = order,
                lifecycle = catalogLifecycle(source.status),
                engine = source.engine,
                sourceSigningKeyId = keyId,
                sourceSignature = sig,
            )
        }
        return previousEntry?.copy(order = order, lifecycle = "disabled")
    }

    private fun resolveTier1Fallback(source: AssemblySource): SourceCatalogFallbackEntry? {
        val fallbackRev = resolveTier1FallbackRevision(source.sourceConfigId) ?: return null
        val (keyId, sig) =
            resolveRevisionSignature(
                revisionId = fallbackRev.id,
                api = source.api,
                sourceRevision = fallbackRev.revisionNumber,
                checksum = fallbackRev.checksum,
                canonicalContent = fallbackRev.configCanonicalJson,
                storedKeyId = fallbackRev.sourceSigningKeyId,
                storedSignature = fallbackRev.sourceSignature,
            )
        return SourceCatalogFallbackEntry(
            sourceRevision = fallbackRev.revisionNumber,
            minEngineVersion = fallbackRev.minEngineVersion,
            checksum = fallbackRev.checksum,
            sourceSigningKeyId = keyId,
            sourceSignature = sig,
        )
    }

    private fun refreshCapabilities(source: AssemblySource): AssemblySource {
        val parsed = SourceConfigParser.parseCompatibleSource(source.canonicalContent)
        val fresh = SourceCapabilityAnalyzer.analyze(parsed)
        if (fresh.minEngineVersion == source.minEngineVersion && fresh.requiredCapabilities == source.requiredCapabilities) {
            return source
        }
        if (source.sourceRevisionId != ZERO_UUID) {
            revisions.updateCapabilities(source.sourceRevisionId, fresh.minEngineVersion, fresh.requiredCapabilities)
        }
        return source.copy(
            minEngineVersion = fresh.minEngineVersion,
            requiredCapabilities = fresh.requiredCapabilities,
        )
    }

    private fun resolveTier1FallbackRevision(sourceConfigId: UUID): SourceRevision? {
        while (true) {
            val candidate =
                revisions.findHighestPublishedCompatibleRevision(
                    sourceConfigId,
                    SourceCapabilityAnalyzer.ENGINE_TIER_1,
                ) ?: return null
            val parsed = SourceConfigParser.parseCompatibleSource(candidate.configCanonicalJson)
            val fresh = SourceCapabilityAnalyzer.analyze(parsed)
            if (fresh.minEngineVersion != candidate.minEngineVersion || fresh.requiredCapabilities != candidate.requiredCapabilities) {
                revisions.updateCapabilities(candidate.id, fresh.minEngineVersion, fresh.requiredCapabilities)
            }
            if (fresh.minEngineVersion <= SourceCapabilityAnalyzer.ENGINE_TIER_1) {
                return candidate.copy(
                    minEngineVersion = fresh.minEngineVersion,
                    requiredCapabilities = fresh.requiredCapabilities,
                )
            }
        }
    }

    private fun resolveSourceSignature(source: AssemblySource): Pair<String, String> = resolveRevisionSignature(
        revisionId = source.sourceRevisionId,
        api = source.api,
        sourceRevision = source.revisionNumber,
        checksum = source.checksum,
        canonicalContent = source.canonicalContent,
        storedKeyId = source.sourceSigningKeyId,
        storedSignature = source.sourceSignature,
    )

    private fun resolveRevisionSignature(
        revisionId: UUID,
        api: String,
        sourceRevision: Int,
        checksum: String,
        canonicalContent: String,
        storedKeyId: String?,
        storedSignature: String?,
    ): Pair<String, String> {
        val activeKeyId = documentSigner.activeKeyId()
        if (storedKeyId != null && storedSignature != null && storedKeyId == activeKeyId) {
            return storedKeyId to storedSignature
        }
        val signed =
            requireNotNull(
                documentSigner.signDetached(
                    SourceCatalogSignatureCodec.sourcePayload(
                        api = api,
                        sourceRevision = sourceRevision,
                        checksum = checksum,
                        canonicalJson = canonicalContent,
                    ),
                ),
            ) { "source-catalog signing requires configured Ed25519 signing" }
        if (revisionId != ZERO_UUID) {
            revisions.updateSourceSignature(revisionId, signed.keyId, signed.signatureBase64)
        }
        return signed.keyId to signed.signatureBase64
    }

    private fun signManifest(
        catalogRevision: Long,
        previousCatalogRevision: Long?,
        previousCatalogChecksum: String?,
        checksum: String,
        instant: Instant,
        canonicalJson: String,
    ): DetachedSignature = requireNotNull(
        documentSigner.signDetached(
            SourceCatalogSignatureCodec.manifestPayload(
                catalogRevision = catalogRevision,
                previousCatalogRevision = previousCatalogRevision,
                previousCatalogChecksum = previousCatalogChecksum,
                checksum = checksum,
                createdAt = instant,
                manifestJson = canonicalJson,
            ),
        ),
    ) { "source-catalog signing requires configured Ed25519 signing" }

    /** V2/v3 keep server lifecycle explicit; only tombstones use `removed`. */
    private fun catalogLifecycle(status: SourceLifecycleStatus): String = when (status) {
        SourceLifecycleStatus.ACTIVE -> "active"

        SourceLifecycleStatus.DISABLED -> "disabled"

        SourceLifecycleStatus.RETIRED -> "retired"

        SourceLifecycleStatus.DRAFT, SourceLifecycleStatus.WITHHELD, SourceLifecycleStatus.REMOVED ->
            error("status $status must never reach source-catalog assembly")
    }

    private data class CatalogMaterialization(val catalog: PublishedSourceCatalog, val previousCatalog: PublishedSourceCatalog?, val removedApis: Set<String>)

    companion object {
        /** The document schema version (PLAN §7 / §8 rule 1 — `SUPPORTED_SCHEMA_VERSION`). */
        const val SCHEMA_VERSION = 1
        const val CATALOG_SCHEMA_VERSION = 1
        const val CATALOG_V3_SCHEMA_VERSION = 2
        private const val GENERIC_ENGINE = "generic"
        private const val PLACEHOLDER_GENERATED_AT = "1970-01-01T00:00:00Z"
        private val ZERO_UUID = UUID(0, 0)
    }
}

data class MaterializedPublication(val document: PublishedDocument, val catalog: PublishedSourceCatalog)
