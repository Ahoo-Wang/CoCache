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

package me.ahoo.cocache.spring.tx

import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.DefaultPolicies
import me.ahoo.cocache.core.policy.InvalidateFailureMode
import me.ahoo.cocache.spring.cache.CoCacheSpringCacheManager
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedClass
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.cache.interceptor.SimpleCacheErrorHandler
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.cache.Cache as SpringCache

/**
 * 提交结果未知时，经 [TransactionAwareSpringCache] 推迟的写入改为失效它的 key，`clear` 照常执行。提交报错之后 Spring 报告的不一定是
 * `STATUS_UNKNOWN`，也可能是 `STATUS_ROLLED_BACK`（[Reported]），两者的结果必须相同。
 *
 * 只有一个事务管理器，没有 [TransactionNestingListener]；是否尝试过提交的判断见 [CommitAttemptTest]，嵌套的情形见
 * [TransactionNestingTest]，随机的见 [TransactionNestingModelTest]。
 */
@ParameterizedClass
@EnumSource
class UnknownCommitOutcomeTest(private val reported: Reported) {
    /**
     * 提交失败时抛出的异常，与 Spring 因此报告的状态。
     */
    enum class Reported(val status: Int, val commitFailure: (String) -> RuntimeException) {
        UNKNOWN(TransactionSynchronization.STATUS_UNKNOWN, ::TransactionSystemException),

        /**
         * `JdbcTransactionManager`（随后的回滚成功时）与 `JpaTransactionManager`（配合 Hibernate 时总是）这样报告，即使数据库已经提交。
         */
        ROLLED_BACK(TransactionSynchronization.STATUS_ROLLED_BACK, ::DataAccessResourceFailureException),
    }

