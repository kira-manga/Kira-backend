package me.manga.kira.backend.complaint.application

import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.config.KiraComplaintProperties
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * Bounded multi-batch scheduled deletion of expired complaint idempotency records.
 * Each batch runs in its own short transaction with `FOR UPDATE SKIP LOCKED` so concurrent
 * complaint writers are never blocked by retention cleanup.
 */
@Component
class ComplaintIdempotencyRetentionService(
    private val idempotency: ComplaintIdempotencyRepository,
    private val properties: KiraComplaintProperties,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    @Scheduled(fixedDelayString = "\${kira.complaints.idempotency-cleanup-interval:PT1H}")
    fun cleanExpired(): Int {
        val now = clock.instant()
        var totalDeleted = 0
        var batches = 0
        while (batches < properties.idempotencyCleanupMaxBatches) {
            batches++
            val deleted = transactions.execute {
                idempotency.deleteExpired(now, properties.idempotencyCleanupBatchSize)
            } ?: 0
            totalDeleted += deleted
            if (deleted < properties.idempotencyCleanupBatchSize) break
        }
        if (totalDeleted > 0) {
            log.info("Complaint idempotency retention deleted {} expired records", totalDeleted)
        }
        return totalDeleted
    }

    private companion object {
        val log = LoggerFactory.getLogger(ComplaintIdempotencyRetentionService::class.java)
    }
}
