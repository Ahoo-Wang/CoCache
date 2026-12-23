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

package me.ahoo.cocache.api

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import me.ahoo.cocache.api.spi.Digest
import me.ahoo.cocache.api.spi.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Instant

class ApiTypesTest {
    @Test
    fun loadAllDefaultsToSingleLoadsAndSkipsAbsent() {
        val loader = CacheLoader<String, String> { if (it == "absent") null else it.uppercase() }
        loader.loadAll(listOf("a", "absent", "b")).assert().isEqualTo(mapOf("a" to "A", "b" to "B"))
    }

    /**
     * 基接口上的视图 default 方法（X9）：只实现抽象方法的视图经同步 API 到达另一个视图。
     */
    @Test
    fun baseViewsReachTheOtherViewThroughTheSyncApi() {
        val suspendingView = mockk<SuspendingReadableCache<String, String>>()
        val syncCache = mockk<ReadableCache<String, String>> {
            every { suspending() } returns suspendingView
        }
        val asyncView = mockk<AsyncReadableCache<String, String>> {
            every { sync() } returns syncCache
            every { suspending() } answers { callOriginal() }
        }
        asyncView.suspending().assert().isSameAs(suspendingView)

        val viaAsync = mockk<SuspendingReadableCache<String, String>> {
            every { async() } returns asyncView
            every { sync() } answers { callOriginal() }
        }
        viaAsync.sync().assert().isSameAs(syncCache)
    }

    @Test
    fun lookupCarriesExpiry() {
        val now = Instant.now()
        Lookup.Present("v", now).expiresAt.assert().isEqualTo(now)
        Lookup.Absent(null).expiresAt.assert().isNull()
    }

    @Test
    fun valueOrThrowAnswersPresentAndAbsentAndThrowsUnknown() {
        Lookup.Present("v", null).valueOrThrow().assert().isEqualTo("v")
        val absent: Lookup<String> = Lookup.Absent(null)
        absent.valueOrThrow().assert().isNull()
        val error = CacheReadException("user", "read", IllegalStateException("down"))
        val unknown: Lookup<String> = Lookup.Unknown(error)
        val thrown = runCatching { unknown.valueOrThrow() }.exceptionOrNull()
        thrown.assert().isSameAs(error)
        unknown.toString().assert().contains("down")
    }

    @Test
    fun readExceptionCarriesUnknownKeysAndPartialResult() {
        val cause = IllegalStateException("down")
        val single = CacheReadException("user", "read", cause)
        single.unknownKeys.assert().isEmpty()
        single.partialResult.assert().isEmpty()
        single.message.assert().isEqualTo("Cache[user] - read failed on the remote store: IllegalStateException: down")
        val partial = CacheReadException("user", "getAll", cause, setOf("a"), mapOf("b" to 1))
        partial.unknownKeys.assert().containsExactly("a")
        partial.partialResult.assert().containsEntry("b", 1)
        partial.message.assert().contains("1 key(s): IllegalStateException: down")
        partial.cause.assert().isSameAs(cause)
    }

    @Test
    fun writeExceptionDescribesOperationAndOutcome() {
        val cause = IllegalStateException("down")
        val error = CacheWriteException("user", "put", cause)
        error.cacheName.assert().isEqualTo("user")
        error.operation.assert().isEqualTo("put")
        error.cause.assert().isSameAs(cause)
        error.outcomeUnknown.assert().isTrue()
        error.message.assert().isEqualTo(
            "Cache[user] - put failed on the remote store (outcome unknown): IllegalStateException: down"
        )
        val rejected = CacheWriteException("user", "put", cause, outcomeUnknown = false)
        rejected.outcomeUnknown.assert().isFalse()
        rejected.message.assert().contains("not executed")
        CacheWriteException("user", "put", IllegalStateException(), outcomeUnknown = false).message.assert()
            .isEqualTo("Cache[user] - put failed on the remote store (not executed): IllegalStateException")
        // 空白的消息与没有消息相同：只给类名
        CacheWriteException("user", "put", IllegalStateException("  ")).message.assert()
            .isEqualTo("Cache[user] - put failed on the remote store (outcome unknown): IllegalStateException")
    }

    @Test
    fun conditionalDeleteIsAValueType() {
        ConditionalDelete.Conflict(null).assert().isEqualTo(ConditionalDelete.Conflict(null))
        ConditionalDelete.Deleted.toString().assert().isEqualTo("Deleted")
    }

    /**
     * `SuspendingStore.getRemoteWithDigest` 的默认方法委托给 `getIfChanged(key, null)`，并在出现不可能的 `Unchanged` 时失败。
     */
    @Test
    fun suspendingStoreDefaultGetRemoteWithDigestDelegatesToGetIfChanged() {
        val present = ConditionalGet.Present("v", Digest.ofPayload("v".toByteArray()))
        val view = mockk<SuspendingStore<String, String>> {
            coEvery { getIfChanged("present", null) } returns present
            coEvery { getIfChanged("absent", null) } returns ConditionalGet.Absent
            coEvery { getIfChanged("broken", null) } returns ConditionalGet.Unchanged
            coEvery { getRemoteWithDigest(any()) } coAnswers { callOriginal() }
        }
        Suspending.await { view.getRemoteWithDigest("present") }.assert().isEqualTo(present)
        Suspending.await { view.getRemoteWithDigest("absent") }.assert().isEqualTo(ConditionalGet.Absent)
        runCatching { Suspending.await { view.getRemoteWithDigest("broken") } }.exceptionOrNull()
            .assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun clockIsAFunctionalInterface() {
        CacheClock { 42 }.nowMillis().assert().isEqualTo(42)
    }
}
