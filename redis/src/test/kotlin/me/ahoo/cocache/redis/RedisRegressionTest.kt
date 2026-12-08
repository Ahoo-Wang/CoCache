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

import io.lettuce.core.RedisClient
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import io.lettuce.core.cluster.RedisClusterClient
import io.lettuce.core.cluster.SlotHash
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection
import io.lettuce.core.cluster.models.partitions.Partitions
import io.lettuce.core.cluster.models.partitions.RedisClusterNode
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubListener
import io.lettuce.core.cluster.pubsub.StatefulRedisClusterPubSubConnection
import io.lettuce.core.cluster.pubsub.api.async.RedisClusterPubSubAsyncCommands
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import io.lettuce.core.pubsub.api.async.RedisPubSubAsyncCommands
import io.lettuce.core.resource.ClientResources
import io.lettuce.core.resource.DefaultClientResources
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.verify
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Redis 后端缺陷复现用例：Sharded 通道集群心跳自抑制与旧节点标记、Cluster 无主节点策略读取、工厂资源释放与亚毫秒心跳。
 */
class RedisRegressionTest {
    private val ns = Keyspace("cocache:", "ns")

    /**
     * 缺陷复现：Sharded 通道集群心跳中多个主节点同时超时（`Batch.expire` 共享同一个异常实例）时，不能因对自己 `addSuppressed`
     * 抛出 `IllegalArgumentException`，其余失败节点的连接必须照常断开；不同异常实例仍正常附为 suppressed。
     */
    @Test
    fun shardedChannelPingWithSharedFailureDisconnectsEveryFailedNode() {
        val partitions = threeShardPartitions()
        val fetchedPorts = CopyOnWriteArrayList<Int>()
        val pubSub = threeShardPubSub(partitions, fetchedPorts)
        val connections = connectionsOf(pubSub)
        val channels = listOf("a", "b", "c", "d", "e", "f", "g", "h", "i")
            .map { Keyspace("cocache:", it) }
            .distinctBy {
                val slot = SlotHash.getSlot(RedisInvalidationChannel.channelOf(it).toByteArray())
                partitions.getMasterBySlot(slot).uri.port
            }
        channels.size.assert().isEqualTo(3)

        val sharedTimeout = RedisException("Command timed out after PT2S.")
        every { connections.joinAll(any<List<CompletableFuture<String>>>()) } returns
            List(3) { Result.failure(sharedTimeout) }

        ShardedInvalidationChannel(connections, Duration.ofHours(1), Duration.ofMillis(10)).use { channel ->
            channels.forEach { channel.subscribe(it, RecordingListener()) }
            fetchedPorts.clear()
            val error = runCatching { channel.ping() }.exceptionOrNull()
            error.assert().isSameAs(sharedTimeout)
            error?.suppressed.assert().isEmpty()
            // 三个失败节点都取得了连接准备断开（pingAsync 与 disconnect 各一次）
            listOf(7000, 7001, 7002).forEach { port ->
                fetchedPorts.count { it == port }.assert().isEqualTo(2)
            }

            // 不同异常实例照常附为 suppressed
            val first = RedisException("node-1 down")
            val second = RedisException("node-2 down")
            every { connections.joinAll(any<List<CompletableFuture<String>>>()) } returns
                listOf(Result.failure(first), Result.failure(second), Result.success("PONG"))
            val distinctError = runCatching { channel.ping() }.exceptionOrNull()
            distinctError.assert().isSameAs(first)
            distinctError?.suppressed.assert().containsExactly(second)
        }
    }

