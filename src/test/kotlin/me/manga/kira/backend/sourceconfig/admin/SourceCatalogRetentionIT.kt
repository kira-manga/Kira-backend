package me.manga.kira.backend.sourceconfig.admin

import me.manga.kira.backend.config.KiraSourceRetentionProperties
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.sourceconfig.application.CatalogChange
import me.manga.kira.backend.sourceconfig.application.CatalogChangeType
import me.manga.kira.backend.sourceconfig.application.SourceCatalogRetentionService
import me.manga.kira.backend.sourceconfig.application.SourceChangesetService
import me.manga.kira.backend.sourceconfig.domain.PublishedSourceCatalogRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Connected PostgreSQL integration tests for Phase 0 retention hygiene and `ever_published` tracking:
 * - Old (>90d) validation rows for published and superseded (previously published) revisions are NEVER deleted.
 * - Old (>90d) validation rows for non-published draft revisions ARE pruned in bounded SKIP LOCKED batches.
 * - Open and applied changesets (even >30d old) are NEVER deleted.
 * - Discarded changesets (>30d old) ARE pruned while recent discarded changesets (<=30d) survive.
 * - `source_configs.ever_published` stays accurate across bootstrap, publish, and removal tombstones.
 */
class SourceCatalogRetentionIT : AbstractAdminSourceIT() {
    override val bootstrapCatalogBeforeEach: Boolean = true

    @Autowired
    private lateinit var retentionService: SourceCatalogRetentionService

    @Autowired
    private lateinit var changesetService: SourceChangesetService

    @Autowired
    private lateinit var publishedCatalogs: PublishedSourceCatalogRepository

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    @Test
    fun `retention prunes only expired draft validations and expired discarded changesets while preserving published and active history`() {
        val now = Instant.now()
        val oldValidationTime = now.minus(Duration.ofDays(120))
        val recentValidationTime = now.minus(Duration.ofDays(10))
        val oldChangesetTime = now.minus(Duration.ofDays(45))
        val recentChangesetTime = now.minus(Duration.ofDays(10))

        // 1) Create a new generic source, publish rev 1, then publish rev 2 (so rev 1 becomes superseded, rev 2 is published),
        //    and create draft rev 3 (old validation) + draft rev 4 (recent validation).
        val baseModel = SourceConfigFixtures.validGenericSource("RetentionTarget")
        createSource(baseModel).andExpect { status { isCreated() } }
        publish("RetentionTarget", 1).andExpect { status { isOk() } }

        createRevision("RetentionTarget", baseModel.copy(displayName = "RetentionTarget v2")).andExpect { status { isCreated() } }
        publish("RetentionTarget", 2).andExpect { status { isOk() } }

        createRevision("RetentionTarget", baseModel.copy(displayName = "RetentionTarget draft old")).andExpect { status { isCreated() } }
        createRevision("RetentionTarget", baseModel.copy(displayName = "RetentionTarget draft recent")).andExpect { status { isCreated() } }

        val rev1ValidationId = latestValidationId("RetentionTarget", 1) // superseded (previously published)
        val rev2ValidationId = latestValidationId("RetentionTarget", 2) // published
        val rev3ValidationId = latestValidationId("RetentionTarget", 3) // draft -> expired
        val rev4ValidationId = latestValidationId("RetentionTarget", 4) // draft -> recent

        // Age rev 1 (superseded), rev 2 (published), and rev 3 (draft) past 90d; keep rev 4 recent.
        setValidationTime(rev1ValidationId, oldValidationTime)
        setValidationTime(rev2ValidationId, oldValidationTime)
        setValidationTime(rev3ValidationId, oldValidationTime)
        setValidationTime(rev4ValidationId, recentValidationTime)

        // 2) Create changesets in all 3 statuses: open (aged >30d), applied (aged >30d),
        //    discarded (aged >30d), and discarded (recent <=30d).
        val openCs = changesetService.create("Old Open Changeset", null, admin.id).changeset.id
        val appliedCs = changesetService.create("Old Applied Changeset", null, admin.id).changeset
        changesetService.save(
            id = appliedCs.id,
            expectedVersion = appliedCs.version,
            name = appliedCs.name,
            description = null,
            operations = listOf(CatalogChange(type = CatalogChangeType.DISABLE, api = "RetentionTarget")),
            actorId = admin.id,
        )
        changesetService.apply(appliedCs.id, appliedCs.version + 1, admin.id)

        val oldDiscardedCs = changesetService.create("Old Discarded Changeset", null, admin.id).changeset
        changesetService.discard(oldDiscardedCs.id, oldDiscardedCs.version, admin.id)

        val recentDiscardedCs = changesetService.create("Recent Discarded Changeset", null, admin.id).changeset
        changesetService.discard(recentDiscardedCs.id, recentDiscardedCs.version, admin.id)

        setChangesetUpdatedAt(openCs, oldChangesetTime)
        setChangesetUpdatedAt(appliedCs.id, oldChangesetTime)
        setChangesetUpdatedAt(oldDiscardedCs.id, oldChangesetTime)
        setChangesetUpdatedAt(recentDiscardedCs.id, recentChangesetTime)

        val summary = retentionService.cleanExpired()
        assertEquals(1, summary.draftValidationResultsDeleted)
        assertEquals(1, summary.discardedChangesetsDeleted)

        // Published, superseded, and recent draft validation rows MUST survive; expired draft validation MUST be gone.
        assertTrue(validationExists(rev1ValidationId), "superseded (previously published) validation must never be pruned")
        assertTrue(validationExists(rev2ValidationId), "published revision validation must never be pruned")
        assertFalse(validationExists(rev3ValidationId), "expired draft validation (>90d) must be pruned")
        assertTrue(validationExists(rev4ValidationId), "recent draft validation (<=90d) must survive")

        // Open, applied, and recent discarded changesets MUST survive; expired discarded changeset MUST be gone.
        assertTrue(changesetExists(openCs), "open changeset must never be pruned even when >30d old")
        assertTrue(changesetExists(appliedCs.id), "applied changeset must never be pruned even when >30d old")
        assertFalse(changesetExists(oldDiscardedCs.id), "expired discarded changeset (>30d) must be pruned")
        assertTrue(changesetExists(recentDiscardedCs.id), "recent discarded changeset (<=30d) must survive")
    }

