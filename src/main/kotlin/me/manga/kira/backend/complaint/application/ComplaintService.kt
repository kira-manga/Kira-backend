package me.manga.kira.backend.complaint.application

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.audit.application.AuditService
import me.manga.kira.backend.audit.domain.AuditAction
import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.complaint.domain.ComplaintAdminSearchCriteria
import me.manga.kira.backend.complaint.domain.ComplaintContent
import me.manga.kira.backend.complaint.domain.ComplaintDeviceMetadata
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintFingerprints
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcome
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyOutcomeRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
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
import me.manga.kira.backend.config.KiraComplaintProperties
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

data class ComplaintAdminSearchPage(val items: List<ComplaintRecord>, val nextCursor: String?)

data class ComplaintOwnerHistoryPage(val notices: List<ComplaintRecord>, val items: List<ComplaintRecord>, val nextCursor: String?)

data class ComplaintMutationAck(val id: UUID, val version: Long) {
    val etag: String get() = "\"complaint-$id-v$version\""
}

data class ComplaintBatchTarget(val id: UUID, val expectedVersion: Long)

data class ComplaintMetadataInput(
    val appVersion: String?,
    val osVersion: String,
    val manufacturer: String,
    val deviceModel: String,
)

data class ComplaintMutationResult(
    val status: Int,
    val location: String? = null,
    val etag: String? = null,
    val bodyJson: String? = null,
)

