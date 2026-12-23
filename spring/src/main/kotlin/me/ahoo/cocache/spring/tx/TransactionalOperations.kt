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
import me.ahoo.cocache.core.FillKey
import org.apache.commons.logging.LogFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.IdentityHashMap

/**
 * 事务结束时失效失败的去向（[TransactionAwareSpringCache] 把它交给 `CacheErrorHandler`）。没有去向的失效失败按
 * [TransactionalInvalidator] 的规则聚合抛出。实现不应抛出。
 *
 * 不引用 spring-tx 的类型：spring-tx 不在类路径上时 [me.ahoo.cocache.spring.cache.CoCacheSpringCache] 仍要加载它。
 */
internal fun interface InvalidationFailureHandler {
    fun failed(error: Exception, keys: Collection<Any>)
}

/**
 * 一个事务内登记的 CoCache 操作（RFC 0005 §4.9）：待失效的 key（[TransactionalInvalidator]、`evictIfPresent`、
 * [TransactionAwareSpringCache.evict]）与推迟到提交之后的写入（[TransactionAwareSpringCache] 的 `put` 与 `clear`）。
 *
 * 每个事务一份，作为事务自己的同步注册，不按 [TransactionalInvalidator] 实例划分：同一事务内经不同入口登记的失效与写入
 * 在同一个同步中处理，写入与失效之间的先后因此可以比较。在当前事务自己的同步列表中查找，不用线程绑定的资源：
 * `REQUIRES_NEW` 挂起外层事务时只挂起同步列表，资源仍然绑定，内层登记的操作会混进外层、随外层的结束才执行。
 *
 * - **提交**：先失效全部登记的 key（同一缓存的 key 合并为一次 [Cache.invalidateAll]，去重并保持登记顺序），
 *   再按登记顺序执行写入。写入之后对同一缓存、同一 key 登记的失效**取代**它（写入不执行）：先 `@CachePut` 再
 *   `@CacheEvict` 的结果是失效，否则提交之后写回的是被删除之前的值；写入之前登记的失效不影响它。
 * - **回滚**：只失效（同步 API 的 loader 在调用方线程上参与事务，事务内的读穿透可能已经把未提交的数据写入 L1），写入丢弃。
 * - **提交结果未知**（[Outcome.UNKNOWN]，如数据库已经提交、提交调用却报错）：写入既不能执行（数据可能没有提交），也不能只是丢弃
 *   （数据可能已经提交，缓存中的旧值会留到 `ttl`），改为失效它的 key（[invalidateWrites]）；`clear` 照常执行。登记的失效照常执行。
 *   尝试过提交（[commitAttempted]）之后，Spring 报告回滚也算结果未知：`JpaTransactionManager`（Hibernate）在提交报错时总是这样报告。
 * - **回滚到 savepoint**（`NESTED`、编程式 savepoint）：立即失效到目前为止登记的全部 key，登记保留，事务结束时照常再失效一次；
 *   丢弃 savepoint 之后登记的写入。savepoint 之后登记的失效保留，多余的失效无害。不抛出：Spring 在回滚数据库到 savepoint
 *   之前调用它，抛出会跳过数据库的回滚。
 * - **提交操作执行期间的登记**（[Phase.COMPLETING]，如去向经它收到的缓存补偿一次失败）立即执行，并且参与先后：失效与写入都取代
 *   同一缓存、同一 key 尚未执行的写入（排在补偿之前登记的写入不再写回旧值），已经执行的写入与登记的失效不受影响（多余的失效无害）。
 *   `afterCompletion` 中 Spring 已经清除同步，这期间的登记经 [active] 找到正在执行的这份登记。
 * - **迟到的登记不丢失**：本事务已经完成（[Phase.COMPLETED]）之后（其它同步的 `afterCommit` 中）登记的失效与写入立即执行，失效失败与
 *   正常登记一样交给去向，没有去向时抛给调用方；本同步第一次注册发生在其它同步的 `afterCommit` 中（Spring 不再对它调用
 *   `afterCommit`），或排在前面的同步的 `afterCommit` 抛出时，在 `afterCompletion` 中按提交执行。`afterCompletion` 中同步已经清除，
 *   [active] 为 `null`，调用方直接执行，不会登记到这里。
 * - 一个缓存失败不影响其余缓存与写入。有去向（[InvalidationFailureHandler]）的失败交给去向；其余在全部执行之后抛出第一个，
 *   其它作为它的 suppressed：`afterCommit` 中抛给调用方，`afterCompletion` 中由 Spring 记录日志。
 *
 * 写事务内的回源（RFC 0005 §4.9，经 [TransactionalFillObserver]）：
 * - **机制 1**：数据源在本事务内产生、进入共享层的 key（[filled]）在回滚、提交结果未知时于登记的失效之后失效，回滚到 savepoint 时
 *   与登记的 key 一起立即失效；没有回滚过 savepoint 的提交什么也不做（读到的就是本事务提交的数据）。
 * - **回滚过 savepoint 的事务**（[savepointRolledBack]）：提交时同样失效本事务的全部填充，回滚到 savepoint 时已经记录的填充
 *   （[rolledBack]）在本事务之后与登记失效的 key 一样门控（[isGated]）。Spring 先调用全部同步的 `savepointRollback`，再回滚数据库：
 *   排在本同步之后的同步在它的 `savepointRollback` 中读取时，loader 读到的仍是即将回滚的数据，这样的填充无法与之后的填充区分，
 *   所以提交时一并失效；门控让 `registered-keys` 下这样的读取对已经填充过的 key 不进入共享层。本同步第一次注册发生在其它同步的
 *   `savepointRollback` 中时（Spring 对同步列表的快照调用回调），这次回滚到 savepoint 本同步收不到，那次读取的填充按普通提交保留。
 * - **机制 2**：登记失效的 key 记入 [registered]，并立即在本节点递增戳、淘汰本地副本（[FillKey.evictLocal]），
 *   `registered-keys` 下本事务之后对它们的回源是私有的（[isGated]）。
 *
 * 多个事务管理器嵌套（需要 [TransactionNestingListener]，starter 自动登记）：在事务管理器 A 的写事务中开始 B 的事务时，Spring 只挂起
 * A 的同步列表，A 的资源（如数据库连接）仍然绑定，B 的事务中 loader 读得到 A 未提交的数据；登记却进入 B 自己的一份，随 B 结束，早于 A
 * 的提交或回滚。因此 B 的登记结束时照常执行，再移交给最近的可见外层 A 的登记（[handOver]，[OpenTransactions.visibleTo]）：
 * - 登记的失效在 A 结束之后再执行一次，B 中的填充在 A 回滚时失效；
 * - B 推迟的写入不执行，改为失效它的 key：B 提交时一次（缓存中的旧值此刻就过时了），A 结束之后再一次。它的值可能来自 A 未提交的数据，
 *   A 提交之前不能写入；推迟到 A 提交之后再写，又会覆盖其间别的事务已经提交并写入的更新的值。下一次读取重新加载。B 回滚（或回滚到
 *   savepoint）而丢弃的写入同样在 A 结束之后失效它的 key：它对应的数据可能写在 A 中，随 A 提交；
 * - A 中登记失效的 key 在 B 中同样门控（[isGated]）；B 是只读事务，或 B 自己的登记已经执行（`afterCommit` 中）时，回源直接记入 A（[forFills]）。
 *
 * 只在事务所在的线程上使用。CoCache 的缓存按 (后端, keyspace, 编码 key) 匹配（S24，[FillKey]）：同一个 key 经不同的 [Cache] 对象
 * （接口代理与引擎）登记时同样相互取代、同样进入门控；其它 [Cache] 实现按对象身份匹配。
 *
 * @param manager 本事务所属的事务管理器；没有 [TransactionNestingListener] 时为 `null`，不参与移交
 */
