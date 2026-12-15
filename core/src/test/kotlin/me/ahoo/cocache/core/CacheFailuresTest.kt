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

package me.ahoo.cocache.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.CacheWriteException
import me.ahoo.cocache.api.spi.Envelope
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/**
 * [CacheFailures]：失败分类（[CacheFailures.isTransient]）与同步 / 挂起 / 异步降级辅助
 * （[CacheFailures.recoverTransient]、[CacheFailures.recoverTransientCompose]）。
 */
class CacheFailuresTest {
    private val foreign = ForeignFormatException("c", "cocache:c:k", 0, 2, null)

    @Test
    fun classifiesEachFailure() {
        val transient = listOf(
            SourceLoadTimeoutException("c", Duration.ofSeconds(1)),
            SourceLoadRejectedException("c", LoadPolicy()),
            SourceLoadCancelledException("c", CancellationException("cancelled")),
            CacheReadException("c", "read", IllegalStateException("L1 down")),
            CacheWriteException("c", "put", IllegalStateException("L1 down")),
            CacheWriteException("c", "put", IllegalStateException("not sent"), outcomeUnknown = false),
        )
        transient.forEach {
            CacheFailures.isTransient(it).assert().withFailMessage { "$it must be transient" }.isTrue()
        }
        val permanent = listOf(
            CacheReadException("c", "read", foreign),
            CacheWriteException("c", "add", foreign),
            UnsupportedOperationException("no conditional writes"),
            IllegalArgumentException("bad key"),
            IllegalStateException("loader failed"),
            CancellationException("caller cancelled"),
            InterruptedException("interrupted"),
            CompletionException("no cause", null),
        )
        permanent.forEach {
            CacheFailures.isTransient(it).assert().withFailMessage { "$it must not be transient" }.isFalse()
        }
    }

    /**
     * 异步视图的 future 以原始异常完成，`join()` / `get()` 再包一层：先拆开。
     */
    @Test
    fun unwrapsFutureWrappers() {
        val timeout = SourceLoadTimeoutException("c", Duration.ofSeconds(1))
        CacheFailures.isTransient(CompletionException(timeout)).assert().isTrue()
        val unreadable = CacheReadException("c", "read", foreign)
        CacheFailures.isTransient(ExecutionException(CompletionException(unreadable))).assert().isFalse()
    }

    @Test
    fun classifiesWhatTheEngineThrows() {
        HookedBackend(InMemoryBackend()).use { backend ->
            CacheRuntime.builder().backend(backend).build().use { runtime ->
                val store = runtime.create(storeSpec<String, String>("failures") { codec = StringCodec })
                backend.failReads = true
                val read = runCatching { store["k"] }.exceptionOrNull()
                read.assert().isInstanceOf(CacheReadException::class.java)
                CacheFailures.isTransient(requireNotNull(read)).assert().isTrue()
                val asyncRead = runCatching { store.async().get("k").join() }.exceptionOrNull()
                asyncRead.assert().isInstanceOf(CompletionException::class.java)
                CacheFailures.isTransient(requireNotNull(asyncRead)).assert().isTrue()
                backend.failReads = false

                backend.failWrites = true
                val write = runCatching { store.put("k", "v") }.exceptionOrNull()
                write.assert().isInstanceOf(CacheWriteException::class.java)
                CacheFailures.isTransient(requireNotNull(write)).assert().isTrue()
                backend.failWrites = false

                // 读不懂的内容（不是本协议写入的）：重试读到的仍是它
                val keyspace = Keyspace("cocache:", "failures")
                (backend.delegate as InMemoryBackend)
                    .writeForeign(keyspace, keyspace.storageKey("old"), Envelope.Scalar("x".toByteArray()), 0, null)
                val unreadable = runCatching { store["old"] }.exceptionOrNull()
                unreadable.assert().isInstanceOf(CacheReadException::class.java)
                unreadable?.cause.assert().isInstanceOf(ForeignFormatException::class.java)
                CacheFailures.isTransient(requireNotNull(unreadable)).assert().isFalse()
            }
        }
    }

    @Test
    fun recoverTransientSyncReturnsValueAndSupportsNullable() {
        val fallbackCalled = AtomicBoolean(false)
        val value = CacheFailures.recoverTransient({ "hit" }) {
            fallbackCalled.set(true)
            "fallback"
        }
        value.assert().isEqualTo("hit")
        fallbackCalled.get().assert().isFalse()

        val nullableHit: String? = CacheFailures.recoverTransient({ null }) {
            fallbackCalled.set(true)
            "fallback"
        }
        nullableHit.assert().isNull()
        fallbackCalled.get().assert().isFalse()

        val nullableFallback: String? = CacheFailures.recoverTransient<String?>(
            action = { throw CacheReadException("c", "read", IllegalStateException("down")) },
            fallback = { null },
        )
        nullableFallback.assert().isNull()
    }

