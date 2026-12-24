package me.manga.kira.backend.sourceconfig

import me.manga.kira.backend.sourceconfig.admin.AbstractAdminSourceIT
import me.manga.kira.backend.sourceconfig.domain.RevisionStatus
import me.manga.kira.backend.sourceconfig.domain.SourceChangesetStatus
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import me.manga.kira.backend.sourceconfig.infrastructure.SourceVocabularyStartupValidator
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * Integration tests for [SourceVocabularyStartupValidator]. Verifies that:
 *  - a fresh schema and a schema populated with `withheld` plus every supported lifecycle, revision,
 *    bootstrap phase, catalog-entry lifecycle, and changeset status pass startup validation; and
 *  - any unrecognized persisted wire value fails closed with an actionable [IllegalStateException]
 *    referencing the rollback/forward-recovery runbooks before readiness can turn green.
 */
class SourceVocabularyStartupValidatorIT : AbstractAdminSourceIT() {

    @Autowired
    private lateinit var vocabularyValidator: SourceVocabularyStartupValidator

    @Autowired
    private lateinit var transactions: PlatformTransactionManager

    @Test
    fun `fresh empty DB passes source vocabulary startup check`() {
        assertDoesNotThrow { vocabularyValidator.validate() }
    }

    @Test
    fun `populated database with withheld and all supported lifecycle revision and changeset values passes`() {
        val origin = bootstrapInitialCatalog()

        createSource(SourceConfigFixtures.validGenericSource("VocabDraft")).andExpect { status { isCreated() } }
        createSource(SourceConfigFixtures.validGenericSource("VocabSuperseded")).andExpect { status { isCreated() } }
        publish("VocabSuperseded", 1).andExpect { status { isOk() } }
        createRevision("VocabSuperseded", SourceConfigFixtures.validGenericSource("VocabSuperseded")).andExpect {
            status { isCreated() }
        }
        publish("VocabSuperseded", 2).andExpect { status { isOk() } }

        disable(initialGenericApis[0]).andExpect { status { isOk() } }

        disable(initialGenericApis[1]).andExpect { status { isOk() } }
        retire(initialGenericApis[1]).andExpect { status { isOk() } }

        disable(initialGenericApis[2]).andExpect { status { isOk() } }
        retire(initialGenericApis[2]).andExpect { status { isOk() } }
        remove(initialGenericApis[2]).andExpect { status { isOk() } }

        insertChangeset("open", null)
        insertChangeset("applied", origin.documentRevision)
        insertChangeset("discarded", null)

        assertEquals(
            SourceLifecycleStatus.entries.mapTo(linkedSetOf()) { it.wire },
            distinctValues("source_configs", "status"),
        )
        assertEquals(
            RevisionStatus.entries.mapTo(linkedSetOf()) { it.wire },
            distinctValues("source_config_revisions", "status"),
        )
        assertEquals(
            SourceVocabularyStartupValidator.PUBLISHED_CATALOG_ENTRY_LIFECYCLES,
            distinctValues("published_source_catalog_entries", "lifecycle"),
        )
        assertEquals(
            SourceVocabularyStartupValidator.PUBLISHED_CATALOG_REMOVED_LIFECYCLES,
            distinctValues("published_source_catalog_removed", "lifecycle"),
        )
        assertEquals(
            SourceChangesetStatus.entries.mapTo(linkedSetOf()) { it.wire },
            distinctValues("source_changesets", "status"),
        )
        assertEquals(setOf("complete"), distinctValues("document_publication_state", "bootstrap_phase"))

        assertDoesNotThrow { vocabularyValidator.validate() }

        TransactionTemplate(transactions).executeWithoutResult { transaction ->
            jdbcTemplate.update(
                """
                UPDATE document_publication_state
                SET bootstrap_phase = 'reconciliation_required',
                    bootstrap_policy_id = NULL,
                    bootstrap_reference_sha256 = NULL,
                    bootstrap_payload_sha256 = NULL,
                    bootstrap_document_revision = NULL,
                    bootstrap_document_checksum = NULL,
                    bootstrap_catalog_revision = NULL,
                    bootstrap_catalog_checksum = NULL,
                    bootstrap_completed_at = NULL,
                    bootstrap_actor_id = NULL
                WHERE id = 1
                """.trimIndent(),
            )
            assertDoesNotThrow { vocabularyValidator.validate() }
            transaction.setRollbackOnly()
        }
    }

