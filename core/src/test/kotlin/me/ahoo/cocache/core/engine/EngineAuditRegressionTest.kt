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

import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.Codec
import me.ahoo.cocache.api.Lookup
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.spi.Envelope
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.ForeignFormatException
import me.ahoo.cocache.core.RetryPolicy
import me.ahoo.cocache.core.TtlFunction
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.DefaultPolicies
import me.ahoo.cocache.core.policy.InvalidateFailureMode
import me.ahoo.cocache.core.policy.ReadFailureMode
import me.ahoo.cocache.core.policy.UnknownReadMode
import me.ahoo.cocache.core.setStoreSpec
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.core.versionedCacheSpec
import me.ahoo.cocache.core.versionedStoreSpec
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Concurrency.awaitOrFail
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 引擎与并发原语缺陷回归用例：
 * - 批量 SingleFlight 局部失败不牵连合并到健康 key 的并发读取（`Store`、`SetStore`、`Cache`）；
 * - [InvalidationRetrier.close] 与调度/重试的并发竞态（不重复 `onGiveUp`、计数不为负、不静默丢弃任务）；
 * - `VersionedCache` 墓碑不设刷新点、不触发提前刷新、不计入 `refreshSkipped`；
 * - 空批量与非法 key 不触发 `ttlClamped` 或污染 `observedEntryTtl`；
 * - `readFailure = THROW` 与外部来源下，批量读取中处于失效重试中的 key 仍绕过 L1 完成；
 * - 批量回收遇到线程中断时经 `rethrowIfFatal` 立即中止；
 * - `VersionedStore.getVersioned` 不受 `unknownRead = ABSENT` 影响，L1 读失败总是抛出。
 */
class EngineAuditRegressionTest {
    private val clock = ManualClock()
    private val memory = InMemoryBackend(clock)
    private val backend = HookedBackend(memory)
    private var refreshExecutor: Executor = Executor { it.run() }
    private val runtimes = mutableListOf<CacheRuntime>()

    @AfterEach
    fun destroy() {
        runtimes.forEach { it.close() }
    }

    private fun runtime(
        retryPolicy: RetryPolicy = RetryPolicy(
            initialBackoff = Duration.ofHours(1),
            maxBackoff = Duration.ofHours(1)
        )
    ): CacheRuntime = CacheRuntime.builder()
        .backend(backend)
        .clock(clock)
        .refreshExecutor { refreshExecutor.execute(it) }
        .retryPolicy(retryPolicy)
        .build()
        .also { runtimes += it }

    private fun unwrap(error: Throwable?): Throwable? =
        if (error is CompletionException) error.cause ?: error else error

    // ---------------------------------------------------------------------------------------------
    // 批量 SingleFlight 局部失败不牵连健康 key 的合并等待者
    // ---------------------------------------------------------------------------------------------

    @Test
    fun storeBatchFailureDoesNotPoisonCoalescedSingleKeyRead() {
        val spec = storeSpec<String, String>("store-batch") { codec = StringCodec }
        val store = runtime().create(spec)
        store.put("good", "ok")
        // 清除本节点 L2，并在 L1 中给 "bad" 写入读不懂的格式 0 内容
        requireNotNull(runtimes.last().admin("store-batch")).clearLocal()
        memory.writeForeign(
            spec.keyspace,
            spec.keyspace.storageKey("bad"),
            Envelope.Scalar("corrupt".toByteArray()),
            format = 0,
            ttl = null
        )

        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.afterReadAll = { reads ->
            reading.countDown()
            release.awaitOrFail("release readAll")
            reads
        }
        val batch = fork("store-batch") { runCatching { store.getAll(listOf("good", "bad")) } }
        reading.awaitOrFail("store readAll in flight")
        val single = fork("store-single") { store["good"] }
        awaitCondition("single read joined batch flight") { single.parked }
        release.countDown()

        val batchError = batch.join().exceptionOrNull()
        batchError.assert().isInstanceOf(CacheReadException::class.java)
        batchError?.cause.assert().isInstanceOf(ForeignFormatException::class.java)
        // 健康 key 的合并调用方照常拿到值，不受同批中 "bad" 失败牵连
        single.join().assert().isEqualTo("ok")
    }

