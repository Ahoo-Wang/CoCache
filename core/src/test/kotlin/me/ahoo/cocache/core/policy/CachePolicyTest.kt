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

package me.ahoo.cocache.core.policy

import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.core.versionedStoreSpec
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration

class CachePolicyTest {
    @Test
    fun defaultsAreFinite() {
        val policy = DefaultPolicies.CACHE
        policy.ttl.assert().isEqualTo(Duration.ofHours(1))
        policy.localMaxAge.assert().isEqualTo(Duration.ofMinutes(5))
        // 未配置：引擎按有没有数据源决定（有 RETRY，没有 THROW）
        policy.invalidateFailure.assert().isNull()
        policy.toString().assert().contains("ttl=PT1H")
    }

    /**
     * 整体赋值的策略总有一个起点（S23）：曾经的 `storeSpec { policy = CachePolicy(localMaxAge = …) }` 从派生副本的默认值起步，
     * 静默地给唯一副本 1 小时的 `ttl`；现在构造器不公开，`builder(base)` 与 `base.toBuilder()` 从给出的起点开始，不记录写出的字段。
     */
    @Test
    fun aWholePolicyStartsFromItsBase() {
        val builder = CachePolicy.builder(DefaultPolicies.STORE)
        builder.written.assert().isEmpty()
        val built = builder.localMaxAge(Duration.ofSeconds(10)).build()
        built.ttl.assert().isNull()
        built.absentTtl.assert().isEqualTo(DefaultPolicies.STORE.absentTtl)
        built.localMaxAge.assert().isEqualTo(Duration.ofSeconds(10))
        CachePolicy.builder(DefaultPolicies.VERSIONED_STORE).build().tombstoneTtl.assert().isEqualTo(Duration.ofDays(1))

        val spec = storeSpec<String, String>("whole") {
            codec = StringCodec
            policy = DefaultPolicies.STORE.toBuilder().localMaxAge(Duration.ofSeconds(10)).build()
        }
        spec.policy.ttl.assert().withFailMessage { "the only copy must not expire unless the declaration says so" }.isNull()
        spec.policy.localMaxAge.assert().isEqualTo(Duration.ofSeconds(10))
    }

    /**
     * 类型化的哨兵 setter（X7）：与 `Duration?` / `Int?` 的形式等价，同样记为写出；`ttl(null)` 的旧形式照常可用。
     */
    @Test
    fun typedSentinelSettersMatchTheNullableForms() {
        val typed = DefaultPolicies.CACHE.toBuilder()
            .ttl(Ttl.Forever)
            .refreshWindow(RefreshWindow.Of(Duration.ofSeconds(5)))
            .maxConcurrent(Concurrency.Max(2))
            .tombstoneTtl(Ttl.Finite(Duration.ofMinutes(1)))
        typed.written.assert().containsExactly(
            PolicyField.TTL,
            PolicyField.REFRESH_WINDOW,
            PolicyField.LOAD_MAX_CONCURRENT,
            PolicyField.TOMBSTONE_TTL
        )
        val policy = typed.build()
        policy.ttl.assert().isNull()
        policy.refreshWindow.assert().isEqualTo(Duration.ofSeconds(5))
        policy.load.maxConcurrent.assert().isEqualTo(2)
        policy.tombstoneTtl.assert().isEqualTo(Duration.ofMinutes(1))
        DefaultPolicies.CACHE.toBuilder().ttl(Ttl.FOREVER).build().ttl.assert().isNull()
        DefaultPolicies.CACHE.toBuilder().ttl(null).build().ttl.assert().isNull()
        val unlimited = DefaultPolicies.CACHE.toBuilder().maxConcurrent(Concurrency.UNLIMITED).build()
        unlimited.load.maxConcurrent.assert().isNull()
        DefaultPolicies.CACHE.toBuilder().refreshWindow(RefreshWindow.OFF).build().refreshWindow.assert().isNull()
    }

