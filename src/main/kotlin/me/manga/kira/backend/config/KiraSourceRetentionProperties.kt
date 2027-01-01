package me.manga.kira.backend.config

import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.time.Duration

/**
 * `kira.source-retention.*` — bounded retention cleanup settings for superseded draft validation
 * results (>90d) and discarded source changesets (>30d). Published/superseded revision validation
 * history and open/applied changesets are never pruned.
 */
@Validated
@ConfigurationProperties(prefix = "kira.source-retention")
data class KiraSourceRetentionProperties(
    @field:NotNull
    val draftValidationRetention: Duration = Duration.ofDays(90),
    @field:NotNull
    val discardedChangesetRetention: Duration = Duration.ofDays(30),
    @field:NotNull
    val cleanupInterval: Duration = Duration.ofHours(6),
    @field:Positive
    val cleanupBatchSize: Int = 500,
    @field:Positive
    val cleanupMaxBatches: Int = 20,
) {
    init {
        require(!draftValidationRetention.isZero && !draftValidationRetention.isNegative) {
            "kira.source-retention.draft-validation-retention must be positive"
        }
        require(!discardedChangesetRetention.isZero && !discardedChangesetRetention.isNegative) {
            "kira.source-retention.discarded-changeset-retention must be positive"
        }
        require(!cleanupInterval.isZero && !cleanupInterval.isNegative) {
            "kira.source-retention.cleanup-interval must be positive"
        }
    }
}
