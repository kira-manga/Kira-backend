package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig

/**
 * Pure deterministic capability analyzer for cohort-safe OTA delivery.
 *
 * Base `1.0.5`/`1.0.6` generic engine builds run at `minEngineVersion = 1`. Because already-shipped
 * `1.0.5`/`1.0.6` `parseSource` uses `ignoreUnknownKeys = true`, ANY Tier-2 strategy OR ANY additive
 * Phase 1 JSON field MUST bump `minEngineVersion = 2` so Tier-1 clients never silently drop required
 * security/header/parsing metadata.
 */
object SourceCapabilityAnalyzer {
    const val ENGINE_TIER_1 = 1
    const val ENGINE_TIER_2 = 2

    const val CAP_FORMAT_DILAR_ECIES_V16 = "format:dilar-ecies-v16"
    const val CAP_ENDPOINT_SINGLE_PAGE = "endpoint:singlePage"
    const val CAP_FIELD_CHAPTER_ENTRIES = "field:chapter.entries"
    const val CAP_TEMPLATE_CHAPTER_ID = "template:chapterId"
    const val CAP_FIELD_TRUSTED_DOMAIN_SUFFIXES = "field:trustedDomainSuffixes"
    const val CAP_FIELD_IMAGE_HEADERS = "field:imageHeaders"
    const val CAP_FIELD_DEFAULT_HEADERS_POLICY = "field:defaultHeadersPolicy"
    const val CAP_FIELD_IDENTITY_HOSTS = "field:identityHosts"
    const val CAP_ENDPOINT_HEADERS = "endpoint:headers"
    const val CAP_ENDPOINT_CHALLENGE_MARKERS = "endpoint:challengeMarkers"
    const val CAP_ENDPOINT_PAGE_START = "endpoint:pageStart"
    const val CAP_ENDPOINT_OPTIONAL_FEATURED = "endpoint:optionalFeatured"
    const val CAP_FIELD_CHAPTER_ORDER = "field:chapter.order"
    const val CAP_FIELD_CHAPTER_ROOT_CONTEXT = "field:chapter.rootContext"

    fun analyze(source: SourceConfig): SourceCapabilities {
        val capabilities = linkedSetOf<String>()

        if (source.trustedDomainSuffixes.isNotEmpty()) capabilities += CAP_FIELD_TRUSTED_DOMAIN_SUFFIXES
        if (source.imageHeaders.isNotEmpty()) capabilities += CAP_FIELD_IMAGE_HEADERS
        if (source.defaultHeadersPolicy != "none") capabilities += CAP_FIELD_DEFAULT_HEADERS_POLICY
        if (source.identityHosts.isNotEmpty()) capabilities += CAP_FIELD_IDENTITY_HOSTS
        if (source.fields.containsKey("chapter.entries")) capabilities += CAP_FIELD_CHAPTER_ENTRIES
        if (source.fields.containsKey("chapter.order")) capabilities += CAP_FIELD_CHAPTER_ORDER
        if (usesChapterRootContext(source)) capabilities += CAP_FIELD_CHAPTER_ROOT_CONTEXT
        if ("featured" !in source.endpoints) capabilities += CAP_ENDPOINT_OPTIONAL_FEATURED

        for (endpoint in source.endpoints.values) {
            if (endpoint.format == "dilar-ecies-v16") capabilities += CAP_FORMAT_DILAR_ECIES_V16
            if (endpoint.singlePage) capabilities += CAP_ENDPOINT_SINGLE_PAGE
            if (endpoint.headers.isNotEmpty()) capabilities += CAP_ENDPOINT_HEADERS
            if (endpoint.challengeMarkers.isNotEmpty()) capabilities += CAP_ENDPOINT_CHALLENGE_MARKERS
            if (endpoint.pageStart != 1) capabilities += CAP_ENDPOINT_PAGE_START
            if (usesChapterIdTemplate(endpoint)) capabilities += CAP_TEMPLATE_CHAPTER_ID
        }

        val sorted = capabilities.sorted()
        val minVersion = if (sorted.isEmpty()) ENGINE_TIER_1 else ENGINE_TIER_2
        return SourceCapabilities(minEngineVersion = minVersion, requiredCapabilities = sorted)
    }

    private fun usesChapterRootContext(source: SourceConfig): Boolean = source.fields.any { (key, field) ->
        key.startsWith(CHAPTER_FIELD_PREFIX) && field.vars.values.any { it.startsWith(ROOT_VAR_PREFIX) }
    }

    private fun usesChapterIdTemplate(endpoint: EndpointSpec): Boolean = endpoint.url.contains(CHAPTER_ID_TOKEN) ||
        endpoint.jsonBody.contains(CHAPTER_ID_TOKEN) ||
        endpoint.formBody.values.any { it.contains(CHAPTER_ID_TOKEN) }

    private const val CHAPTER_ID_TOKEN = "{chapterId}"
    private const val CHAPTER_FIELD_PREFIX = "chapter."
    private const val ROOT_VAR_PREFIX = "root:"
}

data class SourceCapabilities(val minEngineVersion: Int, val requiredCapabilities: List<String>)
