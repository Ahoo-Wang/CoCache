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

import me.ahoo.cocache.core.engine.AsyncContext
import me.ahoo.cocache.test.Concurrency.awaitOrFail
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 跟随者不接受的失败（没有数据源的读取合并到别人的回源，`CoherentEngine.rejectedFailures`）：自行运行，而不是继承它。
 */
@Timeout(30)
class SingleFlightRejectedFailureTest {
    private class LoadTimedOut : RuntimeException()

    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val context = AsyncContext(executor)
    private val scope = context.scope

    @AfterEach
    fun destroy() {
        context.close()
        executor.close()
    }

    /**
     * 接受的失败照常交给跟随者；不接受的自行运行。批量中这样的 key 不在结果里，由调用方改走单 key 路径。
     */
    @Test
    fun followersRunThemselvesInsteadOfAcceptingARejectedFailure() {
        val flights = SingleFlight<String, String>()
        val gate = CompletableFuture<String>()
        val boom = IllegalArgumentException("boom")
        val leader = context.runAsync { flights.executeSuspending("k", scope) { gate.awaitOriginal() } }
        val rejecting = context.runAsync { flights.executeSuspending("k", scope, { it === boom }) { "own" } }
        val accepting = context.runAsync { flights.executeSuspending("k", scope, { it !== boom }) { "own" } }
        val batch = context.runAsync {
            flights.executeAllOutcomes(listOf("k", "b"), scope, { it === boom }) { keys ->
                BatchOutcome(keys.associateWith { "own-$it" })
            }
        }
        gate.completeExceptionally(boom)
        leader.failure().assert().isSameAs(boom)
        accepting.failure().assert().isSameAs(boom)
        rejecting.get(5, TimeUnit.SECONDS).assert().isEqualTo("own")
        batch.get(5, TimeUnit.SECONDS).assert().isEqualTo(mapOf("b" to "own-b"))
        flights.inFlight.assert().isEqualTo(0)
    }

    /**
     * 等待超时同样按 rejects 判断：不接受时注销卡住的加载，自己领头。
     */
    @Test
    fun aRejectedTimeoutTakesOverTheStuckLoad() {
        val flights = SingleFlight<String, String>(TimeUnit.MILLISECONDS.toNanos(200)) { LoadTimedOut() }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stuck = fork("stuck") {
            runSync {
                flights.executeSuspending("k", scope) {
                    started.countDown()
                    release.awaitOrFail("release the stuck leader")
                    "stuck"
                }
            }
        }
        started.awaitOrFail("stuck leader started")
        val follower = fork("follower") {
            runSync { flights.executeSuspending("k", scope, { it is LoadTimedOut }) { "own" } }
        }
        follower.join().assert().isEqualTo("own")
        release.countDown()
        stuck.join().assert().isEqualTo("stuck")
        flights.inFlight.assert().isEqualTo(0)
    }

    private fun CompletableFuture<*>.failure(): Throwable? =
        runCatching { get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause
}