internal class TransactionalOperations private constructor(private val manager: Any?) : TransactionSynchronization {

    private data class Target(val cache: Cache<*, *>, val onFailure: InvalidationFailureHandler?)

    private data class Entry(val cache: Cache<*, *>, val key: Any)

    /**
     * @param entry [entryOf] 的结果；`clear` 为 `null`
     * @param target 写入改为失效 [key] 时（结果未知、移交给外层事务、随 savepoint 丢弃）的去向
     */
    private class Write(val entry: Any?, val sequence: Int, val target: Target, val key: Any?, val action: Runnable)

    private val keysByTarget = LinkedHashMap<Target, LinkedHashSet<Any>>()
    private val writes = ArrayList<Write>()

    /**
     * 每个 (缓存, key) 最近一次取代更早写入的操作的序号：登记的失效，或提交操作执行期间立即执行的失效与写入。序号更小的写入被它取代。
     */
    private val supersededAt = HashMap<Any, Int>()

    /**
     * 本事务登记失效的 key（机制 2 的门控）。
     */
    private val registered = HashSet<FillKey>()

    /**
     * 数据源在本事务内产生、进入共享层的 key（机制 1）。
     */
    private val filled = LinkedHashSet<FillKey>()

    /**
     * 回滚到 savepoint 时已经记录的填充：本事务之后与登记失效的 key 一样门控（[isGated]）。
     */
    private val rolledBack = HashSet<FillKey>()