    @Test
    fun setStoreBatchFailureDoesNotPoisonCoalescedSingleKeyRead() {
        val spec = setStoreSpec<String, String>("set-batch") { elementCodec = StringCodec }
        val sets = runtime().create(spec)
        sets.add("good", listOf("a", "b"))
        requireNotNull(runtimes.last().admin("set-batch")).clearLocal()
        memory.writeForeign(
            spec.keyspace,
            spec.keyspace.storageKey("bad"),
            Envelope.Scalar("not-a-set".toByteArray()),
            format = 0,
            ttl = null
        )

        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.afterReadAll = { reads ->
            reading.countDown()
            release.awaitOrFail("release set readAll")
            reads
        }
        val batch = fork("set-batch") { runCatching { sets.getAll(listOf("good", "bad")) } }
        reading.awaitOrFail("set readAll in flight")
        val single = fork("set-single") { sets["good"] }
        awaitCondition("single set read joined batch flight") { single.parked }
        release.countDown()

        val batchError = batch.join().exceptionOrNull()
        batchError.assert().isInstanceOf(CacheReadException::class.java)
        batchError?.cause.assert().isInstanceOf(ForeignFormatException::class.java)
        single.join().assert().isEqualTo(setOf("a", "b"))
    }

    @Test
    fun cacheBatchReclaimFailureDoesNotPoisonCoalescedSingleKeyRead() {
        val loaderFailure = IllegalStateException("corrupt key reload failed")
        val spec = cacheSpec<String, String>("cache-batch-reclaim") {
            codec = StringCodec
            loader = object : CacheLoader<String, String> {
                override fun load(key: String): String {
                    if (key == "corrupt") {
                        throw loaderFailure
                    }
                    return "loaded-$key"
                }

                override fun loadAll(keys: Collection<String>): Map<String, String> =
                    keys.associateWith { "batch-$it" }
            }
        }
        val cache = runtime().create(spec)
        cache.put("good", "ok")
        requireNotNull(runtimes.last().admin("cache-batch-reclaim")).clearLocal()
        memory.writeForeign(
            spec.keyspace,
            spec.keyspace.storageKey("corrupt"),
            Envelope.Scalar("old".toByteArray()),
            format = 0,
            ttl = null
        )

        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.afterReadAll = { reads ->
            reading.countDown()
            release.awaitOrFail("release cache readAll")
            reads
        }
        val batch = fork("cache-batch") { runCatching { cache.getAll(listOf("good", "corrupt")) } }
        reading.awaitOrFail("cache readAll in flight")
        val single = fork("cache-single") { cache["good"] }
        awaitCondition("single cache read joined batch flight") { single.parked }
        release.countDown()

        batch.join().exceptionOrNull().assert().isSameAs(loaderFailure)
        single.join().assert().isEqualTo("ok")
    }

    // ---------------------------------------------------------------------------------------------
    // InvalidationRetrier.close() 与 schedule() / run() 并发竞态
    // ---------------------------------------------------------------------------------------------

    @Test
    fun retrierRejectsSubmissionsAfterCloseEvenBeforeSchedulerShutdown() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val retrier = InvalidationRetrier(scheduler, RetryPolicy())
            retrier.close()
            retrier.submit({}, {}, {}, {}).assert().isFalse()
            retrier.size.assert().isEqualTo(0)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun retrierCloseDuringRejectedScheduleDoesNotDoubleGiveUpOrGoNegative() {
        val giveUps = AtomicInteger()
        lateinit var retrier: InvalidationRetrier
        val racyScheduler = interceptingScheduler { _ ->
            // 模拟 close() 在 scheduled.add(task) 之后、scheduler.schedule() 之前完成关闭并排空任务
            retrier.close()
            throw RejectedExecutionException("shut down")
        }
        retrier = InvalidationRetrier(racyScheduler, RetryPolicy())
        // close() 已接管任务并回调一次 onGiveUp，因此 submit 返回 true，避免调用方二次放弃
        retrier.submit({}, {}, {}, { giveUps.incrementAndGet() }).assert().isTrue()
        giveUps.get().assert().isEqualTo(1)
        retrier.size.assert().isEqualTo(0)
    }

