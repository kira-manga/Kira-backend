package me.manga.kira.backend.user

import me.manga.kira.backend.audit.application.AuditService
import me.manga.kira.backend.audit.domain.AuditRepository
import me.manga.kira.backend.security.CurrentUser
import me.manga.kira.backend.user.application.PasswordPolicy
import me.manga.kira.backend.user.application.UserAdminService
import me.manga.kira.backend.user.application.UserService
import me.manga.kira.backend.user.domain.Role
import me.manga.kira.backend.user.domain.SecurityStateRepository
import me.manga.kira.backend.user.domain.User
import me.manga.kira.backend.user.domain.UserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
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

class UserPasswordTransactionBoundaryTest {
    private val users = mock(UserRepository::class.java)
    private val securityState = mock(SecurityStateRepository::class.java)
    private val encoder = mock(PasswordEncoder::class.java)
    private val auditRepository = mock(AuditRepository::class.java)
    private val audit = AuditService(auditRepository, CurrentUser(), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
    private val transactions = TransactionTemplate(FixtureTransactions())
    private val userService = UserService(users, encoder, PasswordPolicy(), transactions)
    private val adminService = UserAdminService(
        users,
        securityState,
        userService,
        PasswordPolicy(),
        encoder,
        CurrentUser(),
        audit,
        transactions,
    )

    @Test
    fun `UserService createUser encodes password outside transaction and persists inside`() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val created = sampleUser("reader@example.com", Role.USER)
        `when`(users.existsByEmail("reader@example.com")).thenReturn(false)
        doAnswer {
            events += "encode" to TransactionSynchronizationManager.isActualTransactionActive()
            "encoded-hash"
        }.`when`(encoder).encode(VALID_PASSWORD)
        doAnswer {
            events += "create" to TransactionSynchronizationManager.isActualTransactionActive()
            created
        }.`when`(users).create("reader@example.com", "encoded-hash", Role.USER)

        val result = userService.createUser("  Reader@Example.com ", VALID_PASSWORD, Role.USER)

        assertEquals(created, result)
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
        assertEquals(listOf("encode" to false, "create" to true), events)
    }

    @Test
    fun `UserAdminService createUser encodes password outside transaction and persists with audit inside`() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val created = sampleUser("admin2@example.com", Role.ADMIN)
        `when`(users.existsByEmail("admin2@example.com")).thenReturn(false)
        doAnswer {
            events += "encode" to TransactionSynchronizationManager.isActualTransactionActive()
            "encoded-hash"
        }.`when`(encoder).encode(VALID_PASSWORD)
        doAnswer {
            events += "create" to TransactionSynchronizationManager.isActualTransactionActive()
            created
        }.`when`(users).create("admin2@example.com", "encoded-hash", Role.ADMIN)

        val result = adminService.createUser("admin2@example.com", VALID_PASSWORD, Role.ADMIN)

        assertEquals(created, result)
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
        assertEquals(listOf("encode" to false, "create" to true), events)
    }

    @Test
    fun `UserAdminService resetPassword encodes password outside transaction and updates inside`() {
        val events = mutableListOf<Pair<String, Boolean>>()
        val target = sampleUser("member@example.com", Role.USER)
        doAnswer {
            events += "findById" to TransactionSynchronizationManager.isActualTransactionActive()
            target
        }.`when`(users).findById(target.id)
        doAnswer {
            events += "encode" to TransactionSynchronizationManager.isActualTransactionActive()
            "new-encoded-hash"
        }.`when`(encoder).encode(VALID_PASSWORD)
        doAnswer {
            events += "updatePasswordHash" to TransactionSynchronizationManager.isActualTransactionActive()
            Unit
        }.`when`(users).updatePasswordHash(target.id, "new-encoded-hash")

        adminService.resetPassword(target.id, VALID_PASSWORD)

        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
        assertEquals(listOf("findById" to false, "encode" to false, "updatePasswordHash" to true), events)
    }

    private fun sampleUser(email: String, role: Role) = User(
        id = UUID.randomUUID(),
        email = email,
        passwordHash = "old-hash",
        role = role,
        enabled = true,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        credentialVersion = 1L,
    )

    private class FixtureTransactions : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()
        override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit
        override fun doCommit(status: DefaultTransactionStatus) = Unit
        override fun doRollback(status: DefaultTransactionStatus) = Unit
    }

    private companion object {
        const val VALID_PASSWORD = "Correct-Horse-Battery-Staple-99!"
    }
}
