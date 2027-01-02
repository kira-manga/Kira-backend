package me.manga.kira.backend.security

import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.common.exception.UnauthorizedException
import me.manga.kira.backend.config.KiraAdminStudioProperties
import me.manga.kira.backend.user.application.PasswordPolicy
import me.manga.kira.backend.user.domain.Role
import me.manga.kira.backend.user.domain.UserRepository
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * Password step-up for high-impact admin mutations (source catalog and complaint moderation).
 *
 * The opaque proof is generated from 256 random bits, returned once, and stored only as a SHA-256
 * hash. Proofs are scoped, short-lived, and atomically one-time-use.
 */
@Service
class AdminStepUpService(
    private val users: UserRepository,
    private val passwords: PasswordEncoder,
    private val grants: AdminStepUpGrantRepository,
    private val throttle: AuthThrottle,
    private val properties: KiraAdminStudioProperties,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    fun issue(userId: UUID, rawPassword: String, clientIp: String, scope: String = SOURCE_ADMIN_MUTATION_SCOPE): IssuedAdminStepUp {
        if (scope !in ALLOWED_SCOPES) {
            throw BadRequestException("Unsupported admin step-up scope.", code = "INVALID_STEP_UP_SCOPE")
        }
        val user = transactions.execute { users.findById(userId) }
        val identity = user?.email ?: userId.toString()
        return throttle.beginLoginAttempt(identity, clientIp).use { attempt ->
            val withinByteLimit = rawPassword.toByteArray(Charsets.UTF_8).size <= PasswordPolicy.MAX_UTF8_BYTES
            val accepted =
                user != null &&
                    user.enabled &&
                    user.role == Role.ADMIN &&
                    withinByteLimit &&
                    passwords.matches(rawPassword, user.passwordHash)
            if (!accepted) {
                attempt.complete(false)
                throw UnauthorizedException(
                    "Password verification failed.",
                    code = "INVALID_STEP_UP_CREDENTIALS",
                )
            }
            attempt.complete(true)
            val now = clock.instant()
            val expiresAt = now.plus(properties.stepUpTtl)
            val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).let(encoder::encodeToString)
            val grant =
                NewAdminStepUpGrant(
                    id = UUID.randomUUID(),
                    userId = userId,
                    tokenHash = Sha256.hexUtf8(token),
                    scope = scope,
                    createdAt = now,
                    expiresAt = expiresAt,
                )
            transactions.executeWithoutResult {
                grants.deleteExpiredOrUsed(now)
                grants.create(grant)
            }
            IssuedAdminStepUp(grant.id, token, expiresAt, scope)
        }
    }

    fun requireSourceMutation(userId: UUID, token: String?) {
        val requiresNew = TransactionTemplate(requireNotNull(transactions.transactionManager)).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
        val grantId = requiresNew.execute { consumeScoped(userId, token, SOURCE_ADMIN_MUTATION_SCOPE) }
        if (grantId == null) {
            throw UnauthorizedException(
                "A fresh admin password verification is required.",
                code = "ADMIN_STEP_UP_REQUIRED",
            )
        }
    }

    /**
     * Atomically consumes a complaint-moderation step-up grant in its own independent transaction
     * so consumption remains durable even if the downstream complaint mutation returns a terminal
     * domain conflict/not-found/precondition-failed response.
     */
    fun consumeComplaintModerationMutation(userId: UUID, token: String?): UUID? {
        val requiresNew = TransactionTemplate(requireNotNull(transactions.transactionManager)).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
        return requiresNew.execute { consumeScoped(userId, token, COMPLAINT_MODERATION_MUTATION_SCOPE) }
    }

    fun requireComplaintModerationMutation(userId: UUID, token: String?): UUID = consumeComplaintModerationMutation(userId, token)
        ?: throw UnauthorizedException(
            "A fresh admin password verification is required.",
            code = "ADMIN_STEP_UP_REQUIRED",
        )

    private fun consumeScoped(userId: UUID, token: String?, scope: String): UUID? {
        if (token.isNullOrBlank() || token.length > MAX_TOKEN_CHARS) return null
        return grants.consumeGrantId(
            userId = userId,
            tokenHash = Sha256.hexUtf8(token),
            scope = scope,
            usedAt = clock.instant(),
        )
    }

    companion object {
        const val SOURCE_ADMIN_MUTATION_SCOPE = "source-admin-mutation"
        const val COMPLAINT_MODERATION_MUTATION_SCOPE = "complaint-moderation-mutation"
        val ALLOWED_SCOPES = setOf(SOURCE_ADMIN_MUTATION_SCOPE, COMPLAINT_MODERATION_MUTATION_SCOPE)
        const val HEADER = "X-Kira-Admin-Step-Up"
        const val GRANT_ID_HEADER = "X-Kira-Admin-Step-Up-Grant-Id"
        const val CONSUMED_HEADER = "X-Kira-Admin-Step-Up-Consumed"
        const val CONSUMED_GRANT_ID_HEADER = "X-Kira-Admin-Step-Up-Consumed-Grant-Id"
        private const val TOKEN_BYTES = 32
        private const val MAX_TOKEN_CHARS = 128
        private val random = SecureRandom()
        private val encoder = Base64.getUrlEncoder().withoutPadding()
    }
}

data class IssuedAdminStepUp(val grantId: UUID, val token: String, val expiresAt: Instant, val scope: String = AdminStepUpService.SOURCE_ADMIN_MUTATION_SCOPE)
