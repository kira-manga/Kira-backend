package me.manga.kira.backend.sourceconfig.validation

import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.application.SharedSourceDeclarationValidator
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.domain.model.FieldSpec
import me.manga.kira.backend.sourceconfig.domain.model.FilterConditionSpec
import me.manga.kira.backend.sourceconfig.domain.model.FilterDefinition
import me.manga.kira.backend.sourceconfig.domain.model.FilterOptionSpec
import me.manga.kira.backend.sourceconfig.domain.model.FilterRequestSpec
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig
import me.manga.kira.backend.sourceconfig.domain.model.TransformSpec
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import me.manga.kira.backend.sourceconfig.validation.rules.ComplexityRules
import me.manga.kira.backend.sourceconfig.validation.rules.FieldRules
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Verifies Phase 1 validator parity with `kira-source-engine`'s `DefaultSourceConfigValidator`
 * across all 8 drift closures and additive schema fields.
 */
class SourceConfigValidatorPhase1ParityTest {
    private val validator = SourceConfigValidator(declarations = SharedSourceDeclarationValidator())

    private fun codes(source: SourceConfig): Set<String> = validator.validate(SourceConfigFixtures.document(source)).errors.map { it.code }.toSet()

    @Test
    fun `drift 1 - all 12 forbidden static headers are rejected across headers imageHeaders endpoint headers and header filters`() {
        val forbidden =
            listOf(
                "cookie",
                "set-cookie",
                "proxy-authorization",
                "host",
                "content-length",
                "transfer-encoding",
                "connection",
                "upgrade",
                "keep-alive",
                "te",
                "trailer",
                "proxy-connection",
            )
        val base = SourceConfigFixtures.validGenericSource()
        for (name in forbidden) {
            assertTrue(ValidationCodes.FORBIDDEN_HEADER in codes(base.copy(headers = mapOf(name to "v"))), "headers: $name")
            assertTrue(ValidationCodes.FORBIDDEN_HEADER in codes(base.copy(imageHeaders = mapOf(name to "v"))), "imageHeaders: $name")
            val epWithHeader = base.endpoints.getValue("home").copy(headers = mapOf(name to "v"))
            assertTrue(ValidationCodes.FORBIDDEN_HEADER in codes(base.copy(endpoints = base.endpoints + ("home" to epWithHeader))), "endpoint.headers: $name")
            val filter =
                FilterDefinition(
                    id = "hdr",
                    label = "Header",
                    type = "text",
                    request = FilterRequestSpec(target = "header", param = name),
                )
            assertTrue(ValidationCodes.FORBIDDEN_HEADER in codes(base.copy(filters = listOf(filter))), "filter header: $name")
        }
    }

