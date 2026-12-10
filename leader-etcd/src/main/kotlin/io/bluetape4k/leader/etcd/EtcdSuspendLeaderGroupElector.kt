package io.bluetape4k.leader.etcd

import io.bluetape4k.coroutines.support.awaitUntilOrNull
import io.bluetape4k.leader.AopScopeAccess
import io.bluetape4k.leader.LeaderGroupState
import io.bluetape4k.leader.LeaderLease
import io.bluetape4k.leader.LeaderLeaseAutoExtender
import io.bluetape4k.leader.LeaderLockHandle
import io.bluetape4k.leader.LeaderRunResult
import io.bluetape4k.leader.LeaderSlot
import io.bluetape4k.leader.LockIdentity
import io.bluetape4k.leader.coroutines.SuspendLeaderGroupElector
import io.bluetape4k.leader.diagnostics.LeaderBackendDiagnosticsProvider
import io.bluetape4k.leader.etcd.internal.EtcdAcquisitionDeadline
import io.bluetape4k.leader.etcd.internal.EtcdBackendErrorClassifier
import io.bluetape4k.leader.etcd.internal.etcdCleanupTimeout
import io.bluetape4k.leader.etcd.internal.EtcdLeaseHandle
import io.bluetape4k.leader.etcd.internal.EtcdLeaseTime
import io.bluetape4k.leader.etcd.internal.EtcdLockClient
import io.bluetape4k.leader.etcd.internal.EtcdSuspendLockExtendDelegate
import io.bluetape4k.leader.etcd.internal.JetcdEtcdLockClient
import io.bluetape4k.leader.internal.CompositeBackendErrorClassifier
import io.bluetape4k.leader.internal.SuspendExtendDelegate
import io.bluetape4k.leader.remainingMinLeaseTime
import io.bluetape4k.logging.coroutines.KLoggingChannel
import io.bluetape4k.logging.debug
import io.bluetape4k.logging.warn
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import io.bluetape4k.leader.etcd.suspendRunIfLeaderGroup as currentSuspendRunIfLeaderGroup

/**
 * `EtcdSuspendLeaderGroupElector`는 etcd slot lease를 suspend 방식으로 획득해 여러 leader 실행을 관리합니다.
 *
 * @property lockClient suspend lease 발급·그룹 slot lock/unlock·keep-alive·revoke를 etcd에 위임하는 클라이언트입니다.
 * @property options maxLeaders, lease 대기·연장, 키 prefix, retry delay를 포함한 그룹 설정입니다.
 */
