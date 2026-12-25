package me.manga.kira.backend.sourceconfig.admin

import com.fasterxml.jackson.databind.JsonNode
import me.manga.kira.backend.sourceconfig.HeaderFilterSafetyFixtures
import me.manga.kira.backend.sourceconfig.InitialSourceCatalogFixtures
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.application.BundledImportService
import me.manga.kira.backend.sourceconfig.domain.model.EndpointSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.ResultActionsDsl

/**
 * PLAN §11 test 17 — `ImportBundledIT`: the bundled-import contract (§12.2) end-to-end. Each clause of
 * the plan's test 17 is a method: created+published+served-in-payload-order (positions per §12.2);
 * idempotent no-op re-import (zero new per-source revisions, zero new snapshots); one bad stanza → 422
 * with nothing persisted; incoming `revision`/`generatedAt` never drive server revision allocation; a
 * terminally `removed` source is not revived; changed content for a `retired` source → `skippedRetired`,
 * nothing stored. Plus the §4.5 5-MiB body cap → 413.
 */
class ImportBundledIT : AbstractAdminSourceIT() {
    override val bootstrapCatalogBeforeEach: Boolean = true

    @Autowired
    private lateinit var bundledImportService: BundledImportService

    private fun trimmed(): String = toJson(InitialSourceCatalogFixtures.postBootstrapTrimmedDocument())

    private fun result(actions: ResultActionsDsl): JsonNode = objectMapper.readTree(actions.andReturn().response.contentAsString)

    private fun JsonNode.apis(field: String): List<String> = this.get(field).map { it.asText() }

    @Test
    fun `import of the trimmed document creates + publishes + serves the sources in payload order`() {
        val snapshotsBefore = snapshotCount()
        val body = result(importBundled(trimmed()).andExpect { status { isOk() } })

        // All four created (2 generic + 2 legacy), nothing else.
        assertEquals(listOf("Imported Azora", "Imported SwatManga", "Imported Lavatoons", "Imported Manhwatop"), body.apis("created"))
        assertTrue(body.apis("updated").isEmpty() && body.apis("unchanged").isEmpty())
        assertTrue(body.get("documentRevision").asLong() >= 100L, "server-allocated document revision")
        assertEquals("active", sourceStatus("Imported Azora"))
        assertEquals("active", sourceStatus("Imported SwatManga"))
        assertEquals("withheld", sourceStatus("Imported Lavatoons"))
        assertEquals("withheld", sourceStatus("Imported Manhwatop"))

        // Public documents preserve the approved generic subset's payload order. The two legacy
        // rows remain admin-visible migration input and are never exposed.
        val served = publicServedDocument()
        assertEquals(listOf("Imported Azora", "Imported SwatManga") + initialGenericApis, served.sources.map { it.api })
        // Exactly one snapshot for the whole import (test 23 asserts this in isolation).
        assertEquals(snapshotsBefore + 1, snapshotCount())
    }

    @Test
    fun `re-import of the identical payload is a no-op - zero new revisions and zero new snapshots`() {
        importBundled(trimmed()).andExpect { status { isOk() } }
        val snapshotsAfterFirst = snapshotCount()
        val revisionsAfterFirst = listOf("Imported Azora", "Imported SwatManga", "Imported Lavatoons", "Imported Manhwatop").associateWith { revisionCount(it) }

        val body = result(importBundled(trimmed()).andExpect { status { isOk() } })

        assertEquals(listOf("Imported Azora", "Imported SwatManga", "Imported Lavatoons", "Imported Manhwatop"), body.apis("unchanged"))
        assertTrue(body.apis("created").isEmpty() && body.apis("updated").isEmpty())
        // documentRevision is absent/null on the no-op (NON_NULL serialization → the key is absent).
        assertTrue(body.get("documentRevision") == null || body.get("documentRevision").isNull, "no-op → no documentRevision")
        assertEquals(snapshotsAfterFirst, snapshotCount(), "no new snapshot on an identical re-import")
        revisionsAfterFirst.forEach { (api, count) -> assertEquals(count, revisionCount(api), "no new revision for $api") }
    }

    @Test
    fun `partial catalog import adopts payload order and publishes one reordered snapshot`() {
        val first = SourceConfigFixtures.validGenericSource("First")
        val second = SourceConfigFixtures.validGenericSource("Second")
        createSource(first).andExpect { status { isCreated() } }
        publish(first.api, 1).andExpect { status { isOk() } }
        createSource(second).andExpect { status { isCreated() } }
        publish(second.api, 1).andExpect { status { isOk() } }
        val before = snapshotCount()

        val body = result(importBundled(SourceConfigFixtures.document(second, first)).andExpect { status { isOk() } })

        assertTrue(body.apis("updated").isEmpty())
        val initialApis = InitialSourceCatalogFixtures.approvedDocument().sources.map { it.api }
        assertEquals(initialApis.toSet() + setOf("First", "Second"), body.apis("reordered").toSet())
        assertEquals(listOf("Second", "First") + initialGenericApis, publicServedDocument().sources.map { it.api })
        assertEquals(before + 1, snapshotCount(), "the order change creates exactly one snapshot")
    }

