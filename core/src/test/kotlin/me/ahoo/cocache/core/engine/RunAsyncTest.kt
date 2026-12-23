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

import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 协程核心的异步变体（[AsyncContext.runAsync]）交给用户的结果与异常。
 */
class RunAsyncTest {
    private fun failureOf(future: CompletableFuture<*>): Throwable? = try {
        future.get(5, TimeUnit.SECONDS)
        null
    } catch (e: ExecutionException) {
        e.cause
    }

    @Test
    fun runAsyncCompletesWithTheResult() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        try {
            context.runAsync {
                yield()
                "v"
            }.get(5, TimeUnit.SECONDS).assert().isEqualTo("v")
        } finally {
            context.close()
        }
    }

    @Test
    fun runAsyncFailsWithTheOriginalException() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        val failure = IllegalStateException("boom")
        try {
            failureOf(
                context.runAsync {
                    yield()
                    throw failure
                }
            ).assert().isSameAs(failure)
        } finally {
            context.close()
        }
    }

    /**
     * 执行器拒绝派发：kotlinx 取消协程，用户拿到的仍是那个 [RejectedExecutionException]。
     */
    @Test
    fun rejectedDispatchFailsWithTheRejection() {
        val rejection = RejectedExecutionException("full")
        val rejecting = Executor { throw rejection }
        val context = AsyncContext(rejecting)
        try {
            failureOf(
                context.runAsync {
                    yield()
                    "v"
                }
            ).assert().isSameAs(rejection)
        } finally {
            context.close()
        }
    }

    /**
     * 运行时关闭之后的调用不启动 block（否则它在第一个可取消的挂起点之前已执行，写入因此修改了 L1），返回以 [IllegalStateException]
     * 失败的 future，不同步抛出、不以取消结束。
     */
    @Test
    fun runAsyncAfterCloseFailsAsClosed() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        context.close()
        val started = AtomicBoolean()
        val result = context.runAsync {
            started.set(true)
            "v"
        }
        val failure = failureOf(result)
        failure.assert().isInstanceOf(IllegalStateException::class.java)
        failure?.message.assert().isEqualTo("CacheRuntime closed.")
        started.get().assert().withFailMessage { "the block started after the runtime was closed" }.isFalse()
    }

    /**
     * 关闭之前已经启动的调用：关闭取消作用域，它在下一个挂起点以 [IllegalStateException] 失败，不以取消结束。
     */
    @Test
    fun runAsyncInFlightAtCloseFailsAsClosed() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        val result = context.runAsync { CompletableFuture<String>().await() }
        context.close()
        val failure = failureOf(result)
        failure.assert().isInstanceOf(IllegalStateException::class.java)
        failure?.message.assert().isEqualTo("CacheRuntime closed.")
        failure?.cause.assert().isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun cancellingTheResultDoesNotCancelTheCoroutine() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        val gate = CompletableFuture<String>()
        val finished = CompletableFuture<String>()
        try {
            val result = context.runAsync {
                val value = gate.await()
                finished.complete(value)
                value
            }
            result.cancel(true)
            gate.complete("v")
            finished.get(5, TimeUnit.SECONDS).assert().isEqualTo("v")
        } finally {
            context.close()
        }
    }

    /**
     * 竞态窗口（TOCTOU）：`close()` 在 `if (closed)` 检查通过之后、`scope.future` 挂载子 Job 之前取消了作用域。
     * 协程体入口的 `ensureActive()` 必须立刻以取消退出，绝不启动 `block`（避免 UNDISPATCHED 同步进入不可取消的 L1 写入或读取）。
     */
    @Test
    fun runAsyncWithCancelledScopeNeverStartsBlock() {
        val context = AsyncContext(ForkJoinPool.commonPool())
        try {
            // 直接取消底层作用域，模拟 closed 标志尚未被当前线程观察到、但 scope 已被 close() 取消的精确窗口
            context.scope.cancel("CacheRuntime closed.")
            val started = AtomicBoolean()
            val result = context.runAsync {
                started.set(true)
                "v"
            }
            val failure = runCatching { result.get(5, TimeUnit.SECONDS) }.exceptionOrNull()
            failure.assert().isInstanceOf(CancellationException::class.java)
            started.get().assert().withFailMessage { "block must not start on an already-cancelled scope" }.isFalse()
        } finally {
            context.close()
        }
    }

    /**
     * 执行器的名字是固定的：线程池的 `toString()` 带有实时的计数，两次取得的不一定相同。
     */
    @Test
    fun dispatcherNamesItsExecutor() {
        val executor = object : Executor {
            override fun execute(command: Runnable) = command.run()

            override fun toString(): String = "named-executor"
        }
        EngineDispatcher(executor).toString().assert().isEqualTo("EngineDispatcher(named-executor)")
    }
}
