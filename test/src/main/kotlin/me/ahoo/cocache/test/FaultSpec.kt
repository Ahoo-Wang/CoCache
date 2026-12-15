/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cocache.test

import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheClock
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.CacheWriteException
import me.ahoo.cocache.api.Lookup
import me.ahoo.cocache.api.Store
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.api.spi.Envelope
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.api.spi.L1RejectedException
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.cocache.core.CacheMetrics
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.RetryPolicy
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.DefaultPolicies
import me.ahoo.cocache.core.policy.InvalidateFailureMode
import me.ahoo.cocache.core.policy.LeasePolicy
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.cocache.test.EngineSpec.TestCodec
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * 故障 TCK：两个节点共享同一个后端，验证 L1 故障下的 G1（陈旧有界）与 G2（失效不丢失）。
 *
 * 故障由 [HookedBackend] 注入；断线用例需要后端实现 [disconnect]，底层命令被取消的用例需要后端实现 [commandCancellation]，否则跳过。
 * 与 [EngineSpec] 中单节点的降级与重试用例互补（如 [EngineSpec.remoteReadFailureDegradesToTheSource]、
 * [EngineSpec.failedInvalidateIsRetriedAndBypassesTheStaleRemoteMeanwhile]），这里关注跨节点的陈旧上界、重试的放弃与溢出、
 * 以及“已生效但报错”的写入。
 */
abstract class FaultSpec {
    protected abstract fun createBackend(): CoherenceBackend

    /**
     * 后端的存储提供的可选能力（RFC 0005 §4.3），没有默认值：规范断言存储提供的能力与它完全相同（多出来的也算失败）、
     * 每个访问器稳定。本规范的大多数用例不需要可选能力；`Store` 用例需要 [L1Capability.CONDITIONAL]，未声明时跳过。
     */
    protected abstract val expectedCapabilities: Set<L1Capability>

    /**
     * 引擎与后端共用的时钟。
     */
    protected abstract val clock: CacheClock

    /**
     * 让时间前进 [duration]（同时作用于后端与引擎）。
     */
    protected abstract fun elapse(duration: Duration)

    /**
     * 断开 [createBackend] 所建后端的命令连接并保持断开（期间的命令应失败，而不是缓冲），关闭返回值即允许重连。
     * 后端没有连接的概念时返回 `null`（默认），断线用例跳过。
     */
    protected open fun disconnect(): AutoCloseable? = null

    /**
     * 让底层客户端取消 [createBackend] 所建后端的 L1 命令（见 [CommandCancellation]）：`FutureL1Store` 的实现取消它返回的 future，
     * Redis 在连接重置时由 Lettuce 取消在途的命令。不支持时返回 `null`（默认），该用例跳过。
     */
    protected open fun commandCancellation(): CommandCancellation? = null

    /**
     * 访问缓存的方式：同步 API（默认），或某个变体（如 [CacheAccess.ASYNC]）。后端实现者只需要默认的 [CacheAccess.SYNC]：
     * 变体（同步、异步、挂起）是核心的语义，由核心自己的测试覆盖（RFC 0005 §4.10）；仓库内覆盖它，在不同变体下运行本规范。
     */
    protected open val access: CacheAccess = CacheAccess.SYNC

    /**
     * 用例结束时是否关闭 [createBackend] 返回的后端（见 [HookedBackend.closesDelegate]）。默认 `false`：后端可能是共享的。
     * 每个用例新建后端的实现应覆盖为 `true`。
     */
    protected open val closesBackend: Boolean = false

    protected lateinit var backend: HookedBackend
    protected lateinit var cacheName: String
    private lateinit var nodeA: CacheRuntime
    private lateinit var nodeB: CacheRuntime
    private val extraNodes = CopyOnWriteArrayList<CacheRuntime>()

    private val database = ConcurrentHashMap<String, String>()
    private val loads = AtomicInteger()
    private val directExecutor = Executor { it.run() }

    @BeforeEach
    open fun setup() {
        backend = HookedBackend(createBackend()).apply { closesDelegate = closesBackend }
        nodeA = newNode(RETRY)
        nodeB = newNode(RETRY)
        cacheName = "tck-fault-" + UUID.randomUUID().toString().substring(0, 8)
    }

    @AfterEach
    open fun destroy() {
        extraNodes.forEach { it.close() }
        nodeA.close()
        nodeB.close()
        backend.close()
    }

