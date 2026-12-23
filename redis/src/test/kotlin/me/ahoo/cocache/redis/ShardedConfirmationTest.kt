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

import io.lettuce.core.RedisURI
import io.lettuce.core.cluster.SlotHash
import io.lettuce.core.cluster.models.partitions.Partitions
import io.lettuce.core.cluster.models.partitions.RedisClusterNode
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubListener
import io.lettuce.core.cluster.pubsub.StatefulRedisClusterPubSubConnection
import io.lettuce.core.cluster.pubsub.api.async.RedisClusterPubSubAsyncCommands
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.pubsub.api.async.RedisPubSubAsyncCommands
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.NodeId
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cluster 的 Sharded 模式：频道由哪个节点承载，只认被监视的节点连接上的确认。
 */
class ShardedConfirmationTest {
    @Test
    fun shardedChannelResubscribesWhenAcknowledgedByNonOwner() {
        val cluster = FakeClusterPubSub()
        val owner = cluster.owner
        val replica = cluster.replica
        cluster.replicaOwnsTheSlots()
        val pinged = cluster.pinged
        val subscribes = cluster.subscribes
        val staleUnsubscribes = cluster.staleUnsubscribes
        val pubSub = cluster.pubSub
        val listener = RecordingListener()
        ShardedInvalidationChannel(connectionsOf(pubSub), Duration.ofHours(1), Duration.ofMillis(10)).use { channel ->
            channel.subscribe(NS, listener)
            val handler = requireNotNull(cluster.listener)
            val ns = "cocache:inv:ns".toByteArray()
            cluster.confirm(replica, ns)
            channel.subscribedNode(NS).assert().isEqualTo(ShardedInvalidationChannel.HostAndPort("localhost", 7003))
            listener.resets.get().assert().isEqualTo(1)
            channel.ping()
            pinged.assert().containsExactly(7003)
            subscribes.get().assert().isEqualTo(1)

            // 故障切换之后仍由旧主节点承载：心跳判定订阅丢失，重置、在旧节点上退订并重新订阅，同时探测新的主节点
            cluster.failover()
            pinged.clear()
            channel.ping()
            listener.resets.get().assert().isEqualTo(2)
            staleUnsubscribes.get().assert().isEqualTo(1)
            subscribes.get().assert().isEqualTo(2)
            pinged.assert().containsExactly(7000)

            // 旧节点的退订回执被忽略
            handler.sunsubscribed(replica, ns, 0)
            listener.resets.get().assert().isEqualTo(2)
            cluster.confirm(owner, ns)
            channel.subscribedNode(NS).assert().isEqualTo(ShardedInvalidationChannel.HostAndPort("localhost", 7000))
            listener.resets.get().assert().isEqualTo(3)
            // 非确认节点发来的退订同样忽略
            handler.sunsubscribed(replica, ns, 0)
            listener.resets.get().assert().isEqualTo(3)
            // 确认节点的退订（slot 迁移）：重置并重新订阅
            handler.sunsubscribed(owner, ns, 0)
            listener.resets.get().assert().isEqualTo(4)
            awaitCondition("resubscribe attempted") { subscribes.get() == 3 }
            handler.smessage(owner, ns, InvalidationFrame.encode(NodeId.random(), listOf("cocache:ns:k")))
            listener.received.assert().containsExactly(listOf("k"))
            // 确认来自没有被监视的连接（未知的节点，或“已知”节点的另一条连接）：不记录节点，心跳探测所属主节点，重置并重新订阅
            listOf(null, replica).forEachIndexed { index, node ->
                handler.ssubscribed(node, ns, 1)
                channel.subscribedNode(NS).assert().isNull()
                pinged.clear()
                channel.ping()
                pinged.assert().containsExactly(7000)
                listener.resets.get().assert().isEqualTo(6 + index * 2)
                subscribes.get().assert().isEqualTo(4 + index)
            }
            // 由被监视的连接确认之后不再重新订阅
            cluster.confirm(owner, ns)
            channel.ping()
            listener.resets.get().assert().isEqualTo(9)
            subscribes.get().assert().isEqualTo(5)
        }
    }