    @Test
    fun `unrecognized persisted bootstrap phase fails closed with rollback runbook message`() {
        assertUnknownWireValueRejected(
            table = "document_publication_state",
            column = "bootstrap_phase",
            constraintName = "chk_bootstrap_phase",
            unknownValue = "future_phase_v3",
        )
    }

    @Test
    fun `unrecognized persisted source revision catalog and changeset wire values fail closed`() {
        bootstrapInitialCatalog()
        disable(initialGenericApis[0]).andExpect { status { isOk() } }
        retire(initialGenericApis[0]).andExpect { status { isOk() } }
        remove(initialGenericApis[0]).andExpect { status { isOk() } }
        insertChangeset("open", null)

        assertUnknownWireValueRejected(
            table = "source_configs",
            column = "status",
            constraintName = "chk_source_configs_status",
            unknownValue = "future_status_v3",
        )
        assertUnknownWireValueRejected(
            table = "source_config_revisions",
            column = "status",
            constraintName = "chk_revision_status",
            unknownValue = "archived_v3",
        )
        assertUnknownWireValueRejected(
            table = "published_source_catalog_entries",
            column = "lifecycle",
            constraintName = "chk_source_catalog_entry_lifecycle",
            unknownValue = "paused_v3",
        )
        assertUnknownWireValueRejected(
            table = "published_source_catalog_removed",
            column = "lifecycle",
            constraintName = "chk_source_catalog_removed_lifecycle",
            unknownValue = "purged_v3",
        )
        assertUnknownWireValueRejected(
            table = "source_changesets",
            column = "status",
            constraintName = "chk_source_changeset_status",
            unknownValue = "staged_v3",
        )
    }

    private fun assertUnknownWireValueRejected(table: String, column: String, constraintName: String, unknownValue: String) {
        TransactionTemplate(transactions).executeWithoutResult { transaction ->
            jdbcTemplate.execute("ALTER TABLE $table DROP CONSTRAINT $constraintName")
            val updated = jdbcTemplate.update(
                "UPDATE $table SET $column = ? WHERE ctid = (SELECT ctid FROM $table LIMIT 1)",
                unknownValue,
            )
            assertTrue(updated == 1, "Expected one test fixture row in $table to be updated")
            val error = assertThrows(IllegalStateException::class.java) {
                vocabularyValidator.validate()
            }
            val message = error.message.orEmpty()
            assertTrue(message.contains("$table.$column"), "Error must identify $table.$column: $message")
            assertTrue(message.contains("'$unknownValue'"), "Error must identify '$unknownValue': $message")
            assertTrue(message.contains("docs/DEPLOYMENT.md"), "Error must reference docs/DEPLOYMENT.md: $message")
            assertTrue(
                message.contains("docs/DISASTER_RECOVERY.md"),
                "Error must reference docs/DISASTER_RECOVERY.md: $message",
            )
            assertTrue(
                message.contains("deploy/server3/README.md"),
                "Error must reference deploy/server3/README.md: $message",
            )
            transaction.setRollbackOnly()
        }
        assertDoesNotThrow { vocabularyValidator.validate() }
    }

    private fun distinctValues(table: String, column: String): Set<String> {
        return jdbcTemplate.queryForList("SELECT DISTINCT $column FROM $table", String::class.java).toSet()
    }

    private fun insertChangeset(status: String, appliedDocumentRevision: Long?) {
        if (appliedDocumentRevision != null) {
            jdbcTemplate.update(
                """
                INSERT INTO source_changesets (
                    id, name, operations_json, status, version, applied_document_revision,
                    created_by, updated_by, created_at, updated_at, applied_at
                ) VALUES (?, ?, '[]', ?, 1, ?, ?, ?, now(), now(), now())
                """.trimIndent(),
                UUID.randomUUID(),
                "vocab-$status",
                status,
                appliedDocumentRevision,
                admin.id,
                admin.id,
            )
        } else {
            jdbcTemplate.update(
                """
                INSERT INTO source_changesets (
                    id, name, operations_json, status, version, applied_document_revision,
                    created_by, updated_by, created_at, updated_at, applied_at
                ) VALUES (?, ?, '[]', ?, 1, NULL, ?, ?, now(), now(), NULL)
                """.trimIndent(),
                UUID.randomUUID(),
                "vocab-$status",
                status,
                admin.id,
                admin.id,
            )
        }
    }
}
