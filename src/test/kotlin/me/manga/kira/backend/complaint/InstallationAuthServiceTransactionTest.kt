package me.manga.kira.backend.complaint

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.complaint.application.AuthenticatedInstallation
import me.manga.kira.backend.complaint.application.ComplaintCursorCodec
import me.manga.kira.backend.complaint.application.ComplaintIdempotencyExecutor
import me.manga.kira.backend.complaint.application.ComplaintMetadataInput
import me.manga.kira.backend.complaint.application.ComplaintService
import me.manga.kira.backend.complaint.application.InstallationAuthService
import me.manga.kira.backend.complaint.domain.ComplaintAdminSearchCriteria
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRecord
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.complaint.domain.ComplaintInstallation
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.ComplaintRecord
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.ComplaintStatsSnapshot
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.complaint.domain.InstallationStatus
import me.manga.kira.backend.config.KiraComplaintProperties
import me.manga.kira.backend.config.KiraSecurityProperties
import me.manga.kira.backend.security.AuthLoginAttempt
import me.manga.kira.backend.security.AuthThrottle
import me.manga.kira.backend.security.JwtKeyProvider
import me.manga.kira.backend.support.JwtTestSupport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class InstallationAuthServiceTransactionTest {
    private val securityProperties = KiraSecurityProperties(jwtSecret = JwtTestSupport.TEST_JWT_SECRET_BASE64)
    private val keyProvider = JwtKeyProvider(securityProperties)
    private val complaintProperties = KiraComplaintProperties()
    private val clock = Clock.fixed(Instant.parse("2026-09-20T12:00:00Z"), ZoneOffset.UTC)
    private val scopeId = UUID.fromString(KiraComplaintProperties.LIVE_SCOPE_ID)

    @Test
    fun `secret exceeding 72 chars is rejected with VALIDATION_FAILED while 72 chars is accepted`() {
        val installations = InMemoryInstallationRepo()
        val complaints = mock(ComplaintRepository::class.java)
        val idempotency = InMemoryIdempotencyRepo()
        val encoder = mock(PasswordEncoder::class.java)
        val service = InstallationAuthService(
            keyProvider,
            securityProperties,
            complaintProperties,
            installations,
            complaints,
            idempotency,
            encoder,
            noopThrottle(),
            clock,
            TransactionTemplate(FixtureTransactions()),
        )

        val ex = assertThrows<ComplaintDomainException> {
            service.enroll(UUID.randomUUID(), "s".repeat(73), ComplaintPlatform.ANDROID, scopeId, "192.0.2.1")
        }
        assertEquals(HttpStatus.BAD_REQUEST, ex.status)
        assertEquals("VALIDATION_FAILED", ex.code)

        `when`(encoder.encode("s".repeat(72))).thenReturn("{bcrypt}hash-72")
        val session = service.enroll(UUID.randomUUID(), "s".repeat(72), ComplaintPlatform.ANDROID, scopeId, "192.0.2.1")
        assertEquals(1L, session.credentialVersion)
    }

    @Test
    fun `deleteAll verifies credentials and completes throttle outside DB transaction then re-verifies under row lock`() {
        val installationId = UUID.randomUUID()
        val secret = "s".repeat(43)
        val record = activeInstallation(installationId)
        val events = mutableListOf<Pair<String, Boolean>>()
        val installations = object : ComplaintInstallationRepository {
            override fun findById(installationId: UUID, lock: Boolean): ComplaintInstallation {
                events += "findById:$lock" to TransactionSynchronizationManager.isActualTransactionActive()
                return record
            }

            override fun insert(installation: ComplaintInstallation): Boolean = true

            override fun markDeleted(installationId: UUID, now: Instant): Boolean {
                events += "markDeleted" to TransactionSynchronizationManager.isActualTransactionActive()
                return true
            }
        }
        val complaints = mock(ComplaintRepository::class.java)
        val idempotency = mock(ComplaintIdempotencyRepository::class.java)
        val encoder = mock(PasswordEncoder::class.java)
        val throttle = object : AuthThrottle {
            override fun beginLoginAttempt(normalizedEmail: String, clientIp: String): AuthLoginAttempt {
                events += "beginLoginAttempt" to TransactionSynchronizationManager.isActualTransactionActive()
                return AuthLoginAttempt { success ->
                    events += "complete:$success" to TransactionSynchronizationManager.isActualTransactionActive()
                }
            }

            override fun checkRegistrationAllowed(clientIp: String) = Unit
        }
        doAnswer {
            events += "matches" to TransactionSynchronizationManager.isActualTransactionActive()
            true
        }.`when`(encoder).matches(secret, record.secretHash)
        doAnswer {
            events += "deleteComplaints" to TransactionSynchronizationManager.isActualTransactionActive()
            0
        }.`when`(complaints).deleteAllByOwner(installationId, scopeId)
        doAnswer {
            events += "deleteIdempotency" to TransactionSynchronizationManager.isActualTransactionActive()
            0
        }.`when`(idempotency).deleteAllForActor(ComplaintIdempotencyActorKind.INSTALLATION, installationId, scopeId)

        val service = InstallationAuthService(
            keyProvider,
            securityProperties,
            complaintProperties,
            installations,
            complaints,
            idempotency,
            encoder,
            throttle,
            clock,
            TransactionTemplate(FixtureTransactions()),
        )
        service.deleteAll(installationId, secret, 1L, scopeId, "192.0.2.1")

        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
        assertEquals(
            listOf(
                "beginLoginAttempt" to false,
                "findById:false" to false,
                "matches" to false,
                "complete:true" to false,
                "findById:true" to true,
                "deleteComplaints" to true,
                "deleteIdempotency" to true,
                "markDeleted" to true,
            ),
            events,
        )
    }

    @Test
    fun `deleteAll aborts inside lock if credentialVersion secretHash or status changed concurrently`() {
        val installationId = UUID.randomUUID()
        val secret = "s".repeat(43)
        val snapshot = activeInstallation(installationId)
        val cases = listOf(
            Triple(snapshot.copy(secretHash = "{bcrypt}rotated-hash"), HttpStatus.UNAUTHORIZED, "INSTALLATION_CREDENTIAL_REJECTED"),
            Triple(snapshot.copy(credentialVersion = 2L), HttpStatus.UNAUTHORIZED, "INSTALLATION_CREDENTIAL_REJECTED"),
            Triple(snapshot.copy(status = InstallationStatus.DELETED), HttpStatus.GONE, "INSTALLATION_DELETED"),
        )
        cases.forEach { (lockedState, expectedStatus, expectedCode) ->
            val installations = mock(ComplaintInstallationRepository::class.java)
            val complaints = mock(ComplaintRepository::class.java)
            val idempotency = mock(ComplaintIdempotencyRepository::class.java)
            val encoder = mock(PasswordEncoder::class.java)
            `when`(installations.findById(installationId, false)).thenReturn(snapshot)
            `when`(installations.findById(installationId, true)).thenReturn(lockedState)
            `when`(encoder.matches(secret, snapshot.secretHash)).thenReturn(true)

            val service = InstallationAuthService(
                keyProvider,
                securityProperties,
                complaintProperties,
                installations,
                complaints,
                idempotency,
                encoder,
                noopThrottle(),
                clock,
                TransactionTemplate(FixtureTransactions()),
            )
            val error = assertThrows<ComplaintDomainException> {
                service.deleteAll(installationId, secret, 1L, scopeId, "192.0.2.1")
            }
            assertEquals(expectedStatus, error.status)
            assertEquals(expectedCode, error.code)
            verify(complaints, never()).deleteAllByOwner(installationId, scopeId)
            verify(installations, never()).markDeleted(installationId, clock.instant())
        }
    }

    @Test
    fun `ComplaintService write operations acquire FOR UPDATE lock on installation row`() {
        val installationId = UUID.randomUUID()
        val reportId = UUID.randomUUID()
        val replyId = UUID.randomUUID()
        val auth = AuthenticatedInstallation(installationId, scopeId, 1L, ComplaintPlatform.ANDROID)
        val installations = mock(ComplaintInstallationRepository::class.java)
        val complaints = InMemoryComplaintRepo()
        val idempotency = InMemoryIdempotencyRepo()
        val objectMapper = ObjectMapper()
        val service = ComplaintService(
            complaints,
            installations,
            idempotency,
            ComplaintIdempotencyExecutor(idempotency, complaintProperties, objectMapper, clock),
            ComplaintCursorCodec(keyProvider, complaintProperties, objectMapper, clock),
            complaintProperties,
            objectMapper,
            clock,
        )
        `when`(installations.findById(installationId, true)).thenReturn(activeInstallation(installationId))

        val meta = ComplaintMetadataInput("2.4.1", "15", "OEM", "Phone")
        service.ownerCreateReport(auth, UUID.randomUUID(), reportId, ComplaintType.TECHNICAL, "Sub", "Body", meta)
        service.ownerCreateReply(auth, UUID.randomUUID(), reportId, replyId, "Reply body", meta)
        service.ownerEditContent(auth, UUID.randomUUID(), reportId, 1L, "New", "Body2")
        service.ownerDelete(auth, UUID.randomUUID(), reportId, 2L)

        verify(installations, never()).findById(installationId, false)
        verify(installations, times(4)).findById(installationId, true)
    }

    private fun activeInstallation(installationId: UUID) = ComplaintInstallation(
        installationId = installationId,
        dataScopeId = scopeId,
        platform = ComplaintPlatform.ANDROID,
        secretHash = "{bcrypt}original-hash",
        credentialVersion = 1L,
        status = InstallationStatus.ACTIVE,
        createdAt = clock.instant(),
        updatedAt = clock.instant(),
        deletedAt = null,
    )

    private fun noopThrottle() = object : AuthThrottle {
        override fun beginLoginAttempt(normalizedEmail: String, clientIp: String) = AuthLoginAttempt {}

        override fun checkRegistrationAllowed(clientIp: String) = Unit
    }

    private class InMemoryInstallationRepo : ComplaintInstallationRepository {
        private val rows = mutableMapOf<UUID, ComplaintInstallation>()

        override fun findById(installationId: UUID, lock: Boolean): ComplaintInstallation? = rows[installationId]

        override fun insert(installation: ComplaintInstallation): Boolean = rows.putIfAbsent(installation.installationId, installation) == null

        override fun markDeleted(installationId: UUID, now: Instant): Boolean {
            val current = rows[installationId] ?: return false
            rows[installationId] = current.copy(status = InstallationStatus.DELETED, deletedAt = now, updatedAt = now)
            return true
        }
    }

    private class InMemoryIdempotencyRepo : ComplaintIdempotencyRepository {
        private val rows = mutableMapOf<String, ComplaintIdempotencyRecord>()

        override fun find(actorKind: ComplaintIdempotencyActorKind, actorId: UUID, dataScopeId: UUID, key: UUID, now: Instant): ComplaintIdempotencyRecord? =
            rows["$actorKind:$actorId:$dataScopeId:$key"]?.takeIf { it.expiresAt.isAfter(now) }

        override fun insert(record: ComplaintIdempotencyRecord, now: Instant): Boolean {
            val id = "${record.actorKind}:${record.actorId}:${record.dataScopeId}:${record.idempotencyKey}"
            val current = rows[id]
            if (current != null && current.expiresAt.isAfter(now)) return false
            rows[id] = record
            return true
        }

        override fun deleteAllForActor(actorKind: ComplaintIdempotencyActorKind, actorId: UUID, dataScopeId: UUID): Int = 0

        override fun deleteExpired(now: Instant, batchSize: Int): Int = 0
    }

    private class InMemoryComplaintRepo : ComplaintRepository {
        private val rows = mutableMapOf<UUID, ComplaintRecord>()

        override fun findByIdInScope(id: UUID, dataScopeId: UUID, lock: Boolean): ComplaintRecord? = rows[id]?.takeIf { it.dataScopeId == dataScopeId }

        override fun findById(id: UUID): ComplaintRecord? = rows[id]

        override fun findByIdsInScopeForUpdate(ids: List<UUID>, dataScopeId: UUID): List<ComplaintRecord> =
            ids.mapNotNull { findByIdInScope(it, dataScopeId, lock = true) }

        override fun searchAdmin(criteria: ComplaintAdminSearchCriteria, cursorUpdatedAt: Instant?, cursorId: UUID?): List<ComplaintRecord> = emptyList()

        override fun computeStats(dataScopeId: UUID): ComplaintStatsSnapshot = error("unused")

        override fun listNotices(dataScopeId: UUID, limit: Int): List<ComplaintRecord> = emptyList()

        override fun listByOwner(ownerId: UUID, dataScopeId: UUID, limit: Int, cursorUpdatedAt: Instant?, cursorId: UUID?): List<ComplaintRecord> = emptyList()

        override fun countByOwner(ownerId: UUID, dataScopeId: UUID): Long =
            rows.values.count { it.ownerReference == ownerId && it.dataScopeId == dataScopeId }.toLong()

        override fun insert(record: ComplaintRecord): Boolean = rows.putIfAbsent(record.id, record) == null

        override fun updateContent(
            id: UUID,
            dataScopeId: UUID,
            expectedVersion: Long,
            type: ComplaintType,
            subject: String?,
            body: String,
            now: Instant,
        ): Long? {
            val current = rows[id]?.takeIf { it.dataScopeId == dataScopeId && it.version == expectedVersion } ?: return null
            val next = current.version + 1L
            rows[id] = current.copy(
                content = current.content.copy(type = type, subject = subject, body = body),
                version = next,
                updatedAt = if (current.updatedAt.isAfter(now)) current.updatedAt else now,
            )
            return next
        }

        override fun updateStatus(id: UUID, dataScopeId: UUID, expectedVersion: Long, status: ComplaintStatus, now: Instant): Long? = null

        override fun close(id: UUID, dataScopeId: UUID, expectedVersion: Long, reason: String, actorId: UUID, now: Instant): Long? = null

        override fun deleteById(id: UUID, dataScopeId: UUID, expectedVersion: Long): Boolean {
            val current = rows[id]?.takeIf { it.dataScopeId == dataScopeId && it.version == expectedVersion } ?: return false
            rows.remove(current.id)
            return true
        }

        override fun deleteAllByOwner(ownerId: UUID, dataScopeId: UUID): Int = 0
    }

    private class FixtureTransactions : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()

        override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit

        override fun doCommit(status: DefaultTransactionStatus) = Unit

        override fun doRollback(status: DefaultTransactionStatus) = Unit
    }
}