    /**
     * 本事务回滚过 savepoint：提交时同样失效全部填充（[complete]）。
     */
    private var savepointRolledBack = false

    /**
     * savepoint → 创建它时 [writes] 的长度。
     */
    private val savepoints = IdentityHashMap<Any, Int>()
    private var sequence = 0

    /**
     * 本事务的阶段（见类注释）。
     */
    private enum class Phase {
        /**
         * 登记：操作等到事务结束才执行。
         */
        OPEN,

        /**
         * 正在执行提交操作（[complete]）：之后登记的操作立即执行，并取代尚未执行的同 key 写入。
         */
        COMPLETING,

        /**
         * 已经完成：之后登记的操作不会再有回调执行，立即执行。
         */
        COMPLETED,
    }

    private var phase = Phase.OPEN

    /**
     * 本事务已经开始提交（[beforeCommit]、[committing]）：之后即使 Spring 报告回滚，也不能说明数据没有提交（[outcomeOf]）。
     */
    private var commitAttempted = false

    /**
     * 本事务的结果（[complete]）。
     */
    private enum class Outcome {
        COMMITTED,
        ROLLED_BACK,

        /**
         * 数据源可能已经提交，也可能没有：提交（或回滚）报错（[outcomeOf]），或本事务的同步没有得到回调（[abandoned]）。
         */
        UNKNOWN,
    }

    /**
     * 本事务尚未开始执行提交或回滚操作：进入 [Phase.COMPLETING] / [Phase.COMPLETED] 之后数据源已经提交或回滚，
     * 之后的回源不再门控也不再记录。
     */
    val isOpen: Boolean
        get() = phase == Phase.OPEN

    /**
     * 登记在事务结束之后失效 [keys]；失败交给 [onFailure]，为 `null` 时聚合抛出。本事务正在执行提交操作或已经完成时立即失效，
     * 失败同样交给 [onFailure]，为 `null` 时抛给调用方；正在执行提交操作时先取代尚未执行的同 key 写入。
     */
    fun invalidate(cache: Cache<*, *>, keys: Collection<Any>, onFailure: InvalidationFailureHandler?) {
        // 立即登记到外层，不等到本事务结束时移交：只读事务中的回源按外层的登记门控（[forFills]）
        outer()?.registerInvalidation(cache, keys, onFailure)
        if (phase != Phase.OPEN) {
            if (phase == Phase.COMPLETING) {
                val current = ++sequence
                keys.forEach { supersededAt[entryOf(cache, it)] = current }
            }
            invalidateTarget(Target(cache, onFailure), keys)?.let { throw it }
            return
        }
        registerInvalidation(cache, keys, onFailure)
    }