    @Test
    fun `retention drains multiple batches cleanly with small batch size`() {
        val now = Instant.parse("2026-10-01T00:00:00Z")
        val expiredTime = now.minus(Duration.ofDays(100))

        val draftModel = SourceConfigFixtures.validGenericSource("BatchRetentionDraft")
        createSource(draftModel).andExpect { status { isCreated() } }
        repeat(4) { index ->
            createRevision("BatchRetentionDraft", draftModel.copy(displayName = "Draft $index")).andExpect { status { isCreated() } }
        }
        val validationIds = (1..5).map { rev -> latestValidationId("BatchRetentionDraft", rev) }
        validationIds.forEach { setValidationTime(it, expiredTime) }

        val discardedIds = (1..5).map { index ->
            val created = changesetService.create("Discarded $index", null, admin.id).changeset
            changesetService.discard(created.id, created.version, admin.id)
            setChangesetUpdatedAt(created.id, expiredTime)
            created.id
        }

        val smallBatchService =
            SourceCatalogRetentionService(
                jdbc = jdbcTemplate,
                properties = KiraSourceRetentionProperties(
                    draftValidationRetention = Duration.ofDays(90),
                    discardedChangesetRetention = Duration.ofDays(30),
                    cleanupBatchSize = 2,
                    cleanupMaxBatches = 10,
                ),
                clock = Clock.fixed(now, ZoneOffset.UTC),
                transactions = transactionTemplate,
            )

        val summary = smallBatchService.cleanExpired()
        assertEquals(5, summary.draftValidationResultsDeleted)
        assertEquals(5, summary.discardedChangesetsDeleted)
        assertTrue(validationIds.none { validationExists(it) })
        assertTrue(discardedIds.none { changesetExists(it) })
    }

    @Test
    fun `ever_published flag tracks catalog-published generic sources accurately and powers removal tombstones`() {
        // After initial bootstrap: 12 generic sources have ever_published=TRUE, 33 withheld legacy sources have FALSE.
        assertEquals(initialGenericApis.toSet(), publishedCatalogs.previouslyPublishedApis())
        assertEquals(
            33L,
            jdbcTemplate.queryForObject("SELECT count(*) FROM source_configs WHERE ever_published = FALSE", Long::class.java),
        )

        // Creating an unpublished draft does NOT flip ever_published.
        val newSource = SourceConfigFixtures.validGenericSource("EverPublishedTest")
        createSource(newSource).andExpect { status { isCreated() } }
        assertFalse("EverPublishedTest" in publishedCatalogs.previouslyPublishedApis())

        // Publishing it flips ever_published = TRUE.
        publish("EverPublishedTest", 1).andExpect { status { isOk() } }
        assertTrue("EverPublishedTest" in publishedCatalogs.previouslyPublishedApis())

        // Disabling, retiring, and removing it retains ever_published = TRUE so v2 tombstones include it.
        disable("EverPublishedTest").andExpect { status { isOk() } }
        retire("EverPublishedTest").andExpect { status { isOk() } }
        remove("EverPublishedTest", "EverPublishedTest").andExpect { status { isOk() } }
        assertTrue("EverPublishedTest" in publishedCatalogs.previouslyPublishedApis())
        val latestRevision = requireNotNull(latestPointer())
        assertTrue("EverPublishedTest" in publishedCatalogs.removedApis(latestRevision))
    }

    private fun latestValidationId(api: String, revisionNumber: Int): UUID = requireNotNull(
        jdbcTemplate.queryForObject(
            """
            SELECT v.id
            FROM source_validation_results v
            JOIN source_config_revisions r ON r.id = v.revision_id
            JOIN source_configs s ON s.id = r.source_config_id
            WHERE s.api = ? AND r.revision_number = ?
            ORDER BY v.validated_at DESC
            LIMIT 1
            """.trimIndent(),
            UUID::class.java,
            api,
            revisionNumber,
        ),
    )

    private fun setValidationTime(id: UUID, instant: Instant) {
        jdbcTemplate.update(
            "UPDATE source_validation_results SET validated_at = ? WHERE id = ?",
            Timestamp.from(instant),
            id,
        )
    }

    private fun setChangesetUpdatedAt(id: UUID, instant: Instant) {
        jdbcTemplate.update(
            "UPDATE source_changesets SET updated_at = ? WHERE id = ?",
            Timestamp.from(instant),
            id,
        )
    }

    private fun validationExists(id: UUID): Boolean = (
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM source_validation_results WHERE id = ?",
            Long::class.java,
            id,
        ) ?: 0L
        ) == 1L

    private fun changesetExists(id: UUID): Boolean = (
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM source_changesets WHERE id = ?",
            Long::class.java,
            id,
        ) ?: 0L
        ) == 1L
}
