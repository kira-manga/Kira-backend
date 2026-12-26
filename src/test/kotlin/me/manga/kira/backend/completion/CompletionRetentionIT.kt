package me.manga.kira.backend.completion

import me.manga.kira.backend.completion.application.CompletionRetentionService
import me.manga.kira.backend.support.AbstractIntegrationTest
import me.manga.kira.backend.user.domain.Role
import me.manga.kira.backend.user.domain.UserRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CompletionRetentionIT : AbstractIntegrationTest() {
    @Autowired
    private lateinit var retention: CompletionRetentionService

    @Autowired
    private lateinit var users: UserRepository

    @Test
    fun `cleanup removes expired terminal and crash-left running prompt data`() {
        val user = users.create("retention@example.com", "{noop}unused", Role.USER)
        val old = Instant.now().minusSeconds(8 * 86_400L)
        val succeeded = insertRequest(user.id, "SUCCEEDED", old, "expired success prompt")
        jdbcTemplate.update(
            "INSERT INTO completion_results(request_id, result, error, error_code, created_at) VALUES (?, ?, NULL, NULL, ?)",
            succeeded,
            "expired result",
            Timestamp.from(old),
        )
        insertRequest(user.id, "RUNNING", old, "crash-left prompt")

        assertEquals(2, retention.cleanExpired())
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM completion_requests", Int::class.java))
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM completion_results", Int::class.java))
    }

    @Test
    fun `cleanup uses SKIP LOCKED to skip locked rows without blocking and deletes unlocked rows`() {
        val user = users.create("retention-skip-locked@example.com", "{noop}unused", Role.USER)
        val old = Instant.now().minusSeconds(8 * 86_400L)
        val lockedId = insertRequest(user.id, "SUCCEEDED", old.minusSeconds(10), "locked row")
        insertRequest(user.id, "SUCCEEDED", old, "unlocked row")

        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val holder = executor.submit {
                requireNotNull(jdbcTemplate.dataSource).connection.use { conn ->
                    conn.autoCommit = false
                    conn.prepareStatement("SELECT id FROM completion_requests WHERE id = ? FOR UPDATE").use { stmt ->
                        stmt.setObject(1, lockedId)
                        stmt.executeQuery().use { rs -> assertTrue(rs.next()) }
                    }
                    locked.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                    conn.rollback()
                }
            }
            assertTrue(locked.await(5, TimeUnit.SECONDS))
            // Must not block on lockedId; deletes the unlocked expired row immediately.
            assertEquals(1, retention.cleanExpired())
            assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM completion_requests", Int::class.java))
            release.countDown()
            holder.get(5, TimeUnit.SECONDS)

            // Once unlocked, the next cleanup pass deletes the remaining expired row.
            assertEquals(1, retention.cleanExpired())
            assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM completion_requests", Int::class.java))
        } finally {
            release.countDown()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun insertRequest(userId: UUID, status: String, createdAt: Instant, prompt: String): UUID {
        val id = UUID.randomUUID()
        jdbcTemplate.update(
            """
            INSERT INTO completion_requests(id, user_id, provider, model, prompt, status, created_at, updated_at)
            VALUES (?, ?, 'test', 'test-model', ?, ?, ?, ?)
            """.trimIndent(),
            id,
            userId,
            prompt,
            status,
            Timestamp.from(createdAt),
            Timestamp.from(createdAt),
        )
        return id
    }
}
