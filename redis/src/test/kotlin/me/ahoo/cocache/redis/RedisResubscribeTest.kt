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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.NodeId
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * 订阅连接断开之后，Lettuce 重放的重新订阅被 Redis 拒绝（它只记录日志）：节点不能就此收不到失效、心跳却报告正常。
 * 服务端是 [FakePubSubServer]，不需要 Redis。
 */
@Timeout(60)
class RedisResubscribeTest {
    private val order = Keyspace("cocache:", "order")
    private val product = Keyspace("cocache:", "product")

    private fun options(mode: RedisChannelMode) = RedisBackendOptions(
        channelMode = mode,
        heartbeat = Duration.ofMillis(100),
        commandTimeout = Duration.ofMillis(500)
    )

    private fun RedisBackend.publish(keyspace: Keyspace, key: String) = Suspending.await {
        channel.publish(keyspace, InvalidationFrame.encode(NodeId.random(), listOf(keyspace.storagePrefix + key)))
    }

    /**
     * 之后发布的失效都能收到：确认之前的发布会丢失（由重置兜底），所以反复发布，直到收到。
     */
    private fun RedisBackend.awaitHears(keyspace: Keyspace, listener: RecordingListener, key: String) =
        awaitCondition("the listener of $keyspace hears $key") {
            publish(keyspace, key)
            listener.received.contains(listOf(key))
        }

    /**
     * Cluster 的 Sharded 模式：同一主节点上有两个不同 slot 的频道时，Lettuce 把它们放进一条 `SSUBSCRIBE` 重放，Redis 以 `CROSSSLOT`
     * 整条拒绝。由心跳逐个频道重新订阅，两个频道都重置并恢复收到失效。
     */
    @Test
    fun shardedChannelsInDifferentSlotsRecoverFromAReconnect() {
        FakeCluster(1).use { cluster ->
            val server = cluster.nodes.single()
            RedisBackend.cluster(cluster.uris, options(RedisChannelMode.SHARDED)).use { backend ->
                val listeners = listOf(order, product).associateWith { RecordingListener() }
                listeners.forEach { (keyspace, listener) -> backend.channel.subscribe(keyspace, listener) }
                listeners.forEach { (keyspace, listener) -> backend.awaitHears(keyspace, listener, "before") }
                val resets = listeners.mapValues { it.value.resets.get() }

                server.killSubscribers()
                awaitCondition("the replay carries both channels") { server.subscribes.any { it.size == 2 } }

                listeners.forEach { (keyspace, listener) ->
                    awaitCondition("$keyspace is reset") { listener.resets.get() > resets.getValue(keyspace) }
                    backend.awaitHears(keyspace, listener, "after")
                }
                awaitCondition("the heartbeat is healthy again") { backend.heartbeatHealthy }
            }
        }
    }

    /**
     * 默认的经典模式：重放的 `SUBSCRIBE` 被拒绝（长时间运行的脚本期间的 `BUSY`、内存打满时的 `OOM` 等）时，连接上没有任何订阅、PING 却成功。
     * 直到重新订阅得到确认，每次心跳都重置订阅者并报告降级。
     */
    @Test
    fun aRefusedResubscribeIsRetriedAndReportedUntilConfirmed() {
        FakePubSubServer().use { server ->
            RedisBackend.standalone(server.uri, options(RedisChannelMode.PUBSUB)).use { backend ->
                val listener = RecordingListener()
                backend.channel.subscribe(order, listener)
                backend.awaitHears(order, listener, "before")

                server.refusal = "BUSY Redis is busy running a script."
                server.killSubscribers()
                awaitCondition("the heartbeat reports the lost subscription") {
                    backend.heartbeatFailure?.contains("cocache:inv:order") == true
                }
                val resets = listener.resets.get()
                awaitCondition("every heartbeat resets the subscriber") { listener.resets.get() >= resets + 3 }
                backend.heartbeatHealthy.assert().isFalse()

                server.refusal = null
                backend.awaitHears(order, listener, "after")
                awaitCondition("the heartbeat is healthy again") { backend.heartbeatHealthy }
                // 恢复之后不再重置
                val settled = listener.resets.get()
                val subscribes = server.subscribes.size
                backend.awaitHears(order, listener, "settled")
                listener.resets.get().assert().isEqualTo(settled)
                server.subscribes.size.assert().isEqualTo(subscribes)
            }
        }
    }

    /**
     * Redis 不可用期间每次心跳只报告一次 PING 失败、每个频道只重置一次：不逐个频道重新订阅，否则缓存多时每次心跳都多出一批日志。
     */
    @ParameterizedTest
    @EnumSource(RedisChannelMode::class)
    fun anOutageIsReportedOncePerHeartbeat(mode: RedisChannelMode) {
        val server = when (mode) {
            RedisChannelMode.PUBSUB -> FakePubSubServer()
            RedisChannelMode.SHARDED -> FakeCluster(1).nodes.single()
        }
        val backend = when (mode) {
            RedisChannelMode.PUBSUB -> RedisBackend.standalone(server.uri, options(mode))
            RedisChannelMode.SHARDED -> RedisBackend.cluster(listOf(server.uri), options(mode))
        }
        backend.use {
            val listeners = List(5) { RecordingListener() }
            listeners.forEachIndexed { index, listener ->
                backend.channel.subscribe(Keyspace("cocache:", "c$index"), listener)
            }
            server.close()
            awaitCondition("the heartbeat fails") { !backend.heartbeatHealthy }
            val before = listeners.map { it.resets.get() }
            val warnings = captureWarnings {
                awaitCondition("five more failed heartbeats") { listeners.first().resets.get() >= before.first() + 5 }
            }
            warnings.assert().noneMatch { it.contains("resubscribe failed") }
            val resets = listeners.mapIndexed { index, listener -> listener.resets.get() - before[index] }
            val failedHeartbeats = warnings.count { it.startsWith(HEARTBEAT_FAILED) }
            failedHeartbeats.assert().isBetween(resets.min() - 1, resets.max() + 1)
        }
    }

    private fun captureWarnings(block: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("me.ahoo.cocache.redis") as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.toList().filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    /**
     * 重连之后完成握手、却不再应答的节点连接（半开）：未确认的频道照样探测它的确认节点，PING 超时后断开，之后恢复。
     */
    @Test
    fun aShardedNodeConnectionThatGoesSilentAfterAReconnectIsReplaced() {
        FakeCluster(1).use { cluster ->
            val server = cluster.nodes.single()
            RedisBackend.cluster(cluster.uris, options(RedisChannelMode.SHARDED)).use { backend ->
                val listener = RecordingListener()
                backend.channel.subscribe(order, listener)
                backend.awaitHears(order, listener, "before")

                server.muteNewConnections = true
                server.killSubscribers()
                awaitCondition("reconnected to a silent server") { server.mutedConnections > 0 }
                server.muteNewConnections = false
                backend.awaitHears(order, listener, "after")
                awaitCondition("the heartbeat is healthy again") { backend.heartbeatHealthy }
            }
        }
    }

    private companion object {
        const val HEARTBEAT_FAILED = "Invalidation channel heartbeat failed"
    }
}
