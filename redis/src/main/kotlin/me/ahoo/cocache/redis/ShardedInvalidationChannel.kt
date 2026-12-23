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

import io.github.oshai.kotlinlogging.KotlinLogging
import io.lettuce.core.cluster.SlotHash
import io.lettuce.core.cluster.models.partitions.RedisClusterNode
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubAdapter
import io.lettuce.core.cluster.pubsub.RedisClusterPubSubListener
import io.lettuce.core.cluster.pubsub.StatefulRedisClusterPubSubConnection
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import me.ahoo.cocache.api.spi.Keyspace
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Sharded Pub/Sub 失效通道（`SSUBSCRIBE` / `SPUBLISH`，Redis 7+），RFC 0003 §4.7。
 *
 * - Cluster 中 Lettuce 按频道的 slot 把 `SSUBSCRIBE` 路由到所属主节点的连接，各节点连接上的消息与确认都带着节点交给
 *   节点感知的监听器（[RedisClusterPubSubListener]）。节点连接断开时，它承载的频道都记为未确认（[watch]）；重连后 Lettuce 把它们放进一条
 *   `SSUBSCRIBE` 重放，频道在不同 slot 时 Redis 以 `CROSSSLOT` 整条拒绝，由心跳逐个频道重新订阅，确认（`ssubscribed`）触发重置。
 * - 记录每个频道由哪个节点确认订阅（承载订阅的连接），只认被监视的连接上的确认（[watch]）。客户端的拓扑视图落后时，Lettuce 跟随
 *   `MOVED` 另开一条连接：视图中还没有这个节点，或 `MOVED` 给出的地址与视图中的不同（如设置了 `cluster-announce-hostname`、`MOVED` 仍给出 IP），这条连接断开时没有人知道。
 *   这样确认的频道每次心跳都重置并重新订阅，直到视图更新、由被监视的连接确认。
 * - 心跳时若 slot 的当前所属主节点不是该节点（故障切换后连接重连到了
 *   已降为副本的旧主节点、slot 迁移的退订通知丢失等），视为订阅丢失：重置订阅者、在旧节点上退订并重新订阅到当前所属节点。
 * - slot 迁移：原节点让出 slot 时向订阅者主动发送 `sunsubscribe`，Lettuce 不会自动重新订阅（#629）。
 *   收到非主动退订的 `sunsubscribed` 时立即重置订阅者并重新订阅（路由到新的所属节点），重新订阅得到确认时再重置一次；
 *   迟迟得不到确认（如拓扑尚未刷新，`SSUBSCRIBE` 发到了旧节点）时，每次心跳都重置订阅者并重试订阅，直到确认：
 *   未确认期间收不到远端事件，与经典模式“心跳失败即重置”一致，陈旧上界是心跳周期加重新订阅的耗时（G1），而不是 `localMaxAge`。
 *   来自非确认节点的退订（上面清理旧节点时的回执）被忽略。
 * - 心跳：单机 PING 订阅连接；Cluster 中并发 PING 承载订阅的各节点连接（确认订阅的节点，尚无确认时为所属主节点，一起至多等一个
 *   `commandTimeout`），失败的节点连接被强制断开重连。
 */