    @Test
    fun retrierCloseDuringAcceptedScheduleStillDrainsAndGivesUpOnce() {
        val giveUps = AtomicInteger()
        lateinit var retrier: InvalidationRetrier
        val racyScheduler = interceptingScheduler { _ ->
            // 模拟 close() 在 closed 检查之后、scheduler.schedule() 返回之前执行，而调度器随后被 shutdownNow 丢弃队列
            retrier.close()
            noopScheduledFuture()
        }
        retrier = InvalidationRetrier(racyScheduler, RetryPolicy())
        retrier.submit({}, {}, {}, { giveUps.incrementAndGet() }).assert().isTrue()
        giveUps.get().assert().isEqualTo(1)
        retrier.size.assert().isEqualTo(0)
    }

    @Test
    fun retrierCloseWhileActionRunningGivesUpOnceOnReschedule() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val retrier = InvalidationRetrier(
                scheduler,
                RetryPolicy(maxAttempts = 3, initialBackoff = Duration.ofMillis(1), maxBackoff = Duration.ofMillis(2))
            )
            val giveUps = AtomicInteger()
            val gaveUp = CountDownLatch(1)
            retrier.submit(
                action = {
                    retrier.close()
                    throw IllegalStateException("still failing")
                },
                onRetry = {},
                onSuccess = { throw AssertionError("should not succeed") },
                onGiveUp = {
                    giveUps.incrementAndGet()
                    gaveUp.countDown()
                }
            ).assert().isTrue()
            gaveUp.awaitOrFail("give up once")
            giveUps.get().assert().isEqualTo(1)
            retrier.size.assert().isEqualTo(0)
        } finally {
            scheduler.shutdownNow()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // VersionedCache 墓碑不参与提前刷新、不计入 refreshSkipped
    // ---------------------------------------------------------------------------------------------

    @Test
    fun versionedCacheTombstoneDoesNotScheduleRefreshOrCountRefreshSkipped() {
        // 场景 1：tombstoneTtl > refreshWindow，墓碑写入 L2 后不应设置 refreshAt，进入窗口后命中不触发刷新、不抹掉版本
        val longTombstone = runtime().create(
            versionedCacheSpec<String, String>("versioned-tombstone-long") {
                codec = StringCodec
                versionedLoader = CacheLoader { Versioned(null, 5L) }
                policy {
                    ttl = Duration.ofSeconds(10)
                    ttlJitter = Duration.ZERO
                    tombstoneTtl = Duration.ofSeconds(10)
                    localMaxAge = Duration.ofSeconds(9)
                    refreshWindow = Duration.ofSeconds(2)
                }
            }
        )
        val longAdmin = requireNotNull(runtimes.last().admin("versioned-tombstone-long"))
        longTombstone["k"].assert().isNull()
        longAdmin.inspect("k").local?.refreshAt.assert().isNull()
        longAdmin.metrics.refreshes.assert().isZero()
        longAdmin.metrics.refreshSkipped.assert().isZero()

        clock.advance(Duration.ofMillis(8_500))
        longTombstone["k"].assert().isNull()
        longAdmin.metrics.refreshes.assert().isZero()
        longAdmin.metrics.refreshSkipped.assert().isZero()

        // 场景 2：tombstoneTtl <= refreshWindow，墓碑不是值，不应误计入 refreshSkipped
        val shortTombstone = runtime().create(
            versionedCacheSpec<String, String>("versioned-tombstone-short") {
                codec = StringCodec
                versionedLoader = CacheLoader { Versioned(null, 5L) }
                policy {
                    ttl = Duration.ofSeconds(10)
                    ttlJitter = Duration.ZERO
                    tombstoneTtl = Duration.ofSeconds(1)
                    localMaxAge = Duration.ofSeconds(9)
                    refreshWindow = Duration.ofSeconds(2)
                }
            }
        )
        val shortAdmin = requireNotNull(runtimes.last().admin("versioned-tombstone-short"))
        shortTombstone["k"].assert().isNull()
        shortAdmin.inspect("k").local?.refreshAt.assert().isNull()
        shortAdmin.metrics.refreshSkipped.assert().isZero()
    }

    // ---------------------------------------------------------------------------------------------
    // 空批量与非法 key 不触发 ttlClamped 或污染 observedEntryTtl
    // ---------------------------------------------------------------------------------------------

    @Test
    fun cacheEmptyPutAllAndInvalidKeysDoNotCountTtlClamped() {
        val cache = runtime().create(
            cacheSpec<String, String>("clamped-cache") {
                codec = StringCodec
                externallySourced()
                policy = DefaultPolicies.CACHE.toBuilder().ttlCeiling(Duration.ofMinutes(1)).build()
            }
        )
        val metrics = requireNotNull(runtimes.last().metrics("clamped-cache"))
        val largeTtl = Duration.ofHours(1)
        cache.putAll(emptyMap(), largeTtl)
        cache.async().putAll(emptyMap(), largeTtl).join()
        Suspending.await { cache.suspending().putAll(emptyMap(), largeTtl) }
        metrics.ttlClamped.assert().isZero()

        val badKey = "\uD800"
        runCatching { cache.put(badKey, "v", largeTtl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { cache.putAll(mapOf(badKey to "v"), largeTtl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        metrics.ttlClamped.assert().isZero()
    }

    @Test
    fun authoritativeStoresDoNotRecordObservedEntryTtlOnRejectedInvalidKeys() {
        val badKey = "\uD800"
        val ttl = Duration.ofMinutes(5)
        val rt = runtime()
        val store = rt.create(storeSpec<String, String>("bad-key-store") { codec = StringCodec })
        val versioned = rt.create(versionedStoreSpec<String, String>("bad-key-versioned") { codec = StringCodec })
        val sets = rt.create(setStoreSpec<String, String>("bad-key-sets") { elementCodec = StringCodec })

        runCatching { store.put(badKey, "v", ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { store.putAll(mapOf(badKey to "v"), ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { store.putIfMatch(badKey, null, "v", ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        requireNotNull(rt.admin("bad-key-store")).observedEntryTtl.assert().isNull()
        store.async().putAll(mapOf("ok" to "v"), ttl).join()
        requireNotNull(rt.admin("bad-key-store")).observedEntryTtl.assert().isEqualTo(ttl)

        runCatching { versioned.putIfNewer(badKey, "v", 1L, ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { versioned.putIfNewer("ok", "v", Versioned.NO_VERSION, ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        requireNotNull(rt.admin("bad-key-versioned")).observedEntryTtl.assert().isNull()

        runCatching { sets.put(badKey, setOf("a"), ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { sets.putAll(mapOf(badKey to setOf("a")), ttl) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        requireNotNull(rt.admin("bad-key-sets")).observedEntryTtl.assert().isNull()
    }

    @Test
    fun storePutAllDoesNotInvokeTtlOfWhenLaterValueFailsEncoding() {
        val failingCodec = object : Codec<String> {
            override fun encode(value: String): ByteArray {
                require(value != "bad") { "cannot encode bad" }
                return StringCodec.encode(value)
            }

            override fun decode(bytes: ByteArray): String = StringCodec.decode(bytes)
        }
        val ttlCalls = AtomicInteger()
        val rt = runtime()
        val store = rt.create(
            storeSpec<String, String>("encode-fail-store") {
                codec = failingCodec
                ttlOf = TtlFunction { _, _ ->
                    ttlCalls.incrementAndGet()
                    Duration.ofMinutes(5)
                }
            }
        )
        runCatching { store.putAll(linkedMapOf("k1" to "good", "k2" to "bad")) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        ttlCalls.get().assert().isZero()
        requireNotNull(rt.admin("encode-fail-store")).observedEntryTtl.assert().isNull()
    }

    @Test
    fun setStoreOnHitDoesNotRecordObservedEntryTtlForAbsentEnvelope() {
        val rt = runtime()
        val sets = rt.create(setStoreSpec<String, String>("absent-ttl-sets") { elementCodec = StringCodec })
        backend.afterRead = { _, _ -> L1Read.Hit(Envelope.Absent, backend.format, Duration.ofSeconds(30)) }
        sets["k"].assert().isEmpty()
        requireNotNull(rt.admin("absent-ttl-sets")).observedEntryTtl.assert().isNull()
    }

    // ---------------------------------------------------------------------------------------------
    // 批量读取在 readFailure = THROW / 外部来源下仍对失效重试中的 key 绕过 L1
    // ---------------------------------------------------------------------------------------------

    @Test
    fun batchReadUnderThrowReadFailureStillLoadsPendingInvalidationKeys() {
        val cache = runtime().create(
            cacheSpec<String, String>("pending-throw") {
                codec = StringCodec
                loader = CacheLoader { "v-$it" }
                policy {
                    readFailure = ReadFailureMode.THROW
                    invalidateFailure = InvalidateFailureMode.RETRY
                }
            }
        )
        backend.failWrites = true
        cache.invalidate("pending")
        requireNotNull(runtimes.last().admin("pending-throw")).pendingInvalidationCount.assert().isEqualTo(1)

        backend.failAll = true
        val lookups = cache.lookupAll(listOf("pending", "normal"))
        lookups["pending"].assert().isInstanceOf(Lookup.Present::class.java)
        (lookups["pending"] as Lookup.Present).value.assert().isEqualTo("v-pending")
        lookups["normal"].assert().isInstanceOf(Lookup.Unknown::class.java)

        // 清空 L2 后验证 getAll 把 "pending" 放进 partialResult、仅把 "normal" 放进 unknownKeys
        requireNotNull(runtimes.last().admin("pending-throw")).clearLocal()
        val error = runCatching { cache.getAll(listOf("pending", "normal")) }.exceptionOrNull()
        error.assert().isInstanceOf(CacheReadException::class.java)
        val readError = error as CacheReadException
        readError.unknownKeys.assert().containsExactly("normal")
        readError.partialResult.assert().isEqualTo(mapOf("pending" to "v-pending"))
    }

    @Test
    fun batchReadOnExternalCacheStillBypassesPendingInvalidationKeys() {
        val cache = runtime().create(
            cacheSpec<String, String>("pending-external") {
                codec = StringCodec
                externallySourced()
                policy { invalidateFailure = InvalidateFailureMode.RETRY }
            }
        )
        backend.failWrites = true
        cache.invalidate("pending")
        requireNotNull(runtimes.last().admin("pending-external")).pendingInvalidationCount.assert().isEqualTo(1)

        backend.failAll = true
        val lookups = cache.lookupAll(listOf("pending", "normal"))
        lookups["pending"].assert().isInstanceOf(Lookup.Absent::class.java)
        lookups["normal"].assert().isInstanceOf(Lookup.Unknown::class.java)
    }

    // ---------------------------------------------------------------------------------------------
    // 批量回收遇到线程中断时经 rethrowIfFatal 立即中止，不再回收后续损坏 key
    // ---------------------------------------------------------------------------------------------

    @Test
    fun batchReclaimStopsImmediatelyOnThreadInterrupt() {
        val spec = cacheSpec<String, String>("reclaim-interrupt") {
            codec = StringCodec
            loader = CacheLoader { key ->
                when (key) {
                    "c1" -> throw IllegalStateException("c1 loader failed")
                    "c2" -> {
                        Thread.currentThread().interrupt()
                        throw InterruptedException("interrupted on c2")
                    }
                    else -> "v-$key"
                }
            }
        }
        val cache = runtime().create(spec)
        listOf("c1", "c2", "c3").forEach { key ->
            memory.writeForeign(
                spec.keyspace,
                spec.keyspace.storageKey(key),
                Envelope.Scalar("bad-$key".toByteArray()),
                format = 0,
                ttl = null
            )
        }
        val metrics = requireNotNull(runtimes.last().metrics("reclaim-interrupt"))
        val error = try {
            runCatching { cache.getAll(listOf("c1", "c2", "c3")) }.exceptionOrNull()
        } finally {
            Thread.interrupted()
        }
        error.assert().isInstanceOf(InterruptedException::class.java)
        // c1 与 c2 各回收一次后立即中断，不再对 c3 发起回收；c2 的 lease 已释放
        metrics.reclaims.assert().isEqualTo(2)
        Suspending.await {
            memory.store(spec.keyspace).read(spec.keyspace.storageKey("c2"), null, null, null)
        }.assert().isInstanceOf(L1Read.Miss::class.java)
    }

    // ---------------------------------------------------------------------------------------------
    // VersionedStore.getVersioned 不受 unknownRead = ABSENT 影响
    // ---------------------------------------------------------------------------------------------

    @Test
    fun versionedStoreGetVersionedAlwaysThrowsUnderUnknownReadAbsent() {
        val store = runtime().create(
            versionedStoreSpec<String, String>("versioned-unknown") {
                codec = StringCodec
                unknownRead = UnknownReadMode.ABSENT
            }
        )
        backend.failAll = true

        // get / lookup 按声明的 unknownRead = ABSENT 换算为不存在
        store["k"].assert().isNull()
        store.lookup("k").assert().isInstanceOf(Lookup.Absent::class.java)

        // getVersioned（三种视图）不受 unknownRead 影响，L1 读失败总是抛出 CacheReadException
        runCatching { store.getVersioned("k") }.exceptionOrNull()
            .assert().isInstanceOf(CacheReadException::class.java)
        unwrap(runCatching { store.async().getVersioned("k").join() }.exceptionOrNull())
            .assert().isInstanceOf(CacheReadException::class.java)
        runCatching { Suspending.await { store.suspending().getVersioned("k") } }.exceptionOrNull()
            .assert().isInstanceOf(CacheReadException::class.java)
    }

    private fun interceptingScheduler(onSchedule: (Runnable) -> ScheduledFuture<*>): ScheduledExecutorService =
        object : ScheduledExecutorService {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> = onSchedule(
                command
            )
            override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
                throw UnsupportedOperationException()
            override fun scheduleAtFixedRate(
                command: Runnable,
                initialDelay: Long,
                period: Long,
                unit: TimeUnit
            ): ScheduledFuture<*> = throw UnsupportedOperationException()
            override fun scheduleWithFixedDelay(
                command: Runnable,
                initialDelay: Long,
                delay: Long,
                unit: TimeUnit
            ): ScheduledFuture<*> = throw UnsupportedOperationException()
            override fun shutdown() = Unit
            override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
            override fun isShutdown(): Boolean = false
            override fun isTerminated(): Boolean = false
            override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
            override fun <T> submit(task: Callable<T>): Future<T> = throw UnsupportedOperationException()
            override fun <T> submit(task: Runnable, result: T): Future<T> = throw UnsupportedOperationException()
            override fun submit(task: Runnable): Future<*> = throw UnsupportedOperationException()
            override fun <T> invokeAll(tasks: MutableCollection<out Callable<T>>): MutableList<Future<T>> =
                throw UnsupportedOperationException()
            override fun <T> invokeAll(
                tasks: MutableCollection<out Callable<T>>,
                timeout: Long,
                unit: TimeUnit
            ): MutableList<Future<T>> = throw UnsupportedOperationException()
            override fun <T> invokeAny(tasks: MutableCollection<out Callable<T>>): T =
                throw UnsupportedOperationException()
            override fun <T> invokeAny(
                tasks: MutableCollection<out Callable<T>>,
                timeout: Long,
                unit: TimeUnit
            ): T = throw UnsupportedOperationException()
            override fun execute(command: Runnable) = throw UnsupportedOperationException()
        }

    private fun noopScheduledFuture(): ScheduledFuture<Any?> = object : ScheduledFuture<Any?> {
        override fun getDelay(unit: TimeUnit): Long = 0
        override fun compareTo(other: Delayed): Int = 0
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
        override fun isCancelled(): Boolean = false
        override fun isDone(): Boolean = false
        override fun get(): Any? = null
        override fun get(timeout: Long, unit: TimeUnit): Any? = null
    }
}