    @Test
    fun `drift 2 - printable ASCII header values defaultHeadersPolicy pageStart and challengeMarkers`() {
        val base = SourceConfigFixtures.validGenericSource()
        val badValues = listOf("bad\r\nvalue", "bad\tvalue", "bad\u0000value", "café", "bad\u0085value")
        for (bad in badValues) {
            assertTrue(ValidationCodes.HEADER_VALUE_INVALID in codes(base.copy(headers = mapOf("X-Test" to bad))))
            assertTrue(ValidationCodes.HEADER_VALUE_INVALID in codes(base.copy(imageHeaders = mapOf("X-Test" to bad))))
            val ep = base.endpoints.getValue("home").copy(headers = mapOf("X-Test" to bad))
            assertTrue(ValidationCodes.HEADER_VALUE_INVALID in codes(base.copy(endpoints = base.endpoints + ("home" to ep))))
            val filter =
                FilterDefinition(
                    id = "hdr",
                    label = "Header",
                    type = "text",
                    default = bad,
                    request = FilterRequestSpec(target = "header", param = "X-Test"),
                )
            assertTrue(ValidationCodes.HEADER_VALUE_INVALID in codes(base.copy(filters = listOf(filter))))
        }

        assertTrue(codes(base.copy(defaultHeadersPolicy = "none")).isEmpty())
        assertTrue(codes(base.copy(defaultHeadersPolicy = "browser")).isEmpty())
        assertTrue(ValidationCodes.UNKNOWN_DEFAULT_HEADERS_POLICY in codes(base.copy(defaultHeadersPolicy = "custom")))

        val chaptersZero = EndpointSpec(url = "{baseUrl}/c/{id}", format = "json", pageStart = 0)
        assertTrue(codes(base.copy(endpoints = base.endpoints + ("chapters" to chaptersZero))).isEmpty())
        val chaptersNeg = EndpointSpec(url = "{baseUrl}/c/{id}", format = "json", pageStart = -1)
        assertTrue(ValidationCodes.ENDPOINT_PAGE_START_INVALID in codes(base.copy(endpoints = base.endpoints + ("chapters" to chaptersNeg))))

        val validMarkers = base.endpoints.getValue("home").copy(challengeMarkers = listOf("Just a moment", "cf-browser-verification"))
        assertTrue(codes(base.copy(endpoints = base.endpoints + ("home" to validMarkers))).isEmpty())
        val blankMarker = base.endpoints.getValue("home").copy(challengeMarkers = listOf("   "))
        assertTrue(ValidationCodes.ENDPOINT_CHALLENGE_MARKER_INVALID in codes(base.copy(endpoints = base.endpoints + ("home" to blankMarker))))
        val longMarker = base.endpoints.getValue("home").copy(challengeMarkers = listOf("a".repeat(257)))
        assertTrue(ValidationCodes.ENDPOINT_CHALLENGE_MARKER_INVALID in codes(base.copy(endpoints = base.endpoints + ("home" to longMarker))))
    }

    @Test
    fun `drift 3 - strict bare hosts identityHosts and trustedDomainSuffixes`() {
        val base = SourceConfigFixtures.validGenericSource()
        assertTrue(
            codes(
                base.copy(
                    previousHosts = listOf("old.example.com", "192.0.2.10"),
                    trustedHosts = listOf("cdn.example.com"),
                    identityHosts = listOf("api.example.com"),
                    trustedDomainSuffixes = listOf("mangalik.net", "cdn.mangalik.net"),
                ),
            ).isEmpty(),
        )

        val badHosts = listOf("example.com.", "a?b.com", "a#b.com", "user@a.com", "a%20b.com", "bad_host.com", "café.com", "0177.0.0.1", "2130706433")
        for (bad in badHosts) {
            assertTrue(ValidationCodes.HOST_NOT_BARE in codes(base.copy(previousHosts = listOf(bad))), "previousHosts: $bad")
            assertTrue(ValidationCodes.HOST_NOT_BARE in codes(base.copy(trustedHosts = listOf(bad))), "trustedHosts: $bad")
            assertTrue(ValidationCodes.HOST_NOT_BARE in codes(base.copy(identityHosts = listOf(bad))), "identityHosts: $bad")
        }

        val badSuffixes = listOf("com", "*.mangalik.net", "1.2.3.4", "mangalik.net.", ".mangalik.net", "bad_host.net", "café.net", "https://mangalik.net")
        for (bad in badSuffixes) {
            assertTrue(ValidationCodes.DOMAIN_SUFFIX_INVALID in codes(base.copy(trustedDomainSuffixes = listOf(bad))), "suffix: $bad")
        }
    }

