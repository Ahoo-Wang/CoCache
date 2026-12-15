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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.api.AsyncCacheLoader
import me.ahoo.cocache.api.AsyncStore
import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.Codec
import me.ahoo.cocache.api.ReadableCache
import me.ahoo.cocache.api.SetStore
import me.ahoo.cocache.api.Store
import me.ahoo.cocache.api.SuspendingCache
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.VersionedCache
import me.ahoo.cocache.api.VersionedStore
import me.ahoo.cocache.api.annotation.CaffeineCache
import me.ahoo.cocache.api.annotation.CoCache
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.PolicyReport
import me.ahoo.cocache.core.StoreSpec
import me.ahoo.cocache.core.VersionedStoreSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.PolicyField
import me.ahoo.cocache.core.policy.UnknownReadMode
import me.ahoo.cocache.core.proxy.CacheProxies
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

class AnnotatedCacheTest {
    data class User(val id: String, val name: String)

    @CoCache(
        keyPrefix = "app:",
        keyExpression = "#{'u-' + toString()}",
        ttl = 120,
        ttlJitter = 0,
        absentTtl = 30,
        localMaxAge = 60
    )
    @CaffeineCache(maximumSize = 100, initialCapacity = 8, expireAfterAccess = 300)
    interface UserCache : Cache<String, User> {
        fun nameOf(id: String): String? = get(id)?.name
    }

    /**
     * 外部来源（RFC 0005 §4.1）：值由调用方经 `put` 写入。
     */
    @CoCache(name = "plain", ttl = CoCache.FOREVER, source = CoCache.Source.EXTERNAL)
    interface PlainCache : Cache<String, String>

    /**
     * `unknownRead = ABSENT`（RFC 0005 §4.1）：没有数据源的读取在 L1 故障时放行。
     */
    @CoCache(name = "permissive-store", unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveStore : Store<String, String>

    @CoCache(name = "permissive-versioned-store", unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveVersionedStore : VersionedStore<String, String>

    @CoCache(name = "permissive-external", source = CoCache.Source.EXTERNAL, unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveExternalCache : Cache<String, String>

    /**
     * 有数据源的读取、`SetStore` 与 `VersionedCache` 不允许 `unknownRead = ABSENT`。
     */
    @CoCache(name = "permissive-sourced", unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveSourcedCache : Cache<String, String>

    @CoCache(name = "permissive-set", unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveSetStore : SetStore<String, String>

    @CoCache(name = "permissive-versioned", unknownRead = CoCache.UnknownRead.ABSENT)
    interface PermissiveVersionedCache : VersionedCache<String, String>

    /**
     * 按泛型 `CacheLoader<String, String>` 匹配数据源（数据源的匹配规则用例）。
     */
    @CoCache(name = "sourced")
    interface SourcedCache : Cache<String, String>

    /**
     * 没有 `@CoCache` 的权威副本：权威类型没有数据源，不需要注解。
     */
    interface UndeclaredCache : Store<Int, String>

    @CoCache(loader = "namedLoader", codec = "namedCodec")
    interface NamedCache : Cache<Long, String>

    interface IndexCache : SetStore<String, String>

    @CoCache(
        name = "tags",
        namespace = "tag-ns",
        keyPrefix = "t:",
        keyExpression = "#{toUpperCase()}",
        ttl = 600,
        ttlJitter = 0,
        codec = "namedCodec"
    )
    @CaffeineCache
    interface TagCache : SetStore<String, String>

    interface GenericCache<V : Any> : Cache<String, V>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(
        caches = [UserCache::class, PlainCache::class, UndeclaredCache::class, NamedCache::class, IndexCache::class, TagCache::class]
    )
    class AppConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun userLoader(): CacheLoader<String, User> = CacheLoader { User(it, "name-$it") }

        @Bean
        fun namedLoader(): CacheLoader<Long, String> = CacheLoader { "n-$it" }

        @Bean
        fun namedCodec(): Codec<String> = StringCodec
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [SourcedCache::class])
    class AmbiguousLoaderConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec

        @Bean
        fun first(): CacheLoader<String, String> = CacheLoader { it }

        @Bean
        fun second(): CacheLoader<String, String> = CacheLoader { it }
    }

    @CoCache(name = "asyncSourced")
    interface AsyncSourcedCache : Cache<String, String>

    @CoCache(name = "asyncNamed", loader = "namedAsyncLoader")
    interface AsyncNamedCache : Cache<String, Long>

    @CoCache(name = "notLoader", loader = "notALoader")
    interface NotALoaderCache : Cache<String, Long>

    /**
     * 只有异步数据源（按类型唯一匹配）与按名称指定的异步数据源（RFC 0004 §3.4）。
     */
    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [AsyncSourcedCache::class, AsyncNamedCache::class])
    class AsyncLoaderConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec

        @Bean
        fun longCodec(): Codec<Long> = object : Codec<Long> {
            override fun encode(value: Long): ByteArray = value.toString().toByteArray()
            override fun decode(bytes: ByteArray): Long = String(bytes).toLong()
        }

        @Bean
        fun asyncLoader(): AsyncCacheLoader<String, String> =
            AsyncCacheLoader { java.util.concurrent.CompletableFuture.completedFuture("async-$it") }

        @Bean
        fun namedAsyncLoader(): AsyncCacheLoader<String, Long> =
            AsyncCacheLoader { java.util.concurrent.CompletableFuture.completedFuture(it.length.toLong()) }
    }

    /**
     * 同步与异步数据源各有一个候选：歧义，启动失败。
     */
    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [SourcedCache::class])
    class SyncAndAsyncLoaderConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec

