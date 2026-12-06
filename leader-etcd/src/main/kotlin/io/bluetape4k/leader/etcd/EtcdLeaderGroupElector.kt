package io.bluetape4k.leader.etcd

import io.bluetape4k.concurrent.completableFutureOf
import io.bluetape4k.concurrent.failedCompletableFutureOf
import io.bluetape4k.concurrent.futureOf
import io.bluetape4k.concurrent.get
import io.bluetape4k.leader.AopScopeAccess
import io.bluetape4k.leader.AsyncLifecycle
import io.bluetape4k.leader.LeaderGroupElector
import io.bluetape4k.leader.LeaderGroupState
import io.bluetape4k.leader.LeaderLease
import io.bluetape4k.leader.LeaderLeaseAutoExtender
import io.bluetape4k.leader.LeaderLockHandle
import io.bluetape4k.leader.LeaderRunResult
import io.bluetape4k.leader.LeaderSlot
import io.bluetape4k.leader.LockIdentity
import io.bluetape4k.leader.diagnostics.LeaderBackendDiagnosticsProvider
import io.bluetape4k.leader.etcd.internal.EtcdAcquisitionDeadline
import io.bluetape4k.leader.etcd.internal.EtcdBackendErrorClassifier
import io.bluetape4k.leader.etcd.internal.EtcdLeaseHandle
import io.bluetape4k.leader.etcd.internal.EtcdLeaseTime
import io.bluetape4k.leader.etcd.internal.EtcdLockClient
import io.bluetape4k.leader.etcd.internal.EtcdLockExtendDelegate
import io.bluetape4k.leader.etcd.internal.JetcdEtcdLockClient
import io.bluetape4k.leader.etcd.internal.etcdCleanupTimeout
import io.bluetape4k.leader.etcd.internal.getWithinEtcdCleanupTimeout
import io.bluetape4k.leader.internal.CompositeBackendErrorClassifier
import io.bluetape4k.leader.internal.LeaderFutureBridge
import io.bluetape4k.leader.remainingMinLeaseTime
import io.bluetape4k.logging.KLogging
import io.bluetape4k.logging.debug
import io.bluetape4k.logging.warn
import io.etcd.jetcd.ByteSequence
import io.etcd.jetcd.Client
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.Executor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import io.bluetape4k.leader.etcd.runAsyncIfLeaderGroup as currentRunAsyncIfLeaderGroup
import io.bluetape4k.leader.etcd.runIfLeaderGroup as currentRunIfLeaderGroup

/**
 * `EtcdLeaderGroupElector`는 etcd의 slot lock key와 lease를 이용해 여러 leader의 blocking/async 실행을 관리합니다.
 *
 * @property lockClient lease 발급·그룹 slot lock/unlock·keep-alive·revoke를 etcd에 위임하는 클라이언트입니다.
 * @property options maxLeaders, lease 대기·연장, 키 prefix, retry delay를 포함한 그룹 설정입니다.
 */