    @Test
    fun `drift 4 - regex-replace and regex-extract validate pattern syntax length and non-negative integer group`() {
        val base = SourceConfigFixtures.validGenericSource()
        val validRegex =
            base.copy(
                fields =
                mapOf(
                    "item.title" to
                        FieldSpec(
                            path = "title",
                            transform =
                            listOf(
                                TransformSpec("regex-replace", args = mapOf("pattern" to "\\s+", "replacement" to " ")),
                                TransformSpec("regex-extract", args = mapOf("pattern" to "Chapter (\\d+)", "group" to "1")),
                            ),
                        ),
                ),
            )
        assertTrue(codes(validRegex).isEmpty())

        val badSyntax =
            base.copy(
                fields =
                mapOf(
                    "item.title" to
                        FieldSpec(
                            path = "title",
                            transform = listOf(TransformSpec("regex-replace", args = mapOf("pattern" to "[unclosed"))),
                        ),
                ),
            )
        assertTrue(ValidationCodes.FIELD_REGEX_INVALID in codes(badSyntax))

        val tooLong =
            base.copy(
                fields =
                mapOf(
                    "item.title" to
                        FieldSpec(
                            path = "title",
                            transform = listOf(TransformSpec("regex-extract", args = mapOf("pattern" to "a".repeat(FieldRules.MAX_REGEX_PATTERN_LENGTH + 1)))),
                        ),
                ),
            )
        assertTrue(ValidationCodes.FIELD_REGEX_INVALID in codes(tooLong))

        for (badGroup in listOf("", "-1", "abc", "1.5")) {
            val bad =
                base.copy(
                    fields =
                    mapOf(
                        "item.title" to
                            FieldSpec(
                                path = "title",
                                transform = listOf(TransformSpec("regex-extract", args = mapOf("pattern" to "(\\d+)", "group" to badGroup))),
                            ),
                    ),
                )
            assertTrue(ValidationCodes.FIELD_REGEX_GROUP_INVALID in codes(bad), "group: $badGroup")
        }
    }

    @Test
    fun `drift 5 - filter toggle wire defaults path visibleWhen path delimiter duplicate placeholders and excludeOf cycles`() {
        val base = SourceConfigFixtures.validGenericSource()
        val pathSearch = EndpointSpec(url = "{baseUrl}/search/{cat}?q={queryEncoded}&page={page}", format = "json")

        // Required toggle with empty wire falseValue must fail; non-empty wire value passes.
        val emptyWireToggle =
            FilterDefinition(
                id = "adult",
                label = "Adult",
                type = "toggle",
                default = "false",
                required = true,
                request = FilterRequestSpec(target = "query", param = "adult", trueValue = "1", falseValue = ""),
            )
        assertTrue(ValidationCodes.FILTER_REQUIRED_WITHOUT_DEFAULT in codes(base.copy(filters = listOf(emptyWireToggle))))
        val validWireToggle = emptyWireToggle.copy(request = emptyWireToggle.request.copy(falseValue = "0"))
        assertTrue(codes(base.copy(filters = listOf(validWireToggle))).isEmpty())

        // visibleWhen forbidden on path-target filter.
        val gate =
            FilterDefinition(
                id = "mode",
                label = "Mode",
                type = "select",
                options = listOf(FilterOptionSpec("a")),
                default = "a",
                request = FilterRequestSpec(target = "query", param = "mode"),
            )
        val condPath =
            FilterDefinition(
                id = "cat",
                label = "Category",
                type = "select",
                options = listOf(FilterOptionSpec("manga")),
                default = "manga",
                visibleWhen = listOf(FilterConditionSpec("mode", listOf("a"))),
                request = FilterRequestSpec(target = "path", param = "cat"),
            )
        assertTrue(
            ValidationCodes.FILTER_PATH_VISIBLEWHEN_FORBIDDEN in
                codes(base.copy(endpoints = base.endpoints + ("search" to pathSearch), filters = listOf(gate, condPath))),
        )

        // Unsafe path delimiter rejected.
        val unsafeDelimiter =
            FilterDefinition(
                id = "cat",
                label = "Category",
                type = "multiselect",
                options = listOf(FilterOptionSpec("manga")),
                defaults = listOf("manga"),
                request = FilterRequestSpec(target = "path", param = "cat", encode = "csv", delimiter = "/"),
            )
        assertTrue(
            ValidationCodes.FILTER_PATH_DELIMITER_UNSAFE in
                codes(base.copy(endpoints = base.endpoints + ("search" to pathSearch), filters = listOf(unsafeDelimiter))),
        )

        // Duplicate placeholder param across two filters targeting the same verb.
        val pathOne =
            FilterDefinition(
                id = "cat_one",
                label = "Cat One",
                type = "select",
                options = listOf(FilterOptionSpec("a")),
                default = "a",
                request = FilterRequestSpec(target = "path", param = "cat"),
            )
        val pathTwo = pathOne.copy(id = "cat_two", label = "Cat Two")
        assertTrue(
            ValidationCodes.FILTER_PLACEHOLDER_DUPLICATE in
                codes(base.copy(endpoints = base.endpoints + ("search" to pathSearch), filters = listOf(pathOne, pathTwo))),
        )

        // Combined visibleWhen + excludeOf cycle detected.
        assertFilterExcludeOfCycleDetected(base)
    }

