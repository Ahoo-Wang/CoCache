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

import me.ahoo.cocache.api.AsyncCacheLoader
import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.Codec
import me.ahoo.cocache.api.SetStore
import me.ahoo.cocache.api.Store
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.VersionedCache
import me.ahoo.cocache.api.VersionedStore
import me.ahoo.cocache.api.annotation.CaffeineCache
import me.ahoo.cocache.api.annotation.CoCache
import me.ahoo.cocache.codec.jackson.JacksonCodec
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.KeyEncoder
import me.ahoo.cocache.core.SetStoreSpec
import me.ahoo.cocache.core.Spec
import me.ahoo.cocache.core.StoreSpec
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.VersionedStoreSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.LocalPolicy
import me.ahoo.cocache.core.policy.UnknownReadMode
import me.ahoo.cocache.core.proxy.CacheProxies
import org.apache.commons.logging.LogFactory
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.core.ResolvableType
import org.springframework.expression.Expression
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.function.Supplier

/**
 * 把接口式声明（[CoCache]、[CaffeineCache]）翻译为对应类型的 spec，经 [CoCacheFactory] 创建缓存与代理（叠加定制器与配置文件）。
 *
 * - 接口继承的用户 API 类型（恰好一个，`CacheProxies.apiTypeOf`）决定 spec 的类型：`Cache` → [CacheSpec]、`VersionedCache` →
 *   [VersionedCacheSpec]、`Store` → [StoreSpec]、`VersionedStore` → [VersionedStoreSpec]、`SetStore` → [SetStoreSpec]（RFC 0005 §3.1）。
 * - 泛型取自接口继承的那个类型（`Cache<K, V>`、`SetStore<K, E>` 等），必须是具体类型。
 * - 数据来源（RFC 0005 §4.1）：
 *   - `Cache`：`loader` 指定的 bean（`CacheLoader` 或 `AsyncCacheLoader`），否则按 `CacheLoader<K, V>`、`AsyncCacheLoader<K, V>` 唯一匹配
 *     （两种各有一个候选时启动失败，需用 `loader` 指明；同时实现两者的 bean 按同步数据源使用）；`source = EXTERNAL` 即 `externallySourced()`。
 *     既没有匹配到数据源、也没有声明外部来源时启动失败。
 *   - `VersionedCache`：带版本的数据源，按 `CacheLoader<K, Versioned<V>>` / `AsyncCacheLoader<K, Versioned<V>>` 匹配，规则同上；必须有。
 *   - 权威类型没有数据源：设置 `loader` 或 `source = EXTERNAL` 时启动失败；存在匹配的 `CacheLoader` bean 时告警（可重建的副本误声明成权威类型）。
 * - 编解码：`codec` 指定的 bean，否则按 `Codec<V>` 唯一匹配，找不到则按值类型使用 Jackson。Jackson 回退用的 `ObjectMapper`
 *   在第一个回退的缓存创建时才取得（[mappers]），之后复用：编解码已经确定的缓存不取，应用的多个 `ObjectMapper` 与它们无关（#883）；
 *   回退时多个 `ObjectMapper` 而没有 `@Primary` 则这个缓存启动失败，指出缓存名与候选。
 * - 按泛型匹配（数据源、编解码）与按名称 `getBean` 看到的 bean 一致：包含祖先容器（子容器同名 bean 遮蔽父容器的），
 *   作用域代理按目标的定义匹配、注入公开的代理（[BeanCandidates]）。
 * - key：`keyExpression` 为 SpEL 模板（以业务 key 为根对象），否则 `toString()`。
 * - 时长单位为秒；[CoCache.FOREVER] 只能用于 `ttl`（永不过期）与 `@CaffeineCache.expireAfterAccess`（不启用），
 *   `refreshWindow = 0` 表示关闭提前刷新。策略以各类型的默认策略为起点（权威类型永不过期，L2 寿命更短）。
 * - 用户接口中的抽象方法必须对应它继承的用户 API 类型的方法（参数类型兼容），否则启动失败（代理按方法名分派）。
 *
 * 内部实现（starter 接线使用），不在兼容性承诺之内。
 */
