package me.manga.kira.backend.sourceconfig.application

import kotlinx.serialization.json.Json
import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig
import me.manga.kira.backend.sourceconfig.validation.SourceDeclarationValidator
import me.manga.kira.backend.sourceconfig.validation.StrategyCatalog
import me.manga.kira.backend.sourceconfig.validation.ValidationError
import me.manga.kira.backend.sourceconfig.validation.sourcePath
import me.manga.kira.source.contracts.StrategyRegistry
import me.manga.kira.source.engine.SourceDeclarationCapabilities
import me.manga.kira.source.contracts.model.SourceConfig as SharedSourceConfig

/**
 * Reuses the neutral engine's declaration admission without invoking providers or HTTP.
 * Preserves map order for ordinal findings and ignores additive Phase 1 schema fields not yet
 * present in `source-engine:0.2.7` while independently checking header template interpolation.
 */
class SharedSourceDeclarationValidator : SourceDeclarationValidator {
    private val encodeJson = Json { encodeDefaults = true }
    private val decodeJson = Json { ignoreUnknownKeys = true }

    override fun validate(source: SourceConfig, strategies: StrategyCatalog): List<ValidationError> {
        val sharedSource =
            decodeJson.decodeFromJsonElement(
                SharedSourceConfig.serializer(),
                encodeJson.encodeToJsonElement(SourceConfig.serializer(), source),
            )
        val sharedStrategies =
            object : StrategyRegistry {
                override fun hasTransform(name: String): Boolean = strategies.hasTransform(name)
                override fun hasImageStrategy(name: String): Boolean = strategies.hasImageStrategy(name)
                override fun hasDateStrategy(name: String): Boolean = strategies.hasDateStrategy(name)
                override fun hasPagination(name: String): Boolean = strategies.hasPagination(name)
            }
        val base = sourcePath(source.api)
        val findings =
            SourceDeclarationCapabilities(sharedStrategies).validate(sharedSource).mapTo(mutableListOf()) { finding ->
                ValidationError(
                    code = finding.code,
                    path = "$base.${finding.path}",
                    message = finding.message,
                )
            }
        if (source.engine == "generic") {
            validateHeaderTemplates(source, base, findings)
        }
        return findings
    }

    private fun validateHeaderTemplates(source: SourceConfig, base: String, findings: MutableList<ValidationError>) {
        source.imageHeaders.values.forEachIndexed { index, value ->
            checkTemplate(value, "$base.imageHeaders[$index].value", findings)
        }
        for (verb in ENDPOINT_VERBS) {
            val endpoint = source.endpoints[verb] ?: continue
            endpoint.headers.values.forEachIndexed { index, value ->
                checkTemplate(value, "$base.endpoints[$verb].headers[$index].value", findings)
            }
        }
    }

    private fun checkTemplate(value: String, path: String, findings: MutableList<ValidationError>) {
        val refs = PLACEHOLDER.findAll(value).map { it.groupValues[1] }.toSet()
        if (refs.any { it !in HEADER_TEMPLATE_VARIABLES }) {
            findings +=
                ValidationError(
                    code = "template.variable.unsupported",
                    path = path,
                    message = "Template references a variable not supplied in this context.",
                )
        }
        if (DIRECT_ROOT_TOKEN.containsMatchIn(value)) {
            findings +=
                ValidationError(
                    code = "template.root.unsupported",
                    path = path,
                    message = "Direct root tokens are not interpolation syntax; response-root locators belong in page.image vars.",
                )
        }
    }

    private companion object {
        val ENDPOINT_VERBS = listOf("home", "featured", "search", "details", "chapters", "pages")
        val HEADER_TEMPLATE_VARIABLES = setOf("baseUrl", "imageBase")
        val PLACEHOLDER = Regex("""\{([a-zA-Z0-9_]+)\}""")
        val DIRECT_ROOT_TOKEN = Regex("""\{root:[^{}]*\}""")
    }
}
