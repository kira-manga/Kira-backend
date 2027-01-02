package me.manga.kira.backend.complaint.application

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetSequenceKey
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyActorKind
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.complaint.domain.ComplaintInstallation
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.complaint.domain.InstallationStatus
import me.manga.kira.backend.config.KiraComplaintProperties
import me.manga.kira.backend.config.KiraSecurityProperties
import me.manga.kira.backend.security.AuthThrottle
import me.manga.kira.backend.security.JwtKeyProvider
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimNames
import org.springframework.security.oauth2.jwt.JwtClaimValidator
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class IssuedInstallationSession(
    val installationId: UUID,
    val credentialVersion: Long,
    val dataScopeId: UUID,
    val accessToken: String,
    val issuedAt: Instant,
)

data class AuthenticatedInstallation(val installationId: UUID, val dataScopeId: UUID, val credentialVersion: Long, val platform: ComplaintPlatform)

@Service
class InstallationAuthService(
    keyProvider: JwtKeyProvider,
    private val securityProperties: KiraSecurityProperties,
    private val complaintProperties: KiraComplaintProperties,
    private val installations: ComplaintInstallationRepository,
    private val complaints: ComplaintRepository,
    private val idempotency: ComplaintIdempotencyRepository,
    private val passwords: PasswordEncoder,
    private val throttle: AuthThrottle,
    private val clock: Clock,
    private val transactions: TransactionTemplate,
) {
    private val encoder = NimbusJwtEncoder(
        ImmutableJWKSet<SecurityContext>(
            JWKSet(
                OctetSequenceKey.Builder(keyProvider.secretKey.encoded)
                    .keyID(KEY_ID)
                    .algorithm(JWSAlgorithm.HS256)
                    .build(),
            ),
        ),
    )

    private val decoder = NimbusJwtDecoder
        .withSecretKey(keyProvider.secretKey)
        .macAlgorithm(MacAlgorithm.HS256)
        .build()
        .apply {
            setJwtValidator(
                DelegatingOAuth2TokenValidator(
                    listOf(
                        JwtTimestampValidator(securityProperties.clockSkew),
                        JwtIssuerValidator(securityProperties.issuer),
                        JwtClaimValidator<List<String>?>(JwtClaimNames.AUD) { aud -> aud?.contains(AUDIENCE) == true },
                        JwtClaimValidator<String?>(CLAIM_TYPE) { typ -> typ == TOKEN_TYPE_INSTALLATION },
                    ),
                ),
            )
        }

    fun configuredDataScopeId(): UUID = UUID.fromString(complaintProperties.dataScopeId)

    fun enroll(installationId: UUID, rawSecret: String, platform: ComplaintPlatform, expectedDataScopeId: UUID, clientIp: String): IssuedInstallationSession {
        throttle.checkRegistrationAllowed(clientIp)
        validateSecret(rawSecret)
        val activeScope = configuredDataScopeId()
        if (expectedDataScopeId != activeScope) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_SCOPE_MISMATCH")
        }
        val now = ComplaintTextRules.truncateMicros(clock.instant())
        val hash = checkNotNull(passwords.encode(rawSecret))
        val created = ComplaintInstallation(
            installationId = installationId,
            dataScopeId = activeScope,
            platform = platform,
            secretHash = hash,
            credentialVersion = 1L,
            status = InstallationStatus.ACTIVE,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        val inserted = transactions.execute { installations.insert(created) } == true
        if (!inserted) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_CREDENTIAL_REJECTED")
        }
        return issueToken(created, now)
    }

    fun createSession(installationId: UUID, rawSecret: String, expectedDataScopeId: UUID, clientIp: String): IssuedInstallationSession {
        validateSecret(rawSecret)
        return throttle.beginLoginAttempt("inst:$installationId", clientIp).use { attempt ->
            val existing = transactions.execute { installations.findById(installationId) }
            if (existing == null) {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.NOT_FOUND, "INSTALLATION_NOT_FOUND")
            }
            if (existing.dataScopeId != expectedDataScopeId) {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_SCOPE_MISMATCH")
            }
            checkInstallationActive(existing, attempt)
            if (!passwords.matches(rawSecret, existing.secretHash)) {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.UNAUTHORIZED, "INSTALLATION_CREDENTIAL_REJECTED")
            }
            attempt.complete(true)
            issueToken(existing, ComplaintTextRules.truncateMicros(clock.instant()))
        }
    }

    fun deleteAll(installationId: UUID, rawSecret: String, credentialVersion: Long, dataScopeId: UUID, clientIp: String) {
        validateSecret(rawSecret)
        val snapshot = throttle.beginLoginAttempt("inst-del:$installationId", clientIp).use { attempt ->
            verifyDeleteCandidate(
                candidate = installations.findById(installationId),
                rawSecret = rawSecret,
                credentialVersion = credentialVersion,
                dataScopeId = dataScopeId,
                attempt = attempt,
            )
        }
        val now = ComplaintTextRules.truncateMicros(clock.instant())
        transactions.executeWithoutResult {
            val existing = verifyDeleteSnapshot(
                existing = installations.findById(installationId, lock = true),
                dataScopeId = dataScopeId,
            )
            if (existing.credentialVersion != snapshot.credentialVersion || existing.secretHash != snapshot.secretHash) {
                throw ComplaintDomainException(HttpStatus.UNAUTHORIZED, "INSTALLATION_CREDENTIAL_REJECTED")
            }
            complaints.deleteAllByOwner(installationId, dataScopeId)
            idempotency.deleteAllForActor(ComplaintIdempotencyActorKind.INSTALLATION, installationId, dataScopeId)
            installations.markDeleted(installationId, now)
        }
    }

    private fun verifyDeleteCandidate(
        candidate: ComplaintInstallation?,
        rawSecret: String,
        credentialVersion: Long,
        dataScopeId: UUID,
        attempt: me.manga.kira.backend.security.AuthLoginAttempt,
    ): ComplaintInstallation {
        if (candidate == null) {
            attempt.complete(false)
            throw ComplaintDomainException(HttpStatus.NOT_FOUND, "INSTALLATION_NOT_FOUND")
        }
        if (candidate.dataScopeId != dataScopeId) {
            attempt.complete(false)
            throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_SCOPE_MISMATCH")
        }
        if (candidate.credentialVersion != credentialVersion || !passwords.matches(rawSecret, candidate.secretHash)) {
            attempt.complete(false)
            throw ComplaintDomainException(HttpStatus.UNAUTHORIZED, "INSTALLATION_CREDENTIAL_REJECTED")
        }
        if (candidate.status == InstallationStatus.DELETED) {
            attempt.complete(true)
            throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_DELETED")
        }
        if (candidate.status == InstallationStatus.RETIRED) {
            attempt.complete(true)
            throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_RETIRED")
        }
        attempt.complete(true)
        return candidate
    }

    @Suppress("SwallowedException")
    fun authenticateBearer(authorizationHeader: String?): AuthenticatedInstallation {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            unauthorized()
        }
        val token = authorizationHeader.removePrefix("Bearer ")
        if (token.isEmpty() || token.any { it.isWhitespace() }) unauthorized()
        val jwt = try {
            decoder.decode(token)
        } catch (_: JwtException) {
            unauthorized()
        }
        val installationId = jwt.subject?.takeIf(ComplaintTextRules::isCanonicalUuid)?.let(UUID::fromString) ?: unauthorized()
        val rawScopeId = jwt.claims[CLAIM_DATA_SCOPE_ID] as? String ?: unauthorized()
        val scopeId = rawScopeId.takeIf(ComplaintTextRules::isValidScopeId)?.let(UUID::fromString) ?: unauthorized()
        val rawVersion = jwt.claims[CLAIM_CREDENTIAL_VERSION] as? String ?: unauthorized()
        val record = transactions.execute { installations.findById(installationId) } ?: unauthorized()
        if (
            record.status != InstallationStatus.ACTIVE ||
            record.dataScopeId != scopeId ||
            record.credentialVersion < 0 ||
            rawVersion != record.credentialVersion.toString()
        ) {
            unauthorized()
        }
        return AuthenticatedInstallation(record.installationId, record.dataScopeId, record.credentialVersion, record.platform)
    }

    private fun verifyDeleteSnapshot(existing: ComplaintInstallation?, dataScopeId: UUID): ComplaintInstallation {
        if (existing == null) {
            throw ComplaintDomainException(HttpStatus.NOT_FOUND, "INSTALLATION_NOT_FOUND")
        }
        if (existing.dataScopeId != dataScopeId) {
            throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_SCOPE_MISMATCH")
        }
        if (existing.status == InstallationStatus.DELETED) {
            throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_DELETED")
        }
        if (existing.status == InstallationStatus.RETIRED) {
            throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_RETIRED")
        }
        return existing
    }

    private fun checkInstallationActive(existing: ComplaintInstallation, attempt: me.manga.kira.backend.security.AuthLoginAttempt) {
        when (existing.status) {
            InstallationStatus.ACTIVE -> Unit

            InstallationStatus.DELETION_PENDING -> {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.CONFLICT, "INSTALLATION_DELETION_PENDING")
            }

            InstallationStatus.DELETED -> {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_DELETED")
            }

            InstallationStatus.RETIRED -> {
                attempt.complete(false)
                throw ComplaintDomainException(HttpStatus.GONE, "INSTALLATION_RETIRED")
            }
        }
    }

    private fun issueToken(installation: ComplaintInstallation, issuedAt: Instant): IssuedInstallationSession {
        val header = JwsHeader.with(MacAlgorithm.HS256).keyId(KEY_ID).build()
        val claims = JwtClaimsSet.builder()
            .issuer(securityProperties.issuer)
            .audience(listOf(AUDIENCE))
            .subject(installation.installationId.toString())
            .issuedAt(issuedAt)
            .expiresAt(issuedAt.plusSeconds(SESSION_TTL_SECONDS))
            .claim(CLAIM_TYPE, TOKEN_TYPE_INSTALLATION)
            .claim(CLAIM_DATA_SCOPE_ID, installation.dataScopeId.toString())
            .claim(CLAIM_CREDENTIAL_VERSION, installation.credentialVersion.toString())
            .build()
        val token = encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue
        return IssuedInstallationSession(
            installationId = installation.installationId,
            credentialVersion = installation.credentialVersion,
            dataScopeId = installation.dataScopeId,
            accessToken = token,
            issuedAt = issuedAt,
        )
    }

    private fun validateSecret(rawSecret: String) {
        if (rawSecret.length !in MIN_SECRET_CHARS..MAX_SECRET_CHARS || rawSecret.any { it < '!' || it > '~' }) {
            throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        }
    }

    private fun unauthorized(): Nothing = throw ComplaintDomainException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED")

    companion object {
        const val SESSION_TTL_SECONDS = 900L
        const val AUDIENCE = "kira-complaints"
        private const val KEY_ID = "kira-hs256-1"
        private const val CLAIM_TYPE = "typ"
        private const val TOKEN_TYPE_INSTALLATION = "installation"
        private const val CLAIM_DATA_SCOPE_ID = "data_scope_id"
        private const val CLAIM_CREDENTIAL_VERSION = "credential_version"
        private const val MIN_SECRET_CHARS = 32
        private const val MAX_SECRET_CHARS = 72
    }
}
