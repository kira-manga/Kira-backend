package me.manga.kira.backend.complaint

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.common.GlobalExceptionHandler
import me.manga.kira.backend.complaint.api.AdminComplaintController
import me.manga.kira.backend.complaint.api.ComplaintWireSupport
import me.manga.kira.backend.complaint.application.AdminComplaintService
import me.manga.kira.backend.complaint.application.ComplaintMutationResult
import me.manga.kira.backend.complaint.domain.ComplaintDomainException
import me.manga.kira.backend.complaint.domain.ComplaintStatus
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.security.AuthenticatedUser
import me.manga.kira.backend.user.domain.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import java.time.Instant
import java.util.UUID

class AdminComplaintControllerStepUpHeaderTest {
    private val admin = AuthenticatedUser(UUID.randomUUID(), "admin@test.local", Role.ADMIN, Instant.EPOCH)
    private val scopeId = UUID.randomUUID()
    private val complaintId = UUID.randomUUID()

    @Test
    fun `consumed step-up headers are emitted exactly once on success and every post-consumption error including 5xx`() {
        val service = mock(AdminComplaintService::class.java)
        val stepUp = mock(AdminStepUpService::class.java)
        val mvc = buildMvc(service, stepUp)

        val cases = listOf(
            Case("success-200", 200) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenReturn(
                        ComplaintMutationResult(
                            status = 200,
                            etag = "\"complaint-$complaintId-v2\"",
                            bodyJson = """{"id":"$complaintId","version":2}""",
                        ),
                    )
            },
            Case("validation-failed", 400) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenThrow(ComplaintDomainException(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED"))
            },
            Case("idempotency-key-reused", 409) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenThrow(ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED"))
            },
            Case("idempotency-in-progress", 409) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenThrow(ComplaintDomainException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS", retryAfterSeconds = 1L))
            },
            Case("terminal-not-found", 404) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenThrow(ComplaintDomainException(HttpStatus.NOT_FOUND, "COMPLAINT_NOT_FOUND"))
            },
            Case("unexpected-500", 500) { key ->
                `when`(service.adminChangeStatus(admin.id, complaintId, scopeId, key, 1L, ComplaintStatus.IN_PROGRESS))
                    .thenThrow(IllegalStateException("synthetic persistence failure"))
            },
        )

        cases.forEach { testCase ->
            val key = UUID.randomUUID()
            val grantId = UUID.randomUUID()
            val proof = "proof-${testCase.label}"
            `when`(stepUp.consumeComplaintModerationMutation(admin.id, proof)).thenReturn(grantId)
            testCase.stub(key)

            val response = mvc.patch("/api/v1/admin/complaints/$complaintId/status?dataScopeId=$scopeId") {
                header(ComplaintWireSupport.CONTRACT_HEADER, "1")
                header(ComplaintWireSupport.IDEMPOTENCY_HEADER, key.toString())
                header(HttpHeaders.IF_MATCH, "\"complaint-$complaintId-v1\"")
                header(AdminStepUpService.HEADER, proof)
                contentType = MediaType.APPLICATION_JSON
                content = """{"status":"IN_PROGRESS"}"""
            }.andReturn().response

            assertEquals(testCase.expectedStatus, response.status, testCase.label)
            assertEquals(listOf("1"), response.getHeaders(ComplaintWireSupport.CONTRACT_HEADER), testCase.label)
            assertEquals(listOf("true"), response.getHeaders(AdminStepUpService.CONSUMED_HEADER), testCase.label)
            assertEquals(listOf(grantId.toString()), response.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER), testCase.label)
        }
    }

    @Test
    fun `no-content delete emits single consumed headers and unconsumed 401 omits them`() {
        val service = mock(AdminComplaintService::class.java)
        val stepUp = mock(AdminStepUpService::class.java)
        val mvc = buildMvc(service, stepUp)
        val key = UUID.randomUUID()
        val grantId = UUID.randomUUID()

        `when`(stepUp.consumeComplaintModerationMutation(admin.id, "delete-proof")).thenReturn(grantId)
        `when`(service.adminDelete(admin.id, complaintId, scopeId, key, 1L))
            .thenReturn(ComplaintMutationResult(status = 204))

        val deleted = mvc.delete("/api/v1/admin/complaints/$complaintId?dataScopeId=$scopeId") {
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, key.toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$complaintId-v1\"")
            header(AdminStepUpService.HEADER, "delete-proof")
        }.andReturn().response
        assertEquals(204, deleted.status)
        assertEquals(listOf("1"), deleted.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertEquals(listOf("true"), deleted.getHeaders(AdminStepUpService.CONSUMED_HEADER))
        assertEquals(listOf(grantId.toString()), deleted.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER))

        `when`(stepUp.consumeComplaintModerationMutation(admin.id, "bad-proof")).thenReturn(null)
        val rejected = mvc.delete("/api/v1/admin/complaints/$complaintId?dataScopeId=$scopeId") {
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$complaintId-v1\"")
            header(AdminStepUpService.HEADER, "bad-proof")
        }.andReturn().response
        assertEquals(401, rejected.status)
        assertEquals(listOf("1"), rejected.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertTrue(rejected.getHeaders(AdminStepUpService.CONSUMED_HEADER).isEmpty())
        assertTrue(rejected.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER).isEmpty())
    }

    private fun buildMvc(service: AdminComplaintService, stepUp: AdminStepUpService): MockMvc {
        val controller = AdminComplaintController(service, stepUp, ComplaintWireSupport(ObjectMapper()))
        return MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(GlobalExceptionHandler())
            .setCustomArgumentResolvers(
                object : HandlerMethodArgumentResolver {
                    override fun supportsParameter(parameter: MethodParameter): Boolean = parameter.parameterType == AuthenticatedUser::class.java

                    override fun resolveArgument(
                        parameter: MethodParameter,
                        mavContainer: ModelAndViewContainer?,
                        webRequest: NativeWebRequest,
                        binderFactory: WebDataBinderFactory?,
                    ): Any = admin
                },
            )
            .build()
    }

    private data class Case(val label: String, val expectedStatus: Int, val stub: (UUID) -> Unit)
}