    @Test
    fun recoverTransientSyncRecoversAndUnwrapsTransientFailures() {
        val timeout = SourceLoadTimeoutException("c", Duration.ofSeconds(1))
        val rejected = SourceLoadRejectedException("c", LoadPolicy())
        val loadCancelled = SourceLoadCancelledException("c", CancellationException("source cancelled"))
        val readError = CacheReadException("c", "read", IllegalStateException("down"))
        val writeUnknown = CacheWriteException("c", "put", IllegalStateException("timeout"))
        val writeKnown = CacheWriteException("c", "put", IllegalStateException("disconnected"), outcomeUnknown = false)

        val cases: List<Pair<Exception, Throwable>> = listOf(
            timeout to timeout,
            rejected to rejected,
            loadCancelled to loadCancelled,
            readError to readError,
            writeUnknown to writeUnknown,
            writeKnown to writeKnown,
            CompletionException(timeout) to timeout,
            ExecutionException(CompletionException(writeUnknown)) to writeUnknown,
        )

        cases.forEach { (thrown, expectedUnwrapped) ->
            val seen = AtomicReference<Throwable>()
            val result = CacheFailures.recoverTransient({ throw thrown }) { error ->
                seen.set(error)
                "recovered"
            }
            result.assert().isEqualTo("recovered")
            seen.get().assert().isSameAs(expectedUnwrapped)
        }
    }

    @Test
    fun recoverTransientSyncRethrowsNonTransientAndErrorUntouched() {
        val nonTransient: List<Exception> = listOf(
            CancellationException("caller cancelled"),
            CompletionException(CancellationException("wrapped cancel")),
            ExecutionException(CancellationException("exec cancel")),
            InterruptedException("interrupted"),
            CacheReadException("c", "read", foreign),
            CacheWriteException("c", "add", foreign),
            CompletionException(CacheReadException("c", "read", foreign)),
            IllegalArgumentException("unpaired surrogate"),
            UnsupportedOperationException("read-only"),
            IllegalStateException("loader boom"),
            CompletionException("no cause", null),
        )

        nonTransient.forEach { failure ->
            val fallbackCalled = AtomicBoolean(false)
            val thrown = runCatching {
                CacheFailures.recoverTransient({ throw failure }) {
                    fallbackCalled.set(true)
                    "fallback"
                }
            }.exceptionOrNull()
            thrown.assert().withFailMessage { "$failure must be rethrown untouched" }.isSameAs(failure)
            fallbackCalled.get().assert().isFalse()
        }

        val fatal = AssertionError("fatal error")
        val fallbackCalled = AtomicBoolean(false)
        val caughtError = try {
            CacheFailures.recoverTransient<String>({ throw fatal }) {
                fallbackCalled.set(true)
                "fallback"
            }
            null
        } catch (e: AssertionError) {
            e
        }
        caughtError.assert().isSameAs(fatal)
        fallbackCalled.get().assert().isFalse()
    }

    @Test
    fun recoverTransientSyncPropagatesFallbackExceptionAndAllowsNonLocalReturn() {
        val fallbackFailure = SourceLoadTimeoutException("c", Duration.ofSeconds(2))
        val thrown = runCatching {
            CacheFailures.recoverTransient<String>(
                action = { throw CacheReadException("c", "read", IllegalStateException("down")) },
                fallback = { throw fallbackFailure },
            )
        }.exceptionOrNull()
        thrown.assert().isSameAs(fallbackFailure)

        fun earlyReturn(): String {
            CacheFailures.recoverTransient<String>(
                { throw CacheReadException("c", "read", IllegalStateException("down")) }
            ) {
                return "non-local"
            }
            return "unreachable"
        }
        earlyReturn().assert().isEqualTo("non-local")
    }

