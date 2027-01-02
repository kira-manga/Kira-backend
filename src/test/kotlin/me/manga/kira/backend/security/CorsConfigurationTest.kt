package me.manga.kira.backend.security

import me.manga.kira.backend.config.KiraSecurityProperties
import me.manga.kira.backend.sourceconfig.api.AdminHistoryParameters
import me.manga.kira.backend.tutorial.api.AdminTutorialController
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest

class CorsConfigurationTest {
    @Test
    fun `cors policy allows Admin Studio methods request headers and exposes pagination and step-up headers`() {
        val config = SecurityConfig(MockEnvironment())
        val source = config.corsConfigurationSource(KiraSecurityProperties(allowedOrigins = listOf("https://admin.example.com")))
        val request = MockHttpServletRequest("OPTIONS", "/api/v1/admin/sources")
        val cors = requireNotNull(source.getCorsConfiguration(request))

        assertEquals(listOf("https://admin.example.com"), cors.allowedOrigins)
        assertTrue(cors.allowedMethods!!.containsAll(listOf("GET", "POST", "PUT", "DELETE", "OPTIONS")))
        assertTrue(
            cors.allowedHeaders!!.containsAll(
                listOf(
                    "Authorization",
                    "Content-Type",
                    "If-None-Match",
                    "If-Match",
                    "X-Request-Id",
                    AdminStepUpService.HEADER,
                    "X-Kira-Bootstrap-Confirmation",
                    "X-Kira-Reconciliation-Confirmation",
                ),
            ),
        )
        assertTrue(
            cors.exposedHeaders!!.containsAll(
                listOf(
                    "ETag",
                    AdminHistoryParameters.NEXT_BEFORE_HEADER,
                    AdminStepUpService.GRANT_ID_HEADER,
                    AdminTutorialController.TOTAL_COUNT_HEADER,
                ),
            ),
        )
    }
}
