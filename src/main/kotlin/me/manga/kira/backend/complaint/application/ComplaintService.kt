package me.manga.kira.backend.complaint.application

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.complaint.domain.ComplaintContent
import me.manga.kira.backend.complaint.domain.ComplaintDeviceMetadata
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintFingerprints
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintKind
import me.manga.kira.backend.complaint.domain.ComplaintOwnership
import me.manga.kira.backend.complaint.domain.ComplaintRecord
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.complaint.domain.InstallationStatus
import me.manga.kira.backend.config.KiraComplaintProperties
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

data class ComplaintOwnerHistoryPage(val notices: List<ComplaintRecord>, val items: List<ComplaintRecord>, val nextCursor: String?)

data class ComplaintMetadataInput(val appVersion: String?, val osVersion: String, val manufacturer: String, val deviceModel: String)

@Service
class ComplaintService(
    private val complaints: ComplaintRepository,
    private val installations: ComplaintInstallationRepository,
    private val idempotency: ComplaintIdempotencyRepository,
    private val executor: ComplaintIdempotencyExecutor,
    private val cursors: ComplaintCursorCodec,
    private val properties: KiraComplaintProperties,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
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
        val record = complaints.findByIdInScope(id, installation.dataScopeId) ?: fail(HttpStatus.NOT_FOUND, "NOT_FOUND")
        if (record.kind == ComplaintKind.NOTICE || record.ownerReference == installation.installationId) {
            return record
        }
        fail(HttpStatus.NOT_FOUND, "NOT_FOUND")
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
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.INSTALLATION,
            installation.installationId,
            installation.dataScopeId,
            idempotencyKey,
            "OWNER_CREATE",
            fingerprint,
            listOf(clientId.toString()),
        )
        return executor.execute(context) {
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
            executor.ackResult(HttpStatus.CREATED.value(), clientId, 1L, location = "/api/v1/complaints/$clientId")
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
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.INSTALLATION,
            installation.installationId,
            installation.dataScopeId,
            idempotencyKey,
            "OWNER_REPLY",
            fingerprint,
            listOf(parentId.toString(), clientId.toString()),
        )
        return executor.execute(context) {
            ensureOwnerActiveAndCapacity(installation, clientId)
            val parent = complaints.findByIdInScope(parentId, installation.dataScopeId, lock = true)
                ?.takeIf { it.kind == ComplaintKind.NOTICE || it.ownerReference == installation.installationId }
                ?: fail(HttpStatus.NOT_FOUND, "COMPLAINT_PARENT_NOT_FOUND")
            if (parent.kind == ComplaintKind.REPLY || parent.status == ComplaintStatus.CLOSED) {
                fail(HttpStatus.CONFLICT, "COMPLAINT_INVALID_TRANSITION")
            }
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
            executor.ackResult(HttpStatus.CREATED.value(), clientId, 1L, location = "/api/v1/complaints/$clientId")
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
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.INSTALLATION,
            installation.installationId,
            installation.dataScopeId,
            idempotencyKey,
            "OWNER_EDIT",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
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
            executor.ackResult(HttpStatus.OK.value(), id, nextVersion)
        }
    }

    @Transactional
    fun ownerDelete(installation: AuthenticatedInstallation, idempotencyKey: UUID, id: UUID, expectedVersion: Long): ComplaintMutationResult {
        val precondition = "\"complaint-$id-v$expectedVersion\""
        val fingerprint = ComplaintFingerprints.ownerDelete(installation.dataScopeId, id, precondition)
        val context = IdempotencyContext(
            ComplaintIdempotencyActorKind.INSTALLATION,
            installation.installationId,
            installation.dataScopeId,
            idempotencyKey,
            "OWNER_DELETE",
            fingerprint,
            listOf(id.toString()),
        )
        return executor.execute(context) {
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
        val now = ComplaintTextRules.truncateMicros(clock.instant())
        val record = idempotency.find(ComplaintIdempotencyActorKind.INSTALLATION, installation.installationId, installation.dataScopeId, key, now)
            ?: fail(HttpStatus.NOT_FOUND, "OPERATION_NOT_FOUND")
        val targetJson = objectMapper.writeValueAsString(targetIds)
        if (record.operation != operation || record.fingerprint != fingerprint || record.targetIdsJson != targetJson) {
            fail(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED")
        }
        return record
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
        val owner = installations.findById(installationId, lock = true) ?: fail(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED")
        if (owner.status == InstallationStatus.DELETION_PENDING) fail(HttpStatus.CONFLICT, "COMPLAINT_DELETION_PENDING")
        if (owner.status != InstallationStatus.ACTIVE) fail(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED")
    }

    private fun fail(status: HttpStatus, code: String): Nothing = throw ComplaintDomainException(status, code)

    companion object {
        const val MAX_NOTICES = 16
    }
}
