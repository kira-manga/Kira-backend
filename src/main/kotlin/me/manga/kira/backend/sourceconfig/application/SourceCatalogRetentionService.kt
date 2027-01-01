package me.manga.kira.backend.sourceconfig.application

import me.manga.kira.backend.config.KiraSourceRetentionProperties
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Bounded multi-batch scheduled retention for non-published draft `source_validation_results` (>90d)
 * and `discarded` `source_changesets` (>30d). Each batch runs in its own short transaction with
 * `FOR UPDATE SKIP LOCKED` so concurrent authors and publishers are never blocked. Published and
 * previously-published (superseded) revisions' validation results, as well as open and applied
 * changesets, are strictly preserved.
 */
@Component
class SourceCatalogRetentionService(
    private val jdbc: JdbcTemplate,
    private val properties: KiraSourceRetentionProperties,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    @Scheduled(fixedDelayString = "\${kira.source-retention.cleanup-interval:PT6H}")
    fun cleanExpired(): SourceRetentionCleanupSummary {
        val now = clock.instant()
        val deletedValidations = cleanExpiredDraftValidations(now)
        val deletedChangesets = cleanExpiredDiscardedChangesets(now)
        if (deletedValidations > 0 || deletedChangesets > 0) {
            log.info(
                "Source catalog retention deleted {} expired draft validation results and {} discarded changesets",
                deletedValidations,
                deletedChangesets,
            )
        }
        return SourceRetentionCleanupSummary(deletedValidations, deletedChangesets)
    }

    fun cleanExpiredDraftValidations(now: Instant = clock.instant()): Int {
        val cutoff = now.minus(properties.draftValidationRetention)
        return drainBatches { cleanDraftValidationBatch(cutoff) }
    }

    fun cleanExpiredDiscardedChangesets(now: Instant = clock.instant()): Int {
        val cutoff = now.minus(properties.discardedChangesetRetention)
        return drainBatches { cleanDiscardedChangesetBatch(cutoff) }
    }

    private fun drainBatches(batchAction: () -> Int): Int {
        var totalDeleted = 0
        var batches = 0
        while (batches < properties.cleanupMaxBatches) {
            batches++
            val deleted = transactions.execute { batchAction() } ?: 0
            totalDeleted += deleted
            if (deleted < properties.cleanupBatchSize) break
        }
        return totalDeleted
    }

    private fun cleanDraftValidationBatch(cutoff: Instant): Int {
        val expiredIds = jdbc.query(
            """
            SELECT v.id
            FROM source_validation_results v
            WHERE v.validated_at < ?
              AND EXISTS (
                  SELECT 1
                  FROM source_config_revisions r
                  WHERE r.id = v.revision_id
                    AND r.status = 'draft'
                    AND r.published_at IS NULL
              )
            ORDER BY v.validated_at, v.id
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent(),
            { row, _ -> row.getObject("id", UUID::class.java) },
            Timestamp.from(cutoff),
            properties.cleanupBatchSize,
        )
        if (expiredIds.isEmpty()) return 0
        val slots = expiredIds.joinToString(",") { "?" }
        return jdbc.update(
            """
            DELETE FROM source_validation_results v
            WHERE v.id IN ($slots)
              AND EXISTS (
                  SELECT 1
                  FROM source_config_revisions r
                  WHERE r.id = v.revision_id
                    AND r.status = 'draft'
                    AND r.published_at IS NULL
              )
            """.trimIndent(),
            *expiredIds.toTypedArray(),
        )
    }

    private fun cleanDiscardedChangesetBatch(cutoff: Instant): Int {
        val expiredIds = jdbc.query(
            """
            SELECT id
            FROM source_changesets
            WHERE status = 'discarded'
              AND updated_at < ?
            ORDER BY updated_at, id
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """.trimIndent(),
            { row, _ -> row.getObject("id", UUID::class.java) },
            Timestamp.from(cutoff),
            properties.cleanupBatchSize,
        )
        if (expiredIds.isEmpty()) return 0
        val slots = expiredIds.joinToString(",") { "?" }
        return jdbc.update(
            "DELETE FROM source_changesets WHERE id IN ($slots) AND status = 'discarded'",
            *expiredIds.toTypedArray(),
        )
    }

    private companion object {
        val log = LoggerFactory.getLogger(SourceCatalogRetentionService::class.java)
    }
}

data class SourceRetentionCleanupSummary(val draftValidationResultsDeleted: Int, val discardedChangesetsDeleted: Int)
