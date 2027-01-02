package me.manga.kira.backend.complaint

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.OctetSequenceKey
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import me.manga.kira.backend.complaint.application.InstallationAuthService
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintIdempotencyRepository
import me.manga.kira.backend.complaint.domain.ComplaintInstallation
import me.manga.kira.backend.complaint.domain.ComplaintInstallationRepository
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.ComplaintRepository
import me.manga.kira.backend.complaint.domain.InstallationStatus
import me.manga.kira.backend.config.KiraComplaintProperties
import me.manga.kira.backend.config.KiraSecurityProperties
import me.manga.kira.backend.security.AuthLoginAttempt
import me.manga.kira.backend.security.AuthThrottle
import me.manga.kira.backend.security.JwtKeyProvider
import me.manga.kira.backend.support.JwtTestSupport
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.JwsHeader
import org.springframework.security.oauth2.jwt.JwtClaimsSet
import org.springframework.security.oauth2.jwt.JwtEncoderParameters
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class InstallationAuthServiceHardeningTest {
    private val securityProperties = KiraSecurityProperties(jwtSecret = JwtTestSupport.TEST_JWT_SECRET_BASE64)
    private val keyProvider = JwtKeyProvider(securityProperties)
    private val complaintProperties = KiraComplaintProperties()
    private val clock = Clock.fixed(Instant.parse("2026-09-20T12:00:00Z"), ZoneOffset.UTC)
    private val scopeId = UUID.fromString(KiraComplaintProperties.LIVE_SCOPE_ID)

    @Test
    fun `deleteAll rejects wrong secret on DELETED or RETIRED installation with 401 and throttle failure`() {
        val installationId = UUID.randomUUID()
        val wrongSecret = "w".repeat(48)
        for (goneStatus in listOf(InstallationStatus.DELETED, InstallationStatus.RETIRED)) {
            val completions = mutableListOf<Boolean>()
            val installations = mock(ComplaintInstallationRepository::class.java)
            val complaints = mock(ComplaintRepository::class.java)
            val idempotency = mock(ComplaintIdempotencyRepository::class.java)
            val encoder = mock(PasswordEncoder::class.java)
            val record = activeInstallation(installationId).copy(status = goneStatus)
            `when`(installations.findById(installationId, false)).thenReturn(record)
            `when`(encoder.matches(wrongSecret, record.secretHash)).thenReturn(false)
            val throttle = object : AuthThrottle {
                override fun beginLoginAttempt(normalizedEmail: String, clientIp: String) = AuthLoginAttempt { completions += it }

                override fun checkRegistrationAllowed(clientIp: String) = Unit
            }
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
                TransactionTemplate(NoopTransactions()),
            )
            val error = assertThrows<ComplaintDomainException> {
                service.deleteAll(installationId, wrongSecret, 1L, scopeId, "192.0.2.1")
            }
            assertEquals(HttpStatus.UNAUTHORIZED, error.status)
            assertEquals("INSTALLATION_CREDENTIAL_REJECTED", error.code)
            assertEquals(listOf(false), completions, "unauthenticated probe on $goneStatus must never complete(true)")
        }
    }

    @Test
    fun `authenticateBearer rejects whitespace and non-canonical or non-string credential_version claims`() {
        val installationId = UUID.randomUUID()
        val installations = mock(ComplaintInstallationRepository::class.java)
        `when`(installations.findById(installationId, false)).thenReturn(activeInstallation(installationId))
        val service = InstallationAuthService(
            keyProvider,
            securityProperties,
            complaintProperties,
            installations,
            mock(ComplaintRepository::class.java),
            mock(ComplaintIdempotencyRepository::class.java),
            mock(PasswordEncoder::class.java),
            noopThrottle(),
            clock,
            TransactionTemplate(NoopTransactions()),
        )

        val encoder = NimbusJwtEncoder(
            ImmutableJWKSet<SecurityContext>(
                JWKSet(
                    OctetSequenceKey.Builder(keyProvider.secretKey.encoded)
                        .keyID("kira-hs256-1")
                        .algorithm(JWSAlgorithm.HS256)
                        .build(),
                ),
            ),
        )
        fun mint(versionClaim: Any): String {
            val header = JwsHeader.with(MacAlgorithm.HS256).keyId("kira-hs256-1").build()
            val claims = JwtClaimsSet.builder()
                .issuer(securityProperties.issuer)
                .audience(listOf(InstallationAuthService.AUDIENCE))
                .subject(installationId.toString())
                .issuedAt(clock.instant())
                .expiresAt(clock.instant().plusSeconds(600))
                .claim("typ", "installation")
                .claim("data_scope_id", scopeId.toString())
                .claim("credential_version", versionClaim)
                .build()
            return encoder.encode(JwtEncoderParameters.from(header, claims)).tokenValue
        }

        val validToken = mint("1")
        assertEquals(installationId, service.authenticateBearer("Bearer $validToken").installationId)

        for (badHeader in listOf("Bearer  $validToken", "Bearer $validToken ", "Bearer\t$validToken")) {
            val ex = assertThrows<ComplaintDomainException> { service.authenticateBearer(badHeader) }
            assertEquals(HttpStatus.UNAUTHORIZED, ex.status)
        }
        for (badVersion in listOf<Any>(1L, "+1", "01")) {
            val ex = assertThrows<ComplaintDomainException> { service.authenticateBearer("Bearer ${mint(badVersion)}") }
            assertEquals(HttpStatus.UNAUTHORIZED, ex.status)
        }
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

    private class NoopTransactions : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()

        override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit

        override fun doCommit(status: DefaultTransactionStatus) = Unit

        override fun doRollback(status: DefaultTransactionStatus) = Unit
    }
}
