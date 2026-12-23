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

import org.springframework.transaction.SavepointManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import java.util.concurrent.ConcurrentHashMap

/**
 * 内存中的事务管理器：写入先进入当前事务的缓冲，提交之后才对其它线程可见（读已提交）；
 * 支持挂起（用于 `REQUIRES_NEW`）与 savepoint（用于 `NESTED`）。
 */
internal class InMemoryTransactionManager : AbstractPlatformTransactionManager() {
    private val committed = ConcurrentHashMap<String, String>()

    /**
     * 当前线程的事务中未提交的写入；没有事务时为 null。
     */
    private val current = ThreadLocal<MutableMap<String, String>?>()

    /**
     * 提交没有生效就抛出（[commitFailure]）。
     */
    var failCommit = false

    /**
     * 提交已经生效，之后才抛出（如提交的应答丢失）。
     */
    var failAfterCommit = false

    /**
     * 提交失败时抛出的异常，决定 Spring 以什么状态回调 `afterCompletion`：
     * - `TransactionException`（默认）：`STATUS_UNKNOWN`；
     * - 其它异常，如 `JdbcTransactionManager` 与 `JpaTransactionManager` 由 `SQLException` 翻译成的 `DataAccessException`：先回滚
     *   （提交已经生效时什么也撤销不了），再以 `STATUS_ROLLED_BACK` 回调。
     */
    var commitFailure: (String) -> RuntimeException = ::TransactionSystemException

    init {
        isNestedTransactionAllowed = true
    }

    fun write(key: String, value: String) {
        requireNotNull(current.get()) { "No transaction." }[key] = value
    }

    fun read(key: String): String? = current.get()?.get(key) ?: committed[key]

    /**
     * savepoint 是当时未提交写入的快照，回滚到它时恢复快照。写入在使用时取当前线程的事务：
     * 最外层事务的事务对象在 `doBegin` 之前创建，编程式 savepoint（`status.createSavepoint()`）同样可用。
     */
    private inner class Transaction(val existing: Boolean) : SavepointManager {
        private val writes: MutableMap<String, String>
            get() = requireNotNull(current.get()) { "No transaction." }

        override fun createSavepoint(): Any = LinkedHashMap(writes)

        @Suppress("UNCHECKED_CAST")
        override fun rollbackToSavepoint(savepoint: Any) {
            writes.apply {
                clear()
                putAll(savepoint as Map<String, String>)
            }
        }

        override fun releaseSavepoint(savepoint: Any) = Unit
    }

    override fun doGetTransaction(): Any = Transaction(current.get() != null)

    override fun isExistingTransaction(transaction: Any): Boolean = (transaction as Transaction).existing

    override fun doBegin(transaction: Any, definition: TransactionDefinition) = current.set(LinkedHashMap())

    override fun doSuspend(transaction: Any): Any = requireNotNull(current.get()).also { current.remove() }

    @Suppress("UNCHECKED_CAST")
    override fun doResume(
        transaction: Any?,
        suspendedResources: Any
    ) = current.set(suspendedResources as MutableMap<String, String>)

    override fun doCommit(status: DefaultTransactionStatus) {
        val writes = requireNotNull(current.get())
        if (failCommit) {
            // 没有生效的写入与回滚之后一样读不到（[doRollback]）
            writes.clear()
            throw commitFailure("Commit failed.")
        }
        committed.putAll(writes)
        if (failAfterCommit) {
            throw commitFailure("Committed, but the acknowledgement was lost.")
        }
    }

    /**
     * 同真实的数据库：回滚之后（`afterCompletion` 中连接仍然绑定时）已经读不到未提交的写入。
     */
    override fun doRollback(status: DefaultTransactionStatus) = requireNotNull(current.get()).clear()

    override fun doSetRollbackOnly(status: DefaultTransactionStatus) = Unit

    override fun doCleanupAfterCompletion(transaction: Any) = current.remove()
}
