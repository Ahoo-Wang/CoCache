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
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CompletableFuture

/**
 * 两个事务管理器嵌套（[TransactionNestingListener]）：[orders] 的写事务中开始 [audit] 的事务时，Spring 只挂起 [orders] 的事务同步，
 * 它的连接仍然绑定，loader 读得到它未提交的数据。内层登记的失效、填充与推迟的写入都要等到外层结束。随机的嵌套见 [TransactionNestingModelTest]。
 */
class TransactionNestingTest {
    private val orders = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val audit = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val ordersTx = TransactionTemplate(orders)
    private val auditTx = TransactionTemplate(audit)
    private val invalidator = TransactionalInvalidator()
    private var fillInTransaction = FillInTransaction.REGISTERED_KEYS
    private val runtime = CacheRuntime.builder().backend(InMemoryBackend())
        .fillObserver(TransactionalFillObserver({ true }, { fillInTransaction })).build()
    private val users: Cache<String, String> = runtime.create(
        cacheSpec("user") {
            codec = StringCodec
            loader = CacheLoader { orders.read(it) }
        }
    )
    private val entries: Cache<String, String> = runtime.create(
        cacheSpec("entry") {
            codec = StringCodec
            loader = CacheLoader { audit.read(it) }
        }
    )
    private val springCaches = TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime))
    private val springUsers = requireNotNull(springCaches.getCache("user"))
    private val springEntries = requireNotNull(springCaches.getCache("entry"))

    @AfterEach
    fun destroy() {
        runtime.close()
        TransactionSynchronizationManager.isSynchronizationActive().assert().isFalse()
        OpenTransactions.currentManager().assert().isNull()
    }

    /**
     * 别的线程此刻读到的值：看不到未提交的数据，未命中时把它读到的写入共享层。
     */
    private fun othersRead(key: String): String? = CompletableFuture.supplyAsync { users[key] }.join()

    private fun remoteState(key: String): KeyInspection.RemoteState =
        requireNotNull(runtime.admin("user")).inspect(key).remote.state

    private fun requiresNew(manager: AbstractPlatformTransactionManager) = TransactionTemplate(manager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    private fun commit(key: String, value: String) = ordersTx.executeWithoutResult { orders.write(key, value) }

    /**
     * 缺陷复现：外层没有用过 CoCache，内层事务中的读穿透把外层未提交的行写进 L1；内层提交、外层回滚之后它留到 `ttl`。
     */
    @Test
    fun aFillInTheInnerTransactionIsInvalidatedWhenTheOuterRollsBack() {
        commit("k", "committed")
        ordersTx.executeWithoutResult { status ->
            orders.write("k", "draft")
            auditTx.executeWithoutResult { users["k"].assert().isEqualTo("draft") }
            status.setRollbackOnly()
        }
        othersRead("k").assert().isEqualTo("committed")
    }

    /**
     * 缺陷复现：内层登记的失效随内层提交执行，早于外层的提交；其间并发的读取把旧值写回，外层提交之后没有失效。
     */
    @Test
    fun anInvalidationInTheInnerTransactionRunsAgainAfterTheOuterCommits() {
        commit("k", "old")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            auditTx.executeWithoutResult { invalidator.invalidate(users, "k") }
            othersRead("k").assert().isEqualTo("old")
        }
        othersRead("k").assert().isEqualTo("new")
    }

    /**
     * 只读的内层事务同样读得到外层未提交的数据：回滚时失效，`private` 时不进入共享层。
     */
    @Test
    fun aReadOnlyInnerTransactionIsGatedByTheOuter() {
        val readOnlyAudit = TransactionTemplate(audit).apply { isReadOnly = true }
        commit("k", "committed")
        ordersTx.executeWithoutResult { status ->
            orders.write("k", "draft")
            readOnlyAudit.executeWithoutResult { users["k"].assert().isEqualTo("draft") }
            status.setRollbackOnly()
        }
        othersRead("k").assert().isEqualTo("committed")

        users.invalidate("k")
        fillInTransaction = FillInTransaction.PRIVATE
        ordersTx.executeWithoutResult {
            orders.write("k", "draft-2")
            readOnlyAudit.executeWithoutResult { users["k"].assert().isEqualTo("draft-2") }
            othersRead("k").assert().isEqualTo("committed")
        }
    }

    /**
     * 外层登记失效的 key 在内层中同样私有回源（`registered-keys`）；内层登记的 key 在内层结束之后的外层中也是。
     */
    @Test
    fun keysRegisteredInEitherTransactionAreGatedInTheOther() {
        commit("outer", "old")
        commit("inner", "old")
        ordersTx.executeWithoutResult {
            orders.write("outer", "draft")
            orders.write("inner", "draft")
            invalidator.invalidate(users, "outer")
            auditTx.executeWithoutResult {
                users["outer"].assert().isEqualTo("draft")
                invalidator.invalidate(users, "inner")
            }
            users["inner"].assert().isEqualTo("draft")
            othersRead("outer").assert().isEqualTo("old")
            othersRead("inner").assert().isEqualTo("old")
        }
        othersRead("outer").assert().isEqualTo("draft")
        othersRead("inner").assert().isEqualTo("draft")
    }

    /**
     * 内层推迟的写入（`@CachePut`）不执行，改为失效它的 key：内层提交时一次，外层结束之后再一次，无论外层提交还是回滚。
     */
    @Test
    fun aDeferredPutOfTheInnerTransactionBecomesAnInvalidation() {
        commit("k", "old")
        othersRead("k").assert().isEqualTo("old")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            auditTx.executeWithoutResult { springUsers.put("k", "new") }
            remoteState("k").assert().isEqualTo(KeyInspection.RemoteState.MISS)
            othersRead("k").assert().isEqualTo("old")
        }
        othersRead("k").assert().isEqualTo("new")

        ordersTx.executeWithoutResult { status ->
            orders.write("k", "draft")
            auditTx.executeWithoutResult { springUsers.put("k", "draft") }
            status.setRollbackOnly()
        }
        othersRead("k").assert().isEqualTo("new")
    }

    /**
     * 缺陷复现（[TransactionNestingModelTest] 发现）：写入随内层回滚、或随内层回滚到 savepoint 而丢弃，它对应的行却写在外层中、随外层提交。
     * 外层提交之后失效它的 key，否则缓存留下旧值。
     */
    @Test
    fun aPutDiscardedWithTheInnerStillInvalidatesAfterTheOuterCommits() {
        val nested = TransactionTemplate(audit).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
        }
        val discards: List<(() -> Unit) -> Unit> = listOf(
            { put -> auditTx.executeWithoutResult { status -> put().also { status.setRollbackOnly() } } },
            { put ->
                auditTx.executeWithoutResult {
                    nested.executeWithoutResult { status -> put().also { status.setRollbackOnly() } }
                }
            },
        )
        discards.forEachIndexed { index, discard ->
            val key = "k$index"
            commit(key, "old")
            othersRead(key).assert().isEqualTo("old")
            ordersTx.executeWithoutResult {
                discard {
                    orders.write(key, "new")
                    springUsers.put(key, "new")
                }
            }
            othersRead(key).assert().isEqualTo("new")
        }
    }

    /**
     * 缺陷复现：内层的写入推迟到外层提交之后再执行，会覆盖其间别的事务已经提交的更新的值，或抵消它的失效。
     */
    @Test
    fun aPutOfTheInnerTransactionNeverOverwritesANewerCommit() {
        val requiresNew = requiresNew(orders)
        fun update(value: String, refresh: (String) -> Unit) = auditTx.executeWithoutResult {
            audit.write("k", value)
            refresh(value)
        }
        val put = { value: String -> springEntries.put("k", value) }
        val newer: List<() -> Unit> = listOf(
            { CompletableFuture.runAsync { update("newer", put) }.join() },
            { CompletableFuture.runAsync { update("newer") { invalidator.invalidate(entries, "k") } }.join() },
            { requiresNew.executeWithoutResult { update("newer", put) } },
        )
        newer.forEach { commitNewer ->
            ordersTx.executeWithoutResult {
                update("older", put)
                commitNewer()
            }
            CompletableFuture.supplyAsync { entries["k"] }.join().assert().isEqualTo("newer")
        }
    }

    /**
     * 内层的写入与失效混合、外层之后又登记失效：结束之后都是已提交的数据。
     */
    @Test
    fun putsAndInvalidationsOfBothTransactionsEndWithTheCommittedRow() {
        commit("later", "row")
        commit("within", "row")
        ordersTx.executeWithoutResult {
            auditTx.executeWithoutResult {
                springUsers.put("later", "put")
                springUsers.put("within", "put")
                springUsers.evict("within")
            }
            springUsers.evict("later")
        }
        othersRead("later").assert().isEqualTo("row")
        othersRead("within").assert().isEqualTo("row")
    }

    /**
     * 同一个事务管理器的 `REQUIRES_NEW` 连同资源挂起外层：内层看不到外层未提交的数据，写入随内层提交，不等外层。
     */
    @Test
    fun requiresNewOfTheSameManagerIsNotHandedOver() {
        ordersTx.executeWithoutResult { status ->
            orders.write("k", "outer")
            requiresNew(orders).executeWithoutResult {
                orders.write("k", "inner")
                springUsers.put("k", "inner")
            }
            othersRead("k").assert().isEqualTo("inner")
            status.setRollbackOnly()
        }
        othersRead("k").assert().isEqualTo("inner")
    }

    /**
     * 三层：最内层是最外层的管理器的 `REQUIRES_NEW`，移交给中间那一层，再逐层移交；中间层与最内层属于同一个管理器时跳过它。
     */
    @Test
    fun handsOverToTheNearestVisibleTransaction() {
        commit("a", "old")
        ordersTx.executeWithoutResult {
            orders.write("a", "new")
            auditTx.executeWithoutResult {
                requiresNew(orders).executeWithoutResult { invalidator.invalidate(users, "a") }
                othersRead("a").assert().isEqualTo("old")
            }
            // 中间那一层结束时又失效了一次
            remoteState("a").assert().isEqualTo(KeyInspection.RemoteState.MISS)
            othersRead("a").assert().isEqualTo("old")
        }
        othersRead("a").assert().isEqualTo("new")

        commit("b", "committed")
        ordersTx.executeWithoutResult { status ->
            orders.write("b", "draft")
            auditTx.executeWithoutResult {
                requiresNew(audit).executeWithoutResult { users["b"].assert().isEqualTo("draft") }
            }
            status.setRollbackOnly()
        }
        othersRead("b").assert().isEqualTo("committed")
    }

    /**
     * 内层没有自己的写事务同步，其中又开始并结束过最外层的管理器的 `REQUIRES_NEW`：之后仍找得到最外层。内层分别是只读事务、
     * 不使用事务同步的管理器（Kafka、JMS 的默认值），以及内层之内的 `NOT_SUPPORTED`。
     */
    @Test
    fun theOuterStaysVisibleAfterADeeperTransactionEnds() {
        val never = InMemoryTransactionManager().apply {
            transactionSynchronization = AbstractPlatformTransactionManager.SYNCHRONIZATION_NEVER
            addListener(TransactionNestingListener(this))
        }
        val notSupported = TransactionTemplate(audit).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED
        }
        val inners: List<(() -> Unit) -> Unit> = listOf(
            { block -> TransactionTemplate(audit).apply { isReadOnly = true }.executeWithoutResult { block() } },
            { block -> TransactionTemplate(never).executeWithoutResult { block() } },
            { block -> auditTx.executeWithoutResult { notSupported.executeWithoutResult { block() } } },
        )
        inners.forEachIndexed { index, inner ->
            val key = "k$index"
            commit(key, "old")
            ordersTx.executeWithoutResult {
                orders.write(key, "new")
                inner {
                    requiresNew(orders).executeWithoutResult { }
                    invalidator.invalidate(users, key)
                }
                othersRead(key).assert().isEqualTo("old")
            }
            othersRead(key).assert().isEqualTo("new")

            users.invalidate(key)
            ordersTx.executeWithoutResult { status ->
                orders.write(key, "draft")
                inner {
                    requiresNew(orders).executeWithoutResult { }
                    users[key].assert().isEqualTo("draft")
                }
                status.setRollbackOnly()
            }
            othersRead(key).assert().isEqualTo("new")
        }
    }

    /**
     * 缺陷复现（[TransactionNestingModelTest] 发现）：在当前写事务中回滚另一个事务管理器的 savepoint，丢弃了其间推迟的写入，
     * 写入对应的行却没有回滚。事务结束时失效它的 key。
     */
    @Test
    fun aPutDiscardedByASavepointOfTheOtherManagerStillInvalidates() {
        val readOnlyOrders = TransactionTemplate(orders).apply { isReadOnly = true }
        val nested = TransactionTemplate(orders).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
        }
        auditTx.executeWithoutResult { audit.write("k", "old") }
        entries["k"].assert().isEqualTo("old")
        readOnlyOrders.executeWithoutResult {
            auditTx.executeWithoutResult {
                nested.executeWithoutResult { status ->
                    audit.write("k", "new")
                    springEntries.put("k", "new")
                    status.setRollbackOnly()
                }
            }
        }
        CompletableFuture.supplyAsync { entries["k"] }.join().assert().isEqualTo("new")
    }

    /**
     * 缺陷复现（[TransactionNestingModelTest] 发现）：另一个事务管理器的 `NOT_SUPPORTED` 只挂起它自己的事务，其中的失效仍取代当前写事务
     * 更早推迟的写入。
     */
    @Test
    fun anInvalidationUnderNotSupportedSupersedesTheEarlierPut() {
        val readOnlyOrders = TransactionTemplate(orders).apply { isReadOnly = true }
        val notSupported = TransactionTemplate(orders).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED
        }
        readOnlyOrders.executeWithoutResult {
            auditTx.executeWithoutResult {
                audit.write("k", "first")
                springEntries.put("k", "first")
                notSupported.executeWithoutResult {
                    audit.write("k", "second")
                    invalidator.invalidate(entries, "k")
                }
            }
        }
        CompletableFuture.supplyAsync { entries["k"] }.join().assert().isEqualTo("second")
    }

    /**
     * 内层的 `afterCommit` 与 `afterCompletion` 中的读取：内层的登记已经执行，记入外层，外层回滚时失效。
     */
    @Test
    fun loadsInTheCallbacksOfTheInnerTransactionAreRecordedInTheOuter() {
        listOf("commit", "completion").forEach { commit(it, "committed") }
        ordersTx.executeWithoutResult { status ->
            orders.write("commit", "draft")
            orders.write("completion", "draft")
            auditTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() {
                            users["commit"].assert().isEqualTo("draft")
                        }

                        override fun afterCompletion(status: Int) {
                            users["completion"].assert().isEqualTo("draft")
                        }
                    }
                )
            }
            status.setRollbackOnly()
        }
        othersRead("commit").assert().isEqualTo("committed")
        othersRead("completion").assert().isEqualTo("committed")
    }

    /**
     * 缺陷复现：恢复外层时抛出异常，Spring 不再恢复它的同步。这个线程上之后的事务不受影响：推迟的写入照常执行，不移交给已经结束的外层。
     */
    @Test
    fun aFailureWhileResumingDoesNotAffectLaterTransactionsOfTheThread() {
        runCatching {
            ordersTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun getOrder(): Int = 0

                        override fun resume(): Unit = error("cannot resume")
                    }
                )
                auditTx.executeWithoutResult { }
            }
        }.exceptionOrNull()?.message.assert().contains("cannot resume")
        OpenTransactions.currentManager().assert().isNull()
        auditTx.executeWithoutResult { springUsers.put("k", "later") }
        othersRead("k").assert().isEqualTo("later")
    }

    /**
     * 内层中以外层的管理器开始 `NESTED`（savepoint）：不改变当前登记所属的管理器，照常移交。
     */
    @Test
    fun aSavepointOfTheOuterInsideTheInnerKeepsTheHandOver() {
        val nested = TransactionTemplate(orders).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
        }
        commit("k", "committed")
        ordersTx.executeWithoutResult { status ->
            auditTx.executeWithoutResult {
                nested.executeWithoutResult { orders.write("k", "draft") }
                users["k"].assert().isEqualTo("draft")
            }
            status.setRollbackOnly()
        }
        othersRead("k").assert().isEqualTo("committed")
    }

    /**
     * 内层自己的 `afterCommit` 与 `afterCompletion` 中（后者 Spring 已清除同步）的失效、写入与清空：外层仍未提交，照样等它结束。
     */
    @Test
    fun operationsInTheCallbacksOfTheInnerTransactionReachTheOuter() {
        val keys = listOf("commit", "present-commit", "completion", "evict-completion", "present-completion")
        keys.forEach { commit(it, "old") }
        val puts = listOf("put-commit", "put-completion")
        puts.forEach { commit(it, "old") }
        ordersTx.executeWithoutResult {
            (keys + puts).forEach { key -> orders.write(key, "new") }
            auditTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() {
                            springUsers.evict("commit")
                            springUsers.evictIfPresent("present-commit")
                            springUsers.put("put-commit", "new")
                        }

                        override fun afterCompletion(status: Int) {
                            invalidator.invalidate(users, "completion")
                            springUsers.evict("evict-completion")
                            springUsers.evictIfPresent("present-completion")
                            springUsers.put("null", null)
                            springUsers.put("put-completion", "new")
                            springUsers.clear()
                        }
                    }
                )
            }
            (keys + puts).forEach { othersRead(it).assert().isEqualTo("old") }
        }
        (keys + puts).forEach { othersRead(it).assert().isEqualTo("new") }
    }

    /**
     * 内层的 `clear`（只清空本地副本）在内层提交与外层提交之后各执行一次。
     */
    @Test
    fun aDeferredClearRunsAfterBothTransactions() {
        val admin = requireNotNull(runtime.admin("user"))
        commit("k", "row")
        othersRead("k")
        ordersTx.executeWithoutResult {
            auditTx.executeWithoutResult {
                springUsers.clear()
                admin.inspect("k").local.assert().isNotNull()
            }
            admin.inspect("k").local.assert().isNull()
            othersRead("k")
        }
        admin.inspect("k").local.assert().isNull()
    }

    /**
     * 内层提交结果未知（它其实已经提交）：推迟的写入与 `clear` 当时就处理一次，内层提交的行不等到外层结束才看得到；
     * 外层结束之后再处理一次。
     */
    @Test
    fun anUnknownOutcomeOfTheInnerIsHandledAtOnceAndAgainAfterTheOuter() {
        val admin = requireNotNull(runtime.admin("user"))
        fun othersReadEntry(): String? = CompletableFuture.supplyAsync { entries["e"] }.join()
        auditTx.executeWithoutResult { audit.write("e", "old") }
        othersReadEntry().assert().isEqualTo("old")
        commit("k", "old")
        othersRead("k").assert().isEqualTo("old")
        // 没有写入、也没有登记失效的 key：它的本地副本只由 `clear` 清空
        commit("cleared", "row")
        othersRead("cleared").assert().isEqualTo("row")
        ordersTx.executeWithoutResult {
            orders.write("k", "new")
            audit.failAfterCommit = true
            assertThrownBy<TransactionSystemException> {
                auditTx.executeWithoutResult {
                    audit.write("e", "new")
                    springEntries.put("e", "new")
                    springUsers.put("k", "new")
                    springUsers.clear()
                }
            }
            audit.failAfterCommit = false
            othersReadEntry().assert().isEqualTo("new")
            admin.inspect("cleared").local.assert().isNull()
            othersRead("k").assert().isEqualTo("old")
            othersRead("cleared")
        }
        admin.localSize.assert().isEqualTo(0)
        othersRead("k").assert().isEqualTo("new")
    }

    /**
     * 外层自己的 `afterCommit` 中开始的事务：外层已经提交，不再移交，写入随它自己提交。
     */
    @Test
    fun aTransactionStartedAfterTheOuterCommittedIsIndependent() {
        ordersTx.executeWithoutResult {
            springUsers.evict("other")
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit() {
                        auditTx.executeWithoutResult { springUsers.put("k", "late") }
                        othersRead("k").assert().isEqualTo("late")
                    }
                }
            )
        }
        othersRead("k").assert().isEqualTo("late")
    }

    /**
     * 提交之前的回调抛出 `TransactionException` 时，Spring 不回调监听器的结束方法：已经结束的事务由它自己的状态剔除，
     * 不影响这个线程上之后的事务。
     */
    @Test
    fun aFailureBeforeCommitDoesNotAffectLaterTransactionsOfTheThread() {
        runCatching {
            ordersTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun beforeCommit(readOnly: Boolean) {
                            throw TransactionSystemException("cannot commit")
                        }
                    }
                )
            }
        }.exceptionOrNull().assert().isInstanceOf(TransactionSystemException::class.java)
        OpenTransactions.currentManager().assert().isNull()
        auditTx.executeWithoutResult { springUsers.put("k", "later") }
        othersRead("k").assert().isEqualTo("later")
    }

    /**
     * 关闭的监听器什么也不做：写事务中没有登记。
     */
    @Test
    fun aDisabledListenerRegistersNothing() {
        val single = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this) { false }) }
        TransactionTemplate(single).executeWithoutResult {
            TransactionSynchronizationManager.getSynchronizations().assert().isEmpty()
        }
        TransactionNestingListener(single).toString().assert().contains("TransactionNestingListener")
    }
}