    /**
     * 存储提供的能力与 [expectedCapabilities] 完全相同（多出来的也算失败），每个访问器每次返回同一个对象或总是 `null`。
     */
    @Test
    fun storeProvidesExactlyTheDeclaredCapabilities() {
        CapabilityDeclaration.verify(backend.delegate, expectedCapabilities)
    }

    private fun newNode(retryPolicy: RetryPolicy): CacheRuntime = CacheRuntime.builder()
        .backend(backend)
        .clock(clock)
        .refreshExecutor(directExecutor)
        .retryPolicy(retryPolicy)
        .build()

    private fun policy(): CachePolicy = DefaultPolicies.CACHE.toBuilder()
        .ttl(Duration.ofMinutes(10))
        .ttlJitter(Duration.ZERO)
        .lease(LeasePolicy(ttl = Duration.ofSeconds(30), wait = Duration.ofSeconds(5)))
        .build()

    private val loader = CacheLoader<String, String> { key ->
        loads.incrementAndGet()
        database[key]
    }

    private fun spec(
        policy: CachePolicy = policy(),
        name: String = cacheName,
        block: CacheSpec.Builder<String, String>.() -> Unit = {}
    ): CacheSpec<String, String> = cacheSpec(name) {
        codec = TestCodec
        loader = this@FaultSpec.loader
        this.policy = policy
        block()
        access.source(this)
    }

    private fun CacheRuntime.cache(policy: CachePolicy = policy(), name: String = cacheName): Cache<String, String> =
        access.cache(create(spec(policy, name)))

    /**
     * 同名、同 keyspace 的 `Store`（没有数据源，L1 是唯一副本，只由写入方写入；要求 [L1Capability.CONDITIONAL]，没有声明时跳过这个用例）。
     */
    private fun CacheRuntime.store(): Store<String, String> {
        CapabilityDeclaration.assume(expectedCapabilities, arrayOf(L1Capability.CONDITIONAL))
        return access.store(
            create(
                storeSpec<String, String>(cacheName) {
                    codec = EngineSpec.TestCodec
                    policy = policy()
                }
            )
        )
    }

    private fun CacheRuntime.metrics(): CacheMetrics = requireNotNull(metrics(cacheName))

    private fun CacheRuntime.admin(): CacheAdmin = requireNotNull(admin(cacheName))

    private fun remote(key: String): L1Read {
        val store = backend.delegate.store(Keyspace("cocache:", cacheName))
        return Suspending.await { store.read("cocache:$cacheName:$key", null, null, null) }
    }

    private fun remoteValue(key: String): String? {
        val read = remote(key) as? L1Read.Hit ?: return null
        return (read.envelope as? Envelope.Scalar)?.let { TestCodec.decode(it.bytes) }
    }

    /**
     * L1 整体不可用：两个节点都只能降级回源，副本以 `degradedLocalMaxAge` 限龄。另一节点的失效既写不进 L1 也发不出事件，
     * 本节点的陈旧上界就是降级限龄（G1）。
     */
    @Test
    fun degradedCopiesAreBoundedByDegradedLocalMaxAgeWhileRemoteFails() {
        val policy = policy()
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        backend.failAll = true
        cacheA["k"].assert().isEqualTo("v0")
        cacheB["k"].assert().isEqualTo("v0")
        loads.get().assert().isEqualTo(2)
        val lookup = cacheA.lookup("k") as Lookup.Present
        requireNotNull(lookup.expiresAt).toEpochMilli().assert()
            .isLessThanOrEqualTo(clock.nowMillis() + policy.degradedLocalMaxAge.toMillis())
        database["k"] = "v1"
        cacheB.invalidate("k")
        cacheB["k"].assert().isEqualTo("v1")
        if (backend.atomicBroadcast) {
            // 原子广播：脚本没有执行，广播也没有发出，A 的降级副本留到 degradedLocalMaxAge
            cacheA["k"].assert().isEqualTo("v0")
        } else {
            // 非原子广播：L1 失败时引擎仍尽力广播（失败的写入可能已部分生效），频道可用时 A 立即淘汰副本
            awaitCondition("A dropped its degraded copy") { cacheA["k"] == "v1" }
        }
        elapse(policy.degradedLocalMaxAge.plusSeconds(1))
        cacheA["k"].assert().isEqualTo("v1")
        // 原子广播：首次加载与限龄到期后各一次；非原子广播另有收到广播后的一次
        nodeA.metrics().degradedFills.assert().isEqualTo(if (backend.atomicBroadcast) 2 else 3)
        nodeA.metrics().remoteFailures.assert().isGreaterThanOrEqualTo(2)
        backend.failAll = false
        remote("k").assert().isEqualTo(L1Read.Miss(false))
    }