    /**
     * 缺陷复现：节点 1 故障切换后留在 `staleNodes`（发往宕机旧节点的 `sunsubscribe` 失败、没有回执）；之后 slot 迁回节点 1 并重新
     * 确认订阅时必须清除 `staleNodes` 中的节点 1 标记，否则后续节点 1 真正迁出 slot 发来的 `sunsubscribed` 会被误当作旧节点回执忽略。
     */
    @Test
    fun shardedChannelClearsStaleMarkerWhenNodeReconfirmsSubscription() {
        val cluster = FailoverClusterPubSub()
        val recorded = RecordingListener()
        val channelBytes = "cocache:inv:ns".toByteArray()
        ShardedInvalidationChannel(
            connectionsOf(cluster.pubSub),
            Duration.ofHours(1),
            Duration.ofMillis(10)
        ).use { ch ->
            ch.subscribe(ns, recorded)
            val handler = requireNotNull(cluster.listener)
            // 1. 初始确认在 n1 (7000)
            handler.ssubscribed(cluster.n1, channelBytes, 1)
            recorded.resets.get().assert().isEqualTo(1)

            // 2. 故障切换到 n2 (7001)：checkOwnership 记下 staleNodes[ns]=7000，对 7000 的 sunsubscribe 失败
            cluster.switchOwnerToN2()
            ch.ping()
            handler.ssubscribed(cluster.n2, channelBytes, 1)
            recorded.resets.get().assert().isEqualTo(3)

            // 3. slot 迁回 n1：n2 主动退订，重订阅到 n1 并由 n1 确认（必须清除 staleNodes 中的 n1 标记）
            cluster.switchOwnerToN1()
            val subsBefore = cluster.subscribes.get()
            handler.sunsubscribed(cluster.n2, channelBytes, 0)
            awaitCondition("resubscribed after migration back to n1") { cluster.subscribes.get() == subsBefore + 1 }
            handler.ssubscribed(cluster.n1, channelBytes, 1)
            val resetsOnN1 = recorded.resets.get()
            val subsOnN1 = cluster.subscribes.get()

            // 4. n1 再次迁出 slot 发来 sunsubscribed：必须识别为真正的订阅丢失，立即重置并重订阅
            handler.sunsubscribed(cluster.n1, channelBytes, 0)
            recorded.resets.get().assert().isEqualTo(resetsOnN1 + 1)
            awaitCondition("resubscribed after n1 migrated slot away") { cluster.subscribes.get() == subsOnN1 + 1 }
        }
    }

    /**
     * 缺陷复现：Cluster 拓扑中没有主节点时，`maxmemoryPolicies` 必须抛出 [RedisException]，而不是返回空映射让驱逐检查误判安全。
     */
    @Test
    fun clusterMaxmemoryPoliciesFailsWhenNoUpstreamNodesExist() {
        val clusterConnection = mockk<StatefulRedisClusterConnection<ByteArray, ByteArray>>(relaxed = true)
        every { clusterConnection.partitions } returns Partitions().apply {
            add(clusterNode("replica", 7003, emptyList(), RedisClusterNode.NodeFlag.REPLICA))
            updateCache()
        }
        val client = mockk<RedisClusterClient>()
        every { client.connect(ByteArrayCodec.INSTANCE) } returns clusterConnection
        every { client.connectPubSub(ByteArrayCodec.INSTANCE) } returns mockk(relaxed = true)
        every { client.resources } returns mockk(relaxed = true)
        RedisConnections(client, Duration.ofSeconds(1)).use { connections ->
            runCatching { connections.maxmemoryPolicies() }.exceptionOrNull()
                .assert().isInstanceOf(RedisException::class.java)
                .hasMessageContaining("no upstream nodes")

            val upstream =
                clusterNode("master", 7000, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM)
            every { clusterConnection.partitions } returns Partitions().apply {
                add(upstream)
                updateCache()
            }
            val nodeAsync = stub<RedisAsyncCommands<ByteArray, ByteArray>>(
                "info" to { completed("maxmemory_policy:noeviction\r\n") }
            )
            val nodeConn = stub<StatefulRedisConnection<ByteArray, ByteArray>>("async" to { nodeAsync })
            every { clusterConnection.getConnection("localhost", 7000) } returns nodeConn
            connections.maxmemoryPolicies().assert().isEqualTo(mapOf("localhost:7000" to "noeviction"))
        }
    }