    private val transactions = InMemoryTransactionManager().apply { commitFailure = reported.commitFailure }
    private val tx = TransactionTemplate(transactions)
    private val memory = InMemoryBackend()
    private val backend = HookedBackend(memory)
    private val runtime = CacheRuntime.builder().backend(backend).build()
    private val user: Cache<String, String> = runtime.create(
        cacheSpec("user") {
            codec = StringCodec
            externallySourced()
        }
    )
    private val failedEvictions = CopyOnWriteArrayList<Any>()
    private val errors = object : SimpleCacheErrorHandler() {
        override fun handleCacheEvictError(exception: RuntimeException, cache: SpringCache, key: Any) {
            failedEvictions += key
        }
    }
    private val cache: SpringCache = requireNotNull(
        TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime)) { errors }.getCache("user")
    )

    @AfterEach
    fun destroy() {
        runtime.close()
        memory.close()
    }

    /**
     * 缺陷复现：数据库已经提交、提交调用却报错时，推迟的 `@CachePut` 被丢弃，也没有失效它的 key，
     * 缓存一直返回提交之前的值，直到 `ttl`。
     */
    @Test
    fun aDeferredPutInvalidatesItsKeyWhenTheCommitOutcomeIsUnknown() {
        tx.executeWithoutResult { transactions.write("a", "old") }
        readThrough("a").assert().isEqualTo("old")
        transactions.failAfterCommit = true
        completeWithUnknownOutcome {
            transactions.write("a", "new")
            cache.put("a", "new")
        }
        readThrough("a").assert().isEqualTo("new")
        failedEvictions.assert().isEmpty()
    }

    /**
     * 结果未知、数据库其实没有提交：推迟的写入同样不执行，否则缓存中留下从未提交的值。
     */
    @Test
    fun aDeferredPutIsNotWrittenWhenTheCommitOutcomeIsUnknown() {
        tx.executeWithoutResult { transactions.write("a", "old") }
        readThrough("a").assert().isEqualTo("old")
        transactions.failCommit = true
        completeWithUnknownOutcome {
            transactions.write("a", "draft")
            cache.put("a", "draft")
        }
        cache.get("a").assert().isNull()
        readThrough("a").assert().isEqualTo("old")
    }

    /**
     * 结果未知时推迟的 `clear` 照常执行：它只清空本节点的本地副本，没有值可以写错。
     */
    @Test
    fun aDeferredClearRunsWhenTheCommitOutcomeIsUnknown() {
        user.put("a", "1")
        user["a"].assert().isEqualTo("1")
        val admin = requireNotNull(runtime.admin("user"))
        admin.localSize.assert().isEqualTo(1)
        transactions.failAfterCommit = true
        completeWithUnknownOutcome { cache.clear() }
        admin.localSize.assert().isEqualTo(0)
        user["a"].assert().isEqualTo("1")
    }

    /**
     * 结果未知时推迟的写入与登记的失效合并为一次失效：同一 key 写入多次、写入被之后的失效取代时，都只失效一次。
     */
    @Test
    fun deferredPutsAndEvictionsAreInvalidatedOnceWhenTheCommitOutcomeIsUnknown() {
        val invalidated = CopyOnWriteArrayList<List<String>>()
        backend.beforeInvalidate = { keys -> invalidated += keys.map { it.substringAfterLast(':') } }
        transactions.failAfterCommit = true
        completeWithUnknownOutcome {
            cache.put("a", "1")
            cache.evict("a")
            cache.put("b", "1")
            cache.put("b", "2")
            cache.evict("c")
        }
        invalidated.assert().containsExactly(listOf("a", "c", "b"))
    }

    /**
     * 结果未知时，推迟的写入改成的失效失败同样交给 `CacheErrorHandler`，不掩盖提交的异常；处理器补偿的写入立即执行，不再被失效。
     */
    @Test
    fun aFailedInvalidationOfADeferredPutGoesToTheErrorHandlerWhenTheCommitOutcomeIsUnknown() {
        val strict: Cache<String, String> = runtime.create(
            cacheSpec("strict") {
                codec = StringCodec
                externallySourced()
                policy = DefaultPolicies.CACHE.toBuilder().invalidateFailure(InvalidateFailureMode.THROW).build()
            }
        )
        val failures = ArrayList<Any>()
        val compensating = object : SimpleCacheErrorHandler() {
            override fun handleCacheEvictError(exception: RuntimeException, cache: SpringCache, key: Any) {
                failures += key
                cache.put(key, "compensated")
            }
        }
        val decorated = requireNotNull(
            TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime)) { compensating }.getCache("strict")
        )
        backend.beforeInvalidate = { throw IllegalStateException("invalidation failed") }
        transactions.failAfterCommit = true
        completeWithUnknownOutcome { decorated.put("k", "deferred") }
        failures.assert().containsExactly("k")
        strict["k"].assert().isEqualTo("compensated")
    }

    /**
     * 结果未知时，一个推迟的写入的 key 不能登记失效（含未配对的 UTF-16 代理），只影响它自己：失败交给 `CacheErrorHandler`，
     * 其余的失效与 `clear` 照常执行。
     */
    @Test
    fun anInvalidKeyDoesNotAffectTheOthersWhenTheCommitOutcomeIsUnknown() {
        val keys = listOf("evicted", "put", "cleared")
        keys.forEach { key ->
            tx.executeWithoutResult { transactions.write(key, "old") }
            readThrough(key).assert().isEqualTo("old")
        }
        transactions.failAfterCommit = true
        completeWithUnknownOutcome {
            transactions.write("evicted", "new")
            cache.evict("evicted")
            cache.put("bad\uD800", "x")
            transactions.write("put", "new")
            cache.put("put", "new")
            cache.clear()
        }
        requireNotNull(runtime.admin("user")).localSize.assert().isEqualTo(0)
        readThrough("evicted").assert().isEqualTo("new")
        readThrough("put").assert().isEqualTo("new")
        failedEvictions.assert().containsExactly("bad\uD800")
    }

    /**
     * 经引擎的 `get(key, loader)` 读穿透（`@Cacheable(sync = true)` 的路径）。
     */
    private fun readThrough(key: String): String? = user.get(key, CacheLoader { transactions.read(it) })

    /**
     * 执行一个提交失败的事务，并确认 Spring 报告的是 [reported]。
     */
    private fun completeWithUnknownOutcome(block: () -> Unit) {
        val statuses = ArrayList<Int>()
        assertThrownBy<RuntimeException> {
            tx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                    override fun afterCompletion(status: Int) {
                        statuses += status
                    }
                })
                block()
            }
        }
        statuses.assert().containsExactly(reported.status)
    }
}
