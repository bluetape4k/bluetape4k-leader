package io.bluetape4k.leader.etcd

import io.bluetape4k.assertions.assertFailsWith
import io.bluetape4k.assertions.shouldBeEqualTo
import io.bluetape4k.assertions.shouldBeTrue
import io.bluetape4k.concurrent.completableFutureOf
import io.bluetape4k.concurrent.failedCompletableFutureOf
import io.bluetape4k.junit5.coroutines.runSuspendIO
import io.bluetape4k.leader.LeaderGroupElectionOptions
import io.bluetape4k.leader.LeaderGroupState
import io.bluetape4k.leader.etcd.internal.EtcdLockClient
import io.bluetape4k.leader.etcd.support.toByteSequence
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.lease.LeaseKeepAliveResponse
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class EtcdLeaderStateQueryTimeoutTest {

    @Test
    fun `blocking state APIs share one timeout budget across slots`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.TIMEOUT)
        val elector = EtcdLeaderGroupElector.create(client, testOptions())

        elector.activeCount("lock-a") shouldBeEqualTo 0
        elector.availableSlots("lock-a") shouldBeEqualTo 3
        elector.state("lock-a").activeCount shouldBeEqualTo 0

        client.ownershipCalls shouldBeEqualTo 3
        client.unboundedGetCalls shouldBeEqualTo 0
        client.requestedTimeoutNanos.all { it <= 50.milliseconds.inWholeNanoseconds }.shouldBeTrue()
    }

    @Test
    fun `suspend state APIs use timed ownership futures and share one budget across slots`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.TIMEOUT)
        val elector = EtcdSuspendLeaderGroupElector.create(client, testOptions())

        elector.activeCount("lock-a") shouldBeEqualTo 0
        elector.availableSlots("lock-a") shouldBeEqualTo 3
        elector.state("lock-a").activeCount shouldBeEqualTo 0

        client.ownershipCalls shouldBeEqualTo 3
        client.unboundedGetCalls shouldBeEqualTo 0
        client.requestedTimeoutNanos.all { it <= 50.milliseconds.inWholeNanoseconds }.shouldBeTrue()
    }

    @Test
    fun `blocking state query returns when ownership future never completes`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.NEVER_COMPLETES)
        val elector = EtcdLeaderGroupElector.create(client, testOptions())

        val state = runOnBoundedThread { elector.state("lock-a") }

        state.activeCount shouldBeEqualTo 0
        client.ownershipCalls shouldBeEqualTo 1
        (client.requestedTimeoutNanos.single() <= 50.milliseconds.inWholeNanoseconds).shouldBeTrue()
    }

    @Test
    fun `suspend state query returns when ownership future never completes`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.NEVER_COMPLETES)
        val elector = EtcdSuspendLeaderGroupElector.create(client, testOptions())

        val state = runOnBoundedThread { elector.state("lock-a") }

        state.activeCount shouldBeEqualTo 0
        client.ownershipCalls shouldBeEqualTo 1
        (client.requestedTimeoutNanos.single() <= 50.milliseconds.inWholeNanoseconds).shouldBeTrue()
    }

    @Test
    fun `blocking state query preserves interruption`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.INTERRUPTED)
        val elector = EtcdLeaderGroupElector.create(client, testOptions())

        try {
            assertFailsWith<InterruptedException> {
                elector.activeCount("lock-a")
            }
            Thread.currentThread().isInterrupted.shouldBeTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `suspend state query preserves interruption`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.INTERRUPTED)
        val elector = EtcdSuspendLeaderGroupElector.create(client, testOptions())

        try {
            assertFailsWith<InterruptedException> {
                elector.activeCount("lock-a")
            }
            Thread.currentThread().isInterrupted.shouldBeTrue()
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `state query timeout does not affect later blocking acquisition`() {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.TIMEOUT)
        val elector = EtcdLeaderGroupElector.create(client, testOptions())

        elector.state("lock-a").activeCount shouldBeEqualTo 0
        elector.runIfLeader("lock-a") { "ok" } shouldBeEqualTo "ok"
        client.revokeCalls shouldBeEqualTo 1
    }

    @Test
    fun `state query timeout does not affect later suspend acquisition`() = runSuspendIO {
        val client = FakeEtcdLockClient(ownershipFailure = OwnershipFailure.TIMEOUT)
        val elector = EtcdSuspendLeaderGroupElector.create(client, testOptions())

        elector.state("lock-a").activeCount shouldBeEqualTo 0
        elector.runIfLeader("lock-a") { "ok" } shouldBeEqualTo "ok"
        client.revokeCalls shouldBeEqualTo 1
    }

    private fun testOptions(): EtcdLeaderGroupElectionOptions =
        EtcdLeaderGroupElectionOptions(
            leaderGroupOptions = LeaderGroupElectionOptions(
                maxLeaders = 3,
                waitTime = 50.milliseconds,
                leaseTime = 10.seconds,
            ),
            retryDelay = 50.milliseconds,
        )

    private fun runOnBoundedThread(action: () -> LeaderGroupState): LeaderGroupState {
        val executor = Executors.newSingleThreadExecutor()
        return try {
            executor.submit(action).get(500, TimeUnit.MILLISECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    private enum class OwnershipFailure {
        TIMEOUT,
        INTERRUPTED,
        NEVER_COMPLETES,
    }

    private class FakeEtcdLockClient(
        private val ownershipFailure: OwnershipFailure,
    ): EtcdLockClient {
        val requestedTimeoutNanos = mutableListOf<Long>()
        var ownershipCalls: Int = 0
            private set
        var unboundedGetCalls: Int = 0
            private set
        var revokeCalls: Int = 0
            private set

        private val ownershipKey = "/locks/owner-a".toByteSequence()

        override fun singleLockKey(lockName: String): ByteSequence =
            "/bluetape4k/leader/single/$lockName".toByteSequence()

        override fun groupSlotLockKey(lockName: String, zeroBasedSlot: Int): ByteSequence =
            "/bluetape4k/leader/group/$lockName/slot-$zeroBasedSlot".toByteSequence()

        override fun grantLease(ttlSeconds: Long): CompletableFuture<Long> =
            completableFutureOf(11L)

        override fun lock(lockKey: ByteSequence, leaseId: Long): CompletableFuture<ByteSequence> =
            completableFutureOf(ownershipKey)

        override fun unlock(ownershipKey: ByteSequence): CompletableFuture<Unit> =
            completableFutureOf(Unit)

        override fun revokeLease(leaseId: Long): CompletableFuture<Unit> {
            revokeCalls++
            return completableFutureOf(Unit)
        }

        override fun keepAliveOnce(leaseId: Long): CompletableFuture<LeaseKeepAliveResponse> =
            failedCompletableFutureOf(UnsupportedOperationException("keepAliveOnce is not used"))

        override fun ownershipKeys(lockKey: ByteSequence): CompletableFuture<List<ByteSequence>> {
            ownershipCalls++
            return when (ownershipFailure) {
                OwnershipFailure.TIMEOUT     -> TimeoutOwnershipFuture()
                OwnershipFailure.INTERRUPTED -> InterruptingOwnershipFuture()
                OwnershipFailure.NEVER_COMPLETES -> NeverCompletingOwnershipFuture()
            }
        }

        private inner class TimeoutOwnershipFuture: CompletableFuture<List<ByteSequence>>() {
            override fun get(): List<ByteSequence> {
                unboundedGetCalls++
                throw TimeoutException("unbounded state query")
            }

            override fun get(timeout: Long, unit: TimeUnit): List<ByteSequence> {
                requestedTimeoutNanos += unit.toNanos(timeout)
                throw TimeoutException("timed state query")
            }
        }

        private inner class InterruptingOwnershipFuture: CompletableFuture<List<ByteSequence>>() {
            override fun get(): List<ByteSequence> {
                unboundedGetCalls++
                throw InterruptedException("interrupted state query")
            }

            override fun get(timeout: Long, unit: TimeUnit): List<ByteSequence> {
                requestedTimeoutNanos += unit.toNanos(timeout)
                throw InterruptedException("interrupted state query")
            }
        }

        private inner class NeverCompletingOwnershipFuture: CompletableFuture<List<ByteSequence>>() {
            override fun get(): List<ByteSequence> {
                unboundedGetCalls++
                CountDownLatch(1).await()
                throw AssertionError("unreachable")
            }

            override fun get(timeout: Long, unit: TimeUnit): List<ByteSequence> {
                requestedTimeoutNanos += unit.toNanos(timeout)
                CountDownLatch(1).await(timeout, unit)
                throw TimeoutException("state query timed out")
            }
        }
    }
}
