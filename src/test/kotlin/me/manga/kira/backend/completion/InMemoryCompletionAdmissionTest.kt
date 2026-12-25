package me.manga.kira.backend.completion

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.common.exception.TooManyRequestsException
import me.manga.kira.backend.completion.application.CompletionActivation
import me.manga.kira.backend.completion.application.InMemoryCompletionAdmission
import me.manga.kira.backend.config.KiraCompletionProperties
import me.manga.kira.backend.observability.KiraMetrics
import me.manga.kira.backend.support.MutableClock
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.test.util.ReflectionTestUtils
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class InMemoryCompletionAdmissionTest {
    private val clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `per-user rate and daily quotas reject with stable codes`() {
        val userRate = InMemoryCompletionAdmission(properties(perUserPerMinute = 1), clock)
        val user = UUID.randomUUID()
        userRate.acquire(user).close()
        assertEquals("COMPLETION_USER_RATE_LIMIT", assertThrows<TooManyRequestsException> { userRate.acquire(user) }.code)

        val daily = InMemoryCompletionAdmission(properties(perUserPerMinute = 0, perUserDailyQuota = 1), clock)
        daily.acquire(user).close()
        assertEquals("COMPLETION_DAILY_QUOTA", assertThrows<TooManyRequestsException> { daily.acquire(user) }.code)
    }

    @Test
    fun `global concurrency is released exactly once and records aligned outcome metric`() {
        val registry = SimpleMeterRegistry()
        try {
            val admission = InMemoryCompletionAdmission(properties(globalConcurrency = 1), clock, KiraMetrics(registry))
            val permit = admission.acquire(UUID.randomUUID())
            assertEquals(
                "COMPLETION_CONCURRENCY_LIMIT",
                assertThrows<ServiceUnavailableException> { admission.acquire(UUID.randomUUID()) }.code,
            )
            assertEquals(
                1.0,
                registry.get("kira.completion.admission.events").tag("outcome", "completion_concurrency_limit").counter().count(),
            )
            permit.close()
            permit.close()
            assertDoesNotThrow { admission.acquire(UUID.randomUUID()).close() }
        } finally {
            registry.close()
        }
    }

    @Test
    fun `disabled dimensions allocate no history and idle per-user entries are pruned`() {
        val mutableClock = MutableClock()
        val disabled = InMemoryCompletionAdmission(properties(globalConcurrency = 2), mutableClock)
        repeat(5) { disabled.acquire(UUID.randomUUID()).close() }
        val disabledMinute = ReflectionTestUtils.getField(disabled, "perUserMinute") as Map<*, *>
        val disabledDaily = ReflectionTestUtils.getField(disabled, "perUserDaily") as Map<*, *>
        val disabledGlobal = ReflectionTestUtils.getField(disabled, "globalMinute") as Collection<*>
        assertTrue(disabledMinute.isEmpty())
        assertTrue(disabledDaily.isEmpty())
        assertTrue(disabledGlobal.isEmpty())

        val tracked = InMemoryCompletionAdmission(properties(perUserPerMinute = 2, perUserDailyQuota = 2, globalConcurrency = 2), mutableClock)
        val firstUser = UUID.randomUUID()
        tracked.acquire(firstUser).close()
        mutableClock.advance(Duration.ofDays(1).plusSeconds(1))
        val secondUser = UUID.randomUUID()
        tracked.acquire(secondUser).close()
        val trackedMinute = ReflectionTestUtils.getField(tracked, "perUserMinute") as Map<*, *>
        val trackedDaily = ReflectionTestUtils.getField(tracked, "perUserDaily") as Map<*, *>
        assertEquals(setOf(secondUser), trackedMinute.keys)
        assertEquals(setOf(secondUser), trackedDaily.keys)
    }

    @Test
    fun `activation is explicit single-use and cannot revive a closed reservation`() {
        val admission = InMemoryCompletionAdmission(properties(globalConcurrency = 1), clock)
        val permit = admission.acquire(UUID.randomUUID())
        assertEquals(CompletionActivation.ACTIVATED, permit.activate())
        assertEquals(CompletionActivation.UNAVAILABLE, permit.activate())
        assertThrows<ServiceUnavailableException> { admission.acquire(UUID.randomUUID()) }
        permit.close()
        assertEquals(CompletionActivation.EXPIRED, permit.activate())
        admission.acquire(UUID.randomUUID()).use { assertEquals(CompletionActivation.ACTIVATED, it.activate()) }
    }

    private fun properties(perUserPerMinute: Int = 0, perUserDailyQuota: Int = 0, globalConcurrency: Int = 8) = KiraCompletionProperties(
        perUserPerMinute = perUserPerMinute,
        globalPerMinute = 0,
        perUserDailyQuota = perUserDailyQuota,
        globalConcurrency = globalConcurrency,
    )
}
