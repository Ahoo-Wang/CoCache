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

package me.ahoo.cocache.core.engine

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.CacheWriteException
import me.ahoo.cocache.api.Lookup
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.api.spi.Envelope
import me.ahoo.cocache.api.spi.Fill
import me.ahoo.cocache.api.spi.ForwardingL1Store
import me.ahoo.cocache.api.spi.InvalidationChannel
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.L1Fill
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.api.spi.L1Store
import me.ahoo.cocache.api.spi.LeaseRequest
import me.ahoo.cocache.api.spi.NodeId
import me.ahoo.cocache.api.spi.RefreshRequest
import me.ahoo.cocache.api.spi.Token
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.KeyFilter
import me.ahoo.cocache.core.RetryPolicy
import me.ahoo.cocache.core.SourceLoadRejectedException
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.InvalidateFailureMode
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.cocache.core.policy.ReadFailureMode
import me.ahoo.cocache.core.setStoreSpec
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.core.versionedCacheSpec
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 亚毫秒 [Duration] 不经 `toMillis()` 静默截断为 `0` 的回归测试：
 * - [InvalidationRetrier] 调度退避至少 1 毫秒，不零延迟空转；
 * - [SourceCalls.acquirePermit] 对正亚毫秒 `acquireTimeout` 正常等待，`Duration.ZERO` 仍立即拒绝；
 * - [AbstractEngine]（`localMaxAge`、`degradedLocalMaxAge`、`absentTtl`、`refreshWindow`、`unfilterOwnFrames`、`transientEntry`）、
 *   [CoherentEngine]（`filteredEntry`、`refreshStep`）、[TtlRules]（`absentTtl`）、[RemoteLookups]（远端 `ttl`）；
 * - [InMemoryBackend]（`awaitRunnable`、`readEvicted` 的 `lease.ttl`、`grantsRefresh` 的 `refresh.window` 与 `refresh.tokenTtl`）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SubMillisecondDurationTest {
    private val subMs: Duration = Duration.ofNanos(500_000)

    @Test
    fun invalidationRetrierClampsSubMillisecondBackoffToAtLeastOneMillis() {
        val scheduledDelay = AtomicLong(-1L)
        val scheduledUnit = AtomicReference<TimeUnit>()
        val scheduler = mockk<ScheduledExecutorService>()
        every { scheduler.schedule(any<Runnable>(), any(), any()) } answers {
            scheduledDelay.set(secondArg())
            scheduledUnit.set(thirdArg())
            mockk<ScheduledFuture<*>>(relaxed = true)
        }
        val retrier = InvalidationRetrier(
            scheduler,
            RetryPolicy(initialBackoff = subMs, maxBackoff = Duration.ofNanos(800_000)),
        )
        retrier.submit({}, {}, {}, {}).assert().isTrue()
        scheduledDelay.get().assert().isEqualTo(1L)
        scheduledUnit.get().assert().isEqualTo(TimeUnit.MILLISECONDS)
        retrier.close()
    }

    @Test
    fun acquirePermitWaitsForSubMillisecondAcquireTimeoutAndStillRejectsZeroImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backend = InMemoryBackend(ManualClock())
        val runtime = CacheRuntime.builder().backend(backend).apply { this.dispatcher = dispatcher }.build()
        try {
            val firstStarted = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val subMsCache = runtime.create(
                cacheSpec<String, String>("subms-acquire") {
                    codec = StringCodec
                    externallySourced()
                    policy {
                        load = LoadPolicy(maxConcurrent = 1, acquireTimeout = subMs)
                    }
                }
            )
            val first = async {
                subMsCache.suspending().get("a") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    "va"
                }
            }
            firstStarted.await()
            val second = async {
                subMsCache.suspending().get("b") { "vb" }
            }
            // 让第二个调用进入等待许可：亚毫秒 acquireTimeout 换算为正延迟，不会立刻抛出拒绝
            runCurrent()
            second.isCompleted.assert().isFalse()
            releaseFirst.complete(Unit)
            first.await().assert().isEqualTo("va")
            second.await().assert().isEqualTo("vb")

            // Duration.ZERO 仍立即拒绝，不等待
            val zeroStarted = CompletableDeferred<Unit>()
            val releaseZero = CompletableDeferred<Unit>()
            val zeroCache = runtime.create(
                cacheSpec<String, String>("zero-acquire") {
                    codec = StringCodec
                    externallySourced()
                    policy {
                        load = LoadPolicy(maxConcurrent = 1, acquireTimeout = Duration.ZERO)
                    }
                }
            )
            val holder = async {
                zeroCache.suspending().get("a") {
                    zeroStarted.complete(Unit)
                    releaseZero.await()
                    "va"
                }
            }
            zeroStarted.await()
            val rejected = runCatching { zeroCache.suspending().get("b") { "vb" } }.exceptionOrNull()
            rejected.assert().isInstanceOf(SourceLoadRejectedException::class.java)
            releaseZero.complete(Unit)
            holder.await().assert().isEqualTo("va")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondLocalMaxAgeCachesInL2AndKeepsOwnFramesUnfiltered() {
        val clock = ManualClock(10_000L)
        val memory = InMemoryBackend(clock)
        val hooked = HookedBackend(memory)
        val runtime = CacheRuntime.builder().backend(hooked).clock(clock).recordLocalHits(true).build()
        try {
            val loads = AtomicInteger()
            val cache = runtime.create(
                cacheSpec<String, String>("subms-local-max-age") {
                    codec = StringCodec
                    loader = CacheLoader {
                        loads.incrementAndGet()
                        "v1"
                    }
                    policy {
                        ttl = Duration.ofMinutes(10)
                        ttlJitter = Duration.ZERO
                        localMaxAge = subMs
                        invalidateFailure = InvalidateFailureMode.THROW
                    }
                }
            )
            cache["k"].assert().isEqualTo("v1")
            loads.get().assert().isEqualTo(1)
            // 亚毫秒 localMaxAge 向上取整为 1 毫秒：同一毫秒内命中 L2
            cache["k"].assert().isEqualTo("v1")
            requireNotNull(runtime.metrics("subms-local-max-age")).localHits.assert().isEqualTo(1L)

            // 结果未知的 put 之后，unfilterOwnFrames 同样在 1 毫秒内保留本节点帧的失效能力（P12）
            hooked.failWrites = true
            val putError = runCatching { cache.put("k", "v2") }.exceptionOrNull()
            putError.assert().isInstanceOf(CacheWriteException::class.java)
            hooked.failWrites = false

            // 重新填入 L2，然后发布本节点来源的迟到失效帧：在 1 毫秒窗口内必须淘汰 L2
            cache["k"].assert().isEqualTo("v1")
            val frame = InvalidationFrame.encode(
                runtime.nodeId,
                listOf("${CacheSpec.DEFAULT_KEY_PREFIX}subms-local-max-age:k"),
            )
            Suspending.await {
                memory.channel.publish(Keyspace(CacheSpec.DEFAULT_KEY_PREFIX, "subms-local-max-age"), frame)
            }
            // L2 已被淘汰，下一次读取落到 L1（不再计为 L2 命中）
            val hitsBefore = requireNotNull(runtime.metrics("subms-local-max-age")).localHits
            cache["k"].assert().isEqualTo("v1")
            requireNotNull(runtime.metrics("subms-local-max-age")).localHits.assert().isEqualTo(hitsBefore)

            // 推进 1 毫秒后 L2 副本到期
            clock.advance(Duration.ofMillis(1))
            val hitsAfterFill = requireNotNull(runtime.metrics("subms-local-max-age")).localHits
            cache["k"].assert().isEqualTo("v1")
            requireNotNull(runtime.metrics("subms-local-max-age")).localHits.assert().isEqualTo(hitsAfterFill)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondDegradedLocalMaxAgeIsCachedForOneMillis() {
        val clock = ManualClock(20_000L)
        val memory = InMemoryBackend(clock)
        val hooked = HookedBackend(memory)
        val runtime = CacheRuntime.builder().backend(hooked).clock(clock).recordLocalHits(true).build()
        try {
            val loads = AtomicInteger()
            val degraded = runtime.create(
                cacheSpec<String, String>("subms-degraded") {
                    codec = StringCodec
                    loader = CacheLoader {
                        loads.incrementAndGet()
                        "v"
                    }
                    policy {
                        ttl = Duration.ofMinutes(10)
                        ttlJitter = Duration.ZERO
                        localMaxAge = Duration.ofMinutes(1)
                        degradedLocalMaxAge = subMs
                        readFailure = ReadFailureMode.DEGRADE
                    }
                }
            )
            hooked.failReads = true
            degraded["k"].assert().isEqualTo("v")
            loads.get().assert().isEqualTo(1)
            // 降级副本以 1 毫秒限龄进入 L2，同一毫秒内命中 L2
            degraded["k"].assert().isEqualTo("v")
            loads.get().assert().isEqualTo(1)
            requireNotNull(runtime.metrics("subms-degraded")).localHits.assert().isEqualTo(1L)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondAbsentTtlIsCachedForOneMillis() {
        val clock = ManualClock(20_000L)
        val memory = InMemoryBackend(clock)
        val recordedFillTtl = AtomicReference<Duration?>()
        val recordingBackend = object : CoherenceBackend {
            override val channel: InvalidationChannel get() = memory.channel
            override val atomicBroadcast: Boolean get() = memory.atomicBroadcast
            override val format: Int get() = memory.format
            override fun store(keyspace: Keyspace): L1Store = object : ForwardingL1Store(memory.store(keyspace)) {
                override suspend fun fill(fill: Fill): L1Fill {
                    recordedFillTtl.set(fill.ttl)
                    return super.fill(fill)
                }
            }
        }
        val runtime = CacheRuntime.builder().backend(recordingBackend).clock(clock).recordLocalHits(true).build()
        try {
            // 负缓存（含 fillTtl 与 keyFilter）的亚毫秒 absentTtl 至少 1 毫秒
            val absentCache = runtime.create(
                cacheSpec<String, String>("subms-absent") {
                    codec = StringCodec
                    loader = CacheLoader { null }
                    keyFilter = KeyFilter { it == "filtered" }
                    policy {
                        ttl = Duration.ofMinutes(10)
                        ttlJitter = Duration.ZERO
                        absentTtl = subMs
                        localMaxAge = Duration.ofMinutes(1)
                    }
                }
            )
            val missing = absentCache.lookup("missing")
            missing.assert().isInstanceOf(Lookup.Absent::class.java)
            (missing as Lookup.Absent).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(20_001L))
            recordedFillTtl.get().assert().isEqualTo(Duration.ofMillis(1))
            absentCache["missing"].assert().isNull()
            requireNotNull(runtime.metrics("subms-absent")).localHits.assert().isEqualTo(1L)

            val filtered = absentCache.lookup("filtered")
            filtered.assert().isInstanceOf(Lookup.Absent::class.java)
            (filtered as Lookup.Absent).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(20_001L))

            // SetStore 读空时的亚毫秒 absentTtl 同样进入 L2
            val setStore = runtime.create(
                setStoreSpec<String, String>("subms-set") {
                    elementCodec = StringCodec
                    policy {
                        absentTtl = subMs
                        localMaxAge = Duration.ofMinutes(1)
                    }
                }
            )
            setStore["empty"].assert().isEmpty()
            setStore["empty"].assert().isEmpty()
            requireNotNull(runtime.metrics("subms-set")).localHits.assert().isEqualTo(1L)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondRefreshWindowSchedulesRefreshAheadAndGrantsRefreshToken() {
        val clock = ManualClock(30_000L)
        val memory = InMemoryBackend(clock)
        val runtime = CacheRuntime.builder()
            .backend(memory)
            .clock(clock)
            .refreshExecutor { it.run() }
            .build()
        try {
            val loads = AtomicInteger()
            val cache = runtime.create(
                cacheSpec<String, String>("subms-refresh") {
                    codec = StringCodec
                    loader = CacheLoader { "v${loads.incrementAndGet()}" }
                    policy {
                        ttl = Duration.ofMillis(5)
                        ttlJitter = Duration.ZERO
                        localMaxAge = Duration.ofMillis(5)
                        refreshWindow = subMs
                    }
                }
            )
            cache["k"].assert().isEqualTo("v1")
            loads.get().assert().isEqualTo(1)
            // 5ms TTL 与 1ms（由亚毫秒钳制）刷新窗口：前进 4ms 时恰好到达刷新点，触发提前刷新并取得刷新令牌
            clock.advance(Duration.ofMillis(4))
            cache["k"].assert().isEqualTo("v1")
            loads.get().assert().isEqualTo(2)
            cache["k"].assert().isEqualTo("v2")
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondRemoteTtlIsPreservedInLookupRemoteAndTransientEntry() {
        val clock = ManualClock(40_000L)
        val memory = InMemoryBackend(clock)
        val hooked = HookedBackend(memory)
        val runtime = CacheRuntime.builder().backend(hooked).clock(clock).build()
        try {
            // RemoteLookups.lookupRemote：自定义存储返回亚毫秒正 ttl 时不截断为 0，Duration.ZERO 仍保持 0
            val store = runtime.create(
                storeSpec<String, String>("subms-remote-lookup") {
                    codec = StringCodec
                }
            )
            store.put("k", "v")
            hooked.afterRead = { _, read -> (read as L1Read.Hit).copy(ttl = subMs) }
            val present = store.lookupRemote("k")
            present.assert().isInstanceOf(Lookup.Present::class.java)
            (present as Lookup.Present).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(40_001L))

            hooked.afterRead = { _, read -> (read as L1Read.Hit).copy(ttl = Duration.ZERO) }
            val zeroTtl = store.lookupRemote("k")
            zeroTtl.assert().isInstanceOf(Lookup.Present::class.java)
            (zeroTtl as Lookup.Present).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(40_000L))
            hooked.afterRead = null

            // transientEntry：版本推进填充返回临时结果（不写 L2），亚毫秒 localMaxAge 不截断为 0
            val versioned = runtime.create(
                versionedCacheSpec<String, String>("subms-transient") {
                    codec = StringCodec
                    versionedLoader = CacheLoader { Versioned("v2", 2L) }
                    policy {
                        ttl = Duration.ofMinutes(1)
                        ttlJitter = Duration.ZERO
                        localMaxAge = subMs
                    }
                }
            )
            versioned.putIfNewer("k", "v1", 1L)
            versioned.evict("k")
            val advanced = versioned.lookup("k")
            advanced.assert().isInstanceOf(Lookup.Present::class.java)
            (advanced as Lookup.Present).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(40_001L))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun subMillisecondRemoteTtlIsPreservedInVersionedRefreshKeep() {
        val clock = ManualClock(40_000L)
        val memory = InMemoryBackend(clock)
        val hooked = HookedBackend(memory)
        val runtime = CacheRuntime.builder()
            .backend(hooked)
            .clock(clock)
            .refreshExecutor { it.run() }
            .build()
        try {
            // CoherentEngine.refreshStep：刷新取得令牌但版本被拒绝时，保留的副本按亚毫秒 read.ttl 活 1 毫秒
            val loadCount = AtomicInteger()
            val refreshed = runtime.create(
                versionedCacheSpec<String, String>("subms-refresh-keep") {
                    codec = StringCodec
                    versionedLoader = CacheLoader {
                        if (loadCount.incrementAndGet() == 1) Versioned("v2", 2L) else Versioned("v1", 1L)
                    }
                    policy {
                        ttl = Duration.ofMillis(5)
                        ttlJitter = Duration.ZERO
                        localMaxAge = Duration.ofMillis(5)
                        refreshWindow = Duration.ofMillis(1)
                    }
                }
            )
            refreshed["k"].assert().isEqualTo("v2")
            clock.advance(Duration.ofMillis(4))
            // 刷新读到自定义存储返回的亚毫秒 ttl 且拿到令牌，随后 fill 因版本落后被 L1 拒绝，应保留 1 毫秒而不是当作已过期
            hooked.afterRead = { _, read -> (read as L1Read.Hit).copy(ttl = subMs) }
            refreshed["k"].assert().isEqualTo("v2")
            hooked.afterRead = null
            val kept = refreshed.lookup("k")
            kept.assert().isInstanceOf(Lookup.Present::class.java)
            (kept as Lookup.Present).expiresAt.assert().isEqualTo(Instant.ofEpochMilli(40_005L))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun inMemoryBackendHandlesSubMillisecondStallTimeoutEvictedLeaseAndRefresh() = runTest {
        // 1. awaitRunnable：亚毫秒 timeout 在虚拟时间 1ms 内恢复时不立即超时
        val stalledBackend = InMemoryBackend(commandTimeout = subMs)
        val stalledStore = stalledBackend.store(Keyspace("cocache:", "stall"))
        val stall = stalledBackend.stall()
        val readJob = async { stalledStore.read("k", null, null, subMs) }
        runCurrent()
        readJob.isCompleted.assert().isFalse()
        launch {
            delay(0)
            stall.close()
        }
        runCurrent()
        readJob.await().assert().isEqualTo(L1Read.Miss(false))

        // 卡顿超过 1ms 虚拟时间则超时
        stalledBackend.stall().use {
            val timedOut = async { runCatching { stalledStore.read("k", null, null, subMs) }.exceptionOrNull() }
            advanceTimeBy(1)
            runCurrent()
            timedOut.await().assert().isInstanceOf(IllegalStateException::class.java)
        }

        // 2. readEvicted 与 grantsRefresh：亚毫秒 lease.ttl / refresh.window / refresh.tokenTtl 均按至少 1 毫秒处理
        val clock = ManualClock(50_000L)
        val backend = InMemoryBackend(clock)
        val ks = Keyspace("cocache:", "mem")
        val store = backend.store(ks)
        val versioned = requireNotNull(store.versioned())
        val frame = InvalidationFrame.encode(NodeId.random(), listOf("cocache:mem:e"))

        // 构造 E 槽位并申请亚毫秒 lease
        versioned.putIfNewer("cocache:mem:e", Envelope.Scalar("v".toByteArray(), 1L), 1L, Duration.ofMinutes(1), frame)
        versioned.evictKeepingVersion("cocache:mem:e", Duration.ofMinutes(1), frame)
        val lease1 = LeaseRequest(Token(NodeId.random(), 1L), subMs)
        val lease2 = LeaseRequest(Token(NodeId.random(), 2L), subMs)
        store.read("cocache:mem:e", lease1, null, null).assert().isEqualTo(L1Read.Miss(true))
        store.read("cocache:mem:e", lease2, null, null).assert().isEqualTo(L1Read.Leased(Duration.ofMillis(1)))
        clock.advance(Duration.ofMillis(1))
        store.read("cocache:mem:e", lease2, null, null).assert().isEqualTo(L1Read.Leased(Duration.ZERO))
        clock.advance(Duration.ofMillis(1))
        store.read("cocache:mem:e", lease2, null, null).assert().isEqualTo(L1Read.Miss(true))

        // 构造剩余寿命 1ms 的值并申请亚毫秒 refreshWindow 与 refresh.tokenTtl
        store.put("cocache:mem:r", Envelope.Scalar("v".toByteArray()), Duration.ofMillis(1), frame)
        val refresh1 = RefreshRequest(subMs, Token(NodeId.random(), 10L), subMs)
        val refresh2 = RefreshRequest(subMs, Token(NodeId.random(), 11L), subMs)
        val firstHit = store.read("cocache:mem:r", null, refresh1, null) as L1Read.Hit
        firstHit.refreshGranted.assert().isTrue()
        // 同一毫秒时令牌仍有效，不能被抢占
        (store.read("cocache:mem:r", null, refresh2, null) as L1Read.Hit).refreshGranted.assert().isFalse()

        // 更长 TTL 上检验 refresh.tokenTtl 至少 1 毫秒：前进 1ms 仍不可抢占，前进 2ms 后可抢占
        store.put("cocache:mem:r2", Envelope.Scalar("v".toByteArray()), Duration.ofMillis(5), frame)
        val wide1 = RefreshRequest(Duration.ofMillis(5), Token(NodeId.random(), 20L), subMs)
        val wide2 = RefreshRequest(Duration.ofMillis(5), Token(NodeId.random(), 21L), subMs)
        (store.read("cocache:mem:r2", null, wide1, null) as L1Read.Hit).refreshGranted.assert().isTrue()
        clock.advance(Duration.ofMillis(1))
        (store.read("cocache:mem:r2", null, wide2, null) as L1Read.Hit).refreshGranted.assert().isFalse()
        clock.advance(Duration.ofMillis(1))
        (store.read("cocache:mem:r2", null, wide2, null) as L1Read.Hit).refreshGranted.assert().isTrue()
    }
}
