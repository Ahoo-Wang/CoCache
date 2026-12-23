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

import io.mockk.every
import io.mockk.mockk
import me.ahoo.cocache.api.Cache
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.SimpleTransactionStatus
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 两个事务管理器嵌套时，失效失败与事务开始失败的去向：失败报告给调用方，不丢失，也不掩盖原来的异常。
 */
class TransactionNestingFailureTest {
    private val orders = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val audit = InMemoryTransactionManager().apply { addListener(TransactionNestingListener(this)) }
    private val ordersTx = TransactionTemplate(orders)
    private val auditTx = TransactionTemplate(audit)
    private val invalidated = CopyOnWriteArrayList<String>()

    /**
     * 每次失效都以 key 为消息失败的缓存。
     */
    private val failing = mockk<Cache<String, String>> {
        every { name } returns "failing"
        every { invalidateAll(any<Collection<String>>()) } answers {
            val key = firstArg<Collection<String>>().first()
            invalidated.add(key)
            throw IllegalStateException(key)
        }
    }

    @AfterEach
    fun destroy() {
        TransactionSynchronizationManager.isSynchronizationActive().assert().isFalse()
        OpenTransactions.currentManager().assert().isNull()
    }

    /**
     * 内层提交时登记的失效与移交给外层的写入都失败：内层的调用方得到第一个失败，其余附为 suppressed；每个 key 都尝试过，
     * 移交的 key 在外层结束之后再失效一次。
     */
    @Test
    fun failuresOfTheHandOverAreReportedToTheInnerCaller() {
        ordersTx.executeWithoutResult {
            val failure = runCatching {
                auditTx.executeWithoutResult {
                    TransactionalInvalidator().invalidate(failing, "registered")
                    val operations = TransactionalOperations.current()
                    listOf("put-1", "put-2").forEach { key ->
                        operations.afterCommit(failing, key) { error("a handed over write is never replayed") }
                    }
                }
            }.exceptionOrNull()
            failure.assert().isInstanceOf(IllegalStateException::class.java).hasMessage("registered")
            val handOver = requireNotNull(failure).suppressed.single()
            handOver.assert().hasMessage("put-1")
            handOver.suppressed.single().assert().hasMessage("put-2")
            invalidated.assert().containsExactly("registered", "put-1", "put-2")
            it.setRollbackOnly()
        }
        // 外层结束之后又失效了一次：同一个缓存的 key 在一次调用中
        invalidated.size.assert().isEqualTo(4)
    }

    /**
     * 恢复外层时抛出异常、外层的同步因此丢失，由监听器补上的失效又失败：调用方得到的仍是原来的异常。
     */
    @Test
    fun aFailureWhileCompletingALostSynchronizationDoesNotMaskTheOriginalException() {
        runCatching {
            ordersTx.executeWithoutResult {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun getOrder(): Int = 0

                        override fun resume(): Unit = error("cannot resume")
                    }
                )
                TransactionalInvalidator().invalidate(failing, "lost")
                auditTx.executeWithoutResult { }
            }
        }.exceptionOrNull().assert().hasMessage("cannot resume")
        invalidated.assert().containsExactly("lost")
    }

    /**
     * 事务没有开始成功：不记录它，之后的事务不把它当作外层。
     */
    @Test
    fun aTransactionThatFailedToBeginIsNotRecorded() {
        TransactionNestingListener(orders).afterBegin(SimpleTransactionStatus(), IllegalStateException("cannot begin"))
        OpenTransactions.currentManager().assert().isNull()
    }
}