// Suspend group elector는 상태 조회, lease lifecycle, diagnostics 계약을 함께 구현합니다.
@Suppress("TooManyFunctions")
class EtcdSuspendLeaderGroupElector private constructor(
    private val lockClient: EtcdLockClient,
    val options: EtcdLeaderGroupElectionOptions,
): SuspendLeaderGroupElector,
   LeaderBackendDiagnosticsProvider by EtcdLeaderBackendDiagnostics {

    private val cleanupTimeout =
        etcdCleanupTimeout(options.leaderGroupOptions.waitTime, options.retryDelay)

    companion object: KLoggingChannel() {
        internal const val ETCD_SUSPEND_GROUP_FACTORY_BEAN_NAME = "etcd-suspend-leader-group-elector"
        internal val ERROR_CLASSIFIER = CompositeBackendErrorClassifier(EtcdBackendErrorClassifier)

        @JvmStatic
        operator fun invoke(
            client: Client,
            options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
        ): EtcdSuspendLeaderGroupElector =
            EtcdSuspendLeaderGroupElector(JetcdEtcdLockClient(client, options.keyPrefix), options)

        internal fun create(
            lockClient: EtcdLockClient,
            options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
        ): EtcdSuspendLeaderGroupElector =
            EtcdSuspendLeaderGroupElector(lockClient, options)
    }

    override val maxLeaders: Int = options.maxLeaders

    override fun activeCount(lockName: String): Int =
        currentLeaders(lockName).size

    override fun availableSlots(lockName: String): Int =
        maxLeaders - activeCount(lockName)

    override fun state(lockName: String): LeaderGroupState {
        val leaders = currentLeaders(lockName)
        return LeaderGroupState(lockName, maxLeaders, leaders.size, leaders)
    }

    override suspend fun <T> runIfLeader(lockName: String, action: suspend () -> T): T? =
        runImpl(lockName, auditLeaderId = null, action)

    override suspend fun <T> runIfLeader(slot: LeaderSlot, action: suspend () -> T): T? =
        runImpl(slot.lockName, auditLeaderId = slot.leaderId, action)

    override suspend fun <T> runIfLeaderResultSuspend(
        slot: LeaderSlot,
        action: suspend () -> T,
    ): LeaderRunResult<T> {
        var elected = false
        val value = try {
            runImpl(slot.lockName, auditLeaderId = slot.leaderId) {
                elected = true
                action()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (elected) {
                return LeaderRunResult.ActionFailed(e)
            }
            throw e
        }
        return if (elected) LeaderRunResult.Elected(value, leaderId = slot.leaderId) else LeaderRunResult.Skipped
    }

    private suspend inline fun <T> runImpl(
        lockName: String,
        auditLeaderId: String?,
        crossinline action: suspend () -> T,
    ): T? {
        val leaseHandle = acquire(lockName) ?: return null
        val delegate: SuspendExtendDelegate = EtcdSuspendLockExtendDelegate(lockClient, leaseHandle)
        val handle = LeaderLockHandle.real(
            identity = LockIdentity(
                lockName = lockName,
                kind = LockIdentity.AnnotationKind.GROUP,
                factoryBeanName = ETCD_SUSPEND_GROUP_FACTORY_BEAN_NAME,
                groupParams = LockIdentity.GroupParams(maxLeaders),
            ),
            token = leaseHandle.token,
            acquiredAtNanos = leaseHandle.acquiredAtNanos,
            slotId = leaseHandle.slotId,
            extendDelegate = delegate,
            auditLeaderId = auditLeaderId,
        )
        val watchdog = LeaderLeaseAutoExtender.start(
            enabled = false,
            leaseTime = options.leaderGroupOptions.leaseTime,
            delegate = delegate,
            classifier = ERROR_CLASSIFIER,
        )

        try {
            return withContext(AopScopeAccess.createLockHandleElement(handle)) {
                action()
            }
        } finally {
            withContext(NonCancellable) {
                LeaderLeaseAutoExtender.closeSuspend(watchdog)
                releaseAfterMinLease(leaseHandle)
            }
        }
    }

    private suspend fun acquire(lockName: String): EtcdLeaseHandle? {
        val deadline = EtcdAcquisitionDeadline.fromNow(options.leaderGroupOptions.waitTime)
        val startSlot = ThreadLocalRandom.current().nextInt(maxLeaders)

        for (attempt in 0 until maxLeaders) {
            val slot = (startSlot + attempt) % maxLeaders
            val remainingSlots = maxLeaders - attempt
            val slotBudget = (deadline.remainingMillis() / remainingSlots).coerceAtLeast(50L).milliseconds
            val timeout = minOf(deadline.remainingDuration(), slotBudget)
            val handle = acquireSlot(lockName, slot, timeout)
            if (handle != null) {
                return handle
            }
        }
        log.debug { "etcd suspend leader group slot acquisition skipped. lockName=$lockName" }
        return null
    }

    private suspend fun acquireSlot(lockName: String, slot: Int, timeout: Duration): EtcdLeaseHandle? {
        var leaseId = 0L
        var lockFuture: CompletableFuture<ByteSequence>? = null
        val slotDeadline = EtcdAcquisitionDeadline.fromNow(timeout)

        try {
            val ttlSeconds = EtcdLeaseTime.ttlSeconds(options.leaderGroupOptions.leaseTime)
            leaseId = lockClient.grantLease(ttlSeconds).awaitUntilOrNull(slotDeadline.remainingDuration())
                ?: run {
                    log.debug { "etcd suspend group lease grant timed out. lockName=$lockName, slot=$slot" }
                    return null
                }

            lockFuture = lockClient.lock(lockClient.groupSlotLockKey(lockName, slot), leaseId)
            val ownershipKey = lockFuture.awaitUntilOrNull(slotDeadline.remainingDuration())
            if (ownershipKey == null) {
                scheduleLateCleanup(lockFuture, leaseId)
                lockFuture.cancel(true)
                revokeLease(leaseId)
                return null
            }

            return EtcdLeaseHandle(
                leaseId = leaseId,
                lockName = lockName,
                ownershipKey = ownershipKey,
                slotId = slot.toString(),
            )
        } catch (e: CancellationException) {
            lockFuture?.let { scheduleLateCleanup(it, leaseId) }
            lockFuture?.cancel(true)
            if (leaseId > 0L) {
                revokeLease(leaseId)
            }
            throw e
        } catch (e: Exception) {
            if (leaseId > 0L) {
                revokeLease(leaseId)
            }
            log.warn(e) { "etcd suspend group slot acquisition failed. lockName=$lockName, slot=$slot" }
            return null
        }
    }

    private suspend fun releaseAfterMinLease(handle: EtcdLeaseHandle) {
        val remaining = remainingMinLeaseTime(handle.acquiredAtNanos, options.leaderGroupOptions.minLeaseTime)
        if (remaining > Duration.ZERO) {
            delay(remaining)
        }
        release(handle)
    }

    private suspend fun release(handle: EtcdLeaseHandle) {
        if (!handle.markReleased()) {
            return
        }
        unlock(handle.ownershipKey)
        revokeLease(handle.leaseId)
    }

    // State snapshot은 모든 slot이 공유하는 deadline을 사용하고, timeout 뒤에는 부분 snapshot을 반환합니다.
    private fun currentLeaders(lockName: String): List<LeaderLease> {
        val deadline = EtcdAcquisitionDeadline.fromNow(cleanupTimeout)
        return buildList {
            for (slot in 0 until maxLeaders) {
                if (deadline.isExpired()) {
                    log.warn { "etcd suspend group state query deadline exceeded. lockName=$lockName" }
                    return@buildList
                }

                try {
                    val keys = lockClient.ownershipKeys(lockClient.groupSlotLockKey(lockName, slot))
                        .get(deadline.remainingMillis(), TimeUnit.MILLISECONDS)
                    addAll(keys.map { key ->
                        LeaderLease(
                            auditLeaderId = EtcdLeaseHandle.ownershipToken(key),
                            slot = slot,
                        )
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: TimeoutException) {
                    log.warn(e) { "etcd suspend group state query timed out. lockName=$lockName, slot=$slot" }
                    return@buildList
                } catch (e: Exception) {
                    log.warn(e) { "etcd suspend group state query failed. lockName=$lockName, slot=$slot" }
                }
            }
        }
    }

    private fun scheduleLateCleanup(lockFuture: CompletableFuture<ByteSequence>, leaseId: Long) {
        lockFuture.whenComplete { ownershipKey, failure ->
            if (failure == null && ownershipKey != null && !ownershipKey.isEmpty) {
                lockClient.unlock(ownershipKey)
                    .thenCompose { lockClient.revokeLease(leaseId) }
            } else {
                lockClient.revokeLease(leaseId)
            }
        }
    }

    private suspend fun unlock(ownershipKey: ByteSequence) {
        try {
            // `awaitUntilOrNull`은 caller cleanup 대기를 제한하고 future 취소를 best-effort로 시도합니다. 이미 전송된 요청은 etcd가 소유합니다.
            val completed = lockClient.unlock(ownershipKey).awaitUntilOrNull(cleanupTimeout)
            if (completed == null) {
                log.warn { "etcd suspend group unlock timed out. cleanupTimeout=$cleanupTimeout" }
            }
        } catch (e: CancellationException) {
            log.debug(e) { "etcd suspend group unlock was cancelled during cleanup." }
        } catch (e: Exception) {
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd suspend group unlock skipped because key is already gone." }
            } else {
                log.warn(e) { "etcd suspend group unlock failed." }
            }
        }
    }

    private suspend fun revokeLease(leaseId: Long) {
        try {
            val completed = lockClient.revokeLease(leaseId).awaitUntilOrNull(cleanupTimeout)
            if (completed == null) {
                log.warn {
                    "etcd suspend group lease revoke timed out. " +
                        "cleanupTimeout=$cleanupTimeout, leaseId=$leaseId"
                }
            }
        } catch (e: CancellationException) {
            log.debug(e) { "etcd suspend group lease revoke was cancelled during cleanup. leaseId=$leaseId" }
        } catch (e: Exception) {
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd suspend group lease revoke skipped because lease is already gone. leaseId=$leaseId" }
            } else {
                log.warn(e) { "etcd suspend group lease revoke failed. leaseId=$leaseId" }
            }
        }
    }
}

/** 리팩터링 전 JVM facade의 바이너리 호환성을 보존하는 shim입니다. */
@Deprecated("리팩터링 전 JVM facade 호환성 유지용", level = DeprecationLevel.HIDDEN)
@JvmName("suspendRunIfLeaderGroup")
suspend inline fun <T> Client.legacySuspendRunIfLeaderGroup(
    lockName: String,
    options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
    noinline action: suspend () -> T,
): T? = this.currentSuspendRunIfLeaderGroup(lockName, options, action)