    /**
     * fill 失败：回源结果降级限龄进入 L2；lease 至多占用到 `lease.ttl`，其它节点不会无限等待，到期后恢复正常写回 L1。
     */
    @Test
    fun failedFillDegradesAndTheLeaseIsBoundedByItsTtl() {
        val impatient = policy().toBuilder().lease(
            LeasePolicy(ttl = Duration.ofSeconds(30), wait = Duration.ZERO)
        ).build()
        val cacheA = nodeA.cache(impatient)
        val cacheB = nodeB.cache(impatient)
        database["k"] = "v0"
        backend.failFill = true
        cacheA["k"].assert().isEqualTo("v0")
        cacheB["k"].assert().isEqualTo("v0")
        nodeA.metrics().degradedFills.assert().isEqualTo(1)
        nodeB.metrics().degradedFills.assert().isEqualTo(1)
        remoteValue("k").assert().isNull()
        backend.failFill = false
        elapse(impatient.lease.ttl.plus(impatient.degradedLocalMaxAge).plusSeconds(1))
        database["k"] = "v1"
        cacheB["k"].assert().isEqualTo("v1")
        remoteValue("k").assert().isEqualTo("v1")
        cacheA["k"].assert().isEqualTo("v1")
        loads.get().assert().isEqualTo(3)
    }

    /**
     * 失效重试耗尽后放弃：计入 `invalidationsDropped`、解除“重试中”。此后 L1 保留旧值，所有节点的陈旧上界是 L1 的剩余寿命。
     */
    @Test
    fun exhaustedInvalidationRetryIsDroppedAndBoundedByRemoteTtl() {
        val policy = policy()
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheA["k"]
        cacheB["k"]
        database["k"] = "v1"
        backend.failWrites = true
        cacheA.invalidate("k")
        awaitCondition("retry given up") { nodeA.metrics().invalidationsDropped == 1L }
        nodeA.metrics().invalidationRetries.assert().isEqualTo(RETRY.maxAttempts.toLong())
        nodeA.admin().pendingInvalidationCount.assert().isEqualTo(0)
        backend.failWrites = false
        remoteValue("k").assert().isEqualTo("v0")
        cacheA["k"].assert().isEqualTo("v0")
        cacheB["k"].assert().isEqualTo("v0")
        elapse(requireNotNull(policy.ttl).plusSeconds(1))
        cacheA["k"].assert().isEqualTo("v1")
        cacheB["k"].assert().isEqualTo("v1")
    }

    /**
     * `Store`（L1 是唯一副本）：删除写入 L1 失败时抛出 [CacheWriteException]，从不登记重试（RFC 0005 §4.1，A.D2）。
     * 否则延迟的重试会删掉其间其它节点写入的值（丢更新）。派生缓存的删除总是安全的，默认重试。
     */
    @Test
    fun failedStoreDeleteThrowsInsteadOfDeletingALaterWrite() {
        val cacheA = nodeA.store()
        val cacheB = nodeB.store()
        cacheB.put("k", "v1")
        backend.failWrites = true
        val error = runCatching { cacheA.delete("k") }.exceptionOrNull()
        backend.failWrites = false
        error.assert().isInstanceOf(CacheWriteException::class.java)
        (error as CacheWriteException).operation.assert().isEqualTo("delete")
        error.outcomeUnknown.assert().isTrue()
        nodeA.admin().pendingInvalidationCount.assert().isEqualTo(0)
        cacheB.put("k", "v2")
        nodeA.metrics().invalidationRetries.assert().isEqualTo(0)
        remoteValue("k").assert().isEqualTo("v2")
        cacheA["k"].assert().isEqualTo("v2")
    }

