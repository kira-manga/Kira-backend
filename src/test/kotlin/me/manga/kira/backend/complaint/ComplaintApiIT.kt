package me.manga.kira.backend.complaint

import me.manga.kira.backend.complaint.api.ComplaintWireSupport
import me.manga.kira.backend.complaint.application.ComplaintIdempotencyRetentionService
import me.manga.kira.backend.complaint.domain.ComplaintFingerprints
import me.manga.kira.backend.complaint.domain.ComplaintType
import me.manga.kira.backend.security.AdminStepUpService
import me.manga.kira.backend.sourceconfig.admin.AbstractAdminSourceIT
import me.manga.kira.backend.user.domain.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

class ComplaintApiIT : AbstractAdminSourceIT() {
    @Autowired
    private lateinit var idempotencyRetention: ComplaintIdempotencyRetentionService

    @Test
    fun `installation bootstrap enrollment session report reply edit and status contract`() {
        val scopeId = bootstrapScopeId()
        val scopeUuid = UUID.fromString(scopeId)
        val noticeId = insertNotice(scopeUuid, Instant.parse("2026-09-01T00:00:00Z"), "privacy.retention.notice")
        val (installationId, secret, bearer) = enrollAndMintSession(scopeId)

        val reportId = UUID.randomUUID()
        val createKey = UUID.randomUUID()
        val createBody = reportPayload(reportId)
        val tagV1 = "\"complaint-$reportId-v1\""
        repeat(2) {
            mockMvc.post("/api/v1/complaints") {
                header("Authorization", "Bearer $bearer")
                header(ComplaintWireSupport.IDEMPOTENCY_HEADER, createKey.toString())
                contentType = MediaType.APPLICATION_JSON
                content = createBody
            }.andExpect {
                status { isCreated() }
                header { string(HttpHeaders.LOCATION, "/api/v1/complaints/$reportId") }
                header { string(HttpHeaders.ETAG, tagV1) }
                jsonPath("$.id") { value(reportId.toString()) }
                jsonPath("$.version") { value(1) }
            }
        }

        val fingerprint = ComplaintFingerprints.ownerCreate(
            scopeUuid, reportId, ComplaintType.TECHNICAL, "Images fail to load",
            "Chapter images stay blank on Wi-Fi.", "2.4.1", "15", "Samsung", "Galaxy S24",
        )
        mockMvc.post("/api/v1/complaint-operations/status") {
            header("Authorization", "Bearer $bearer")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf(
                    "operation" to "OWNER_CREATE",
                    "key" to createKey.toString(),
                    "targetIds" to listOf(reportId.toString()),
                    "fingerprint" to fingerprint,
                ),
            )
        }.andExpect {
            status { isOk() }
            jsonPath("$.outcome") { value("APPLIED") }
            jsonPath("$.originalStatus") { value(201) }
            jsonPath("$.etag") { value(tagV1) }
        }

