package me.manga.kira.backend.observability

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionTemplate

class KiraMetricsTest {
    @Test
    fun `publication counter increments immediately when no transaction is active`() {
        val registry = SimpleMeterRegistry()
        val metrics = KiraMetrics(registry)

        metrics.publication("published")

        assertEquals(1.0, registry.get("kira.source.publication.events").tag("outcome", "published").counter().count())
    }

    @Test
    fun `publication counter waits for transaction commit before incrementing`() {
        val registry = SimpleMeterRegistry()
        val metrics = KiraMetrics(registry)
        val transactions = TransactionTemplate(FixtureTransactions())

        transactions.executeWithoutResult {
            metrics.publication("published")
            assertNull(registry.find("kira.source.publication.events").tag("outcome", "published").counter())
        }

        assertEquals(1.0, registry.get("kira.source.publication.events").tag("outcome", "published").counter().count())
    }

    @Test
    fun `publication counter is not incremented when transaction rolls back`() {
        val registry = SimpleMeterRegistry()
        val metrics = KiraMetrics(registry)
        val transactions = TransactionTemplate(FixtureTransactions())

        transactions.executeWithoutResult { status ->
            metrics.publication("rollback")
            status.setRollbackOnly()
        }

        assertNull(registry.find("kira.source.publication.events").tag("outcome", "rollback").counter())
    }

    private class FixtureTransactions : AbstractPlatformTransactionManager() {
        override fun doGetTransaction(): Any = Any()
        override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit
        override fun doCommit(status: DefaultTransactionStatus) = Unit
        override fun doRollback(status: DefaultTransactionStatus) = Unit
    }
}
