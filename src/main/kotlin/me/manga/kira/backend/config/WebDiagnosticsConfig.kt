package me.manga.kira.backend.config

import com.fasterxml.jackson.databind.ObjectMapper
import me.manga.kira.backend.common.web.RequestBodySizeLimitFilter
import me.manga.kira.backend.common.web.RequestDiagnosticsFilter
import me.manga.kira.backend.security.AuthenticatedMdcFilter
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered

/**
 * Registers the diagnostics filters (PLAN §6).
 *
 *  - [RequestDiagnosticsFilter] runs at [Ordered.HIGHEST_PRECEDENCE], **before** the Spring Security
 *    chain (`SecurityFilterProperties.DEFAULT_FILTER_ORDER`, -100), so the correlation id is in the MDC
 *    for security-layer logs too and the access-log line captures the final status even for
 *    security-rejected requests.
 *  - [AuthenticatedMdcFilter] runs just **after** the security chain, so it can read the
 *    authenticated principal and add `userId`/`role` to the MDC (PLAN §6).
 *  - [RequestBodySizeLimitFilter] runs after [AuthenticatedMdcFilter], so unauthenticated callers
 *    receive 401 before any 1–5 MiB request body is buffered on the heap. All three filters are
 *    instantiated here (not `@Component`s) to avoid Boot double-registering them.
 */
@Configuration
class WebDiagnosticsConfig {

    @Bean
    fun requestDiagnosticsFilter(): FilterRegistrationBean<RequestDiagnosticsFilter> = FilterRegistrationBean(RequestDiagnosticsFilter()).apply {
        order = Ordered.HIGHEST_PRECEDENCE
        addUrlPatterns("/*")
    }

    @Bean
    fun requestBodySizeLimitFilter(objectMapper: ObjectMapper): FilterRegistrationBean<RequestBodySizeLimitFilter> =
        FilterRegistrationBean(RequestBodySizeLimitFilter(objectMapper)).apply {
            // Run after Spring Security and AuthenticatedMdcFilter so unauthenticated callers
            // receive 401 before any 1–5 MiB request body is buffered on the heap.
            order = SecurityFilterProperties.DEFAULT_FILTER_ORDER + 2
            addUrlPatterns("/*")
        }

    @Bean
    fun authenticatedMdcFilter(): FilterRegistrationBean<AuthenticatedMdcFilter> = FilterRegistrationBean(AuthenticatedMdcFilter()).apply {
        order = SecurityFilterProperties.DEFAULT_FILTER_ORDER + 1 // after the security chain (auth populated)
        addUrlPatterns("/*")
    }
}
