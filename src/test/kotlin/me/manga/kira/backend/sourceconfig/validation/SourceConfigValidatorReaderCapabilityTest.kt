package me.manga.kira.backend.sourceconfig.validation

import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.application.SharedSourceDeclarationValidator
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.parsing.SourceConfigParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Authoring mirror only: installed preview/package/native readiness is a separate delivery gate. */
class SourceConfigValidatorReaderCapabilityTest {
    private val validator = SourceConfigValidator(declarations = SharedSourceDeclarationValidator())

    @Test
    fun `finite feeds survive canonical authoring and reject unsupported verbs`() {
        val original = SourceConfigFixtures.validGenericSource()
        assertFalse(SourceConfigParser.canonicalSource(original).contains("singlePage"))
        val endpoint = original.endpoints.getValue("search").copy(singlePage = true)
        val source = original.copy(endpoints = original.endpoints + ("search" to endpoint))
        assertTrue(validator.validateSource(source, emptySet()).isEmpty())
        assertEquals(source, SourceConfigParser.parseStrictSource(SourceConfigParser.canonicalSource(source)))
        for (verb in listOf("details", "chapters", "pages")) {
            val bad = source.copy(endpoints = source.endpoints + (verb to endpoint))
            assertTrue(validator.validateSource(bad, emptySet()).any { it.code == ValidationCodes.ENDPOINT_SINGLE_PAGE_UNSUPPORTED })
        }
    }

    @Test
    fun `encrypted format admits any valid signed HTTPS origin with compiled credential-free pages endpoint`() {
        val original = SourceConfigFixtures.validGenericSource()
        val endpoint = EndpointSpec("{baseUrl}/api/chapters/{chapterId}", format = "dilar-ecies-v16", root = "pages")
        val baseSource = original.copy(
            baseUrl = "https://dilar.tube",
            headers = emptyMap(),
            usesCapturedHeaders = false,
            endpoints = original.endpoints + ("pages" to endpoint),
        )
        assertTrue(validator.validateSource(baseSource, emptySet()).isEmpty())
        assertTrue(validator.validateSource(baseSource.copy(baseUrl = "https://mirror.example.org"), emptySet()).isEmpty())
        assertTrue(validator.validateSource(baseSource.copy(baseUrl = "https://reader.example.org:8443/"), emptySet()).isEmpty())

        val invalid = listOf(
            baseSource.copy(usesCapturedHeaders = true),
            baseSource.copy(headers = mapOf("X-Fixture" to "value")),
            baseSource.copy(imageHeaders = mapOf("Referer" to "{baseUrl}/")),
            baseSource.copy(defaultHeadersPolicy = "browser"),
            baseSource.copy(endpoints = baseSource.endpoints + ("pages" to endpoint.copy(headers = mapOf("X-Ep" to "v")))),
            baseSource.copy(baseUrl = "http://dilar.tube"),
            baseSource.copy(baseUrl = "https://user:pass@dilar.tube"),
            baseSource.copy(baseUrl = "https://dilar.tube?foo=bar"),
            baseSource.copy(baseUrl = "https://dilar.tube#frag"),
            baseSource.copy(baseUrl = "https://dilar.tube/subpath"),
            baseSource.copy(endpoints = baseSource.endpoints + ("home" to endpoint)),
            baseSource.copy(endpoints = baseSource.endpoints + ("pages" to endpoint.copy(url = "https://other.example/42"))),
            baseSource.copy(endpoints = baseSource.endpoints + ("pages" to endpoint.copy(method = "post-json", jsonBody = "{}"))),
        )
        assertTrue(
            invalid.all { candidate ->
                validator.validateSource(candidate, emptySet()).any {
                    it.code == ValidationCodes.ENDPOINT_ENCRYPTED_READER_INVALID
                }
            },
        )
    }
}
