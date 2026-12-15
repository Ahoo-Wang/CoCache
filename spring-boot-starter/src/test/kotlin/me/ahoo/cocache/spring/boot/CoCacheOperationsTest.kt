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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.SetStore
import me.ahoo.cocache.api.Store
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.VersionedCache
import me.ahoo.cocache.api.VersionedPut
import me.ahoo.cocache.api.VersionedStore
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.core.CacheAdmin
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.KeyEncoder
import me.ahoo.cocache.core.KeyInspection
import me.ahoo.cocache.core.SetStoreSpec
import me.ahoo.cocache.core.StoreSpec
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.VersionedStoreSpec
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.setStoreSpec
import me.ahoo.cocache.core.storeSpec
import me.ahoo.cocache.core.versionedCacheSpec
import me.ahoo.cocache.core.versionedStoreSpec
import me.ahoo.cocache.redis.RedisBackend
import me.ahoo.cocache.redis.RedisChannelMode
import me.ahoo.test.asserts.assert
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.actuate.autoconfigure.endpoint.PropertiesEndpointAccessResolver
import org.springframework.boot.actuate.endpoint.InvocationContext
import org.springframework.boot.actuate.endpoint.OperationFilter
import org.springframework.boot.actuate.endpoint.SecurityContext
import org.springframework.boot.actuate.endpoint.invoke.convert.ConversionServiceParameterValueMapper
import org.springframework.boot.actuate.endpoint.web.EndpointMediaTypes
import org.springframework.boot.actuate.endpoint.web.ExposableWebEndpoint
import org.springframework.boot.actuate.endpoint.web.WebEndpointHttpMethod
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse
import org.springframework.boot.actuate.endpoint.web.WebOperation
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpointDiscoverer
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * 运维：健康检查与端点的按 key 查看、强制失效。
 */
class CoCacheOperationsTest {
    private val autoConfigurations = AutoConfigurations.of(
        CoCacheAutoConfiguration::class.java,
        CoCacheEndpointAutoConfiguration::class.java,
        CoCacheHealthAutoConfiguration::class.java,
    )
    private val runner = ApplicationContextRunner()
        .withConfiguration(autoConfigurations)
        .withPropertyValues("management.endpoints.web.exposure.include=cocache")
        .withUserConfiguration(InMemoryConfig::class.java)

    @Configuration(proxyBeanMethods = false)
    class InMemoryConfig {
        @Bean(destroyMethod = "close")
        fun backend(): CoherenceBackend = InMemoryBackend()

        @Bean
        fun userSpec(): CacheSpec<Long, String> = cacheSpec("user") {
            codec = StringCodec
            keyEncoder = KeyEncoder { "u/$it" }
            loader = CacheLoader { "user-$it" }
        }

        @Bean
        fun indexSpec(): SetStoreSpec<String, String> = setStoreSpec("index") { elementCodec = StringCodec }
    }

