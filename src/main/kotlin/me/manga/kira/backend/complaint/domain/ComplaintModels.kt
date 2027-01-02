package me.manga.kira.backend.complaint.domain

import java.time.Instant
import java.util.UUID

enum class ComplaintKind { REPORT, REPLY, NOTICE }

enum class ComplaintStatus { OPEN, IN_PROGRESS, RESOLVED, CLOSED, PLANNED, PINNED, NOT_PLANNED }

enum class ComplaintOwnership { INSTALLATION, SYSTEM }

enum class ComplaintType { TECHNICAL, LANGUAGES, SITES_ADD, SITE_ERROR, FEATURES, CUSTOM }

enum class ComplaintPlatform { ANDROID, IOS }

enum class InstallationStatus { ACTIVE, DELETION_PENDING, DELETED, RETIRED }

enum class ComplaintClosureProvenance { ADMIN }

enum class ComplaintIdempotencyActorKind { ADMIN, INSTALLATION }

enum class ComplaintIdempotencyOutcome { APPLIED, REJECTED }

data class ComplaintInstallation(
    val installationId: UUID,
    val dataScopeId: UUID,
    val platform: ComplaintPlatform,
    val secretHash: String,
    val credentialVersion: Long,
    val status: InstallationStatus,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant?,
)

data class ComplaintContent(val type: ComplaintType?, val subject: String?, val body: String?, val noticeKey: String?, val replyToId: UUID?)

data class ComplaintDeviceMetadata(
    val appVersion: String?,
    val platform: ComplaintPlatform?,
    val osVersion: String?,
    val manufacturer: String?,
    val deviceModel: String?,
)

data class ComplaintClosure(val reason: String, val closedAt: Instant, val provenance: ComplaintClosureProvenance, val actorId: UUID)

data class ComplaintRecord(
    val id: UUID,
    val dataScopeId: UUID,
    val kind: ComplaintKind,
    val status: ComplaintStatus,
    val ownership: ComplaintOwnership,
    val ownerReference: UUID?,
    val content: ComplaintContent,
    val device: ComplaintDeviceMetadata,
    val closure: ComplaintClosure?,
    val version: Long,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    val actionTag: String get() = "\"complaint-$id-v$version\""
}

data class ComplaintIdempotencyOutcomeRecord(
    val outcome: ComplaintIdempotencyOutcome,
    val originalStatus: Int,
    val problemCode: String?,
    val responseLocation: String?,
    val responseEtag: String?,
    val responseBody: String?,
)

data class ComplaintIdempotencyRecord(
    val actorKind: ComplaintIdempotencyActorKind,
    val actorId: UUID,
    val dataScopeId: UUID,
    val idempotencyKey: UUID,
    val operation: String,
    val fingerprint: String,
    val targetIdsJson: String,
    val result: ComplaintIdempotencyOutcomeRecord,
    val createdAt: Instant,
    val expiresAt: Instant,
)

data class ComplaintAdminSearchCriteria(
    val dataScopeId: UUID,
    val text: String,
    val status: ComplaintStatus?,
    val type: ComplaintType?,
    val ownership: ComplaintOwnership?,
    val updatedFrom: Instant?,
    val updatedBefore: Instant?,
    val limit: Int,
)

data class StatusCount(val status: ComplaintStatus, val count: Long)

data class TypeCount(val type: ComplaintType?, val count: Long)

data class OwnershipCount(val ownership: ComplaintOwnership, val count: Long)

data class AppVersionBucket(val appVersion: String?, val count: Long)

data class AppVersionStats(val buckets: List<AppVersionBucket>, val otherCount: Long)

data class ComplaintStatsSnapshot(
    val dataScopeId: UUID,
    val total: Long,
    val byStatus: List<StatusCount>,
    val byType: List<TypeCount>,
    val byOwnership: List<OwnershipCount>,
    val appVersions: AppVersionStats,
)

interface ComplaintInstallationRepository {
    fun findById(installationId: UUID, lock: Boolean = false): ComplaintInstallation?

    fun findByIds(installationIds: Collection<UUID>): Map<UUID, ComplaintInstallation> = installationIds
        .distinct()
        .mapNotNull { id -> findById(id)?.let { id to it } }
        .toMap()

    fun insert(installation: ComplaintInstallation): Boolean

    fun markDeleted(installationId: UUID, now: Instant): Boolean
}

interface ComplaintRepository {
    fun findByIdInScope(id: UUID, dataScopeId: UUID, lock: Boolean = false): ComplaintRecord?

    fun findById(id: UUID): ComplaintRecord?

    fun findByIdsInScopeForUpdate(ids: List<UUID>, dataScopeId: UUID): List<ComplaintRecord>

    fun searchAdmin(criteria: ComplaintAdminSearchCriteria, cursorUpdatedAt: Instant?, cursorId: UUID?): List<ComplaintRecord>

    fun computeStats(dataScopeId: UUID): ComplaintStatsSnapshot

    fun listNotices(dataScopeId: UUID, limit: Int): List<ComplaintRecord>

    fun listByOwner(ownerId: UUID, dataScopeId: UUID, limit: Int, cursorUpdatedAt: Instant?, cursorId: UUID?): List<ComplaintRecord>

    fun countByOwner(ownerId: UUID, dataScopeId: UUID): Long

    fun insert(record: ComplaintRecord): Boolean

    fun updateContent(id: UUID, dataScopeId: UUID, expectedVersion: Long, type: ComplaintType, subject: String?, body: String, now: Instant): Long?

    fun updateStatus(id: UUID, dataScopeId: UUID, expectedVersion: Long, status: ComplaintStatus, now: Instant): Long?

    fun close(id: UUID, dataScopeId: UUID, expectedVersion: Long, reason: String, actorId: UUID, now: Instant): Long?

    fun deleteById(id: UUID, dataScopeId: UUID, expectedVersion: Long): Boolean

    fun deleteAllByOwner(ownerId: UUID, dataScopeId: UUID): Int
}

interface ComplaintIdempotencyRepository {
    fun find(actorKind: ComplaintIdempotencyActorKind, actorId: UUID, dataScopeId: UUID, key: UUID, now: Instant): ComplaintIdempotencyRecord?

    fun insert(record: ComplaintIdempotencyRecord, now: Instant = record.createdAt): Boolean

    fun deleteAllForActor(actorKind: ComplaintIdempotencyActorKind, actorId: UUID, dataScopeId: UUID): Int

    fun deleteExpired(now: Instant, batchSize: Int = DEFAULT_EXPIRED_BATCH_SIZE): Int

    companion object {
        const val DEFAULT_EXPIRED_BATCH_SIZE = 1_000
    }
}
