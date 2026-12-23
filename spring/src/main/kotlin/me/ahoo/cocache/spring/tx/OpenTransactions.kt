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

import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * 本线程上已经开始、还没有结束的事务，最内层的在最后（[TransactionNestingListener]）。只在应用有多个事务管理器时记录，用来回答一个问题：
 * 当前事务的 loader 读得到哪些外层事务未提交的数据（[visibleTo]）。
 *
 * 不依赖事务同步的挂起与恢复回调：它们只到达已注册的同步（只读事务、`SYNCHRONIZATION_NEVER` 的事务管理器没有），而且其间抛出异常时
 * Spring 不再恢复外层，等着恢复的状态会一直留在线程上。这里以事务自己的状态为准：[TransactionExecution.isCompleted] 的事务总是先剔除，
 * 所以一次异常不会影响这个线程上之后的事务。
 */
internal object OpenTransactions {
    /**
     * @param manager 事务所属的事务管理器（按对象身份比较）
     * @param operations 这个事务的登记；只读事务没有未提交的数据，为 `null`
     */
    private class OpenTransaction(
        val manager: Any,
        val execution: TransactionExecution,
        val operations: TransactionalOperations?
    )

    private val transactions = ThreadLocal<ArrayDeque<OpenTransaction>>()
    private val NONE = Any()

    /**
     * [manager] 的写事务或只读事务 [execution] 刚刚开始。已经记录过的什么也不做：同一个事务管理器以两个 bean 暴露时（委托的包装、
     * 接口方式的作用域代理），两个监听器登记在同一个对象上，各回调一次；记成两个事务的话，它会把自己当作另一个事务管理器的外层。
     */
    fun begun(manager: Any, execution: TransactionExecution) {
        if (open()?.any { it.execution === execution } == true) {
            return
        }
        // 先登记，再取栈：登记时要查可见的外层，空栈会被清除
        val operations = TransactionalOperations.begun(manager)
        val stack = open() ?: ArrayDeque<OpenTransaction>().also { transactions.set(it) }
        stack.addLast(OpenTransaction(manager, execution, operations))
    }

    /**
     * [execution] 的全部同步回调都已执行（Spring 在它们之后才回调监听器）。登记仍未执行的（恢复它时抛出异常，Spring 没有再注册它的同步）
     * 在这里执行。
     */
    fun ended(execution: TransactionExecution) {
        val stack = transactions.get() ?: return
        val ended = stack.filter { it.execution === execution }
        stack.removeAll(ended)
        open()
        ended.forEach { it.operations?.abandoned() }
    }

    /**
     * [manager] 的当前事务回滚到了 savepoint。它的同步没有挂起时，登记已经经同步回调得知；挂起着时（在另一个事务管理器的内层事务中
     * 开始 `NESTED`）Spring 只回调内层的同步，由这里告知。
     */
    fun rolledBackToSavepoint(manager: Any) {
        val operations = open()?.lastOrNull { it.manager === manager }?.operations ?: return
        if (!operations.isCurrent) {
            operations.rollBackTo(null)
        }
    }

    /**
     * 当前事务所属的事务管理器；没有记录时为 `null`。
     *
     * 当前没有实际事务（`NOT_SUPPORTED` 之内）时是 [NONE]，与任何事务管理器都不同，全部外层因此都算可见：分不出是哪个事务管理器挂起了
     * 自己的事务。猜错会漏掉看得到的外层，留下旧值；都算可见只是多失效几次。
     */
    fun currentManager(): Any? {
        val current = open()?.last() ?: return null
        return if (TransactionSynchronizationManager.isActualTransactionActive()) current.manager else NONE
    }

    /**
     * 仍可登记、且未提交的数据对 [manager] 的当前事务可见的外层事务的登记，最内层的在前：属于另一个事务管理器，开始内层事务时
     * 资源（如数据库连接）没有随之挂起。同一个事务管理器的外层（`REQUIRES_NEW`）连同资源一起挂起，看不到。
     */
    fun visibleTo(manager: Any?): List<TransactionalOperations> {
        if (manager == null) {
            return emptyList()
        }
        return open()?.asReversed()?.mapNotNull { outer ->
            outer.operations?.takeIf { outer.manager !== manager && it.isOpen }
        }.orEmpty()
    }

    /**
     * 剔除已经结束的事务；没有剩下时清除线程局部条目，返回 `null`。
     */
    private fun open(): ArrayDeque<OpenTransaction>? {
        val stack = transactions.get() ?: return null
        stack.removeAll { it.execution.isCompleted }
        if (stack.isEmpty()) {
            transactions.remove()
            return null
        }
        return stack
    }
}