@Service
@Suppress("TooManyFunctions")
class ComplaintService(
    private val complaints: ComplaintRepository,
    private val installations: ComplaintInstallationRepository,
    private val idempotency: ComplaintIdempotencyRepository,
    private val cursors: ComplaintCursorCodec,
    private val audit: AuditService,
    private val properties: KiraComplaintProperties,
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
    fun adminDetail(id: UUID, dataScopeId: UUID): ComplaintRecord =
        complaints.findByIdInScope(id, dataScopeId)
            ?: throw ComplaintDomainException(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")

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
            operation = "ADMIN_EDIT_CONTENT",
            dataScopeId = dataScopeId,
            targetIds = listOf(id.toString()),
            precondition = precondition,
            payloadParts = listOf(type?.name, subject, body),
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_EDIT_CONTENT",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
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
                ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_CONTENT_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "version" to nextVersion),
                adminId,
            )
            ackResult(HttpStatus.OK.value(), id, nextVersion)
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
        if (status !in ComplaintTextRules.ADMIN_MUTABLE_STATUSES) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            operation = "ADMIN_CHANGE_STATUS",
            dataScopeId = dataScopeId,
            targetIds = listOf(id.toString()),
            precondition = precondition,
            payloadParts = listOf(status.name),
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_CHANGE_STATUS",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
            val existing = lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (existing.status == status) {
                throw ComplaintDomainException(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.updateStatus(id, dataScopeId, expectedVersion, status, now)
                ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_STATUS_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "status" to status.name, "version" to nextVersion),
                adminId,
            )
            ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun adminClose(
        adminId: UUID,
        id: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        expectedVersion: Long,
        reason: String,
    ): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            operation = "ADMIN_CLOSE",
            dataScopeId = dataScopeId,
            targetIds = listOf(id.toString()),
            precondition = precondition,
            payloadParts = listOf(reason),
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_CLOSE",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
            val existing = lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (existing.status == ComplaintStatus.CLOSED) {
                throw ComplaintDomainException(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.close(id, dataScopeId, expectedVersion, reason, adminId, now)
                ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            audit.record(
                AuditAction.COMPLAINT_CLOSED,
                AuditService.ENTITY_COMPLAINT,
                id.toString(),
                mapOf("dataScopeId" to dataScopeId.toString(), "version" to nextVersion),
                adminId,
            )
            ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun adminDelete(
        adminId: UUID,
        id: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        expectedVersion: Long,
    ): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.adminMutation(
            operation = "ADMIN_DELETE",
            dataScopeId = dataScopeId,
            targetIds = listOf(id.toString()),
            precondition = precondition,
            payloadParts = emptyList(),
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_DELETE",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
            lockModifiableComplaint(id, dataScopeId, expectedVersion)
            if (!complaints.deleteById(id, dataScopeId, expectedVersion)) {
                throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            }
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
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val sorted = targets.sortedBy { it.id.toString() }
        val fingerprint = ComplaintFingerprints.adminMutation(
            operation = "ADMIN_BATCH_STATUS",
            dataScopeId = dataScopeId,
            targetIds = sorted.map { it.id.toString() },
            precondition = null,
            payloadParts = listOf(status.name) + sorted.map { it.expectedVersion.toString() },
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_BATCH_STATUS",
            fingerprint = fingerprint,
            targetIds = sorted.map { it.id.toString() },
        ) {
            val locked = lockModifiableBatch(sorted, dataScopeId)
            locked.forEach { record ->
                if (record.status == status) {
                    throw ComplaintDomainException(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
                }
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val items = sorted.map { target ->
                val nextVersion = complaints.updateStatus(target.id, dataScopeId, target.expectedVersion, status, now)
                    ?: throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
                mapOf("id" to target.id.toString(), "version" to nextVersion)
            }
            audit.record(
                AuditAction.COMPLAINT_BATCH_UPDATED,
                AuditService.ENTITY_COMPLAINT,
                dataScopeId.toString(),
                mapOf("count" to items.size, "status" to status.name),
                adminId,
            )
            ComplaintMutationResult(
                status = HttpStatus.OK.value(),
                bodyJson = objectMapper.writeValueAsString(mapOf("items" to items)),
            )
        }
    }

    @Transactional
    fun adminBatchDelete(
        adminId: UUID,
        dataScopeId: UUID,
        idempotencyKey: UUID,
        targets: List<ComplaintBatchTarget>,
    ): ComplaintMutationResult {
        if (targets.isEmpty() || targets.size > MAX_BATCH_TARGETS) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
        val sorted = targets.sortedBy { it.id.toString() }
        val fingerprint = ComplaintFingerprints.adminMutation(
            operation = "ADMIN_BATCH_DELETE",
            dataScopeId = dataScopeId,
            targetIds = sorted.map { it.id.toString() },
            precondition = null,
            payloadParts = sorted.map { it.expectedVersion.toString() },
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.ADMIN,
            actorId = adminId,
            dataScopeId = dataScopeId,
            key = idempotencyKey,
            operation = "ADMIN_BATCH_DELETE",
            fingerprint = fingerprint,
            targetIds = sorted.map { it.id.toString() },
        ) {
            lockModifiableBatch(sorted, dataScopeId)
            val items = sorted.map { target ->
                if (!complaints.deleteById(target.id, dataScopeId, target.expectedVersion)) {
                    throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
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
            ComplaintMutationResult(
                status = HttpStatus.OK.value(),
                bodyJson = objectMapper.writeValueAsString(mapOf("items" to items)),
            )
        }
    }

    @Transactional(readOnly = true)
    fun ownerHistory(installation: AuthenticatedInstallation, limit: Int, cursor: String?): ComplaintOwnerHistoryPage {
        val filterHash = "owner-history:$limit"
        val decoded = cursor?.let { cursors.decode(it, installation.dataScopeId, installation.installationId, filterHash) }
        val notices = if (cursor == null) complaints.listNotices(installation.dataScopeId, MAX_NOTICES) else emptyList()
        val rows = complaints.listByOwner(installation.installationId, installation.dataScopeId, limit, decoded?.updatedAt, decoded?.id)
        val hasMore = rows.size > limit
        val pageItems = if (hasMore) rows.take(limit) else rows
        val nextCursor = if (hasMore && pageItems.isNotEmpty()) {
            val last = pageItems.last()
            cursors.encode(last.updatedAt, last.id, installation.dataScopeId, installation.installationId, filterHash)
        } else {
            null
        }
        return ComplaintOwnerHistoryPage(notices, pageItems, nextCursor)
    }

    @Transactional(readOnly = true)
    fun ownerDetail(installation: AuthenticatedInstallation, id: UUID): ComplaintRecord {
        val record = complaints.findByIdInScope(id, installation.dataScopeId)
            ?: throw ComplaintDomainException(HttpStatus.NOT_FOUND, "NOT_FOUND")
        if (record.kind == ComplaintKind.NOTICE || record.ownerReference == installation.installationId) {
            return record
        }
        throw ComplaintDomainException(HttpStatus.NOT_FOUND, "NOT_FOUND")
    }

    @Transactional
    fun ownerCreateReport(
        installation: AuthenticatedInstallation,
        idempotencyKey: UUID,
        clientId: UUID,
        type: ComplaintType,
        subject: String,
        body: String,
        metadata: ComplaintMetadataInput,
    ): ComplaintMutationResult {
        val fingerprint = ComplaintFingerprints.ownerCreate(
            dataScopeId = installation.dataScopeId,
            clientId = clientId,
            type = type,
            subject = subject,
            body = body,
            appVersion = metadata.appVersion,
            osVersion = metadata.osVersion,
            manufacturer = metadata.manufacturer,
            deviceModel = metadata.deviceModel,
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.INSTALLATION,
            actorId = installation.installationId,
            dataScopeId = installation.dataScopeId,
            key = idempotencyKey,
            operation = "OWNER_CREATE",
            fingerprint = fingerprint,
            targetIds = listOf(clientId.toString()),
        ) {
            ensureOwnerActiveAndCapacity(installation, clientId)
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val record = ComplaintRecord(
                id = clientId,
                dataScopeId = installation.dataScopeId,
                kind = ComplaintKind.REPORT,
                status = ComplaintStatus.OPEN,
                ownership = ComplaintOwnership.INSTALLATION,
                ownerReference = installation.installationId,
                content = ComplaintContent(type, subject, body, noticeKey = null, replyToId = null),
                device = ComplaintDeviceMetadata(
                    appVersion = metadata.appVersion,
                    platform = installation.platform,
                    osVersion = metadata.osVersion,
                    manufacturer = metadata.manufacturer,
                    deviceModel = metadata.deviceModel,
                ),
                closure = null,
                version = 1L,
                createdAt = now,
                updatedAt = now,
            )
            if (!complaints.insert(record)) fail(HttpStatus.CONFLICT, "COMPLAINT_RESOURCE_ID_REUSED")
            ackResult(HttpStatus.CREATED.value(), clientId, 1L, location = "/api/v1/complaints/$clientId")
        }
    }

    @Transactional
    fun ownerCreateReply(
        installation: AuthenticatedInstallation,
        idempotencyKey: UUID,
        parentId: UUID,
        clientId: UUID,
        body: String,
        metadata: ComplaintMetadataInput,
    ): ComplaintMutationResult {
        if (parentId == clientId) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val fingerprint = ComplaintFingerprints.ownerReply(
            dataScopeId = installation.dataScopeId,
            parentId = parentId,
            clientId = clientId,
            body = body,
            appVersion = metadata.appVersion,
            osVersion = metadata.osVersion,
            manufacturer = metadata.manufacturer,
            deviceModel = metadata.deviceModel,
        )
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.INSTALLATION,
            actorId = installation.installationId,
            dataScopeId = installation.dataScopeId,
            key = idempotencyKey,
            operation = "OWNER_REPLY",
            fingerprint = fingerprint,
            targetIds = listOf(parentId.toString(), clientId.toString()),
        ) {
            ensureOwnerActiveAndCapacity(installation, clientId)
            val parent = complaints.findByIdInScope(parentId, installation.dataScopeId)
                ?.takeIf { it.kind == ComplaintKind.NOTICE || it.ownerReference == installation.installationId }
                ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_PARENT_NOT_FOUND")
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val isNoticeParent = parent.kind == ComplaintKind.NOTICE
            val record = ComplaintRecord(
                id = clientId,
                dataScopeId = installation.dataScopeId,
                kind = ComplaintKind.REPLY,
                status = ComplaintStatus.OPEN,
                ownership = ComplaintOwnership.INSTALLATION,
                ownerReference = installation.installationId,
                content = ComplaintContent(
                    type = if (isNoticeParent) ComplaintType.CUSTOM else requireNotNull(parent.content.type),
                    subject = if (isNoticeParent) null else parent.content.subject,
                    body = body,
                    noticeKey = if (isNoticeParent) parent.content.noticeKey else null,
                    replyToId = parentId,
                ),
                device = ComplaintDeviceMetadata(
                    appVersion = metadata.appVersion,
                    platform = installation.platform,
                    osVersion = metadata.osVersion,
                    manufacturer = metadata.manufacturer,
                    deviceModel = metadata.deviceModel,
                ),
                closure = null,
                version = 1L,
                createdAt = now,
                updatedAt = now,
            )
            if (!complaints.insert(record)) fail(HttpStatus.CONFLICT, "COMPLAINT_RESOURCE_ID_REUSED")
            ackResult(HttpStatus.CREATED.value(), clientId, 1L, location = "/api/v1/complaints/$clientId")
        }
    }

    @Transactional
    fun ownerEditContent(
        installation: AuthenticatedInstallation,
        idempotencyKey: UUID,
        id: UUID,
        expectedVersion: Long,
        subject: String?,
        body: String,
    ): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.ownerEdit(installation.dataScopeId, id, subject, body, precondition)
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.INSTALLATION,
            actorId = installation.installationId,
            dataScopeId = installation.dataScopeId,
            key = idempotencyKey,
            operation = "OWNER_EDIT",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
            val existing = lockOwnedComplaint(installation, id, expectedVersion)
            if (existing.status == ComplaintStatus.CLOSED) fail(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
            val isNoticeReply = existing.kind == ComplaintKind.REPLY && existing.content.noticeKey != null
            val effectiveSubject = if (isNoticeReply) {
                if (subject != null) fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
                null
            } else {
                subject ?: fail(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
            }
            if (existing.content.subject == effectiveSubject && existing.content.body == body) {
                fail(HttpStatus.CONFLICT, "COMPLAINT_NO_CHANGE")
            }
            val now = ComplaintTextRules.truncateMicros(clock.instant())
            val nextVersion = complaints.updateContent(
                id,
                installation.dataScopeId,
                expectedVersion,
                requireNotNull(existing.content.type),
                effectiveSubject,
                body,
                now,
            ) ?: fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun ownerDelete(
        installation: AuthenticatedInstallation,
        idempotencyKey: UUID,
        id: UUID,
        expectedVersion: Long,
    ): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.ownerDelete(installation.dataScopeId, id, precondition)
        return executeIdempotent(
            actorKind = ComplaintIdempotencyActorKind.INSTALLATION,
            actorId = installation.installationId,
            dataScopeId = installation.dataScopeId,
            key = idempotencyKey,
            operation = "OWNER_DELETE",
            fingerprint = fingerprint,
            targetIds = listOf(id.toString()),
        ) {
            lockOwnedComplaint(installation, id, expectedVersion)
            if (!complaints.deleteById(id, installation.dataScopeId, expectedVersion)) {
                fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
            }
            ComplaintMutationResult(status = HttpStatus.NO_CONTENT.value())
        }
    }

    @Transactional(readOnly = true)
    fun ownerOperationStatus(
        installation: AuthenticatedInstallation,
        operation: String,
        key: UUID,
        targetIds: List<String>,
        fingerprint: String,
    ): ComplaintIdempotencyRecord {
        val record = idempotency.find(
            ComplaintIdempotencyActorKind.INSTALLATION,
            installation.installationId,
            installation.dataScopeId,
            key,
        ) ?: throw ComplaintDomainException(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND")
        val targetJson = objectMapper.writeValueAsString(targetIds)
        if (record.operation != operation || record.fingerprint != fingerprint || record.targetIdsJson != targetJson) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
        }
        return record
    }

    private fun executeIdempotent(
        actorKind: ComplaintIdempotencyActorKind,
        actorId: UUID,
        dataScopeId: UUID,
        key: UUID,
        operation: String,
        fingerprint: String,
        targetIds: List<String>,
        action: () -> ComplaintMutationResult,
    ): ComplaintMutationResult {
        val targetJson = objectMapper.writeValueAsString(targetIds)
        val existing = idempotency.find(actorKind, actorId, dataScopeId, key)
        if (existing != null) {
            if (existing.operation != operation || existing.fingerprint != fingerprint || existing.targetIdsJson != targetJson) {
                throw ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
            }
            if (existing.result.outcome == ComplaintIdempotencyOutcome.REJECTED) {
                fail(HttpStatus.valueOf(existing.result.originalStatus), existing.result.problemCode ?: "VALIDATION_FAILED")
            }
            return ComplaintMutationResult(
                status = existing.result.originalStatus,
                location = existing.result.responseLocation,
                etag = existing.result.responseEtag,
                bodyJson = existing.result.responseBody,
            )
        }
        val result = action()
        val now = ComplaintTextRules.truncateMicros(clock.instant())
        val record = ComplaintIdempotencyRecord(
            actorKind = actorKind,
            actorId = actorId,
            dataScopeId = dataScopeId,
            idempotencyKey = key,
            operation = operation,
            fingerprint = fingerprint,
            targetIdsJson = targetJson,
            result = ComplaintIdempotencyOutcomeRecord(
                outcome = ComplaintIdempotencyOutcome.APPLIED,
                originalStatus = result.status,
                problemCode = null,
                responseLocation = result.location,
                responseEtag = result.etag,
                responseBody = result.bodyJson,
            ),
            createdAt = now,
            expiresAt = now.plus(properties.idempotencyTtl),
        )
        if (!idempotency.insert(record)) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS", retryAfterSeconds = 1L)
        }
        return result
    }

    private fun lockModifiableComplaint(id: UUID, dataScopeId: UUID, expectedVersion: Long): ComplaintRecord {
        val record = complaints.findByIdInScope(id, dataScopeId, lock = true)
            ?: throw ComplaintDomainException(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")
        validateModifiableRecord(record, expectedVersion)
        return record
    }

    private fun lockModifiableBatch(targets: List<ComplaintBatchTarget>, dataScopeId: UUID): List<ComplaintRecord> {
        val locked = complaints.findByIdsInScopeForUpdate(targets.map { it.id }, dataScopeId).associateBy { it.id }
        return targets.map { target ->
            val record = locked[target.id] ?: throw ComplaintDomainException(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")
            validateModifiableRecord(record, target.expectedVersion)
            record
        }
    }

    private fun validateModifiableRecord(record: ComplaintRecord, expectedVersion: Long) {
        if (record.kind == ComplaintKind.NOTICE || record.ownership != ComplaintOwnership.INSTALLATION) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
        }
        val ownerId = record.ownerReference
        if (ownerId != null) {
            val owner = installations.findById(ownerId)
            if (owner != null && owner.status == InstallationStatus.DELETION_PENDING) {
                throw ComplaintDomainException(HttpStatus.CONFLICT, "COMPLAINT_DELETION_PENDING")
            }
        }
        if (record.version != expectedVersion) {
            throw ComplaintDomainException(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
        }
    }

    private fun ensureOwnerActiveAndCapacity(installation: AuthenticatedInstallation, clientId: UUID) {
        ensureOwnerActive(installation.installationId)
        if (complaints.findById(clientId) != null) fail(HttpStatus.CONFLICT, "COMPLAINT_RESOURCE_ID_REUSED")
        if (complaints.countByOwner(installation.installationId, installation.dataScopeId) >= properties.maxComplaintsPerInstallation) {
            fail(HttpStatus.CONFLICT, "COMPLAINT_CAPACITY_REACHED")
        }
    }

    private fun lockOwnedComplaint(installation: AuthenticatedInstallation, id: UUID, expectedVersion: Long): ComplaintRecord {
        ensureOwnerActive(installation.installationId)
        val existing = complaints.findByIdInScope(id, installation.dataScopeId, lock = true)
            ?.takeIf { it.ownerReference == installation.installationId }
            ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND")
        if (existing.version != expectedVersion) fail(HttpStatus.PRECONDITION_FAILED, "PRECONDITION_FAILED")
        return existing
    }

    private fun ensureOwnerActive(installationId: UUID) {
        val owner = installations.findById(installationId) ?: fail(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED")
        if (owner.status == InstallationStatus.DELETION_PENDING) fail(HttpStatus.CONFLICT, "COMPLAINT_DELETION_PENDING")
        if (owner.status != InstallationStatus.ACTIVE) fail(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED")
    }

    private fun fail(status: HttpStatus, code: String): Nothing = throw ComplaintDomainException(status, code)

    private fun ackResult(status: Int, id: UUID, version: Long, location: String? = null): ComplaintMutationResult {
        val ack = ComplaintMutationAck(id, version)
        val body = """{"id":"${ack.id}","version":${ack.version}}"""
        return ComplaintMutationResult(status = status, location = location, etag = ack.etag, bodyJson = body)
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

    companion object {
        const val MAX_BATCH_TARGETS = 50
        const val MAX_NOTICES = 16
    }
}
