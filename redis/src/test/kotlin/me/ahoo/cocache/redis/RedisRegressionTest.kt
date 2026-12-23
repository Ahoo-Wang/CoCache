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
import me.ahoo.cocache.api.spi.Envelope
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.L1Read
import me.ahoo.cocache.api.spi.NodeId
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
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
        val nodeListeners = NodeListeners()
        val pubSub = threeShardPubSub(partitions, fetchedPorts, nodeListeners)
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
            channels.forEach { nodeListeners.confirmByOwner(partitions, it) }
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
            cluster.confirm(cluster.n1, channelBytes)
            recorded.resets.get().assert().isEqualTo(1)

            // 2. 故障切换到 n2 (7001)：checkOwnership 记下 staleNodes[ns]=7000，对 7000 的 sunsubscribe 失败
            cluster.switchOwnerToN2()
            ch.ping()
            cluster.confirm(cluster.n2, channelBytes)
            recorded.resets.get().assert().isEqualTo(3)

            // 3. slot 迁回 n1：n2 主动退订，重订阅到 n1 并由 n1 确认（必须清除 staleNodes 中的 n1 标记）
            cluster.switchOwnerToN1()
            val subsBefore = cluster.subscribes.get()
            handler.sunsubscribed(cluster.n2, channelBytes, 0)
            awaitCondition("resubscribed after migration back to n1") { cluster.subscribes.get() == subsBefore + 1 }
            cluster.confirm(cluster.n1, channelBytes)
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

            val upstream1 = clusterNode(
                "master1",
                7000,
                (0 until SlotHash.SLOT_COUNT / 2).toList(),
                RedisClusterNode.NodeFlag.UPSTREAM
            )
            val upstream2 = clusterNode(
                "master2",
                7001,
                (SlotHash.SLOT_COUNT / 2 until SlotHash.SLOT_COUNT).toList(),
                RedisClusterNode.NodeFlag.UPSTREAM
            )
            every { clusterConnection.partitions } returns Partitions().apply {
                add(upstream1)
                add(upstream2)
                updateCache()
            }
            val node1Async = stub<RedisAsyncCommands<ByteArray, ByteArray>>(
                "info" to { completed("maxmemory_policy:noeviction\r\n") }
            )
            val node2Async = stub<RedisAsyncCommands<ByteArray, ByteArray>>(
                "info" to { completed("maxmemory_policy:volatile-lru\r\n") }
            )
            val node1Conn = stub<StatefulRedisConnection<ByteArray, ByteArray>>("async" to { node1Async })
            val node2Conn = stub<StatefulRedisConnection<ByteArray, ByteArray>>("async" to { node2Async })
            every { clusterConnection.getConnectionAsync("localhost", 7000) } returns CompletableFuture.completedFuture(node1Conn)
            every { clusterConnection.getConnectionAsync("localhost", 7001) } returns CompletableFuture.completedFuture(node2Conn)
            connections.maxmemoryPolicies().assert().isEqualTo(
                mapOf("localhost:7000" to "noeviction", "localhost:7001" to "volatile-lru")
            )
            verify(exactly = 0) { clusterConnection.getConnection(any<String>(), any<Int>()) }
        }
    }

    /**
     * 缺陷复现：`maxmemoryPolicyOf` 必须拒绝空白策略值；Cluster 并发读取 `INFO memory` 多节点失败时保留全部异常。
     */
    @Test
    fun maxmemoryPolicyRejectsBlankAndAggregatesClusterFailures() {
        runCatching { RedisConnections.maxmemoryPolicyOf("# Memory\r\nmaxmemory_policy:\r\n") }.exceptionOrNull()
            .assert().isInstanceOf(RedisException::class.java)
        runCatching { RedisConnections.maxmemoryPolicyOf("# Memory\r\nmaxmemory_policy:   \r\n") }.exceptionOrNull()
            .assert().isInstanceOf(RedisException::class.java)

        val clusterConnection = mockk<StatefulRedisClusterConnection<ByteArray, ByteArray>>(relaxed = true)
        every { clusterConnection.partitions } returns Partitions().apply {
            add(clusterNode("m1", 7000, (0 until SlotHash.SLOT_COUNT / 2).toList(), RedisClusterNode.NodeFlag.UPSTREAM))
            add(
                clusterNode(
                    "m2",
                    7001,
                    (SlotHash.SLOT_COUNT / 2 until SlotHash.SLOT_COUNT).toList(),
                    RedisClusterNode.NodeFlag.UPSTREAM
                )
            )
            updateCache()
        }
        val err1 = RedisException("node1 failed")
        val err2 = RedisException("node2 failed")
        every { clusterConnection.getConnectionAsync("localhost", 7000) } returns CompletableFuture.failedFuture(err1)
        every { clusterConnection.getConnectionAsync("localhost", 7001) } returns CompletableFuture.failedFuture(err2)
        val client = mockk<RedisClusterClient>()
        every { client.connect(ByteArrayCodec.INSTANCE) } returns clusterConnection
        every { client.connectPubSub(ByteArrayCodec.INSTANCE) } returns mockk(relaxed = true)
        every { client.resources } returns mockk(relaxed = true)
        RedisConnections(client, Duration.ofSeconds(1)).use { connections ->
            val multiError = runCatching { connections.maxmemoryPolicies() }.exceptionOrNull()
            multiError.assert().isSameAs(err1)
            multiError?.suppressed?.toList().assert().containsExactly(err2)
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

    /**
     * 缺陷复现：Sharded 通道存在未确认的订阅时，即使其余节点 PING 成功（或没有已确认节点），心跳也不得报告健康，直到重新确认。
     */
    @Test
    fun shardedChannelHeartbeatReportsUnhealthyWhileChannelsRemainUnconfirmed() {
        val cluster = FailoverClusterPubSub()
        val recorded = RecordingListener()
        val channelBytes = "cocache:inv:ns".toByteArray()
        ShardedInvalidationChannel(
            connectionsOf(cluster.pubSub),
            Duration.ofHours(1),
            Duration.ofMillis(10)
        ).use { ch ->
            ch.subscribe(ns, recorded)
            cluster.confirm(cluster.n1, channelBytes)
            ch.probe()
            ch.lastHeartbeatFailure.assert().isNull()

            // 故障切换到 n2 但尚未确认订阅：probe 之后心跳必须为不健康
            cluster.switchOwnerToN2()
            ch.probe()
            ch.lastHeartbeatFailure.assert().isNotNull().contains("cocache:inv:ns")

            // 重新确认之后立即恢复健康，不必等到下一次心跳
            cluster.confirm(cluster.n2, channelBytes)
            ch.lastHeartbeatFailure.assert().isNull()
            ch.probe()
            ch.lastHeartbeatFailure.assert().isNull()
        }
    }

    /**
     * Lettuce 换了一条节点连接（如拓扑刷新关闭旧连接）：之前在旧连接上确认的订阅随它丢失，心跳发现连接不是原来那条，
     * 同一次心跳就重置并重新订阅，得到确认之前报告降级。
     */
    @Test
    fun shardedChannelResubscribesOnAReplacedNodeConnection() {
        val cluster = FailoverClusterPubSub()
        val recorded = RecordingListener()
        val channelBytes = "cocache:inv:ns".toByteArray()
        ShardedInvalidationChannel(
            connectionsOf(cluster.pubSub),
            Duration.ofHours(1),
            Duration.ofMillis(10)
        ).use { ch ->
            ch.subscribe(ns, recorded)
            cluster.confirm(cluster.n1, channelBytes)
            repeat(2) { ch.probe() }
            recorded.resets.get().assert().isEqualTo(1)
            cluster.subscribes.get().assert().isEqualTo(1)

            cluster.replaceConnections()
            ch.probe()
            ch.lastHeartbeatFailure.assert().isNotNull().contains("cocache:inv:ns")
            recorded.resets.get().assert().isEqualTo(2)
            cluster.subscribes.get().assert().isEqualTo(2)
            cluster.confirm(cluster.n1, channelBytes)
            ch.lastHeartbeatFailure.assert().isNull()
            ch.probe()
            ch.lastHeartbeatFailure.assert().isNull()
            recorded.resets.get().assert().isEqualTo(3)
            cluster.subscribes.get().assert().isEqualTo(2)
        }
    }

    /**
     * 缺陷复现：`Subscription.close()` 必须幂等：重复关闭同一个句柄不得误删同一监听者的其它订阅或提前退订频道。
     */
    @Test
    fun subscriptionCloseIsIdempotentAndPreservesOtherSubscriptionsOfSameListener() {
        val unsubscribes = AtomicInteger()
        var pubSubListener: io.lettuce.core.pubsub.RedisPubSubListener<ByteArray, ByteArray>? = null
        val async = stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>(
            "subscribe" to { completed<Void?>(null) },
            "unsubscribe" to {
                unsubscribes.incrementAndGet()
                completed<Void?>(null)
            },
            "ping" to { completed("PONG") },
        )
        val pubSub = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(
            "addListener" to { args ->
                @Suppress("UNCHECKED_CAST")
                pubSubListener = args[0] as io.lettuce.core.pubsub.RedisPubSubListener<ByteArray, ByteArray>
                null
            },
            "async" to { async },
        )
        PubSubInvalidationChannel(connectionsOf(pubSub), Duration.ofHours(1), Duration.ofMillis(10)).use { ch ->
            val listener = RecordingListener()
            val first = ch.subscribe(ns, listener)
            val second = ch.subscribe(ns, listener)
            first.close()
            first.close()
            unsubscribes.get().assert().isZero()

            val frame = InvalidationFrame.encode(NodeId.random(), listOf("cocache:ns:k1"))
            requireNotNull(pubSubListener).message("cocache:inv:ns".toByteArray(), frame)
            listener.received.size.assert().isEqualTo(1)

            second.close()
            second.close()
            unsubscribes.get().assert().isEqualTo(1)
        }
    }

    /**
     * 缺陷复现：`RedisConnections.close()` 与 `RedisBackend.close()` 前面步骤抛出时，必须继续关闭后续连接与自建资源，
     * 并将后续异常附为 suppressed。
     */
    @Test
    fun closeContinuesRemainingResourcesWhenEarlierCloseThrows() {
        val pubSubError = IllegalStateException("pubSub close failed")
        val connError = IllegalStateException("connection close failed")
        val commands = mockk<StatefulRedisConnection<ByteArray, ByteArray>>(relaxed = true)
        val pubSub = mockk<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(relaxed = true)
        every { pubSub.close() } throws pubSubError
        every { commands.close() } throws connError
        val client = mockk<RedisClient>(relaxed = true)
        every { client.connect(ByteArrayCodec.INSTANCE) } returns commands
        every { client.connectPubSub(ByteArrayCodec.INSTANCE) } returns pubSub
        every { client.resources } returns mockk(relaxed = true)
        every { client.options } returns io.lettuce.core.ClientOptions.builder()
            .disconnectedBehavior(io.lettuce.core.ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
            .build()

        val connections = RedisConnections(client, Duration.ofSeconds(1))
        val connCloseFailure = runCatching { connections.close() }.exceptionOrNull()
        connCloseFailure.assert().isSameAs(pubSubError)
        connCloseFailure?.suppressed?.toList().assert().containsExactly(connError)
        verify(exactly = 1) { pubSub.close() }
        verify(exactly = 1) { commands.close() }

        // RedisBackend.close() 在 connections.close() 失败后仍关闭自建 client 与 DefaultClientResources
        val ownedResources = spyk(DefaultClientResources.create())
        val ownedClient = mockk<RedisClient>(relaxed = true)
        val ownedCommands = mockk<StatefulRedisConnection<ByteArray, ByteArray>>(relaxed = true)
        val ownedPubSub = mockk<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(relaxed = true)
        val closeBoom = IllegalStateException("pubsub close boom")
        every { ownedPubSub.close() } throws closeBoom
        every { ownedClient.connect(ByteArrayCodec.INSTANCE) } returns ownedCommands
        every { ownedClient.connectPubSub(ByteArrayCodec.INSTANCE) } returns ownedPubSub
        every { ownedClient.resources } returns ownedResources
        mockkStatic(DefaultClientResources::class) {
            every { DefaultClientResources.create() } returns ownedResources
            mockkStatic(RedisClient::class) {
                every { RedisClient.create(any<ClientResources>(), any<RedisURI>()) } returns ownedClient
                val backend = RedisBackend.standalone(RedisURI.create("localhost", 6379))
                val backendFailure = runCatching { backend.close() }.exceptionOrNull()
                backendFailure.assert().isSameAs(closeBoom)
            }
        }
        verify(exactly = 1) { ownedCommands.close() }
        verify(exactly = 1) { ownedClient.shutdown() }
        verify(exactly = 1) { ownedResources.shutdown() }
    }

    /**
     * 缺陷复现：`RedisScripts.decodeRead` 在格式 2 标量的段超出字节长度（`offset < 0`）时必须保留 `refreshGranted`，
     * 以便调用方按 I-F 释放已授予的刷新令牌。
     */
    @Test
    fun decodeScalarPreservesRefreshGrantedWhenSegmentsAreTruncated() {
        val truncated = ByteBuffer.allocate(RedisScripts.HEADER_SIZE + 2)
            .put(RedisScripts.MAGIC)
            .put(RedisScripts.FORMAT.toByte())
            .put(RedisScripts.STATE_VALUE)
            .put(RedisScripts.FLAG_EXTENSION.toByte())
            .put(ByteArray(24))
            .putDouble(0.0)
            .putShort(40) // 声明 40 字节扩展区，实际截断
            .array()
        val hit = RedisScripts.decodeRead(
            listOf(RedisScripts.RESULT_SCALAR, 1000L, truncated, 1L)
        ) as L1Read.Hit
        hit.format.assert().isEqualTo(RedisScripts.UNRECOGNIZED)
        hit.envelope.assert().isEqualTo(Envelope.Scalar(truncated))
        hit.refreshGranted.assert().isTrue()
    }

    /**
     * 缺陷复现（Lua 脚本形态）：
     * - `READ` 对 `E` 的 lease 与 `V` 的刷新令牌同时防护 `held < 0`（时钟回拨）与 `NaN`；
     * - `PUT_IF_NEWER` 的 `versioned_state` 使用 `GETRANGE` + `STRLEN`，不以 `GET` 复制整段大载荷；
     * - `RECLAIM` 校验集合指纹时使用 `HKEYS`，不以 `HGETALL` 复制外部 Hash 的全部字段值。
     */
    @Test
    fun luaScriptsGuardClockSkewUseHeaderOnlyVersionedCheckAndHkeysReclaim() {
        val read = String(RedisScripts.READ.source, Charsets.UTF_8)
        read.assert().contains("not (held >= 0 and held <= ttl)")
        read.assert().contains("not (held >= 0 and held <= tonumber(ARGV[5]))")

        val putIfNewer = String(RedisScripts.PUT_IF_NEWER.source, Charsets.UTF_8)
        putIfNewer.assert().contains("GETRANGE")
        putIfNewer.assert().contains("STRLEN")
        putIfNewer.assert().doesNotContain("redis.call('GET'")

        val reclaim = String(RedisScripts.RECLAIM.source, Charsets.UTF_8)
        reclaim.assert().contains("redis.call('HKEYS', key)")
        reclaim.assert().doesNotContain("HGETALL")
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
        fetchedPorts: CopyOnWriteArrayList<Int>,
        nodeListeners: NodeListeners
    ): StatefulRedisClusterPubSubConnection<ByteArray, ByteArray> {
        val async = stub<RedisClusterPubSubAsyncCommands<ByteArray, ByteArray>>(
            "ssubscribe" to { completed<Void?>(null) },
        )
        val nodePing = stub<RedisPubSubAsyncCommands<ByteArray, ByteArray>>("ping" to { completed("PONG") })
        fun nodeConnection(port: Int) = stub<StatefulRedisPubSubConnection<ByteArray, ByteArray>>(
            "addListener" to { args -> nodeListeners.add(port, args[0]) },
            "async" to { nodePing }
        )
        // 同 Lettuce：每个节点一条缓存的连接
        val nodeConnections = HashMap<Int, StatefulRedisPubSubConnection<ByteArray, ByteArray>>()
        return stub(
            "setNodeMessagePropagation" to { null },
            "addListener" to { args -> nodeListeners.addCluster(args[0]) },
            "async" to { async },
            "getPartitions" to { partitions },
            "getConnectionAsync" to { args ->
                val port = args[1] as Int
                fetchedPorts.add(port)
                CompletableFuture.completedFuture(nodeConnections.getOrPut(port) { nodeConnection(port) })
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
            "getConnectionAsync" to { args ->
                // 同 Lettuce：每个节点一条缓存的连接
                CompletableFuture.completedFuture(nodeConnections.getOrPut(args[1] as Int) { nodeConnection(args[1] as Int) })
            },
        )
        private val nodeConnections = HashMap<Int, StatefulRedisPubSubConnection<ByteArray, ByteArray>>()

        private val nodeListeners = NodeListeners()

        fun replaceConnections() {
            nodeConnections.clear()
            nodeListeners.clear()
        }

        fun confirm(node: RedisClusterNode, channel: ByteArray) {
            nodeListeners.confirm(requireNotNull(listener), node, channel)
        }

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
            "addListener" to { args -> nodeListeners.add(port, args[0]) },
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
