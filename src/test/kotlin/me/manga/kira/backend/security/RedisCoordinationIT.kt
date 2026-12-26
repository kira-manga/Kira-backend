package me.manga.kira.backend.security

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import me.manga.kira.backend.common.Sha256
import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.common.exception.TooManyRequestsException
import me.manga.kira.backend.completion.application.CompletionActivation
import me.manga.kira.backend.completion.application.RedisCompletionAdmission
import me.manga.kira.backend.config.KiraCompletionProperties
import me.manga.kira.backend.config.KiraSecurityProperties
import me.manga.kira.backend.observability.KiraMetrics
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Answers
import org.mockito.Mockito.mock
import org.springframework.core.io.ClassPathResource
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.data.redis.core.script.RedisScript
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

class RedisCoordinationIT {
    @BeforeEach
    fun clearRedis() {
        requireNotNull(template.connectionFactory).connection.use { it.serverCommands().flushDb() }
    }

    @Test
    fun `authentication failures recorded by one instance block another instance`() {
        val properties = KiraSecurityProperties(
            throttle = KiraSecurityProperties.Throttle(
                backend = "redis",
                instanceCount = 2,
                loginFailureThreshold = 2,
                loginIpFailureThreshold = 100,
                loginInitialBlock = Duration.ofMinutes(1),
            ),
        )
        val first = RedisAuthThrottleService(template, properties)
        val second = RedisAuthThrottleService(template, properties)
        first.beginLoginAttempt("reader@example.com", "192.0.2.1").complete(false)
        first.beginLoginAttempt("reader@example.com", "192.0.2.1").complete(false)

        assertThrows<TooManyRequestsException> { second.beginLoginAttempt("reader@example.com", "192.0.2.1") }
    }

    @Test
    fun `two instances bound the real same-identity login wave before releasing hashes`() = wave(AuthWavePath.LOGIN)

    @Test
    fun `two instances bound the real decoy IP spray wave before releasing hashes`() = wave(AuthWavePath.SPRAY)

    @Test
    fun `two instances bound the real admin step-up wave before releasing hashes`() = wave(AuthWavePath.STEP_UP)

    @Test
    fun `success cannot erase other live attempts or later failures across instances`() {
        val (first, second) = services(KiraSecurityProperties.Throttle(loginFailureThreshold = 2, loginIpFailureThreshold = 100))
        val success = first.beginLoginAttempt(EMAIL, IP)
        val failure = second.beginLoginAttempt(EMAIL, IP)
        success.complete(true)
        first.beginLoginAttempt(EMAIL, IP).use { held ->
            assertThrows<TooManyRequestsException> { second.beginLoginAttempt(EMAIL, IP) }
            failure.complete(false)
            assertThrows<TooManyRequestsException> { second.beginLoginAttempt(EMAIL, IP) } // One completed failure + held slot.
            held.complete(true)
        }
        second.beginLoginAttempt(EMAIL, IP).complete(true)
    }

    @Test
    fun `earlier failure resets only for identity and IP history is not refreshed by success`() {
        val (first, second) = services(KiraSecurityProperties.Throttle(loginFailureThreshold = 2, loginIpFailureThreshold = 3))
        val failure = first.beginLoginAttempt(EMAIL, IP)
        val success = second.beginLoginAttempt(EMAIL, IP)
        failure.complete(false)
        val lastFailure = field(ipKey(), "lastFailure")
        success.complete(true)
        assertEquals(lastFailure, field(ipKey(), "lastFailure"))
        assertEquals("1", field(ipKey(), "failures"))
        assertEquals("0", field(identityKey(), "failures"))
        val held = first.beginLoginAttempt(EMAIL, IP)
        second.beginLoginAttempt(EMAIL, IP).use { other ->
            assertThrows<TooManyRequestsException> { first.beginLoginAttempt("other@example.com", IP) }
            held.complete(true)
            other.complete(true)
        }
    }