    /**
     * 供即将自行立即失效的调用方（如 `CoCacheSpringCache.evictIfPresent`）使用：
     * - [Phase.OPEN]：登记到事务结束之后再失效一次；
     * - [Phase.COMPLETING]：本事务正在执行提交操作，先取代尚未执行的同 key 推迟写入，不在这里重复失效（由调用方执行那一次）；
     * - [Phase.COMPLETED]：事务已经完成，什么也不做（由调用方执行那一次）。
     *
     * 外层事务仍未结束时，同时登记到外层（见类注释）。
     */
    fun invalidateAfterTransaction(cache: Cache<*, *>, key: Any, onFailure: InvalidationFailureHandler?) {
        outer()?.registerInvalidation(cache, listOf(key), onFailure)
        when (phase) {
            Phase.OPEN -> registerInvalidation(cache, listOf(key), onFailure)
            Phase.COMPLETING -> supersededAt[entryOf(cache, key)] = ++sequence
            Phase.COMPLETED -> Unit
        }
    }

    /**
     * 不能无损编码的 key 由 [FillKey.evictLocal] 拒绝，因此先淘汰、再登记：留下登记的话，再次登记它时不再检查，事务结束时
     * 同一批的失效都随它失败。
     */
    private fun registerInvalidation(
        cache: Cache<*, *>,
        keys: Collection<Any>,
        onFailure: InvalidationFailureHandler?
    ) {
        val current = ++sequence
        for (key in keys) {
            val fillKey = FillKey.of(cache, key)
            if (fillKey != null && fillKey !in registered) {
                fillKey.evictLocal()
                registered.add(fillKey)
            }
            supersededAt[fillKey ?: Entry(cache, key)] = current
        }
        keysByTarget.getOrPut(Target(cache, onFailure)) { LinkedHashSet() }.addAll(keys)
    }

    /**
     * `registered-keys` 的门控：[key] 已在本事务中登记失效，或在本事务回滚到 savepoint 时已经填充过；数据对本事务可见的外层事务同样算。
     */
    fun isGated(key: FillKey): Boolean =
        holds(key) || OpenTransactions.visibleTo(manager).any { it.holds(key) }

    private fun holds(key: FillKey): Boolean = key in registered || key in rolledBack

    /**
     * 机制 1：数据源在本事务内为 [key] 产生的值即将进入共享层。本事务正在执行提交操作或已经完成时什么也不做：之后读到的是
     * 提交或回滚之后的数据。
     */
    fun filled(key: FillKey) {
        if (phase == Phase.OPEN) {
            filled += key
        }
    }

    /**
     * 登记提交之后执行的写入。[key] 为 `null` 的写入（`clear`）不会被取代，也不取代其它写入。[action] 自己处理失败，不应抛出。
     * 本事务正在执行提交操作或已经完成时立即执行；正在执行提交操作时先取代尚未执行的同 key 写入。外层事务仍未结束时改为移交给它
     * （[adopt]，见类注释）。写入改为失效 [key] 时（移交，或提交结果未知），[onFailure] 是失效失败的去向。
     */
    fun afterCommit(cache: Cache<*, *>, key: Any?, onFailure: InvalidationFailureHandler? = null, action: Runnable) {
        if (phase == Phase.OPEN) {
            writes += Write(key?.let { entryOf(cache, it) }, ++sequence, Target(cache, onFailure), key, action)
            return
        }
        if (phase == Phase.COMPLETING && key != null) {
            supersededAt[entryOf(cache, key)] = ++sequence
        }
        val outer = outer()
        if (outer == null) action.run() else outer.adopt(cache, key, onFailure, action)?.let { throw it }
    }

    /**
     * 接过内层事务已经提交的一次写入（见类注释），不执行它：立即失效 [key]，并登记到本事务结束之后再失效一次。
     * `clear`（[key] 为 `null`）只清空本地副本，没有值可以写错：立即执行一次，本事务提交之后再执行一次。
     *
     * @return 没有去向的登记或立即失效的失败。登记会拒绝不能无损编码的 key，推迟写入时没有检查：这样的失败只影响它自己
     */
    @Suppress("UNCHECKED_CAST")
    fun adopt(cache: Cache<*, *>, key: Any?, onFailure: InvalidationFailureHandler?, action: Runnable): Exception? {
        val target = Target(cache, onFailure)
        if (key == null) {
            writes += Write(null, ++sequence, target, null, action)
            action.run()
            return null
        }
        val keys = listOf(key)
        return reporting(target, keys) {
            registerInvalidation(cache, keys, onFailure)
            (cache as Cache<Any, *>).invalidateAll(keys)
        }
    }

