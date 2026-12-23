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
import me.ahoo.cocache.spring.cache.CoCacheSpringCacheManager
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Spring 报告回滚（`STATUS_ROLLED_BACK`）时，是否尝试过提交决定推迟的写入如何处理：尝试过的结果未知，写入改为失效它的 key；
 * 没有尝试过的（业务异常、`setRollbackOnly`）是真正的回滚，写入直接丢弃。
 */
class CommitAttemptTest {
    /**
     * 同 starter 在只有一个事务管理器时的装配：登记了监听器，但不记录事务。
     */
    private val transactions = InMemoryTransactionManager().apply {
        commitFailure = ::DataAccessResourceFailureException
        addListener(TransactionNestingListener(this) { false })
    }
    private val tx = TransactionTemplate(transactions)
    private val invalidated = CopyOnWriteArrayList<String>()
    private val memory = InMemoryBackend()
    private val backend = HookedBackend(memory).apply {
        beforeInvalidate = { keys -> invalidated += keys.map { it.substringAfterLast(':') } }
    }
    private val runtime = CacheRuntime.builder().backend(backend).build()
    private val user: Cache<String, String> = runtime.create(
        cacheSpec("user") {
            codec = StringCodec
            externallySourced()
        }
    )
    private val cache = requireNotNull(
        TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime)).getCache("user")
    )

    @AfterEach
    fun destroy() {
        runtime.close()
        memory.close()
    }

    private fun readThrough(key: String): String? = user.get(key, CacheLoader { transactions.read(it) })

    private fun beforeCommit(block: () -> Unit) =
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun beforeCommit(readOnly: Boolean) = block()
        })

    private fun commitOld(key: String) {
        tx.executeWithoutResult { transactions.write(key, "old") }
        readThrough(key).assert().isEqualTo("old")
    }

    /**
     * 没有尝试过提交的回滚：推迟的写入与 `clear` 直接丢弃，不多失效。
     */
    @Test
    fun aRollbackWithoutACommitAttemptDropsTheDeferredWrites() {
        commitOld("a")
        tx.executeWithoutResult { status ->
            cache.put("a", "draft")
            cache.clear()
            status.setRollbackOnly()
        }
        assertThrownBy<IllegalStateException> {
            tx.executeWithoutResult {
                cache.put("a", "draft")
                cache.clear()
                throw IllegalStateException("business failure")
            }
        }
        invalidated.assert().isEmpty()
        requireNotNull(runtime.admin("user")).inspect("a").local.assert().isNotNull()
        user["a"].assert().isEqualTo("old")
    }

    /**
     * 缺陷复现：CoCache 的第一次登记发生在另一个同步的 `beforeCommit` 中（如 `@TransactionalEventListener(BEFORE_COMMIT)` 里的
     * `@CachePut`），Spring 对同步列表的快照调用回调，它自己收不到 `beforeCommit`：由监听器告知已经尝试提交。
     */
    @Test
    fun aPutFirstDeferredInAnotherBeforeCommitIsInvalidatedWhenTheCommitFails() {
        commitOld("a")
        transactions.failAfterCommit = true
        assertThrownBy<DataAccessResourceFailureException> {
            tx.executeWithoutResult {
                beforeCommit { cache.put("a", "new") }
                transactions.write("a", "new")
            }
        }
        transactions.failAfterCommit = false
        readThrough("a").assert().isEqualTo("new")
        invalidated.assert().containsExactly("a")
    }

    /**
     * 排在后面的同步在 `beforeCommit` 中抛出，数据库还没有提交就回滚：分不出来，只是多失效一次。
     */
    @Test
    fun aFailingBeforeCommitOfAnotherSynchronizationOnlyInvalidatesOnceMore() {
        commitOld("a")
        assertThrownBy<IllegalStateException> {
            tx.executeWithoutResult {
                transactions.write("a", "draft")
                cache.put("a", "draft")
                beforeCommit { throw IllegalStateException("veto") }
            }
        }
        invalidated.assert().containsExactly("a")
        readThrough("a").assert().isEqualTo("old")
    }

    /**
     * 一个事务尝试提交，不影响挂起的外层：外层之后回滚，它推迟的写入照样直接丢弃。
     */
    @Test
    fun aCommitAttemptOfAnInnerTransactionDoesNotCountForTheSuspendedOuter() {
        commitOld("a")
        val requiresNew = TransactionTemplate(transactions).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
        }
        tx.executeWithoutResult { status ->
            cache.put("a", "draft")
            requiresNew.executeWithoutResult { cache.put("b", "1") }
            status.setRollbackOnly()
        }
        invalidated.assert().isEmpty()
        user["a"].assert().isEqualTo("old")
        user["b"].assert().isEqualTo("1")
    }

    /**
     * `NESTED` 结束时（释放 savepoint）没有提交：外层之后回滚，推迟的写入照样直接丢弃。
     */
    @Test
    fun releasingASavepointIsNotACommitAttempt() {
        commitOld("a")
        val nested = TransactionTemplate(transactions).apply {
            propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
        }
        tx.executeWithoutResult { status ->
            cache.put("a", "draft")
            nested.executeWithoutResult { cache.put("a", "nested draft") }
            status.setRollbackOnly()
        }
        invalidated.assert().isEmpty()
        user["a"].assert().isEqualTo("old")
    }
}
