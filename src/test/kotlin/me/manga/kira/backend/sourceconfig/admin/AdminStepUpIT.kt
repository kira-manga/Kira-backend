package me.manga.kira.backend.sourceconfig.admin

import me.manga.kira.backend.common.exception.UnauthorizedException
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post

class AdminStepUpIT : AbstractAdminSourceIT() {
    @Autowired
    private lateinit var stepUp: AdminStepUpService

    @Test
    fun `password step-up stores only a hash and proof is one-time`() {
        val response =
            mockMvc.post("/api/v1/admin/step-up") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content = objectMapper.writeValueAsString(mapOf("password" to ADMIN_PASSWORD))
            }.andExpect {
                status { isOk() }
                jsonPath("$.scope") { value("source-admin-mutation") }
                jsonPath("$.token") { isNotEmpty() }
                jsonPath("$.expiresAt") { exists() }
            }.andReturn().response
        val token = objectMapper.readTree(response.contentAsString).get("token").asText()
        val storedHash =
            jdbcTemplate.queryForObject(
                "SELECT token_hash FROM admin_step_up_grants WHERE user_id = ?",
                String::class.java,
                admin.id,
            )
        assertEquals(64, storedHash?.length)
        assertNotEquals(token, storedHash)

        stepUp.requireSourceMutation(admin.id, token)
        val second =
            assertThrows(UnauthorizedException::class.java) {
                stepUp.requireSourceMutation(admin.id, token)
            }
        assertEquals("ADMIN_STEP_UP_REQUIRED", second.code)
    }

    @Test
    fun `wrong password and expired proof fail closed`() {
        mockMvc.post("/api/v1/admin/step-up") {
            header("Authorization", "Bearer $adminToken")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("password" to "wrong-password"))
        }.andExpect {
            status { isUnauthorized() }
            jsonPath("$.errors[0].code") { value("INVALID_STEP_UP_CREDENTIALS") }
        }
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM admin_step_up_grants", Long::class.java))

        val issued = stepUp.issue(admin.id, ADMIN_PASSWORD, "127.0.0.1")
        jdbcTemplate.update(
            "UPDATE admin_step_up_grants " +
                "SET created_at = now() - interval '2 seconds', expires_at = now() - interval '1 second'",
        )
        val expired =
            assertThrows(UnauthorizedException::class.java) {
                stepUp.requireSourceMutation(admin.id, issued.token)
            }
        assertEquals("ADMIN_STEP_UP_REQUIRED", expired.code)
    }

    @Test
    fun `legacy direct source and document mutation endpoints require fresh step-up proof`() {
        bootstrapInitialCatalog()
        val api = "StepUpLegacy"
        createSource(SourceConfigFixtures.validGenericSource(api)).andExpect { status { isCreated() } }
        publish(api, 1).andExpect { status { isOk() } }
        createRevision(api, SourceConfigFixtures.validGenericSource(api).copy(displayName = "Updated")).andExpect { status { isCreated() } }

        val before = publicState()
        val missingAndInvalid = listOf<String?>(null, "invalid-step-up-proof")
        val postRepublish: (String?) -> ResultActionsDsl = { proof ->
            mockMvc.post("/api/v1/admin/documents/republish") {
                header("Authorization", "Bearer $adminToken")
                if (proof != null) header(AdminStepUpService.HEADER, proof)
            }
        }
        val endpoints: List<(String?) -> ResultActionsDsl> =
            listOf(
                { proof -> publish(api, 2, proof) },
                { proof -> disable(api, proof) },
                { proof -> enable(api, proof) },
                { proof -> retire(api, proof) },
                { proof -> remove(api, api, proof) },
                { proof -> rollback(api, 1, proof) },
                { proof -> importBundled("""{"schemaVersion":1,"sources":[]}""", proof) },
                { proof -> bootstrapRequest(approvedBootstrapPayload(), proof) },
                postRepublish,
            )
        endpoints.forEach { call ->
            missingAndInvalid.forEach { proof ->
                call(proof).andExpect {
                    status { isUnauthorized() }
                    jsonPath("$.errors[0].code") { value("ADMIN_STEP_UP_REQUIRED") }
                }
            }
        }
        assertPublicStateUnchanged(before)

        val proof = issueStepUp()
        postRepublish(proof).andExpect { status { isOk() } }
        postRepublish(proof).andExpect {
            status { isUnauthorized() }
            jsonPath("$.errors[0].code") { value("ADMIN_STEP_UP_REQUIRED") }
        }
    }

    @Test
    fun `scoped step-up enforces scope isolation and emits grant id header only for complaint moderation`() {
        val sourceResponse = mockMvc.post("/api/v1/admin/step-up") {
            header("Authorization", "Bearer $adminToken")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("password" to ADMIN_PASSWORD))
        }.andExpect {
            status { isOk() }
            jsonPath("$.scope") { value(AdminStepUpService.SOURCE_ADMIN_MUTATION_SCOPE) }
        }.andReturn().response
        assertNull(sourceResponse.getHeader(AdminStepUpService.GRANT_ID_HEADER))
        val sourceToken = objectMapper.readTree(sourceResponse.contentAsString).get("token").asText()

        val complaintResponse = mockMvc.post("/api/v1/admin/step-up") {
            header("Authorization", "Bearer $adminToken")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf("password" to ADMIN_PASSWORD, "scope" to AdminStepUpService.COMPLAINT_MODERATION_MUTATION_SCOPE),
            )
        }.andExpect {
            status { isOk() }
            jsonPath("$.scope") { value(AdminStepUpService.COMPLAINT_MODERATION_MUTATION_SCOPE) }
        }.andReturn().response
        val grantIdHeader = complaintResponse.getHeader(AdminStepUpService.GRANT_ID_HEADER)
        assertNotNull(grantIdHeader)
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(grantIdHeader!!))
        val complaintToken = objectMapper.readTree(complaintResponse.contentAsString).get("token").asText()

        // Cross-scope tokens must be rejected without consuming the grant.
        assertThrows(UnauthorizedException::class.java) { stepUp.requireSourceMutation(admin.id, complaintToken) }
        assertNull(stepUp.consumeComplaintModerationMutation(admin.id, sourceToken))

        // Each token still succeeds once on its matching scope.
        stepUp.requireSourceMutation(admin.id, sourceToken)
        assertEquals(grantIdHeader, stepUp.consumeComplaintModerationMutation(admin.id, complaintToken).toString())
        assertNull(stepUp.consumeComplaintModerationMutation(admin.id, complaintToken))

        // Unknown scope is rejected cleanly.
        mockMvc.post("/api/v1/admin/step-up") {
            header("Authorization", "Bearer $adminToken")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("password" to ADMIN_PASSWORD, "scope" to "unknown-scope"))
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.errors[0].code") { value("INVALID_STEP_UP_SCOPE") }
        }
    }

    @Test
    fun `over-72-byte passwords return 401 INVALID_STEP_UP_CREDENTIALS without 500`() {
        listOf("a".repeat(80), "é".repeat(40)).forEach { longPassword ->
            mockMvc.post("/api/v1/admin/step-up") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content = objectMapper.writeValueAsString(mapOf("password" to longPassword))
            }.andExpect {
                status { isUnauthorized() }
                jsonPath("$.errors[0].code") { value("INVALID_STEP_UP_CREDENTIALS") }
            }
        }
    }
}
