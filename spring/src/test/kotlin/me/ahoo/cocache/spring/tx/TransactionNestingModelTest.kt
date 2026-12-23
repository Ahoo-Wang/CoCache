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
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * 事务随机嵌套的模型（[Setup]）：每个种子随机执行写一行并随后失效或 `@CachePut`（包括在同步的 `beforeCommit` 中）、读取、同步回调中的
 * 读取、各种传播行为的嵌套、回滚与报错的提交（其实生效或没有生效，Spring 报告结果未知或回滚，[Commit]），在安静点由别的线程读取与提交。
 * 一行只在写它的事务结束之后才由别的事务写（数据库的行锁）。全部结束之后，缓存中的值必须等于已提交的数据，线程上不留下记录。
 * 失败时输出种子与步骤，以 [seeds] 换成那一个种子重放。
 */
class TransactionNestingModelTest {
    private val seeds = 1L..2_000L

    /**
     * @param nesting 监听器是否记录事务；`null` 表示没有监听器
     */
    private enum class Setup(val managers: List<String>, val nesting: Boolean?) {
        TWO_MANAGERS(listOf("O", "A"), nesting = true),

        /** starter 在只有一个事务管理器时的装配。 */
        SINGLE_MANAGER(listOf("O"), nesting = false),

        /** 不用 starter。CoCache 的第一次登记发生在 `beforeCommit` 中时，不知道已经尝试提交：这个限制不在模型中。 */
        SINGLE_MANAGER_WITHOUT_LISTENER(listOf("O"), nesting = null),
    }

    private inner class Side(val name: String, val runtime: CacheRuntime, nesting: Boolean?) {
        val tm = InMemoryTransactionManager().apply {
            if (nesting != null) addListener(TransactionNestingListener(this) { nesting })
        }
        val cache: Cache<String, String> = runtime.create(
            cacheSpec(name) {
                codec = StringCodec
                loader = CacheLoader { tm.read(it) }
            }
        )

        /** 当前绑定的事务（栈顶为当前；null 表示挂起到无事务）。 */
        val bound = ArrayDeque<Tx?>()
        val locks = HashMap<String, Tx>()
    }

    private class Tx(val readOnly: Boolean, val rollback: Boolean) {
        /** 正在其中、将要回滚的 savepoint 数。 */
        var undoing = 0

        /** 此刻写入的行之后会被撤销：应用因此不一定失效它。 */
        val undone: Boolean
            get() = rollback || undoing > 0
    }

    private val pool = Executors.newSingleThreadExecutor()
    private fun <T> other(block: () -> T): T = pool.submit(Callable(block)).get()

    /**
     * 一次提交是否报错、数据是否其实已经提交，以及报错时 Spring 报告的状态（[InMemoryTransactionManager.commitFailure]）。
     */
    private enum class Commit(val applied: Boolean, val failure: ((String) -> RuntimeException)?) {
        ACKNOWLEDGED(true, null),
        APPLIED_REPORTED_UNKNOWN(true, ::TransactionSystemException),
        APPLIED_REPORTED_ROLLED_BACK(true, ::DataAccessResourceFailureException),
        FAILED_REPORTED_UNKNOWN(false, ::TransactionSystemException),
        FAILED_REPORTED_ROLLED_BACK(false, ::DataAccessResourceFailureException),
    }

    private val failedCommits = Commit.entries.filter { it.failure != null }