    /**
     * 丢弃的写入改为在 [transaction] 结束时失效它的 key（见类注释），`clear` 照常执行：它对应的数据不一定随写入一起回滚。
     *
     * @return 没有去向的登记失败，同 [adopt]
     */
    private fun invalidateDiscarded(transaction: TransactionalOperations, discarded: List<Write>): Exception? {
        var failure: Exception? = null
        for (write in discarded) {
            if (write.key == null) {
                transaction.writes += Write(null, ++transaction.sequence, write.target, null, write.action)
                continue
            }
            val keys = listOf(write.key)
            val error = reporting(write.target, keys) {
                transaction.registerInvalidation(write.target.cache, keys, write.target.onFailure)
            }
            failure = merge(failure, error)
        }
        return failure
    }

    /**
     * 提交结果未知：推迟的写入改为登记失效它的 key（见类注释），由 [complete] 与其它登记的失效一起执行；`clear` 留在 [writes] 中。
     * 被取代的写入跳过：取代它的失效已经登记。
     *
     * @return 没有去向的登记失败，同 [invalidateDiscarded]
     */
    private fun invalidateWrites(): Exception? {
        val puts = writes.filter { it.key != null && !isSuperseded(it) }
        writes.removeAll { it.key != null }
        return invalidateDiscarded(this, puts)
    }

    /**
     * 本事务结束时把登记移交给外层事务 [outer]（见类注释）：登记的失效与填充总是移交；没有被取代的写入在提交时移交（[adopt]），
     * 回滚时丢弃，只移交它的 key（[invalidateDiscarded]）。结果未知时只剩下 `clear`（[invalidateWrites]），与提交一样移交。
     *
     * @return 移交写入时没有去向的失效失败
     */
    private fun handOver(outer: TransactionalOperations, outcome: Outcome): Exception? {
        for ((target, keys) in keysByTarget) {
            outer.registerInvalidation(target.cache, keys, target.onFailure)
        }
        outer.filled += filled
        if (outcome == Outcome.ROLLED_BACK) {
            return invalidateDiscarded(outer, writes)
        }
        var failure: Exception? = null
        for (write in writes) {
            if (!isSuperseded(write)) {
                failure = merge(failure, outer.adopt(write.target.cache, write.key, write.target.onFailure, write.action))
            }
        }
        return failure
    }

    /**
     * 最近的、未提交的数据对本事务可见的外层事务的登记（[OpenTransactions.visibleTo]）；没有时为 `null`。
     */
    private fun outer(): TransactionalOperations? = OpenTransactions.visibleTo(manager).firstOrNull()

    /**
     * Spring 只在提交时、调用数据源提交之前回调它，回滚（业务异常、`setRollbackOnly`）不回调。本同步在其它同步的 `beforeCommit` 中才
     * 第一次注册时收不到（Spring 对同步列表的快照调用回调），由 [committing] 补上。
     */
    override fun beforeCommit(readOnly: Boolean) {
        commitAttempted = true
    }

    override fun afterCommit() {
        complete(Outcome.COMMITTED)
    }

    /**
     * 兜底，已经完成时什么也不做：回滚只失效；提交（`afterCommit` 没有执行，见类注释）照常执行写入；其它都是结果未知（[outcomeOf]）。
     */
    override fun afterCompletion(status: Int) {
        complete(outcomeOf(status))
    }

    /**
     * 尝试过提交之后报告的回滚按结果未知处理：提交抛出的不是 `TransactionException`（`JdbcTransactionManager` 与 `JpaTransactionManager`
     * 把它翻译成 `DataAccessException`），或 `rollbackOnCommitFailure` 为 `true` 时，Spring 先回滚，回滚没有报错就报告
     * `STATUS_ROLLED_BACK`，而数据库可能在报错之前已经提交（应答丢失），这次回滚什么也没有撤销。
     *
     * 数据库其实没有提交时（如提交时的约束冲突，或排在后面的同步在 `beforeCommit` 中抛出）分不出来，只是多失效几次。
     */
    private fun outcomeOf(status: Int): Outcome = when (status) {
        TransactionSynchronization.STATUS_COMMITTED -> Outcome.COMMITTED
        TransactionSynchronization.STATUS_ROLLED_BACK -> if (commitAttempted) Outcome.UNKNOWN else Outcome.ROLLED_BACK
        else -> Outcome.UNKNOWN
    }

