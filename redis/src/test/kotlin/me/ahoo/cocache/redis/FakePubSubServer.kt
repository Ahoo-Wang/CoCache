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
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 只会 Pub/Sub 的 Redis 替身（RESP3）：让用例决定服务端怎样应答重新订阅，真实的 Redis 难以按需做到（`BUSY`、不应答），
 * 也让这些用例不需要 Redis。[cluster] 不为 `null` 时是它的一个主节点，并按 Redis 的规则拒绝一条 `SSUBSCRIBE` 中跨 slot 的频道
 * （`CROSSSLOT`，一个频道都不订阅），以 `MOVED` 应答不属于自己的 slot。
 */
internal class FakePubSubServer(private val cluster: FakeCluster? = null) : AutoCloseable {
    private val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val clients = ConcurrentHashMap.newKeySet<Client>()

    /**
     * 收到的 `SUBSCRIBE` / `SSUBSCRIBE`，按到达顺序，每条命令的全部频道一项。
     */
    val subscribes = CopyOnWriteArrayList<List<String>>()

    /**
     * 订阅过的连接上收到的 `PING`：订阅连接的心跳。
     */
    val subscriberPings = AtomicInteger()

    /**
     * 拒绝订阅命令的错误应答（不含开头的 `-`）；`null` 时照常订阅。
     */
    @Volatile
    var refusal: String? = null

    /**
     * 为 `true` 时，此后建立的连接只完成握手，不应答其它命令（半开连接）。
     */
    @Volatile
    var muteNewConnections = false

    val uri: RedisURI = RedisURI.create(server.inetAddress.hostAddress, server.localPort)

