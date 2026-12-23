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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.cocache.core.RetryPolicy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 失效重试队列：有界、指数退避。操作必须幂等。
 */
internal class InvalidationRetrier(
    private val scheduler: ScheduledExecutorService,
    private val policy: RetryPolicy,
) {
    private val pending = AtomicInteger()
    private val closed = AtomicBoolean(false)

    /**
     * 已调度、尚未执行的任务：关闭时逐个放弃（计入丢弃），而不是随调度器一起静默消失。
     */
    private val scheduled = ConcurrentHashMap.newKeySet<Task>()

    val size: Int
        get() = pending.get()

    /**
     * @return 是否接受；队列已满或调度器已关闭时返回 `false`
     */
    fun submit(action: () -> Unit, onRetry: () -> Unit, onSuccess: () -> Unit, onGiveUp: (Throwable) -> Unit): Boolean {
        if (closed.get()) {
            return false
        }
        if (pending.incrementAndGet() > policy.capacity) {
            pending.decrementAndGet()
            return false
        }
        return schedule(Task(action, onRetry, onSuccess, onGiveUp), 1)
    }

    private inner class Task(
        val action: () -> Unit,
        val onRetry: () -> Unit,
        val onSuccess: () -> Unit,
        val onGiveUp: (Throwable) -> Unit,
    )

    private fun schedule(task: Task, attempt: Int): Boolean {
        val delay = policy.backoff(attempt).toMillis().coerceAtLeast(1L)
        scheduled.add(task)
        if (closed.get()) {
            return cancelScheduled(task)
        }
        return try {
            scheduler.schedule({ if (scheduled.remove(task)) run(task, attempt) }, delay, TimeUnit.MILLISECONDS)
            // 关闭可能落在 closed 检查与 scheduler.schedule 之间：补扫一次，防止任务留在即将关闭的调度器中无人放弃
            if (closed.get()) {
                drainClosed()
            }
            true
        } catch (e: RejectedExecutionException) {
            log.warn(e) { "Invalidation retry rejected by the scheduler." }
            cancelScheduled(task)
        }
    }

    /**
     * 调度被关闭或拒绝时撤销尚未执行的任务：只有本线程移除了任务（[close] 尚未接管它）才扣减计数并返回 `false`，
     * 由调用方回调 `onGiveUp`；若 [close] 已移除并回调过 `onGiveUp`，返回 `true`，避免重复扣减计数或二次回调 `onGiveUp`。
     */
    private fun cancelScheduled(task: Task): Boolean = if (scheduled.remove(task)) {
        pending.decrementAndGet()
        false
    } else {
        true
    }

    @Suppress("TooGenericExceptionCaught")
    private fun run(task: Task, attempt: Int) {
        task.onRetry()
        try {
            task.action()
        } catch (e: Throwable) {
            // 包括 Error：否则 onGiveUp 与计数都会被跳过，key 永远停留在“重试中”
            if (attempt < policy.maxAttempts && schedule(task, attempt + 1)) {
                return
            }
            if (attempt >= policy.maxAttempts) {
                pending.decrementAndGet()
            }
            task.onGiveUp(e)
            return
        }
        pending.decrementAndGet()
        task.onSuccess()
    }

    /**
     * 关闭：标记已关闭并放弃全部尚未执行的重试（逐个回调 onGiveUp）。之后提交或重新调度的任务立即拒绝或由 [drainClosed] 放弃。
     */
    fun close() {
        closed.set(true)
        drainClosed()
    }

    private fun drainClosed() {
        val error = IllegalStateException("Invalidation retrier closed.")
        scheduled.toList().forEach { task ->
            if (scheduled.remove(task)) {
                pending.decrementAndGet()
                task.onGiveUp(error)
            }
        }
    }

    private companion object {
        val log = KotlinLogging.logger {}
    }
}