// Group elector는 sync/async, 상태 조회, lease lifecycle, diagnostics 계약을 함께 구현합니다.
@Suppress("TooManyFunctions")
class EtcdLeaderGroupElector private constructor(
    private val lockClient: EtcdLockClient,
    val options: EtcdLeaderGroupElectionOptions,
): LeaderGroupElector,
   LeaderBackendDiagnosticsProvider by EtcdLeaderBackendDiagnostics {

    private val cleanupTimeout = etcdCleanupTimeout(options.leaderGroupOptions.waitTime, options.retryDelay)
    private val stateQueryTimeout = cleanupTimeout

    companion object: KLogging() {
        internal const val ETCD_GROUP_FACTORY_BEAN_NAME = "etcd-leader-group-elector"
        internal val ERROR_CLASSIFIER = CompositeBackendErrorClassifier(EtcdBackendErrorClassifier)

        @JvmStatic
        operator fun invoke(
            client: Client,
            options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
        ): EtcdLeaderGroupElector =
            EtcdLeaderGroupElector(JetcdEtcdLockClient(client, options.keyPrefix), options)

        internal fun create(
            lockClient: EtcdLockClient,
            options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
        ): EtcdLeaderGroupElector =
            EtcdLeaderGroupElector(lockClient, options)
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

    override fun <T> runIfLeader(lockName: String, action: () -> T): T? =
        runImpl(lockName, auditLeaderId = null, action)

    override fun <T> runIfLeader(slot: LeaderSlot, action: () -> T): T? =
        runImpl(slot.lockName, auditLeaderId = slot.leaderId, action)

    override fun <T> runIfLeaderResult(slot: LeaderSlot, action: () -> T): LeaderRunResult<T> {
        var elected = false
        val value = try {
            runImpl(slot.lockName, auditLeaderId = slot.leaderId) {
                elected = true
                action()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: Exception) {
            if (elected) {
                return LeaderRunResult.ActionFailed(e)
            }
            throw e
        }

        return if (elected) LeaderRunResult.Elected(value, leaderId = slot.leaderId) else LeaderRunResult.Skipped
    }

    override fun <T> runAsyncIfLeader(
        lockName: String,
        executor: Executor,
        action: () -> CompletableFuture<T>,
    ): CompletableFuture<T?> {
        val lifecycle = AtomicReference(AsyncLifecycle.WAITING)
        val cancellationRelay = LeaderFutureBridge.cancellationRelay()
        val cleanupBarrier = AsyncLeaseCleanupBarrier(::releaseAfterMinLease)

        val beginCleanup: () -> CompletableFuture<Unit> = {
            if (lifecycle.compareAndSet(AsyncLifecycle.WAITING, AsyncLifecycle.CLEANUP))
                cleanupBarrier.request()
            else if (lifecycle.get() == AsyncLifecycle.CLEANUP)
                cleanupBarrier.request()
            else
                completableFutureOf(Unit)
        }

        val acquisitionFuture = futureOf(executor) {
            var handle: EtcdLeaseHandle? = null
            try {
                acquire(lockName).also { handle = it }
            } finally {
                cleanupBarrier.completeAcquisition(handle)
            }
        }

        val pipelineFuture = acquisitionFuture.thenComposeAsync(
            { handle ->
                if (handle == null)
                    completableFutureOf(null)
                else if (!lifecycle.compareAndSet(AsyncLifecycle.WAITING, AsyncLifecycle.STARTED))
                    failedCompletableFutureOf(
                        CancellationException("leader result future was cancelled before action"),
                    )
                else runAcquiredAsync(
                    handle,
                    cancellationRelay,
                    action
                )
            },
            executor
        )

        val ordered = LeaderFutureBridge.flatMap(pipelineFuture) { value, failure ->
            if (failure == null) {
                completableFutureOf(value)
            } else {
                beginCleanup().handle { _, cleanupFailure ->
                    val cause = failure.unwrapCompletionException()
                    cleanupFailure?.unwrapCompletionException()?.let(cause::addSuppressed)
                    throw CompletionException(cause)
                }
            }
        }
        return LeaderFutureBridge.propagateCancellation(ordered, cancellationRelay)
    }

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    private fun <T> runAcquiredAsync(
        leaseHandle: EtcdLeaseHandle,
        cancellationRelay: LeaderFutureBridge.CancellationRelay,
        action: () -> CompletableFuture<T>,
    ): CompletableFuture<T?> {
        val delegate = EtcdLockExtendDelegate(lockClient, leaseHandle)

        val handle = LeaderLockHandle.real(
            identity = LockIdentity(
                lockName = leaseHandle.lockName,
                kind = LockIdentity.AnnotationKind.GROUP,
                factoryBeanName = ETCD_GROUP_FACTORY_BEAN_NAME,
                groupParams = LockIdentity.GroupParams(maxLeaders),
            ),
            token = leaseHandle.token,
            acquiredAtNanos = leaseHandle.acquiredAtNanos,
            slotId = leaseHandle.slotId,
            extendDelegate = delegate,
        )

        val watchdog = try {
            LeaderLeaseAutoExtender.start(
                enabled = false,
                leaseTime = options.leaderGroupOptions.leaseTime,
                delegate = delegate,
                classifier = ERROR_CLASSIFIER,
            )
        } catch (e: Throwable) {
            return AsyncLeaseCleanupDispatcher.failAfter(e) { releaseAfterMinLease(leaseHandle) }
        }

        val actionFuture = try {
            AopScopeAccess.withPushedSync(handle) {
                AopScopeAccess.setCapture(handle)
                try {
                    cancellationRelay.invoke(action)
                } finally {
                    AopScopeAccess.clearCapture()
                }
            }
        } catch (e: Throwable) {
            return AsyncLeaseCleanupDispatcher.failAfter(e) {
                watchdog.close()
                releaseAfterMinLease(leaseHandle)
            }
        }

        return AsyncLeaseCleanupDispatcher.completeAfter(
            source = actionFuture,
            cleanup = {
                watchdog.close()
                releaseAfterMinLease(leaseHandle)
            },
        ) { value, failure ->
            val cause = failure?.unwrapCompletionException()
            if (cause != null) {
                throw CompletionException(cause)
            }
            value
        }
    }

    private fun Throwable.unwrapCompletionException(): Throwable =
        (this as? CompletionException)?.cause ?: this

    private fun <T> runImpl(lockName: String, auditLeaderId: String?, action: () -> T): T? {
        log.debug { "runnig. lockName: $lockName, auditLeaderId: $auditLeaderId" }

        val leaseHandle = acquire(lockName) ?: return null
        val delegate = EtcdLockExtendDelegate(lockClient, leaseHandle)
        val handle = LeaderLockHandle.real(
            identity = LockIdentity(
                lockName = lockName,
                kind = LockIdentity.AnnotationKind.GROUP,
                factoryBeanName = ETCD_GROUP_FACTORY_BEAN_NAME,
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

        return try {
            AopScopeAccess.withPushedSync(handle) {
                AopScopeAccess.setCapture(handle)
                try {
                    action()
                } finally {
                    AopScopeAccess.clearCapture()
                }
            }
        } finally {
            watchdog.close()
            releaseAfterMinLease(leaseHandle)
        }
    }

    private fun acquire(lockName: String): EtcdLeaseHandle? {
        val deadline = EtcdAcquisitionDeadline.fromNow(options.leaderGroupOptions.waitTime)
        val startSlot = ThreadLocalRandom.current().nextInt(maxLeaders)

        repeat(maxLeaders) { attempt ->
            val slot = (startSlot + attempt) % maxLeaders
            val remainingSlots = maxLeaders - attempt
            val slotBudgetMs = (deadline.remainingMillis() / remainingSlots).coerceAtLeast(50L)
            val timeoutMs = minOf(deadline.remainingMillis(), slotBudgetMs)
            val handle = acquireSlot(lockName, slot, timeoutMs)
            if (handle != null) {
                return handle
            }
        }

        log.debug { "etcd leader group slot acquisition skipped. lockName=$lockName" }
        return null
    }

    // Each slot acquisition must preserve distinct cleanup behavior for timeout,
    // cancellation, interruption, and backend failures.
    @Suppress("ThrowsCount", "ReturnCount")
    private fun acquireSlot(lockName: String, slot: Int, timeoutMs: Long): EtcdLeaseHandle? {
        val slotDeadline = EtcdAcquisitionDeadline.fromNow(timeoutMs.milliseconds)
        val ttlSeconds = EtcdLeaseTime.ttlSeconds(options.leaderGroupOptions.leaseTime)

        val leaseId = try {
            lockClient.grantLease(ttlSeconds).get(slotDeadline.remainingMillis(), TimeUnit.MILLISECONDS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: TimeoutException) {
            log.debug { "etcd group lease grant timed out. lockName=$lockName, slot=$slot" }
            return null
        } catch (e: Exception) {
            log.warn(e) { "etcd group lease grant failed. lockName=$lockName, slot=$slot" }
            return null
        }

        val lockKey = lockClient.groupSlotLockKey(lockName, slot)
        log.debug { "etcd leader lock ... lockKey=$lockKey, leaseId=$leaseId" }
        val lockFuture = lockClient.lock(lockKey, leaseId)

        val ownershipKey = try {
            lockFuture.get(slotDeadline.remainingMillis(), TimeUnit.MILLISECONDS)
        } catch (e: CancellationException) {
            revokeLease(leaseId)
            throw e
        } catch (e: InterruptedException) {
            scheduleLateCleanup(lockFuture, leaseId)
            lockFuture.cancel(true)
            revokeLease(leaseId)
            Thread.currentThread().interrupt()
            throw e
        } catch (e: TimeoutException) {
            scheduleLateCleanup(lockFuture, leaseId)
            lockFuture.cancel(true)
            revokeLease(leaseId)
            return null
        } catch (e: Exception) {
            revokeLease(leaseId)
            log.warn(e) { "etcd group slot acquisition failed. lockName=$lockName, slot=$slot" }
            return null
        }

        return EtcdLeaseHandle(
            leaseId = leaseId,
            lockName = lockName,
            ownershipKey = ownershipKey,
            slotId = slot.toString(),
        )
    }

    private fun releaseAfterMinLease(handle: EtcdLeaseHandle) {
        val remaining = remainingMinLeaseTime(handle.acquiredAtNanos, options.leaderGroupOptions.minLeaseTime)
        var interruption: InterruptedException? = null
        if (remaining > Duration.ZERO) {
            try {
                Thread.sleep(remaining.inWholeMilliseconds.coerceAtLeast(1L))
            } catch (e: InterruptedException) {
                interruption = e
            }
        }
        release(handle)
        interruption?.let {
            Thread.currentThread().interrupt()
            throw it
        }
    }

    private fun release(handle: EtcdLeaseHandle) {
        if (!handle.markReleased()) {
            return
        }
        unlock(handle.ownershipKey)
        revokeLease(handle.leaseId)
    }

    // State snapshot은 모든 slot이 공유하는 deadline을 사용하고, timeout 뒤에는 부분 snapshot을 반환합니다.
    private fun currentLeaders(lockName: String): List<LeaderLease> {
        val deadline = EtcdAcquisitionDeadline.fromNow(stateQueryTimeout)
        return buildList {
            for (slot in 0 until maxLeaders) {
                if (deadline.isExpired()) {
                    log.warn { "etcd group state query deadline exceeded. lockName=$lockName" }
                    return@buildList
                }

                try {
                    val keys = lockClient.ownershipKeys(lockClient.groupSlotLockKey(lockName, slot))
                        .get(deadline.remainingMillis(), TimeUnit.MILLISECONDS)
                    addAll(keys.map { key ->
                        LeaderLease(auditLeaderId = EtcdLeaseHandle.ownershipToken(key), slot = slot)
                    })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                } catch (e: TimeoutException) {
                    log.warn(e) { "etcd group state query timed out. lockName=$lockName, slot=$slot" }
                    return@buildList
                } catch (e: Exception) {
                    log.warn(e) { "etcd group state query failed. lockName=$lockName, slot=$slot" }
                }
            }
        }
    }

    private fun scheduleLateCleanup(lockFuture: CompletableFuture<ByteSequence>, leaseId: Long) {
        lockFuture.whenComplete { ownershipKey, failure ->
            if (failure == null && ownershipKey != null && !ownershipKey.isEmpty) {
                unlock(ownershipKey)
            }
            revokeLease(leaseId)
        }
    }

    private fun unlock(ownershipKey: ByteSequence) {
        runCatching {
            lockClient.unlock(ownershipKey).getWithinEtcdCleanupTimeout(cleanupTimeout)
        }.onFailure { e ->
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd group unlock skipped because key is already gone." }
            } else {
                log.warn(e) { "etcd group unlock failed." }
            }
        }
    }

    private fun revokeLease(leaseId: Long) {
        runCatching {
            lockClient.revokeLease(leaseId).getWithinEtcdCleanupTimeout(cleanupTimeout)
        }.onFailure { e ->
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd group lease revoke skipped because lease is already gone. leaseId=$leaseId" }
            } else {
                log.warn(e) { "etcd group lease revoke failed. leaseId=$leaseId" }
            }
        }
    }
}

/** 리팩터링 전 JVM facade의 바이너리 호환성을 보존하는 shim입니다. */
@Deprecated("리팩터링 전 JVM facade 호환성 유지용", level = DeprecationLevel.HIDDEN)
@JvmName("runIfLeaderGroup")
inline fun <T> Client.legacyRunIfLeaderGroup(
    lockName: String,
    options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
    crossinline action: () -> T,
): T? = this.currentRunIfLeaderGroup(lockName, options, action)

/** Binary compatibility shim for the pre-refactor JVM facade. */
@Deprecated("Binary compatibility shim", level = DeprecationLevel.HIDDEN)
@JvmName("runAsyncIfLeaderGroup")
fun <T> Client.legacyRunAsyncIfLeaderGroup(
    lockName: String,
    options: EtcdLeaderGroupElectionOptions = EtcdLeaderGroupElectionOptions.Default,
    executor: Executor = io.bluetape4k.concurrent.virtualthread.VirtualThreadExecutor,
    action: () -> CompletableFuture<T>,
): CompletableFuture<T?> = this.currentRunAsyncIfLeaderGroup(lockName, options, executor, action)
