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
import me.ahoo.cocache.spring.cache.CoCacheSpringCache
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.cache.interceptor.SimpleCacheErrorHandler
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import org.springframework.cache.Cache as SpringCache

/**
 * 缺陷复现：两个事务管理器嵌套时，推迟的写入中有一个不能无损编码的 key（未配对的 UTF-16 代理项）。推迟时不检查 key，改为失效它时才被拒绝：
 * 这个失败只属于它自己（交给错误处理器），不能中断其余 key 的失效，也不能抛给已经提交的内层事务的调用方。
 */
class TransactionNestingInvalidKeyTest {
    private val orders = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val audit = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val ordersTx = TransactionTemplate(orders)
    private val auditTx = TransactionTemplate(audit)
    private val nestedOrders = TransactionTemplate(orders).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
    }
    private val runtime = CacheRuntime.builder()
        .backend(InMemoryBackend())
        .fillObserver(TransactionalFillObserver())
        .build()
    private val users: Cache<String, String> = runtime.create(
        cacheSpec("user") {
            codec = StringCodec
            loader = CacheLoader { orders.read(it) }
        }
    )
    private val failedKeys = CopyOnWriteArrayList<Any>()

    @Suppress("UNCHECKED_CAST")
    private val target = CoCacheSpringCache(users as Cache<Any, Any>, null, Runnable::run)
    private val springUsers = TransactionAwareSpringCache(target) {
        object : SimpleCacheErrorHandler() {
            override fun handleCacheEvictError(exception: RuntimeException, cache: SpringCache, key: Any) {
                failedKeys.add(key)
            }
        }
    }

    @AfterEach
    fun destroy() {
        runtime.close()
        OpenTransactions.currentManager().assert().isNull()
    }

    private fun othersRead(key: String): String? = CompletableFuture.supplyAsync { users[key] }.join()

    private fun commit(key: String, value: String) = ordersTx.executeWithoutResult { orders.write(key, value) }

    @Test
    fun theOtherPutsOfACommittedInnerAreStillInvalidated() {
        commit("k", "old")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            auditTx.executeWithoutResult {
                springUsers.put(INVALID, "x")
                springUsers.put("k", "new")
            }
            othersRead("k").assert().isEqualTo("old")
        }
        othersRead("k").assert().isEqualTo("new")
        failedKeys.assert().containsExactly(INVALID)
    }

    @Test
    fun theOtherPutsOfARolledBackInnerAreStillInvalidated() {
        commit("k", "old")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            auditTx.executeWithoutResult { status ->
                springUsers.put(INVALID, "x")
                springUsers.put("k", "new")
                status.setRollbackOnly()
            }
            othersRead("k").assert().isEqualTo("old")
        }
        othersRead("k").assert().isEqualTo("new")
    }

    /**
     * 同一个非法的 key 移交两次：第一次被拒绝时不能留下登记，否则第二次不再检查，外层结束时整批失效随它失败。
     */
    @Test
    fun anInvalidKeyHandedOverTwiceDoesNotFailTheWholeBatch() {
        commit("k", "old")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            repeat(2) { auditTx.executeWithoutResult { springUsers.put(INVALID, "x") } }
            auditTx.executeWithoutResult { springUsers.put("k", "new") }
            othersRead("k").assert().isEqualTo("old")
        }
        othersRead("k").assert().isEqualTo("new")
        failedKeys.assert().containsExactly(INVALID, INVALID)
    }

    /**
     * 回滚到 savepoint 时抛出会让 Spring 跳过数据库的回滚。
     */
    @Test
    fun aSavepointRollbackStillRollsBackTheDatabase() {
        commit("k", "committed")
        ordersTx.executeWithoutResult {
            nestedOrders.executeWithoutResult { status ->
                orders.write("k", "draft")
                springUsers.put(INVALID, "x")
                springUsers.put("k", "draft")
                status.setRollbackOnly()
            }
            orders.read("k").assert().isEqualTo("committed")
        }
        othersRead("k").assert().isEqualTo("committed")
    }

    private companion object {
        const val INVALID = "bad\uD800"
    }
}
