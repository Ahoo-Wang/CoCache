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

package me.ahoo.cocache.redis

import io.lettuce.core.RedisConnectionStateListener
import io.lettuce.core.RedisFuture
import io.lettuce.core.cluster.SlotHash
import io.lettuce.core.cluster.models.partitions.Partitions
import io.lettuce.core.cluster.models.partitions.RedisClusterNode
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubListener
import io.lettuce.core.pubsub.RedisPubSubListener
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.mockk.every
import io.mockk.mockk
import me.ahoo.cocache.api.spi.InvalidationListener
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.NodeId
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/*
 * 失效通道单元测试共用的桩：按方法名应答的 Lettuce 接口代理、已完成的 RedisFuture、记录回调的订阅者。
 */

internal fun connectionsOf(pubSub: StatefulRedisPubSubConnection<ByteArray, ByteArray>): RedisConnections {
    val connections = mockk<RedisConnections>()
    every { connections.pubSub } returns pubSub
    every { connections.join(any<CompletableFuture<Any?>>()) } answers { firstArg<CompletableFuture<Any?>>().get() }
    every { connections.joinAll(any<List<CompletableFuture<Any?>>>()) } answers {
        firstArg<List<CompletableFuture<Any?>>>().map { runCatching { it.get() } }
    }
    return connections
}

/**
 * 按方法名应答的代理，未列出的方法抛出 [UnsupportedOperationException]。连接的 `addListener` 有两种：连接状态的监听器
 * （[RedisConnectionStateListener]）直接忽略（断线由 `RedisResubscribeTest` 在真实的连接上检验），只有 Pub/Sub 的监听器交给 [answers]。
 */
internal inline fun <reified T> stub(vararg answers: Pair<String, (Array<out Any?>) -> Any?>): T {
    val byName = answers.toMap()
    return proxy { method, args ->
        if (method.name == "addListener" && args.firstOrNull() is RedisConnectionStateListener) {
            return@proxy null
        }
        val answer = byName[method.name] ?: throw UnsupportedOperationException(method.name)
        answer(args)
    }
}

/**
 * 集群订阅连接的桩中，各节点连接（以端口区分）自己的监听器。
 */
internal class NodeListeners {
    private val byPort = HashMap<Int, MutableList<RedisPubSubListener<ByteArray, ByteArray>>>()
    private var cluster: RedisClusterPubSubListener<ByteArray, ByteArray>? = null

    /**
     * 登记集群的监听器，供 [confirmByOwner] 使用。
     */
    fun addCluster(listener: Any?): Any? {
        @Suppress("UNCHECKED_CAST")
        cluster = listener as RedisClusterPubSubListener<ByteArray, ByteArray>
        return null
    }

    /**
     * [keyspace] 的频道由 [partitions] 中它的所属主节点确认。
     */
    fun confirmByOwner(partitions: Partitions, keyspace: Keyspace) {
        val channel = RedisInvalidationChannel.channelOf(keyspace).toByteArray()
        confirm(requireNotNull(cluster), partitions.getMasterBySlot(SlotHash.getSlot(channel)), channel)
    }

    fun add(port: Int, listener: Any?): Any? {
        @Suppress("UNCHECKED_CAST")
        byPort.getOrPut(port) { ArrayList() }.add(listener as RedisPubSubListener<ByteArray, ByteArray>)
        return null
    }

    fun clear() = byPort.clear()

    /**
     * [node] 的连接确认了 [channel]：同 Lettuce，先回调集群的监听器 [cluster]，再回调这条连接自己的。
     */
    fun confirm(cluster: RedisClusterPubSubListener<ByteArray, ByteArray>, node: RedisClusterNode, channel: ByteArray) {
        cluster.ssubscribed(node, channel, 1)
        byPort[node.uri.port].orEmpty().toList().forEach { it.ssubscribed(channel, 1) }
    }
}

internal class RecordingListener : InvalidationListener {
    val resets = AtomicInteger()
    val received = CopyOnWriteArrayList<List<String>>()

    override fun onInvalidated(keys: List<String>, origin: NodeId) {
        received.add(keys)
    }

    override fun onReset() {
        resets.incrementAndGet()
    }
}

/**
 * 每次回调都抛出 [error] 的订阅者。
 */
internal class ThrowingListener(@Volatile var error: Throwable) : InvalidationListener {
    override fun onInvalidated(keys: List<String>, origin: NodeId) = throw error

    override fun onReset() = throw error
}

internal inline fun <reified T> proxy(crossinline handler: (java.lang.reflect.Method, Array<out Any?>) -> Any?): T {
    return java.lang.reflect.Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java)
    ) { _, method, args ->
        handler(method, args ?: emptyArray())
    } as T
}

internal fun <T> completed(value: T): RedisFuture<T> = FutureAdapter(CompletableFuture.completedFuture(value))

internal fun <T> failed(error: Throwable): RedisFuture<T> = FutureAdapter(CompletableFuture.failedFuture(error))

internal class FutureAdapter<T>(private val future: CompletableFuture<T>) :
    RedisFuture<T>,
    java.util.concurrent.CompletionStage<T> by future,
    java.util.concurrent.Future<T> by future {
    override fun getError(): String? = null

    override fun await(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean = true

    override fun toCompletableFuture(): CompletableFuture<T> = future
}
