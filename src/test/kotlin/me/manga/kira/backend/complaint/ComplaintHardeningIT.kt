package me.manga.kira.backend.complaint

import me.manga.kira.backend.complaint.api.ComplaintWireSupport
import me.manga.kira.backend.complaint.application.ComplaintIdempotencyRetentionService
import me.manga.kira.backend.complaint.domain.ComplaintFingerprints
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.sourceconfig.admin.AbstractAdminSourceIT
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

class ComplaintHardeningIT : AbstractAdminSourceIT() {
    @Autowired
    private lateinit var idempotencyRetention: ComplaintIdempotencyRetentionService

    @Test
    fun `installation secret enforces 72-char ceiling and reply guard rejects reply or closed parents`() {
        val scopeId = bootstrapScopeId()
        mockMvc.post("/api/v1/installations") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf(
                    "installationId" to UUID.randomUUID().toString(),
                    "secret" to "a".repeat(73),
                    "platform" to "ANDROID",
                    "expectedDataScopeId" to scopeId,
                ),
            )
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.errors[0].code") { value("VALIDATION_FAILED") }
        }

        val bearer = enrollAndMintBearer(scopeId, secret = "b".repeat(72))
        val reportId = UUID.randomUUID()
        mockMvc.post("/api/v1/complaints") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = reportPayload(reportId)
        }.andExpect { status { isCreated() } }

        val firstReplyId = UUID.randomUUID()
        mockMvc.post("/api/v1/complaints/$reportId/replies") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = replyPayload(firstReplyId, "First reply.")
        }.andExpect { status { isCreated() } }

        mockMvc.post("/api/v1/complaints/$firstReplyId/replies") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = replyPayload(UUID.randomUUID(), "Nested reply.")
        }.andExpect {
            status { isConflict() }
            jsonPath("$.errors[0].code") { value("COMPLAINT_INVALID_TRANSITION") }
        }

        val (closeProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/$reportId/closure?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v1\"")
            header(AdminStepUpService.HEADER, closeProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"Resolved"}"""
        }.andExpect { status { isOk() } }

        mockMvc.post("/api/v1/complaints/$reportId/replies") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = replyPayload(UUID.randomUUID(), "Reply after close.")
        }.andExpect {
            status { isConflict() }
            jsonPath("$.errors[0].code") { value("COMPLAINT_INVALID_TRANSITION") }
        }
    }

    @Test
    fun `expired idempotency keys are ignored replaced atomically and purged by retention cleanup`() {
        val scopeId = bootstrapScopeId()
        val scopeUuid = UUID.fromString(scopeId)
        val bearer = enrollAndMintBearer(scopeId)
        val reusedKey = UUID.randomUUID()
        val firstReportId = UUID.randomUUID()

        mockMvc.post("/api/v1/complaints") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, reusedKey.toString())
            contentType = MediaType.APPLICATION_JSON
            content = reportPayload(firstReportId)
        }.andExpect { status { isCreated() } }

        jdbcTemplate.update(
            "UPDATE complaint_idempotency_records SET expires_at = now() - interval '1 minute' WHERE idempotency_key = ?",
            reusedKey,
        )

        val firstFingerprint = ComplaintFingerprints.ownerCreate(
            scopeUuid, firstReportId, ComplaintType.TECHNICAL, "Images fail to load",
            "Chapter images stay blank on Wi-Fi.", "2.4.1", "15", "Samsung", "Galaxy S24",
        )
        mockMvc.post("/api/v1/complaint-operations/status") {
            header("Authorization", "Bearer $bearer")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf(
                    "operation" to "OWNER_CREATE",
                    "key" to reusedKey.toString(),
                    "targetIds" to listOf(firstReportId.toString()),
                    "fingerprint" to firstFingerprint,
                ),
            )
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.errors[0].code") { value("OPERATION_NOT_FOUND") }
        }

        val secondReportId = UUID.randomUUID()
        mockMvc.post("/api/v1/complaints") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, reusedKey.toString())
            contentType = MediaType.APPLICATION_JSON
            content = reportPayload(secondReportId)
        }.andExpect {
            status { isCreated() }
            jsonPath("$.id") { value(secondReportId.toString()) }
        }

        jdbcTemplate.update(
            "UPDATE complaint_idempotency_records SET expires_at = now() - interval '1 minute' WHERE idempotency_key = ?",
            reusedKey,
        )
        assertEquals(1, idempotencyRetention.cleanExpired())
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM complaint_idempotency_records WHERE idempotency_key = ?",
                Long::class.java,
                reusedKey,
            ),
        )
    }

    @Test
    fun `updates preserve monotonic updated_at on edit status and close`() {
        val (scopeId, reportId) = seedReportFixture()
        val futureUpdatedAt = Instant.now().plusSeconds(3600)
        jdbcTemplate.update(
            "UPDATE complaints SET updated_at = ? WHERE id = ?",
            Timestamp.from(futureUpdatedAt),
            reportId,
        )
        val storedFuture = storedUpdatedAt(reportId)

        val (editProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/$reportId/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v1\"")
            header(AdminStepUpService.HEADER, editProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"type":"TECHNICAL","subject":"Updated","body":"Updated body"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(reportId))

        val (statusProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/$reportId/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v2\"")
            header(AdminStepUpService.HEADER, statusProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_PROGRESS"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(reportId))

        val (closeProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/$reportId/closure?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v3\"")
            header(AdminStepUpService.HEADER, closeProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"Done"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(reportId))
    }

    @Test
    fun `post-consumption admin moderation errors emit single consumed step-up headers without duplicates`() {
        val (scopeId, reportId) = seedReportFixture()

        val (badEditProof, badEditGrant) = issueComplaintStepUp()
        val validationResp = mockMvc.patch("/api/v1/admin/complaints/$reportId/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v1\"")
            header(AdminStepUpService.HEADER, badEditProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"body":"Missing subject and type for report"}"""
        }.andExpect {
            status { isBadRequest() }
            jsonPath("$.errors[0].code") { value("VALIDATION_FAILED") }
        }.andReturn().response
        assertEquals(listOf("1"), validationResp.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertEquals(listOf("true"), validationResp.getHeaders(AdminStepUpService.CONSUMED_HEADER))
        assertEquals(listOf(badEditGrant), validationResp.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER))

        val sharedKey = UUID.randomUUID()
        val (editProof, editGrant) = issueComplaintStepUp()
        val editResp = mockMvc.patch("/api/v1/admin/complaints/$reportId/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, sharedKey.toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v1\"")
            header(AdminStepUpService.HEADER, editProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"type":"TECHNICAL","subject":"Updated","body":"Updated body"}"""
        }.andExpect { status { isOk() } }.andReturn().response
        assertEquals(listOf("1"), editResp.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertEquals(listOf("true"), editResp.getHeaders(AdminStepUpService.CONSUMED_HEADER))
        assertEquals(listOf(editGrant), editResp.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER))

        val (reusedProof, reusedGrant) = issueComplaintStepUp()
        val reusedResp = mockMvc.patch("/api/v1/admin/complaints/$reportId/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, sharedKey.toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$reportId-v2\"")
            header(AdminStepUpService.HEADER, reusedProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_PROGRESS"}"""
        }.andExpect {
            status { isConflict() }
            jsonPath("$.errors[0].code") { value("IDEMPOTENCY_KEY_REUSED") }
        }.andReturn().response
        assertEquals(listOf("1"), reusedResp.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertEquals(listOf("true"), reusedResp.getHeaders(AdminStepUpService.CONSUMED_HEADER))
        assertEquals(listOf(reusedGrant), reusedResp.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER))
    }

    private fun storedUpdatedAt(id: UUID): Instant = jdbcTemplate.queryForObject(
        "SELECT updated_at FROM complaints WHERE id = ?",
        Timestamp::class.java,
        id,
    )!!.toInstant()

    private fun bootstrapScopeId(): String {
        val response = mockMvc.get("/api/v1/installations/bootstrap").andExpect {
            status { isOk() }
        }.andReturn().response
        return objectMapper.readTree(response.contentAsString).get("dataScopeId").asText()
    }

    private fun enrollAndMintBearer(scopeId: String, secret: String = "s".repeat(48)): String {
        val installationId = UUID.randomUUID()
        mockMvc.post("/api/v1/installations") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf(
                    "installationId" to installationId.toString(),
                    "secret" to secret,
                    "platform" to "ANDROID",
                    "expectedDataScopeId" to scopeId,
                ),
            )
        }.andExpect { status { isCreated() } }
        val sessionResp = mockMvc.post("/api/v1/installations/session") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf("installationId" to installationId.toString(), "secret" to secret, "expectedDataScopeId" to scopeId),
            )
        }.andExpect { status { isOk() } }.andReturn().response
        return objectMapper.readTree(sessionResp.contentAsString).get("accessToken").asText()
    }

    private fun seedReportFixture(): Pair<String, UUID> {
        val scopeUuid = UUID.randomUUID()
        val instId = UUID.randomUUID()
        val now = Instant.parse("2026-09-20T12:00:00Z")
        jdbcTemplate.update(
            """
            INSERT INTO complaint_installations
                (installation_id, data_scope_id, platform, secret_hash, credential_version, status, created_at, updated_at)
            VALUES (?, ?, 'ANDROID', '{noop}secret', 1, 'ACTIVE', ?, ?)
            """.trimIndent(),
            instId,
            scopeUuid,
            Timestamp.from(now),
            Timestamp.from(now),
        )
        val reportId = UUID.randomUUID()
        jdbcTemplate.update(
            """
            INSERT INTO complaints (
                id, data_scope_id, kind, status, ownership, owner_reference, type, subject, body,
                app_version, platform, os_version, manufacturer, device_model, version, created_at, updated_at
            ) VALUES (?, ?, 'REPORT', 'OPEN', 'INSTALLATION', ?, 'TECHNICAL', 'Bug One', 'Body text', '2.4.1', 'ANDROID', '15', 'OEM', 'Model', 1, ?, ?)
            """.trimIndent(),
            reportId,
            scopeUuid,
            instId,
            Timestamp.from(now),
            Timestamp.from(now),
        )
        return scopeUuid.toString() to reportId
    }

    private fun reportPayload(id: UUID): String = objectMapper.writeValueAsString(
        mapOf(
            "id" to id.toString(),
            "type" to "TECHNICAL",
            "subject" to "Images fail to load",
            "body" to "Chapter images stay blank on Wi-Fi.",
            "metadata" to mapOf("appVersion" to "2.4.1", "osVersion" to "15", "manufacturer" to "Samsung", "deviceModel" to "Galaxy S24"),
        ),
    )

    private fun replyPayload(id: UUID, body: String): String = objectMapper.writeValueAsString(
        mapOf(
            "id" to id.toString(),
            "body" to body,
            "metadata" to mapOf("appVersion" to "2.4.1", "osVersion" to "15", "manufacturer" to "Samsung", "deviceModel" to "Galaxy S24"),
        ),
    )

    private fun issueComplaintStepUp(): Pair<String, String> {
        val response = mockMvc.post("/api/v1/admin/step-up") {
            header("Authorization", "Bearer $adminToken")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf("password" to ADMIN_PASSWORD, "scope" to AdminStepUpService.COMPLAINT_MODERATION_MUTATION_SCOPE),
            )
        }.andExpect { status { isOk() } }.andReturn().response
        val token = objectMapper.readTree(response.contentAsString).get("token").asText()
        val grantId = requireNotNull(response.getHeader(AdminStepUpService.GRANT_ID_HEADER))
        return token to grantId
    }
}
