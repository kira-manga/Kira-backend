package me.manga.kira.backend.sourceconfig.admin

import me.manga.kira.backend.KiraBackendApplication
import me.manga.kira.backend.config.KiraClientCatalogProperties
import me.manga.kira.backend.sourceconfig.SourceConfigFixtures
import me.manga.kira.backend.support.AbstractIntegrationTest
import me.manga.kira.backend.support.JwtTestSupport
import me.manga.kira.backend.user.domain.Role
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.UUID

class AdminLatestManifestIT : AbstractAdminSourceIT() {
    override val bootstrapCatalogBeforeEach: Boolean = true

    @Autowired
    private lateinit var environment: Environment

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

    @Test
    fun `admin latest manifest bypasses client cohort pinning while public manifest serves pinned revision`() {
        assertEquals(100L, latestPointer())

        val pinnedApi = "AdminLatestManifestPinned"
        createSource(SourceConfigFixtures.validGenericSource(pinnedApi)).andExpect { status { isCreated() } }
        publish(pinnedApi, 1).andExpect { status { isOk() } }
        assertEquals(101L, latestPointer())

        val latestApi = "AdminLatestManifestNewest"
        createSource(SourceConfigFixtures.validGenericSource(latestApi)).andExpect { status { isCreated() } }
        publish(latestApi, 1).andExpect { status { isOk() } }
        assertEquals(102L, latestPointer())

        val baselineDocChecksum = documentChecksum(100L)
        val baselineManifestChecksum = manifestChecksum(100L)
        val pinnedDocChecksum = documentChecksum(101L)
        val pinnedManifestChecksum = manifestChecksum(101L)

        startPinnedContext(
            baselineDocChecksum = baselineDocChecksum,
            baselineManifestChecksum = baselineManifestChecksum,
            pinnedDocChecksum = pinnedDocChecksum,
            pinnedManifestChecksum = pinnedManifestChecksum,
        ).use { context ->
            assertTrue(context.getBean(KiraClientCatalogProperties::class.java).enabled)
            val servletContext = assertInstanceOf(ServletWebServerApplicationContext::class.java, context)
            val pinnedMvc = MockMvcBuilders.webAppContextSetup(servletContext)
                .apply<DefaultMockMvcBuilder>(springSecurity())
                .build()

            // Public v2 manifest without appVersion falls back to baseline revision 100.
            pinnedMvc.get("/api/v2/source-config/manifest").andExpect {
                status { isOk() }
                header { string("X-Config-Revision", "100") }
            }

            // Public v2 manifest for pinned appVersion 2.1.0 serves pinned revision 101.
            pinnedMvc.get("/api/v2/source-config/manifest") {
                param("appVersion", "2.1.0")
            }.andExpect {
                status { isOk() }
                header { string("X-Config-Revision", "101") }
            }

            // Admin latest manifest bypasses cohort pinning and serves authoritative latest revision 102.
            val adminResp = pinnedMvc.get("/api/v1/admin/documents/latest/manifest") {
                header("Authorization", "Bearer $adminToken")
            }.andExpect {
                status { isOk() }
                header { string("X-Config-Revision", "102") }
                header { string(HttpHeaders.CACHE_CONTROL, "no-store, no-transform") }
                header { exists(HttpHeaders.ETAG) }
                header { exists("X-Config-Signature") }
            }.andReturn().response

            val parsed = objectMapper.readTree(adminResp.contentAsByteArray)
            assertEquals(102L, parsed.get("catalogRevision").asLong())
        }
    }

    private fun startPinnedContext(baseDoc: String, baseManifest: String, pinDoc: String, pinManifest: String) =
        SpringApplicationBuilder(KiraBackendApplication::class.java)
            .web(WebApplicationType.SERVLET)
            .registerShutdownHook(false)
            .run(
                "--spring.profiles.active=test",
                "--spring.datasource.url=${AbstractIntegrationTest.postgres.jdbcUrl}",
                "--spring.datasource.username=${AbstractIntegrationTest.postgres.username}",
                "--spring.datasource.password=${AbstractIntegrationTest.postgres.password}",
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--spring.datasource.hikari.minimum-idle=1",
                "--spring.flyway.enabled=true",
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--kira.admin.seed-enabled=false",
                "--kira.tutorial.seed-enabled=false",
                "--kira.tutorial.media-directory=${environment.getRequiredProperty("kira.tutorial.media-directory")}",
                "--kira.security.jwt-secret=${JwtTestSupport.TEST_JWT_SECRET_BASE64}",
                "--kira.security.throttle.backend=memory",
                "--kira.security.throttle.instance-count=1",
                "--kira.signing.enabled=true",
                "--kira.signing.active-key-id=${environment.getRequiredProperty("kira.signing.active-key-id")}",
                "--kira.signing.private-key=${environment.getRequiredProperty("kira.signing.private-key")}",
                "--kira.signing.verification-keys[0].key-id=${environment.getRequiredProperty("kira.signing.verification-keys[0].key-id")}",
                "--kira.signing.verification-keys[0].public-key=${environment.getRequiredProperty("kira.signing.verification-keys[0].public-key")}",
                "--kira.client-catalog.enabled=true",
                "--kira.client-catalog.baseline.revision=100",
                "--kira.client-catalog.baseline.document-checksum=$baseDoc",
                "--kira.client-catalog.baseline.manifest-checksum=$baseManifest",
                "--kira.client-catalog.pinned-versions[0].app-version=2.1.0",
                "--kira.client-catalog.pinned-versions[0].snapshot.revision=101",
                "--kira.client-catalog.pinned-versions[0].snapshot.document-checksum=$pinDoc",
                "--kira.client-catalog.pinned-versions[0].snapshot.manifest-checksum=$pinManifest",
            )

    private fun documentChecksum(revision: Long): String = requireNotNull(
        jdbcTemplate.queryForObject(
            "SELECT checksum FROM published_documents WHERE document_revision = ?",
            String::class.java,
            revision,
        ),
    )

    private fun manifestChecksum(revision: Long): String = requireNotNull(
        jdbcTemplate.queryForObject(
            "SELECT checksum FROM published_source_catalogs WHERE catalog_revision = ?",
            String::class.java,
            revision,
        ),
    )
}
