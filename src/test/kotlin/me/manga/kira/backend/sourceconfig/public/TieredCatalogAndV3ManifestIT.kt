package me.manga.kira.backend.sourceconfig.public

import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.config.KiraClientCatalogProperties
import me.manga.kira.backend.config.KiraClientCatalogProperties.SnapshotPin
import me.manga.kira.backend.config.KiraClientCatalogProperties.TierVersionBinding
import me.manga.kira.backend.sourceconfig.InitialSourceCatalogFixtures
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.admin.AbstractAdminSourceIT
import me.manga.kira.backend.sourceconfig.api.DocumentResponseWriter
import me.manga.kira.backend.sourceconfig.api.SourceCatalogV3Controller
import me.manga.kira.backend.sourceconfig.application.ClientCatalogQueryService
import me.manga.kira.backend.sourceconfig.application.OpenSourceRepositoryProjectionService
import me.manga.kira.backend.sourceconfig.application.SourceCapabilityAnalyzer
import me.manga.kira.backend.sourceconfig.application.StoredCatalogPairVerifier
import me.manga.kira.backend.sourceconfig.domain.PublishedDocumentRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalogRepository
import me.manga.kira.backend.sourceconfig.domain.PublishedTierCatalogRepository
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.domain.model.OpenSourceRepositoryManifest
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogEntry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogFallbackEntry
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogManifest
import me.manga.kira.backend.sourceconfig.domain.model.SourceCatalogV3Manifest
import me.manga.kira.backend.sourceconfig.signing.DocumentSigner
import me.manga.kira.backend.sourceconfig.signing.SourceCatalogSignatureCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.get
import org.springframework.transaction.PlatformTransactionManager
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64

class TieredCatalogAndV3ManifestIT : AbstractAdminSourceIT() {

    @Autowired
    private lateinit var signer: DocumentSigner

    @Autowired
    private lateinit var publishedDocumentRepository: PublishedDocumentRepository

    @Autowired
    private lateinit var publishedSourceCatalogRepository: PublishedSourceCatalogRepository

    @Autowired
    private lateinit var publishedTierCatalogRepository: PublishedTierCatalogRepository

