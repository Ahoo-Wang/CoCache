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

package me.ahoo.cocache.spring.cache

import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheReadException
import org.apache.commons.logging.LogFactory
import org.springframework.cache.interceptor.CacheErrorHandler
import org.springframework.cache.interceptor.SimpleCacheErrorHandler
import java.util.concurrent.CompletionException
import org.springframework.cache.Cache as SpringCache

/**
 * 只对 CoCache 的缓存放行读写失败的 [CacheErrorHandler]（RFC 0005 §4.9 S18）。starter 经
 * `cocache.spring-cache.degrade-on-error=true` 启用。
 *
 * 被注解的方法本身就是数据源，CoCache 缓存是它的派生副本，可以降级（A7）：
 * - 读取失败（[CacheReadException]：不带 `sync` 的 `@Cacheable` 遇到 L1 故障）记录告警，Spring 随后按未命中执行方法。
 *   带 `sync = true` 的读取有 loader，由引擎自己降级回源，只有声明了 `readFailure = THROW` 时才以它失败：
 *   这时同样放行，方法直接执行，不受 `load-max-concurrent` 约束。两者不要同时使用。
 * - 写入失败（`@CachePut`、不带 `sync` 的 `@Cacheable` 随后的 `put`）记录告警，方法的结果照常返回，缓存保持原样，陈旧以 `ttl` 为界。
 *
 * 读取时的其它失败不是 L1 故障，交给 [delegate]：Spring 对 `sync = true` 的读取同样调用处理器，处理器不抛出就直接执行方法，
 * 而回源被拒绝（`SourceLoadRejectedException`，`load-max-concurrent`）与超时（`SourceLoadTimeoutException`，`load-timeout`）正是为了
 * 不再执行方法。放行它们，Redis 故障期间保护数据源的并发上限就不起作用，合并到同一次加载的调用方也会各自执行方法。
 *
 * 其余交给 [delegate]：其它缓存的全部失败；CoCache 缓存的失效（`evict`、`evictIfPresent`、映射为失效的 `put(key, null)`）
 * 与清空失败。失效失败不放行：`invalidate-failure: retry` 时它们不会抛出（进入重试队列），配置为 `throw` 即要求调用方看到失败。
 *
 * 识别 CoCache 的缓存按 `nativeCache` 是 CoCache 的 [Cache]，因此同样识别包装了 [CoCacheSpringCache] 的装饰器。
 * 总是按 WARN 级别记录（L1 故障期间每次调用一条），默认不带堆栈，开启 DEBUG 级别时附加堆栈；不记录 key。
 */
class DegradingCacheErrorHandler @JvmOverloads constructor(
    val delegate: CacheErrorHandler = SimpleCacheErrorHandler(),
) : CacheErrorHandler {

    override fun handleCacheGetError(exception: RuntimeException, cache: SpringCache, key: Any) {
        if (!isReadFailureOf(cache, exception)) {
            delegate.handleCacheGetError(exception, cache, key)
            return
        }
        degrade(exception, cache, "read failed; treated as a miss, so the method runs")
    }

    override fun handleCachePutError(exception: RuntimeException, cache: SpringCache, key: Any, value: Any?) {
        if (value == null || !isCoCache(cache)) {
            delegate.handleCachePutError(exception, cache, key, value)
            return
        }
        degrade(exception, cache, "write failed; the value is not cached")
    }

    override fun handleCacheEvictError(exception: RuntimeException, cache: SpringCache, key: Any) {
        delegate.handleCacheEvictError(exception, cache, key)
    }

    override fun handleCacheClearError(exception: RuntimeException, cache: SpringCache) {
        delegate.handleCacheClearError(exception, cache)
    }

    private fun isCoCache(cache: SpringCache): Boolean = cache.nativeCache is Cache<*, *>

    /**
     * [cache] 是 CoCache 的缓存，而失败是它自己的 L1 读取没有答案（[CacheReadException]）；异步读取（`retrieve`）的失败可能由依赖阶段包装为
     * [CompletionException]。被注解的方法读取另一个缓存失败时，这个异常也会从 `sync = true` 的异步读取传到这里，按缓存名区分：
     * 那是方法自己的失败，放行会让合并到同一次加载的每个调用方各自再执行一次方法。
     */
    private fun isReadFailureOf(cache: SpringCache, exception: RuntimeException): Boolean {
        val cocache = cache.nativeCache as? Cache<*, *> ?: return false
        val failure = if (exception is CompletionException) exception.cause else exception
        return failure is CacheReadException && failure.cacheName == cocache.name
    }

    private fun degrade(exception: RuntimeException, cache: SpringCache, outcome: String) {
        val message = "Cache[${cache.name}]: $outcome"
        if (log.isDebugEnabled) {
            log.warn("$message.", exception)
        } else {
            log.warn("$message: $exception")
        }
    }

    private companion object {
        private val log = LogFactory.getLog(DegradingCacheErrorHandler::class.java)
    }
}
