package me.manga.kira.backend.sourceconfig.admin

import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

class SourcePreviewIT : AbstractAdminSourceIT() {
    @Test
    fun `preview executes the shared engine against an inert response fixture`() {
        val source = SourceConfigFixtures.validGenericSource("Previewed")
        val pending =
            mockMvc.post("/api/v1/admin/source-preview") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content =
                    objectMapper.writeValueAsString(
                        mapOf(
                            "sourceJson" to toJson(source),
                            "operation" to "search",
                            "page" to 3,
                            "query" to "safe query",
                            "responseStatus" to 200,
                            "responseBody" to """{"items":[]}""",
                        ),
                    )
            }.andExpect {
                request { asyncStarted() }
            }.andReturn()
        mockMvc
            .perform(asyncDispatch(pending))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.request.url").value("https://example.com/search?q=safe%20query&page=3"))
            .andExpect(jsonPath("$.request.method").value("GET"))
            .andExpect(jsonPath("$.request.headerNames").isArray)
            .andExpect(jsonPath("$.output").isArray)
    }

    @Test
    fun `preview rejects non generic source without executing`() {
        val pending =
            mockMvc.post("/api/v1/admin/source-preview") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content =
                    objectMapper.writeValueAsString(
                        mapOf(
                            "sourceJson" to toJson(SourceConfigFixtures.validLegacySource("LegacyPreview")),
                            "operation" to "home",
                        ),
                    )
            }.andExpect {
                request { asyncStarted() }
            }.andReturn()
        mockMvc
            .perform(asyncDispatch(pending))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.errors[0].code").value("NON_GENERIC_PREVIEW_FORBIDDEN"))
    }

    @Test
    fun `preview accepts response fixtures larger than the 256 KiB default filter cap`() {
        val source = SourceConfigFixtures.validGenericSource("LargePreview")
        val paddedBody = """{"items":[],"padding":"${"a".repeat(350 * 1024)}"}"""
        val pending =
            mockMvc.post("/api/v1/admin/source-preview") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content =
                    objectMapper.writeValueAsString(
                        mapOf(
                            "sourceJson" to toJson(source),
                            "operation" to "home",
                            "page" to 1,
                            "responseStatus" to 200,
                            "responseBody" to paddedBody,
                        ),
                    )
            }.andExpect {
                request { asyncStarted() }
            }.andReturn()
        mockMvc
            .perform(asyncDispatch(pending))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.success").value(true))
            .andExpect(jsonPath("$.output").isArray)
    }

    @Test
    fun `preview rejects out-of-range responseStatus`() {
        val source = SourceConfigFixtures.validGenericSource("StatusBounds")
        listOf(99, 600).forEach { invalidStatus ->
            mockMvc.post("/api/v1/admin/source-preview") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content =
                    objectMapper.writeValueAsString(
                        mapOf(
                            "sourceJson" to toJson(source),
                            "operation" to "home",
                            "responseStatus" to invalidStatus,
                        ),
                    )
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.errors[0].path") { value("responseStatus") }
            }
        }
    }

    @Test
    fun `preview rejects sources exceeding ComplexityRules limits with 422`() {
        val headers = (1..257).associate { "X-Header-$it" to "v" }
        val complex = SourceConfigFixtures.validGenericSource("ComplexPreview").copy(headers = headers)
        val pending =
            mockMvc.post("/api/v1/admin/source-preview") {
                header("Authorization", "Bearer $adminToken")
                contentType = MediaType.APPLICATION_JSON
                content =
                    objectMapper.writeValueAsString(
                        mapOf(
                            "sourceJson" to toJson(complex),
                            "operation" to "home",
                            "responseStatus" to 200,
                            "responseBody" to """{"items":[]}""",
                        ),
                    )
            }.andExpect {
                request { asyncStarted() }
            }.andReturn()
        mockMvc
            .perform(asyncDispatch(pending))
            .andExpect(status().isUnprocessableEntity)
            .andExpect(jsonPath("$.errors[0].code").value("SOURCE_COMPLEXITY_EXCEEDED"))
    }
}
