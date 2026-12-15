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

import me.ahoo.cocache.api.Lookup
import me.ahoo.cocache.api.SetStore
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.setStoreSpec
import me.ahoo.cocache.test.CacheAccess
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * SetStore 的分层命中计数：同步、异步与挂起视图都把 L2 直接返回的读取计入 `localHits`，
 * 把 L2 未命中（按 key，合并之前）计入 `misses`，未命中后 L1 命中再计入 `remoteHits`。
 */
class SetEngineMetricsTest {
    private val runtime = CacheRuntime.builder().backend(InMemoryBackend()).recordLocalHits(true).build()
    private val target: SetStore<String, String> = runtime.create(setStoreSpec("index") { elementCodec = StringCodec })
    private val metrics = requireNotNull(runtime.metrics("index"))

    @AfterEach
    fun destroy() {
        runtime.close()
    }

    private fun assertLayeredMetrics(index: SetStore<String, String>) {
        index.add("k", listOf("a"))
        // L2 未命中 -> L1 命中：同时计入 misses 与 remoteHits
        index["k"].assert().containsExactly("a")
        metrics.localHits.assert().isZero()
        metrics.misses.assert().isEqualTo(1)
        metrics.remoteHits.assert().isEqualTo(1)

        // L2 命中：只计入 localHits，不增加 misses
        index["k"].assert().containsExactly("a")
        index.lookup("k").assert().isInstanceOf(Lookup.Present::class.java)
        index.getAll(listOf("k")).assert().containsKey("k")
        index.lookupAll(listOf("k"))["k"].assert().isInstanceOf(Lookup.Present::class.java)
        metrics.localHits.assert().isEqualTo(4)
        metrics.misses.assert().isEqualTo(1)

        // L2 未命中 -> L1 也未命中：计入 misses，不计入 remoteHits
        index["absent"].assert().isEmpty()
        metrics.misses.assert().isEqualTo(2)
        metrics.remoteHits.assert().isEqualTo(1)

        // 批量读取按 key 分别计入 L2 命中与未命中
        index.add("b", listOf("x"))
        index.getAll(
            listOf("k", "b", "missing")
        ).assert().containsExactlyEntriesOf(mapOf("k" to setOf("a"), "b" to setOf("x")))
        metrics.localHits.assert().isEqualTo(5)
        metrics.misses.assert().isEqualTo(4)
        metrics.remoteHits.assert().isEqualTo(2)
    }

    @Test
    fun syncReadsCountLocalHitsAndMisses() {
        assertLayeredMetrics(CacheAccess.SYNC.setStore(target))
    }

    @Test
    fun asyncReadsCountLocalHitsAndMisses() {
        assertLayeredMetrics(CacheAccess.ASYNC.setStore(target))
    }

    @Test
    fun suspendingReadsCountLocalHitsAndMisses() {
        val suspending = target.suspending()
        Suspending.await {
            suspending.add("k", listOf("a"))
            suspending.get("k").assert().containsExactly("a")
            metrics.localHits.assert().isZero()
            metrics.misses.assert().isEqualTo(1)
            metrics.remoteHits.assert().isEqualTo(1)

            suspending.get("k").assert().containsExactly("a")
            suspending.lookup("k").assert().isInstanceOf(Lookup.Present::class.java)
            suspending.getAll(listOf("k")).assert().containsKey("k")
            suspending.lookupAll(listOf("k"))["k"].assert().isInstanceOf(Lookup.Present::class.java)
            metrics.localHits.assert().isEqualTo(4)
            metrics.misses.assert().isEqualTo(1)

            suspending.get("absent").assert().isEmpty()
            metrics.misses.assert().isEqualTo(2)
            metrics.remoteHits.assert().isEqualTo(1)

            suspending.add("b", listOf("x"))
            suspending.getAll(listOf("k", "b", "missing")).assert().containsExactlyEntriesOf(
                mapOf("k" to setOf("a"), "b" to setOf("x"))
            )
            metrics.localHits.assert().isEqualTo(5)
            metrics.misses.assert().isEqualTo(4)
            metrics.remoteHits.assert().isEqualTo(2)
        }
    }
}