    /**
     * 重试队列已满：新的失败失效立即放弃（不登记“重试中”），已登记的仍绕过 L1；关闭运行时放弃剩余的重试。
     */
    @Test
    fun retryQueueOverflowDropsTheInvalidation() {
        // 退避远长于用例：已提交的重试在用例期间不会执行
        val node = newNode(
            RetryPolicy(
                maxAttempts = 1,
                initialBackoff = Duration.ofHours(1),
                maxBackoff = Duration.ofHours(1),
                capacity = 1
            )
        ).also { extraNodes.add(it) }
        val cache = node.cache()
        val writer = nodeB.cache()
        writer.put("a", "a0")
        writer.put("b", "b0")
        database["a"] = "a1"
        database["b"] = "b1"
        backend.failWrites = true
        cache.invalidate("a")
        cache.invalidate("b")
        backend.failWrites = false
        node.metrics().invalidationsDropped.assert().isEqualTo(1)
        node.admin().pendingInvalidationCount.assert().isEqualTo(1)
        cache["a"].assert().isEqualTo("a1")
        cache["b"].assert().isEqualTo("b0")
        remoteValue("a").assert().isEqualTo("a0")
        node.close()
        node.metrics().invalidationsDropped.assert().isEqualTo(2)
        node.admin().pendingInvalidationCount.assert().isEqualTo(0)
    }

    /**
     * `put` 已在 L1 生效却向调用方报错（如应答超时），失效失败模式为 THROW：调用方得到 [CacheWriteException]，重试同一个 `put` 是幂等的，
     * 且重试的广播让所有节点收敛（非原子广播的后端上，报错的那次没有发出事件）。
     */
    @Test
    fun putThatFailsAfterApplyingIsSafeToRetry() {
        val cacheA = nodeA.cache(policy().toBuilder().invalidateFailure(InvalidateFailureMode.THROW).build(), cacheName)
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheB["k"].assert().isEqualTo("v0")
        backend.afterPut = {
            if (backend.issuer() == "writer") {
                throw RemoteUnavailableException("put (applied)")
            }
        }
        val failure = fork("writer") { cacheA.put("k", "v1") }.joinFailure()
        failure.assert().isInstanceOf(CacheWriteException::class.java)
        (failure as CacheWriteException).outcomeUnknown.assert()
            .withFailMessage { "an applied write is outcome-unknown" }.isTrue()
        backend.afterPut = null
        remoteValue("k").assert().isEqualTo("v1")
        cacheA["k"].assert().isEqualTo("v1")
        cacheA.put("k", "v1")
        remoteValue("k").assert().isEqualTo("v1")
        awaitCondition("B converges") { cacheB["k"] == "v1" }
        loads.get().assert().isEqualTo(1)
    }

    /**
     * 结果未知的 `put` 在报错之后才在 L1 执行（RFC 0005 §4.6，P12）：原子广播的后端随这次执行广播，帧的来源是写入方节点自己。
     * 报错之后、迟到执行之前，写入方节点的读取把旧值重新填进了 L2；写入方节点在 `localMaxAge` 之内不再过滤这个 key 上自己的帧，
     * 迟到的帧淘汰这份旧副本，两个节点都读到新值。非原子广播的后端上迟到的执行不带广播，这个用例跳过。
     */
    @Test
    fun lateOutcomeUnknownPutEvictsTheWritersOwnStaleCopy() {
        val cacheA = nodeA.cache(policy().toBuilder().invalidateFailure(InvalidateFailureMode.THROW).build(), cacheName)
        // 创建缓存之后再看：后端可以在创建第一个读写存储时才确定原子广播（Redis 的探测）
        assumeTrue(backend.atomicBroadcast, "a late write broadcasts only on an atomic-broadcast backend")
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheA["k"].assert().isEqualTo("v0")
        cacheB["k"].assert().isEqualTo("v0")
        database["k"] = "v1"
        backend.deferPuts = true
        val failure = fork("writer") { cacheA.put("k", "v1") }.joinFailure()
        backend.deferPuts = false
        (failure as CacheWriteException).outcomeUnknown.assert()
            .withFailMessage { "a write that may still run is outcome-unknown" }.isTrue()
        cacheA["k"].assert().isEqualTo("v0")

        backend.applyDeferredPuts().assert().isEqualTo(1)
        remoteValue("k").assert().isEqualTo("v1")
        awaitCondition("B converges") { cacheB["k"] == "v1" }
        awaitCondition("the writer's own frame evicted its stale copy") { cacheA["k"] == "v1" }
        loads.get().assert().isEqualTo(1)
    }

