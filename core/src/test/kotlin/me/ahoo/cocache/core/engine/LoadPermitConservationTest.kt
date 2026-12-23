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

import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.cocache.test.Concurrency.fork
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

/**
 * 真实引擎在过载之后仍有全部回源许可：过载结束之后逐个读取，没有一次被拒绝。许可全部丢失时每次读取都以
 * `SourceLoadRejectedException` 失败。同步与异步的调用方都经过真实的计时线程，修复之前每次都丢光（交接与到时的竞态本身由
 * `SemaphorePermitsTest` 确定地重现）。
 */
class LoadPermitConservationTest {
    @Test
    fun overloadLosesNoPermit() {
        CacheRuntime.builder().backend(InMemoryBackend()).build().use { runtime ->
            val cache = runtime.create(
                cacheSpec<String, String>("overload") {
                    codec = StringCodec
                    loader = CacheLoader { key ->
                        LockSupport.parkNanos(1_000_000)
                        "v-$key"
                    }
                    policy = CachePolicy(load = LoadPolicy(maxConcurrent = 1, acquireTimeout = Duration.ofMillis(5)))
                }
            )
            val ids = AtomicInteger()
            val end = System.nanoTime() + 1_000_000_000L
            val callers = List(20) { i ->
                fork("caller-$i") {
                    while (System.nanoTime() < end) {
                        val key = "k${ids.incrementAndGet()}"
                        runCatching { if (i % 2 == 0) cache[key] else cache.async().get(key).get() }
                    }
                }
            }
            callers.forEach { it.join() }
            runCatching { cache["after"] }.getOrNull().assert().isEqualTo("v-after")
        }
    }
}