    /**
     * 宕机的旧主节点以副本回来：在它上面的退订没有得到回执，Lettuce 又重放了订阅。它的连接仍被监视，下一次心跳再次退订并回到所属主节点，
     * 不留下重复的订阅。
     */
    @Test
    fun aSubscriptionReplayedOnTheReturningOldMasterIsRemoved() {
        val cluster = FakeClusterPubSub()
        cluster.replicaOwnsTheSlots()
        val ns = "cocache:inv:ns".toByteArray()
        ShardedInvalidationChannel(
            connectionsOf(cluster.pubSub),
            Duration.ofHours(1),
            Duration.ofMillis(10)
        ).use { channel ->
            channel.subscribe(NS, RecordingListener())
            cluster.confirm(cluster.replica, ns)
            cluster.failover()
            channel.ping()
            cluster.confirm(cluster.owner, ns)
            repeat(2) { channel.ping() }
            cluster.staleUnsubscribes.get().assert().isEqualTo(1)

            cluster.confirm(cluster.replica, ns)
            channel.subscribedNode(NS).assert().isEqualTo(ShardedInvalidationChannel.HostAndPort("localhost", 7003))
            channel.ping()
            cluster.staleUnsubscribes.get().assert().isEqualTo(2)
            cluster.subscribes.get().assert().isEqualTo(3)
        }
    }

    /**
     * 两个节点（所属主节点 7000 与其副本 7003）的集群订阅连接桩：记录 SSUBSCRIBE、节点 PING 与旧节点上的退订。
     */
    private inner class FakeClusterPubSub {
        var listener: RedisClusterPubSubListener<ByteArray, ByteArray>? = null
        val subscribes = AtomicInteger()
        val staleUnsubscribes = AtomicInteger()
        val pinged = CopyOnWriteArrayList<Int>()
        val owner =
            clusterNode("owner", 7000, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM)
        val replica = clusterNode("replica", 7003, emptyList(), RedisClusterNode.NodeFlag.REPLICA)
        private var partitions = partitionsOf(owner, replica)
        private val async = stub<RedisClusterPubSubAsyncCommands<ByteArray, ByteArray>>(
            "ssubscribe" to {
                subscribes.incrementAndGet()
                completed<Void?>(null)
            },
        )
        val pubSub = stub<StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>>(
            "setNodeMessagePropagation" to { null },
            "addListener" to { args ->
                @Suppress("UNCHECKED_CAST")
                listener = args[0] as RedisClusterPubSubListener<ByteArray, ByteArray>
                null
            },
            "async" to { async },
            "getPartitions" to { partitions },
            "getConnectionAsync" to { args ->
                // 同 Lettuce：每个节点一条缓存的连接
                CompletableFuture.completedFuture(nodeConnections.getOrPut(args[1] as Int) { nodeConnection(args[1] as Int) })
            },
        )
        private val nodeConnections = HashMap<Int, StatefulRedisPubSubConnection<ByteArray, ByteArray>>()
        private val nodeListeners = NodeListeners()

        fun replicaOwnsTheSlots() {
            partitions = partitionsOf(
                clusterNode("replica", 7003, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM),
                clusterNode("owner", 7000, emptyList(), RedisClusterNode.NodeFlag.REPLICA)
            )
        }

        fun failover() {
            partitions = partitionsOf(owner, replica)
        }

        fun confirm(node: RedisClusterNode, channel: ByteArray) {
            nodeListeners.confirm(requireNotNull(listener), node, channel)
        }

        private fun partitionsOf(vararg nodes: RedisClusterNode) = Partitions().apply {
            nodes.forEach { add(it) }
            updateCache()
        }

        private fun nodeConnection(port: Int) = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(
            "addListener" to { args -> nodeListeners.add(port, args[0]) },
            "async" to {
                stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>(
                    "ping" to {
                        pinged.add(port)
                        completed("PONG")
                    },
                    "sunsubscribe" to {
                        staleUnsubscribes.incrementAndGet()
                        completed<Void?>(null)
                    },
                )
            },
        )
    }

    private fun clusterNode(id: String, port: Int, slots: List<Int>, flag: RedisClusterNode.NodeFlag): RedisClusterNode {
        return RedisClusterNode(RedisURI.create("localhost", port), id, true, null, 0, 0, 0, slots, setOf(flag))
    }

    private companion object {
        val NS = Keyspace("cocache:", "ns")
    }
}
