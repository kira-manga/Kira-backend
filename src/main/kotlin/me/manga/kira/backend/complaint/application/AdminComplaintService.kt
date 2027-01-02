package me.manga.kira.backend.complaint.application

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.audit.application.AuditService
import me.manga.kira.backend.audit.domain.AuditAction
import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.complaint.domain.ComplaintAdminSearchCriteria
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintFingerprints
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintInstallation
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintOwnership
import me.manga.kira.backend.complaint.domain.ComplaintRecord
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.ComplaintStatsSnapshot
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.complaint.domain.InstallationStatus
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

data class ComplaintAdminSearchPage(val items: List<ComplaintRecord>, val nextCursor: String?)

data class ComplaintBatchTarget(val id: UUID, val expectedVersion: Long)

@Service
class AdminComplaintService(
    private val complaints: ComplaintRepository,
    private val installations: ComplaintInstallationRepository,
    private val executor: ComplaintIdempotencyExecutor,
    private val cursors: ComplaintCursorCodec,
    private val audit: AuditService,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun adminSearch(adminId: UUID, criteria: ComplaintAdminSearchCriteria, cursor: String?): ComplaintAdminSearchPage {
        val filterHash = adminFilterHash(criteria)
        val decoded = cursor?.let { cursors.decode(it, criteria.dataScopeId, adminId, filterHash) }
        val rows = complaints.searchAdmin(criteria, decoded?.updatedAt, decoded?.id)
        val hasMore = rows.size > criteria.limit
        val pageItems = if (hasMore) rows.take(criteria.limit) else rows
        val nextCursor = if (hasMore && pageItems.isNotEmpty()) {
            val last = pageItems.last()
            cursors.encode(last.updatedAt, last.id, criteria.dataScopeId, adminId, filterHash)
        } else {
            null
        }
        return ComplaintAdminSearchPage(pageItems, nextCursor)
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun adminStats(dataScopeId: UUID): ComplaintStatsSnapshot = complaints.computeStats(dataScopeId)

    @Transactional(readOnly = true)
    fun adminDetail(id: UUID, dataScopeId: UUID): ComplaintRecord = complaints.findByIdInScope(id, dataScopeId)
        ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")

    @Transactional
    fun adminEditContent(
        adminId: UUID,
        id: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        expectedVersion: Long,
        type: ComplaintType?,
        subject: String?,
        body: String,
    ): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            "ADMIN_EDIT_CONTENT",
            dataScopeId,
            listOf(id.toString()),
            precondition,
            listOf(type?.name, subject, body),
        )
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_EDIT_CONTENT",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
            val existing = lockModifiableComplaint(id, dataScopeId, expectedVersion)
            val isNoticeReply = existing.kind == ComplaintKind.REPLY && existing.content.noticeKey != null
            val targetType = if (isNoticeReply) {
                if (type != null || subject != null) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
                ComplaintType.CUSTOM
            } else {
                if (type == null || subject == null) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
                type
            }
            val targetSubject = if (isNoticeReply) null else subject
            if (existing.content.type == targetType && existing.content.subject == targetSubject && existing.content.body == body) {
                fail(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.updateContent(id, dataScopeId, expectedVersion, targetType, targetSubject, body, now)
                ?: fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_CONTENT_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "version" to nextVersion),
                adminId,
            )
            executor.ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun adminChangeStatus(
        adminId: UUID,
        id: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        expectedVersion: Long,
        status: ComplaintStatus,
    ): ComplaintMutationResult {
        if (status !in ComplaintTextRules.ADMIN_MUTABLE_STATUSES) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            "ADMIN_CHANGE_STATUS",
            dataScopeId,
            listOf(id.toString()),
            precondition,
            listOf(status.name),
        )
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_CHANGE_STATUS",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
            val existing = lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (existing.status == status) fail(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.updateStatus(id, dataScopeId, expectedVersion, status, now)
                ?: fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_STATUS_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "status" to status.name, "version" to nextVersion),
                adminId,
            )
            executor.ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun adminClose(adminId: UUID, id: UUID, dataScopeId: UUID, idempotencyKey: UUID, expectedVersion: Long, reason: String): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            "ADMIN_CLOSE",
            dataScopeId,
            listOf(id.toString()),
            precondition,
            listOf(reason),
        )
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_CLOSE",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
            val existing = lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (existing.status == ComplaintStatus.CLOSED) fail(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.close(id, dataScopeId, expectedVersion, reason, adminId, now)
                ?: fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_CLOSED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "version" to nextVersion),
                adminId,
            )
            executor.ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun adminDelete(adminId: UUID, id: UUID, dataScopeId: UUID, idempotencyKey: UUID, expectedVersion: Long): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation("ADMIN_DELETE", dataScopeId, listOf(id.toString()), precondition, emptyList())
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_DELETE",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
            lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (!complaints.deleteById(id, dataScopeId, expectedVersion)) fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_DELETED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString()),
                adminId,
            )
            ComplaintMutationResult(status = HttpStatus.NO_CONTENT.value())
        }
    }

    @Transactional
    fun adminBatchStatus(
        adminId: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        status: ComplaintStatus,
        targets: List<ComplaintBatchTarget>,
    ): ComplaintMutationResult {
        if (status !in ComplaintTextRules.ADMIN_MUTABLE_STATUSES || targets.isEmpty() || targets.size > MAX_BATCH_TARGETS) {
            fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val sorted = targets.sortedBy { it.id.toString() }
        val fingerprint = ComplaintFingerprints.adminMutation(
            "ADMIN_BATCH_STATUS",
            dataScopeId,
            sorted.map { it.id.toString() },
            null,
            listOf(status.name) + sorted.map { it.expectedVersion.toString() },
        )
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_BATCH_STATUS",
            fingerprint,
            sorted.map { it.id.toString() },
        )
        return executor.execute(context) {
            val locked = lockModifiableBatch(sorted, dataScopeId)
            locked.forEach { record ->
                if (record.status == status) fail(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val items = sorted.map { target ->
                val nextVersion = complaints.updateStatus(target.id, dataScopeId, target.expectedVersion, status, now)
                    ?: fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
                mapOf("id" to target.id.toString(), "version" to nextVersion)
            }
            audit.record(
                AuditAction.COMPLAINT_BATCH_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                dataScopeId.toString(),
                mapOf("count" to items.size, "status" to status.name),
                adminId,
            )
            ComplaintMutationResult(status = HttpStatus.OK.value(), bodyJson = objectMapper.writeValueAsString(mapOf("items" to items)))
        }
    }

    @Transactional
    fun adminBatchDelete(adminId: UUID, dataScopeId: UUID, idempotencyKey: UUID, targets: List<ComplaintBatchTarget>): ComplaintMutationResult {
        if (targets.isEmpty() || targets.size > MAX_BATCH_TARGETS) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val sorted = targets.sortedBy { it.id.toString() }
        val fingerprint = ComplaintFingerprints.adminMutation(
            "ADMIN_BATCH_DELETE",
            dataScopeId,
            sorted.map { it.id.toString() },
            null,
            sorted.map { it.expectedVersion.toString() },
        )
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.ADMIN,
            adminId,
            dataScopeId,
            idempotencyKey,
            "ADMIN_BATCH_DELETE",
            fingerprint,
            sorted.map { it.id.toString() },
        )
        return executor.execute(context) {
            lockModifiableBatch(sorted, dataScopeId)
            val items = sorted.map { target ->
                if (!complaints.deleteById(target.id, dataScopeId, target.expectedVersion)) {
                    fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
                }
                mapOf("id" to target.id.toString())
            }
            audit.record(
                AuditAction.COMPLAINT_BATCH_DELETED,
                AuditService.ENTITY_COMPLAINT,
                dataScopeId.toString(),
                mapOf("count" to items.size),
                adminId,
            )
            ComplaintMutationResult(status = HttpStatus.OK.value(), bodyJson = objectMapper.writeValueAsString(mapOf("items" to items)))
        }
    }

    private fun lockModifiableComplaint(id: UUID, dataScopeId: UUID, expectedVersion: Long): ComplaintRecord {
        val record = complaints.findByIdInScope(id, dataScopeId, lock = true) ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")
        validateModifiableRecord(record, expectedVersion)
        return record
    }

    private fun lockModifiableBatch(targets: List<ComplaintBatchTarget>, dataScopeId: UUID): List<ComplaintRecord> {
        val locked = complaints.findByIdsInScopeForUpdate(targets.map { it.id }, dataScopeId).associateBy { it.id }
        val ownerIds = targets.mapNotNull { locked[it.id]?.ownerReference }.distinct()
        val ownersById = installations.findByIds(ownerIds)
        return targets.map { target ->
            val record = locked[target.id] ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")
            validateModifiableRecord(record, target.expectedVersion, ownersById)
            record
        }
    }

    private fun validateModifiableRecord(record: ComplaintRecord, expectedVersion: Long, preloadedOwners: Map<UUID, ComplaintInstallation>? = null) {
        if (record.kind == ComplaintKind.NOTICE || record.ownership != ComplaintOwnership.INSTALLATION) {
            fail(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
        }
        val ownerId = record.ownerReference
        if (ownerId != null) {
            val owner = if (preloadedOwners != null) preloadedOwners[ownerId] else installations.findById(ownerId)
            if (owner != null && owner.status == InstallationStatus.DELETION_PENDING) {
                fail(HttpStatus.CONFLICT, "COMPLAINT_DELETION_PENDING")
            }
        }
        if (record.version != expectedVersion) fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
    }

    private fun adminFilterHash(criteria: ComplaintAdminSearchCriteria): String = Sha256.hexUtf8(
        listOf(
            criteria.dataScopeId.toString(),
            criteria.text,
            criteria.status?.name.orEmpty(),
            criteria.type?.name.orEmpty(),
            criteria.ownership?.name.orEmpty(),
            criteria.updatedFrom?.toString().orEmpty(),
            criteria.updatedBefore?.toString().orEmpty(),
            criteria.limit.toString(),
        ).joinToString("|"),
    ).take(16)

    private fun fail(status: HttpStatus, code: String): Nothing = throw ComplaintDomainException(status, code)

    companion object {
        const val MAX_BATCH_TARGETS = 50
    }
}
