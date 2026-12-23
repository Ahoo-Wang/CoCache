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

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import java.util.function.BooleanSupplier

/**
 * 应用有多个事务管理器时，让 CoCache 认得出嵌套在另一个事务管理器的写事务中的事务，登记到 [transactionManager] 上
 * （`ConfigurableTransactionManager.addListener`），每个事务管理器一个。starter 自动登记；不用 starter 时自己登记：
 *
 * ```kotlin
 * listOf(ordersTm, auditTm).forEach { it.addListener(TransactionNestingListener(it)) }
 * ```
 *
 * 在 A 的写事务中开始 B 的事务时，Spring 只挂起 A 的事务同步，A 的数据库连接仍然绑定：B 的事务中的 loader 读得到 A 未提交的数据，
 * 而 CoCache 的登记随 B 结束，早于 A 的提交或回滚。没有本监听器时，A 回滚之后未提交的数据留在缓存中直到 `ttl`，
 * 在 B 中登记的失效早于 A 的提交执行，之后并发的读取会把旧值写回。有它时，内层登记过的 key 在外层结束之后再失效一次。
 *
 * 它还告知 CoCache 事务即将提交（[beforeCommit]），与嵌套无关：CoCache 的第一次登记发生在另一个同步的 `beforeCommit` 中（如
 * `@TransactionalEventListener(phase = BEFORE_COMMIT)` 里的 `@CachePut`）时，它自己收不到 Spring 的这个回调。提交报错而 Spring 报告回滚时，
 * 没有本监听器就把它当作真正的回滚，丢弃写入而不失效它的 key，数据库其实已经提交的话旧值留到 `ttl`。
 *
 * 记录事务的代价是每个写事务注册一个事务同步，所以只有一个事务管理器时以 [enabled] 关闭它。只支持线程绑定的事务
 * （[PlatformTransactionManager]）。
 *
 * @param enabled 每个事务开始时取一次，为 `false` 时不记录这个事务（[beforeCommit] 不受影响）：starter 在只有一个事务管理器时关闭它
 */
class TransactionNestingListener @JvmOverloads constructor(
    private val transactionManager: PlatformTransactionManager,
    private val enabled: BooleanSupplier = BooleanSupplier { true },
) : TransactionExecutionListener {
    /**
     * 只认新开始的事务：`NESTED` 的 savepoint 也回调到这里，它属于已经记录的事务。
     */
    override fun afterBegin(transaction: TransactionExecution, beginFailure: Throwable?) {
        if (beginFailure == null && transaction.isNewTransaction && enabled.asBoolean) {
            OpenTransactions.begun(transactionManager, transaction)
        }
    }

    /**
     * 不受 [enabled] 限制：与嵌套无关，只有一个事务管理器时同样需要。`NESTED` 释放 savepoint 时也回调到这里，那不是提交。
     */
    override fun beforeCommit(transaction: TransactionExecution) {
        if (transaction.isNewTransaction) {
            TransactionalOperations.committing()
        }
    }

    override fun afterCommit(transaction: TransactionExecution, commitFailure: Throwable?) =
        OpenTransactions.ended(transaction)

    /**
     * `NESTED` 回滚到 savepoint 时也回调到这里，这时外层事务没有结束。
     */
    override fun afterRollback(transaction: TransactionExecution, rollbackFailure: Throwable?) {
        if (transaction.isNewTransaction) {
            OpenTransactions.ended(transaction)
        } else {
            OpenTransactions.rolledBackToSavepoint(transactionManager)
        }
    }

    override fun toString(): String = "TransactionNestingListener($transactionManager)"
}