    @Test
    fun `database failure after the first stanza rolls back the complete import`() {
        val rowsBefore = sourceRowCount()
        val before = publicState()
        jdbcTemplate.execute(
            """
            CREATE OR REPLACE FUNCTION fail_second_import() RETURNS trigger AS ${'$'}${'$'}
            BEGIN
              IF NEW.api = 'RollbackSecond' THEN RAISE EXCEPTION 'injected import failure'; END IF;
              RETURN NEW;
            END;
            ${'$'}${'$'} LANGUAGE plpgsql
            """.trimIndent(),
        )
        jdbcTemplate.execute(
            "CREATE TRIGGER fail_second_import_trigger BEFORE INSERT ON source_configs " +
                "FOR EACH ROW EXECUTE FUNCTION fail_second_import()",
        )
        try {
            val document =
                SourceConfigFixtures.document(
                    SourceConfigFixtures.validGenericSource("RollbackFirst"),
                    SourceConfigFixtures.validGenericSource("RollbackSecond"),
                )

            assertThrows(Exception::class.java) {
                bundledImportService.import(toJson(document), admin.id)
            }

            assertEquals(rowsBefore, sourceRowCount(), "the first stanza must roll back with the second")
            assertPublicStateUnchanged(before)
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS fail_second_import_trigger ON source_configs")
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS fail_second_import()")
        }
    }

    @Test
    fun `one bad stanza fails the whole import with 422 and nothing is persisted`() {
        val rowsBefore = sourceRowCount()
        val before = publicState()
        // A generic stanza whose search url uses raw {query} (rule 14) alongside otherwise-valid stanzas.
        val bad =
            SourceConfigFixtures.validGenericSource("Broken").let {
                it.copy(endpoints = it.endpoints + ("search" to EndpointSpec(url = "{baseUrl}/s?q={query}", format = "json")))
            }
        val document = SourceConfigFixtures.document(SourceConfigFixtures.validGenericSource("Good"), bad)

        importBundled(document).andExpect { status { isUnprocessableEntity() } }

        assertEquals(rowsBefore, sourceRowCount(), "nothing persisted on a 422")
        assertPublicStateUnchanged(before)
    }

    @Test
    fun `unsafe header filters reject a mixed create and update import before any public mutation`() {
        val existing = SourceConfigFixtures.validGenericSource("HeaderImportExisting")
        createSource(existing).andExpect { status { isCreated() } }
        publish(existing.api, 1).andExpect { status { isOk() } }
        val before = publicState()
        val headBefore = sourceAdminService.getSource(existing.api).head
        val rowsBefore = sourceRowCount()
        val validationsBefore = jdbcTemplate.queryForObject("SELECT count(*) FROM source_validation_results", Long::class.java)
        val good = SourceConfigFixtures.validGenericSource("HeaderImportNew")
        val candidates = listOf(
            // Even a stanza that import would skip for lifecycle must pass the whole-document gate.
            HeaderFilterSafetyFixtures.unsafeSource("HeaderImportBad").copy(lifecycle = "removed") to mapOf("SECRET_LIKE_HEADER" to 1),
            HeaderFilterSafetyFixtures.diagnosticSource("HeaderImportBad") to HeaderFilterSafetyFixtures.diagnosticErrorCounts,
        )

        candidates.forEach { (bad, expectedCodes) ->
            val document = SourceConfigFixtures.document(good, existing.copy(displayName = "Must not replace baseline"), bad)
            val rejected = importBundled(document).andExpect {
                status { isUnprocessableEntity() }
            }.andReturn().response.contentAsString
            assertNoDiagnosticSentinels(rejected)
            assertEquals(expectedCodes, objectMapper.readTree(rejected).get("errors").groupingBy { it.get("code").asText() }.eachCount())

            assertEquals(rowsBefore, sourceRowCount(), "the otherwise valid new source must not be inserted")
            assertEquals(headBefore, sourceAdminService.getSource(existing.api).head, "existing content, position and lifecycle must not change")
            assertEquals(1L, revisionCount(existing.api), "the otherwise valid update must not create a revision")
            assertEquals(0L, revisionCount(good.api))
            assertEquals(0L, revisionCount(bad.api))
            assertEquals(validationsBefore, jdbcTemplate.queryForObject("SELECT count(*) FROM source_validation_results", Long::class.java))
            assertPublicStateUnchanged(before)
            assertPublicArtifactAbsent(good.api, 1)
            assertPublicArtifactAbsent(bad.api, 1)
            assertPublicArtifactAbsent(existing.api, 2)
        }
    }

    @Test
    fun `incoming revision and generatedAt do not drive server revision allocation`() {
        val document =
            SourceConfigFixtures
                .document(SourceConfigFixtures.validGenericSource("Provenance"))
                .copy(revision = 999_999L, generatedAt = "2099-01-01T00:00:00Z")

        val body = result(importBundled(document).andExpect { status { isOk() } })

        val documentRevision = body.get("documentRevision").asLong()
        assertNotEquals(999_999L, documentRevision, "the payload revision must be ignored")
        assertTrue(documentRevision in 100L..1_000L, "server sequence value, not the payload's 999999")

        val served = publicServedDocument()
        assertEquals(documentRevision, served.revision, "served revision is the server-allocated one")
        assertNotEquals("2099-01-01T00:00:00Z", served.generatedAt, "the payload generatedAt must be ignored")
    }

