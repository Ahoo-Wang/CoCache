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
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.api.spi.FutureL1Store
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.api.spi.L1Store
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * 没有数据源的读取合并到别的读取时接受哪些失败（RFC 0005 §4.1）：只有 L1 的读取失败。
 */
class SourcelessReadFailureTest {
    /**
     * 没有数据源的读取合并到同样只读 L1 的读取时接受它的失败：自己再读一次 L1 也只会得到它，故障期间不成倍增加读取。
     */
    @Test
    fun readersWithoutASourceShareAReadFailure() {
        val pending = CompletableFuture<L1Read>()
        val reads = AtomicInteger()
        val slow = mockk<FutureL1Store> {
            every { conditional() } returns null
            every { versioned() } returns null
            every { sets() } returns null
            every { read(any(), any(), any(), null) } answers {
                reads.incrementAndGet()
                pending
            }
        }
        val backend = object : CoherenceBackend by InMemoryBackend() {
            override fun store(keyspace: Keyspace): L1Store = FutureL1Store.adapt(slow)
        }
        CacheRuntime.builder().backend(backend).build().use { runtime ->
            val cache = runtime.create(
                cacheSpec<String, String>("sourceless") {
                    codec = StringCodec
                    externallySourced()
                }
            )
            val first = fork("first") { cache["k"] }
            awaitCondition("the first reader reads L1") { reads.get() == 1 }
            val second = fork("second") { cache["k"] }
            awaitCondition("the second reader joins it") { second.parked }
            pending.completeExceptionally(IllegalStateException("L1 down"))
            listOf(first, second).forEach { reader ->
                val failure = reader.joinFailure()
                failure.assert().isInstanceOf(CacheReadException::class.java)
                failure.assert().hasRootCauseMessage("L1 down")
            }
            reads.get().assert().isEqualTo(1)
        }
    }
}