    @Autowired
    private lateinit var storedCatalogPairVerifier: StoredCatalogPairVerifier

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `tiered manifests freeze Tier-2 upgraded sources for Tier-1 without tombstoning and expose signed v3 fallback`() {
        bootstrapInitialCatalog()

        // 1) After initial Tier-1 bootstrap, both Tier-1 (engineVersion=1) and v3 (engineVersion=2) materialize cleanly.
        val initialTier1Resp = fetchV3Manifest(engineVersion = 1)
        val initialV3Resp = fetchV3Manifest(engineVersion = 2)
        val initialTier1 = servedJson.decodeFromString(SourceCatalogManifest.serializer(), initialTier1Resp.body)
        val initialV3 = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), initialV3Resp.body)

        assertEquals(1, initialTier1.schemaVersion)
        assertEquals(2, initialV3.schemaVersion)
        assertEquals(initialTier1.catalogRevision, initialV3.catalogRevision)
        assertEquals(initialGenericApis, initialTier1.sources.map { it.api })
        assertEquals(initialGenericApis, initialV3.sources.map { it.api })
        assertTrue(initialV3.sources.all { it.minEngineVersion == 1 && it.requiredCapabilities.isEmpty() && it.fallback == null })
        assertVerifiedManifest(initialTier1Resp, initialTier1.catalogRevision, expectedPrevRev = null, expectedPrevChecksum = null)
        assertVerifiedManifest(initialV3Resp, initialV3.catalogRevision, expectedPrevRev = null, expectedPrevChecksum = null)

        val dilarR1 = initialTier1.sources.first { it.api == "DilarV2" }
        val teamXR1 = initialTier1.sources.first { it.api == "Team X" }
        assertEquals(1, dilarR1.sourceRevision)
        assertEquals(1, teamXR1.sourceRevision)

        // Verify persisted revision capabilities and per-source signature in PostgreSQL.
        val storedRevisionCountWithSig =
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM source_config_revisions WHERE source_signature IS NOT NULL AND source_signing_key_id IS NOT NULL",
                Long::class.java,
            )!!
        assertTrue(storedRevisionCountWithSig >= 12L, "published generic revisions must persist per-source signatures")

        // 2) Publish DilarV2 r2 using Tier-2 capabilities (trustedDomainSuffixes + imageHeaders + defaultHeadersPolicy="browser")
        //    AND publish Team X r2 moving domains (olympustaff.com -> fareeqx.com).
        val bootstrapSources = InitialSourceCatalogFixtures.approvedDocument().sources.associateBy { it.api }
        val dilarTier2Model =
            bootstrapSources.getValue("DilarV2").copy(
                trustedDomainSuffixes = listOf("dilar.tube"),
                imageHeaders = mapOf("Referer" to "{baseUrl}/"),
                defaultHeadersPolicy = "browser",
            )
        createRevision("DilarV2", dilarTier2Model).andExpect { status { isCreated() } }
        publish("DilarV2", 2).andExpect { status { isOk() } }

        val tier1AfterDilar = fetchV3Manifest(engineVersion = 1)
        val v3AfterDilar = fetchV3Manifest(engineVersion = 2)
        val tier1AfterDilarManifest = servedJson.decodeFromString(SourceCatalogManifest.serializer(), tier1AfterDilar.body)
        val v3AfterDilarManifest = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), v3AfterDilar.body)

        // Verify Team X domain move as a subsequent publish (r2 -> next.fareeqx.com).
        val teamXDomainMoveModel =
            bootstrapSources.getValue("Team X").copy(
                baseUrl = "https://next.fareeqx.com",
                previousHosts = (bootstrapSources.getValue("Team X").previousHosts + "fareeqx.com").distinct(),
            )
        createRevision("Team X", teamXDomainMoveModel).andExpect { status { isCreated() } }
        publish("Team X", 2).andExpect { status { isOk() } }

        val tier1FinalResp = fetchV3Manifest(engineVersion = 1)
        val v3FinalResp = fetchV3Manifest(engineVersion = 2)
        val tier1Final = servedJson.decodeFromString(SourceCatalogManifest.serializer(), tier1FinalResp.body)
        val v3Final = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), v3FinalResp.body)

        // Tier-1 strict schemaVersion=1 delivers Team X r2 AND freezes DilarV2 at r1 (NOT omitted, NOT tombstoned!).
        assertEquals(1, tier1Final.schemaVersion)
        assertTrue(tier1Final.removedSources.isEmpty(), "upgraded Tier-2 source must NEVER be tombstoned in Tier-1")
        val tier1TeamX = tier1Final.sources.first { it.api == "Team X" }
        val tier1Dilar = tier1Final.sources.first { it.api == "DilarV2" }
        assertEquals(2, tier1TeamX.sourceRevision)
        assertNotEquals(teamXR1.checksum, tier1TeamX.checksum)
        assertEquals(1, tier1Dilar.sourceRevision, "Tier-1 must freeze DilarV2 at its highest Tier-1 revision (r1)")
        assertEquals(dilarR1.checksum, tier1Dilar.checksum)
        assertEquals("active", tier1Dilar.lifecycle)

        // Unbroken Tier-1 chain across all 3 publishes (NEVER chained to Tier-2's checksum!).
        assertVerifiedManifest(
            tier1AfterDilar,
            tier1AfterDilarManifest.catalogRevision,
            expectedPrevRev = initialTier1.catalogRevision,
            expectedPrevChecksum = initialTier1Resp.checksum,
        )
        assertVerifiedManifest(
            tier1FinalResp,
            tier1Final.catalogRevision,
            expectedPrevRev = tier1AfterDilarManifest.catalogRevision,
            expectedPrevChecksum = tier1AfterDilar.checksum,
        )

        // Catalog v3 (/api/v3/source-config/manifest?engineVersion=2) delivers schemaVersion=2 with capabilities + signed fallback.
        assertV3FinalState(v3FinalResp, v3Final, v3AfterDilar, v3AfterDilarManifest, initialV3, initialV3Resp, dilarR1)
        assertV3ConditionalGetAndValidation(v3FinalResp)
        assertV2RemainsSchemaVersion1()
    }

    private fun assertV3FinalState(
        v3FinalResp: ManifestResponse,
        v3Final: SourceCatalogV3Manifest,
        v3AfterDilar: ManifestResponse,
        v3AfterDilarManifest: SourceCatalogV3Manifest,
        initialV3: SourceCatalogV3Manifest,
        initialV3Resp: ManifestResponse,
        dilarR1: SourceCatalogEntry,
    ) {
        assertEquals(2, v3Final.schemaVersion)
        assertEquals(SourceCatalogV3Controller.V3_MANIFEST_CACHE_CONTROL, v3FinalResp.cacheControl)
        assertVerifiedManifest(
            v3AfterDilar,
            v3AfterDilarManifest.catalogRevision,
            expectedPrevRev = initialV3.catalogRevision,
            expectedPrevChecksum = initialV3Resp.checksum,
        )
        assertVerifiedManifest(
            v3FinalResp,
            v3Final.catalogRevision,
            expectedPrevRev = v3AfterDilarManifest.catalogRevision,
            expectedPrevChecksum = v3AfterDilar.checksum,
        )
        val v3TeamX = v3Final.sources.first { it.api == "Team X" }
        val v3Dilar = v3Final.sources.first { it.api == "DilarV2" }
        assertEquals(2, v3TeamX.sourceRevision)
        assertEquals(1, v3TeamX.minEngineVersion)
        assertTrue(v3TeamX.requiredCapabilities.isEmpty())
        assertNull(v3TeamX.fallback)

        assertEquals(2, v3Dilar.sourceRevision)
        assertEquals(2, v3Dilar.minEngineVersion)
        assertEquals(
            listOf(
                SourceCapabilityAnalyzer.CAP_FIELD_DEFAULT_HEADERS_POLICY,
                SourceCapabilityAnalyzer.CAP_FIELD_IMAGE_HEADERS,
                SourceCapabilityAnalyzer.CAP_FIELD_TRUSTED_DOMAIN_SUFFIXES,
            ),
            v3Dilar.requiredCapabilities,
        )
        val fallback = requireNotNull(v3Dilar.fallback)
        assertEquals(1, fallback.sourceRevision)
        assertEquals(1, fallback.minEngineVersion)
        assertEquals(dilarR1.checksum, fallback.checksum)
        assertEquals(dilarR1.sourceSignature, fallback.sourceSignature)
        assertFallbackArtifactVerifies(fallback)
    }

    private fun assertFallbackArtifactVerifies(fallback: SourceCatalogFallbackEntry) {
        val dilarR1Body =
            mockMvc.get("/api/v3/source-config/sources/DilarV2/revisions/1")
                .andExpect { status { isOk() } }
                .andReturn().response.contentAsString
        assertEquals(fallback.checksum, Sha256.hexUtf8(dilarR1Body))
        assertTrue(
            verify(
                publicKey(fallback.sourceSigningKeyId),
                SourceCatalogSignatureCodec.sourcePayload("DilarV2", 1, fallback.checksum, dilarR1Body),
                fallback.sourceSignature,
            ),
        )
    }

    private fun assertV3ConditionalGetAndValidation(v3FinalResp: ManifestResponse) {
        mockMvc.get("/api/v3/source-config/manifest") {
            param("engineVersion", "2")
            header(HttpHeaders.IF_NONE_MATCH, v3FinalResp.etag)
        }.andExpect {
            status { isNotModified() }
            content { string("") }
        }
        mockMvc.get("/api/v3/source-config/manifest") {
            param("engineVersion", "2")
            header(HttpHeaders.IF_NONE_MATCH, "W/${v3FinalResp.etag}")
        }.andExpect {
            status { isNotModified() }
            content { string("") }
        }
        for (bad in listOf("0", "-1", "abc", "101")) {
            mockMvc.get("/api/v3/source-config/manifest") {
                param("engineVersion", bad)
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.errors[0].code") { value("INVALID_ENGINE_VERSION") }
            }
        }
    }

    private fun assertV2RemainsSchemaVersion1() {
        val v2Body =
            mockMvc.get("/api/v2/source-config/manifest")
                .andExpect { status { isOk() } }
                .andReturn().response.contentAsString
        val v2Manifest = servedJson.decodeFromString(SourceCatalogManifest.serializer(), v2Body)
        assertEquals(1, v2Manifest.schemaVersion)
    }

    @Test
    fun `app versions 1_0_5 and 1_0_6 mapped via tierVersions receive signed Tier-1 manifest with unbroken chain across 3 publishes`() {
        val routedQueryService =
            ClientCatalogQueryService(
                config =
                KiraClientCatalogProperties(
                    enabled = false,
                    tierVersions =
                    listOf(
                        TierVersionBinding(appVersion = "1.0.5", engineTier = 1),
                        TierVersionBinding(appVersion = "1.0.6", engineTier = 1),
                    ),
                ),
                documents = publishedDocumentRepository,
                catalogs = publishedSourceCatalogRepository,
                verifier = storedCatalogPairVerifier,
                transactionManager = transactionManager,
                tierCatalogs = publishedTierCatalogRepository,
            )

        // Publish 1: initial Tier-1 bootstrap.
        bootstrapInitialCatalog()
        val m1 = requireNotNull(routedQueryService.manifestForClient(listOf("1.0.6")))
        val m1For105 = requireNotNull(routedQueryService.manifestForClient(listOf("1.0.5")))
        assertEquals(m1.checksum, m1For105.checksum)
        assertEquals(1, m1.schemaVersion)
        assertNull(m1.previousCatalogRevision)
        assertNull(m1.previousCatalogChecksum)

        // Publish 2: DilarV2 moves to Tier-2 (dilar-ecies-v16 on custom HTTPS origin).
        val bootstrapSources = InitialSourceCatalogFixtures.approvedDocument().sources.associateBy { it.api }
        val dilarEncrypted =
            bootstrapSources.getValue("DilarV2").copy(
                baseUrl = "https://mirror.dilar.example",
                usesCapturedHeaders = false,
                headers = emptyMap(),
                endpoints =
                bootstrapSources.getValue("DilarV2").endpoints +
                    (
                        "pages" to
                            EndpointSpec(
                                url = "{baseUrl}/api/chapters/{chapterId}",
                                format = "dilar-ecies-v16",
                                root = "pages",
                            )
                        ),
            )
        createRevision("DilarV2", dilarEncrypted).andExpect { status { isCreated() } }
        publish("DilarV2", 2).andExpect { status { isOk() } }

        routedQueryService.invalidateCache()
        val m2 = requireNotNull(routedQueryService.manifestForClient(listOf("1.0.6")))
        assertEquals(1, m2.schemaVersion)
        assertEquals(m1.catalogRevision, m2.previousCatalogRevision, "chainAdvances() must link directly to Tier-1 rev 1")
        assertEquals(m1.checksum, m2.previousCatalogChecksum, "chainAdvances() must link directly to Tier-1 rev 1 checksum")
        val m2Parsed = servedJson.decodeFromString(SourceCatalogManifest.serializer(), m2.manifestJson)
        assertEquals(1, m2Parsed.sources.first { it.api == "DilarV2" }.sourceRevision)
        assertTrue(m2Parsed.removedSources.isEmpty())

        // Publish 3: Team X domain migration (fareeqx.com -> next.fareeqx.com).
        val teamXMove =
            bootstrapSources.getValue("Team X").copy(
                baseUrl = "https://next.fareeqx.com",
                previousHosts = (bootstrapSources.getValue("Team X").previousHosts + "fareeqx.com").distinct(),
            )
        createRevision("Team X", teamXMove).andExpect { status { isCreated() } }
        publish("Team X", 2).andExpect { status { isOk() } }

        routedQueryService.invalidateCache()
        val m3 = requireNotNull(routedQueryService.manifestForClient(listOf("1.0.6")))
        assertEquals(1, m3.schemaVersion)
        assertEquals(m2.catalogRevision, m3.previousCatalogRevision, "chainAdvances() must link directly to Tier-1 rev 2")
        assertEquals(m2.checksum, m3.previousCatalogChecksum, "chainAdvances() must link directly to Tier-1 rev 2 checksum")
        val m3Parsed = servedJson.decodeFromString(SourceCatalogManifest.serializer(), m3.manifestJson)
        assertEquals(2, m3Parsed.sources.first { it.api == "Team X" }.sourceRevision)
        assertEquals(1, m3Parsed.sources.first { it.api == "DilarV2" }.sourceRevision)

        // Confirm Tier-1 checksums are distinct from Tier-2 checksums once Tier-2 diverges.
        val tier2Latest = requireNotNull(publishedTierCatalogRepository.findLatestForTier(2))
        assertEquals(m3.catalogRevision, tier2Latest.catalogRevision)
        assertNotEquals(m3.checksum, tier2Latest.manifestChecksum)
        assertNotEquals(m3.previousCatalogChecksum, tier2Latest.previousCatalogChecksum)
    }

    @Test
    fun `promoting a WITHHELD legacy source directly to generic Tier-2 never leaks legacy r1 into Tier-1 or v3 fallback`() {
        bootstrapInitialCatalog()
        val lavatoonsTier2 =
            SourceConfigFixtures.validGenericSource("Lavatoons").copy(
                trustedDomainSuffixes = listOf("lavatoons.example"),
                defaultHeadersPolicy = "browser",
            )
        createRevision("Lavatoons", lavatoonsTier2).andExpect { status { isCreated() } }
        publish("Lavatoons", 2).andExpect { status { isOk() } }
        enable("Lavatoons").andExpect { status { isOk() } }

        val tier1 = servedJson.decodeFromString(SourceCatalogManifest.serializer(), fetchV3Manifest(engineVersion = 1).body)
        val v3 = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), fetchV3Manifest(engineVersion = 2).body)

        assertFalse(tier1.sources.any { it.api == "Lavatoons" }, "WITHHELD legacy r1 must never appear in Tier-1")
        assertFalse(tier1.removedSources.any { it.api == "Lavatoons" }, "promoted source must not be tombstoned in Tier-1")
        assertEquals((0 until tier1.sources.size).toList(), tier1.sources.map { it.order })

        val v3Lava = v3.sources.first { it.api == "Lavatoons" }
        assertEquals(2, v3Lava.sourceRevision)
        assertEquals(2, v3Lava.minEngineVersion)
        assertNull(v3Lava.fallback, "legacy WITHHELD r1 must never be emitted as v3 fallback")
    }

    @Test
    fun `brand-new Tier-2-only source is omitted from Tier-1 with contiguous order and null v3 fallback`() {
        bootstrapInitialCatalog()
        val tier2Only =
            SourceConfigFixtures.validGenericSource("Tier2OnlySrc").copy(
                imageHeaders = mapOf("Referer" to "{baseUrl}/"),
                endpoints =
                SourceConfigFixtures.validGenericSource("Tier2OnlySrc").endpoints.let { eps ->
                    eps + ("home" to eps.getValue("home").copy(challengeMarkers = listOf("Just a moment")))
                },
            )
        createSource(tier2Only).andExpect { status { isCreated() } }
        publish("Tier2OnlySrc", 1).andExpect { status { isOk() } }

        val tier1 = servedJson.decodeFromString(SourceCatalogManifest.serializer(), fetchV3Manifest(engineVersion = 1).body)
        val v3 = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), fetchV3Manifest(engineVersion = 2).body)

        assertFalse(tier1.sources.any { it.api == "Tier2OnlySrc" })
        assertFalse(tier1.removedSources.any { it.api == "Tier2OnlySrc" })
        assertEquals((0 until tier1.sources.size).toList(), tier1.sources.map { it.order })

        val v3Entry = v3.sources.first { it.api == "Tier2OnlySrc" }
        assertEquals(1, v3Entry.sourceRevision)
        assertEquals(2, v3Entry.minEngineVersion)
        assertEquals(
            listOf(SourceCapabilityAnalyzer.CAP_ENDPOINT_CHALLENGE_MARKERS, SourceCapabilityAnalyzer.CAP_FIELD_IMAGE_HEADERS),
            v3Entry.requiredCapabilities,
        )
        assertNull(v3Entry.fallback)
    }

    @Test
    fun `tierVersions with client-catalog enabled verifies startup routes Tier-1 and preserves baseline fallback`() {
        val receipt = bootstrapInitialCatalog()
        val baselinePin = SnapshotPin(receipt.documentRevision, receipt.documentChecksum, receipt.catalogChecksum)
        val enabledQuery =
            ClientCatalogQueryService(
                config =
                KiraClientCatalogProperties(
                    enabled = true,
                    baseline = baselinePin,
                    currentVersions = listOf("2.0.0"),
                    tierVersions =
                    listOf(
                        TierVersionBinding(appVersion = "1.0.5", engineTier = 1),
                        TierVersionBinding(appVersion = "1.0.6", engineTier = 1),
                    ),
                ),
                documents = publishedDocumentRepository,
                catalogs = publishedSourceCatalogRepository,
                verifier = storedCatalogPairVerifier,
                transactionManager = transactionManager,
                tierCatalogs = publishedTierCatalogRepository,
            )
        enabledQuery.validateStartup()

        // Pre-first-publish V17 rollout safety: deleting tier rows falls back to verified v2 baseline without 503.
        jdbcTemplate.update("DELETE FROM published_tier_catalogs")
        enabledQuery.invalidateCache()
        val preTierManifest = requireNotNull(enabledQuery.manifestForClient(listOf("1.0.6")))
        assertEquals(receipt.catalogChecksum, preTierManifest.checksum)

        // First publish after V17 rollout chains Tier-1 directly to prior v2 catalog checksum (zero chainAdvances fork).
        val bootstrapSources = InitialSourceCatalogFixtures.approvedDocument().sources.associateBy { it.api }
        val dilarTier2 = bootstrapSources.getValue("DilarV2").copy(defaultHeadersPolicy = "browser")
        createRevision("DilarV2", dilarTier2).andExpect { status { isCreated() } }
        publish("DilarV2", 2).andExpect { status { isOk() } }

        enabledQuery.invalidateCache()
        val tier1For106 = requireNotNull(enabledQuery.manifestForClient(listOf("1.0.6")))
        val tier1For105 = requireNotNull(enabledQuery.manifestForClient(listOf("1.0.5")))
        val currentFor200 = requireNotNull(enabledQuery.manifestForClient(listOf("2.0.0")))
        val baselineForUnknown = requireNotNull(enabledQuery.manifestForClient(null))

        assertEquals(tier1For106.checksum, tier1For105.checksum)
        assertEquals(1, tier1For106.schemaVersion)
        assertEquals(receipt.catalogRevision, tier1For106.previousCatalogRevision)
        assertEquals(receipt.catalogChecksum, tier1For106.previousCatalogChecksum)
        val tier1Parsed = servedJson.decodeFromString(SourceCatalogManifest.serializer(), tier1For106.manifestJson)
        val currentParsed = servedJson.decodeFromString(SourceCatalogManifest.serializer(), currentFor200.manifestJson)
        assertEquals(1, tier1Parsed.sources.first { it.api == "DilarV2" }.sourceRevision)
        assertEquals(2, currentParsed.sources.first { it.api == "DilarV2" }.sourceRevision)
        assertEquals(receipt.catalogChecksum, baselineForUnknown.checksum)
    }

    @Test
    fun `dynamic capability re-analysis at publish and assembly refreshes stale pre-V17 Tier-1 rows`() {
        bootstrapInitialCatalog()
        val staleTier2 =
            SourceConfigFixtures.validGenericSource("StaleTier2").copy(
                endpoints = SourceConfigFixtures.validGenericSource("StaleTier2").endpoints - "featured",
            )
        createSource(staleTier2).andExpect { status { isCreated() } }
        // Simulate a pre-V17 / stale-analyzer draft pinned at min_engine_version = 1.
        jdbcTemplate.update(
            """
            UPDATE source_config_revisions r
            SET min_engine_version = 1, required_capabilities = '[]'::jsonb
            FROM source_configs s
            WHERE r.source_config_id = s.id AND s.api = 'StaleTier2'
            """.trimIndent(),
        )

        publish("StaleTier2", 1).andExpect { status { isOk() } }

        val refreshedVersion =
            jdbcTemplate.queryForObject(
                """
                SELECT r.min_engine_version FROM source_config_revisions r
                JOIN source_configs s ON s.id = r.source_config_id
                WHERE s.api = 'StaleTier2' AND r.revision_number = 1
                """.trimIndent(),
                Int::class.java,
            )!!
        assertEquals(2, refreshedVersion, "publish/assembly must refresh stale revision capabilities in DB")

        val tier1 = servedJson.decodeFromString(SourceCatalogManifest.serializer(), fetchV3Manifest(engineVersion = 1).body)
        val v3 = servedJson.decodeFromString(SourceCatalogV3Manifest.serializer(), fetchV3Manifest(engineVersion = 2).body)
        assertFalse(tier1.sources.any { it.api == "StaleTier2" }, "stale Tier-2 revision must never leak into Tier-1")
        val v3Entry = v3.sources.first { it.api == "StaleTier2" }
        assertEquals(2, v3Entry.minEngineVersion)
        assertEquals(listOf(SourceCapabilityAnalyzer.CAP_ENDPOINT_OPTIONAL_FEATURED), v3Entry.requiredCapabilities)
    }

    @Test
    fun `open-repository json projects active generic Tier-2 sources with ETag and 304 support`() {
        mockMvc.get("/api/v3/source-config/open-repository.json").andExpect {
            status { isNotFound() }
            jsonPath("$.errors[0].code") { value("NO_PUBLISHED_DOCUMENT") }
        }

        bootstrapInitialCatalog()
        val adultTier2 =
            SourceConfigFixtures.validGenericSource("OpenAdult").copy(
                siteState = "ADULT_18_PLUS",
                defaultHeadersPolicy = "browser",
            )
        createSource(adultTier2).andExpect { status { isCreated() } }
        publish("OpenAdult", 1).andExpect { status { isOk() } }

        val disabledSource = SourceConfigFixtures.validGenericSource("OpenDisabled")
        createSource(disabledSource).andExpect { status { isCreated() } }
        publish("OpenDisabled", 1).andExpect { status { isOk() } }
        disable("OpenDisabled").andExpect { status { isOk() } }

        val response =
            mockMvc.get("/api/v3/source-config/open-repository.json")
                .andExpect {
                    status { isOk() }
                    header { string(HttpHeaders.CACHE_CONTROL, DocumentResponseWriter.CACHE_CONTROL_VALUE) }
                    header { string(DocumentResponseWriter.NOSNIFF_HEADER, DocumentResponseWriter.NOSNIFF_VALUE) }
                    header { exists(HttpHeaders.ETAG) }
                }.andReturn().response

        val manifest = servedJson.decodeFromString(OpenSourceRepositoryManifest.serializer(), response.contentAsString)
        assertEquals(OpenSourceRepositoryProjectionService.FORMAT_VERSION, manifest.formatVersion)
        assertEquals(OpenSourceRepositoryProjectionService.KIND, manifest.kind)
        assertEquals(OpenSourceRepositoryProjectionService.OFFICIAL_REPO_ID, manifest.repo.id)
        assertEquals(OpenSourceRepositoryProjectionService.OFFICIAL_REPO_NAME, manifest.repo.name)
        assertFalse(manifest.sources.any { it.id == "OpenDisabled" }, "disabled sources must be excluded from open-repository projection")
        val adultEntry = manifest.sources.first { it.id == "OpenAdult" }
        assertTrue(adultEntry.nsfw)
        assertEquals("1", adultEntry.version)
        assertEquals(2, adultEntry.minEngineVersion)
        assertEquals(listOf(SourceCapabilityAnalyzer.CAP_FIELD_DEFAULT_HEADERS_POLICY), adultEntry.requiredCapabilities)
        assertEquals("OpenAdult", adultEntry.config.api)

        val etag = requireNotNull(response.getHeader(HttpHeaders.ETAG))
        mockMvc.get("/api/v3/source-config/open-repository.json") {
            header(HttpHeaders.IF_NONE_MATCH, etag)
        }.andExpect {
            status { isNotModified() }
            content { string("") }
        }
        mockMvc.get("/api/v3/source-config/open-repository.json") {
            header(HttpHeaders.IF_NONE_MATCH, "W/$etag")
        }.andExpect {
            status { isNotModified() }
            content { string("") }
        }
    }

    private fun fetchV3Manifest(engineVersion: Int): ManifestResponse {
        val response =
            mockMvc.get("/api/v3/source-config/manifest") {
                param("engineVersion", engineVersion.toString())
            }.andExpect {
                status { isOk() }
                header { string("X-Config-Signature-Format", SourceCatalogSignatureCodec.MANIFEST_FORMAT) }
                header { string("X-Config-Signature-Algorithm", "Ed25519") }
                header { string(HttpHeaders.CACHE_CONTROL, SourceCatalogV3Controller.V3_MANIFEST_CACHE_CONTROL) }
            }.andReturn().response
        return ManifestResponse(
            body = response.contentAsString,
            etag = requireNotNull(response.getHeader(HttpHeaders.ETAG)),
            cacheControl = requireNotNull(response.getHeader(HttpHeaders.CACHE_CONTROL)),
            checksum = requireNotNull(response.getHeader("X-Config-Checksum")),
            keyId = requireNotNull(response.getHeader("X-Config-Signing-Key-Id")),
            signature = requireNotNull(response.getHeader("X-Config-Signature")),
            previousRevision = response.getHeader("X-Config-Previous-Revision")?.toLong(),
            previousChecksum = response.getHeader("X-Config-Previous-Checksum"),
            createdAt = Instant.parse(requireNotNull(response.getHeader("X-Config-Created-At"))),
        )
    }

    private fun assertVerifiedManifest(response: ManifestResponse, catalogRevision: Long, expectedPrevRev: Long?, expectedPrevChecksum: String?) {
        assertEquals(Sha256.hexUtf8(response.body), response.checksum)
        assertEquals(expectedPrevRev, response.previousRevision)
        assertEquals(expectedPrevChecksum, response.previousChecksum)
        val payload =
            SourceCatalogSignatureCodec.manifestPayload(
                catalogRevision = catalogRevision,
                previousCatalogRevision = response.previousRevision,
                previousCatalogChecksum = response.previousChecksum,
                checksum = response.checksum,
                createdAt = response.createdAt,
                manifestJson = response.body,
            )
        assertTrue(verify(publicKey(response.keyId), payload, response.signature), "manifest Ed25519 signature must verify")
    }

    private fun publicKey(keyId: String): PublicKey = KeyFactory
        .getInstance("Ed25519")
        .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(requireNotNull(signer.publicKeys()[keyId]))))

    private fun verify(publicKey: PublicKey, payload: ByteArray, signatureBase64: String): Boolean = Signature
        .getInstance("Ed25519")
        .run {
            initVerify(publicKey)
            update(payload)
            verify(Base64.getDecoder().decode(signatureBase64))
        }

    private data class ManifestResponse(
        val body: String,
        val etag: String,
        val cacheControl: String,
        val checksum: String,
        val keyId: String,
        val signature: String,
        val previousRevision: Long?,
        val previousChecksum: String?,
        val createdAt: Instant,
    )
}