    /**
     * `invalidate` 已在 L1 生效却报错：引擎按失败处理并重试，重放的 `DEL` 是幂等的（期间其它节点重新填充的值也只是被多删一次）。
     * 重试成功后两个节点收敛到新值，没有失效被丢弃。
     */
    @Test
    fun invalidateThatFailsAfterApplyingIsRetriedIdempotently() {
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheA["k"]
        cacheB["k"]
        database["k"] = "v1"
        val attempts = AtomicInteger()
        backend.afterInvalidate = {
            if (attempts.getAndIncrement() == 0) {
                throw RemoteUnavailableException("invalidate (applied)")
            }
        }
        cacheA.invalidate("k")
        remote("k").assert().isEqualTo(L1Read.Miss(false))
        awaitCondition("retry succeeded") { attempts.get() >= 2 && nodeA.admin().pendingInvalidationCount == 0 }
        backend.afterInvalidate = null
        nodeA.metrics().invalidationsDropped.assert().isEqualTo(0)
        awaitCondition("B converges") { cacheB["k"] == "v1" }
        cacheA["k"].assert().isEqualTo("v1")
    }

    /**
     * 断线期间的写入向调用方报错，重连后不得被重放（否则一个已报错的 `put` 会在稍后覆盖更新的值）。断线时被拒绝的命令确定未执行：
     * 存储以 `L1RejectedException` 报告它，调用方得到 `CacheWriteException(outcomeUnknown = false)`（RFC 0005 §4.3）。
     */
    @Test
    fun writesRejectedWhileDisconnectedAreNotReplayed() {
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        cacheA.put("k", "v1")
        cacheB["k"].assert().isEqualTo("v1")
        val disconnection = disconnect()
        assumeTrue(disconnection != null, "backend cannot simulate a disconnect")
        requireNotNull(disconnection).use {
            awaitCondition("commands rejected") { runCatching { remote("probe") }.isFailure }
            val error = runCatching { cacheA.put("k", "v2") }.exceptionOrNull()
            error.assert().isInstanceOf(CacheWriteException::class.java)
            (error as CacheWriteException).outcomeUnknown.assert()
                .withFailMessage { "a write rejected while disconnected was definitely not executed: report L1RejectedException" }
                .isFalse()
        }
        awaitCondition("reconnected") { runCatching { remote("probe") }.isSuccess }
        remoteValue("k").assert().isEqualTo("v1")
        awaitCondition("A reads the remote value") { cacheA["k"] == "v1" }
        cacheB["k"].assert().isEqualTo("v1")
    }

    /**
     * `put` 已在 L1 生效却向调用方报错，失效失败模式为默认的 RETRY（RFC 0005 §4.6，U8）：调用方不收到异常，引擎登记补偿失效，
     * 重试删除 L1 中的 key 并广播；所有节点之后从数据源重新加载（这里数据源已是写入的值）。
     */
    @Test
    fun putThatFailsAfterApplyingIsCompensatedUnderRetry() {
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheB["k"].assert().isEqualTo("v0")
        database["k"] = "v1"
        backend.afterPut = {
            if (backend.issuer() == "writer") {
                throw RemoteUnavailableException("put (applied)")
            }
        }
        fork("writer") { cacheA.put("k", "v1") }.join()
        backend.afterPut = null
        awaitCondition("the compensation deleted the key") { nodeA.admin().pendingInvalidationCount == 0 }
        awaitCondition("B converges") { cacheB["k"] == "v1" }
        cacheA["k"].assert().isEqualTo("v1")
    }

    /**
     * 非原子广播（G2）：写入已在 L1 生效，随后单独的发布在发出之前被拒绝（`L1RejectedException`，如断线）。其它节点没有收到失效，
     * 这次写入不是“确定未执行”：失效失败模式为 THROW 时 `put` 与 `invalidate` 都报告 `outcomeUnknown = true`，L1 中是写入后的状态。
     */
    @Test
    fun writeWhoseBroadcastIsRejectedIsOutcomeUnknown() {
        backend.atomicBroadcastOverride = false
        val cacheA = nodeA.cache(policy().toBuilder().invalidateFailure(InvalidateFailureMode.THROW).build(), cacheName)
        backend.beforePublish = { throw L1RejectedException("Rejected before it was sent: publish.") }
        val putFailure = runCatching { cacheA.put("k", "v1") }.exceptionOrNull()
        putFailure.assert().isInstanceOf(CacheWriteException::class.java)
        (putFailure as CacheWriteException).outcomeUnknown.assert()
            .withFailMessage { "the put changed L1 and only its broadcast was rejected: outcome unknown, not 'not executed'" }
            .isTrue()
        remoteValue("k").assert().isEqualTo("v1")
        val invalidateFailure = runCatching { cacheA.invalidate("k") }.exceptionOrNull()
        invalidateFailure.assert().isInstanceOf(CacheWriteException::class.java)
        (invalidateFailure as CacheWriteException).outcomeUnknown.assert()
            .withFailMessage { "the invalidate changed L1 and only its broadcast was rejected: outcome unknown" }
            .isTrue()
        remote("k").assert().isEqualTo(L1Read.Miss(false))
        backend.beforePublish = null
    }