    /**
     * 缺陷复现：`RedisBackend.cluster(emptyList())`、`standalone` 在客户端创建阶段失败，或 `init` 中 `CommandConnectionHeartbeat`
     * 创建失败时，已分配的 `DefaultClientResources`、连接与失效通道必须关闭，不泄漏资源；调用方共享的 `ClientResources` 不被关闭。
     */
    @Test
    fun factoryShutsDownOwnedResourcesWhenClientCreationFails() {
        val clusterResources = spyk(DefaultClientResources.create())
        mockkStatic(DefaultClientResources::class) {
            every { DefaultClientResources.create() } returns clusterResources
            runCatching { RedisBackend.cluster(emptyList()) }.exceptionOrNull()
                .assert().isInstanceOf(IllegalArgumentException::class.java)
        }
        verify { clusterResources.shutdown() }

        val shared = spyk(DefaultClientResources.create())
        try {
            runCatching { RedisBackend.cluster(emptyList(), RedisBackendOptions(clientResources = shared)) }
                .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            verify(exactly = 0) { shared.shutdown() }
        } finally {
            shared.shutdown()
        }

        val standaloneResources = spyk(DefaultClientResources.create())
        mockkStatic(DefaultClientResources::class) {
            every { DefaultClientResources.create() } returns standaloneResources
            mockkStatic(RedisClient::class) {
                every { RedisClient.create(any<ClientResources>(), any<RedisURI>()) } throws
                    IllegalStateException("client create failed")
                runCatching { RedisBackend.standalone(RedisURI.create("localhost", 6379)) }.exceptionOrNull()
                    .assert().isInstanceOf(IllegalStateException::class.java)
            }
        }
        verify { standaloneResources.shutdown() }

        val sharedStandalone = spyk(DefaultClientResources.create())
        try {
            mockkStatic(RedisClient::class) {
                every { RedisClient.create(any<ClientResources>(), any<RedisURI>()) } throws
                    IllegalStateException("client create failed")
                runCatching {
                    RedisBackend.standalone(
                        RedisURI.create("localhost", 6379),
                        RedisBackendOptions(clientResources = sharedStandalone)
                    )
                }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
            }
            verify(exactly = 0) { sharedStandalone.shutdown() }
        } finally {
            sharedStandalone.shutdown()
        }
    }

    /**
     * 缺陷复现：亚毫秒级正数 `heartbeat` 通过 [RedisBackendOptions] 校验，但 `toMillis()` 截断为 0 曾导致
     * `scheduleWithFixedDelay` 抛出 `IllegalArgumentException`。钳制为至少 1 ms 后正常启动并关闭。
     */
    @Test
    fun subMillisecondHeartbeatIsClampedInsteadOfFailing() {
        val subMs = Duration.ofNanos(500_000)
        RedisBackendOptions(heartbeat = subMs).heartbeat.assert().isEqualTo(subMs)
        val pubSub = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(
            "addListener" to { null },
            "async" to { stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>("ping" to { completed("PONG") }) },
        )
        val connections = connectionsOf(pubSub)
        every { connections.commandConnections() } returns emptyMap()
        every { connections.joinAll(any<List<CompletableFuture<String>>>()) } returns emptyList()
        PubSubInvalidationChannel(connections, subMs, Duration.ofMillis(10)).use { }
        CommandConnectionHeartbeat(connections, subMs, 1, schedule = true).use { }
    }

