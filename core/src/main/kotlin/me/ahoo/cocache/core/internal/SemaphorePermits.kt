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

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * 在 [timeout] 内取得一个许可；到时仍没有取得时返回 `false`，不持有许可。返回 `true` 时由调用方归还。
 *
 * 是否取得记在 `withTimeoutOrNull` 之外的变量里，不经它的返回值：计时在另一个线程上触发，可能落在 `acquire` 已经取得许可之后、
 * block 结束之前，这时 `withTimeoutOrNull` 照样返回 `null`，按返回值判断会丢掉一个已经取得的许可（kotlinx 文档的
 * “Asynchronous timeout and resources”），再也没有人归还，许可耗尽之后全部回源被拒绝。许可按到达顺序交接，
 * 拿到它的总是等得最久、最接近时限的等待者，过载时因此经常撞上这个窗口。
 *
 * - 许可与到时同时发生：已经取得就算取得，返回 `true`；
 * - 调用方的协程被取消：抛出 `CancellationException`，已经取得的许可先归还。
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun Semaphore.acquireWithin(timeout: Duration): Boolean {
    if (tryAcquire()) {
        return true
    }
    var acquired = false
    try {
        withTimeoutOrNull(timeout.toNanos().nanoseconds) {
            acquire()
            acquired = true
        }
    } catch (e: Throwable) {
        if (acquired) {
            release()
        }
        throw e
    }
    return acquired
}