class AnnotatedCacheFactory(
    private val beanFactory: ListableBeanFactory,
    private val factory: CoCacheFactory,
    /**
     * Jackson 回退用的 `ObjectMapper`：只在第一次回退时调用；抛出时（如 [NoUniqueBeanDefinitionException]）下一次回退再调用。
     */
    private val mappers: Supplier<ObjectMapper>,
) {
    /**
     * 不在取得期间持锁：取得可能创建 `ObjectMapper` bean。
     */
    private val mapper by lazy(LazyThreadSafetyMode.PUBLICATION) { mappers.get() }

    fun <C : Any> create(type: Class<C>): C {
        val cacheName = cacheNameOf(type)
        return withCacheName(cacheName) {
            val apiType = CacheProxies.apiTypeOf(type)
            factory.create(type, specOf(type, apiType, cacheName, type.getAnnotation(CoCache::class.java)))
        }
    }

    /**
     * 缓存接口翻译成的 spec（尚未叠加定制器与配置文件）。
     */
    internal fun specOf(type: Class<*>): Spec<*, *> {
        val cacheName = cacheNameOf(type)
        return withCacheName(cacheName) {
            specOf(type, CacheProxies.apiTypeOf(type), cacheName, type.getAnnotation(CoCache::class.java))
        }
    }

    /**
     * 驱逐检查用的 spec（尚未叠加定制器与配置文件）：不解析编解码与数据源 bean（避免启动时提前实例化延迟权威缓存的 `Codec` /
     * `ObjectMapper`），也不重复记录 [requireNoSource] 告警；保留注解声明的布局与策略字段供 `CacheAssembler.resolve` 求生效 `ttl`。
     */
    internal fun evictionSpecOf(type: Class<*>): Spec<*, *> {
        val cacheName = cacheNameOf(type)
        return withCacheName(cacheName) {
            specOf(
                type,
                CacheProxies.apiTypeOf(type),
                cacheName,
                type.getAnnotation(CoCache::class.java),
                resolveBeans = false
            )
        }
    }

    private fun specOf(
        type: Class<*>,
        apiType: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        resolveBeans: Boolean = true,
    ): Spec<*, *> {
        // 类型参数按接口继承的那个可声明类型解析：视图接口（`SuspendingStore<K, V>`）与它所属的用户 API 类型的参数相同
        val (keyType, valueType) = generics(type, CacheProxies.declaredTypeOf(type))
        if (apiType != Cache::class.java) {
            check(annotation?.source != CoCache.Source.EXTERNAL) {
                "@CoCache(source = EXTERNAL) is only supported on Cache interfaces, not on ${apiType.simpleName} interface[${type.name}]."
            }
        }
        requireUnknownReadAllowed(type, apiType, annotation)
        val readOnly = readOnlyOf(type, apiType, annotation)
        return when (apiType) {
            Cache::class.java -> cacheSpecOf(type, cacheName, annotation, keyType, valueType)
            VersionedCache::class.java -> versionedCacheSpecOf(type, cacheName, annotation, keyType, valueType)
            Store::class.java -> storeSpecOf(type, cacheName, annotation, keyType, valueType, readOnly, resolveBeans)
            VersionedStore::class.java ->
                versionedStoreSpecOf(type, cacheName, annotation, keyType, valueType, readOnly, resolveBeans)
            else -> setStoreSpecOf(type, cacheName, annotation, keyType, valueType, readOnly, resolveBeans)
        }
    }

    @Suppress("LongParameterList")
    private fun storeSpecOf(
        type: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType,
        readOnly: Boolean,
        resolveBeans: Boolean,
    ): StoreSpec<Any, Any> {
        if (resolveBeans) {
            requireNoSource(type, Store::class.java, annotation, keyType, valueType, "Cache")
        }
        return StoreSpec.builder<Any, Any>(cacheName).also {
            layoutOf(
                annotation,
                { ns -> it.namespace = ns },
                { prefix -> it.keyPrefix = prefix },
                { encoder -> it.keyEncoder = encoder }
            )
            it.codec = codecOrPlaceholder(cacheName, annotation?.codec, valueType, resolveBeans)
            unknownReadOf(annotation)?.let { mode -> it.unknownRead = mode }
            it.readOnly = readOnly
            it.policy(policyOf(type, cacheName, annotation))
        }.build()
    }

    @Suppress("LongParameterList")
    private fun versionedStoreSpecOf(
        type: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType,
        readOnly: Boolean,
        resolveBeans: Boolean,
    ): VersionedStoreSpec<Any, Any> {
        if (resolveBeans) {
            val versionedType = ResolvableType.forClassWithGenerics(Versioned::class.java, valueType)
            requireNoSource(type, VersionedStore::class.java, annotation, keyType, versionedType, "VersionedCache")
        }
        return VersionedStoreSpec.builder<Any, Any>(cacheName).also {
            layoutOf(
                annotation,
                { ns -> it.namespace = ns },
                { prefix -> it.keyPrefix = prefix },
                { encoder -> it.keyEncoder = encoder }
            )
            it.codec = codecOrPlaceholder(cacheName, annotation?.codec, valueType, resolveBeans)
            unknownReadOf(annotation)?.let { mode -> it.unknownRead = mode }
            it.readOnly = readOnly
            it.policy(policyOf(type, cacheName, annotation))
        }.build()
    }

    @Suppress("LongParameterList")
    private fun setStoreSpecOf(
        type: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType,
        readOnly: Boolean,
        resolveBeans: Boolean,
    ): SetStoreSpec<Any, Any> {
        if (resolveBeans) {
            val setType = ResolvableType.forClassWithGenerics(Set::class.java, valueType)
            requireNoSource(type, SetStore::class.java, annotation, keyType, setType, "Cache<K, Set<E>>")
        }
        return SetStoreSpec.builder<Any, Any>(cacheName).also {
            layoutOf(
                annotation,
                { ns -> it.namespace = ns },
                { prefix -> it.keyPrefix = prefix },
                { encoder -> it.keyEncoder = encoder }
            )
            it.elementCodec = codecOrPlaceholder(cacheName, annotation?.codec, valueType, resolveBeans)
            it.readOnly = readOnly
            it.policy(policyOf(type, cacheName, annotation))
        }.build()
    }

    private fun codecOrPlaceholder(
        cacheName: String,
        beanName: String?,
        valueType: ResolvableType,
        resolveBeans: Boolean,
    ): Codec<Any> = if (resolveBeans) codecOf(cacheName, beanName, valueType) else UNRESOLVED_CODEC

    @Suppress("UNCHECKED_CAST")
    private fun cacheSpecOf(
        type: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType
    ): CacheSpec<Any, Any> {
        val builder = CacheSpec.builder<Any, Any>(cacheName)
        layoutOf(annotation, { builder.namespace = it }, { builder.keyPrefix = it }, { builder.keyEncoder = it })
        builder.codec = codecOf(cacheName, annotation?.codec, valueType)
        if (annotation?.source == CoCache.Source.EXTERNAL) {
            check(annotation.loader.isBlank()) {
                "@CoCache(source = EXTERNAL) cannot name a loader on Cache interface[${type.name}]: an externally sourced cache has no data source."
            }
            builder.externallySourced()
            unknownReadOf(annotation)?.let { builder.unknownRead = it }
        } else {
            when (val source = sourceOf(annotation?.loader, keyType, valueType)) {
                is CacheLoader<*, *> -> builder.loader = source as CacheLoader<Any, Any>
                is AsyncCacheLoader<*, *> -> builder.asyncLoader = source as AsyncCacheLoader<Any, Any>
                else -> throw IllegalStateException(
                    "Cache interface[${type.name}] has no data source: no CacheLoader or AsyncCacheLoader bean matches " +
                        "Cache<$keyType, $valueType>. Name one with @CoCache(loader = \"beanName\"), declare " +
                        "@CoCache(source = EXTERNAL) when callers supply the values (put, Spring Cache, call-site loader), " +
                        "or extend Store when the data cannot be rebuilt from a source."
                )
            }
        }
        builder.policy(policyOf(type, cacheName, annotation))
        return builder.build()
    }

    @Suppress("UNCHECKED_CAST")
    private fun versionedCacheSpecOf(
        type: Class<*>,
        cacheName: String,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType
    ): VersionedCacheSpec<Any, Any> {
        val builder = VersionedCacheSpec.builder<Any, Any>(cacheName)
        layoutOf(annotation, { builder.namespace = it }, { builder.keyPrefix = it }, { builder.keyEncoder = it })
        builder.codec = codecOf(cacheName, annotation?.codec, valueType)
        val versionedType = ResolvableType.forClassWithGenerics(Versioned::class.java, valueType)
        when (val source = sourceOf(annotation?.loader, keyType, versionedType)) {
            is CacheLoader<*, *> -> builder.versionedLoader = source as CacheLoader<Any, Versioned<Any?>>
            is AsyncCacheLoader<*, *> -> builder.versionedAsyncLoader = source as AsyncCacheLoader<Any, Versioned<Any?>>
            else -> throw IllegalStateException(
                "VersionedCache interface[${type.name}] has no versioned data source: no CacheLoader or AsyncCacheLoader bean " +
                    "matches <$keyType, $versionedType>. Name one with @CoCache(loader = \"beanName\"), " +
                    "or extend VersionedStore when the data cannot be rebuilt from a source."
            )
        }
        builder.policy(policyOf(type, cacheName, annotation))
        return builder.build()
    }

    /**
     * `unknownRead`（RFC 0005 §4.1）只作用于没有数据源的读取：`Store`、`VersionedStore` 与外部来源的 `Cache`。
     * 其它接口声明 `ABSENT` 时启动失败，而不是静默忽略：有数据源的读取遇到 L1 故障时回源，`SetStore` 不允许放行。
     */
    private fun requireUnknownReadAllowed(type: Class<*>, apiType: Class<*>, annotation: CoCache?) {
        if (annotation?.unknownRead != CoCache.UnknownRead.ABSENT) {
            return
        }
        val allowed = when (apiType) {
            Store::class.java, VersionedStore::class.java -> true
            Cache::class.java -> annotation.source == CoCache.Source.EXTERNAL
            else -> false
        }
        check(allowed) {
            "@CoCache(unknownRead = ABSENT) is not supported on ${apiType.simpleName} interface[${type.name}]: it applies only to " +
                "reads without a source, on Store, VersionedStore and Cache with source = EXTERNAL."
        }
    }

    /**
     * 注解的 `readOnly`：只有权威类型（`Store`、`VersionedStore`、`SetStore`）可以只读；派生类型声明只读时启动失败，而不是静默忽略：
     * 它们读取时会写 L1（lease、刷新令牌、填充、负缓存、回收）。
     */
    private fun readOnlyOf(type: Class<*>, apiType: Class<*>, annotation: CoCache?): Boolean {
        val readOnly = annotation?.readOnly == true
        check(!readOnly || (apiType != Cache::class.java && apiType != VersionedCache::class.java)) {
            "@CoCache(readOnly = true) is not supported on ${apiType.simpleName} interface[${type.name}]: only a Store, " +
                "VersionedStore or SetStore can be read-only, because a ${apiType.simpleName} writes L1 on a read " +
                "(lease placeholders, refresh tokens, fills, negative entries, reclaim)."
        }
        return readOnly
    }

    /**
     * 注解写出的 `unknownRead`：注解的默认值 `THROW` 与 spec 的默认值相同，不算声明写出（字段三态），返回 `null`。
     */
    private fun unknownReadOf(annotation: CoCache?): UnknownReadMode? =
        UnknownReadMode.ABSENT.takeIf { annotation?.unknownRead == CoCache.UnknownRead.ABSENT }

    /**
     * 权威类型没有数据源（RFC 0005 §4.1）：静默忽略 `loader` 会让使用者误以为未命中会回源，因此启动失败。
     * 存在匹配的 `CacheLoader` bean 时告警：可重建的副本误声明成权威类型，L1 丢失之后读成不存在。
     */
    @Suppress("LongParameterList")
    private fun requireNoSource(
        type: Class<*>,
        apiType: Class<*>,
        annotation: CoCache?,
        keyType: ResolvableType,
        valueType: ResolvableType,
        suggestedType: String,
    ) {
        check(annotation?.loader.isNullOrBlank()) {
            "@CoCache(loader = \"${annotation?.loader}\") is not supported on ${apiType.simpleName} interface[${type.name}]: " +
                "a ${apiType.simpleName} has no data source. Extend Cache or VersionedCache when the data can be rebuilt from a source."
        }
        val matching = listOf(CacheLoader::class.java, AsyncCacheLoader::class.java).flatMap {
            BeanCandidates.namesOf(beanFactory, ResolvableType.forClassWithGenerics(it, keyType, valueType))
        }
        if (matching.isNotEmpty()) {
            log.warn(
                "${apiType.simpleName} interface[${type.name}] has matching data source beans $matching, but a ${apiType.simpleName} " +
                    "never loads: if the data can be rebuilt from them, extend $suggestedType instead (RFC 0005 §4.1)."
            )
        }
    }

    /**
     * 存储布局（namespace、key 前缀、key 编码）：五种 spec 的构建器共用。
     */
    private fun layoutOf(
        annotation: CoCache?,
        namespace: (String) -> Unit,
        keyPrefix: (String) -> Unit,
        keyEncoder: (KeyEncoder<Any>) -> Unit
    ) {
        annotation?.namespace?.takeIf { it.isNotBlank() }?.let { namespace(it) }
        annotation?.keyPrefix?.takeIf { it.isNotBlank() }?.let { keyPrefix(it) }
        keyEncoder(keyEncoderOf(annotation))
    }

    private fun generics(type: Class<*>, cacheType: Class<*>): Pair<ResolvableType, ResolvableType> {
        return checkNotNull(genericsOf(type, cacheType)) {
            "Cache interface[${type.name}] must extend ${cacheType.simpleName} with concrete type arguments."
        }
    }

    private fun keyEncoderOf(annotation: CoCache?): KeyEncoder<Any> {
        val expression = annotation?.keyExpression?.takeIf { it.isNotBlank() } ?: return KeyEncoder.ofToString()
        val classLoader = (beanFactory as? ConfigurableBeanFactory)?.beanClassLoader
        val parsed: Expression = SpelTemplates.parseTemplate(
            "@CoCache.keyExpression",
            expression,
            "#{#root.id}",
            classLoader
        )
        return KeyEncoder { key ->
            requireNotNull(
                parsed.getValue(key, String::class.java)
            ) { "keyExpression[$expression] evaluated to null for key[$key]." }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun codecOf(cacheName: String, beanName: String?, valueType: ResolvableType): Codec<Any> {
        if (!beanName.isNullOrBlank()) {
            return beanFactory.getBean(beanName, Codec::class.java) as Codec<Any>
        }
        // 与数据源一致：多个候选时启动失败，而不是静默退回 Jackson
        val type = ResolvableType.forClassWithGenerics(Codec::class.java, valueType)
        val candidates = BeanCandidates.namesOf(beanFactory, type)
        check(candidates.size <= 1) {
            "Multiple Codec beans match $type: $candidates; specify @CoCache(codec = \"beanName\")."
        }
        candidates.firstOrNull()?.let { return beanFactory.getBean(it) as Codec<Any> }
        val mapper = jacksonMapper(cacheName)
        // 按解析后的类型构造：继承的类型参数（`UserStore : BaseStore<User>`）的 `type` 仍是类型变量
        return JacksonCodec(mapper, mapper.typeFactory.constructType(ResolvedTypes.of(valueType)))
    }

    /**
     * 回退到 Jackson 的缓存 [cacheName] 用的 `ObjectMapper`。多个候选而没有 `@Primary` 时指出这个缓存与候选。
     */
    private fun jacksonMapper(cacheName: String): ObjectMapper = try {
        mapper
    } catch (e: NoUniqueBeanDefinitionException) {
        throw IllegalStateException(
            "Cache[$cacheName] falls back to the Jackson codec, which needs a single ObjectMapper, but " +
                "${e.numberOfBeansFound} match: ${e.beanNamesFound}. Mark one @Primary, " +
                "or name a codec with @CoCache(codec = \"beanName\") or declare a Codec<V> bean.",
            e
        )
    }

    /**
     * 数据源：[CacheLoader] 或 [AsyncCacheLoader]（RFC 0004 §3.4），没有时为 `null`。
     */
    private fun sourceOf(beanName: String?, keyType: ResolvableType, valueType: ResolvableType): Any? {
        if (!beanName.isNullOrBlank()) {
            val bean = beanFactory.getBean(beanName)
            check(bean is CacheLoader<*, *> || bean is AsyncCacheLoader<*, *>) {
                "@CoCache(loader = \"$beanName\") must name a CacheLoader or an AsyncCacheLoader bean, but it is ${bean.javaClass.name}."
            }
            return bean
        }
        val sync = candidatesOf(CacheLoader::class.java, keyType, valueType)
        // 同时实现两者的 bean 按同步数据源使用，不算作异步候选
        val async = candidatesOf(AsyncCacheLoader::class.java, keyType, valueType).filterNot { it in sync }
        check(sync.isEmpty() || async.isEmpty()) {
            "Both CacheLoader $sync and AsyncCacheLoader $async beans match Cache<$keyType, $valueType>; " +
                "specify @CoCache(loader = \"beanName\")."
        }
        return (sync.firstOrNull() ?: async.firstOrNull())?.let { beanFactory.getBean(it) }
    }

    private fun candidatesOf(loaderType: Class<*>, keyType: ResolvableType, valueType: ResolvableType): List<String> {
        val type = ResolvableType.forClassWithGenerics(loaderType, keyType, valueType)
        val candidates = BeanCandidates.namesOf(beanFactory, type)
        check(candidates.size <= 1) {
            "Multiple ${loaderType.simpleName} beans match $type: $candidates; specify @CoCache(loader = \"beanName\")."
        }
        return candidates
    }

    /**
     * 注解写出的策略字段（字段三态）：只有设置了的属性记为声明写出，其余留给 `cocache.defaults` 与类型默认值。
     */
    private fun policyOf(type: Class<*>, cacheName: String, annotation: CoCache?): CachePolicy.Builder.() -> Unit = {
        val builder = this
        annotation?.let {
            when (it.ttl) {
                CoCache.UNSET -> Unit
                CoCache.FOREVER -> builder.ttl = null
                else -> builder.ttl = Duration.ofSeconds(it.ttl)
            }
            seconds(cacheName, "@CoCache.ttlJitter", it.ttlJitter)?.let { jitter -> builder.ttlJitter = jitter }
            seconds(cacheName, "@CoCache.absentTtl", it.absentTtl)?.let { absent -> builder.absentTtl = absent }
            seconds(cacheName, "@CoCache.localMaxAge", it.localMaxAge)?.let { maxAge -> builder.localMaxAge = maxAge }
            // 0 表示关闭提前刷新
            seconds(cacheName, "@CoCache.refreshWindow", it.refreshWindow)?.let { window ->
                builder.refreshWindow = window.takeUnless { window.isZero }
            }
        }
        type.getAnnotation(CaffeineCache::class.java)?.let { caffeine ->
            builder.local = localPolicyOf(caffeine, builder.local)
            // 设置了的 maximumSize 即使等于当前值（显式写出默认的 10000）也记为写出：整体赋值 local 只记录值有变化的字段
            if (caffeine.maximumSize != CoCache.UNSET) {
                builder.localMaximumSize = caffeine.maximumSize
            }
        }
    }

    /**
     * `@CaffeineCache` 的其余属性（不是分层字段）；`maximumSize` 经 [CachePolicy.Builder.localMaximumSize] 写出。
     */
    private fun localPolicyOf(caffeine: CaffeineCache, base: LocalPolicy): LocalPolicy {
        val expireAfterAccess = when (caffeine.expireAfterAccess) {
            CoCache.UNSET -> base.expireAfterAccess
            CoCache.FOREVER -> null
            else -> Duration.ofSeconds(caffeine.expireAfterAccess)
        }
        return base.copy(
            initialCapacity = caffeine.initialCapacity.takeIf { it != CoCache.UNSET.toInt() } ?: base.initialCapacity,
            expireAfterAccess = expireAfterAccess,
        )
    }

    /**
     * 秒 → 时长；[CoCache.UNSET] 返回 `null`（交给默认值与配置文件）。[CoCache.FOREVER] 只对 `ttl` 有意义，用在其它属性上启动失败。
     */
    private fun seconds(cacheName: String, attribute: String, value: Long): Duration? {
        return when (value) {
            CoCache.UNSET -> null
            CoCache.FOREVER -> throw IllegalArgumentException(
                "Cache[$cacheName] - $attribute = FOREVER is not supported; FOREVER is only allowed for @CoCache.ttl and @CaffeineCache.expireAfterAccess."
            )
            else -> Duration.ofSeconds(value)
        }
    }

    companion object {
        private val log = LogFactory.getLog(AnnotatedCacheFactory::class.java)

        /**
         * 驱逐检查解析延迟接口的 spec 时的占位编解码器：只用于满足 spec 非空校验，不会用于实际读写。
         */
        @Suppress("UNCHECKED_CAST")
        private val UNRESOLVED_CODEC: Codec<Any> = StringCodec as Codec<Any>

        /**
         * 缓存接口的 key 类型与 value 类型（`SetStore` 为元素类型）；没有具体类型参数、或没有恰好继承一种用户 API 类型时返回 `null`
         * （运行时创建缓存时失败并给出原因）。
         */
        internal fun keyValueTypesOf(type: Class<*>): Pair<ResolvableType, ResolvableType>? {
            val declaredType = runCatching { CacheProxies.declaredTypeOf(type) }.getOrNull() ?: return null
            return genericsOf(type, declaredType)
        }

        private fun genericsOf(type: Class<*>, cacheType: Class<*>): Pair<ResolvableType, ResolvableType>? {
            val generics = ResolvableType.forClass(type).`as`(cacheType).generics
            if (generics.size != 2 || generics.any { it.resolve() == null }) {
                return null
            }
            return generics[0] to generics[1]
        }

        /**
         * 缓存名：`@CoCache(name)`，默认接口简单类名。
         */
        fun cacheNameOf(type: Class<*>): String {
            return type.getAnnotation(CoCache::class.java)?.name?.takeIf { it.isNotBlank() } ?: type.simpleName
        }
    }
}
