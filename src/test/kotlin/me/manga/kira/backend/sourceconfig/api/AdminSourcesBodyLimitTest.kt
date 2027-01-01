package me.manga.kira.backend.sourceconfig.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import me.manga.kira.backend.common.GlobalExceptionHandler
import me.manga.kira.backend.common.exception.PayloadTooLargeException
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.security.AuthenticatedUser
import me.manga.kira.backend.sourceconfig.application.BundledImportService
import me.manga.kira.backend.sourceconfig.application.SourceAdminService
import me.manga.kira.backend.sourceconfig.application.SourceMutationResult
import me.manga.kira.backend.sourceconfig.application.SourceOperationalModeService
import me.manga.kira.backend.sourceconfig.domain.SourceLifecycleStatus
import me.manga.kira.backend.sourceconfig.validation.ValidationResult
import me.manga.kira.backend.user.domain.Role
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Instant
import java.util.UUID

/** Regression coverage for bounded 512 KiB body reads on AdminSourcesController.create and createRevision. */
class AdminSourcesBodyLimitTest {
    private val sourceAdminService = mock(SourceAdminService::class.java)
    private val controller =
        AdminSourcesController(
            sourceAdminService = sourceAdminService,
            operationalModes = mock(SourceOperationalModeService::class.java),
            bundledImportService = mock(BundledImportService::class.java),
            stepUp = mock(AdminStepUpService::class.java),
        )
    private val mapper = ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val admin = AuthenticatedUser(
        UUID.fromString("00000000-0000-0000-0000-000000000001"),
        "admin@example.com",
        Role.ADMIN,
        Instant.EPOCH,
    )
    private lateinit var mvc: MockMvc

    @BeforeEach
    fun setUp() {
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(admin, null, listOf(SimpleGrantedAuthority("ROLE_ADMIN")))
        SecurityContextHolder.setContext(context)
        mvc =
            MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(GlobalExceptionHandler())
                .setCustomArgumentResolvers(AuthenticationPrincipalArgumentResolver())
                .setMessageConverters(MappingJackson2HttpMessageConverter(mapper))
                .build()
    }

    @AfterEach
    fun tearDown() {
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `create and createRevision reject payloads exceeding 512 KiB with 413 and never echo submitted bytes`() {
        val sentinel = "SECRET_SUBMITTED_SENTINEL_VALUE"
        val oversized = (sentinel + "a".repeat(AdminSourcesController.MAX_SOURCE_BODY_BYTES + 1 - sentinel.length)).toByteArray(Charsets.UTF_8)
        assertEquals(AdminSourcesController.MAX_SOURCE_BODY_BYTES + 1, oversized.size)

        listOf("/api/v1/admin/sources", "/api/v1/admin/sources/Lekmanga/revisions").forEach { path ->
            val response =
                mvc.post(path) {
                    contentType = MediaType.APPLICATION_JSON
                    content = oversized
                }.andExpect {
                    status { isPayloadTooLarge() }
                    content { contentType(MediaType.APPLICATION_PROBLEM_JSON) }
                    jsonPath("$.status") { value(413) }
                    jsonPath("$.errors[0].code") { value("PAYLOAD_TOO_LARGE") }
                }.andReturn().response

            assertFalse(response.contentAsString.contains(sentinel), "413 response must never echo submitted body bytes")
        }
        verifyNoInteractions(sourceAdminService)
    }

    @Test
    fun `chunked or understated Content-Length cannot bypass the 512 KiB cap on create or createRevision`() {
        val oversized = ByteArray(AdminSourcesController.MAX_SOURCE_BODY_BYTES + 2) { 'x'.code.toByte() }
        listOf(-1L, 1L).forEach { declaredLength ->
            val createRequest =
                object : MockHttpServletRequest("POST", "/api/v1/admin/sources") {
                    override fun getContentLength(): Int = declaredLength.toInt()

                    override fun getContentLengthLong(): Long = declaredLength
                }.apply { setContent(oversized) }

            val createFailure = assertThrows(PayloadTooLargeException::class.java) {
                controller.create(createRequest, admin)
            }
            assertEquals(413, createFailure.status.value())
            assertEquals("PAYLOAD_TOO_LARGE", createFailure.code)

            val revisionRequest =
                object : MockHttpServletRequest("POST", "/api/v1/admin/sources/Lekmanga/revisions") {
                    override fun getContentLength(): Int = declaredLength.toInt()

                    override fun getContentLengthLong(): Long = declaredLength
                }.apply { setContent(oversized) }

            val revisionFailure = assertThrows(PayloadTooLargeException::class.java) {
                controller.createRevision("Lekmanga", revisionRequest, admin)
            }
            assertEquals(413, revisionFailure.status.value())
            assertEquals("PAYLOAD_TOO_LARGE", revisionFailure.code)
        }
        verifyNoInteractions(sourceAdminService)
    }

    @Test
    fun `create and createRevision admit a body of exactly 512 KiB`() {
        val exactBody = "{" + " ".repeat(AdminSourcesController.MAX_SOURCE_BODY_BYTES - 2) + "}"
        assertEquals(AdminSourcesController.MAX_SOURCE_BODY_BYTES, exactBody.toByteArray(Charsets.UTF_8).size)
        val outcome = SourceMutationResult("BoundedSource", SourceLifecycleStatus.DRAFT, 1, ValidationResult(true, emptyList(), emptyList()))
        `when`(sourceAdminService.createSource(exactBody, admin.id)).thenReturn(outcome)
        `when`(sourceAdminService.createRevision("BoundedSource", exactBody, admin.id)).thenReturn(outcome.copy(revisionNumber = 2))

        mvc.post("/api/v1/admin/sources") {
            contentType = MediaType.APPLICATION_JSON
            content = exactBody
        }.andExpect { status { isCreated() } }

        mvc.post("/api/v1/admin/sources/BoundedSource/revisions") {
            contentType = MediaType.APPLICATION_JSON
            content = exactBody
        }.andExpect { status { isCreated() } }

        verify(sourceAdminService).createSource(exactBody, admin.id)
        verify(sourceAdminService).createRevision("BoundedSource", exactBody, admin.id)
    }
}
