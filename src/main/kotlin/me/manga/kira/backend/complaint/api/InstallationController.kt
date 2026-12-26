package me.manga.kira.backend.complaint.api

import jakarta.servlet.http.HttpServletRequest
import me.manga.kira.backend.common.exception.TooManyRequestsException
import me.manga.kira.backend.complaint.application.InstallationAuthService
import me.manga.kira.backend.complaint.application.IssuedInstallationSession
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintPlatform
import me.manga.kira.backend.complaint.domain.ComplaintTextRules
import me.manga.kira.backend.security.ClientIpResolver
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/installations")
class InstallationController(
    private val authService: InstallationAuthService,
    private val clientIpResolver: ClientIpResolver,
    private val wire: ComplaintWireSupport,
) {
    @GetMapping("/bootstrap")
    fun bootstrap(): ResponseEntity<ByteArray> = handle {
        val node = wire.newObjectNode().apply {
            put("dataScopeId", authService.configuredDataScopeId().toString())
            put("contractVersion", 1)
        }
        wire.jsonResponse(HttpStatus.OK, node)
    }

    @PostMapping
    fun enroll(request: HttpServletRequest): ResponseEntity<ByteArray> = handle {
        val body = wire.parseStrictObject(request, MAX_BODY_BYTES)
        wire.requireOnlyKeys(body, setOf("installationId", "secret", "platform", "expectedDataScopeId"))
        val installationId = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "installationId"))
        val secret = wire.requiredString(body, "secret")
        val platform = parsePlatform(wire.requiredString(body, "platform"))
        val expectedScope = ComplaintTextRules.parseScopeId(wire.requiredString(body, "expectedDataScopeId"))
        val session = authService.enroll(installationId, secret, platform, expectedScope, clientIpResolver.resolve(request))
        wire.jsonResponse(HttpStatus.CREATED, sessionNode(session), location = ENROLLMENT_LOCATION)
    }

    @PostMapping("/session")
    fun session(request: HttpServletRequest): ResponseEntity<ByteArray> = handle {
        val body = wire.parseStrictObject(request, MAX_BODY_BYTES)
        wire.requireOnlyKeys(body, setOf("installationId", "secret", "expectedDataScopeId"))
        val installationId = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "installationId"))
        val secret = wire.requiredString(body, "secret")
        val expectedScope = ComplaintTextRules.parseScopeId(wire.requiredString(body, "expectedDataScopeId"))
        val session = authService.createSession(installationId, secret, expectedScope, clientIpResolver.resolve(request))
        wire.jsonResponse(HttpStatus.OK, sessionNode(session))
    }

    @PostMapping("/delete-all")
    fun deleteAll(request: HttpServletRequest): ResponseEntity<ByteArray> = handle {
        wire.requireIdempotencyKey(request)
        val body = wire.parseStrictObject(request, MAX_BODY_BYTES)
        wire.requireOnlyKeys(body, setOf("installationId", "secret", "credentialVersion", "dataScopeId"))
        val installationId = ComplaintTextRules.parseUuidV4(wire.requiredString(body, "installationId"))
        val secret = wire.requiredString(body, "secret")
        val version = wire.requiredLong(body, "credentialVersion")
        if (version < 1L) throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")
        val scopeId = ComplaintTextRules.parseScopeId(wire.requiredString(body, "dataScopeId"))
        authService.deleteAll(installationId, secret, version, scopeId, clientIpResolver.resolve(request))
        wire.noContentResponse()
    }

    private fun sessionNode(session: IssuedInstallationSession) = wire.newObjectNode().apply {
        put("installationId", session.installationId.toString())
        put("credentialVersion", session.credentialVersion)
        put("dataScopeId", session.dataScopeId.toString())
        put("accessToken", session.accessToken)
        put("tokenType", "Bearer")
        put("expiresInSeconds", InstallationAuthService.SESSION_TTL_SECONDS)
        put("issuedAt", ComplaintTextRules.truncateMicros(session.issuedAt).toString())
    }

    private fun parsePlatform(raw: String): ComplaintPlatform =
        ComplaintPlatform.entries.firstOrNull { it.name == raw }
            ?: throw ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED")

    private fun handle(block: () -> ResponseEntity<ByteArray>): ResponseEntity<ByteArray> = try {
        block()
    } catch (ex: ComplaintDomainException) {
        wire.problemResponse(ex)
    } catch (ex: TooManyRequestsException) {
        wire.problemResponse(
            ComplaintDomainException(
                status = HttpStatus.TOO_MANY_REQUESTS,
                code = "RATE_LIMITED",
                retryAfterSeconds = ex.retryAfterSeconds,
            ),
        )
    }

    private companion object {
        const val MAX_BODY_BYTES = 4 * 1024
        const val ENROLLMENT_LOCATION = "/api/v1/installations/me"
    }
}