internal class ShardedInvalidationChannel(
    connections: RedisConnections,
    heartbeat: Duration,
    ackTimeout: Duration,
) : RedisInvalidationChannel(connections, heartbeat, ackTimeout) {
    @Suppress("UNCHECKED_CAST")
    private val clusterPubSub = connections.pubSub as? StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>

    /**
     * Cluster 中每个频道最近一次确认订阅的节点（`host:port`，与 Lettuce 缓存节点连接的键一致）。确认来自没有被监视的连接时没有记录
     * （[confirmedOn]）。
     */
    private val subscribedNodes = ConcurrentHashMap<String, HostAndPort>()

    /**
     * 心跳发现订阅落在非所属节点后，在该旧节点上退订的频道：旧节点的退订回执不代表订阅丢失。
     */
    private val staleNodes = ConcurrentHashMap<String, HostAndPort>()

    /**
     * 每个节点当前的订阅连接（以 `host:port` 取得的那条，[watch]）：换了连接时其上的订阅随旧连接丢失。
     */
    private val watched = ConcurrentHashMap<HostAndPort, StatefulRedisPubSubConnection<ByteArray, ByteArray>>()

    init {
        val cluster = clusterPubSub
        if (cluster == null) {
            connections.pubSub.addListener(Adapter())
            watchDisconnects(connections.pubSub) { lost(listeners.keys) }
        } else {
            // 只用节点感知的监听器（需要确认节点），关闭向普通监听器的转发，避免重复回调
            cluster.setNodeMessagePropagation(false)
            cluster.addListener(ClusterAdapter())
        }
        start()
    }

    /**
     * 确认订阅 [keyspace] 频道的节点（仅 Cluster），测试用。
     */
    internal fun subscribedNode(keyspace: Keyspace): HostAndPort? = subscribedNodes[channelOf(keyspace)]

    /**
     * Cluster 中先取得频道所属主节点的节点连接（以 host:port 取，与 Lettuce 路由 SSUBSCRIBE 时使用的连接相同），再发出 SSUBSCRIBE：
     * Lettuce 7.8 起（redis/lettuce#3782）在 `REJECT_COMMANDS` 下，发往节点连接仍在建立中的节点的命令立即被拒绝，而节点连接按需建立，
     * 第一次订阅（以及订阅之后才出现的主节点上的订阅）因此会被拒绝。连接建立失败时订阅照旧失败。
     */
    override fun subscribeAsync(channel: ByteArray): CompletableFuture<Void> {
        val cluster = clusterPubSub
        val owner = cluster?.let { ownerOf(it, String(channel, Charsets.UTF_8)) }
        if (cluster == null || owner == null) {
            return connections.pubSub.async().ssubscribe(channel).toCompletableFuture()
        }
        return nodeConnection(cluster, owner)
            .thenCompose { connections.pubSub.async().ssubscribe(channel).toCompletableFuture() }
    }

    /**
     * [node] 的订阅连接（以 host:port 取，与 Lettuce 路由 `SSUBSCRIBE` 时缓存的连接一致），取得时开始监视它的断开（[watch]）。
     */
    private fun nodeConnection(
        cluster: StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>,
        node: HostAndPort
    ): CompletableFuture<StatefulRedisPubSubConnection<ByteArray, ByteArray>> =
        cluster.getConnectionAsync(node.host, node.port).thenApply { it.also { connection -> watch(node, connection) } }

    /**
     * 监视 [node] 的订阅连接 [connection]：记录它确认的频道；它断开时，这些频道都是未确认的。Lettuce 换了一条连接时同样如此：
     * 之前确认的频道在旧连接上。
     */
    private fun watch(node: HostAndPort, connection: StatefulRedisPubSubConnection<ByteArray, ByteArray>) {
        // 在同一步中登记、开始监视并标记旧连接上的频道：并发取得同一条连接的调用方返回时都已完成，它随后得到的确认不会再被标记
        watched.compute(node) { _, previous ->
            if (previous !== connection) {
                connection.addListener(NodeAdapter(node, connection))
                watchDisconnects(connection) {
                    if (watched[node] === connection) {
                        lostOn(node)
                    }
                }
                lostOn(node)
            }
            connection
        }
    }

    private fun lostOn(node: HostAndPort) = lost(subscribedNodes.filterValues { it == node }.keys)

    override fun unsubscribeAsync(channel: ByteArray): CompletableFuture<Void> {
        return connections.pubSub.async().sunsubscribe(channel).toCompletableFuture()
    }

    override suspend fun publish(keyspace: Keyspace, frame: ByteArray) {
        connections.spublish(channelBytesOf(keyspace), frame)
    }

    override fun publishBlocking(channel: ByteArray, frame: ByteArray) {
        connections.join(connections.spublishAsync(channel, frame))
    }

    override fun ping() {
        val cluster = clusterPubSub
        if (cluster == null) {
            connections.join(connections.pubSub.async().ping().toCompletableFuture())
            retryUnconfirmed()
            return
        }
        subscribedNodes.keys.retainAll(listeners.keys)
        staleNodes.keys.retainAll(listeners.keys)
        val resubscribed = checkOwnership(cluster)
        // 不知道由哪条连接承载的频道（见类注释），首次订阅仍在等待确认的除外。PING 之前取一次、之后复核：同一条连接上 PONG 晚于
        // 确认处理完，正在处理的确认不会被误判
        val unlocated = listeners.keys.filter { !isSubscribing(it) && subscribedNodes[it] == null }
        // 并发探测承载订阅的节点连接（以 host:port 取连接，与 Lettuce 路由 SSUBSCRIBE 时缓存的连接一致）：先发出全部 PING
        // 再一起等待，K 个坏节点的检测延迟仍是一个 commandTimeout，而不是逐个等待时的 K 个。
        // 尚无确认节点记录的频道探测 slot 的所属主节点。未确认的频道同样探测：不应答的连接（重连之后，或成为新的所属主节点之前就已如此）
        // 只有 PING 能发现，不探测就再没有人断开它，重新订阅只会一直超时
        val nodes = listeners.keys.mapNotNull { subscribedNodes[it] ?: ownerOf(cluster, it) }.distinct()
        // 只监视仍在使用的节点连接：离开集群的节点（如重启后换了地址的 pod）的连接不再保留。没有回执的旧节点除外（每个频道至多一个）：
        // 宕机的旧主节点以副本回来时，Lettuce 在它上面重放订阅，要由 checkOwnership 发现并退订。逐个复核，不丢掉此刻正在首次订阅的频道的节点
        watched.keys.removeIf { node ->
            node !in nodes && !staleNodes.containsValue(node) && listeners.keys.none { ownerOf(cluster, it) == node }
        }
        val carriers = subscribedNodes.values.toSet()
        val outcomes = connections.joinAll(nodes.map { node -> pingAsync(cluster, node) })
        val failures = LinkedHashMap<HostAndPort, Throwable>()
        nodes.zip(outcomes).forEach { (node, outcome) -> outcome.onFailure { failures[node] = it } }
        markUnlocated(unlocated)
        // 应答了 PING 的节点上的频道照常重试，不受其它节点影响；没有应答的节点断开重连之后再说。checkOwnership 处理过的已经重置并重新订阅。
        // PING 之后才取：这次心跳才发现连接已经换了的频道不必再等一个心跳
        val (unanswered, answered) = (unconfirmed - resubscribed).partition { channel ->
            (subscribedNodes[channel] ?: ownerOf(cluster, channel)) in failures
        }
        retryUnconfirmed(answered)
        // 半开连接上 Lettuce 不会自行重连：断开该节点连接，由自动重连恢复并重新订阅
        failures.keys.forEach { node -> cluster.getConnectionAsync(node.host, node.port).thenAccept { disconnect(it) } }
        // 没有承载任何频道的所属主节点（如缩容下线、视图尚未更新）不应答，不是订阅连接的故障：不能让健康节点上的频道跟着重置
        throwCombined(failures.filterKeys { it in carriers }.values)
        // 抛出时由 probe 重置全部订阅者；否则等着这些节点的频道在这里重置
        unanswered.forEach { reset(it) }
    }

    /**
     * 抛出第一个异常，其余附为 suppressed；没有时什么也不做。同一批超时的节点共用一个异常实例，不能附到它自己上。
     */
    private fun throwCombined(errors: Collection<Throwable>) {
        val first = errors.firstOrNull() ?: return
        errors.filter { it !== first }.forEach { first.addSuppressed(it) }
        throw first
    }

    /**
     * 心跳前后都没有确认节点记录的 [channels] 记为未确认，由 [retryUnconfirmed] 重置并重新订阅。已经得到确认的只写一条日志：
     * 视图一直不更新时（客户端没有启用拓扑刷新）每次心跳都会重复。
     */
    private fun markUnlocated(channels: Collection<String>) {
        val acknowledged = channels.filter { subscribedNodes[it] == null && listeners.containsKey(it) && unconfirmed.add(it) }
        if (acknowledged.isNotEmpty()) {
            log.warn {
                "Invalidation channels$acknowledged - subscribed on a connection this node does not watch, " +
                    "the client's topology view may be outdated - reset subscribers and resubscribe."
            }
        }
    }

    /**
     * Cluster 中由 [ping] 逐节点处理重连。
     */
    override fun forceReconnect() {
        if (clusterPubSub == null) {
            super.forceReconnect()
        }
    }

    /**
     * 确认订阅的节点不再是 slot 的所属主节点：该连接上不会再收到该频道的消息，视为订阅丢失。
     *
     * @return 因此已经重置并重新订阅的频道
     */
    private fun checkOwnership(cluster: StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>): Set<String> {
        val moved = HashSet<String>()
        for ((channel, node) in subscribedNodes) {
            val owner = ownerOf(cluster, channel)
            if (owner == null || owner == node || !subscribedNodes.remove(channel, node)) {
                continue
            }
            log.warn {
                "Invalidation channel[$channel] - subscribed on [$node] but slot is owned by [$owner] - reset subscribers and resubscribe."
            }
            moved.add(channel)
            staleNodes[channel] = node
            unconfirmed.add(channel)
            reset(channel)
            // 在旧节点上退订（其回执来自非确认节点，被忽略），否则旧连接重连后又会在旧节点上重新订阅
            val bytes = channel.toByteArray(Charsets.UTF_8)
            cluster.getConnectionAsync(node.host, node.port)
                .thenCompose { it.async().sunsubscribe(bytes).toCompletableFuture() }
                .whenComplete { _, error ->
                    if (error != null) {
                        log.debug(
                            error
                        ) { "Invalidation channel[$channel] - unsubscribe on stale [$node] failed." }
                    }
                }
            resubscribe(channel)
        }
        return moved
    }

    private fun ownerOf(cluster: StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>, channel: String): HostAndPort? {
        val uri = cluster.partitions.getMasterBySlot(SlotHash.getSlot(channel.toByteArray(Charsets.UTF_8)))?.uri ?: return null
        return HostAndPort(uri.host, uri.port)
    }

    private fun pingAsync(
        cluster: StatefulRedisClusterPubSubConnection<ByteArray, ByteArray>,
        node: HostAndPort
    ): CompletableFuture<String> {
        return nodeConnection(cluster, node).thenCompose { it.async().ping().toCompletableFuture() }
    }

    /**
     * 任一节点连接上的确认。由哪个节点承载只由 [confirmedOn] 记录：[node] 是按连接的地址（包括别名）在当前视图中查到的，不说明是哪条连接。
     * 同一条连接上 Lettuce 先回调这里、再回调 [NodeAdapter]。
     */
    private fun acknowledged(node: RedisClusterNode?, channel: ByteArray) {
        val name = String(channel, Charsets.UTF_8)
        subscribedNodes.remove(name)
        // 该节点重新确认了订阅：清除旧节点退订忽略标记，避免后续真正的 slot 迁移被误忽略
        node?.uri?.let { staleNodes.remove(name, HostAndPort(it.host, it.port)) }
        acknowledged(channel)
    }

    /**
     * [node] 的 [connection] 确认了 [channel]：它仍被监视时，断开与心跳都能照看这个频道。
     */
    private fun confirmedOn(
        node: HostAndPort,
        connection: StatefulRedisPubSubConnection<ByteArray, ByteArray>,
        channel: ByteArray
    ) {
        if (watched[node] === connection) {
            val name = String(channel, Charsets.UTF_8)
            subscribedNodes[name] = node
            staleNodes.remove(name, node)
        }
    }

    /**
     * 服务端退订：频道仍有订阅者说明不是主动退订（主动退订先移除订阅者再发命令），视为订阅丢失。
     */
    private fun unsubscribed(channel: ByteArray) {
        val name = String(channel, Charsets.UTF_8)
        if (!listeners.containsKey(name)) {
            return
        }
        log.warn { "Invalidation channel[$name] unsubscribed by server (slot migration) - reset subscribers and resubscribe." }
        unconfirmed.add(name)
        reset(name)
        execute { resubscribe(name) }
    }

    /**
     * Cluster：只有确认订阅的节点发来的退订才表示订阅丢失；其它节点（已清理的旧节点）的退订忽略。
     */
    private fun unsubscribed(node: RedisClusterNode?, channel: ByteArray) {
        val name = String(channel, Charsets.UTF_8)
        val subscribed = subscribedNodes[name]
        val from = node?.uri?.let { HostAndPort(it.host, it.port) }
        val stale = from != null && (staleNodes.remove(name, from) || (subscribed != null && subscribed != from))
        if (stale) {
            log.debug { "Invalidation channel[$name] - ignore unsubscribe from stale node[$from]." }
            return
        }
        subscribedNodes.remove(name)
        unsubscribed(channel)
    }

    private inner class Adapter : RedisPubSubAdapter<ByteArray, ByteArray>() {
        override fun smessage(shardChannel: ByteArray, message: ByteArray) = dispatch(shardChannel, message)

        override fun ssubscribed(shardChannel: ByteArray, count: Long) = acknowledged(shardChannel)

        override fun sunsubscribed(shardChannel: ByteArray, count: Long) = unsubscribed(shardChannel)
    }

    /**
     * 登记在被监视的节点连接上（[watch]）；消息与退订由 [ClusterAdapter] 处理。
     */
    private inner class NodeAdapter(
        private val node: HostAndPort,
        private val connection: StatefulRedisPubSubConnection<ByteArray, ByteArray>
    ) : RedisPubSubAdapter<ByteArray, ByteArray>() {
        override fun ssubscribed(shardChannel: ByteArray, count: Long) = confirmedOn(node, connection, shardChannel)
    }

    private inner class ClusterAdapter : RedisClusterPubSubAdapter<ByteArray, ByteArray>() {
        override fun smessage(node: RedisClusterNode?, shardChannel: ByteArray, message: ByteArray) = dispatch(
            shardChannel,
            message
        )

        override fun ssubscribed(node: RedisClusterNode?, shardChannel: ByteArray, count: Long) = acknowledged(
            node,
            shardChannel
        )

        override fun sunsubscribed(node: RedisClusterNode?, shardChannel: ByteArray, count: Long) = unsubscribed(
            node,
            shardChannel
        )
    }

    /**
     * 节点地址。
     */
    internal data class HostAndPort(val host: String, val port: Int) {
        override fun toString(): String = "$host:$port"
    }

    private companion object {
        private val log = KotlinLogging.logger {}
    }
}