    override fun savepoint(savepoint: Any) {
        savepoints[savepoint] = writes.size
    }

    /**
     * 不认识的 savepoint 创建于本同步注册之前：已登记的写入都在回滚的那一段内。到目前为止的填充之后门控，事务提交时再失效一次
     * （见类注释：排在后面的同步在数据库回滚之前的读取）。
     *
     * 有多个事务管理器时，savepoint 可能属于另一个事务管理器（在本事务中以它开始 `NESTED`）：它的数据回滚了，本事务的没有。
     * 丢弃的写入因此改为在本事务结束时失效它的 key。
     */
    override fun savepointRollback(savepoint: Any) {
        discardFrom(savepoints[savepoint] ?: 0)
        // savepoint 可能属于外层事务（编程式回滚，或以外层的事务管理器开始的 `NESTED`）：Spring 只回调当前事务的同步
        OpenTransactions.visibleTo(manager).forEach { it.rollBackTo(savepoint) }
    }

    /**
     * 本事务被挂起期间回滚到了 savepoint（见 [savepointRollback]、[OpenTransactions.rolledBackToSavepoint]）。
     * 不认识的 savepoint 创建于挂起之后，挂起之前登记的写入都不在回滚的那一段内，全部保留。
     */
    fun rollBackTo(savepoint: Any?) = discardFrom(savepoint?.let { savepoints[it] } ?: writes.size)

    /**
     * 回滚到 savepoint：失效到目前为止登记的 key 与填充，丢弃第 [mark] 个及之后的写入（savepoint 之后登记的）。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun discardFrom(mark: Int) {
        savepointRolledBack = true
        rolledBack += filled
        invalidateRegistered()
        try {
            FillKey.invalidateAll(unregisteredFills())
        } catch (e: Exception) {
            log.warn(
                "Failed to invalidate the keys loaded in this transaction on savepoint rollback; " +
                    "they are invalidated again when the transaction completes.",
                e
            )
        }
        if (mark < writes.size) {
            val discarded = writes.drop(mark)
            writes.subList(mark, writes.size).clear()
            if (manager != null) {
                // 不抛出：同上，抛出会跳过数据库的回滚
                invalidateDiscarded(this, discarded)?.let {
                    log.warn("Failed to register invalidations for the writes discarded on savepoint rollback.", it)
                }
            }
        }
    }

    /**
     * 本事务的同步仍注册在当前事务上（没有被挂起）。
     */
    val isCurrent: Boolean
        get() = TransactionSynchronizationManager.isSynchronizationActive() && this in TransactionSynchronizationManager.getSynchronizations()

    /**
     * 本事务已经结束，它的同步却没有得到回调（[OpenTransactions.ended]）；正常结束时已经执行过，什么也不做。按结果未知处理
     * （[Outcome.UNKNOWN]）。失败只记录日志：事务已经结束，抛给调用方也没有意义。
     */
    @Suppress("TooGenericExceptionCaught")
    fun abandoned() {
        try {
            complete(Outcome.UNKNOWN)
        } catch (e: Exception) {
            log.warn("Failed to invalidate the keys of a transaction whose synchronization was lost.", e)
        }
    }

