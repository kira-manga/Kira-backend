package me.manga.kira.backend.sourceconfig.validation.rules

import me.manga.kira.backend.sourceconfig.domain.model.SourceConfig
import me.manga.kira.backend.sourceconfig.domain.model.TransformSpec
import me.manga.kira.backend.sourceconfig.validation.Findings
import me.manga.kira.backend.sourceconfig.validation.RuleContext
import me.manga.kira.backend.sourceconfig.validation.ValidationCodes
import me.manga.kira.backend.sourceconfig.validation.sourcePath

/**
 * Field-spec strategy-reference rules for **generic** sources (PLAN §8 rule 15 + Phase 1 regex
 * pattern/group validation): every `transform[].fn` must be in the transform whitelist; regex
 * transforms validate pattern syntax/length and integer group; a non-empty `dateStrategy` must be
 * in the date-strategy whitelist; ANY `imageStrategy` is rejected (fail-closed). Pure.
 */
object FieldRules {

    const val MAX_REGEX_PATTERN_LENGTH = 256

    fun check(source: SourceConfig, ctx: RuleContext, findings: Findings) {
        val base = sourcePath(source.api)
        for ((key, field) in source.fields) {
            val path = "$base.fields[$key]"

            field.transform.forEachIndexed { i, transform ->
                if (!ctx.strategies.hasTransform(transform.fn)) {
                    findings.error(
                        ValidationCodes.UNKNOWN_TRANSFORM,
                        "$path.transform[$i].fn",
                        "unknown transform '${transform.fn}'.",
                    )
                } else if (transform.fn == "regex-replace" || transform.fn == "regex-extract") {
                    checkRegexTransform(transform, "$path.transform[$i]", findings)
                }
            }

            if (field.dateStrategy.isNotEmpty() && !ctx.strategies.hasDateStrategy(field.dateStrategy)) {
                findings.error(
                    ValidationCodes.UNKNOWN_DATE_STRATEGY,
                    "$path.dateStrategy",
                    "unknown dateStrategy '${field.dateStrategy}'.",
                )
            }

            if (field.imageStrategy.isNotEmpty()) {
                // The whitelist is empty by design; hasImageStrategy is always false.
                findings.error(
                    ValidationCodes.IMAGE_STRATEGY_NOT_ALLOWED,
                    "$path.imageStrategy",
                    "imageStrategy is not supported (the image-strategy whitelist is empty).",
                )
            }
        }
    }

    private fun checkRegexTransform(transform: TransformSpec, path: String, findings: Findings) {
        val pattern = transform.args["pattern"].orEmpty()
        if (pattern.length > MAX_REGEX_PATTERN_LENGTH) {
            findings.error(
                ValidationCodes.FIELD_REGEX_INVALID,
                "$path.args.pattern",
                "regex pattern exceeds maximum length of $MAX_REGEX_PATTERN_LENGTH.",
            )
        } else if (pattern.isNotEmpty()) {
            try {
                Regex(pattern)
            } catch (_: Exception) {
                findings.error(
                    ValidationCodes.FIELD_REGEX_INVALID,
                    "$path.args.pattern",
                    "invalid regex pattern.",
                )
            }
        }
        if (transform.fn == "regex-extract") {
            val group = transform.args["group"]
            if (group != null && !isValidRegexGroup(group)) {
                findings.error(
                    ValidationCodes.FIELD_REGEX_GROUP_INVALID,
                    "$path.args.group",
                    "regex-extract group must be a non-negative integer.",
                )
            }
        }
    }

    private fun isValidRegexGroup(group: String): Boolean = group.isNotEmpty() && group.all { it in '0'..'9' } && group.toIntOrNull() != null
}