        val noticeReplyId = UUID.randomUUID()
        mockMvc.post("/api/v1/complaints/$noticeId/replies") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = replyPayload(noticeReplyId, "Question about retention notice.")
        }.andExpect { status { isCreated() } }

        mockMvc.get("/api/v1/complaints?limit=50") { header("Authorization", "Bearer $bearer") }.andExpect {
            status { isOk() }
            jsonPath("$.notices.length()") { value(1) }
            jsonPath("$.items.length()") { value(2) }
        }
        mockMvc.patch("/api/v1/complaints/$reportId/content") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, tagV1)
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("subject" to "Images stall", "body" to "Updated detail."))
        }.andExpect {
            status { isOk() }
            header { string(HttpHeaders.ETAG, "\"complaint-$reportId-v2\"") }
            jsonPath("$.version") { value(2) }
        }
        mockMvc.delete("/api/v1/complaints/$noticeReplyId") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-$noticeReplyId-v1\"")
        }.andExpect { status { isNoContent() } }

        verifyDeleteAllTerminal(installationId, secret, scopeId)
    }

    @Test
    fun `admin complaint search stats detail enforce auth contract and cursor pagination`() {
        val fixture = seedAdminFixture()
        val scopeId = fixture.scopeId.toString()

        mockMvc.get("/api/v1/admin/complaints/stats?dataScopeId=$scopeId") {
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
        }.andExpect {
            status { isUnauthorized() }
            header { string(ComplaintWireSupport.CONTRACT_HEADER, "1") }
            header { string(HttpHeaders.WWW_AUTHENTICATE, ComplaintWireSupport.BEARER_CHALLENGE) }
            jsonPath("$.errors[0].code") { value("UNAUTHORIZED") }
        }
        val normalUser = users.create("complaint-user-${UUID.randomUUID()}@test.local", "{noop}unused", Role.USER)
        mockMvc.get("/api/v1/admin/complaints/stats?dataScopeId=$scopeId") {
            header("Authorization", "Bearer ${jwtService.issue(normalUser).value}")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.errors[0].code") { value("FORBIDDEN") }
        }

        val statsJson = mockMvc.get("/api/v1/admin/complaints/stats?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
        }.andExpect {
            status { isOk() }
            header { doesNotExist(HttpHeaders.ETAG) }
            jsonPath("$.total") { value(3) }
            jsonPath("$.byStatus.length()") { value(7) }
            jsonPath("$.byType.length()") { value(7) }
            jsonPath("$.byOwnership.length()") { value(2) }
            jsonPath("$.appVersions.otherCount") { value(0) }
        }.andReturn().response.contentAsString
        assertEquals(2L, objectMapper.readTree(statsJson)["byOwnership"][0]["count"].longValue())

        val page1 = mockMvc.post("/api/v1/admin/complaints/search") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("dataScopeId" to scopeId, "limit" to 2))
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
        }.andReturn().response.contentAsString
        val cursor = objectMapper.readTree(page1).get("nextCursor").asText()
        assertTrue(cursor.startsWith("v1."))

        mockMvc.post("/api/v1/admin/complaints/search") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(mapOf("dataScopeId" to scopeId, "limit" to 2, "cursor" to cursor))
        }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(fixture.noticeId.toString()) }
            jsonPath("$.nextCursor") { value(null) }
        }
        mockMvc.get("/api/v1/admin/complaints/${fixture.report1}?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
        }.andExpect {
            status { isOk() }
            header { string(HttpHeaders.ETAG, "\"complaint-${fixture.report1}-v1\"") }
        }
        mockMvc.get("/api/v1/admin/complaints/${fixture.noticeId}?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
        }.andExpect {
            status { isOk() }
            header { doesNotExist(HttpHeaders.ETAG) }
        }
    }

    @Test
    fun `admin complaint moderation enforces scoped step-up and atomic batch semantics`() {
        val fixture = seedAdminFixture()
        val scopeId = fixture.scopeId.toString()

        // Source-scoped step-up is rejected for complaint moderation without consuming it.
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
            header(AdminStepUpService.HEADER, issueStepUp())
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_PROGRESS"}"""
        }.andExpect {
            status { isUnauthorized() }
            header { string(HttpHeaders.WWW_AUTHENTICATE, ComplaintWireSupport.BEARER_CHALLENGE) }
            header { doesNotExist(AdminStepUpService.CONSUMED_HEADER) }
            jsonPath("$.errors[0].code") { value("ADMIN_STEP_UP_REQUIRED") }
        }

        val (statusProof, statusGrant) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
            header(AdminStepUpService.HEADER, statusProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_PROGRESS"}"""
        }.andExpect {
            status { isOk() }
            header { string(HttpHeaders.ETAG, "\"complaint-${fixture.report1}-v2\"") }
            header { string(AdminStepUpService.CONSUMED_HEADER, "true") }
            header { string(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, statusGrant) }
        }

        // Stale precondition still emits consumed grant receipt headers.
        val (staleProof, staleGrant) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
            header(AdminStepUpService.HEADER, staleProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"type":"TECHNICAL","subject":"Edited","body":"Edited body"}"""
        }.andExpect {
            status { isPreconditionFailed() }
            header { string(AdminStepUpService.CONSUMED_HEADER, "true") }
            header { string(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, staleGrant) }
            jsonPath("$.errors[0].code") { value("PRECONDITION_FAILED") }
        }

        val (closeProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/closure?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v2\"")
            header(AdminStepUpService.HEADER, closeProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"Resolved in 2.4.2"}"""
        }.andExpect {
            status { isOk() }
            header { string(HttpHeaders.ETAG, "\"complaint-${fixture.report1}-v3\"") }
        }

        verifyAtomicBatchAndDelete(fixture)
    }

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

        val (_, _, bearer) = enrollAndMintSession(scopeId, secret = "b".repeat(72))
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

        // Replying to a REPLY must be rejected with 409 COMPLAINT_INVALID_TRANSITION.
        mockMvc.post("/api/v1/complaints/$firstReplyId/replies") {
            header("Authorization", "Bearer $bearer")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = replyPayload(UUID.randomUUID(), "Nested reply.")
        }.andExpect {
            status { isConflict() }
            jsonPath("$.errors[0].code") { value("COMPLAINT_INVALID_TRANSITION") }
        }

        // Close the report as admin, then verify replying to the CLOSED report is rejected.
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
        val (_, _, bearer) = enrollAndMintSession(scopeId)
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

        // Reusing the expired key for a new report replaces the expired row atomically.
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

        // Expire the key again and confirm bounded scheduled cleanup deletes it.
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
        val fixture = seedAdminFixture()
        val scopeId = fixture.scopeId.toString()
        val futureUpdatedAt = Instant.now().plusSeconds(3600)
        jdbcTemplate.update(
            "UPDATE complaints SET updated_at = ? WHERE id = ?",
            Timestamp.from(futureUpdatedAt),
            fixture.report1,
        )
        val storedFuture = jdbcTemplate.queryForObject(
            "SELECT updated_at FROM complaints WHERE id = ?",
            Timestamp::class.java,
            fixture.report1,
        )!!.toInstant()

        val (editProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
            header(AdminStepUpService.HEADER, editProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"type":"TECHNICAL","subject":"Updated","body":"Updated body"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(fixture.report1))

        val (statusProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v2\"")
            header(AdminStepUpService.HEADER, statusProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"status":"IN_PROGRESS"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(fixture.report1))

        val (closeProof, _) = issueComplaintStepUp()
        mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/closure?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v3\"")
            header(AdminStepUpService.HEADER, closeProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"Done"}"""
        }.andExpect { status { isOk() } }
        assertEquals(storedFuture, storedUpdatedAt(fixture.report1))
    }

    @Test
    fun `post-consumption admin moderation errors emit single consumed step-up headers without duplicates`() {
        val fixture = seedAdminFixture()
        val scopeId = fixture.scopeId.toString()

        // 1) Post-consumption VALIDATION_FAILED (body-only edit on a REPORT).
        val (badEditProof, badEditGrant) = issueComplaintStepUp()
        val validationResp = mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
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

        // 2) Success response emits strictly single header values (no duplicates).
        val sharedKey = UUID.randomUUID()
        val (editProof, editGrant) = issueComplaintStepUp()
        val editResp = mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/content?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, sharedKey.toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v1\"")
            header(AdminStepUpService.HEADER, editProof)
            contentType = MediaType.APPLICATION_JSON
            content = """{"type":"TECHNICAL","subject":"Updated","body":"Updated body"}"""
        }.andExpect { status { isOk() } }.andReturn().response
        assertEquals(listOf("1"), editResp.getHeaders(ComplaintWireSupport.CONTRACT_HEADER))
        assertEquals(listOf("true"), editResp.getHeaders(AdminStepUpService.CONSUMED_HEADER))
        assertEquals(listOf(editGrant), editResp.getHeaders(AdminStepUpService.CONSUMED_GRANT_ID_HEADER))

        // 3) Post-consumption IDEMPOTENCY_KEY_REUSED emits strictly single consumed headers.
        val (reusedProof, reusedGrant) = issueComplaintStepUp()
        val reusedResp = mockMvc.patch("/api/v1/admin/complaints/${fixture.report1}/status?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, sharedKey.toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report1}-v2\"")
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

    private fun verifyAtomicBatchAndDelete(fixture: AdminFixture) {
        val scopeId = fixture.scopeId.toString()
        val (badBatchProof, _) = issueComplaintStepUp()
        mockMvc.post("/api/v1/admin/complaints/batch?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(AdminStepUpService.HEADER, badBatchProof)
            contentType = MediaType.APPLICATION_JSON
            content = batchStatusBody(listOf(fixture.report1 to 99L, fixture.report2 to 1L))
        }.andExpect { status { isPreconditionFailed() } }
        assertEquals("OPEN", jdbcTemplate.queryForObject("SELECT status FROM complaints WHERE id = ?", String::class.java, fixture.report2))

        val (batchProof, batchGrant) = issueComplaintStepUp()
        val sortedTargets = listOf(fixture.report1 to 3L, fixture.report2 to 1L).sortedBy { it.first.toString() }
        val batchResp = mockMvc.post("/api/v1/admin/complaints/batch?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(AdminStepUpService.HEADER, batchProof)
            contentType = MediaType.APPLICATION_JSON
            content = batchStatusBody(sortedTargets)
        }.andExpect {
            status { isOk() }
            header { string(AdminStepUpService.CONSUMED_HEADER, "true") }
            header { string(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, batchGrant) }
            header { doesNotExist(HttpHeaders.ETAG) }
        }.andReturn().response.contentAsString
        val items = objectMapper.readTree(batchResp)["items"]
        assertEquals(sortedTargets[0].first.toString(), items[0]["id"].asText())
        assertEquals(sortedTargets[0].second + 1L, items[0]["version"].longValue())

        val (deleteProof, deleteGrant) = issueComplaintStepUp()
        mockMvc.delete("/api/v1/admin/complaints/${fixture.report2}?dataScopeId=$scopeId") {
            header("Authorization", "Bearer $adminToken")
            header(ComplaintWireSupport.CONTRACT_HEADER, "1")
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            header(HttpHeaders.IF_MATCH, "\"complaint-${fixture.report2}-v2\"")
            header(AdminStepUpService.HEADER, deleteProof)
        }.andExpect {
            status { isNoContent() }
            header { string(AdminStepUpService.CONSUMED_HEADER, "true") }
            header { string(AdminStepUpService.CONSUMED_GRANT_ID_HEADER, deleteGrant) }
        }
        assertFalse(jdbcTemplate.queryForObject("SELECT EXISTS (SELECT 1 FROM complaints WHERE id = ?)", Boolean::class.java, fixture.report2) == true)
        assertNotNull(jdbcTemplate.queryForObject("SELECT id FROM complaints WHERE id = ?", UUID::class.java, fixture.report1))
        assertNull(jdbcTemplate.queryForList("SELECT id FROM complaints WHERE id = ?", UUID::class.java, fixture.report2).firstOrNull())
    }

    private fun bootstrapScopeId(): String {
        val response = mockMvc.get("/api/v1/installations/bootstrap").andExpect {
            status { isOk() }
            header { string(ComplaintWireSupport.CONTRACT_HEADER, "1") }
            header { string(HttpHeaders.CACHE_CONTROL, "no-store, no-transform") }
            header { doesNotExist(HttpHeaders.ETAG) }
            jsonPath("$.contractVersion") { value(1) }
        }.andReturn().response
        return objectMapper.readTree(response.contentAsString).get("dataScopeId").asText()
    }

    private fun enrollAndMintSession(scopeId: String, secret: String = "s".repeat(48)): Triple<UUID, String, String> {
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
        }.andExpect {
            status { isCreated() }
            header { string(HttpHeaders.LOCATION, "/api/v1/installations/me") }
            jsonPath("$.expiresInSeconds") { value(900) }
        }
        val sessionResp = mockMvc.post("/api/v1/installations/session") {
            contentType = MediaType.APPLICATION_JSON
            content = objectMapper.writeValueAsString(
                mapOf("installationId" to installationId.toString(), "secret" to secret, "expectedDataScopeId" to scopeId),
            )
        }.andExpect { status { isOk() } }.andReturn().response
        val bearer = objectMapper.readTree(sessionResp.contentAsString).get("accessToken").asText()
        return Triple(installationId, secret, bearer)
    }

    private fun verifyDeleteAllTerminal(installationId: UUID, secret: String, scopeId: String) {
        val deleteBody = objectMapper.writeValueAsString(
            mapOf(
                "installationId" to installationId.toString(),
                "secret" to secret,
                "credentialVersion" to 1,
                "dataScopeId" to scopeId,
            ),
        )
        mockMvc.post("/api/v1/installations/delete-all") {
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = deleteBody
        }.andExpect { status { isNoContent() } }

        mockMvc.post("/api/v1/installations/delete-all") {
            header(ComplaintWireSupport.IDEMPOTENCY_HEADER, UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = deleteBody
        }.andExpect {
            status { isGone() }
            jsonPath("$.errors[0].code") { value("INSTALLATION_DELETED") }
        }
    }

    private fun seedAdminFixture(): AdminFixture {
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
        val report1 = insertReport(scopeUuid, instId, "TECHNICAL", "Bug One", "ANDROID", now.minusSeconds(30))
        val report2 = insertReport(scopeUuid, instId, "FEATURES", "Feature Two", "IOS", now.minusSeconds(10))
        val noticeId = insertNotice(scopeUuid, now.minusSeconds(300), "privacy.notice")
        return AdminFixture(scopeUuid, report1, report2, noticeId)
    }

    private fun insertReport(scope: UUID, owner: UUID, type: String, subject: String, platform: String, at: Instant): UUID {
        val id = UUID.randomUUID()
        jdbcTemplate.update(
            """
            INSERT INTO complaints (
                id, data_scope_id, kind, status, ownership, owner_reference, type, subject, body,
                app_version, platform, os_version, manufacturer, device_model, version, created_at, updated_at
            ) VALUES (?, ?, 'REPORT', 'OPEN', 'INSTALLATION', ?, ?, ?, 'Body text', '2.4.1', ?, '15', 'OEM', 'Model', 1, ?, ?)
            """.trimIndent(),
            id,
            scope,
            owner,
            type,
            subject,
            platform,
            Timestamp.from(at),
            Timestamp.from(at),
        )
        return id
    }

    private fun insertNotice(scope: UUID, at: Instant, key: String): UUID {
        val id = UUID.randomUUID()
        jdbcTemplate.update(
            """
            INSERT INTO complaints (id, data_scope_id, kind, status, ownership, notice_key, version, created_at, updated_at)
            VALUES (?, ?, 'NOTICE', 'PINNED', 'SYSTEM', ?, 1, ?, ?)
            """.trimIndent(),
            id,
            scope,
            key,
            Timestamp.from(at),
            Timestamp.from(at),
        )
        return id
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

    private fun batchStatusBody(targets: List<Pair<UUID, Long>>): String = objectMapper.writeValueAsString(
        mapOf(
            "action" to "STATUS",
            "status" to "PLANNED",
            "targets" to targets.map { (id, ver) -> mapOf("id" to id.toString(), "actionTag" to "\"complaint-$id-v$ver\"") },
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

    private data class AdminFixture(val scopeId: UUID, val report1: UUID, val report2: UUID, val noticeId: UUID)
}
