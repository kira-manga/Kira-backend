package me.manga.kira.backend.sourceconfig

import me.manga.kira.backend.sourceconfig.domain.InitialSourceCatalogPhase
import me.manga.kira.backend.sourceconfig.domain.RevisionStatus
import me.manga.kira.backend.sourceconfig.domain.SourceChangesetStatus
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import me.manga.kira.backend.sourceconfig.infrastructure.SourceVocabularyStartupValidator
import me.manga.kira.backend.support.AbstractIntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.factory.PasswordEncoderFactories
import java.sql.SQLException

/**
 * PLAN §11 test 20 — `FlywayMigrationIT`, now in its FINAL form. The context boots against a clean
 * container (which implicitly validates every migration applies), and `flyway_schema_history` must
 * contain **exactly** V1 users through V13 source changesets, V13.1 credential versions and
 * V13.2 initial-catalog classification and V13.3 explicit reconciliation receipt,
 * in version order, with `outOfOrder=false` (the migration history is complete as of Phase 9 — PLAN
 * §5/§15.9). A lower version can never appear after a higher one has been applied.
 */
class FlywayMigrationIT : AbstractIntegrationTest() {

    @Test
    fun `flyway history is exactly V1 through V13 then V13_1 V13_2 V13_3 V14 V15 V16 V17 in version order`() {
        val versions =
            jdbcTemplate.queryForList(
                "SELECT version FROM flyway_schema_history " +
                    "WHERE success = true AND version IS NOT NULL " +
                    "ORDER BY installed_rank",
                String::class.java,
            )
        assertEquals(listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11", "12", "13", "13.1", "13.2", "13.3", "14", "15", "16", "17"), versions)
    }

    @Test
    fun `V17 adds revision capability and signature columns plus published_tier_catalogs table and indexes`() {
        val revisionCols =
            jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'public' AND table_name = 'source_config_revisions'",
                String::class.java,
            ).toSet()
        assertEquals(
            true,
            setOf("min_engine_version", "required_capabilities", "source_signature", "source_signing_key_id").all { it in revisionCols },
        )
        val tierCols =
            jdbcTemplate.queryForList(
                "SELECT column_name FROM information_schema.columns " +
                    "WHERE table_schema = 'public' AND table_name = 'published_tier_catalogs'",
                String::class.java,
            ).toSet()
        assertEquals(
            setOf(
                "engine_tier",
                "catalog_revision",
                "schema_version",
                "manifest_json",
                "manifest_checksum",
                "previous_catalog_revision",
                "previous_catalog_checksum",
                "signature_base64",
                "signing_key_id",
                "generated_at",
            ),
            tierCols,
        )
        val indexes =
            jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'",
                String::class.java,
            ).toSet()
        assertEquals(true, "idx_revisions_source_tier_published" in indexes)
        assertEquals(true, "idx_published_tier_catalogs_tier_revision_desc" in indexes)
    }

    @Test
    fun `V16 drops duplicate catalog entry index and installs open changeset retention and ever_published indexes`() {
        val indexes =
            jdbcTemplate.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public'",
                String::class.java,
            ).toSet()
        assertEquals(false, "idx_source_catalog_entry_revision" in indexes)
        assertEquals(true, "idx_source_catalog_entries_api_rev_catalog" in indexes)
        assertEquals(true, "idx_source_changesets_open" in indexes)
        assertEquals(true, "idx_source_changesets_discarded_updated" in indexes)
        assertEquals(true, "idx_source_validation_results_validated_at" in indexes)
        assertEquals(true, "idx_source_configs_ever_published" in indexes)
    }

    @Test
    fun `bootstrap constraints reject incomplete completion partial receipts and invalid phases`() {
        val before = jdbcTemplate.queryForMap("SELECT * FROM document_publication_state WHERE id = 1")
        assertEquals("pending", before["bootstrap_phase"])
        val invalidAssignments = listOf(
            "bootstrap_phase = 'complete'",
            "bootstrap_policy_id = 'partial-receipt'",
            "bootstrap_phase = 'reconciliation_required', bootstrap_payload_sha256 = '${"a".repeat(64)}'",
            "bootstrap_phase = 'unrecognized'",
            "bootstrap_phase = 'reconciled'",
            "reconciliation_policy_id = 'partial-receipt'",
            "bootstrap_phase = 'reconciliation_required', reconciliation_request_sha256 = '${"a".repeat(64)}'",
        )
        for (assignment in invalidAssignments) {
            val rejected = assertThrows<DataIntegrityViolationException> {
                jdbcTemplate.update("UPDATE document_publication_state SET $assignment WHERE id = 1")
            }
            assertEquals("23514", (rejected.mostSpecificCause as SQLException).sqlState)
            assertEquals(before, jdbcTemplate.queryForMap("SELECT * FROM document_publication_state WHERE id = 1"))
        }
        val missingPhase = assertThrows<DataIntegrityViolationException> {
            jdbcTemplate.update("UPDATE document_publication_state SET bootstrap_phase = NULL WHERE id = 1")
        }
        assertEquals("23502", (missingPhase.mostSpecificCause as SQLException).sqlState)
        assertEquals(before, jdbcTemplate.queryForMap("SELECT * FROM document_publication_state WHERE id = 1"))
    }

    @Test
    fun `fresh schema defaults credential version to zero and rejects negative and null versions`() {
        val hash = checkNotNull(PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("migration credential fixture password"))
        val defaultVersion = jdbcTemplate.queryForObject(
            "INSERT INTO users (email, password_hash, role) VALUES (?, ?, 'USER') RETURNING credential_version",
            Long::class.java,
            "default-version@example.com",
            hash,
        )
        assertEquals(0L, defaultVersion)
        val negative = assertThrows<DataIntegrityViolationException> {
            jdbcTemplate.update(
                "INSERT INTO users (email, password_hash, role, credential_version) VALUES (?, ?, 'USER', -1)",
                "negative-version@example.com",
                hash,
            )
        }
        assertEquals("23514", (negative.mostSpecificCause as SQLException).sqlState)
        val missing = assertThrows<DataIntegrityViolationException> {
            jdbcTemplate.update(
                "INSERT INTO users (email, password_hash, role, credential_version) VALUES (?, ?, 'USER', NULL)",
                "null-version@example.com",
                hash,
            )
        }
        assertEquals("23502", (missing.mostSpecificCause as SQLException).sqlState)
    }

    @Test
    fun `source catalog DB CHECK constraints match Kotlin domain enum wire sets`() {
        val entryLifecycles = SourceVocabularyStartupValidator.PUBLISHED_CATALOG_ENTRY_LIFECYCLES
        val removedLifecycles = SourceVocabularyStartupValidator.PUBLISHED_CATALOG_REMOVED_LIFECYCLES
        val expectedByConstraint = mapOf(
            ("source_configs" to "chk_source_configs_status") to SourceLifecycleStatus.entries.mapTo(linkedSetOf()) { it.wire },
            ("source_config_revisions" to "chk_revision_status") to RevisionStatus.entries.mapTo(linkedSetOf()) { it.wire },
            ("document_publication_state" to "chk_bootstrap_phase") to InitialSourceCatalogPhase.entries.mapTo(linkedSetOf()) { it.wire },
            ("published_source_catalog_entries" to "chk_source_catalog_entry_lifecycle") to entryLifecycles,
            ("published_source_catalog_removed" to "chk_source_catalog_removed_lifecycle") to removedLifecycles,
            ("source_changesets" to "chk_source_changeset_status") to SourceChangesetStatus.entries.mapTo(linkedSetOf()) { it.wire },
        )

        assertEquals(
            expectedByConstraint.keys,
            SourceVocabularyStartupValidator.VOCABULARIES.mapTo(linkedSetOf()) { it.table to it.constraintName },
            "SourceVocabularyStartupValidator must cover every source-catalog vocabulary CHECK constraint",
        )

        expectedByConstraint.forEach { (tableAndConstraint, expectedValues) ->
            val (table, constraintName) = tableAndConstraint
            val definition = jdbcTemplate.queryForObject(
                """
                SELECT pg_get_constraintdef(c.oid)
                FROM pg_constraint c
                JOIN pg_class t ON t.oid = c.conrelid
                JOIN pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = 'public' AND t.relname = ? AND c.conname = ? AND c.contype = 'c'
                """.trimIndent(),
                String::class.java,
                table,
                constraintName,
            )
            assertNotNull(definition, "Expected CHECK constraint $constraintName on $table")
            val dbValues = WIRE_LITERAL_REGEX.findAll(requireNotNull(definition)).map { it.groupValues[1] }.toSet()
            assertEquals(
                expectedValues,
                dbValues,
                "DB CHECK constraint $table.$constraintName must match Kotlin enum wire values",
            )
        }
    }

    private companion object {
        val WIRE_LITERAL_REGEX = Regex("'([a-z0-9_]+)'")
    }
}
