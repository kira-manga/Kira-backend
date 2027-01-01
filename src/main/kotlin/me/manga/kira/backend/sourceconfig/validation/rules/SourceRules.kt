package me.manga.kira.backend.sourceconfig.validation.rules

import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig
import me.manga.kira.backend.sourceconfig.validation.Findings
import me.manga.kira.backend.sourceconfig.validation.RuleContext
import me.manga.kira.backend.sourceconfig.validation.ValidationCodes
import me.manga.kira.backend.sourceconfig.validation.sourcePath

/**
 * Core per-source rules that apply to **every engine**: identity (PLAN §8 rules 3–6), the
 * generic-only pagination-type check (rule 12), and the public-config secret-safety rules — headers
 * (rule 32a/b) + Phase 1 imageHeaders/defaultHeadersPolicy + top-level URL values (rule 32c). Pure.
 */
object SourceRules {

    private val SUPPORTED_DEFAULT_HEADER_POLICIES = setOf("none", "browser")

    fun check(source: SourceConfig, ctx: RuleContext, findings: Findings) {
        val base = sourcePath(source.api)

        // Rule 3 — api non-blank.
        if (source.api.isBlank()) {
            findings.error(ValidationCodes.API_BLANK, "$base.api", "api must be non-blank.")
        }
        // Rule 4 — language non-blank.
        if (source.language.isBlank()) {
            findings.error(ValidationCodes.LANGUAGE_BLANK, "$base.language", "language must be non-blank.")
        }
        // Rule 5 — baseUrl starts with "http" (absolute http(s) URL).
        if (!source.baseUrl.startsWith("http")) {
            findings.error(ValidationCodes.BASE_URL_NOT_HTTP, "$base.baseUrl", "baseUrl must be an absolute http(s) URL.")
        }
        // Rule 6 — engine ∈ {generic, legacy, kotlin:<id> prefix}.
        if (!isKnownEngine(source.engine)) {
            findings.error(
                ValidationCodes.UNKNOWN_ENGINE,
                "$base.engine",
                "engine must be 'generic', 'legacy', or 'kotlin:<id>' (got '${source.engine}').",
            )
        }

        // Rule 12 — pagination.type known to the catalog (generic engine only; skipped otherwise
        // per rule 11). The default 'page-number' is in the catalog.
        if (source.engine == "generic" && !ctx.strategies.hasPagination(source.pagination.type)) {
            findings.error(
                ValidationCodes.UNKNOWN_PAGINATION_TYPE,
                "$base.pagination.type",
                "unknown pagination type '${source.pagination.type}'.",
            )
        }

        // Rule 32a/b + Phase 1 — header safety (all engines: headers are served publicly for any engine).
        checkHeaderMap(source.headers, ctx, findings, "$base.headers")
        checkHeaderMap(source.imageHeaders, ctx, findings, "$base.imageHeaders")
        if (source.defaultHeadersPolicy !in SUPPORTED_DEFAULT_HEADER_POLICIES) {
            findings.error(
                ValidationCodes.UNKNOWN_DEFAULT_HEADERS_POLICY,
                "$base.defaultHeadersPolicy",
                "unknown defaultHeadersPolicy '${source.defaultHeadersPolicy}' (expected 'none' or 'browser').",
            )
        }

        // Rule 32c — top-level URL values (all engines). Endpoint URL templates are exempt (rule 14).
        UrlSafety.check(source.baseUrl, "$base.baseUrl", findings)
        if (source.imageBase.isNotEmpty()) {
            UrlSafety.check(source.imageBase, "$base.imageBase", findings)
        }
    }

    internal fun checkHeaderMap(headers: Map<String, String>, ctx: RuleContext, findings: Findings, path: String) {
        for ((name, value) in headers) {
            when (HeaderNamePolicy.classify(name)) {
                HeaderNamePolicy.Kind.INVALID ->
                    findings.error(
                        ValidationCodes.HEADER_NAME_INVALID,
                        path,
                        "header names must be non-blank RFC HTTP field-name tokens without surrounding whitespace.",
                    )

                HeaderNamePolicy.Kind.FORBIDDEN ->
                    findings.error(
                        ValidationCodes.FORBIDDEN_HEADER,
                        "$path[$name]",
                        "header '$name' is never allowed in a published config.",
                    )

                HeaderNamePolicy.Kind.SENSITIVE ->
                    if (value !in ctx.publicHeaderPlaceholderValues) {
                        // Static placeholders only; never echo the value (PLAN §6 log-hygiene).
                        findings.error(
                            ValidationCodes.SECRET_LIKE_HEADER,
                            "$path[$name]",
                            "header '$name' looks credential-like; its value is not on the public-placeholder allowlist.",
                        )
                    }

                HeaderNamePolicy.Kind.PUBLIC -> Unit
            }
            if (!HeaderNamePolicy.isValidHeaderValue(value)) {
                val valuePath = if (HeaderNamePolicy.classify(name) == HeaderNamePolicy.Kind.INVALID) path else "$path[$name]"
                findings.error(
                    ValidationCodes.HEADER_VALUE_INVALID,
                    valuePath,
                    "header value must contain only printable ASCII characters.",
                )
            }
        }
    }

    private fun isKnownEngine(engine: String): Boolean = engine == "generic" || engine == "legacy" || engine.startsWith("kotlin:")
}