    @Test
    fun recoverTransientSuspendingRecoversAndRespectsCoroutineCancellation(): Unit = runBlocking {
        // 挂起 action 与挂起 fallback：正常恢复
        HookedBackend(InMemoryBackend()).use { backend ->
            CacheRuntime.builder().backend(backend).build().use { runtime ->
                val store = runtime.create(storeSpec<String, String>("suspend-failures") { codec = StringCodec })
                backend.failReads = true
                val seen = AtomicReference<Throwable>()
                val recovered = CacheFailures.recoverTransient({
                    yield()
                    store.suspending().get("k")
                }) { error ->
                    yield()
                    seen.set(error)
                    "stale"
                }
                recovered.assert().isEqualTo("stale")
                seen.get().assert().isInstanceOf(CacheReadException::class.java)
            }
        }

        // SourceLoadCancelledException 是暂时失败，进入 fallback
        val sourceCancelled = SourceLoadCancelledException("c", CancellationException("source"))
        val seenSourceCancel = AtomicReference<Throwable>()
        val recoveredSourceCancel = CacheFailures.recoverTransient({
            yield()
            throw sourceCancelled
        }) { error ->
            yield()
            seenSourceCancel.set(error)
            "fallback"
        }
        recoveredSourceCancel.assert().isEqualTo("fallback")
        seenSourceCancel.get().assert().isSameAs(sourceCancelled)

        // 协程自身被取消：CancellationException 必须原样重抛，不进入 fallback
        val entered = CompletableDeferred<Unit>()
        val neverCompletes = CompletableDeferred<String>()
        val fallbackCalled = AtomicBoolean(false)
        val job = async {
            CacheFailures.recoverTransient({
                entered.complete(Unit)
                neverCompletes.await()
            }) {
                fallbackCalled.set(true)
                "fallback"
            }
        }
        entered.await()
        job.cancel()
        val thrown = runCatching { job.await() }.exceptionOrNull()
        thrown.assert().isInstanceOf(CancellationException::class.java)
        fallbackCalled.get().assert().isFalse()
    }

    @Test
    fun recoverTransientAsyncRecoversAndUnwraps() {
        // 正常完成（含 null）不调用 fallback
        val fallbackCalled = AtomicBoolean(false)
        val ok = CacheFailures.recoverTransient(CompletableFuture.completedFuture("ok")) {
            fallbackCalled.set(true)
            "fallback"
        }.join()
        ok.assert().isEqualTo("ok")
        fallbackCalled.get().assert().isFalse()

        val nullableOk: String? = CacheFailures.recoverTransient(CompletableFuture.completedFuture<String?>(null)) {
            fallbackCalled.set(true)
            "fallback"
        }.join()
        nullableOk.assert().isNull()
        fallbackCalled.get().assert().isFalse()

        // 暂时失败（含嵌套包装）拆包后交给 fallback
        val timeout = SourceLoadTimeoutException("c", Duration.ofSeconds(1))
        val wrapped = ExecutionException(CompletionException(timeout))
        val seen = AtomicReference<Throwable>()
        val recovered = CacheFailures.recoverTransient(CompletableFuture.failedFuture<String>(wrapped)) { error ->
            seen.set(error)
            "fallback"
        }.join()
        recovered.assert().isEqualTo("fallback")
        seen.get().assert().isSameAs(timeout)

        // fallback 返回 null
        val recoveredNull: String? = CacheFailures.recoverTransient(
            CompletableFuture.failedFuture<String?>(timeout),
        ) { null }.join()
        recoveredNull.assert().isNull()

        // 真实引擎的异步视图读取失败
        HookedBackend(InMemoryBackend()).use { backend ->
            CacheRuntime.builder().backend(backend).build().use { runtime ->
                val store = runtime.create(storeSpec<String, String>("async-failures") { codec = StringCodec })
                backend.failReads = true
                val engineSeen = AtomicReference<Throwable>()
                val engineRecovered = CacheFailures.recoverTransient(store.async().get("k")) { error ->
                    engineSeen.set(error)
                    "stale"
                }.join()
                engineRecovered.assert().isEqualTo("stale")
                engineSeen.get().assert().isInstanceOf(CacheReadException::class.java)
            }
        }
    }

    @Test
    fun recoverTransientAsyncPreservesNonTransientAndFallbackErrors() {
        // 非暂时失败不调用 fallback，不二次包装 CompletionException
        val unreadable = CacheReadException("c", "read", foreign)
        val badArg = IllegalArgumentException("bad")
        val readOnly = UnsupportedOperationException("ro")
        val cancelled = CancellationException("cancelled")
        val interrupted = InterruptedException("interrupted")
        val fatal = AssertionError("fatal")
        val nonTransientCases: List<Pair<Throwable, Throwable>> = listOf(
            unreadable to unreadable,
            CompletionException(unreadable) to unreadable,
            ExecutionException(CompletionException(badArg)) to badArg,
            readOnly to readOnly,
            cancelled to cancelled,
            interrupted to interrupted,
            fatal to fatal,
        )
        nonTransientCases.forEach { (input, expected) ->
            val called = AtomicBoolean(false)
            val future = CacheFailures.recoverTransient(CompletableFuture.failedFuture<String>(input)) {
                called.set(true)
                "fallback"
            }
            val joined = runCatching { future.join() }.exceptionOrNull()
            joined.assert().isInstanceOf(CompletionException::class.java)
            requireNotNull(joined).cause.assert().isSameAs(expected)
            called.get().assert().isFalse()
        }

        // 无 cause 的 CompletionException 原样失败
        val bareCompletion = CompletionException("no cause", null)
        val bareCalled = AtomicBoolean(false)
        val bareJoined = runCatching {
            CacheFailures.recoverTransient(CompletableFuture.failedFuture<String>(bareCompletion)) {
                bareCalled.set(true)
                "fallback"
            }.join()
        }.exceptionOrNull()
        bareJoined.assert().isSameAs(bareCompletion)
        bareCalled.get().assert().isFalse()

        // fallback 自己抛出的异常向上传播
        val timeout = SourceLoadTimeoutException("c", Duration.ofSeconds(1))
        val fallbackBoom = IllegalStateException("fallback boom")
        val boomJoined = runCatching {
            CacheFailures.recoverTransient(CompletableFuture.failedFuture<String>(timeout)) {
                throw fallbackBoom
            }.join()
        }.exceptionOrNull()
        boomJoined.assert().isInstanceOf(CompletionException::class.java)
        boomJoined?.cause.assert().isSameAs(fallbackBoom)
    }

