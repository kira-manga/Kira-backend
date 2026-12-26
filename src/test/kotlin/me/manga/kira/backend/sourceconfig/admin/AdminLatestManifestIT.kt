package me.manga.kira.backend.sourceconfig.admin

import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.user.domain.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.get
import java.util.UUID

class AdminLatestManifestIT : AbstractAdminSourceIT() {
    override val bootstrapCatalogBeforeEach: Boolean = true

    @Test
    fun `admin latest manifest requires ADMIN supports 304 and returns authoritative latest revision`() {
        val initialRevision = latestPointer()
        assertEquals(100L, initialRevision)

        // Publish a newer revision (101) and confirm admin latest manifest serves it immediately.
        val api = "AdminLatestManifestSource"
        createSource(SourceConfigFixtures.validGenericSource(api)).andExpect { status { isCreated() } }
        publish(api, 1).andExpect { status { isOk() } }
        val latestRevision = latestPointer()
        assertEquals(101L, latestRevision)

        // Admin latest manifest requires ADMIN auth.
        mockMvc.get("/api/v1/admin/documents/latest/manifest").andExpect { status { isUnauthorized() } }
        val user = users.create("manifest-user-${UUID.randomUUID()}@test.local", "{noop}unused", Role.USER)
        val userToken = jwtService.issue(user).value
        mockMvc.get("/api/v1/admin/documents/latest/manifest") {
            header("Authorization", "Bearer $userToken")
        }.andExpect { status { isForbidden() } }

        // Authenticated ADMIN sees authoritative latest revision 101 with no-store and ETag/304.
        val response = mockMvc.get("/api/v1/admin/documents/latest/manifest") {
            header("Authorization", "Bearer $adminToken")
        }.andExpect {
            status { isOk() }
            header { string("X-Config-Revision", "101") }
            header { string(HttpHeaders.CACHE_CONTROL, "no-store, no-transform") }
            header { exists(HttpHeaders.ETAG) }
            header { exists("X-Config-Signature") }
        }.andReturn().response

        val etag = requireNotNull(response.getHeader(HttpHeaders.ETAG))
        val parsed = objectMapper.readTree(response.contentAsByteArray)
        assertEquals(101L, parsed.get("catalogRevision").asLong())

        mockMvc.get("/api/v1/admin/documents/latest/manifest") {
            header("Authorization", "Bearer $adminToken")
            header(HttpHeaders.IF_NONE_MATCH, etag)
        }.andExpect {
            status { isNotModified() }
            header { string("X-Config-Revision", "101") }
        }
    }
}
