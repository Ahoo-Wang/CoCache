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

package me.ahoo.cocache.core.internal

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.future.future
import me.ahoo.cocache.core.engine.AsyncContext
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Concurrency.awaitOrFail
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private typealias BatchStarter = (
    List<String>,
    suspend (List<String>) -> BatchOutcome<String, String>,
) -> CompletableFuture<Map<String, String>>

/**
 * [SingleFlight.executeAllOutcomes] 的逐 key 结果发布与批量登记重入预检的回归用例：
 * - 批量加载部分 key 失败时，健康的 key 照常发布给合并等待者，失败只传给对应 key 与批量调用方；
 * - 批量登记先检查整批 key 的重入再写入 `calls`；登记迭代中途失败时以取消释放已登记的 key 给跟随者重试。
 */
class SingleFlightBatchOutcomeTest {
    private val context = AsyncContext(ForkJoinPool.commonPool())
    private val scope = context.scope
    private val flights = SingleFlight<String, String>()

    @AfterEach
    fun close() {
        context.close()
    }

    private fun sync(key: String, block: suspend () -> String): String =
        runSync { flights.executeSuspending(key, scope, block) }

    private fun async(key: String, block: suspend () -> String): CompletableFuture<String> =
        context.runAsync { flights.executeSuspending(key, scope, block) }

    private fun syncAll(keys: Collection<String>, block: suspend (List<String>) -> Map<String, String>): Map<String, String> =
        runSync { flights.executeAllSuspending(keys, scope, block) }

    private fun causeOf(future: CompletableFuture<*>): Throwable? = try {
        future.get(5, TimeUnit.SECONDS)
        null
    } catch (e: ExecutionException) {
        e.cause
    } catch (e: CancellationException) {
        e
    }

    @Test
    fun executeAllOutcomesPublishesHealthyKeysWhenAnotherKeyFails() {
        val starters: List<BatchStarter> = listOf(
            { keys, block ->
                val done = CompletableFuture<Map<String, String>>()
                fork("sync-batch") {
                    runCatching { runSync { flights.executeAllOutcomes(keys, scope, block) } }
                        .fold(done::complete, done::completeExceptionally)
                }
                done
            },
            { keys, block -> context.runAsync { flights.executeAllOutcomes(keys, scope, block) } },
            { keys, block ->
                scope.future(start = CoroutineStart.UNDISPATCHED) { flights.executeAllOutcomes(keys, scope, block) }
            },
        )
        starters.forEach { start ->
            val started = CountDownLatch(1)
            val gate = CompletableFuture<BatchOutcome<String, String>>()
            val failure = IllegalStateException("bad key failed")
            val batch = start(listOf("good", "bad")) {
                started.countDown()
                gate.awaitOriginal()
            }
            started.awaitOrFail("batch started")
            val goodFollower = async("good") { "fallback-good" }
            val badFollower = async("bad") { "fallback-bad" }
            gate.complete(BatchOutcome(mapOf("good" to "ok"), mapOf("bad" to failure)))
            causeOf(batch).assert().isSameAs(failure)
            goodFollower.get(5, TimeUnit.SECONDS).assert().isEqualTo("ok")
            causeOf(badFollower).assert().isSameAs(failure)
            awaitCondition { flights.inFlight == 0 }
        }
    }

    @Test
    fun batchRegisterPreChecksReentrancyAndMidRegisterFailureLetsFollowersRetry() {
        val error = runCatching {
            sync("k") {
                flights.inFlight.assert().isEqualTo(1)
                syncAll(listOf("good", "k")) { keys -> keys.associateWith { "v" } }.getValue("k")
            }
        }.exceptionOrNull()
        error.assert().isInstanceOf(IllegalStateException::class.java)
        flights.inFlight.assert().isEqualTo(0)

        val registeredGood = CountDownLatch(1)
        val followerJoined = CountDownLatch(1)
        val registerFailure = IllegalStateException("iterator boom")
        val flakyKeys = object : AbstractList<String>() {
            private val iteratorPass = AtomicInteger()

            override val size: Int = 2
            override fun get(index: Int): String = if (index == 0) "good" else "other"

            override fun iterator(): MutableIterator<String> {
                val pass = iteratorPass.incrementAndGet()
                return object : MutableIterator<String> {
                    private var i = 0
                    override fun hasNext(): Boolean = i < 2
                    override fun next(): String {
                        val current = i++
                        if (pass == 2 && current == 1) {
                            registeredGood.countDown()
                            followerJoined.awaitOrFail("follower joined")
                            throw registerFailure
                        }
                        return if (current == 0) "good" else "other"
                    }

                    override fun remove() = throw UnsupportedOperationException()
                }
            }
        }
        val batch = fork("failing-register") {
            runCatching { syncAll(flakyKeys) { keys -> keys.associateWith { "batch-$it" } } }.exceptionOrNull()
        }
        registeredGood.awaitOrFail("good registered")
        val follower = async("good") { "retried-good" }
        awaitCondition("follower joined good") { !follower.isDone }
        followerJoined.countDown()
        batch.join().assert().isSameAs(registerFailure)
        follower.get(5, TimeUnit.SECONDS).assert().isEqualTo("retried-good")
        awaitCondition { flights.inFlight == 0 }
    }
}