    private fun assertFilterExcludeOfCycleDetected(base: SourceConfig) {
        val inc =
            FilterDefinition(
                id = "inc",
                label = "Include",
                type = "multiselect",
                options = listOf(FilterOptionSpec("a")),
                visibleWhen = listOf(FilterConditionSpec("exc", listOf("a"))),
                request = FilterRequestSpec(target = "query", param = "inc", encode = "csv"),
            )
        val exc =
            FilterDefinition(
                id = "exc",
                label = "Exclude",
                type = "multiselect",
                options = listOf(FilterOptionSpec("a")),
                excludeOf = "inc",
                request = FilterRequestSpec(target = "query", param = "exc", encode = "csv"),
            )
        assertTrue(ValidationCodes.FILTER_CYCLE in codes(base.copy(filters = listOf(inc, exc))))
    }

    @Test
    fun `drift 6 - complexity caps raise filter options to 1024 and bound all new Phase 1 collections`() {
        val base = SourceConfigFixtures.validGenericSource()
        val okOptions = (1..ComplexityRules.MAX_FILTER_OPTIONS).map { FilterOptionSpec("opt_$it") }
        val okFilter =
            FilterDefinition(
                id = "genres",
                label = "Genres",
                type = "multiselect",
                options = okOptions,
                request = FilterRequestSpec(target = "query", param = "g", encode = "csv"),
            )
        assertTrue(codes(base.copy(filters = listOf(okFilter))).isEmpty())

        val tooManyOptions = okFilter.copy(options = okOptions + FilterOptionSpec("overflow"))
        assertTrue(ValidationCodes.SOURCE_COMPLEXITY_EXCEEDED in codes(base.copy(filters = listOf(tooManyOptions))))

        val tooManyMarkers = base.endpoints.getValue("home").copy(challengeMarkers = List(ComplexityRules.MAX_CHALLENGE_MARKERS + 1) { "m$it" })
        assertTrue(ValidationCodes.SOURCE_COMPLEXITY_EXCEEDED in codes(base.copy(endpoints = base.endpoints + ("home" to tooManyMarkers))))

        val tooManySuffixes = List(ComplexityRules.MAX_COLLECTION_ENTRIES + 1) { "s$it.example.com" }
        assertTrue(ValidationCodes.SOURCE_COMPLEXITY_EXCEEDED in codes(base.copy(trustedDomainSuffixes = tooManySuffixes)))
    }

    @Test
    fun `additive Phase 1 fields round-trip strictly and validate header template vars through shared declaration validator`() {
        val base = SourceConfigFixtures.validGenericSource()
        val rich =
            base.copy(
                trustedDomainSuffixes = listOf("cdn.example.com"),
                imageHeaders = mapOf("Referer" to "{baseUrl}/", "Accept" to "image/webp"),
                defaultHeadersPolicy = "browser",
                identityHosts = listOf("api.example.com"),
                endpoints =
                base.endpoints +
                    (
                        "home" to
                            base.endpoints.getValue("home").copy(
                                headers = mapOf("Referer" to "{baseUrl}/"),
                                challengeMarkers = listOf("Just a moment"),
                                pageStart = 0,
                            )
                        ),
            )
        assertTrue(codes(rich).isEmpty(), "rich Phase 1 config must validate cleanly")
        val canonical = SourceConfigParser.canonicalSource(rich)
        assertEquals(rich, SourceConfigParser.parseStrictSource(canonical))

        val badHeaderTemplate = rich.copy(imageHeaders = mapOf("Referer" to "{unknownVar}/"))
        assertTrue("template.variable.unsupported" in codes(badHeaderTemplate))
        assertFalse(SourceConfigParser.canonicalSource(base).contains("trustedDomainSuffixes"))
    }
}