    @Test
    fun recoverTransientComposeRecoversAsynchronously() {
        val fallbackCalled = AtomicBoolean(false)
        val ok = CacheFailures.recoverTransientCompose(CompletableFuture.completedFuture("ok")) {
            fallbackCalled.set(true)
            CompletableFuture.completedFuture("fallback")
        }.join()
        ok.assert().isEqualTo("ok")
        fallbackCalled.get().assert().isFalse()

        // 暂时失败经异步 fallback 恢复
        val writeError = CacheWriteException("c", "put", IllegalStateException("timeout"))
        val seen = AtomicReference<Throwable>()
        val recovered = CacheFailures.recoverTransientCompose(
            CompletableFuture.failedFuture<String>(CompletionException(writeError)),
        ) { error ->
            seen.set(error)
            CompletableFuture.completedFuture("async-fallback")
        }.join()
        recovered.assert().isEqualTo("async-fallback")
        seen.get().assert().isSameAs(writeError)

        // 真实引擎的异步视图 + 异步 fallback
        HookedBackend(InMemoryBackend()).use { backend ->
            CacheRuntime.builder().backend(backend).build().use { runtime ->
                val store = runtime.create(storeSpec<String, String>("async-compose-failures") { codec = StringCodec })
                backend.failReads = true
                val engineRecovered = CacheFailures.recoverTransientCompose(store.async().get("k")) {
                    CompletableFuture.completedFuture("from-db")
                }.join()
                engineRecovered.assert().isEqualTo("from-db")
            }
        }
    }

    @Test
    fun recoverTransientComposePreservesNonTransientAndFallbackErrors() {
        val writeError = CacheWriteException("c", "put", IllegalStateException("timeout"))

        // 非暂时失败不调用 fallback，不二次包装 CompletionException
        val loaderError = IllegalStateException("loader boom")
        val nonTransientCalled = AtomicBoolean(false)
        val nonTransientJoined = runCatching {
            CacheFailures.recoverTransientCompose(
                CompletableFuture.failedFuture<String>(CompletionException(loaderError)),
            ) {
                nonTransientCalled.set(true)
                CompletableFuture.completedFuture("fallback")
            }.join()
        }.exceptionOrNull()
        nonTransientJoined.assert().isInstanceOf(CompletionException::class.java)
        nonTransientJoined?.cause.assert().isSameAs(loaderError)
        nonTransientCalled.get().assert().isFalse()

        // 异步 fallback 返回失败的 CompletionStage
        val fallbackStageError = IllegalStateException("async fallback failed")
        val failedStageJoined = runCatching {
            CacheFailures.recoverTransientCompose(CompletableFuture.failedFuture<String>(writeError)) {
                CompletableFuture.failedFuture<String>(fallbackStageError) as CompletionStage<String>
            }.join()
        }.exceptionOrNull()
        failedStageJoined.assert().isInstanceOf(CompletionException::class.java)
        failedStageJoined?.cause.assert().isSameAs(fallbackStageError)

        // 异步 fallback 同步抛出异常
        val syncThrowError = IllegalStateException("sync throw in compose fallback")
        val syncThrowJoined = runCatching {
            CacheFailures.recoverTransientCompose(CompletableFuture.failedFuture<String>(writeError)) {
                throw syncThrowError
            }.join()
        }.exceptionOrNull()
        syncThrowJoined.assert().isInstanceOf(CompletionException::class.java)
        syncThrowJoined?.cause.assert().isSameAs(syncThrowError)
    }
}
