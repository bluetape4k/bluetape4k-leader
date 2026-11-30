package io.bluetape4k.leader.exposed.jdbc

import io.bluetape4k.assertions.shouldBeEqualTo
import io.bluetape4k.assertions.shouldBeInstanceOf
import io.bluetape4k.assertions.shouldBeTrue
import io.bluetape4k.assertions.shouldNotBeNull
import io.bluetape4k.concurrent.await
import io.bluetape4k.exposed.tests.TestDB
import io.bluetape4k.leader.ExtendOutcome
import io.bluetape4k.leader.LeaderGroupElectionOptions
import io.bluetape4k.leader.LeaderLeaseExtensionEvent
import io.bluetape4k.leader.LeaderLeaseExtensionObservers
import io.bluetape4k.leader.LeaderLeaseExtensionSource
import io.bluetape4k.leader.LeaderRunResult
import io.bluetape4k.leader.LeaderSlot
import io.bluetape4k.leader.LockExtender
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * Exposed JDBC virtual-thread group wrapper의 slot identity와 취소 계약을 검증합니다.
 */
class ExposedJdbcVirtualThreadLeaderGroupContractTest: AbstractExposedJdbcLeaderTest() {

    private fun options() = ExposedJdbcLeaderGroupElectionOptions(
        leaderGroupOptions = LeaderGroupElectionOptions(
            maxLeaders = 2,
            waitTime = 1.seconds,
            leaseTime = 10.seconds,
        ),
    )

    @ParameterizedTest
    @MethodSource("enableDialects")
    fun `slot 결과는 leaderId를 보존하고 슬롯을 재사용한다`(testDB: TestDB) {
        val db = connectDb(testDB)
        cleanTables(db)
        val elector = ExposedJdbcVirtualThreadLeaderGroupElector(
            ExposedJdbcLeaderGroupElector(db, options()),
        )
        val lockName = randomName()

        val first = elector.runAsyncIfLeaderResult(LeaderSlot(lockName, "exposed-group-a")) {
            "first"
        }.await(10.seconds)
        val firstElected = first.shouldBeInstanceOf<LeaderRunResult.Elected<*>>()
        firstElected.value shouldBeEqualTo "first"
        firstElected.leaderId shouldBeEqualTo "exposed-group-a"

        val second = elector.runAsyncIfLeaderResult(LeaderSlot(lockName, "exposed-group-b")) {
            "second"
        }.await(10.seconds)
        val secondElected = second.shouldBeInstanceOf<LeaderRunResult.Elected<*>>()
        secondElected.value shouldBeEqualTo "second"
        secondElected.leaderId shouldBeEqualTo "exposed-group-b"
    }

    @ParameterizedTest
    @MethodSource("enableDialects")
    fun `virtual slot action과 result의 lease extension 관찰 context는 auditLeaderId를 보존한다`(testDB: TestDB) {
        val db = connectDb(testDB)
        cleanTables(db)
        val elector = ExposedJdbcVirtualThreadLeaderGroupElector(
            ExposedJdbcLeaderGroupElector(db, options()),
        )
        val lockName = randomName()
        val leaderId = "exposed-group-audit"
        val events = CopyOnWriteArrayList<LeaderLeaseExtensionEvent>()
        val registration = LeaderLeaseExtensionObservers.addObserver(events::add)

        try {
            val result = elector.runAsyncIfLeader(LeaderSlot(lockName, leaderId)) {
                LockExtender.extendActiveLockDetailed(30.seconds)
            }.await(10.seconds)

            result.shouldBeInstanceOf<ExtendOutcome.Extended>()
            await atMost 5.seconds untilAsserted {
                val event = events.firstOrNull {
                    it.source == LeaderLeaseExtensionSource.USER && it.context?.lockName == lockName
                }.shouldNotBeNull()
                event.context?.auditLeaderId shouldBeEqualTo leaderId
            }

            val resultLockName = randomName()
            val resultLeaderId = "exposed-group-audit-result"
            val resultOutcome = elector.runAsyncIfLeaderResult(LeaderSlot(resultLockName, resultLeaderId)) {
                LockExtender.extendActiveLockDetailed(30.seconds)
            }.await(10.seconds)
            val elected = resultOutcome.shouldBeInstanceOf<LeaderRunResult.Elected<*>>()
            elected.value.shouldBeInstanceOf<ExtendOutcome.Extended>()
            await atMost 5.seconds untilAsserted {
                val event = events.firstOrNull {
                    it.source == LeaderLeaseExtensionSource.USER && it.context?.lockName == resultLockName
                }.shouldNotBeNull()
                event.context?.auditLeaderId shouldBeEqualTo resultLeaderId
            }
        } finally {
            registration.close()
        }
    }

    @ParameterizedTest
    @MethodSource("enableDialects")
    fun `virtual future 취소는 action을 중단하고 슬롯을 재사용하게 한다`(testDB: TestDB) {
        val db = connectDb(testDB)
        cleanTables(db)
        val elector = ExposedJdbcVirtualThreadLeaderGroupElector(
            ExposedJdbcLeaderGroupElector(db, options()),
        )
        val lockName = randomName()
        val actionStarted = CountDownLatch(1)
        val actionInterrupted = CountDownLatch(1)
        val release = CountDownLatch(1)

        val future = elector.runAsyncIfLeaderResult(LeaderSlot(lockName, "exposed-group-cancel")) {
            actionStarted.countDown()
            try {
                release.await()
                "should-not-complete"
            } catch (e: InterruptedException) {
                actionInterrupted.countDown()
                throw e
            }
        }

        try {
            actionStarted.await(10.seconds).shouldBeTrue()
            future.cancel(true).shouldBeTrue()
            actionInterrupted.await(10.seconds).shouldBeTrue()

            val reacquired = elector.runAsyncIfLeaderResult(LeaderSlot(lockName, "exposed-group-reacquired")) {
                "reacquired"
            }.await(10.seconds)
            val elected = reacquired.shouldBeInstanceOf<LeaderRunResult.Elected<*>>()
            elected.value shouldBeEqualTo "reacquired"
            elected.leaderId shouldBeEqualTo "exposed-group-reacquired"
        } finally {
            release.countDown()
        }
    }
}