    /**
     * 只执行一次：先失效登记的 key（结果未知时包括推迟的写入的 key，[invalidateWrites]）；回滚、结果未知或回滚过 savepoint 时再失效
     * 本事务内的填充（机制 1）；提交时最后执行没有被取代的写入（推迟的写入是本事务提交的值，不被填充的失效删掉），结果未知时只剩下
     * `clear`，外层事务仍未结束时改为移交给它（[handOver]）；最后抛出没有去向的失效失败。
     *
     * 执行期间（[Phase.COMPLETING]）去向与写入的失败处理可能经同一份登记补偿：补偿立即执行，取代尚未执行的同 key 写入（每个写入在
     * 执行之前才比较序号）。本线程上绑定为 [active]：`afterCompletion` 中同步已经清除，补偿也要找到这份登记。
     */
    private fun complete(outcome: Outcome) {
        if (phase != Phase.OPEN) {
            return
        }
        phase = Phase.COMPLETING
        val outer = completing.get()
        completing.set(this)
        try {
            var failure = if (outcome == Outcome.UNKNOWN) invalidateWrites() else null
            failure = merge(failure, invalidateTargets())
            if (outcome != Outcome.COMMITTED || savepointRolledBack) {
                failure = merge(failure, invalidateFills())
            }
            val enclosing = outer()
            if (enclosing != null) {
                failure = merge(failure, handOver(enclosing, outcome))
            } else if (outcome != Outcome.ROLLED_BACK) {
                runWrites()
            }
            failure?.let { throw it }
        } finally {
            phase = Phase.COMPLETED
            if (outer == null) completing.remove() else completing.set(outer)
        }
    }

    /**
     * 失效本事务内的填充（机制 1）；失败时返回它。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun invalidateFills(): Exception? = try {
        FillKey.invalidateAll(unregisteredFills())
        null
    } catch (e: Exception) {
        e
    }

    /**
     * 按登记顺序执行没有被取代的写入。补偿不改变 [writes]，只更新 [supersededAt]。
     */
    private fun runWrites() {
        for (write in writes) {
            if (!isSuperseded(write)) {
                write.action.run()
            }
        }
    }

    private fun isSuperseded(write: Write): Boolean = write.entry != null && (supersededAt[write.entry] ?: 0) >= write.sequence

    /**
     * [supersededAt] 与写入匹配的键：CoCache 的缓存按 [FillKey]，其它按 (缓存对象, key)。
     */
    private fun entryOf(cache: Cache<*, *>, key: Any): Any = FillKey.of(cache, key) ?: Entry(cache, key)

    /**
     * 逐个缓存失效登记的 key（[invalidateTarget]）：没有去向的失败返回第一个，其它作为它的 suppressed。
     */
    private fun invalidateTargets(): Exception? {
        var failure: Exception? = null
        for ((target, keys) in keysByTarget) {
            val error = invalidateTarget(target, keys) ?: continue
            val first = failure
            if (first == null) failure = error else first.addSuppressed(error)
        }
        return failure
    }

    /**
     * 失效一个去向的 [keys]：失败交给去向，没有去向时返回它。
     */
    @Suppress("UNCHECKED_CAST")
    private fun invalidateTarget(target: Target, keys: Collection<Any>): Exception? = reporting(target, keys) {
        (target.cache as Cache<Any, *>).invalidateAll(keys)
    }

    /**
     * 保留第一个失败，[next] 作为它的 suppressed。
     */
    private fun merge(first: Exception?, next: Exception?): Exception? {
        if (first == null) {
            return next
        }
        if (next != null && next !== first) {
            first.addSuppressed(next)
        }
        return first
    }

    /**
     * 对一个去向的 [keys] 执行 [block]：失败交给去向，没有去向时返回它。
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun reporting(target: Target, keys: Collection<Any>, block: () -> Unit): Exception? {
        try {
            block()
        } catch (e: Exception) {
            val onFailure = target.onFailure ?: return e
            onFailure.failed(e, keys)
        }
        return null
    }

    /**
     * 机制 1 要失效的 key：已登记失效的 key 刚刚随登记失效过，跳过。
     */
    private fun unregisteredFills(): List<FillKey> = filled.filterNot { it in registered }

    /**
     * 失效到目前为止登记的全部 key，不标记为已完成。不抛出：一个缓存失败只记录日志，事务结束时的失效兜底并照常报告失败。
     */
    @Suppress("TooGenericExceptionCaught", "UNCHECKED_CAST")
    private fun invalidateRegistered() {
        for ((target, keys) in keysByTarget) {
            try {
                (target.cache as Cache<Any, *>).invalidateAll(keys)
            } catch (e: Exception) {
                log.warn(
                    "Failed to invalidate ${keys.size} key(s) of cache [${target.cache.name}] on savepoint rollback; " +
                        "they are invalidated again when the transaction completes.",
                    e
                )
            }
        }
    }