    @Test
    fun `a terminally removed source is not revived by import`() {
        // Walk the post-bootstrap generic all the way to removed, then import a document containing it.
        val api = "Imported Azora"
        createSource(SourceConfigFixtures.validGenericSource(api)).andExpect { status { isCreated() } }
        publish(api, 1).andExpect { status { isOk() } }
        disable(api).andExpect { status { isOk() } }
        retire(api).andExpect { status { isOk() } }
        remove(api).andExpect { status { isOk() } }

        val body = result(importBundled(trimmed()).andExpect { status { isOk() } })

        assertTrue(body.apis("skippedRemoved").contains(api), "removed source is skipped, never revived")
        assertFalse(body.apis("created").contains(api), "removed source is not re-created")
        // Still terminally gone: absent from the served document, 410 on the by-api route.
        assertFalse(publicServedDocument().sources.any { it.api == api })
        getPublicSource(api).andExpect { status { isGone() } }
        assertEquals("removed", sourceStatus(api))
    }

    @Test
    fun `changed content for a retired source is skippedRetired and nothing is stored`() {
        // Retire a post-bootstrap generic; it stays in the document as removed.
        val api = "Imported Azora"
        createSource(SourceConfigFixtures.validGenericSource(api)).andExpect { status { isCreated() } }
        publish(api, 1).andExpect { status { isOk() } }
        disable(api).andExpect { status { isOk() } }
        retire(api).andExpect { status { isOk() } }
        val revisionsBefore = revisionCount(api)

        // The trimmed fixture's Azora has DIFFERENT content (real production baseUrl vs the fixture's).
        val body = result(importBundled(trimmed()).andExpect { status { isOk() } })

        assertTrue(body.apis("skippedRetired").contains(api), "changed content for a retired source is skipped")
        assertFalse(body.apis("updated").contains(api))
        assertEquals(revisionsBefore, revisionCount(api), "no revision stored for the retired source")
        // Retired stays visible as lifecycle:"removed" with its ORIGINAL content (never the import's).
        val served = publicServedDocument().sources.first { it.api == api }
        assertEquals("removed", served.lifecycle)
        assertEquals("https://example.com", served.baseUrl, "the retired source keeps its own content")
        assertEquals("retired", sourceStatus(api))
    }

    @Test
    fun `re-import never publishes or replaces a draft-only source`() {
        val snapshotsBefore = snapshotCount()
        val api = "AdminDraft"
        val draft = SourceConfigFixtures.validGenericSource(api)
        createSource(draft).andExpect { status { isCreated() } }
        val revisionsBefore = revisionCount(api)

        // Keep the entire existing order so this remains a content-only draft skip, not an
        // intentional partial-catalog reorder (which is separately tested above).
        val initial = InitialSourceCatalogFixtures.approvedDocument()
        val changedPayload = initial.copy(sources = initial.sources + draft.copy(displayName = "Imported replacement"))
        val body = result(importBundled(changedPayload).andExpect { status { isOk() } })

        assertTrue(body.apis("skippedDraft").contains(api))
        assertFalse(body.apis("updated").contains(api))
        assertEquals("draft", sourceStatus(api))
        assertEquals(revisionsBefore, revisionCount(api), "import must not create a revision over admin WIP")
        assertEquals(0L, publishedRevisionCount(api), "import must not publish the draft")
        assertEquals(snapshotsBefore, snapshotCount(), "skipping only drafts is a document no-op")
        assertTrue(body.get("documentRevision") == null || body.get("documentRevision").isNull)
    }

    @Test
    fun `changing an existing active generic source to a non-generic engine is refused with 409`() {
        val api = "GenericToLegacy"
        val generic = SourceConfigFixtures.validGenericSource(api)
        createSource(generic).andExpect { status { isCreated() } }
        publish(api, 1).andExpect { status { isOk() } }
        val before = publicState()
        val revisionsBefore = revisionCount(api)

        val nonGenericUpdate = generic.copy(engine = "legacy", displayName = "Changed Engine")
        importBundled(SourceConfigFixtures.document(nonGenericUpdate)).andExpect {
            status { isConflict() }
            jsonPath("$.errors[0].code") { value("NON_GENERIC_PUBLICATION_FORBIDDEN") }
        }

        assertEquals("active", sourceStatus(api))
        assertEquals(revisionsBefore, revisionCount(api))
        assertPublicStateUnchanged(before)
    }

    @Test
    fun `a body over the 5 MiB import limit is rejected with 413`() {
        val rowsBefore = sourceRowCount()
        val oversized = "a".repeat(5 * 1024 * 1024 + 1)
        importBundled(oversized).andExpect { status { isPayloadTooLarge() } }
        assertEquals(rowsBefore, sourceRowCount(), "an over-limit body is rejected before any persistence")
    }
}