    /**
     * `tombstoneTtl(Ttl.FOREVER)` 以 `MAX_DURATION` 保存（与 `null` 的“未设置 / 继承 `valueTtl()`”区分），
     * `tombstoneTtl()` 返回 `null`（永不过期），`PolicyField.TOMBSTONE_TTL` 读回 `Ttl.Forever`，且 `VersionedStoreSpec` 即使值有有限 `ttl` 也会拒绝。
     */
    @Test
    fun typedForeverTombstoneTtlStaysForeverInsteadOfInheritingValueTtl() {
        val builder = DefaultPolicies.VERSIONED_CACHE.toBuilder().tombstoneTtl(Ttl.FOREVER)
        builder.written.assert().containsExactly(PolicyField.TOMBSTONE_TTL)
        val forever = builder.build()
        forever.tombstoneTtl.assert().isEqualTo(MAX_DURATION)
        forever.tombstoneTtl().assert().isNull()
        val draft = PolicyDraft(forever.toBuilder())
        draft[PolicyField.TOMBSTONE_TTL].assert().isEqualTo(Ttl.Forever)
        PolicyField.TOMBSTONE_TTL.describe(draft).assert().isEqualTo("forever")

        val finite = DefaultPolicies.VERSIONED_CACHE.toBuilder()
            .tombstoneTtl(Ttl.Finite(Duration.ofMinutes(2)))
            .build()
        finite.tombstoneTtl().assert().isEqualTo(Duration.ofMinutes(2))

        val inherited = DefaultPolicies.VERSIONED_CACHE.toBuilder().ttlJitter(Duration.ZERO).build()
        inherited.tombstoneTtl.assert().isNull()
        inherited.tombstoneTtl().assert().isEqualTo(DefaultPolicies.VERSIONED_CACHE.ttl)

        runCatching {
            versionedStoreSpec<String, String>("ledger") {
                codec = StringCodec
                policy {
                    ttl = Duration.ofHours(1)
                    tombstoneTtl(Ttl.FOREVER)
                }
            }
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("tombstoneTtl")
    }

    @Test
    fun valueTtlAppliesJitterWithinBounds() {
        val policy = CachePolicy(ttl = Duration.ofSeconds(10), ttlJitter = Duration.ofSeconds(2))
        repeat(200) {
            requireNotNull(policy.valueTtl()).toMillis().assert().isBetween(8_000, 12_000)
        }
        CachePolicy(
            ttl = Duration.ofSeconds(10),
            ttlJitter = Duration.ZERO
        ).valueTtl().assert().isEqualTo(Duration.ofSeconds(10))
        CachePolicy(ttl = null).valueTtl().assert().isNull()
    }

    @Test
    fun jitterNeverProducesNonPositiveTtl() {
        val policy = CachePolicy(ttl = Duration.ofMillis(1), ttlJitter = Duration.ofSeconds(10))
        repeat(200) {
            requireNotNull(policy.valueTtl()).toMillis().assert().isGreaterThanOrEqualTo(1)
        }
    }

    @Test
    fun builderRoundTrips() {
        val lease = LeasePolicy(Duration.ofSeconds(1), Duration.ofMillis(10))
        val load = LoadPolicy(2, Duration.ofMillis(5))
        val local = LocalPolicy(100, 10, Duration.ofMinutes(1))
        val policy = CachePolicy.builder(DefaultPolicies.CACHE)
            .ttl(Duration.ofMinutes(2))
            .ttlJitter(Duration.ofSeconds(3))
            .absentTtl(Duration.ofSeconds(4))
            .localMaxAge(Duration.ofMinutes(1))
            .degradedLocalMaxAge(Duration.ofSeconds(5))
            .refreshWindow(Duration.ofSeconds(30))
            .lease(lease)
            .load(load)
            .local(local)
            .invalidateFailure(InvalidateFailureMode.THROW)
            .readFailure(ReadFailureMode.THROW)
            .readTimeout(Duration.ofMillis(300))
            .build()
        val copy = policy.toBuilder().build()
        copy.toString().assert().contains("readFailure=THROW, readTimeout=PT0.3S, tombstoneTtl=null, ttlCeiling=null)")
        copy.ttl.assert().isEqualTo(Duration.ofMinutes(2))
        copy.ttlJitter.assert().isEqualTo(Duration.ofSeconds(3))
        copy.absentTtl.assert().isEqualTo(Duration.ofSeconds(4))
        copy.localMaxAge.assert().isEqualTo(Duration.ofMinutes(1))
        copy.degradedLocalMaxAge.assert().isEqualTo(Duration.ofSeconds(5))
        copy.refreshWindow.assert().isEqualTo(Duration.ofSeconds(30))
        copy.lease.assert().isEqualTo(lease)
        copy.load.assert().isEqualTo(load)
        copy.local.assert().isEqualTo(local)
        copy.invalidateFailure.assert().isEqualTo(InvalidateFailureMode.THROW)
        copy.readFailure.assert().isEqualTo(ReadFailureMode.THROW)
        copy.readTimeout.assert().isEqualTo(Duration.ofMillis(300))
        // 未配置：引擎按这次读取有没有数据源决定（有 DEGRADE，没有 THROW）；读取的时限为后端的命令超时
        DefaultPolicies.CACHE.readFailure.assert().isNull()
        DefaultPolicies.CACHE.readTimeout.assert().isNull()
    }

    /**
     * Kotlin DSL 与 Java 调用方读写的构建器字段从策略初始化。
     */
    @Test
    fun builderStartsFromThePolicy() {
        val policy = CachePolicy(ttl = null, readFailure = ReadFailureMode.THROW)
        val builder = policy.toBuilder()
        builder.ttl.assert().isNull()
        builder.ttlJitter.assert().isEqualTo(policy.ttlJitter)
        builder.absentTtl.assert().isEqualTo(policy.absentTtl)
        builder.localMaxAge.assert().isEqualTo(policy.localMaxAge)
        builder.degradedLocalMaxAge.assert().isEqualTo(policy.degradedLocalMaxAge)
        builder.refreshWindow.assert().isNull()
        builder.lease.assert().isEqualTo(policy.lease)
        builder.load.assert().isEqualTo(policy.load)
        builder.local.assert().isEqualTo(policy.local)
        builder.invalidateFailure.assert().isEqualTo(policy.invalidateFailure)
        builder.readFailure.assert().isEqualTo(ReadFailureMode.THROW)
        builder.readFailure = null
        builder.build().readFailure.assert().isNull()
    }

    @Test
    fun rejectsInvalidDurations() {
        fun fails(block: () -> Any) = runCatching(
            block
        ).exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        fails { CachePolicy(ttl = Duration.ZERO) }
        fails { CachePolicy(ttlJitter = Duration.ofSeconds(-1)) }
        fails { CachePolicy(absentTtl = Duration.ZERO) }
        fails { CachePolicy(localMaxAge = Duration.ofSeconds(-1)) }
        fails { CachePolicy(degradedLocalMaxAge = Duration.ZERO) }
        fails { CachePolicy(refreshWindow = Duration.ZERO) }
        fails { CachePolicy(readTimeout = Duration.ZERO) }
        fails { CachePolicy(readTimeout = Duration.ofMillis(-1)) }
        fails { CachePolicy(ttl = Duration.ofSeconds(10), refreshWindow = Duration.ofSeconds(10)) }
        fails { CachePolicy(localMaxAge = Duration.ofSeconds(10), refreshWindow = Duration.ofSeconds(10)) }
        fails { LeasePolicy(ttl = Duration.ZERO) }
        fails { LeasePolicy(wait = Duration.ofSeconds(-1)) }
        fails { LoadPolicy(maxConcurrent = -1) }
        fails { LoadPolicy(acquireTimeout = Duration.ofSeconds(-1)) }
        fails { LoadPolicy(timeout = Duration.ZERO) }
        fails { LocalPolicy(maximumSize = 0) }
        fails { LocalPolicy(initialCapacity = -1) }
        fails { LocalPolicy(expireAfterAccess = Duration.ZERO) }
    }

    @Test
    fun foreverTtlAllowsAnyRefreshWindowBelowLocalMaxAge() {
        CachePolicy(
            ttl = null,
            refreshWindow = Duration.ofSeconds(1)
        ).refreshWindow.assert().isEqualTo(Duration.ofSeconds(1))
    }

    @Test
    fun rejectsDurationsBeyondTheCap() {
        val huge = Duration.ofSeconds(Long.MAX_VALUE / 1000)
        runCatching {
            CachePolicy(
                ttl = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching {
            CachePolicy(
                localMaxAge = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching {
            CachePolicy(
                absentTtl = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching {
            CachePolicy(
                ttlJitter = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching {
            LeasePolicy(
                wait = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching {
            LoadPolicy(
                acquireTimeout = huge
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        CachePolicy(ttl = MAX_DURATION, localMaxAge = MAX_DURATION).ttl.assert().isEqualTo(MAX_DURATION)
    }

    @Test
    fun boundedTtlClampsIntoRange() {
        Duration.ofSeconds(Long.MAX_VALUE).boundedTtl().assert().isEqualTo(MAX_DURATION)
        Duration.ZERO.boundedTtl().assert().isEqualTo(Duration.ofMillis(1))
        Duration.ofSeconds(-5).boundedTtl().assert().isEqualTo(Duration.ofMillis(1))
        Duration.ofNanos(500_000).boundedTtl().assert().isEqualTo(Duration.ofMillis(1))
        Duration.ofSeconds(5).boundedTtl().assert().isEqualTo(Duration.ofSeconds(5))
    }

    @Test
    fun subMillisecondValueTtlIsAtLeastOneMillisAndToPositiveMillisPreservesZeroAndNegative() {
        CachePolicy(ttl = Duration.ofNanos(500_000), ttlJitter = Duration.ZERO)
            .valueTtl().assert().isEqualTo(Duration.ofMillis(1))
        Duration.ofNanos(1).toPositiveMillis().assert().isEqualTo(1L)
        Duration.ofNanos(500_000).toPositiveMillis().assert().isEqualTo(1L)
        Duration.ofMillis(1).toPositiveMillis().assert().isEqualTo(1L)
        Duration.ofMillis(5).toPositiveMillis().assert().isEqualTo(5L)
        Duration.ZERO.toPositiveMillis().assert().isEqualTo(0L)
        Duration.ofMillis(-3).toPositiveMillis().assert().isEqualTo(-3L)
    }

    @Test
    fun jitterIsCappedAtHalfTheTtl() {
        // 默认 60 秒抖动作用于 30 秒寿命：实际幅度只有 15 秒，不会产生 1 毫秒寿命
        val policy = CachePolicy(ttl = Duration.ofSeconds(30), ttlJitter = Duration.ofMinutes(1))
        repeat(500) {
            requireNotNull(policy.valueTtl()).toMillis().assert().isBetween(15_000, 45_000)
        }
    }

    @Test
    fun refreshWindowMustLeaveRoomForJitter() {
        runCatching {
            CachePolicy(
                ttl = Duration.ofSeconds(10),
                ttlJitter = Duration.ofSeconds(4),
                refreshWindow = Duration.ofSeconds(7)
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        CachePolicy(
            ttl = Duration.ofSeconds(10),
            ttlJitter = Duration.ofSeconds(4),
            refreshWindow = Duration.ofSeconds(5)
        )
            .refreshWindow.assert().isEqualTo(Duration.ofSeconds(5))
    }
}
