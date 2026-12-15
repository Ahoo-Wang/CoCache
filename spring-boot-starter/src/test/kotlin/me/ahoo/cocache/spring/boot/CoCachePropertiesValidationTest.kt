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

package me.ahoo.cocache.spring.boot

import me.ahoo.test.asserts.assert
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration

/**
 * [CoCacheProperties] 绑定期校验：`cocache.caches` 忽略大小写重名检测，以及 `cocache.redis.*` 选项在绑定时即校验。
 */
class CoCachePropertiesValidationTest {
    private fun bind(vararg entries: Pair<String, String>): CoCacheProperties =
        Binder(MapConfigurationPropertySource(mapOf(*entries)))
            .bindOrCreate(CoCacheProperties.PREFIX, CoCacheProperties::class.java)

    /**
     * 缺陷复现：`cocache.caches` 中只差大小写的多个键（如 YAML 的 `UserCache` 与环境变量的 `usercache`）
     * 在绑定时立即报错，避免环境变量覆盖被静默丢弃。
     */
    @Test
    fun caseInsensitiveCacheKeyCollisionsFailAtBindTime() {
        runCatching {
            bind(
                "cocache.caches.UserCache.ttl" to "10m",
                "cocache.caches.usercache.local-max-age" to "5s",
            )
        }.exceptionOrNull().assert().isNotNull()
            .hasStackTraceContaining("differ only in case")
            .hasStackTraceContaining("UserCache")
            .hasStackTraceContaining("usercache")
    }

    /**
     * 缺陷复现：`store-eviction-check-interval` 与 `invalidate-batch-size` 在绑定时立即校验，
     * 即使启用 `cocache.backend=memory` 也不会静默放行非法配置。
     */
    @Test
    fun redisEvictionIntervalAndBatchSizeValidateAtBindTime() {
        bind("cocache.redis.store-eviction-check-interval" to "10m").redis.storeEvictionCheckIntervalDuration
            .assert().isEqualTo(Duration.ofMinutes(10))
        runCatching { bind("cocache.redis.store-eviction-check-interval" to "0s") }.exceptionOrNull()
            .assert().isNotNull().hasStackTraceContaining("store-eviction-check-interval")
        runCatching { bind("cocache.redis.store-eviction-check-interval" to "bad") }.exceptionOrNull()
            .assert().isNotNull().hasStackTraceContaining("store-eviction-check-interval")
        runCatching { bind("cocache.redis.invalidate-batch-size" to "0") }.exceptionOrNull()
            .assert().isNotNull().hasStackTraceContaining("invalidate-batch-size")
        runCatching { bind("cocache.redis.invalidate-batch-size" to "-5") }.exceptionOrNull()
            .assert().isNotNull().hasStackTraceContaining("invalidate-batch-size")
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CoCacheAutoConfiguration::class.java))
            .withPropertyValues("cocache.backend=memory", "cocache.redis.invalidate-batch-size=0")
            .run { context ->
                assertThat(context).hasFailed()
            }
    }
}
