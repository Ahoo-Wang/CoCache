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

import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisURI
import io.lettuce.core.cluster.ClusterClientOptions
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions
import io.lettuce.core.cluster.RedisClusterClient
import io.lettuce.core.cluster.SlotHash
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.NodeId
import me.ahoo.cocache.test.Concurrency.awaitCondition
import me.ahoo.cocache.test.Suspending
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

/**
 * Sharded 模式下客户端的拓扑视图落后于集群：Lettuce 跟随 `MOVED` 另开连接订阅，这条连接断开时节点不能就此收不到失效、心跳却报告正常。
 * 客户端不自动刷新拓扑，视图只在用例调用 `refreshPartitions` 时更新。服务端是 [FakeCluster]，不需要 Redis。
 */
@Timeout(60)
class RedisMovedSubscriptionTest {
    private val options = RedisBackendOptions(
        channelMode = RedisChannelMode.SHARDED,
        heartbeat = Duration.ofMillis(100),
        commandTimeout = Duration.ofMillis(500)
    )

    private class Fixture(val cluster: FakeCluster, val client: RedisClusterClient, val backend: RedisBackend) {
        val listeners = LinkedHashMap<Keyspace, RecordingListener>()

        /**
         * 订阅 [count] 个 slot 各不相同、都由 [node] 承载的频道。
         */
        fun subscribe(node: FakePubSubServer, count: Int): List<Keyspace> {
            val keyspaces = generateSequence(0) { it + 1 }.map { Keyspace("cocache:", "ns$it") }
                .filter { cluster.ownerOf(slotOf(it)) === node && it !in listeners }
                .distinctBy { slotOf(it) }.take(count).toList()
            keyspaces.forEach { keyspace ->
                listeners[keyspace] = RecordingListener().also { backend.channel.subscribe(keyspace, it) }
            }
            return keyspaces
        }

        /**
         * 每个频道之后发布的失效都能收到：确认之前的发布会丢失（由重置兜底），所以反复发布，直到收到。
         */
        fun awaitHears(key: String) = listeners.forEach { (keyspace, listener) ->
            val frame = InvalidationFrame.encode(NodeId.random(), listOf(keyspace.storagePrefix + key))
            awaitCondition("$keyspace hears $key") {
                // 发布同样跟随 MOVED：到新节点的命令连接建立之前被拒绝
                runCatching { Suspending.await { backend.channel.publish(keyspace, frame) } }
                listener.received.contains(listOf(key))
            }
        }

        fun move(keyspaces: List<Keyspace>, to: FakePubSubServer) = keyspaces.forEach { cluster.move(slotOf(it), to) }

        /**
         * 每个频道都由 [node] 以被监视的连接承载。
         */
        fun awaitCarriedBy(node: FakePubSubServer) = listeners.keys.forEach { keyspace ->
            awaitCondition("$keyspace is carried by ${node.uri}") {
                (backend.redisChannel as ShardedInvalidationChannel).subscribedNode(keyspace)?.port == node.uri.port
            }
        }

        /**
         * 恢复之后心跳正常，不再重置，也不再重新订阅。
         */
        fun awaitSettled() {
            awaitCondition("the heartbeat is healthy") { backend.heartbeatHealthy }
            val resets = listeners.values.map { it.resets.get() }
            val heartbeats = heartbeats()
            awaitCondition("five more heartbeats") { heartbeats() >= heartbeats + 5 * cluster.nodes.size }
            listeners.values.map { it.resets.get() }.assert().isEqualTo(resets)
            backend.heartbeatFailure.assert().isNull()
        }

        private fun heartbeats() = cluster.nodes.sumOf { it.subscriberPings.get() }

        private fun slotOf(keyspace: Keyspace) = SlotHash.getSlot(RedisInvalidationChannel.channelOf(keyspace))
    }

    private fun withCluster(cluster: FakeCluster, seeds: List<RedisURI> = cluster.uris, block: Fixture.() -> Unit) {
        cluster.use {
            val client = RedisClusterClient.create(seeds)
            try {
                // 总是从种子刷新：种子地址一直是视图中的别名
                val refresh = ClusterTopologyRefreshOptions.builder()
                    .withoutAdaptiveRefresh()
                    .dynamicRefreshSources(false)
                    .build()
                client.setOptions(
                    ClusterClientOptions.builder()
                        // 跟随 MOVED 连接视图之外的节点：Lettuce 7.8、7.9 的默认值；6.8（Spring Boot 4.0）默认拒绝，订阅失败、报告降级
                        .validateClusterNodeMembership(false)
                        .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                        .topologyRefreshOptions(refresh)
                        .build()
                )
                RedisBackend.of(client, options).use { Fixture(cluster, client, it).block() }
            } finally {
                client.shutdown()
            }
        }
    }

