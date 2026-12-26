package me.manga.kira.backend.sourceconfig.api

import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import me.manga.kira.backend.common.exception.BadRequestException
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.security.AuthenticatedUser
import me.manga.kira.backend.security.ClientIpResolver
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

@RestController
@RequestMapping("/api/v1/admin/step-up")
class AdminStepUpController(private val stepUp: AdminStepUpService, private val clientIpResolver: ClientIpResolver) {
    @PostMapping
    fun issue(
        @Valid @RequestBody request: AdminStepUpRequest,
        @AuthenticationPrincipal admin: AuthenticatedUser,
        httpRequest: HttpServletRequest,
    ): ResponseEntity<AdminStepUpResponse> {
        val scope = request.scope ?: AdminStepUpService.SOURCE_ADMIN_MUTATION_SCOPE
        if (scope !in AdminStepUpService.ALLOWED_SCOPES) {
            throw BadRequestException("Unsupported admin step-up scope.", code = "INVALID_STEP_UP_SCOPE")
        }
        val issued = stepUp.issue(admin.id, request.password, clientIpResolver.resolve(httpRequest), scope)
        val builder = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        if (issued.scope == AdminStepUpService.COMPLAINT_MODERATION_MUTATION_SCOPE) {
            builder.header(AdminStepUpService.GRANT_ID_HEADER, issued.grantId.toString())
        }
        return builder.body(
            AdminStepUpResponse(
                token = issued.token,
                expiresAt = issued.expiresAt,
                scope = issued.scope,
            ),
        )
    }
}

data class AdminStepUpRequest(
    @field:NotBlank @field:Size(max = 256) val password: String = "",
    @field:Size(max = 64) val scope: String? = null,
)

data class AdminStepUpResponse(val token: String, val expiresAt: Instant, val scope: String)