    private fun threeShardPartitions(): Partitions {
        val slotsPerNode = SlotHash.SLOT_COUNT / 3
        return Partitions().apply {
            add(clusterNode("n1", 7000, (0 until slotsPerNode).toList(), RedisClusterNode.NodeFlag.UPSTREAM))
            add(
                clusterNode(
                    "n2",
                    7001,
                    (slotsPerNode until slotsPerNode * 2).toList(),
                    RedisClusterNode.NodeFlag.UPSTREAM
                )
            )
            add(
                clusterNode(
                    "n3",
                    7002,
                    (slotsPerNode * 2 until SlotHash.SLOT_COUNT).toList(),
                    RedisClusterNode.NodeFlag.UPSTREAM
                )
            )
            updateCache()
        }
    }

    private fun threeShardPubSub(
        partitions: Partitions,
        fetchedPorts: CopyOnWriteArrayList<Int>
    ): StatefulRedisClusterPubSubConnection<ByteArray, ByteArray> {
        val async = stub<RedisClusterPubSubAsyncCommands<ByteArray, ByteArray>>(
            "ssubscribe" to { completed<Void?>(null) },
        )
        val nodePing = stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>("ping" to { completed("PONG") })
        val nodeConnection = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>("async" to { nodePing })
        return stub(
            "setNodeMessagePropagation" to { null },
            "addListener" to { null },
            "async" to { async },
            "getPartitions" to { partitions },
            "getConnectionAsync" to { args ->
                fetchedPorts.add(args[1] as Int)
                CompletableFuture.completedFuture(nodeConnection)
            },
        )
    }

    private inner class FailoverClusterPubSub {
        var listener: RedisClusterPubSubListener<ByteArray, ByteArray>? = null
        val subscribes = AtomicInteger()
        var n1 = clusterNode("n1", 7000, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM)
        var n2 = clusterNode("n2", 7001, emptyList(), RedisClusterNode.NodeFlag.REPLICA)
        private var partitions = partitionsOf(n1, n2)
        private val async = stub<RedisClusterPubSubAsyncCommands<ByteArray, ByteArray>>(
            "ssubscribe" to {
                subscribes.incrementAndGet()
                completed<Void?>(null)
            },
        )
        val pubSub: StatefulRedisClusterPubSubConnection<ByteArray, ByteArray> = stub(
            "setNodeMessagePropagation" to { null },
            "addListener" to { args ->
                @Suppress("UNCHECKED_CAST")
                listener = args[0] as RedisClusterPubSubListener<ByteArray, ByteArray>
                null
            },
            "async" to { async },
            "getPartitions" to { partitions },
            "getConnectionAsync" to { args -> CompletableFuture.completedFuture(nodeConnection(args[1] as Int)) },
        )

        fun switchOwnerToN2() {
            n1 = clusterNode("n1", 7000, emptyList(), RedisClusterNode.NodeFlag.REPLICA)
            n2 = clusterNode("n2", 7001, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM)
            partitions = partitionsOf(n1, n2)
        }

        fun switchOwnerToN1() {
            n1 = clusterNode("n1", 7000, (0 until SlotHash.SLOT_COUNT).toList(), RedisClusterNode.NodeFlag.UPSTREAM)
            n2 = clusterNode("n2", 7001, emptyList(), RedisClusterNode.NodeFlag.REPLICA)
            partitions = partitionsOf(n1, n2)
        }

        private fun nodeConnection(port: Int) = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(
            "async" to {
                stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>(
                    "ping" to { completed("PONG") },
                    // 模拟旧节点 7000 已宕机，sunsubscribe 失败不回执
                    "sunsubscribe" to {
                        if (port == 7000) failed<Void?>(RedisException("node down")) else completed<Void?>(null)
                    },
                )
            },
        )

        private fun partitionsOf(vararg nodes: RedisClusterNode) = Partitions().apply {
            nodes.forEach { add(it) }
            updateCache()
        }
    }

    private fun clusterNode(id: String, port: Int, slots: List<Int>, flag: RedisClusterNode.NodeFlag): RedisClusterNode {
        return RedisClusterNode(RedisURI.create("localhost", port), id, true, null, 0, 0, 0, slots, setOf(flag))
    }
}