    @Test
    fun `Redis history expiry preserves a still-live reservation`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(loginIpFailureThreshold = 2, loginFailureWindow = Duration.ofMillis(500)),
        )
        first.beginLoginAttempt(EMAIL, IP).complete(false)
        val windowExpiry = field(ipKey(), "lastFailure")!!.toLong() + 500L
        val held = second.beginLoginAttempt("held@example.com", IP)
        assertThrows<TooManyRequestsException> { first.beginLoginAttempt("before-expiry@example.com", IP) }
        awaitCompletionTime(windowExpiry + 20) // Real Redis TIME, not an application Clock; held uses the default 30s lease.
        first.beginLoginAttempt("after-expiry@example.com", IP).use { fresh ->
            assertThrows<TooManyRequestsException> { second.beginLoginAttempt("third@example.com", IP) }
            held.complete(true)
            fresh.complete(true)
        }
    }

    @Test
    fun `Redis breaches reset counts and double block duration until idle history expires`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(
                loginFailureThreshold = 1,
                loginIpFailureThreshold = 100,
                loginInitialBlock = Duration.ofMillis(400),
                loginMaxBlock = Duration.ofMillis(800),
                loginFailureWindow = Duration.ofSeconds(3),
                loginAttemptTtl = Duration.ofSeconds(1),
            ),
        )
        listOf(400L, 800L, 800L).forEach { duration ->
            first.beginLoginAttempt(EMAIL, IP).complete(false)
            assertEquals("0", field(identityKey(), "failures"))
            val blockedUntil = field(identityKey(), "blockedUntil")!!.toLong()
            assertEquals(duration, blockedUntil - field(identityKey(), "lastFailure")!!.toLong())
            assertThrows<TooManyRequestsException> { second.beginLoginAttempt(EMAIL, IP) }
            awaitCompletionTime(blockedUntil + 20)
        }
        awaitExpired(identityKey())
        second.beginLoginAttempt(EMAIL, IP).complete(false)
        assertEquals(400L, field(identityKey(), "blockedUntil")!!.toLong() - field(identityKey(), "lastFailure")!!.toLong())
    }

    @Test
    fun `expired and duplicate completions cannot touch a successor reservation`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(loginFailureThreshold = 1, loginAttemptTtl = Duration.ofSeconds(1)),
        )
        val stale = first.beginLoginAttempt(EMAIL, IP)
        assertTrue(ttl("${identityKey()}:attempts") in 1L..1_000L)
        awaitExpired("${identityKey()}:attempts", "${ipKey()}:attempts")
        val successor = second.beginLoginAttempt(EMAIL, IP)
        assertThrows<TooManyRequestsException> { stale.complete(true) }
        assertThrows<TooManyRequestsException> { first.beginLoginAttempt(EMAIL, IP) }
        successor.complete(false)
        stale.close()
        assertThrows<TooManyRequestsException> { successor.complete(true) }
        assertEquals("0", field(identityKey(), "failures"))
        assertThrows<TooManyRequestsException> { first.beginLoginAttempt(EMAIL, IP) }
    }

    @Test
    fun `completion fences both token sets before mutating either dimension`() {
        val (first, second) = services(KiraSecurityProperties.Throttle(loginFailureThreshold = 1))
        val held = first.beginLoginAttempt(EMAIL, IP)
        val identityTokens = "${identityKey()}:attempts"
        val token = template.opsForZSet().range(identityTokens, 0, 0)!!.single()
        template.opsForZSet().remove("${ipKey()}:attempts", token) // Simulated partial transient-state loss, fixture only.
        assertThrows<TooManyRequestsException> { held.complete(true) }
        assertEquals(setOf(token), template.opsForZSet().range(identityTokens, 0, -1))
        assertEquals("0", field(identityKey(), "failures"))
        assertThrows<TooManyRequestsException> { second.beginLoginAttempt(EMAIL, IP) }
    }

    @Test
    fun `malformed second dimension denies admission before reserving the first`() {
        val (first) = services(KiraSecurityProperties.Throttle())
        template.opsForValue().set(ipKey(), "wrong-type") // Fixture-only corruption; no first-dimension write is permitted.
        val error = assertThrows<TooManyRequestsException> { first.beginLoginAttempt(EMAIL, IP) }
        assertEquals("AUTH_THROTTLE_UNAVAILABLE", error.code)
        assertFalse(exists(identityKey()))
        assertFalse(exists("${identityKey()}:attempts"))
        assertFalse(exists(EVICTABLE_INDEX))
        assertFalse(exists(PROTECTED_INDEX))
    }

    @Test
    fun `capacity preflight neither partially reserves nor evicts an insufficient eligible victim`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(maxEntries = 3, registrationMaxPerWindow = 2, loginIpFailureThreshold = 2),
        )
        first.checkRegistrationAllowed("192.0.2.2")
        val held = first.beginLoginAttempt(EMAIL, IP)
        assertThrows<TooManyRequestsException> { second.beginLoginAttempt("other@example.com", "192.0.2.3") }
        assertFalse(exists(identityKey("other@example.com", "192.0.2.3")))
        second.checkRegistrationAllowed("192.0.2.2")
        assertThrows<TooManyRequestsException> { first.checkRegistrationAllowed("192.0.2.2") }
        assertThrows<TooManyRequestsException> { second.beginLoginAttempt("other@example.com", IP) }
        held.complete(true)
        assertEquals(3L, totalIndexed())
    }

    @Test
    fun `short registration horizons never expire index or evict live login and longer block protection`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(
                maxEntries = 3, loginFailureThreshold = 1, loginIpFailureThreshold = 1,
                loginAttemptTtl = Duration.ofSeconds(5), loginFailureWindow = Duration.ofMillis(300),
                loginInitialBlock = Duration.ofSeconds(5), loginMaxBlock = Duration.ofSeconds(10),
                registrationMaxPerWindow = 1, registrationWindow = Duration.ofMillis(500),
            ),
        )
        val held = first.beginLoginAttempt(EMAIL, IP)
        first.checkRegistrationAllowed("192.0.2.2")
        assertTrue(ttl(PROTECTED_INDEX) > 500)
        assertTrue(ttl(identityKey()) > 500)
        assertThrows<TooManyRequestsException> { second.checkRegistrationAllowed("192.0.2.3") }
        awaitExpired(registrationKey("192.0.2.2"))
        assertTrue(exists(PROTECTED_INDEX))
        assertTrue(exists("${identityKey()}:attempts"))
        held.complete(false)
        assertFalse(exists("${identityKey()}:attempts"))
        second.checkRegistrationAllowed("192.0.2.3")
        awaitExpired(registrationKey("192.0.2.3"))
        assertTrue(exists(PROTECTED_INDEX))
        assertTrue(exists(identityKey())) // Block outlives the 300ms failure window.
        first.checkRegistrationAllowed("192.0.2.4")
        assertThrows<TooManyRequestsException> { second.beginLoginAttempt(EMAIL, IP) }
        assertEquals(3L, totalIndexed())
        assertEquals("0", field(identityKey(), "failures"))
    }

    @Test
    fun `64+ blocked buckets at capacity never starve eviction of evictable buckets`() {
        val blockedCount = 70
        val evictableCount = 4
        val (first, second) = services(
            KiraSecurityProperties.Throttle(
                maxEntries = blockedCount + evictableCount,
                loginFailureThreshold = 1,
                loginIpFailureThreshold = 100,
                loginInitialBlock = Duration.ofSeconds(30),
                loginMaxBlock = Duration.ofSeconds(60),
                loginFailureWindow = Duration.ofSeconds(30),
                registrationMaxPerWindow = 2,
                registrationWindow = Duration.ofSeconds(30),
            ),
        )
        // Saturate 70 registration buckets so they sit in the protected ZSET (>64 head-of-line threshold).
        repeat(blockedCount) { i ->
            val ip = "198.51.100.$i"
            first.checkRegistrationAllowed(ip)
            first.checkRegistrationAllowed(ip)
        }
        assertEquals(blockedCount.toLong(), zCard(PROTECTED_INDEX))
        assertEquals(0L, zCard(EVICTABLE_INDEX))

        // Add 4 non-saturated (evictable) buckets to reach exact capacity.
        repeat(evictableCount) { i ->
            first.checkRegistrationAllowed("203.0.113.$i")
        }
        assertEquals(blockedCount.toLong(), zCard(PROTECTED_INDEX))
        assertEquals(evictableCount.toLong(), zCard(EVICTABLE_INDEX))

        // A brand-new login requires 2 new slots; v3 evicts 2 entries from evictable without starvation.
        second.beginLoginAttempt("fresh-user@example.com", "192.0.2.99").complete(true)
        assertEquals((blockedCount + evictableCount).toLong(), totalIndexed())
        // All 70 blocked buckets remain protected and blocked.
        assertThrows<TooManyRequestsException> { second.checkRegistrationAllowed("198.51.100.0") }
        assertThrows<TooManyRequestsException> { second.checkRegistrationAllowed("198.51.100.69") }
    }

    @Test
    fun `expired protected buckets can be evicted once their block window elapses`() {
        val (first, second) = services(
            KiraSecurityProperties.Throttle(
                maxEntries = 3,
                loginFailureThreshold = 1,
                loginIpFailureThreshold = 1,
                loginInitialBlock = Duration.ofMillis(300),
                loginMaxBlock = Duration.ofMillis(600),
                loginFailureWindow = Duration.ofSeconds(5),
                registrationMaxPerWindow = 1,
                registrationWindow = Duration.ofMillis(300),
            ),
        )
        first.beginLoginAttempt(EMAIL, IP).complete(false)
        first.checkRegistrationAllowed("198.51.100.1")
        assertEquals(3L, zCard(PROTECTED_INDEX))
        assertEquals(0L, zCard(EVICTABLE_INDEX))
        val blockedUntil = field(identityKey(), "blockedUntil")!!.toLong()
        awaitCompletionTime(blockedUntil + 50)
        // All 3 buckets are in protected ZSET, but their blocks/windows elapsed so fallback eviction succeeds.
        second.beginLoginAttempt("after-block@example.com", "192.0.2.50").complete(true)
        assertEquals(3L, totalIndexed())
    }

    private fun wave(path: AuthWavePath) {
        val config = KiraSecurityProperties.Throttle(
            loginFailureThreshold = if (path == AuthWavePath.SPRAY) 5 else 2,
            loginIpFailureThreshold = if (path == AuthWavePath.SPRAY) 2 else 100,
        )
        assertAuthAdmissionWave(services(config), path)
    }

    private fun services(config: KiraSecurityProperties.Throttle): List<RedisAuthThrottleService> {
        val properties = KiraSecurityProperties(throttle = config.copy(backend = "redis", instanceCount = 2))
        return listOf(RedisAuthThrottleService(template, properties), RedisAuthThrottleService(template, properties))
    }

    private fun exists(key: String): Boolean = requireNotNull(template.hasKey(key))

    private fun zCard(key: String): Long = template.opsForZSet().zCard(key) ?: 0L

    private fun totalIndexed(): Long = zCard(EVICTABLE_INDEX) + zCard(PROTECTED_INDEX)

    private fun ttl(key: String): Long = requireNotNull(template.getExpire(key, TimeUnit.MILLISECONDS))

    private fun field(key: String, name: String): String? = template.opsForHash<String, String>().get(key, name)

    private fun identityKey(email: String = EMAIL, ip: String = IP): String = "$PREFIX:login:identity:${Sha256.hexUtf8("$email|$ip")}"

    private fun ipKey(): String = "$PREFIX:login:ip:${Sha256.hexUtf8(IP)}"

    private fun registrationKey(ip: String): String = "$PREFIX:registration:ip:${Sha256.hexUtf8(ip)}"

    private fun awaitExpired(vararg keys: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (keys.any { exists(it) } && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(keys.none { exists(it) }, "Redis TTL expiry completed within the bounded wait")
    }

    @Test
    fun `completion quota and concurrency are shared by instances`() {
        val quotaProperties = KiraCompletionProperties(
            coordinationBackend = "redis",
            instanceCount = 2,
            perUserPerMinute = 1,
            globalPerMinute = 0,
            perUserDailyQuota = 0,
            globalConcurrency = 10,
        )
        val first = RedisCompletionAdmission(template, quotaProperties)
        val second = RedisCompletionAdmission(template, quotaProperties)
        val user = UUID.randomUUID()
        first.acquire(user).close()
        assertThrows<TooManyRequestsException> { second.acquire(user) }

        clearRedis()
        val concurrencyProperties = quotaProperties.copy(perUserPerMinute = 0, globalConcurrency = 1)
        val held = RedisCompletionAdmission(template, concurrencyProperties).acquire(UUID.randomUUID())
        assertThrows<ServiceUnavailableException> {
            RedisCompletionAdmission(template, concurrencyProperties).acquire(UUID.randomUUID())
        }
        held.close()
    }

    @Test
    fun `completion release succeeds even when active hash length exceeds reduced capacity`() {
        val wideProps = KiraCompletionProperties(
            coordinationBackend = "redis",
            instanceCount = 2,
            perUserPerMinute = 0,
            globalPerMinute = 0,
            perUserDailyQuota = 0,
            globalConcurrency = 2,
        )
        val narrowProps = wideProps.copy(globalConcurrency = 1)
        val wide = RedisCompletionAdmission(template, wideProps)
        val narrow = RedisCompletionAdmission(template, narrowProps)

        val first = wide.acquire(UUID.randomUUID())
        val second = wide.acquire(UUID.randomUUID())
        assertEquals(CompletionActivation.ACTIVATED, first.activate())
        assertEquals(2, completionState().size)

        // Release both tokens using narrow capacity (1 < HLEN 2): must succeed cleanly, never return -1.
        val tokens = completionState().keys.toList()
        val script = DefaultRedisScript<Long>().apply {
            setLocation(ClassPathResource("redis/completion-admission.lua"))
            resultType = Long::class.java
        }
        val firstRelease = template.execute(script, listOf(COMPLETION_KEY), "release", tokens[0], "1")
        assertEquals(1L, firstRelease)
        assertEquals(1, completionState().size)

        val secondRelease = template.execute(script, listOf(COMPLETION_KEY), "release", tokens[1], "1")
        assertEquals(1L, secondRelease)
        assertFalse(exists(COMPLETION_KEY))

        // Narrow admission can now cleanly acquire again.
        narrow.acquire(UUID.randomUUID()).use {
            assertEquals(1, completionState().size)
        }
        assertFalse(exists(COMPLETION_KEY))
        first.close()
        second.close()
    }

    @ParameterizedTest(name = "unconfirmed pending release [{index}] applyBeforeFailure={0}")
    @ValueSource(booleans = [false, true])
    fun `later completion closes do not repeat an unconfirmed pending release`(applyBeforeFailure: Boolean) {
        val properties = KiraCompletionProperties(
            coordinationBackend = "redis",
            instanceCount = 2,
            perUserPerMinute = 0,
            globalPerMinute = 0,
            perUserDailyQuota = 0,
            globalConcurrency = 1,
            queueTimeout = Duration.ofMillis(500),
            timeout = Duration.ofMillis(500),
        )
        val maximumTtl = (properties.queueTimeout + properties.timeout).multipliedBy(2).toMillis()
        assertEquals(2_000L, maximumTtl)
        val healthy = RedisCompletionAdmission(template, properties)
        val fault = CompletionReleaseFault(applyBeforeFailure)
        val registry = SimpleMeterRegistry()
        try {
            val first = RedisCompletionAdmission(fault.redis, properties, KiraMetrics(registry)).acquire(UUID.randomUUID())
            val firstToken = requireNotNull(fault.token)
            val firstState = completionState()
            assertEquals(setOf(firstToken), firstState.keys)
            assertTrue(firstState.getValue(firstToken).toLong() > completionNow())
            val outcome = first.use {
                assertEquals(firstState, completionState())
                assertTrue(ttl(COMPLETION_KEY) in 1L..maximumTtl)
                "normal outcome"
            }
            assertEquals("normal outcome", outcome)
            assertEquals(listOf(4, 1), fault.keyCounts)
            assertEquals(listOf("acquire", "release"), fault.operations)
            assertEquals(if (applyBeforeFailure) 1 else 0, fault.forwardedReleases)
            assertEquals(1.0, registry.get("kira.completion.admission.events").tag("outcome", "release_unconfirmed").counter().count())

            if (applyBeforeFailure) {
                assertFalse(exists(COMPLETION_KEY), "The actual release Lua removed the pending token before the injected failure")
            } else {
                assertEquals(firstState, completionState())
                assertTrue(ttl(COMPLETION_KEY) in 1L..maximumTtl)
                assertCompletionCapacityDenied(healthy)
                awaitExpired(COMPLETION_KEY) // Observe production TTL expiry; never force EXPIRE/DEL.
                assertEquals(-2L, ttl(COMPLETION_KEY))
            }

            healthy.acquire(UUID.randomUUID()).use {
                val successor = completionState()
                assertEquals(1, successor.size)
                assertFalse(firstToken in successor)
                assertTrue(ttl(COMPLETION_KEY) in 1L..maximumTtl)
                // Probe repeated application closes only while healthy successor B demonstrably owns capacity.
                repeat(2) { first.close() }
                assertEquals(listOf(4, 1), fault.keyCounts)
                assertEquals(listOf("acquire", "release"), fault.operations)
                assertEquals(if (applyBeforeFailure) 1 else 0, fault.forwardedReleases)
                assertEquals(successor, completionState())
                assertTrue(ttl(COMPLETION_KEY) in 1L..maximumTtl)
                assertCompletionCapacityDenied(healthy)
                assertEquals(successor, completionState())
                assertTrue(ttl(COMPLETION_KEY) in 1L..maximumTtl)
                assertEquals(1.0, registry.get("kira.completion.admission.events").tag("outcome", "release_unconfirmed").counter().count())
            }
            assertFalse(exists(COMPLETION_KEY)) // B's healthy close performs normal owned cleanup.
        } finally {
            registry.close()
        }
    }

    @ParameterizedTest(name = "unconfirmed pinned release [{index}] applyBeforeFailure={0}")
    @ValueSource(booleans = [false, true])
    fun `unconfirmed pin release retains capacity unless real removal happened before the transport failure`(applyBeforeFailure: Boolean) {
        val properties = KiraCompletionProperties(
            coordinationBackend = "redis",
            instanceCount = 2,
            perUserPerMinute = 0,
            globalPerMinute = 0,
            perUserDailyQuota = 0,
            globalConcurrency = 1,
            queueTimeout = Duration.ofMillis(500),
            timeout = Duration.ofMillis(500),
        )
        val healthy = RedisCompletionAdmission(template, properties)
        val fault = CompletionReleaseFault(applyBeforeFailure)
        val registry = SimpleMeterRegistry()
        try {
            val first = RedisCompletionAdmission(fault.redis, properties, KiraMetrics(registry)).acquire(UUID.randomUUID())
            val token = requireNotNull(fault.token)
            val formerDeadline = completionState().getValue(token).toLong()
            assertEquals(CompletionActivation.ACTIVATED, first.activate())
            val pin = mapOf(token to "PINNED")
            assertEquals(pin, completionState())
            assertEquals(-1L, ttl(COMPLETION_KEY))
            assertEquals("normal outcome", first.use { "normal outcome" })
            assertEquals(listOf("acquire", "activate", "release"), fault.operations)
            assertEquals(listOf(4, 1, 1), fault.keyCounts)
            assertEquals(if (applyBeforeFailure) 1 else 0, fault.forwardedReleases)
            assertEquals(1.0, registry.get("kira.completion.admission.events").tag("outcome", "release_unconfirmed").counter().count())

            if (applyBeforeFailure) {
                assertFalse(exists(COMPLETION_KEY), "The real token-specific Lua removed the pin before the injected failure")
                healthy.acquire(UUID.randomUUID()).use { successor ->
                    assertEquals(CompletionActivation.ACTIVATED, successor.activate())
                    val successorPin = completionState()
                    assertEquals(1, successorPin.size)
                    assertFalse(token in successorPin)
                    assertEquals(listOf("PINNED"), successorPin.values.toList())
                    repeat(2) { first.close() } // Application-close probes only, not a wire replay claim.
                    assertEquals(successorPin, completionState())
                    assertEquals(-1L, ttl(COMPLETION_KEY))
                    assertCompletionCapacityDenied(healthy)
                    assertEquals(listOf("acquire", "activate", "release"), fault.operations)
                    assertEquals(1, fault.forwardedReleases)
                    assertEquals(1.0, registry.get("kira.completion.admission.events").tag("outcome", "release_unconfirmed").counter().count())
                }
                assertFalse(exists(COMPLETION_KEY))
            } else {
                awaitCompletionTime(formerDeadline + 50) // Genuine Redis TIME beyond the old allowance, never forced expiry.
                assertEquals(pin, completionState())
                assertEquals(-1L, ttl(COMPLETION_KEY))
                assertCompletionCapacityDenied(healthy)
                repeat(2) { first.close() }
                assertEquals(pin, completionState())
                assertEquals(-1L, ttl(COMPLETION_KEY))
                assertEquals(listOf("acquire", "activate", "release"), fault.operations)
                assertEquals(0, fault.forwardedReleases)
                assertEquals(1.0, registry.get("kira.completion.admission.events").tag("outcome", "release_unconfirmed").counter().count())
                // The owned ephemeral Redis fixture may retain this pin until test teardown; no recovery/reset is inferred.
            }
        } finally {
            registry.close() // Keep the registry live through every successor/protected-capacity assertion.
        }
    }

    private fun completionState(): Map<String, String> = template.opsForHash<String, String>().entries(COMPLETION_KEY)

    private fun completionNow(): Long = requireNotNull(template.execute(COMPLETION_NOW, emptyList()))

    private fun awaitCompletionTime(until: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (completionNow() < until && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(completionNow() >= until, "Redis TIME must pass the target deadline within the bounded wait")
    }

    private fun assertCompletionCapacityDenied(admission: RedisCompletionAdmission) {
        val failure = assertThrows<ServiceUnavailableException> { admission.acquire(UUID.randomUUID()) }
        assertEquals(503, failure.status.value())
        assertEquals("COMPLETION_CONCURRENCY_LIMIT", failure.code)
        assertEquals(1L, failure.retryAfterSeconds)
    }

    /** Models two transport outcomes, not Lettuce reconnect/replay or delayed wire execution. */
    private class CompletionReleaseFault(private val applyBeforeFailure: Boolean) {
        val keyCounts = mutableListOf<Int>()
        val operations = mutableListOf<String>()
        var token: String? = null
            private set
        var forwardedReleases = 0
            private set
        val redis: StringRedisTemplate = mock(StringRedisTemplate::class.java) { call ->
            if (call.method.name == "execute") {
                val script = call.getArgument<RedisScript<Long>>(0)
                val keys = call.getArgument<List<String>>(1)
                val args = (call.rawArguments[2] as Array<*>).map { it as String }.toTypedArray()
                val operation = args[0]
                val capturedToken = args[1]
                keyCounts.add(keys.size)
                operations.add(operation)
                when (operation) {
                    "acquire" -> {
                        assertEquals(4, keys.size)
                        assertNull(token)
                        assertEquals(4, UUID.fromString(capturedToken).version())
                        token = capturedToken
                        template.execute(script, keys, *args)
                    }

                    "activate" -> {
                        assertEquals(1, keys.size)
                        assertEquals(token, capturedToken)
                        template.execute(script, keys, *args).also { assertEquals(1L, it) }
                    }

                    "release" -> {
                        assertEquals(1, keys.size)
                        assertEquals(token, capturedToken)
                        if (applyBeforeFailure) {
                            forwardedReleases += 1
                            assertEquals(1L, template.execute(script, keys, *args))
                        }
                        throw DataAccessResourceFailureException("private Redis release detail")
                    }

                    else -> error("Unexpected Redis admission operation")
                }
            } else {
                Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
    }

    companion object {
        private const val COMPLETION_KEY = "kira:completion-admission:concurrency"
        private val COMPLETION_NOW = DefaultRedisScript(
            "local t = redis.call('TIME'); return tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)",
            Long::class.java,
        )
        private const val PREFIX = "kira:auth-throttle:v3"
        private const val EVICTABLE_INDEX = "$PREFIX:evictable"
        private const val PROTECTED_INDEX = "$PREFIX:protected"
        private const val EMAIL = "reader@example.com"
        private const val IP = "192.0.2.1"
        private val redis = GenericContainer(DockerImageName.parse("redis:7.4.7-alpine")).withExposedPorts(6379).also { it.start() }
        private val factory = LettuceConnectionFactory(RedisStandaloneConfiguration(redis.host, redis.getMappedPort(6379))).also {
            it.afterPropertiesSet()
            it.start()
        }
        private val template = StringRedisTemplate(factory).also { it.afterPropertiesSet() }

        @JvmStatic
        @AfterAll
        fun shutdown() {
            try {
                factory.destroy()
            } finally {
                redis.stop()
            }
        }
    }
}