    private inner class Run(seed: Long, val setup: Setup) {
        val random = Random(seed)
        val trace = StringBuilder()
        val runtime = CacheRuntime.builder().backend(InMemoryBackend())
            .fillObserver(TransactionalFillObserver({ true }, { FillInTransaction.REGISTERED_KEYS })).build()
        val sides = setup.managers.map { Side(it, runtime, setup.nesting) }
        val springs = TransactionAwareSpringCacheManager(CoCacheSpringCacheManager(runtime))
        val invalidator = TransactionalInvalidator()
        val keys = listOf("x", "y")
        var version = 0
        var budget = 14

        fun log(depth: Int, text: String) = trace.append("  ".repeat(depth)).append(text).append('\n')

        fun refresh(side: Side, key: String, value: String): String {
            val spring = requireNotNull(springs.getCache(side.name))
            return when (random.nextInt(5)) {
                0 -> "evict".also { spring.evict(key) }
                1 -> "invalidator".also { invalidator.invalidate(side.cache, key) }
                2 -> "evictIfPresent".also { spring.evictIfPresent(key) }
                else -> "put".also { spring.put(key, value) }
            }
        }

        /**
         * 在 [side] 的当前事务中写一行，随后失效或 `@CachePut`；写入之后会被撤销时不一定。
         */
        fun write(side: Side, key: String, depth: Int, where: String = "") {
            val tx = side.bound.lastOrNull()
            if (tx == null || tx.readOnly || (side.locks[key] ?: tx) !== tx) return
            side.locks[key] = tx
            val value = "v${++version}"
            side.tm.write(key, value)
            val refreshed = if (tx.undone && random.nextBoolean()) "" else " then ${refresh(side, key, value)}"
            log(depth, "${where}write ${side.name}.$key=$value$refreshed")
        }

        @Suppress("CyclomaticComplexMethod")
        fun step(depth: Int) {
            val side = sides.random(random)
            val key = keys.random(random)
            when (random.nextInt(11)) {
                0, 1, 2 -> write(side, key, depth)
                3, 4 -> log(depth, "read ${side.name}.$key -> ${side.cache[key]}")
                5 -> log(depth, "other reads ${side.name}.$key -> ${other { side.cache[key] }}")
                6 -> if (key !in side.locks) {
                    val value = "w${++version}"
                    val how = other {
                        TransactionTemplate(side.tm).execute {
                            side.tm.write(key, value)
                            refresh(side, key, value)
                        }
                    }
                    log(depth, "other commits ${side.name}.$key=$value with $how")
                }
                7 -> if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    val late = random.nextBoolean()
                    log(depth, "register ${if (late) "afterCompletion" else "afterCommit"} read ${side.name}.$key")
                    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                        override fun afterCommit() {
                            if (!late) log(depth, "afterCommit read ${side.name}.$key -> ${side.cache[key]}")
                        }

                        override fun afterCompletion(status: Int) {
                            if (late) log(depth, "afterCompletion read ${side.name}.$key -> ${side.cache[key]}")
                        }
                    })
                }
                8 -> if (setup.nesting != null && TransactionSynchronizationManager.isSynchronizationActive()) {
                    log(depth, "register beforeCommit write ${side.name}.$key")
                    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                        override fun beforeCommit(readOnly: Boolean) = write(side, key, depth, "beforeCommit ")
                    })
                }
                else -> if (depth < 4) nested(side, depth)
            }
        }

        @Suppress("CyclomaticComplexMethod")
        fun nested(side: Side, depth: Int) {
            val existing = side.bound.lastOrNull()
            val choices = buildList {
                add(TransactionDefinition.PROPAGATION_REQUIRED)
                add(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
                add(TransactionDefinition.PROPAGATION_NESTED)
                add(TransactionDefinition.PROPAGATION_SUPPORTS)
                add(TransactionDefinition.PROPAGATION_NOT_SUPPORTED)
            }
            val propagation = choices.random(random)
            val readOnly = random.nextInt(4) == 0
            val template = TransactionTemplate(side.tm).apply {
                propagationBehavior = propagation
                isReadOnly = readOnly
            }
            val starts = when (propagation) {
                TransactionDefinition.PROPAGATION_REQUIRES_NEW -> true
                TransactionDefinition.PROPAGATION_REQUIRED, TransactionDefinition.PROPAGATION_NESTED -> existing == null
                else -> false
            }
            val savepoint = propagation == TransactionDefinition.PROPAGATION_NESTED && existing != null
            val rollback = (starts || savepoint) && random.nextInt(3) == 0
            val commitFails = starts && !rollback && random.nextInt(4) == 0
            val commit = if (commitFails) failedCommits.random(random) else Commit.ACKNOWLEDGED
            val tx = when {
                starts -> Tx(readOnly, rollback || !commit.applied)
                propagation == TransactionDefinition.PROPAGATION_NOT_SUPPORTED -> null
                else -> existing
            }
            log(depth, "${side.name} propagation=$propagation readOnly=$readOnly starts=$starts savepoint=$savepoint {")
            side.bound.addLast(tx)
            if (savepoint && rollback) requireNotNull(existing).undoing++
            try {
                template.executeWithoutResult { status ->
                    repeat(random.nextInt(1, 6)) { if (budget-- > 0) step(depth + 1) }
                    if (rollback) status.setRollbackOnly()
                    commit.failure?.let { failure ->
                        side.tm.commitFailure = failure
                        side.tm.failCommit = !commit.applied
                        side.tm.failAfterCommit = commit.applied
                    }
                }
            } catch (e: TransactionSystemException) {
                check(commit.failure != null) { "Unexpected: $e" }
            } catch (e: DataAccessResourceFailureException) {
                check(commit.failure != null) { "Unexpected: $e" }
            } finally {
                side.tm.failCommit = false
                side.tm.failAfterCommit = false
            }
            side.bound.removeLast()
            if (savepoint && rollback) requireNotNull(existing).undoing--
            if (starts) side.locks.values.removeAll { it === tx }
            log(depth, "} ${if (rollback) "ROLLBACK" else "end $commit"}")
        }

        fun run(): String? {
            try {
                for (side in sides) {
                    for (key in keys) {
                        TransactionTemplate(side.tm).executeWithoutResult { side.tm.write(key, "init") }
                        if (random.nextBoolean()) side.cache[key]
                    }
                }
                while (budget > 0) {
                    budget--
                    nested(sides.random(random), 0)
                }
                for (side in sides) {
                    for (key in keys) {
                        val cached = other { side.cache[key] }
                        val row = other { side.tm.read(key) }
                        if (cached != row) return "$trace=> ${side.name}.$key cached=$cached committed=$row"
                    }
                }
                if (OpenTransactions.currentManager() != null) return "$trace=> open transactions left on the thread"
                return null
            } finally {
                runtime.close()
            }
        }
    }

    @AfterEach
    fun destroy() = pool.shutdown()

    @Test
    fun theCacheEndsWithTheCommittedRows() = verify(Setup.TWO_MANAGERS)

    @Test
    fun theCacheEndsWithTheCommittedRowsOfASingleManager() = verify(Setup.SINGLE_MANAGER)

    @Test
    fun theCacheEndsWithTheCommittedRowsWithoutAListener() = verify(Setup.SINGLE_MANAGER_WITHOUT_LISTENER)

    private fun verify(setup: Setup) {
        val failures = seeds.mapNotNull { seed -> Run(seed, setup).run()?.let { seed to it } }
        val shortest = failures.minByOrNull { it.second.length }
        failures.size.assert()
            .withFailMessage { "${failures.size} of ${seeds.count()} seeds failed; seed=${shortest?.first}\n${shortest?.second}" }
            .isZero()
    }
}
