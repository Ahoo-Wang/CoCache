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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration

/**
 * 限时取得许可（[acquireWithin]）从不丢失许可：许可交接与到时、取消同时发生的窗口由 [RacingSemaphore] 确定地重现，不靠反复压测碰运气。
 */
@Timeout(30)
class SemaphorePermitsTest {
    /**
     * `acquire` 已经取得许可之后、返回之前，等到 [race] 让当前协程（`withTimeoutOrNull` 的作用域）被取消：正是计时在另一个线程上触发、
     * 落在取得许可与 block 结束之间的情形。先挂起一次（[yield]），与真正的等待者相同：从未挂起的 block 到时之后 kotlinx 仍交出它的返回值，
     * 重现不了丢失。`tryAcquire` 总是失败，让调用方走限时等待。
     */
    private class RacingSemaphore(
        private val delegate: Semaphore,
        private val race: () -> Unit
    ) : Semaphore by delegate {
        override fun tryAcquire(): Boolean = false

        override suspend fun acquire() {
            yield()
            delegate.acquire()
            race()
            while (currentCoroutineContext().isActive) {
                Thread.onSpinWait()
            }
        }
    }

    /**
     * 取得许可与到时同时发生：算取得，由调用方归还。按 `withTimeoutOrNull` 的返回值判断时这个许可永久丢失。
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aPermitGrantedJustBeforeTheTimeoutIsNotLost() = runTest {
        val semaphore = Semaphore(1)
        // 虚拟时间：取得许可之后才到时，不依赖机器的快慢
        val racing = RacingSemaphore(semaphore) { testScheduler.advanceTimeBy(1_000) }
        val acquired = racing.acquireWithin(Duration.ofMillis(20))
        acquired.assert().isTrue()
        semaphore.release()
        semaphore.availablePermits.assert().isEqualTo(1)
    }

    /**
     * 取得许可与调用方被取消同时发生：以取消结束，许可已归还。
     */
    @Test
    fun aPermitGrantedJustBeforeTheCallerIsCancelledIsReturned() = runBlocking<Unit>(Dispatchers.Default) {
        val semaphore = Semaphore(1)
        lateinit var caller: Job
        val waiting = async(Job()) {
            caller = currentCoroutineContext().job
            RacingSemaphore(semaphore) { caller.cancel() }.acquireWithin(Duration.ofSeconds(20))
        }
        runCatching { waiting.await() }.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
        semaphore.availablePermits.assert().isEqualTo(1)
    }

    @Test
    fun aFreePermitIsTakenWithoutWaiting() = runBlocking<Unit> {
        val semaphore = Semaphore(1)
        semaphore.acquireWithin(Duration.ZERO).assert().isTrue()
        semaphore.availablePermits.assert().isZero()
    }

    @Test
    fun timesOutWithoutAPermit() = runBlocking<Unit> {
        val semaphore = Semaphore(1, 1)
        semaphore.acquireWithin(Duration.ZERO).assert().isFalse()
        semaphore.acquireWithin(Duration.ofMillis(5)).assert().isFalse()
        semaphore.release()
        semaphore.availablePermits.assert().isEqualTo(1)
    }
}
