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

package me.ahoo.cocache.core

import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.CacheWriteException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.function.Function
import java.util.function.Supplier

/**
 * 失败的分类与暂时失败的降级辅助：调用方据此决定稍后重试或降级服务，不必逐个捕获异常类型，也不必在调用处写宽泛的 `catch`。
 * 现有的异常类型与它们的父类不变。
 *
 * ```kotlin
 * // 同步或挂起调用（内联函数，支持 suspend 与非局部 return）
 * val user = CacheFailures.recoverTransient({ users[id] }) { fallback(id) }
 *
 * // 异步调用
 * val future = CacheFailures.recoverTransient(users.async().get(id)) { fallback(id) }
 * ```
 */
object CacheFailures {
    /**
     * [error] 是否是暂时的失败：稍后重试或降级服务可能成功。先拆开 [CompletionException] 与 [ExecutionException]
     * （异步视图的 future 以原始异常完成，`join()` / `get()` 会再包一层）。
     *
     * - `true`：回源超时（[SourceLoadTimeoutException]）、回源被拒绝（[SourceLoadRejectedException]）、回源被取消
     *   （[SourceLoadCancelledException]）；L1 读取或写入失败（[CacheReadException]、[CacheWriteException]：故障、命令超时、断线），
     *   cause 是 [ForeignFormatException] 的除外：L1 中是读不懂的内容，重试读到的仍是同一份，要升级节点或处理那个 key。
     * - `false`：其余异常，包括后端缺少能力时的 [UnsupportedOperationException] 与数据源（loader）自己抛出的异常。
     *
     * 结果未知的写入（[CacheWriteException.outcomeUnknown]）也是暂时的失败，但重试之前要先确认它是否已经生效（条件写入见
     * `Store.putIfMatch`）。
     */
    @JvmStatic
    fun isTransient(error: Throwable): Boolean = isTransientUnwrapped(unwrap(error))

    /**
     * 执行 [action]；若抛出按 [isTransient] 判定的暂时失败，则把拆开 [CompletionException] / [ExecutionException]
     * 后的异常交给 [fallback] 返回后备结果，其余异常与 [Error] 原样抛出。
     *
     * 这是内联函数，同时适用于同步代码与协程 `suspend` 调用（支持挂起与非局部 `return`），也不会把宽泛的 `catch`
     * 暴露给调用方的静态检查（如 Detekt 的 `TooGenericExceptionCaught`）。`CancellationException`、
     * `InterruptedException`、cause 为 [ForeignFormatException] 的缓存异常与数据源异常均不属于暂时失败，不会进入
     * [fallback]；[fallback] 自己抛出的异常也原样向上传播。
     *
     * 结果未知的写入（[CacheWriteException.outcomeUnknown] 为 `true`）也是暂时失败，不要在 [fallback] 中直接盲目重试
     * 非幂等写入，应先确认它是否已经生效。
     */
    @JvmSynthetic
    @Suppress("TooGenericExceptionCaught")
    inline fun <T> recoverTransient(action: () -> T, fallback: (Throwable) -> T): T = try {
        action()
    } catch (e: Exception) {
        if (isTransient(e)) fallback(unwrap(e)) else throw e
    }

    /**
     * Java 同步调用方的重载：执行 [action]；若抛出按 [isTransient] 判定的暂时失败，则把拆开 [CompletionException] /
     * [ExecutionException] 后的异常交给 [fallback] 返回后备结果，其余异常与 [Error] 原样抛出。
     *
     * `CancellationException`、`InterruptedException`、cause 为 [ForeignFormatException] 的缓存异常与数据源异常均不会进入
     * [fallback]；[fallback] 自己抛出的异常原样向上传播。对结果未知的写入（[CacheWriteException.outcomeUnknown] 为 `true`），
     * 不要在 [fallback] 中直接盲目重试非幂等写入，应先确认它是否已经生效。
     */
    @JvmStatic
    fun <T> recoverTransient(action: Supplier<T>, fallback: Function<Throwable, T>): T =
        recoverTransient(action::get, fallback::apply)

    /**
     * 异步调用的降级辅助：若 [stage] 以按 [isTransient] 判定的暂时失败结束，则把拆开 [CompletionException] /
     * [ExecutionException] 后的异常交给 [fallback] 生成后备结果；其余失败不调用 [fallback]，以拆包后的原始异常失败，
     * 避免二次包装 [CompletionException]。
     *
     * 对结果未知的写入（[CacheWriteException.outcomeUnknown] 为 `true`），不要在 [fallback] 中直接盲目重试非幂等写入，
     * 应先确认它是否已经生效；若 [fallback] 自身需要阻塞或异步执行，请改用 [recoverTransientCompose]。
     */
    @JvmStatic
    fun <T> recoverTransient(
        stage: CompletionStage<T>,
        fallback: Function<Throwable, T>,
    ): CompletableFuture<T> = stage.exceptionallyCompose { error ->
        val failure = unwrap(error)
        if (isTransientUnwrapped(failure)) {
            CompletableFuture.completedFuture(fallback.apply(failure))
        } else {
            CompletableFuture.failedFuture(failure)
        }
    }.toCompletableFuture()

    /**
     * 异步调用的异步降级辅助（对应 `CompletableFuture.exceptionallyCompose`）：若 [stage] 以按 [isTransient] 判定的暂时失败结束，
     * 则把拆开 [CompletionException] / [ExecutionException] 后的异常交给 [fallback] 返回后备 [CompletionStage]；其余失败不调用
     * [fallback]，以拆包后的原始异常失败，避免二次包装 [CompletionException]。
     *
     * 对结果未知的写入（[CacheWriteException.outcomeUnknown] 为 `true`），不要在 [fallback] 中直接盲目重试非幂等写入，
     * 应先确认它是否已经生效。
     */
    @JvmStatic
    fun <T> recoverTransientCompose(
        stage: CompletionStage<T>,
        fallback: Function<Throwable, out CompletionStage<T>>,
    ): CompletableFuture<T> = stage.exceptionallyCompose { error ->
        val failure = unwrap(error)
        if (isTransientUnwrapped(failure)) {
            fallback.apply(failure)
        } else {
            CompletableFuture.failedFuture(failure)
        }
    }.toCompletableFuture()

    @PublishedApi
    internal fun unwrap(error: Throwable): Throwable {
        var failure: Throwable = error
        while (failure is CompletionException || failure is ExecutionException) {
            failure = failure.cause ?: break
        }
        return failure
    }

    private fun isTransientUnwrapped(failure: Throwable): Boolean = when (failure) {
        is SourceLoadTimeoutException, is SourceLoadRejectedException, is SourceLoadCancelledException -> true
        is CacheReadException, is CacheWriteException -> failure.cause !is ForeignFormatException
        else -> false
    }
}