    init {
        thread(isDaemon = true, name = "fake-redis-${server.localPort}") {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    return@thread
                }
                val client = Client(socket, muteNewConnections).also { clients.add(it) }
                thread(isDaemon = true, name = "fake-redis-client-${socket.port}") { client.serve() }
            }
        }
    }

    /**
     * 只完成握手、仍连接着的半开连接数。
     */
    val mutedConnections: Int
        get() = clients.count { it.muted }

    /**
     * 断开全部有订阅的连接；指定 [channel] 时只断开订阅了它的。
     */
    fun killSubscribers(channel: String? = null) {
        val subscribers = clients.filter { if (channel == null) it.channels.isNotEmpty() else channel in it.channels }
        check(subscribers.isNotEmpty()) { "No subscribed connection." }
        subscribers.forEach { it.close() }
    }

    /**
     * 订阅过的连接（包括已经没有频道的）从此不再应答：仍连接着的半开连接。
     */
    fun muteSubscribers() = clients.filter { it.subscriber }.forEach { it.muted = true }

    /**
     * slot 迁出：向订阅者主动发送这个 slot 上的频道的 `sunsubscribe`。
     */
    fun giveUp(slot: Int) = clients.forEach { it.giveUp(slot) }

    override fun close() {
        server.close()
        clients.forEach { it.close() }
    }

    private inner class Client(private val socket: Socket, @Volatile var muted: Boolean) : AutoCloseable {
        val channels: MutableSet<String> = ConcurrentHashMap.newKeySet()

        @Volatile
        var subscriber = false
        private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        private val output = socket.getOutputStream()

        fun serve() {
            try {
                while (true) {
                    val size = line().drop(1).toInt()
                    answer(List(size) { argument() })
                }
            } catch (_: IOException) {
                // 连接已断开
            } finally {
                clients.remove(this)
                close()
            }
        }

        private fun argument(): String {
            val bytes = ByteArray(line().drop(1).toInt())
            input.readFully(bytes)
            input.readShort()
            return String(bytes, Charsets.ISO_8859_1)
        }

        private fun line(): String {
            val line = ByteArrayOutputStream()
            while (true) {
                val byte = input.readByte().toInt()
                if (byte == '\r'.code) {
                    input.readByte()
                    return line.toString(Charsets.ISO_8859_1)
                }
                line.write(byte)
            }
        }

        fun send(reply: String) = synchronized(output) {
            output.write(reply.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        private fun answer(command: List<String>) {
            val name = command[0].uppercase()
            if (muted && name !in HANDSHAKE) {
                return
            }
            when (name) {
                "HELLO" -> send(hello())
                "PING" -> pong()
                "CLIENT" -> send("+OK\r\n")
                "INFO" -> send(bulk("connected_clients:1\r\nmaster_repl_offset:0\r\n"))
                "CLUSTER" -> send(bulk(requireNotNull(cluster).describe(this@FakePubSubServer)))
                "SUBSCRIBE", "SSUBSCRIBE" -> subscribe(name.lowercase(), command.drop(1))
                "UNSUBSCRIBE", "SUNSUBSCRIBE" -> command.drop(1).forEach {
                    channels.remove(it)
                    send(push(name.lowercase(), it, ":${channels.size}\r\n"))
                }
                "PUBLISH" -> publish("message", command[1], command[2])
                "SPUBLISH" -> publish("smessage", command[1], command[2], movedOrNull(command[1]))
                else -> send("-ERR unknown command '$name'\r\n")
            }
        }

        private fun pong() {
            if (subscriber) {
                subscriberPings.incrementAndGet()
            }
            send("+PONG\r\n")
        }

        private fun hello(): String {
            val server = bulk("server") + bulk("redis")
            val version = bulk("version") + bulk("7.4.0")
            return "%3\r\n" + server + version + bulk("proto") + ":3\r\n"
        }

        private fun subscribe(kind: String, requested: List<String>) {
            subscribes.add(requested)
            subscriber = true
            val error = refusal ?: if (kind == "ssubscribe") shardRefusal(requested) else null
            if (error != null) {
                send("-$error\r\n")
                return
            }
            requested.forEach {
                channels.add(it)
                send(push(kind, it, ":${channels.size}\r\n"))
            }
        }

        private fun shardRefusal(requested: List<String>): String? = when {
            cluster == null -> null
            requested.distinctBy { SlotHash.getSlot(it) }.size > 1 -> "CROSSSLOT Keys in request don't hash to the same slot"
            else -> movedOrNull(requested.first())
        }

        private fun movedOrNull(channel: String): String? {
            return cluster?.redirect(this@FakePubSubServer, SlotHash.getSlot(channel))
        }

        fun giveUp(slot: Int) = channels.filter { SlotHash.getSlot(it) == slot }.forEach {
            channels.remove(it)
            send(push("sunsubscribe", it, ":${channels.size}\r\n"))
        }

        private fun publish(kind: String, channel: String, message: String, error: String? = null) {
            if (error != null) {
                send("-$error\r\n")
                return
            }
            val receivers = clients.filter { channel in it.channels }
            receivers.forEach { it.send(push(kind, channel, bulk(message))) }
            send(":${receivers.size}\r\n")
        }

        private fun push(kind: String, channel: String, last: String): String = ">3\r\n" + bulk(kind) + bulk(channel) + last

        private fun bulk(value: String): String = "$${value.length}\r\n$value\r\n"

        override fun close() = socket.close()
    }

    private companion object {
        const val BACKLOG = 50

        /**
         * Lettuce 握手时发出的命令：不应答它们时重连停在握手上，而不是半开。
         */
        val HANDSHAKE = setOf("HELLO", "CLIENT")
    }
}

/**
 * [FakePubSubServer] 组成的 Redis Cluster：前 [masters] 个节点均分全部 slot，之后的 [joining] 个尚未加入（[join]）。
 */
internal class FakeCluster(private val masters: Int, joining: Int = 0) : AutoCloseable {
    val nodes = List(masters + joining) { FakePubSubServer(this) }
    private val moved = ConcurrentHashMap<Int, FakePubSubServer>()

    /**
     * `CLUSTER NODES` 列出的节点。
     */
    @Volatile
    private var members = nodes.take(masters)

    /**
     * `MOVED` 中的主机名；`null` 时与 `CLUSTER NODES` 相同。
     */
    @Volatile
    var movedHost: String? = null

    val uris: List<RedisURI>
        get() = members.map { it.uri }

    fun join() {
        members = nodes
    }

    /**
     * [node] 下线并离开集群。
     */
    fun leave(node: FakePubSubServer) {
        members = members - node
        node.close()
    }

    fun ownerOf(slot: Int): FakePubSubServer = moved[slot] ?: nodes[slot * masters / SlotHash.SLOT_COUNT]

    /**
     * 把 [slot] 迁到 [to]，原节点向订阅者发送 `sunsubscribe`。
     */
    fun move(slot: Int, to: FakePubSubServer) {
        val from = ownerOf(slot)
        moved[slot] = to
        from.giveUp(slot)
    }

    fun redirect(node: FakePubSubServer, slot: Int): String? {
        val owner = ownerOf(slot)
        return if (owner === node) null else "MOVED $slot ${movedHost ?: owner.uri.host}:${owner.uri.port}"
    }

    fun describe(self: FakePubSubServer): String = members.joinToString("") { node ->
        val id = ('a' + nodes.indexOf(node)).toString().repeat(NODE_ID_LENGTH)
        val address = "${node.uri.host}:${node.uri.port}@${node.uri.port}"
        val flags = if (node === self) "myself,master" else "master"
        "$id $address $flags - 0 0 1 connected ${slotsOf(node)}\n"
    }

    private fun slotsOf(node: FakePubSubServer): String {
        val ranges = ArrayList<IntRange>()
        for (slot in 0 until SlotHash.SLOT_COUNT) {
            if (ownerOf(slot) !== node) {
                continue
            }
            val last = ranges.lastOrNull()
            if (last?.last == slot - 1) {
                ranges[ranges.lastIndex] = last.first..slot
            } else {
                ranges.add(slot..slot)
            }
        }
        return ranges.joinToString(" ") { "${it.first}-${it.last}" }
    }

    override fun close() = nodes.forEach { it.close() }

    private companion object {
        const val NODE_ID_LENGTH = 40
    }
}