        @Bean
        fun syncLoader(): CacheLoader<String, String> = CacheLoader { it }

        @Bean
        fun asyncLoader(): AsyncCacheLoader<String, String> =
            AsyncCacheLoader { java.util.concurrent.CompletableFuture.completedFuture(it) }
    }

    /**
     * 同时实现两者的数据源按同步数据源使用。
     */
    class DualLoader : CacheLoader<String, String>, AsyncCacheLoader<String, String> {
        override fun load(key: String): String = "sync-$key"

        override fun loadAsync(key: String) = java.util.concurrent.CompletableFuture.completedFuture("async-$key")
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [SourcedCache::class])
    class DualLoaderConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec

        @Bean
        fun dualLoader(): DualLoader = DualLoader()
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [NotALoaderCache::class])
    class NotALoaderConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun notALoader(): StringBuilder = StringBuilder("plain")
    }

    @CoCache(ttl = 120, refreshWindow = 0)
    @CaffeineCache(expireAfterAccess = CoCache.FOREVER)
    interface NoRefreshCache : Cache<String, String>

    @CoCache(absentTtl = CoCache.FOREVER)
    interface ForeverAbsentCache : Cache<String, String>

    @CoCache(refreshWindow = CoCache.FOREVER)
    interface ForeverRefreshCache : Cache<String, String>

    @CoCache(ttl = 10, refreshWindow = 30)
    interface InvalidPolicyCache : Cache<String, String>

    @CoCache(loader = "namedLoader")
    interface LoaderSetCache : SetStore<String, String>

    @CoCache(keyExpression = "id")
    interface ConstantKeyCache : Cache<String, String>

    interface OverloadCache : Cache<String, String> {
        // 与 Cache 方法同名同参数个数，但参数类型不兼容：代理按名分派会 ClassCastException
        fun get(key: String, fallback: String): String?
    }

    interface UnknownAbstractCache : Cache<String, String> {
        fun peekAll(keys: List<String>): Map<String, String>
    }

    interface BadReturnCache : Cache<String, String> {
        fun lookup(key: Int): Int

        fun invalidate(key: Long): Boolean
    }

    interface SetOnlyMethodCache : Cache<String, String> {
        fun clear(key: String)
    }

    interface RedeclaredCache : Cache<String, String> {
        override fun get(key: String): String?

        override fun get(key: String, loader: CacheLoader<String, String>): String?

        override fun put(key: String, value: String, ttl: Duration)
    }

    interface RedeclaredSetCache : SetStore<String, String> {
        override fun clear(key: String)
    }

    /**
     * 记录翻译后的声明策略（定制器在配置文件之前执行）。
     */
    class PolicyRecorder : CacheSpecCustomizer {
        val policies = java.util.concurrent.ConcurrentHashMap<String, me.ahoo.cocache.core.policy.CachePolicy>()

        override fun customize(spec: me.ahoo.cocache.core.CacheSpec.Builder<*, *>) {
            policies[spec.name] = spec.policy
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [NoRefreshCache::class, RedeclaredCache::class, RedeclaredSetCache::class])
    class TranslationConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec

        @Bean
        fun recorder(): PolicyRecorder = PolicyRecorder()

        @Bean
        fun namedLoader(): CacheLoader<String, String> = CacheLoader { "n-$it" }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [PlainCache::class])
    class AmbiguousCodecConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun firstCodec(): Codec<String> = StringCodec

        @Bean
        fun secondCodec(): Codec<String> = StringCodec
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [PlainCache::class])
    class NoBackendConfig {
        @Bean
        fun codec(): Codec<String> = StringCodec
    }

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [PlainCache::class])
    class NameConflictConfig {
        @Bean
        fun plain(): Any = Any()
    }

    /**
     * 视图接口（RFC 0005 §4.2）：继承 `SuspendingCache`、`AsyncStore` 的接口同样注册为 bean，代理转发给缓存的视图。
     */
    @CoCache(ttl = 120)
    interface SuspendingUserCache : SuspendingCache<String, User> {
        suspend fun nameOf(id: String): String? = get(id)?.name
    }

    interface AsyncTokenStore : AsyncStore<String, String>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [SuspendingUserCache::class, AsyncTokenStore::class])
    class ViewConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun userLoader(): CacheLoader<String, User> = CacheLoader { User(it, "name-$it") }

        @Bean
        fun tokenCodec(): Codec<String> = StringCodec
    }

    /**
     * 经中间泛型接口继承的类型参数：默认的 Jackson 编解码按解析后的实际类型（`User`、`List<User>`）解码。
     */
    interface BaseStore<V : Any> : Store<String, V>

    interface InheritedUserStore : BaseStore<User>

    interface InheritedUserListStore : BaseStore<List<User>>

    interface BaseSet<E : Any> : SetStore<String, E>

    interface InheritedUserSet : BaseSet<User>

    interface BaseCache<V : Any> : Cache<String, V>

    interface InheritedUserCache : BaseCache<User>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(
        caches = [InheritedUserStore::class, InheritedUserListStore::class, InheritedUserSet::class, InheritedUserCache::class]
    )
    class InheritedGenericsConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun userLoader(): CacheLoader<String, User> = CacheLoader { User(it, "name-$it") }
    }

    /**
     * 设置了的 `@CaffeineCache.maximumSize` 是声明写出的，即使等于默认值 10000：`cocache.defaults` 不作用于它。
     * Cache / Store 与异步、挂起视图接口共用同一条翻译路径。
     */
    @CaffeineCache(maximumSize = 10_000)
    interface DefaultSizeStore : Store<String, String>

    @CaffeineCache(maximumSize = 9_999)
    interface OtherSizeStore : Store<String, String>

    @CaffeineCache(initialCapacity = 4)
    interface UnsetSizeStore : Store<String, String>

    @CaffeineCache(maximumSize = 10_000)
    interface DefaultSizeAsyncStore : AsyncStore<String, String>

    @CoCache(source = CoCache.Source.EXTERNAL)
    @CaffeineCache(maximumSize = 10_000)
    interface DefaultSizeCache : Cache<String, String>

    @CoCache(source = CoCache.Source.EXTERNAL)
    @CaffeineCache(maximumSize = 10_000)
    interface DefaultSizeSuspendingCache : SuspendingCache<String, String>

    @CoCache(source = CoCache.Source.EXTERNAL)
    @CaffeineCache(expireAfterAccess = 60)
    interface UnsetSizeCache : Cache<String, String>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(
        caches = [
            DefaultSizeStore::class,
            OtherSizeStore::class,
            UnsetSizeStore::class,
            DefaultSizeAsyncStore::class,
            DefaultSizeCache::class,
            DefaultSizeSuspendingCache::class,
            UnsetSizeCache::class,
        ]
    )
    class LocalSizeConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun codec(): Codec<String> = StringCodec
    }

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CoCacheAutoConfiguration::class.java))
        .withPropertyValues("cocache.enabled=true")

    @Test
    fun explicitMaximumSizeIsDeclaredEvenWhenItEqualsTheDefault() {
        runner.withUserConfiguration(LocalSizeConfig::class.java)
            .withPropertyValues(
                "cocache.defaults.store.local-maximum-size=5",
                "cocache.defaults.cache.local-maximum-size=5"
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                val runtime = context.getBean(CacheRuntime::class.java)
                fun expect(name: String, size: Long, source: PolicyReport.Source) {
                    val report = requireNotNull(requireNotNull(runtime.admin(name)).policyReport)
                    val entry = requireNotNull(report.entry(PolicyField.LOCAL_MAXIMUM_SIZE))
                    entry.assert().withFailMessage { "$name: expected $size from $source, but was $entry" }
                        .isEqualTo(PolicyReport.Entry("local-maximum-size", size.toString(), source))
                    requireNotNull(runtime.policy(name)).local.maximumSize.assert().isEqualTo(size)
                }
                listOf("DefaultSizeStore", "DefaultSizeAsyncStore", "DefaultSizeCache", "DefaultSizeSuspendingCache")
                    .forEach { expect(it, 10_000, PolicyReport.Source.DECLARATION) }
                expect("OtherSizeStore", 9_999, PolicyReport.Source.DECLARATION)
                expect("UnsetSizeStore", 5, PolicyReport.Source.DEFAULTS)
                expect("UnsetSizeCache", 5, PolicyReport.Source.DEFAULTS)
                // 其余 @CaffeineCache 属性照常生效
                requireNotNull(runtime.policy("UnsetSizeStore")).local.initialCapacity.assert().isEqualTo(4)
                requireNotNull(runtime.policy("UnsetSizeCache")).local.expireAfterAccess.assert()
                    .isEqualTo(Duration.ofSeconds(60))
            }
    }

    @Test
    fun inheritedTypeArgumentsDecodeAsTheirActualTypes() {
        runner.withUserConfiguration(InheritedGenericsConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val runtime = context.getBean(CacheRuntime::class.java)
            fun clearLocal(name: String) = requireNotNull(runtime.admin(name)).clearLocal()

            val users = context.getBean(InheritedUserStore::class.java)
            users.put("k", User("1", "a"))
            clearLocal("InheritedUserStore")
            users["k"].assert().isEqualTo(User("1", "a"))

            val lists = context.getBean(InheritedUserListStore::class.java)
            lists.put("k", listOf(User("2", "b")))
            clearLocal("InheritedUserListStore")
            lists["k"].assert().isEqualTo(listOf(User("2", "b")))

            val sets = context.getBean(InheritedUserSet::class.java)
            sets.add("k", listOf(User("3", "c")))
            clearLocal("InheritedUserSet")
            sets["k"].assert().isEqualTo(setOf(User("3", "c")))

            // 数据源按继承后的类型参数匹配（CacheLoader<String, User>），回源写入的值同样按 User 解码
            val cache = context.getBean(InheritedUserCache::class.java)
            cache["4"].assert().isEqualTo(User("4", "name-4"))
            clearLocal("InheritedUserCache")
            cache["4"].assert().isEqualTo(User("4", "name-4"))
        }
    }

    @Test
    fun registersViewInterfacesAsBeans() {
        runner.withUserConfiguration(ViewConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val users = context.getBean(SuspendingUserCache::class.java)
            context.getBean("SuspendingUserCache").assert().isSameAs(users)
            runBlocking {
                users.get("1").assert().isEqualTo(User("1", "name-1"))
                users.nameOf("2").assert().isEqualTo("name-2")
            }
            val runtime = context.getBean(CacheRuntime::class.java)
            val engine = requireNotNull(runtime.cache("SuspendingUserCache"))
            engine.assert().isInstanceOf(Cache::class.java)
            CacheProxies.targetOf(users).assert().isSameAs(engine)
            requireNotNull(runtime.admin("SuspendingUserCache")).layered.assert().isTrue()

            val tokens = context.getBean(AsyncTokenStore::class.java)
            tokens.put("t", "v").join()
            tokens.get("t").join().assert().isEqualTo("v")
            tokens.sync().assert().isInstanceOf(Store::class.java)
            // Spring Cache 只用派生的 Cache：视图接口背后是 Store 的缓存不能用于缓存注解
            SpringCacheSyncCheck.underivedCacheNames(runtime, context.beanFactory).assert()
                .containsExactly("AsyncTokenStore")
            // 不是可声明类型的接口没有可推断的类型参数
            AnnotatedCacheFactory.keyValueTypesOf(Runnable::class.java).assert().isNull()
        }
    }

    @Test
    fun registersInterfacesAsBeans() {
        runner.withUserConfiguration(AppConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val users = context.getBean(UserCache::class.java)
            context.getBean("UserCache").assert().isSameAs(users)
            users["1"].assert().isEqualTo(User("1", "name-1"))
            users.nameOf("2").assert().isEqualTo("name-2")
            users.name.assert().isEqualTo("UserCache")

            val backend = context.getBean(CoherenceBackend::class.java)
            val stored = Suspending.await {
                backend.store(
                    Keyspace("app:", "UserCache")
                ).read("app:UserCache:u-1", null, null, null)
            } as L1Read.Hit
            requireNotNull(stored.ttl).assert().isLessThanOrEqualTo(Duration.ofSeconds(120))

            val runtime = context.getBean(CacheRuntime::class.java)
            runtime.cacheNames.assert().contains("UserCache", "plain", "UndeclaredCache", "NamedCache", "IndexCache")

            val plain = context.getBean(PlainCache::class.java)
            plain["missing"].assert().isNull()
            plain.put("k", "v")
            (
                Suspending.await {
                    backend.store(
                        Keyspace("cocache:", "plain")
                    ).read("cocache:plain:k", null, null, null)
                } as L1Read.Hit
                ).ttl.assert().isNull()

            context.getBean(UndeclaredCache::class.java)[1].assert().isNull()
            context.getBean(NamedCache::class.java)[7L].assert().isEqualTo("n-7")

            val index = context.getBean(IndexCache::class.java)
            index.add("k", listOf("a"))
            index["k"].assert().containsExactly("a")
            CacheProxies.targetOf(index).assert().isSameAs(runtime.cache("IndexCache"))
        }
    }

    @Test
    fun annotatedSetStoreUsesNamespacePrefixAndKeyExpression() {
        runner.withUserConfiguration(AppConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val tags = context.getBean("tags") as TagCache
            tags.add("k", listOf("a"))
            tags["k"].assert().containsExactly("a")
            val store = context.getBean(CoherenceBackend::class.java).store(Keyspace("t:", "tag-ns"))
            val stored = Suspending.await { store.read("t:tag-ns:K", null, null, null) } as L1Read.Hit
            requireNotNull(stored.ttl).assert().isLessThanOrEqualTo(Duration.ofSeconds(600))
        }
    }

    @Test
    fun propertiesOverrideAnnotations() {
        runner.withUserConfiguration(AppConfig::class.java)
            .withPropertyValues("cocache.caches.UserCache.ttl=PT10S")
            .run { context ->
                assertThat(context).hasNotFailed()
                context.getBean(UserCache::class.java)["1"]
                val store = context.getBean(CoherenceBackend::class.java).store(Keyspace("app:", "UserCache"))
                val stored = Suspending.await { store.read("app:UserCache:u-1", null, null, null) } as L1Read.Hit
                requireNotNull(stored.ttl).assert().isLessThanOrEqualTo(Duration.ofSeconds(10))
            }
    }

    /**
     * 注解写出的属性是声明：`cocache.defaults.cache.*` 低于它，只填注解没有写出的字段（RFC 0005 §4.8）。
     */
    @Test
    fun defaultsStayBelowAnnotations() {
        runner.withUserConfiguration(AppConfig::class.java)
            .withPropertyValues(
                "cocache.defaults.cache.ttl=10s",
                "cocache.defaults.cache.local-maximum-size=5",
                "cocache.defaults.cache.degraded-local-max-age=3s",
                "cocache.defaults.cache.lease-wait=20ms",
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                context.getBean(UserCache::class.java)
                val runtime = context.getBean(CacheRuntime::class.java)
                val policy = requireNotNull(runtime.policy("UserCache"))
                policy.ttl.assert().isEqualTo(Duration.ofSeconds(120))
                policy.local.maximumSize.assert().isEqualTo(100)
                policy.degradedLocalMaxAge.assert().isEqualTo(Duration.ofSeconds(3))
                policy.lease.wait.assert().isEqualTo(Duration.ofMillis(20))
                val report = requireNotNull(requireNotNull(runtime.admin("UserCache")).policyReport)
                requireNotNull(report.entry(PolicyField.TTL)).source.assert().isEqualTo(PolicyReport.Source.DECLARATION)
                requireNotNull(report.entry(PolicyField.DEGRADED_LOCAL_MAX_AGE)).source
                    .assert().isEqualTo(PolicyReport.Source.DEFAULTS)
            }
    }

    @Test
    fun asyncLoadersAreResolvedByTypeAndName() {
        runner.withUserConfiguration(AsyncLoaderConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val sourced = context.getBean(AsyncSourcedCache::class.java)
            sourced["k"].assert().isEqualTo("async-k")
            sourced.async().get("j").join().assert().isEqualTo("async-j")
            context.getBean(AsyncNamedCache::class.java).async().get("four").join().assert().isEqualTo(4L)
        }
    }

    @Test
    fun syncAndAsyncLoaderCandidatesAreAmbiguous() {
        runner.withUserConfiguration(SyncAndAsyncLoaderConfig::class.java).run { context ->
            assertThat(context).hasFailed()
            context.startupFailure.assert().hasStackTraceContaining("Both CacheLoader")
        }
    }

    @Test
    fun loaderImplementingBothIsUsedAsSync() {
        runner.withUserConfiguration(DualLoaderConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            context.getBean(SourcedCache::class.java)["k"].assert().isEqualTo("sync-k")
        }
    }

    @Test
    fun namedLoaderMustBeALoader() {
        runner.withUserConfiguration(NotALoaderConfig::class.java).run { context ->
            assertThat(context).hasFailed()
            context.startupFailure.assert().hasStackTraceContaining(
                "must name a CacheLoader or an AsyncCacheLoader bean"
            )
        }
    }

    @Test
    fun ambiguousLoaderFailsStartup() {
        runner.withUserConfiguration(AmbiguousLoaderConfig::class.java).run { context ->
            assertThat(context).hasFailed()
            context.startupFailure.assert().hasStackTraceContaining("Multiple CacheLoader beans")
        }
    }

    /**
     * 注解的 `unknownRead` 写入 spec；只用于没有数据源的读取，其它接口声明 `ABSENT` 时启动失败，而不是静默忽略。
     */
    @Test
    fun unknownReadIsDeclaredOnTheAnnotation() {
        runner.withUserConfiguration(AppConfig::class.java).run { context ->
            val factory = context.getBean(AnnotatedCacheFactory::class.java)
            (
                factory.specOf(
                    PermissiveStore::class.java
                ) as StoreSpec<*, *>
                ).unknownRead.assert().isEqualTo(UnknownReadMode.ABSENT)
            (factory.specOf(PermissiveVersionedStore::class.java) as VersionedStoreSpec<*, *>).unknownRead
                .assert().isEqualTo(UnknownReadMode.ABSENT)
            (factory.specOf(PermissiveExternalCache::class.java) as CacheSpec<*, *>).unknownRead
                .assert().isEqualTo(UnknownReadMode.ABSENT)
            (
                factory.specOf(
                    PlainCache::class.java
                ) as CacheSpec<*, *>
                ).unknownRead.assert().isEqualTo(UnknownReadMode.THROW)
            listOf(
                PermissiveSourcedCache::class.java,
                PermissiveSetStore::class.java,
                PermissiveVersionedCache::class.java
            )
                .forEach { type ->
                    runCatching {
                        factory.specOf(
                            type
                        )
                    }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
                        .hasMessageContaining("unknownRead = ABSENT").hasMessageContaining(type.name)
                }
        }
    }

    @Test
    fun unresolvedGenericsFail() {
        runner.withUserConfiguration(AppConfig::class.java).run { context ->
            val factory = context.getBean(AnnotatedCacheFactory::class.java)

            @Suppress("UNCHECKED_CAST")
            val type = GenericCache::class.java as Class<Cache<*, *>>
            runCatching {
                factory.create(
                    type
                )
            }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("concrete type arguments")
        }
    }

    @Test
    fun beanNameConflictFailsStartup() {
        runner.withUserConfiguration(NameConflictConfig::class.java).run { context ->
            assertThat(context).hasFailed()
        }
    }

    @Test
    fun cacheNameDefaultsToSimpleName() {
        AnnotatedCacheFactory.cacheNameOf(UserCache::class.java).assert().isEqualTo("UserCache")
        AnnotatedCacheFactory.cacheNameOf(PlainCache::class.java).assert().isEqualTo("plain")
    }

    private fun <C : ReadableCache<*, *>> createFailure(type: Class<C>, vararg properties: String): Throwable? {
        var failure: Throwable? = null
        runner.withUserConfiguration(TranslationConfig::class.java).withPropertyValues(*properties).run { context ->
            assertThat(context).hasNotFailed()
            failure = runCatching { context.getBean(AnnotatedCacheFactory::class.java).create(type) }.exceptionOrNull()
        }
        return failure
    }

    @Test
    fun foreverIsOnlyAllowedForTtlAndExpireAfterAccess() {
        runner.withUserConfiguration(TranslationConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val policy = requireNotNull(context.getBean(PolicyRecorder::class.java).policies["NoRefreshCache"])
            policy.local.expireAfterAccess.assert().isNull()
            policy.refreshWindow.assert().isNull()
            policy.ttl.assert().isEqualTo(Duration.ofSeconds(120))
        }
        createFailure(ForeverAbsentCache::class.java).assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Cache[ForeverAbsentCache] - @CoCache.absentTtl = FOREVER is not supported")
        createFailure(ForeverRefreshCache::class.java).assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Cache[ForeverRefreshCache] - @CoCache.refreshWindow = FOREVER")
    }

    @Test
    fun policyErrorsNameTheCache() {
        createFailure(InvalidPolicyCache::class.java).assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageStartingWith("Cache[InvalidPolicyCache] - refreshWindow")
        // 按缓存的配置导致的策略错误同样带缓存名（只由 caches.[name] 引起的冲突不夹紧，启动失败）
        runner.withUserConfiguration(TranslationConfig::class.java)
            .withPropertyValues("cocache.caches.NoRefreshCache.refresh-window=5m")
            .run { context ->
                assertThat(context).hasFailed()
                context.startupFailure.assert().hasStackTraceContaining("Cache[NoRefreshCache] - refreshWindow[PT5M]")
            }
    }

    @Test
    fun constantKeyExpressionFails() {
        // 没有 #{...} 的模板是常量：所有 key 都会映射到同一个条目
        createFailure(ConstantKeyCache::class.java).assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("is a constant")
    }

    @Test
    fun loaderOnSetStoreFails() {
        createFailure(LoaderSetCache::class.java).assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("not supported on SetStore")
    }

    @Test
    fun ambiguousCodecFailsStartup() {
        runner.withUserConfiguration(AmbiguousCodecConfig::class.java).run { context ->
            assertThat(context).hasFailed()
            context.startupFailure.assert().hasStackTraceContaining("Multiple Codec beans")
        }
    }

    @Test
    fun incompatibleAbstractMethodsFailAtCreation() {
        createFailure(OverloadCache::class.java).assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("String get(String, String)")
        createFailure(UnknownAbstractCache::class.java).assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("peekAll")
        createFailure(BadReturnCache::class.java).assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("int lookup(int)")
            .hasMessageContaining("boolean invalidate(long)")
        createFailure(SetOnlyMethodCache::class.java).assert().isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("void clear(String)")
    }

    @Test
    fun redeclaredCacheMethodsAreDispatched() {
        runner.withUserConfiguration(TranslationConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val cache = context.getBean(RedeclaredCache::class.java)
            cache["a"].assert().isEqualTo("n-a")
            cache.put("a", "v", Duration.ofSeconds(30))
            cache["a"].assert().isEqualTo("v")
            cache.get("b", CacheLoader { "loaded-$it" }).assert().isEqualTo("loaded-b")
            val set = context.getBean(RedeclaredSetCache::class.java)
            set.add("k", listOf("x"))
            set.clear("k")
        }
    }

    @Test
    fun missingBackendExplainsTheCause() {
        runner.withUserConfiguration(NoBackendConfig::class.java).run { context ->
            assertThat(context).hasFailed()
            context.startupFailure.assert().hasStackTraceContaining(
                "Cannot create cache[plain] - no CoherenceBackend is available"
            )
        }
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CoCacheAutoConfiguration::class.java))
            .withUserConfiguration(AppConfig::class.java)
            .withPropertyValues("cocache.enabled=false")
            .run { context ->
                assertThat(context).hasFailed()
                context.startupFailure.assert().hasStackTraceContaining("CoCache is disabled (cocache.enabled=false)")
            }
    }

    @Configuration(proxyBeanMethods = false)
    class FirstMapperConfig {
        @Bean
        fun firstMapper(): ObjectMapper = JsonMapper.builder().build()
    }

    @Configuration(proxyBeanMethods = false)
    class SecondMapperConfig {
        @Bean
        fun secondMapper(): ObjectMapper = JsonMapper.builder().build()
    }

    @Configuration(proxyBeanMethods = false)
    class PrimaryMapperConfig {
        @Bean
        @Primary
        fun primaryMapper(): ObjectMapper = JsonMapper.builder().build()
    }

    @CoCache(codec = "strings")
    interface NamedCodecRecords : Store<String, String>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [NamedCodecRecords::class])
    class NamedCodecConfig {
        @Bean
        fun strings(): Codec<String> = StringCodec
    }

    @Configuration(proxyBeanMethods = false)
    class SpecCodecConfig {
        @Bean
        fun plainSpec(): StoreSpec<String, String> = storeSpec("plain") { codec = StringCodec }
    }

    interface JacksonRecords : Store<String, User>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [JacksonRecords::class])
    class JacksonFallbackConfig

    /**
     * 只有一个 `ObjectMapper` 的应用（对照）。
     */
    private val mapperRunner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(CoCacheAutoConfiguration::class.java))
        .withPropertyValues("cocache.backend=memory")
        .withUserConfiguration(FirstMapperConfig::class.java)

    @Test
    fun namedCodecWorksWithOneObjectMapper() {
        assertNamedCodec(mapperRunner)
    }

    /**
     * 缺陷复现（#883）：`@CoCache(codec = ...)` 已经选定编解码，应用的两个 `ObjectMapper`（没有 `@Primary`）与它无关，不应启动失败。
     */
    @Test
    fun namedCodecDoesNotChooseAmongUnrelatedObjectMappers() {
        assertNamedCodec(mapperRunner.withUserConfiguration(SecondMapperConfig::class.java))
    }

    @Test
    fun specCodecWorksWithOneObjectMapper() {
        assertSpecCodec(mapperRunner)
    }

    /**
     * 缺陷复现（#883）：只有显式编解码的 spec、没有接口式声明的应用同样不需要从两个 `ObjectMapper` 中选出一个。
     */
    @Test
    fun specOnlyApplicationDoesNotChooseAmongUnrelatedObjectMappers() {
        assertSpecCodec(mapperRunner.withUserConfiguration(SecondMapperConfig::class.java))
    }

    /**
     * 对照：普通 Spring 容器接受两个具名的 `ObjectMapper`，只要没有按类型注入单个 `ObjectMapper` 的使用者。
     */
    @Test
    fun springAcceptsTwoNamedObjectMappersWithoutADefaultConsumer() {
        ApplicationContextRunner()
            .withUserConfiguration(
                FirstMapperConfig::class.java,
                SecondMapperConfig::class.java,
                SpecCodecConfig::class.java
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                context.getBeansOfType(ObjectMapper::class.java).size.assert().isEqualTo(2)
            }
    }

    /**
     * 确实回退到 Jackson 的缓存在多个 `ObjectMapper`（没有 `@Primary`）之间无法选择：启动失败，指出这个缓存与候选。
     */
    @Test
    fun jacksonFallbackAmongSeveralObjectMappersFailsNamingTheCache() {
        mapperRunner.withUserConfiguration(SecondMapperConfig::class.java, JacksonFallbackConfig::class.java)
            .run { context ->
                assertThat(context).hasFailed()
                context.startupFailure.assert()
                    .hasStackTraceContaining("Cache[JacksonRecords] falls back to the Jackson codec")
                    .hasStackTraceContaining("firstMapper")
                    .hasStackTraceContaining("secondMapper")
            }
    }

    /**
     * 回退到 Jackson 时多个 `ObjectMapper` 中有 `@Primary` 的取它。
     */
    @Test
    fun jacksonFallbackUsesThePrimaryObjectMapper() {
        mapperRunner.withUserConfiguration(PrimaryMapperConfig::class.java, JacksonFallbackConfig::class.java)
            .run { context ->
                assertThat(context).hasNotFailed()
                val store = context.getBean(JacksonRecords::class.java)
                store.put("k", User("k", "name-k"))
                store["k"].assert().isEqualTo(User("k", "name-k"))
            }
    }

    @CoCache(name = "WarnedVersionedStore")
    interface WarnedVersionedStore : VersionedStore<String, String>

    @CoCache(name = "WarnedSetStore")
    interface WarnedSetStore : SetStore<String, String>

    @Configuration(proxyBeanMethods = false)
    @EnableCoCache(caches = [WarnedVersionedStore::class, WarnedSetStore::class])
    class MatchingLoadersForStoresConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun versionedLoader(): CacheLoader<String, Versioned<String>> = CacheLoader { Versioned(it, 1) }

        @Bean
        fun setLoader(): CacheLoader<String, Set<String>> = CacheLoader { setOf(it) }
    }

    /**
     * 缺陷复现：`VersionedStore<K, V>` 匹配 `CacheLoader<K, Versioned<V>>` 并建议改用 `VersionedCache`；
     * `SetStore<K, E>` 匹配 `CacheLoader<K, Set<E>>` 并建议改用 `Cache<K, Set<E>>`。
     */
    @Test
    fun versionedStoreAndSetStoreWarnWhenMatchingLoaderBeansExist() {
        val logger = LoggerFactory.getLogger(AnnotatedCacheFactory::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            runner.withUserConfiguration(MatchingLoadersForStoresConfig::class.java).run { context ->
                assertThat(context).hasNotFailed()
                context.getBean(WarnedVersionedStore::class.java)
                context.getBean(WarnedSetStore::class.java)
            }
        } finally {
            logger.detachAppender(appender)
        }
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        warnings.any { it.contains("VersionedStore") && it.contains("versionedLoader") && it.contains("VersionedCache") }
            .assert().withFailMessage { warnings.toString() }.isTrue()
        warnings.any { it.contains("SetStore") && it.contains("setLoader") && it.contains("Cache<K, Set<E>>") }
            .assert().withFailMessage { warnings.toString() }.isTrue()
    }

    private fun assertNamedCodec(candidate: ApplicationContextRunner) {
        candidate.withUserConfiguration(NamedCodecConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val store = context.getBean(NamedCodecRecords::class.java)
            store.put("k", "v")
            store["k"].assert().isEqualTo("v")
        }
    }

    private fun assertSpecCodec(candidate: ApplicationContextRunner) {
        candidate.withUserConfiguration(SpecCodecConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            @Suppress("UNCHECKED_CAST")
            val store = context.getBean("plain") as Store<String, String>
            store.put("k", "v")
            store["k"].assert().isEqualTo("v")
        }
    }
}
