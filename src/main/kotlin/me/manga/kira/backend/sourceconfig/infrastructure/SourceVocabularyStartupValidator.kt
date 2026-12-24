package me.manga.kira.backend.sourceconfig.infrastructure

import me.manga.kira.backend.sourceconfig.domain.InitialSourceCatalogPhase
import me.manga.kira.backend.sourceconfig.domain.RevisionStatus
import me.manga.kira.backend.sourceconfig.domain.SourceChangesetStatus
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/**
 * Startup fail-fast validator for persisted source-catalog vocabulary columns. Runs at boot via
 * [StartupConsistencyRunner] before serving traffic so a rolled-back or mismatched backend binary
 * refuses to start against rows containing wire values it cannot safely decode.
 *
 * Unlike lazy JPA entity reads (which can pass health probes and fail only on the first admin or
 * catalog request touching an unrecognized row), this validator inspects every distinct stored wire
 * value via raw JDBC before readiness turns green.
 */
@Component
class SourceVocabularyStartupValidator(private val jdbc: JdbcTemplate) {
    /**
     * Verifies every distinct persisted wire value across source-catalog vocabulary columns is
     * recognized by this binary's domain enums. Throws [IllegalStateException] naming the rollback
     * and forward-recovery runbooks if any unrecognized value exists.
     */
    fun validate() {
        VOCABULARIES.forEach { vocabulary ->
            val storedValues: List<String?> = jdbc.query(vocabulary.distinctQuery) { rs, _ -> rs.getString(1) }
            val unknownValues = storedValues.filter { it == null || it !in vocabulary.supportedValues }.map { it ?: "<NULL>" }.sorted()
            check(unknownValues.isEmpty()) {
                runbook(vocabulary, unknownValues)
            }
        }
        log.info(
            "Source-vocabulary startup check OK: verified {} persisted vocabulary columns.",
            VOCABULARIES.size,
        )
    }

    private fun runbook(vocabulary: VocabularyCheck, unknownValues: List<String>): String {
        val unknown = unknownValues.joinToString(", ") { "'$it'" }
        val supported = vocabulary.supportedValues.sorted().joinToString(", ") { "'$it'" }
        return "Source-vocabulary compatibility check FAILED for ${vocabulary.table}.${vocabulary.column}: " +
            "unrecognized persisted wire value(s) $unknown (supported by this binary: $supported). " +
            "This indicates an incompatible backend rollback against a forward-migrated database " +
            "(for example after the irreversible V10 'withheld' / V13.2 / V13.3 cutover boundary). " +
            "The backend refuses to start; do not run an older image against this schema. " +
            "Follow the rollback and forward-recovery runbooks in docs/DEPLOYMENT.md, " +
            "docs/DISASTER_RECOVERY.md, and deploy/server3/README.md to roll forward to a compatible " +
            "release or perform a tested forward-recovery/restoration procedure."
    }

    internal data class VocabularyCheck(
        val table: String,
        val column: String,
        val constraintName: String,
        val supportedValues: Set<String>,
    ) {
        val distinctQuery: String = "SELECT DISTINCT $column FROM $table"
    }

    companion object {
        private val log = LoggerFactory.getLogger(SourceVocabularyStartupValidator::class.java)

        val PUBLISHED_CATALOG_ENTRY_LIFECYCLES: Set<String> = setOf(
            SourceLifecycleStatus.ACTIVE.wire,
            SourceLifecycleStatus.DISABLED.wire,
            SourceLifecycleStatus.RETIRED.wire,
        )

        val PUBLISHED_CATALOG_REMOVED_LIFECYCLES: Set<String> = setOf(
            SourceLifecycleStatus.REMOVED.wire,
        )

        internal val VOCABULARIES: List<VocabularyCheck> = listOf(
            VocabularyCheck(
                table = "source_configs",
                column = "status",
                constraintName = "chk_source_configs_status",
                supportedValues = SourceLifecycleStatus.entries.mapTo(linkedSetOf()) { it.wire },
            ),
            VocabularyCheck(
                table = "source_config_revisions",
                column = "status",
                constraintName = "chk_revision_status",
                supportedValues = RevisionStatus.entries.mapTo(linkedSetOf()) { it.wire },
            ),
            VocabularyCheck(
                table = "document_publication_state",
                column = "bootstrap_phase",
                constraintName = "chk_bootstrap_phase",
                supportedValues = InitialSourceCatalogPhase.entries.mapTo(linkedSetOf()) { it.wire },
            ),
            VocabularyCheck(
                table = "published_source_catalog_entries",
                column = "lifecycle",
                constraintName = "chk_source_catalog_entry_lifecycle",
                supportedValues = PUBLISHED_CATALOG_ENTRY_LIFECYCLES,
            ),
            VocabularyCheck(
                table = "published_source_catalog_removed",
                column = "lifecycle",
                constraintName = "chk_source_catalog_removed_lifecycle",
                supportedValues = PUBLISHED_CATALOG_REMOVED_LIFECYCLES,
            ),
            VocabularyCheck(
                table = "source_changesets",
                column = "status",
                constraintName = "chk_source_changeset_status",
                supportedValues = SourceChangesetStatus.entries.mapTo(linkedSetOf()) { it.wire },
            ),
        )
    }
}
