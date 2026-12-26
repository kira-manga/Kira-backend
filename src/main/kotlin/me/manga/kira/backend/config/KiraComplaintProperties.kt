package me.manga.kira.backend.config

import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.time.Duration

@Validated
@ConfigurationProperties(prefix = "kira.complaints")
data class KiraComplaintProperties(
    @field:NotBlank
    val dataScopeId: String = LIVE_SCOPE_ID,
    @field:Positive
    val maxComplaintsPerInstallation: Int = 500,
    @field:NotNull
    val idempotencyTtl: Duration = Duration.ofHours(24),
    @field:NotNull
    val cursorTtl: Duration = Duration.ofMinutes(30),
    @field:NotNull
    val idempotencyCleanupInterval: Duration = Duration.ofHours(1),
    @field:Positive
    val idempotencyCleanupBatchSize: Int = 1_000,
    @field:Positive
    val idempotencyCleanupMaxBatches: Int = 20,
) {
    init {
        require(dataScopeId == LIVE_SCOPE_ID || UUID_V4.matches(dataScopeId)) {
            "kira.complaints.data-scope-id must be the live nil UUID or a canonical lowercase UUID v4"
        }
        require(!idempotencyTtl.isZero && !idempotencyTtl.isNegative) {
            "kira.complaints.idempotency-ttl must be positive"
        }
        require(!cursorTtl.isZero && !cursorTtl.isNegative) {
            "kira.complaints.cursor-ttl must be positive"
        }
        require(!idempotencyCleanupInterval.isZero && !idempotencyCleanupInterval.isNegative) {
            "kira.complaints.idempotency-cleanup-interval must be positive"
        }
    }

    companion object {
        const val LIVE_SCOPE_ID = "00000000-0000-0000-0000-000000000000"
        private val UUID_V4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
    }
}
