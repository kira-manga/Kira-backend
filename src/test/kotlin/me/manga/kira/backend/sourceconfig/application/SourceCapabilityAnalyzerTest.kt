package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.sourceconfig.InitialSourceCatalogFixtures
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.domain.model.FieldSpec
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class SourceCapabilityAnalyzerTest {

    @Test
    fun `baseline generic source and all 12 v6 bootstrap sources require engine tier 1 only`() {
        val baseline = SourceCapabilityAnalyzer.analyze(SourceConfigFixtures.validGenericSource())
        assertEquals(1, baseline.minEngineVersion)
        assertTrue(baseline.requiredCapabilities.isEmpty())

        val bootstrapGeneric = InitialSourceCatalogFixtures.approvedDocument().sources.filter { it.engine == "generic" }
        assertEquals(12, bootstrapGeneric.size)
        for (source in bootstrapGeneric) {
            val caps = SourceCapabilityAnalyzer.analyze(source)
            assertEquals(1, caps.minEngineVersion, "bootstrap source '${source.api}' must stay Tier 1")
            assertTrue(caps.requiredCapabilities.isEmpty(), "bootstrap source '${source.api}' must require no Tier 2 capabilities")
        }
    }

    @Test
    fun `every Tier-2 strategy and additive Phase 1 JSON field bumps minEngineVersion to 2 with explicit capability token`() {
        val base = SourceConfigFixtures.validGenericSource()
        val cases =
            listOf(
                SourceCapabilityAnalyzer.CAP_FORMAT_DILAR_ECIES_V16 to
                    base.copy(
                        endpoints =
                        base.endpoints + ("pages" to EndpointSpec(url = "{baseUrl}/api/chapters/{chapterId}", format = "dilar-ecies-v16")),
                    ),
                SourceCapabilityAnalyzer.CAP_ENDPOINT_SINGLE_PAGE to
                    base.copy(endpoints = base.endpoints + ("home" to base.endpoints.getValue("home").copy(singlePage = true))),
                SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ENTRIES to
                    base.copy(fields = base.fields + ("chapter.entries" to FieldSpec(listPath = "releases"))),
                SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID to
                    base.copy(endpoints = base.endpoints + ("pages" to EndpointSpec(url = "{baseUrl}/chapters/{chapterId}", format = "json"))),
                SourceCapabilityAnalyzer.CAP_FIELD_TRUSTED_DOMAIN_SUFFIXES to
                    base.copy(trustedDomainSuffixes = listOf("cdn.example.com")),
                SourceCapabilityAnalyzer.CAP_FIELD_IMAGE_HEADERS to
                    base.copy(imageHeaders = mapOf("Referer" to "{baseUrl}/")),
                SourceCapabilityAnalyzer.CAP_FIELD_DEFAULT_HEADERS_POLICY to
                    base.copy(defaultHeadersPolicy = "browser"),
                SourceCapabilityAnalyzer.CAP_FIELD_IDENTITY_HOSTS to
                    base.copy(identityHosts = listOf("api.example.com")),
                SourceCapabilityAnalyzer.CAP_ENDPOINT_HEADERS to
                    base.copy(endpoints = base.endpoints + ("home" to base.endpoints.getValue("home").copy(headers = mapOf("X-Home" to "1")))),
                SourceCapabilityAnalyzer.CAP_ENDPOINT_CHALLENGE_MARKERS to
                    base.copy(endpoints = base.endpoints + ("home" to base.endpoints.getValue("home").copy(challengeMarkers = listOf("Just a moment")))),
                SourceCapabilityAnalyzer.CAP_ENDPOINT_PAGE_START to
                    base.copy(endpoints = base.endpoints + ("chapters" to EndpointSpec(url = "{baseUrl}/ch?p={page}", format = "json", pageStart = 0))),
                SourceCapabilityAnalyzer.CAP_ENDPOINT_OPTIONAL_FEATURED to
                    base.copy(endpoints = base.endpoints - "featured"),
                SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ORDER to
                    base.copy(fields = base.fields + ("chapter.order" to FieldSpec(path = "number"))),
                SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ROOT_CONTEXT to
                    base.copy(fields = base.fields + ("chapter.url" to FieldSpec(template = "{baseUrl}/{s}", vars = mapOf("s" to "root:slug")))),
            )

        for ((expectedToken, candidate) in cases) {
            val result = SourceCapabilityAnalyzer.analyze(candidate)
            assertEquals(2, result.minEngineVersion, "expected minEngineVersion=2 for $expectedToken")
            assertTrue(expectedToken in result.requiredCapabilities, "expected $expectedToken in ${result.requiredCapabilities}")
        }
    }

    @Test
    fun `chapterId placeholder in jsonBody or formBody also triggers Tier 2`() {
        val base = SourceConfigFixtures.validGenericSource()
        val jsonBodyCase =
            base.copy(
                endpoints =
                base.endpoints + ("pages" to EndpointSpec(url = "{baseUrl}/p", method = "post-json", format = "json", jsonBody = "{\"id\":\"{chapterId}\"}")),
            )
        val formBodyCase =
            base.copy(
                endpoints =
                base.endpoints +
                    (
                        "pages" to
                            EndpointSpec(
                                url = "{baseUrl}/p",
                                method = "post-form",
                                format = "json",
                                formBody = mapOf("cid" to "{chapterId}"),
                            )
                        ),
            )
        assertEquals(2, SourceCapabilityAnalyzer.analyze(jsonBodyCase).minEngineVersion)
        assertEquals(listOf(SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID), SourceCapabilityAnalyzer.analyze(jsonBodyCase).requiredCapabilities)
        assertEquals(2, SourceCapabilityAnalyzer.analyze(formBodyCase).minEngineVersion)
        assertEquals(listOf(SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID), SourceCapabilityAnalyzer.analyze(formBodyCase).requiredCapabilities)
    }

    @Test
    fun `authored config sources analyze to exact expected engine tier and capabilities`() {
        val expected =
            mapOf(
                "Dilar" to
                    SourceCapabilities(
                        minEngineVersion = 2,
                        requiredCapabilities =
                        listOf(
                            SourceCapabilityAnalyzer.CAP_ENDPOINT_SINGLE_PAGE,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ENTRIES,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ORDER,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ROOT_CONTEXT,
                            SourceCapabilityAnalyzer.CAP_FORMAT_DILAR_ECIES_V16,
                            SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID,
                        ),
                    ),
                "Lavatoons" to
                    SourceCapabilities(
                        minEngineVersion = 2,
                        requiredCapabilities = listOf(SourceCapabilityAnalyzer.CAP_ENDPOINT_SINGLE_PAGE),
                    ),
                "Mangahub" to
                    SourceCapabilities(
                        minEngineVersion = 2,
                        requiredCapabilities =
                        listOf(
                            SourceCapabilityAnalyzer.CAP_ENDPOINT_OPTIONAL_FEATURED,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ORDER,
                            SourceCapabilityAnalyzer.CAP_FIELD_DEFAULT_HEADERS_POLICY,
                            SourceCapabilityAnalyzer.CAP_FIELD_IMAGE_HEADERS,
                            SourceCapabilityAnalyzer.CAP_FIELD_TRUSTED_DOMAIN_SUFFIXES,
                        ),
                    ),
                "Mangatuk" to
                    SourceCapabilities(
                        minEngineVersion = 2,
                        requiredCapabilities =
                        listOf(
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ORDER,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ROOT_CONTEXT,
                            SourceCapabilityAnalyzer.CAP_FIELD_IDENTITY_HOSTS,
                            SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID,
                        ),
                    ),
                "Manhwatop" to
                    SourceCapabilities(
                        minEngineVersion = 1,
                        requiredCapabilities = emptyList(),
                    ),
                "Manhwaweb" to
                    SourceCapabilities(
                        minEngineVersion = 2,
                        requiredCapabilities =
                        listOf(
                            SourceCapabilityAnalyzer.CAP_ENDPOINT_OPTIONAL_FEATURED,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ENTRIES,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ORDER,
                            SourceCapabilityAnalyzer.CAP_FIELD_CHAPTER_ROOT_CONTEXT,
                            SourceCapabilityAnalyzer.CAP_TEMPLATE_CHAPTER_ID,
                        ),
                    ),
            )

        for ((api, expectedCapabilities) in expected) {
            val source = SourceConfigParser.parseStrictSource(Files.readString(Path.of("config", "sources", "$api.json")))
            assertEquals(expectedCapabilities, SourceCapabilityAnalyzer.analyze(source), "capability mismatch for $api.json")
            if (api == "Dilar") {
                assertFalse("dilar.tube" in source.previousHosts)
            }
            if (api == "Mangahub") {
                assertFalse(source.baseUrl.endsWith("/"))
                assertFalse(source.imageBase.endsWith("/"))
                assertEquals("browser", source.defaultHeadersPolicy)
                assertEquals(mapOf("Referer" to "{baseUrl}/"), source.imageHeaders)
                assertEquals(listOf("statichub.org"), source.trustedDomainSuffixes)
            }
            if (api == "Mangatuk") {
                assertEquals(listOf("api.mangatuk.com"), source.identityHosts)
            }
            if (api == "Lavatoons") {
                val itemRatingReplacements = source.fields.getValue("item.rating").transform.mapNotNull { it.args["replacement"] }
                val detailRatingReplacements = source.fields.getValue("detail.rating").transform.mapNotNull { it.args["replacement"] }
                assertTrue("\$1.\$2" in itemRatingReplacements)
                assertTrue("\$1.\$2" in detailRatingReplacements)
                assertFalse("\$1\$2" in itemRatingReplacements)
                assertFalse("\$1\$2" in detailRatingReplacements)
            }
        }
    }
}
