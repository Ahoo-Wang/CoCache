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
import me.ahoo.cocache.core.KeyInspection
import me.ahoo.cocache.core.cacheSpec
import me.ahoo.cocache.core.codec.StringCodec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.spring.cache.CoCacheSpringCacheManager
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CompletableFuture

/**
 * 两个事务管理器嵌套时，外层自己的 savepoint 在内层中回滚、本地清空随内层丢弃、外层的同步丢失，以及同一个事务管理器有两个 bean
 * （[TransactionNestingTest] 的补充，场景来自审查）。
 */
class TransactionNestingRollbackTest {
    private val orders = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val audit = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val ordersTx = TransactionTemplate(orders)
    private val auditTx = TransactionTemplate(audit)
    private val readOnlyAudit = TransactionTemplate(audit).apply { isReadOnly = true }
    private val nestedOrders = TransactionTemplate(orders).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
    }
    private val runtime = CacheRuntime.builder()
        .backend(InMemoryBackend())
        .fillObserver(TransactionalFillObserver())
        .build()
    private val admin by lazy { requireNotNull(runtime.admin("user")) }
    private val users: Cache<String, String> = runtime.create(
        cacheSpec("user") {
            codec = StringCodec
            loader = CacheLoader { orders.read(it) }
        }
    )
    private val springUsers = requireNotNull(
        TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime)).getCache("user")
    )

    @AfterEach
    fun destroy() {
        runtime.close()
        OpenTransactions.currentManager().assert().isNull()
    }

    private fun othersRead(key: String): String? = CompletableFuture.supplyAsync { users[key] }.join()

    private fun commit(key: String, value: String) = ordersTx.executeWithoutResult { orders.write(key, value) }

    /**
     * 在内层中以外层的事务管理器开始 `NESTED` 并回滚：Spring 只回调内层的同步，外层的同步挂起着，填充却记在外层。
     * 内层分别是只读事务与不使用事务同步的事务管理器。
     */
    @Test
    fun aSavepointOfTheOuterRolledBackInsideTheInnerInvalidatesItsFills() {
        val never = InMemoryTransactionManager().apply {
            transactionSynchronization = AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER
            addListener(TransactionNestingListener(this))
        }
        listOf(readOnlyAudit, TransactionTemplate(never)).forEachIndexed { index, inner ->
            val key = "k$index"
            commit(key, "committed")
            ordersTx.executeWithoutResult {
                inner.executeWithoutResult {
                    nestedOrders.executeWithoutResult { status ->
                        orders.write(key, "draft")
                        users[key].assert().isEqualTo("draft")
                        status.setRollbackOnly()
                    }
                }
            }
            othersRead(key).assert().isEqualTo("committed")
        }
    }

    /**
     * 外层的编程式 savepoint 在内层（写事务与只读事务）中回滚：外层在它之后的填充与推迟的写入都不算数。
     */
    @Test
    fun aProgrammaticSavepointOfTheOuterRolledBackInsideTheInner() {
        listOf(auditTx, readOnlyAudit).forEachIndexed { index, inner ->
            val filled = "filled$index"
            val put = "put$index"
            commit(filled, "committed")
            commit(put, "committed")
            ordersTx.executeWithoutResult { outer ->
                val savepoint = outer.createSavepoint()
                orders.write(filled, "draft")
                orders.write(put, "draft")
                users[filled].assert().isEqualTo("draft")
                springUsers.put(put, "draft")
                inner.executeWithoutResult { outer.rollbackToSavepoint(savepoint) }
            }
            othersRead(filled).assert().isEqualTo("committed")
            othersRead(put).assert().isEqualTo("committed")
        }
    }

    /**
     * 外层在 savepoint 之前推迟的写入，不受内层自己的 savepoint 回滚影响。
     */
    @Test
    fun aSavepointOfTheInnerKeepsTheEarlierPutOfTheOuter() {
        val nestedAudit = TransactionTemplate(audit).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
        }
        ordersTx.executeWithoutResult {
            springUsers.put("k", "kept")
            auditTx.executeWithoutResult { nestedAudit.executeWithoutResult { status -> status.setRollbackOnly() } }
        }
        othersRead("k").assert().isEqualTo("kept")
    }

    /**
     * 内层的 `clear` 随内层回滚而丢弃，或在内层的 `afterCompletion` 中执行：外层提交之后照样清空一次，其间读到的旧副本不留下。
     */
    @Test
    fun aClearOfTheInnerRunsAfterTheOuterEvenWhenTheInnerRollsBack() {
        val clears: List<() -> Unit> = listOf(
            {
                auditTx.executeWithoutResult { status ->
                    springUsers.clear()
                    status.setRollbackOnly()
                }
            },
            {
                auditTx.executeWithoutResult {
                    TransactionSynchronizationManager.registerSynchronization(
                        object : TransactionSynchronization {
                            override fun afterCompletion(status: Int) = springUsers.clear()
                        }
                    )
                }
            },
        )
        commit("k", "row")
        clears.forEach { clear ->
            ordersTx.executeWithoutResult {
                clear()
                othersRead("k").assert().isEqualTo("row")
                admin.inspect("k").local.assert().isNotNull()
            }
            admin.inspect("k").local.assert().isNull()
        }
    }

    /**
     * 只读内层中登记失效的 key，在内层中随后的读取是私有的：不把外层未提交的值写进共享层。
     */
    @Test
    fun aKeyEvictedInAReadOnlyInnerLoadsPrivately() {
        commit("k", "committed")
        ordersTx.executeWithoutResult {
            orders.write("k", "draft")
            readOnlyAudit.executeWithoutResult {
                springUsers.evict("k")
                users["k"].assert().isEqualTo("draft")
                othersRead("k").assert().isEqualTo("committed")
            }
        }
        othersRead("k").assert().isEqualTo("draft")
    }

    /**
     * 恢复外层时抛出异常，Spring 不再注册外层的同步，外层随后回滚时没有人回调它：由监听器补上，内层移交的填充与外层推迟的写入照样失效，
     * 推迟的 `clear` 照常执行（清空所有 key 的本地副本）。
     */
    @Test
    fun theOuterIsCompletedEvenWhenItsSynchronizationIsLost() {
        commit("filled", "committed")
        commit("put", "committed")
        commit("cleared", "committed")
        othersRead("put")
        othersRead("cleared")
        runCatching {
            ordersTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun getOrder(): Int = 0

                        override fun resume(): Unit = error("cannot resume")
                    }
                )
                orders.write("filled", "draft")
                springUsers.put("put", "draft")
                springUsers.clear()
                auditTx.executeWithoutResult { users["filled"].assert().isEqualTo("draft") }
            }
        }.exceptionOrNull()?.message.assert().isEqualTo("cannot resume")
        admin.inspect("put").remote.state.assert().isEqualTo(KeyInspection.RemoteState.MISS)
        admin.inspect("cleared").local.assert().isNull()
        othersRead("filled").assert().isEqualTo("committed")
        othersRead("put").assert().isEqualTo("committed")
    }

    /**
     * 缺陷复现：同一个事务管理器以两个 bean 暴露（委托的包装、作用域代理）时，两个监听器登记在同一个对象上。它的事务只记录一次，
     * 不把自己当作另一个事务管理器的外层：没有嵌套的 `@CachePut` 照常写入。
     */
    @Test
    fun aManagerExposedTwiceIsNotItsOwnOuter() {
        val manager = InMemoryTransactionManager()
        val wrapper = object : PlatformTransactionManager by manager {}
        manager.addListener(TransactionNestingListener(manager))
        manager.addListener(TransactionNestingListener(wrapper))
        TransactionTemplate(manager).executeWithoutResult { springUsers.put("k", "put") }
        admin.inspect("k").remote.state.assert().isEqualTo(KeyInspection.RemoteState.VALUE)
    }
}