    /**
     * 同上，失效失败模式为默认的 RETRY（G2，RFC 0005 §4.6）：`put` 不抛出，登记补偿失效；补偿的重试删除 key 并广播，
     * 所有节点从数据源重新加载，没有失效被丢弃。
     */
    @Test
    fun putWhoseBroadcastIsRejectedIsCompensatedUnderRetry() {
        backend.atomicBroadcastOverride = false
        val cacheA = nodeA.cache()
        val cacheB = nodeB.cache()
        database["k"] = "v0"
        cacheB["k"].assert().isEqualTo("v0")
        database["k"] = "v1"
        val publishes = AtomicInteger()
        backend.beforePublish = {
            if (publishes.getAndIncrement() == 0) {
                throw L1RejectedException("Rejected before it was sent: publish.")
            }
        }
        cacheA.put("k", "v1")
        awaitCondition("the compensation ran") { publishes.get() >= 2 && nodeA.admin().pendingInvalidationCount == 0 }
        backend.beforePublish = null
        nodeA.metrics().invalidationsDropped.assert().isZero()
        awaitCondition("B converges") { cacheB["k"] == "v1" }
        cacheA["k"].assert().isEqualTo("v1")
    }

    /**
     * 底层客户端取消了在途的命令（RFC 0005 §4.3）：这是结果未知的 L1 故障，不是调用方的取消。引擎按策略降级：
     * - 读取回源，结果以降级限龄写入 L2；合并在它上面的跟随者照常得到这个结果，不自行回源；
     * - `put` 以 [CacheWriteException] 失败（失效失败模式为 THROW；RETRY 时登记补偿、不抛出）；
     * - 调用方从不看到 `CancellationException`（否则引擎把它当作调用方被取消：不降级，跟随者各自重新运行）。
     *
     * 恢复之后，被取消的读取请求的 lease 已被释放（K14：可能已在 L1 生效的命令也释放令牌），不必等到 `lease.ttl`，引擎照常写回 L1。
     * 写入用另一个缓存（另一个命名空间）：同一个引擎上写入递增的分段失效戳可能与读取的 key 碰撞，使降级填充被放弃。
     */
    @Test
    fun cancelledCommandsAreL1FaultsNotCancellations() {
        val policy = policy()
        val cache = nodeA.cache()
        val writes = nodeA.cache(
            policy.toBuilder().invalidateFailure(InvalidateFailureMode.THROW).build(),
            "$cacheName-w"
        )
        database["k"] = "v"
        val cancellation = commandCancellation()
        assumeTrue(cancellation != null, "backend cannot cancel its underlying commands")
        requireNotNull(cancellation).use {
            cancellation.hold()
            val leader = fork("leader") { cache["k"] }
            awaitCondition("the leader's read held") { backend.reads.get() >= 1 }
            val followers = (1..3).map { fork("follower-$it") { cache["k"] } }
            val writer = fork("writer") { writes.put("w", "w1") }
            awaitCondition("followers and the writer waiting") {
                backend.puts.get() >= 1 && (followers + writer).all { it.parked }
            }
            cancellation.cancel()
            (listOf(leader) + followers).forEach { reader -> reader.join().assert().isEqualTo("v") }
            writer.joinFailure().assert().isInstanceOf(CacheWriteException::class.java)
            loads.get().assert().isEqualTo(1)
            nodeA.metrics().remoteFailures.assert().isGreaterThanOrEqualTo(1)
            nodeA.metrics().degradedFills.assert().isEqualTo(1)
        }
        awaitCondition("L1 available again") { runCatching { remote("probe") }.isSuccess }
        awaitCondition("the lease of the cancelled read released") { remote("k") == L1Read.Miss(false) }
        elapse(policy.degradedLocalMaxAge.plusSeconds(1))
        cache["k"].assert().isEqualTo("v")
        remoteValue("k").assert().isEqualTo("v")
        loads.get().assert().isEqualTo(2)
    }

    private companion object {
        val RETRY = RetryPolicy(
            maxAttempts = 3,
            initialBackoff = Duration.ofMillis(10),
            maxBackoff = Duration.ofMillis(20)
        )
    }
}
