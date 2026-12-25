package me.manga.kira.backend.completion.application

import me.manga.kira.backend.common.exception.ServiceUnavailableException
import me.manga.kira.backend.common.exception.TooManyRequestsException
import me.manga.kira.backend.config.KiraCompletionProperties
import me.manga.kira.backend.observability.KiraMetrics
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.ArrayDeque
import java.util.UUID

/** Single-instance admission controller used by tests, development, and explicitly validated one-pod deployments. */
@Component
@ConditionalOnProperty(prefix = "kira.completion", name = ["coordination-backend"], havingValue = "memory", matchIfMissing = true)
class InMemoryCompletionAdmission(private val properties: KiraCompletionProperties, private val clock: Clock, private val metrics: KiraMetrics? = null) :
    CompletionAdmission {
    private val lock = Any()
    private val perUserMinute = HashMap<UUID, ArrayDeque<Instant>>()
    private val perUserDaily = HashMap<UUID, ArrayDeque<Instant>>()
    private val globalMinute = ArrayDeque<Instant>()
    private var lastSweep: Instant = Instant.MIN
    private var active = 0

    override fun acquire(userId: UUID): CompletionPermit {
        synchronized(lock) {
            val now = clock.instant()
            val minuteCutoff = now.minus(MINUTE)
            val dailyCutoff = now.minus(DAY)
            sweepIdleEntries(now, minuteCutoff, dailyCutoff)
            val minute = if (properties.perUserPerMinute > 0) {
                perUserMinute[userId]?.also {
                    prune(it, minuteCutoff)
                    if (it.isEmpty()) perUserMinute.remove(userId)
                }
            } else {
                null
            }
            if (properties.globalPerMinute > 0) {
                prune(globalMinute, minuteCutoff)
            }
            val daily = if (properties.perUserDailyQuota > 0) {
                perUserDaily[userId]?.also {
                    prune(it, dailyCutoff)
                    if (it.isEmpty()) perUserDaily.remove(userId)
                }
            } else {
                null
            }
            checkLimit(minute, properties.perUserPerMinute, "COMPLETION_USER_RATE_LIMIT", MINUTE.seconds)
            checkLimit(globalMinute, properties.globalPerMinute, "COMPLETION_GLOBAL_RATE_LIMIT", MINUTE.seconds)
            checkLimit(daily, properties.perUserDailyQuota, "COMPLETION_DAILY_QUOTA", DAY.seconds)
            if (active >= properties.globalConcurrency) {
                metrics?.completionAdmission("completion_concurrency_limit")
                throw ServiceUnavailableException(
                    "Completion capacity is currently exhausted. Try again later.",
                    code = "COMPLETION_CONCURRENCY_LIMIT",
                    retryAfterSeconds = 1,
                )
            }
            if (properties.perUserPerMinute > 0) {
                perUserMinute.getOrPut(userId, ::ArrayDeque).addLast(now)
            }
            if (properties.globalPerMinute > 0) {
                globalMinute.addLast(now)
            }
            if (properties.perUserDailyQuota > 0) {
                perUserDaily.getOrPut(userId, ::ArrayDeque).addLast(now)
            }
            active += 1
        }
        return object : CompletionPermit {
            private var activated = false
            private var closed = false

            override fun activate(): CompletionActivation = synchronized(lock) {
                when {
                    closed -> CompletionActivation.EXPIRED

                    activated -> CompletionActivation.UNAVAILABLE

                    else -> {
                        activated = true
                        CompletionActivation.ACTIVATED
                    }
                }
            }

            override fun close() {
                synchronized(lock) {
                    if (!closed) {
                        closed = true
                        active = (active - 1).coerceAtLeast(0)
                    }
                }
            }
        }
    }

    private fun checkLimit(values: ArrayDeque<Instant>?, limit: Int, code: String, retrySeconds: Long) {
        if (limit > 0 && (values?.size ?: 0) >= limit) {
            metrics?.completionAdmission(code.lowercase())
            throw TooManyRequestsException("Completion limit exceeded. Try again later.", code, retrySeconds)
        }
    }

    private fun sweepIdleEntries(now: Instant, minuteCutoff: Instant, dailyCutoff: Instant) {
        val intervalElapsed = lastSweep == Instant.MIN || now.isAfter(lastSweep.plus(SWEEP_INTERVAL))
        if (!intervalElapsed && perUserMinute.size + perUserDaily.size < SWEEP_SIZE_THRESHOLD) return
        lastSweep = now
        pruneMap(perUserMinute, minuteCutoff)
        pruneMap(perUserDaily, dailyCutoff)
    }

    private fun pruneMap(entries: MutableMap<UUID, ArrayDeque<Instant>>, cutoff: Instant) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val deque = iterator.next().value
            prune(deque, cutoff)
            if (deque.isEmpty()) iterator.remove()
        }
    }

    private fun prune(values: ArrayDeque<Instant>, cutoff: Instant) {
        while (values.firstOrNull()?.isBefore(cutoff) == true) values.removeFirst()
    }

    private companion object {
        val MINUTE: Duration = Duration.ofMinutes(1)
        val DAY: Duration = Duration.ofDays(1)
        val SWEEP_INTERVAL: Duration = Duration.ofMinutes(1)
        const val SWEEP_SIZE_THRESHOLD = 1024
    }
}