    @Test
    fun healthIndicatorRegistered() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasBean("cocacheHealthIndicator")
            val health = requireNotNull(context.getBean("cocacheHealthIndicator", HealthIndicator::class.java).health())
            health.status.assert().isEqualTo(Status.UP)
            health.details["backend"].assert().isEqualTo("InMemoryBackend")
            health.details["atomicBroadcast"].assert().isEqualTo(true)
            health.details["format"].assert().isEqualTo(InMemoryBackend.FORMAT)
            health.details["pendingInvalidations"].assert().isEqualTo(0)
            health.details.containsKey("heartbeat").assert().isFalse()
            @Suppress("UNCHECKED_CAST")
            val caches = health.details["caches"] as Map<String, CoCacheHealthIndicator.CacheHealth>
            caches.keys.assert().containsExactly("index", "user")
            caches.getValue("user").assert().isEqualTo(CoCacheHealthIndicator.CacheHealth(0, 0))
        }
    }

    @Test
    fun healthIndicatorCanBeDisabled() {
        runner.withPropertyValues("management.health.cocache.enabled=false").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(CoCacheHealthIndicator::class.java)
        }
        runner.withClassLoader(FilteredClassLoader(HealthIndicator::class.java)).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(CoCacheHealthIndicator::class.java)
        }
        runner.withPropertyValues("cocache.enabled=false").run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(CoCacheHealthIndicator::class.java)
        }
        ApplicationContextRunner().withConfiguration(autoConfigurations).run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).doesNotHaveBean(CoCacheHealthIndicator::class.java)
        }
    }

    private fun runtimeOf(backend: CoherenceBackend, admins: List<CacheAdmin> = emptyList()): CacheRuntime {
        val runtime = mockk<CacheRuntime>()
        val byName = admins.associateBy { it.name }
        every { runtime.backend } returns backend
        every { runtime.cacheNames } returns byName.keys
        byName.forEach { (name, admin) -> every { runtime.admin(name) } returns admin }
        return runtime
    }

    private fun redisBackend(healthy: Boolean, commandHealthy: Boolean = true, probed: Boolean? = false): RedisBackend {
        val backend = redisBackendMock()
        every { backend.format } returns 1
        every { backend.atomicBroadcast } returns false
        every { backend.atomicBroadcastIfProbed } returns probed
        every { backend.channelMode } returns RedisChannelMode.SHARDED
        every { backend.heartbeatHealthy } returns healthy
        every { backend.heartbeatFailure } returns if (healthy) null else "PING timed out"
        every { backend.commandConnectionFailure } returns if (commandHealthy) null else "redis: timed out"
        return backend
    }

    @Test
    fun healthIsDownOnlyWhenHeartbeatFails() {
        val admin = mockk<CacheAdmin>()
        every { admin.name } returns "user"
        every { admin.pendingInvalidationCount } returns 2
        every { admin.localSize } returns 7

        val up = requireNotNull(CoCacheHealthIndicator(runtimeOf(redisBackend(true), listOf(admin))).health())
        // 失效重试中不影响状态，只在详情中列出
        up.status.assert().withFailMessage { up.details.toString() }.isEqualTo(Status.UP)
        up.details["backend"].assert().isEqualTo("RedisBackend")
        up.details["channelMode"].assert().isEqualTo("sharded")
        up.details["atomicBroadcast"].assert().isEqualTo(false)
        up.details["heartbeat"].assert().isEqualTo(mapOf("healthy" to true))
        up.details["pendingInvalidations"].assert().isEqualTo(2)
        @Suppress("UNCHECKED_CAST")
        val userHealth = (up.details["caches"] as Map<String, CoCacheHealthIndicator.CacheHealth>).getValue("user")
        userHealth.pendingInvalidations.assert().isEqualTo(2)
        userHealth.localSize.assert().isEqualTo(7)

        val down = requireNotNull(CoCacheHealthIndicator(runtimeOf(redisBackend(false))).health())
        down.status.assert().isEqualTo(Status.DOWN)
        down.details["heartbeat"].assert().isEqualTo(mapOf("healthy" to false, "error" to "PING timed out"))

        // 命令连接的心跳只在详情中列出，不让状态变为 DOWN
        val commandDown = requireNotNull(
            CoCacheHealthIndicator(runtimeOf(redisBackend(healthy = true, commandHealthy = false))).health()
        )
        commandDown.status.assert().isEqualTo(Status.UP)
        commandDown.details["commandConnection"].assert()
            .isEqualTo(mapOf("healthy" to false, "error" to "redis: timed out"))
        up.details["commandConnection"].assert().isEqualTo(mapOf("healthy" to true))

        // 包装过的 Redis 后端（如 HookedBackend）经 unwrap 同样报告心跳并决定状态
        val wrapped = requireNotNull(
            CoCacheHealthIndicator(runtimeOf(me.ahoo.cocache.test.HookedBackend(redisBackend(false)))).health()
        )
        wrapped.status.assert().isEqualTo(Status.DOWN)
        wrapped.details["backend"].assert().isEqualTo("HookedBackend")
        wrapped.details["heartbeat"].assert().isEqualTo(mapOf("healthy" to false, "error" to "PING timed out"))
    }

    /**
     * 原子广播在第一个读写存储创建时才探测（只有只读缓存时从不探测）：尚未探测时健康检查如实报告 `not-probed`，不在这里探测。
     */
    @Test
    fun healthReportsAnUnprobedAtomicBroadcast() {
        val health = requireNotNull(CoCacheHealthIndicator(runtimeOf(redisBackend(true, probed = null))).health())
        health.status.assert().isEqualTo(Status.UP)
        health.details["atomicBroadcast"].assert().isEqualTo("not-probed")
    }

    @Test
    fun healthWithRealRedisBackend() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    DataRedisAutoConfiguration::class.java,
                    CoCacheAutoConfiguration::class.java,
                    CoCacheHealthAutoConfiguration::class.java
                )
            )
            .withPropertyValues("cocache.redis.client-name=cocache-health-test")
            .run { context ->
                assertThat(context).hasNotFailed()
                val health = requireNotNull(context.getBean(CoCacheHealthIndicator::class.java).health())
                health.status.assert().isEqualTo(Status.UP)
                health.details["backend"].assert().isEqualTo("RedisBackend")
                health.details["channelMode"].assert().isEqualTo("pubsub")
            }
    }

    @Test
    fun endpointInspectsAndInvalidatesByEncodedKey() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            val endpoint = context.getBean(CoCacheEndpoint::class.java)

            @Suppress("UNCHECKED_CAST")
            val user = context.getBean("user") as Cache<Long, String>
            user[1L].assert().isEqualTo("user-1")

            // 编码后的 key 含 '/'：剩余路径段按 '/' 拼回
            val inspection = requireNotNull(endpoint.inspect("user", arrayOf("u", "1")))
            inspection.storageKey.assert().isEqualTo("cocache:user:u/1")
            requireNotNull(inspection.local).state.assert().isEqualTo(KeyInspection.LocalState.VALUE)
            inspection.remote.state.assert().isEqualTo(KeyInspection.RemoteState.VALUE)
            inspection.remote.value.assert().isEqualTo("user-1")
            endpoint.inspect("missing", arrayOf("u", "1")).assert().isNull()
            // 时间类型按 ISO-8601 输出（与文档示例一致）
            val json = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(inspection)
            json.assert().contains("\"expiresAt\":\"20").contains("\"ttl\":\"PT").contains("\"state\":\"VALUE\"")

            val report = requireNotNull(endpoint.invalidate("user", arrayOf("u", "1")))
            report.cache.assert().isEqualTo("user")
            report.key.assert().isEqualTo("u/1")
            val after = requireNotNull(endpoint.inspect("user", arrayOf("u", "1")))
            after.local.assert().isNull()
            after.remote.state.assert().isEqualTo(KeyInspection.RemoteState.MISS)
            // 幂等；未知缓存返回 null（HTTP 上 GET 与 DELETE 都是 404，见 unknownCacheDeletesReturnNotFoundOverTheWeb）
            endpoint.invalidate("user", arrayOf("u", "1")).assert().isNotNull()
            endpoint.invalidate("missing", arrayOf("k")).assert().isNull()
            // 空 key（如结尾的 '/'）按非法请求拒绝，不会失效空串 key
            runCatching { endpoint.invalidate("user", emptyArray()) }.exceptionOrNull()
                .assert().isInstanceOf(
                    org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                )
            runCatching { endpoint.inspect("user", emptyArray()) }.exceptionOrNull()
                .assert().isInstanceOf(
                    org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                )

            @Suppress("UNCHECKED_CAST")
            val index = context.getBean("index") as SetStore<String, String>
            index.add("k", listOf("a"))
            requireNotNull(
                endpoint.inspect("index", arrayOf("k"))
            ).remote.state.assert().isEqualTo(KeyInspection.RemoteState.SET)
            // SetStore 的按 key 删除删除唯一副本：默认不允许（allow-store-delete），见 deletingTheOnlyCopyByKeyNeedsItsSwitch
            runCatching { endpoint.invalidate("index", arrayOf("k")) }.exceptionOrNull()
                .assert().isInstanceOf(CoCacheEndpoint.DeletionNotAllowedException::class.java)
            index["k"].assert().isEqualTo(setOf("a"))
        }
    }

    @Configuration(proxyBeanMethods = false)
    class AuthoritativeConfig {
        @Bean
        fun docSpec(): StoreSpec<String, String> = storeSpec("doc") { codec = StringCodec }

        @Bean
        fun vdocSpec(): VersionedStoreSpec<String, String> = versionedStoreSpec("vdoc") { codec = StringCodec }

        @Bean
        fun vcacheSpec(): VersionedCacheSpec<String, String> = versionedCacheSpec("vcache") {
            codec = StringCodec
            versionedLoader = CacheLoader { Versioned(null, 1) }
        }
    }

    /**
     * 删除唯一副本的按 key 删除要显式开关（RFC 0005 §4.9 运维入口）：`Store` 与 `SetStore` 要 `allow-store-delete`，`VersionedStore`
     * 与 `VersionedCache` 的 `purge` 要 `allow-purge`；没有开启时不修改任何东西，HTTP 上是 403。派生副本的失效与 `evict` 不受影响。
     */
    @Test
    fun deletingTheOnlyCopyByKeyNeedsItsSwitch() {
        runner.withUserConfiguration(AuthoritativeConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val endpoint = context.getBean(CoCacheEndpoint::class.java)

            @Suppress("UNCHECKED_CAST")
            val doc = context.getBean("doc") as Store<String, String>

            @Suppress("UNCHECKED_CAST")
            val versionedDoc = context.getBean("vdoc") as VersionedStore<String, String>

            @Suppress("UNCHECKED_CAST")
            val versioned = context.getBean("vcache") as VersionedCache<String, String>
            doc.put("k", "v")
            versionedDoc.putIfNewer("k", "v", 5)
            versioned.putIfNewer("k", "v", 5)
            listOf("doc" to null, "index" to null, "vdoc" to null, "vcache" to true).forEach { (name, purge) ->
                val error = runCatching { endpoint.invalidate(name, arrayOf("k"), purge) }.exceptionOrNull()
                error.assert().isInstanceOf(CoCacheEndpoint.DeletionNotAllowedException::class.java)
            }
            doc["k"].assert().isEqualTo("v")
            versionedDoc.getVersioned("k").assert().isEqualTo(Versioned("v", 5))
            runCatching { endpoint.invalidate("user", arrayOf("u", "1"), purge = true) }.exceptionOrNull()
                .assert().isInstanceOf(
                    org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                )
            // evict 保留版本，不需要开关
            endpoint.invalidate("vcache", arrayOf("k"))?.deletion.assert().isEqualTo(CacheAdmin.KeyDeletion.EVICT)
            versioned.putIfNewer("k", "old", 4).assert().isEqualTo(VersionedPut.Stale(5))
            val refused = webEndpoint(context).operations.single {
                it.requestPredicate.httpMethod == WebEndpointHttpMethod.DELETE && it.requestPredicate.path == "cocache/{name}/{*key}"
            }.invoke(
                InvocationContext(SecurityContext.NONE, mapOf("name" to "doc", "key" to arrayOf("k")))
            ) as WebEndpointResponse<*>
            refused.status.assert().isEqualTo(403)
            refused.body.toString().assert().contains("management.endpoint.cocache.allow-store-delete=true")
        }
    }

    /**
     * 开启 `allow-store-delete` 与 `allow-purge` 之后，按 key 删除照常删除唯一副本：`purge` 丢掉版本，之后更低的版本也能写入。
     */
    @Test
    fun deletingTheOnlyCopyByKeyWorksOnceAllowed() {
        runner.withUserConfiguration(AuthoritativeConfig::class.java)
            .withPropertyValues(
                "management.endpoint.cocache.allow-store-delete=true",
                "management.endpoint.cocache.allow-purge=true"
            )
            .run { context ->
                assertThat(context).hasNotFailed()
                val endpoint = context.getBean(CoCacheEndpoint::class.java)

                @Suppress("UNCHECKED_CAST")
                val doc = context.getBean("doc") as Store<String, String>

                @Suppress("UNCHECKED_CAST")
                val index = context.getBean("index") as SetStore<String, String>

                @Suppress("UNCHECKED_CAST")
                val versionedDoc = context.getBean("vdoc") as VersionedStore<String, String>

                @Suppress("UNCHECKED_CAST")
                val versioned = context.getBean("vcache") as VersionedCache<String, String>
                doc.put("k", "v")
                index.add("k", listOf("a"))
                versionedDoc.putIfNewer("k", "v", 5)
                versioned.putIfNewer("k", "v", 5)
                endpoint.invalidate("doc", arrayOf("k"))?.deletion.assert().isEqualTo(CacheAdmin.KeyDeletion.DELETE)
                endpoint.invalidate("index", arrayOf("k"))?.deletion.assert().isEqualTo(CacheAdmin.KeyDeletion.CLEAR)
                endpoint.invalidate("vdoc", arrayOf("k"))?.deletion.assert().isEqualTo(CacheAdmin.KeyDeletion.PURGE)
                endpoint.invalidate(
                    "vcache",
                    arrayOf("k"),
                    purge = true
                )?.deletion.assert().isEqualTo(CacheAdmin.KeyDeletion.PURGE)
                doc["k"].assert().isNull()
                index["k"].assert().isEmpty()
                // purge 丢掉了版本：更低的版本照常写入
                versionedDoc.putIfNewer("k", "old", 1).assert().isEqualTo(VersionedPut.Written)
                versioned.putIfNewer("k", "old", 1).assert().isEqualTo(VersionedPut.Written)
            }
    }

    /**
     * 只广播失效帧：对任何类型都不需要开关，L1 原样保留（唯一副本与版本栅栏都在），本节点的 L2 被淘汰。
     */
    @Test
    fun broadcastNeedsNoSwitchAndKeepsL1() {
        runner.withUserConfiguration(AuthoritativeConfig::class.java).run { context ->
            assertThat(context).hasNotFailed()
            val endpoint = context.getBean(CoCacheEndpoint::class.java)

            @Suppress("UNCHECKED_CAST")
            val user = context.getBean("user") as Cache<Long, String>

            @Suppress("UNCHECKED_CAST")
            val doc = context.getBean("doc") as Store<String, String>

            @Suppress("UNCHECKED_CAST")
            val versionedDoc = context.getBean("vdoc") as VersionedStore<String, String>
            user[1L].assert().isEqualTo("user-1")
            doc.put("k", "v")
            doc["k"].assert().isEqualTo("v")
            versionedDoc.putIfNewer("k", "v", 5)

            requireNotNull(endpoint.broadcast("user", arrayOf("u", "1")))
                .assert().isEqualTo(CoCacheEndpoint.BroadcastReport("user", "u/1"))
            val inspection = requireNotNull(endpoint.inspect("user", arrayOf("u", "1")))
            inspection.local.assert().isNull()
            inspection.remote.state.assert().isEqualTo(KeyInspection.RemoteState.VALUE)
            listOf("doc", "vdoc", "vcache", "index").forEach { name ->
                endpoint.broadcast(name, arrayOf("k"))?.cache.assert().isEqualTo(name)
            }
            doc["k"].assert().isEqualTo("v")
            versionedDoc.putIfNewer("k", "old", 4).assert().isEqualTo(VersionedPut.Stale(5))
            endpoint.broadcast("missing", arrayOf("k")).assert().isNull()
            runCatching { endpoint.broadcast("user", emptyArray()) }.exceptionOrNull()
                .assert().isInstanceOf(
                    org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                )

            val broadcast = webEndpoint(context).operations.single {
                it.requestPredicate.httpMethod == WebEndpointHttpMethod.POST
            }
            // 只有路径参数、没有请求体：`curl -X POST` 不需要 Content-Type
            broadcast.requestPredicate.consumes.assert().isEmpty()

            fun post(name: String, key: Array<String>): WebEndpointResponse<*> {
                val arguments = mapOf("name" to name, "key" to key)
                return broadcast.invoke(InvocationContext(SecurityContext.NONE, arguments)) as WebEndpointResponse<*>
            }
            post("missing", arrayOf("k")).status.assert().isEqualTo(404)
            val response = post("doc", arrayOf("k"))
            response.status.assert().isEqualTo(200)
            response.body.assert().isEqualTo(CoCacheEndpoint.BroadcastReport("doc", "k"))
        }
    }

    /**
     * 广播与其它写操作一样受 `management.endpoint.cocache.access` 约束：`read-only` 时只剩查看。
     */
    @Test
    fun readOnlyAccessDropsBroadcastWithTheOtherWrites() {
        // 测试容器的环境没有 Spring Boot 应用的宽松枚举转换，这里写枚举常量名（应用中写 read-only）
        runner.withPropertyValues("management.endpoint.cocache.access=READ_ONLY").run { context ->
            assertThat(context).hasNotFailed()
            val filter = OperationFilter.byAccess<WebOperation>(PropertiesEndpointAccessResolver(context.environment))
            val paths = webEndpoint(context, listOf(filter)).operations.map {
                "${it.requestPredicate.httpMethod} ${it.requestPredicate.path}"
            }
            paths.assert().containsExactlyInAnyOrder(
                "GET cocache",
                "GET cocache/{name}",
                "GET cocache/{name}/{*key}",
            )
        }
    }

    private fun webEndpoint(
        context: ApplicationContext,
        operationFilters: List<OperationFilter<WebOperation>> = emptyList(),
    ): ExposableWebEndpoint {
        val discoverer = WebEndpointDiscoverer(
            context,
            ConversionServiceParameterValueMapper(),
            EndpointMediaTypes.DEFAULT,
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            operationFilters,
        )
        return discoverer.endpoints.first { it.endpointId.toString() == CoCacheEndpoint.ID }
    }

    @Test
    fun endpointOperationsAreDiscoveredForTheWeb() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            val endpoint = webEndpoint(context)
            // web 扩展的 DELETE 与 POST 替换端点上的同名操作，而不是并列注册
            val paths = endpoint.operations.map { "${it.requestPredicate.httpMethod} ${it.requestPredicate.path}" }
            paths.assert().containsExactlyInAnyOrder(
                "GET cocache",
                "GET cocache/{name}",
                "DELETE cocache/{name}",
                "GET cocache/{name}/{*key}",
                "DELETE cocache/{name}/{*key}",
                "POST cocache/{name}/{*key}",
            )
        }
    }

    /**
     * HTTP 上未知缓存的 DELETE 返回 404（拼错的缓存名不会静默成功）；已知缓存照旧 204 / 200。
     */
    @Test
    fun unknownCacheDeletesReturnNotFoundOverTheWeb() {
        runner.run { context ->
            assertThat(context).hasNotFailed()
            assertThat(context).hasSingleBean(CoCacheEndpointWebExtension::class.java)
            val operations = webEndpoint(context).operations.filter {
                it.requestPredicate.httpMethod == WebEndpointHttpMethod.DELETE
            }

            fun delete(path: String, arguments: Map<String, Any>): WebEndpointResponse<*> {
                val operation = operations.single { it.requestPredicate.path == path }
                return operation.invoke(InvocationContext(SecurityContext.NONE, arguments)) as WebEndpointResponse<*>
            }
            delete("cocache/{name}", mapOf("name" to "missing")).status.assert().isEqualTo(404)
            delete("cocache/{name}", mapOf("name" to "user")).status.assert().isEqualTo(204)
            delete(
                "cocache/{name}/{*key}",
                mapOf("name" to "missing", "key" to arrayOf("k"))
            ).status.assert().isEqualTo(404)
            val invalidated = delete("cocache/{name}/{*key}", mapOf("name" to "user", "key" to arrayOf("u", "1")))
            invalidated.status.assert().isEqualTo(200)
            invalidated.body.assert().isEqualTo(
                CoCacheEndpoint.InvalidationReport("user", "u/1", CacheAdmin.KeyDeletion.INVALIDATE)
            )

            val endpoint = context.getBean(CoCacheEndpoint::class.java)
            endpoint.clearLocal("user").assert().isTrue()
            endpoint.clearLocal("missing").assert().isFalse()
        }
    }

    /**
     * 缺陷复现：误把完整 Redis 存储 key（含 `{keyPrefix}{namespace}:` 前缀）或含孤立 UTF-16 代理项的 key 传给端点时，
     * `CacheAdmin` 抛出的 `IllegalArgumentException` 必须转为 `InvalidEndpointRequestException`（HTTP 400），而不是 HTTP 500。
     */
    @Test
    fun invalidEncodedKeysReturnBadRequest() {
        runner.withUserConfiguration(AuthoritativeConfig::class.java)
            .withPropertyValues("management.endpoint.cocache.allow-purge=true")
            .run { context ->
                assertThat(context).hasNotFailed()
                val endpoint = context.getBean(CoCacheEndpoint::class.java)
                val fullStorageKey = arrayOf("cocache:user:u", "1")
                val unpairedSurrogate = arrayOf("\uD800")
                listOf(fullStorageKey, unpairedSurrogate).forEach { badKey ->
                    runCatching { endpoint.inspect("user", badKey) }.exceptionOrNull()
                        .assert().isInstanceOf(
                            org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                        )
                    runCatching { endpoint.invalidate("user", badKey) }.exceptionOrNull()
                        .assert().isInstanceOf(
                            org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                        )
                    runCatching { endpoint.broadcast("user", badKey) }.exceptionOrNull()
                        .assert().isInstanceOf(
                            org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                        )
                }
                runCatching { endpoint.invalidate("vcache", arrayOf("cocache:vcache:k"), purge = true) }
                    .exceptionOrNull()
                    .assert().isInstanceOf(
                        org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException::class.java
                    )
            }
    }

    /**
     * 只经 JMX 暴露时不注册 web 扩展：端点本身照常工作。
     */
    @Test
    fun webExtensionRequiresWebExposure() {
        ApplicationContextRunner()
            .withConfiguration(autoConfigurations)
            .withUserConfiguration(InMemoryConfig::class.java)
            .withPropertyValues("management.endpoints.jmx.exposure.include=cocache", "spring.jmx.enabled=true")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).hasSingleBean(CoCacheEndpoint::class.java)
                assertThat(context).doesNotHaveBean(CoCacheEndpointWebExtension::class.java)
            }
    }
}
