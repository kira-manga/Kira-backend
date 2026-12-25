package me.manga.kira.backend.user.application

import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.user.domain.DuplicateEmailException
import me.manga.kira.backend.user.domain.Role
import me.manga.kira.backend.user.domain.User
import me.manga.kira.backend.user.domain.UserRepository
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * Shared user operations used by [AuthService], [me.manga.kira.backend.user.application.UserAdminService],
 * and the admin seeder: email normalization, password policy + hashing, duplicate check, creation.
 * Keeps that logic in one place so registration and admin-creation behave identically (PLAN §4.2/§4.4).
 */
@Service
class UserService(
    private val users: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val passwordPolicy: PasswordPolicy,
    private val transactions: TransactionTemplate? = null,
) {
    /**
     * Email is trim+lowercased, then bounded to 320 Unicode code points before store and matching
     * (PLAN §4.2/§5). Count after lowercase expansion; a supplementary character counts once.
     * Password is NOT normalized.
     */
    fun normalizeEmail(email: String): String {
        val normalized = email.trim().lowercase()
        if (normalized.codePointCount(0, normalized.length) > MAX_EMAIL_CODE_POINTS) {
            throw BadRequestException(
                "Email must be at most $MAX_EMAIL_CODE_POINTS Unicode code points after normalization.",
                code = "EMAIL_TOO_LONG",
            )
        }
        return normalized
    }

    /**
     * Policy-check + hash the password OUTSIDE any database transaction, then insert a user inside a
     * short transaction. Case-insensitively unique email: an explicit pre-check plus a catch on the DB
     * `uq_users_email_lower` constraint (the race). The raw password never leaves this method and is
     * never logged (PLAN §6).
     */
    fun createUser(email: String, rawPassword: String, role: Role): User {
        val prepared = prepareUserCreation(email, rawPassword)
        return executeInTransaction { persistPreparedUser(prepared.normalizedEmail, prepared.passwordHash, role) }
    }

    internal fun prepareUserCreation(email: String, rawPassword: String): PreparedUser {
        val normalized = normalizeEmail(email)
        passwordPolicy.validate(rawPassword)
        if (users.existsByEmail(normalized)) throw DuplicateEmailException()
        val hash = checkNotNull(passwordEncoder.encode(rawPassword)) { "Password encoding failed." }
        return PreparedUser(normalized, hash)
    }

    internal fun persistPreparedUser(normalizedEmail: String, passwordHash: String, role: Role): User {
        if (users.existsByEmail(normalizedEmail)) throw DuplicateEmailException()
        return try {
            users.create(normalizedEmail, passwordHash, role)
        } catch (ex: DataIntegrityViolationException) {
            throw DuplicateEmailException()
        }
    }

    /** True if any ADMIN row exists — the seeder's idempotency guard (PLAN §6). */
    fun adminExists(): Boolean = users.adminExists()

    private fun <T> executeInTransaction(block: () -> T): T = if (transactions != null) {
        checkNotNull(transactions.execute { block() })
    } else {
        block()
    }

    internal data class PreparedUser(val normalizedEmail: String, val passwordHash: String)

    private companion object {
        const val MAX_EMAIL_CODE_POINTS = 320
    }
}