    /**
     * 关闭自适应刷新。Lettuce 7 默认开启；6.8（Spring Boot 4.0）默认关闭，也没有关闭它的方法，因此经反射调用。
     */
    private fun ClusterTopologyRefreshOptions.Builder.withoutAdaptiveRefresh() = apply {
        ClusterTopologyRefreshOptions.Builder::class.java.methods
            .find { it.name == "disableAllAdaptiveRefreshTriggers" }
            ?.invoke(this)
    }

    /**
     * 扩容：两个频道的 slot 迁到视图中还没有的节点。确认来自未知的节点：视图更新之前每次心跳都重置并重新订阅、仍能收到失效；更新之后改由
     * 被监视的连接承载，它断开、重放被 `CROSSSLOT` 拒绝之后照样恢复。
     */
    @Test
    fun channelsMovedToANodeMissingFromTheViewAreTakenOver() = withCluster(FakeCluster(masters = 2, joining = 1)) {
        val added = cluster.nodes.last()
        val keyspaces = subscribe(cluster.nodes.first(), 2)
        awaitHears("before")

        move(keyspaces, added)
        awaitHears("moved")
        val resets = listeners.values.map { it.resets.get() }
        awaitCondition("every heartbeat resets the subscribers") {
            listeners.values.zip(resets).all { (listener, before) -> listener.resets.get() >= before + 3 }
        }
        awaitCondition("the subscriptions are confirmed nevertheless") { backend.heartbeatHealthy }

        cluster.join()
        client.refreshPartitions()
        awaitCarriedBy(added)
        awaitSettled()
        added.killSubscribers()
        awaitHears("after")
        awaitSettled()
    }

    /**
     * `MOVED` 给出的主机名与视图中的不同，视图中的那条连接已经因为另一个频道被监视。种子是 IP 时确认来自未知的节点，是主机名时它是视图中的
     * 别名、确认来自“已知”的节点，但两种情形下承载订阅的都是另一条连接。
     */
    @ParameterizedTest
    @ValueSource(strings = ["127.0.0.1", "localhost"])
    fun channelsConfirmedOnAnotherAddressOfTheNodeAreTakenOver(seedHost: String) {
        val cluster = FakeCluster(masters = 2)
        withCluster(cluster, cluster.uris.map { RedisURI.create(seedHost, it.port) }) {
            cluster.movedHost = "localhost"
            val (from, to) = cluster.nodes
            subscribe(to, 1)
            val moving = subscribe(from, 2)
            awaitHears("before")

            move(moving, to)
            awaitHears("moved")
            client.refreshPartitions()
            awaitHears("refreshed")
            awaitCarriedBy(to)
            awaitSettled()
            // 只断开承载这两个频道的连接，不是被另一个频道监视的那条
            to.killSubscribers(RedisInvalidationChannel.channelOf(moving.first()))
            awaitHears("after")
            awaitSettled()
        }
    }

    /**
     * 新的所属主节点上早先建立的订阅连接已经半开：`SSUBSCRIBE` 一直超时。心跳探测它，PING 超时之后断开重连，订阅随之恢复。
     */
    @Test
    fun aSilentConnectionOfTheNewOwnerIsReplaced() = withCluster(FakeCluster(masters = 2)) {
        val (home, other) = cluster.nodes
        val keyspaces = subscribe(home, 1)
        awaitHears("before")
        move(keyspaces, other)
        client.refreshPartitions()
        awaitCarriedBy(other)
        move(keyspaces, home)
        client.refreshPartitions()
        awaitCarriedBy(home)

        other.muteSubscribers()
        move(keyspaces, other)
        client.refreshPartitions()
        awaitHears("after")
        awaitCarriedBy(other)
        awaitSettled()
    }

    /**
     * 缩容：频道迁走之后原节点下线，而视图还没有更新。这个节点不再承载任何频道，它不应答只影响等着它的频道，健康节点上的频道不跟着重置。
     */
    @Test
    fun anOwnerThatLeftOnlyResetsTheChannelsWaitingForIt() = withCluster(FakeCluster(masters = 2)) {
        val (leaving, staying) = cluster.nodes
        val unaffected = listeners.getValueOf(subscribe(staying, 1))
        val moving = subscribe(leaving, 1)
        val waiting = listeners.getValueOf(moving)
        awaitHears("before")
        move(moving, staying)
        awaitHears("moved")

        cluster.leave(leaving)
        awaitCondition("the channel waits for the node that left") {
            backend.heartbeatFailure?.contains(RedisInvalidationChannel.channelOf(moving.single())) == true
        }
        val before = unaffected.resets.get()
        val resets = waiting.resets.get()
        awaitCondition("every heartbeat resets the waiting channel") { waiting.resets.get() >= resets + 5 }
        unaffected.resets.get().assert().isEqualTo(before)

        client.refreshPartitions()
        awaitCarriedBy(staying)
        awaitHears("after")
        awaitSettled()
    }

    private fun Map<Keyspace, RecordingListener>.getValueOf(keyspaces: List<Keyspace>) = getValue(keyspaces.single())
}
