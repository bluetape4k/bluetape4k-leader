package io.bluetape4k.leader.etcd

import io.bluetape4k.coroutines.support.awaitUntilOrNull
import io.bluetape4k.leader.AopScopeAccess
import io.bluetape4k.leader.LeaderLeaseAutoExtender
import io.bluetape4k.leader.LeaderLockHandle
import io.bluetape4k.leader.LockIdentity
import io.bluetape4k.leader.coroutines.SuspendLeaderElector
import io.bluetape4k.leader.coroutines.SuspendLeaderLeaseAcquirer
import io.bluetape4k.leader.coroutines.SuspendLeaderLeaseAcquirerSupport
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
import io.bluetape4k.leader.internal.SuspendLeaderElectorLeaseAdapter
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
import kotlin.time.Duration
import io.bluetape4k.leader.etcd.suspendRunIfLeader as currentSuspendRunIfLeader

/**
 * `EtcdSuspendLeaderElector`는 jetcd lease/lock 호출을 suspend 방식으로 수행해 단일 leader 실행을 관리합니다.
 *
 * @property lockClient suspend lease 발급·lock/unlock·keep-alive·revoke를 etcd에 위임하는 클라이언트입니다.
 * @property options lease 대기·연장과 키 prefix, retry delay를 포함한 단일 선거 설정입니다.
 */
class EtcdSuspendLeaderElector private constructor(
    private val lockClient: EtcdLockClient,
    val options: EtcdLeaderElectionOptions,
): SuspendLeaderElector,
   LeaderBackendDiagnosticsProvider by EtcdLeaderBackendDiagnostics,
   SuspendLeaderLeaseAcquirerSupport {

    private val cleanupTimeout = etcdCleanupTimeout(options.leaderOptions.waitTime, options.retryDelay)

    companion object: KLoggingChannel() {
        internal const val ETCD_SUSPEND_FACTORY_BEAN_NAME = "etcd-suspend-leader-elector"
        internal val ERROR_CLASSIFIER = CompositeBackendErrorClassifier(EtcdBackendErrorClassifier)

        @JvmStatic
        operator fun invoke(
            client: Client,
            options: EtcdLeaderElectionOptions = EtcdLeaderElectionOptions.Default,
        ): EtcdSuspendLeaderElector =
            EtcdSuspendLeaderElector(JetcdEtcdLockClient(client, options.keyPrefix), options)

        internal fun create(
            lockClient: EtcdLockClient,
            options: EtcdLeaderElectionOptions = EtcdLeaderElectionOptions.Default,
        ): EtcdSuspendLeaderElector =
            EtcdSuspendLeaderElector(lockClient, options)
    }

    override val suspendLeaseAcquirerDelegate: SuspendLeaderLeaseAcquirer by lazy {
        SuspendLeaderElectorLeaseAdapter({ this }, options.leaderOptions)
    }


    override suspend fun <T> runIfLeader(lockName: String, action: suspend () -> T): T? {
        val leaseHandle = acquire(lockName) ?: return null
        val delegate: SuspendExtendDelegate = EtcdSuspendLockExtendDelegate(lockClient, leaseHandle)

        val handle = LeaderLockHandle.real(
            identity = LockIdentity(
                lockName = lockName,
                kind = LockIdentity.AnnotationKind.SINGLE,
                factoryBeanName = ETCD_SUSPEND_FACTORY_BEAN_NAME,
            ),
            token = leaseHandle.token,
            acquiredAtNanos = leaseHandle.acquiredAtNanos,
            extendDelegate = delegate,
        )
        val watchdog = LeaderLeaseAutoExtender.start(
            enabled = options.leaderOptions.autoExtend,
            leaseTime = options.leaderOptions.leaseTime,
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
        var leaseId = 0L
        var lockFuture: CompletableFuture<ByteSequence>? = null

        try {
            val ttlSeconds = EtcdLeaseTime.ttlSeconds(options.leaderOptions.leaseTime)
            val deadline = EtcdAcquisitionDeadline.fromNow(options.leaderOptions.waitTime)

            leaseId = lockClient.grantLease(ttlSeconds).awaitUntilOrNull(deadline.remainingDuration())
                ?: run {
                    log.debug { "etcd suspend lease grant timed out. lockName=$lockName" }
                    return null
                }
            lockFuture = lockClient.lock(lockClient.singleLockKey(lockName), leaseId)
            val ownershipKey = lockFuture.awaitUntilOrNull(deadline.remainingDuration())

            if (ownershipKey == null) {
                scheduleLateCleanup(lockFuture, leaseId)
                lockFuture.cancel(true)
                revokeLease(leaseId)
                log.debug { "etcd suspend leader lock acquisition timed out. lockName=$lockName" }
                return null
            }

            return EtcdLeaseHandle(
                leaseId = leaseId,
                lockName = lockName,
                ownershipKey = ownershipKey,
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
            log.warn(e) { "etcd suspend leader lock acquisition failed. lockName=$lockName" }
            return null
        }
    }

    private suspend fun releaseAfterMinLease(handle: EtcdLeaseHandle) {
        val remaining = remainingMinLeaseTime(handle.acquiredAtNanos, options.leaderOptions.minLeaseTime)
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
                log.warn { "etcd suspend unlock timed out. cleanupTimeout=$cleanupTimeout" }
            }
        } catch (e: CancellationException) {
            log.debug(e) { "etcd suspend unlock was cancelled during cleanup." }
        } catch (e: Exception) {
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd suspend unlock skipped because key is already gone." }
            } else {
                log.warn(e) { "etcd suspend unlock failed." }
            }
        }
    }

    private suspend fun revokeLease(leaseId: Long) {
        try {
            val completed = lockClient.revokeLease(leaseId).awaitUntilOrNull(cleanupTimeout)
            if (completed == null) {
                log.warn { "etcd suspend lease revoke timed out. cleanupTimeout=$cleanupTimeout, leaseId=$leaseId" }
            }
        } catch (e: CancellationException) {
            log.debug(e) { "etcd suspend lease revoke was cancelled during cleanup. leaseId=$leaseId" }
        } catch (e: Exception) {
            if (EtcdBackendErrorClassifier.isExpectedCleanup(e)) {
                log.debug { "etcd suspend lease revoke skipped because lease is already gone. leaseId=$leaseId" }
            } else {
                log.warn(e) { "etcd suspend lease revoke failed. leaseId=$leaseId" }
            }
        }
    }

}

/** 리팩터링 전 JVM facade의 바이너리 호환성을 보존하는 shim입니다. */
@Deprecated("리팩터링 전 JVM facade 호환성 유지용", level = DeprecationLevel.HIDDEN)
@JvmName("suspendRunIfLeader")
suspend inline fun <T> Client.legacySuspendRunIfLeader(
    lockName: String,
    options: EtcdLeaderElectionOptions = EtcdLeaderElectionOptions.Default,
    noinline action: suspend () -> T,
): T? = this.currentSuspendRunIfLeader(lockName, options, action)