    companion object {
        private val log = LogFactory.getLog(TransactionalOperations::class.java)

        /**
         * 本线程上正在执行提交操作的登记（[complete]），嵌套时是最内层的。
         */
        private val completing = ThreadLocal<TransactionalOperations>()

        /**
         * [manager] 的一个事务刚刚开始（[TransactionNestingListener]）：写事务立即登记，而不是等到第一次用到 CoCache。之后嵌套在其中的、
         * 另一个事务管理器的事务要找得到它，而那时已经不能再向它的同步列表注册。嵌套在可见的外层中的只读事务同样登记：
         * 其中回滚外层的 savepoint 时，Spring 只回调它的同步（[savepointRollback]）。
         *
         * @return 写事务的登记；只读事务没有未提交的数据，与没有事务同步的事务一样为 `null`
         */
        fun begun(manager: Any): TransactionalOperations? {
            val writes = inWriteTransaction()
            val nested = TransactionSynchronizationManager.isSynchronizationActive() &&
                OpenTransactions.visibleTo(manager).isNotEmpty()
            if (!writes && !nested) {
                return null
            }
            val operations = TransactionalOperations(manager)
            TransactionSynchronizationManager.registerSynchronization(operations)
            return operations.takeIf { writes }
        }

        /**
         * 最近的、未提交的数据对当前事务可见的外层事务的登记；没有时为 `null`。当前事务没有自己的同步（`SYNCHRONIZATION_NEVER`），
         * 或同步已经清除（`afterCompletion` 中）时同样适用。
         */
        fun enclosing(): TransactionalOperations? =
            OpenTransactions.visibleTo(OpenTransactions.currentManager()).firstOrNull()

        /**
         * 本线程处于非只读的实际事务中，且事务同步已激活。
         */
        private fun inWriteTransaction(): Boolean = TransactionSynchronizationManager.isSynchronizationActive() &&
            TransactionSynchronizationManager.isActualTransactionActive() &&
            !TransactionSynchronizationManager.isCurrentTransactionReadOnly()

        /**
         * 当前事务的回源是否要门控与记录（[forFills] 可能不为 `null`）；只看状态，不注册当前事务的登记。
         */
        fun coversFills(): Boolean = inWriteTransaction() || enclosing() != null

        /**
         * 门控与记录回源的登记：写事务中是当前事务的；当前事务不是写事务（如只读），或它的登记已经执行（`afterCommit` 中）时，
         * 是数据对它可见的外层写事务的。都没有时为 `null`。返回的总是仍可登记的。
         */
        fun forFills(): TransactionalOperations? {
            val current = if (inWriteTransaction()) current().takeIf { it.isOpen } else null
            return current ?: enclosing()
        }

        /**
         * 登记的入口：事务同步已激活时是当前事务的登记（[current]）；否则是本线程上正在执行提交操作的登记（`afterCompletion` 中
         * Spring 已经清除同步，补偿仍要参与先后，见类注释）；都没有时为 `null`，调用方直接执行。
         */
        fun active(): TransactionalOperations? =
            if (TransactionSynchronizationManager.isSynchronizationActive()) current() else completing.get()

        /**
         * 当前事务的登记：在当前事务自己的同步列表中查找，第一次登记时注册。调用方保证事务同步已激活。
         */
        fun current(): TransactionalOperations {
            existing()?.let { return it }
            val operations = TransactionalOperations(OpenTransactions.currentManager())
            TransactionSynchronizationManager.registerSynchronization(operations)
            return operations
        }

        /**
         * 当前事务已有的登记；没有登记过时为 `null`。调用方保证事务同步已激活。
         */
        private fun existing(): TransactionalOperations? =
            TransactionSynchronizationManager.getSynchronizations().firstNotNullOfOrNull { it as? TransactionalOperations }

        /**
         * 当前事务即将提交（[TransactionNestingListener.beforeCommit]，此时全部同步的 `beforeCommit` 都已执行）：在其中才第一次注册的登记
         * 收不到自己的 [TransactionalOperations.beforeCommit]，在这里补上。
         */
        fun committing() {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                existing()?.commitAttempted = true
            }
        }
    }
}
