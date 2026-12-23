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
import io.lettuce.core.CommandListenerWriter
import io.lettuce.core.RedisChannelHandler
import io.lettuce.core.RedisChannelWriter
import io.lettuce.core.RedisConnectionStateListener
import io.lettuce.core.RedisException
import io.lettuce.core.api.StatefulConnection
import io.lettuce.core.protocol.CommandExpiryWriter
import io.lettuce.core.protocol.DefaultEndpoint
import me.ahoo.cocache.api.spi.InvalidationChannel
import me.ahoo.cocache.api.spi.InvalidationFrame
import me.ahoo.cocache.api.spi.InvalidationListener
import me.ahoo.cocache.api.spi.Keyspace
import me.ahoo.cocache.api.spi.Subscription
import java.lang.reflect.Method
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Redis 失效通道的公共部分：每个后端一条订阅连接，按频道分发给订阅者。每个 [Keyspace] 一个频道 `{keyPrefix}inv:{namespace}`
 * （[channelOf]，RFC 0005 §4.7）：前缀不同、命名空间相同的两个应用各自只收到自己的帧。
 *
 * - 订阅（含断线重连后 Lettuce 自动重新订阅）得到服务端确认时，重置该频道的所有订阅者。
 * - 读不懂的帧（未知版本、未知类型、解码失败）重置该频道的所有订阅者，不丢弃（D3）：丢弃的就是一次失效。
 * - 心跳：周期性 PING 订阅连接，失败或超时即重置所有订阅者（半开连接期间的事件可能已丢失），并强制断开订阅连接，由 Lettuce 自动重连并重新订阅。
 * - 不假定 Lettuce 的重新订阅会成功：它把一条连接上的全部频道放进一条命令重放，被 Redis 拒绝时（Cluster 中跨 slot 的 `SSUBSCRIBE`、
 *   `BUSY`、`OOM`、`NOPERM`）只记录日志，而没有任何订阅的连接照样应答 PING。所以承载订阅的连接一断开，它的频道就记为未确认
 *   （[lost]），直到各自的确认到达；PING 成功而仍未确认的，每次心跳重置订阅者、逐个频道重新订阅，并报告降级（[heartbeatDegraded]）。
 * - 订阅者收到编码 key（[Keyspace.encodedKeys]，S4），按订阅的先后依次回调。
 * - 订阅失败时撤销本次创建的频道条目；单个订阅者抛出异常不影响其余订阅者，订阅时它的 `onReset` 抛出也不让订阅失败（记录后照常返回句柄）。
 * - 订阅阻塞等待 SUBSCRIBE 的应答与服务端确认，两段都不响应中断，被中断时保留中断标志。
 * - 订阅与退订串行执行（[subscriptionLock]），同一连接上的 SUBSCRIBE / UNSUBSCRIBE 因此与频道条目的增删同序。
 *   经典模式不处理服务端的 `unsubscribed`：Redis 不会主动退订经典频道，唯一的退订来自这里，且不会晚于之后的订阅生效；
 *   Sharded 模式的服务端退订（slot 迁移）见 [ShardedInvalidationChannel]。
 *
 * 子类提供具体的订阅、退订、发布与心跳命令，并在初始化末尾调用 [start]。
 */
internal abstract class RedisInvalidationChannel(
    internal val connections: RedisConnections,
    private val heartbeat: Duration,
    private val ackTimeout: Duration,
) : InvalidationChannel, AutoCloseable {
    protected val listeners = ConcurrentHashMap<String, CopyOnWriteArrayList<InvalidationListener>>()

    /**
     * 订阅丢失（承载订阅的连接断开、服务端退订、确认节点不再是所属主节点）后尚未重新确认的频道：期间收不到远端事件，
     * 本地副本却会从 L1 重新填充，所以每次心跳都重置订阅者并重试订阅（[retryUnconfirmed]），陈旧上界是心跳周期加重新订阅的耗时
     * （G1），而不是 `localMaxAge`。
     */
    protected val unconfirmed: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * 频道 → 它的 keyspace（[channelOf] 是单射），分发时以它把帧中的存储 key 换成编码 key。订阅时登记，不随退订移除。
     */
    private val keyspaces = ConcurrentHashMap<String, Keyspace>()

    /**
     * keyspace → 频道名的字节（[channelOf]）：每次发布复用，不重新构造频道名与编码。
     */
    private val channelBytes = ConcurrentHashMap<Keyspace, ByteArray>()

    /**
     * [keyspace] 频道名的字节（UTF-8）。调用方不得修改返回的数组。
     */
    protected fun channelBytesOf(keyspace: Keyspace): ByteArray =
        channelBytes.computeIfAbsent(keyspace) { channelOf(it).toByteArray(Charsets.UTF_8) }

    /**
     * 等待中的订阅确认：Lettuce 在命令完成之后才回调确认，订阅方需要等重置真正执行完再返回，
     * 否则迟到的重置会清掉订阅之后才填充的本地副本。
     */
    private val pendingAcks = ConcurrentHashMap<String, CountDownLatch>()

    /**
     * 串行化订阅与退订（含等待服务端应答）。否则多个运行时共享一个后端时：订阅者可能加入刚被最后一个订阅者移除的旧列表，
     * 随后的 UNSUBSCRIBE 让它永久收不到失效；首次订阅失败时会把并发加入的订阅者一并移除；退订的 UNSUBSCRIBE 也可能晚于
     * 随后的 SUBSCRIBE 生效。只在创建、关闭缓存时争用，不在读写路径上；确认、心跳与消息分发都不取这把锁。
     */
    private val subscriptionLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cocache-redis-heartbeat").apply { isDaemon = true }
    }

    /**
     * 启动心跳。子类注册完连接监听器之后调用，避免心跳在子类初始化完成前触发。
     */
    protected fun start() {
        val delayMs = heartbeat.toMillis().coerceAtLeast(1L)
        scheduler.scheduleWithFixedDelay(::beat, delayMs, delayMs, TimeUnit.MILLISECONDS)
    }

    protected abstract fun subscribeAsync(channel: ByteArray): CompletableFuture<Void>

    protected abstract fun unsubscribeAsync(channel: ByteArray): CompletableFuture<Void>

    /**
     * 阻塞地发布（`PUBLISH` 或 `SPUBLISH`，同 [publish]）：只用于创建存储时的频道探测（[RedisBackend.store]）。
     */
    internal abstract fun publishBlocking(channel: ByteArray, frame: ByteArray)

    /**
     * 心跳探测：失败或超时抛出异常。
     */
    internal abstract fun ping()

    /**
     * 订阅者的 `onReset` 抛出异常（包括 `Error`）时记录，订阅照常完成、返回可关闭的句柄（[resetQuietly]，#821）：与第一个订阅者
     * （确认回调中的重置）、重连与读不懂的帧的重置相同，两种模式共用。否则加入已有频道的订阅者已登记、调用方却拿不到句柄，
     * 它此后照常收到失效且永远无法退订。
     */
    override fun subscribe(keyspace: Keyspace, listener: InvalidationListener): Subscription {
        val channel = channelOf(keyspace)
        keyspaces.putIfAbsent(channel, keyspace)
        var joined = false
        val channelListeners = synchronized(subscriptionLock) {
            val existing = listeners[channel]
            if (existing == null) {
                subscribeFirstExplained(keyspace, channel, listener)
            } else {
                existing.add(listener)
                joined = true
                existing
            }
        }
        if (joined) {
            resetQuietly(channel, listener)
        }
        val closed = AtomicBoolean()
        return Subscription {
            if (closed.compareAndSet(false, true)) {
                unsubscribe(channel, channelListeners, listener)
            }
        }
    }

    /**
     * [subscribeFirst]；ACL 不放行这个频道时（`NOPERM … channel`）改以指明要放行的频道模式的 [IllegalStateException] 失败（cause 为
     * Redis 的回复）：缓存因此在创建时失败，而不是在第一次漏掉失效时才被发现。只读的缓存不探测发布，订阅就是它对频道权限的检查。
     */
    private fun subscribeFirstExplained(
        keyspace: Keyspace,
        channel: String,
        listener: InvalidationListener
    ): CopyOnWriteArrayList<InvalidationListener> {
        try {
            return subscribeFirst(channel, listener)
        } catch (e: RedisException) {
            if (!RedisBackend.isPermissionDenied(e)) {
                throw e
            }
            throw IllegalStateException(
                "Redis denied subscribing to the invalidation channel[$channel] of $keyspace: allow the channel pattern " +
                    "[${channelPatternOf(keyspace)}] in the ACL of this connection's user. Without it this node would never hear " +
                    "invalidations and serve stale local copies. Redis replied: ${e.message}",
                e
            )
        }
    }

    /**
     * 频道的第一个订阅者：登记频道条目并 SUBSCRIBE；确认回调会重置该频道的全部订阅者，包括这一个，等它执行完再返回。
     * 订阅失败时撤销条目，否则该 keyspace 永久收不到失效，之后的订阅者也会跳过 SUBSCRIBE。持有 [subscriptionLock] 时调用。
     *
     * 两段等待都不响应中断（#822，同 [RedisConnections.join]）：SUBSCRIBE 至多一个 `commandTimeout`，确认至多 [ackTimeout]
     * （[awaitUninterruptibly]），被中断时保留中断标志。否则已带中断标志的调用方在服务端确认之后仍以 `InterruptedException` 失败，
     * 条目却已登记、拿不到句柄。没有正常返回时（任何异常）都撤销条目，登记与句柄总是一起交给调用方。
     */
    private fun subscribeFirst(
        channel: String,
        listener: InvalidationListener
    ): CopyOnWriteArrayList<InvalidationListener> {
        val channelListeners = CopyOnWriteArrayList(listOf(listener))
        val ack = CountDownLatch(1)
        // 登记订阅者之前登记、撤销之后移除：看得到订阅者而不在 pendingAcks 中的频道，首次订阅已经结束（isSubscribing）
        pendingAcks[channel] = ack
        listeners[channel] = channelListeners
        var subscribed = false
        try {
            connections.join(subscribeAsync(channel.toByteArray(Charsets.UTF_8)))
            if (!awaitUninterruptibly(ack, ackTimeout)) {
                log.warn { "Invalidation channel[$channel] - subscribe acknowledgement not received in $ackTimeout." }
            }
            subscribed = true
        } finally {
            if (!subscribed) {
                listeners.remove(channel, channelListeners)
            }
            pendingAcks.remove(channel, ack)
        }
        return channelListeners
    }

    /**
     * [channel] 的首次订阅仍在等待确认（[subscribeFirst]）。
     */
    protected fun isSubscribing(channel: String): Boolean = pendingAcks.containsKey(channel)

    /**
     * 移除订阅者；频道的最后一个订阅者离开时移除条目并 UNSUBSCRIBE（在 [subscriptionLock] 内等待应答，之后的订阅才发出 SUBSCRIBE）。
     */
    private fun unsubscribe(
        channel: String,
        channelListeners: CopyOnWriteArrayList<InvalidationListener>,
        listener: InvalidationListener
    ) {
        synchronized(subscriptionLock) {
            channelListeners.remove(listener)
            if (channelListeners.isEmpty() && listeners.remove(channel, channelListeners)) {
                connections.join(unsubscribeAsync(channel.toByteArray(Charsets.UTF_8)))
            }
        }
    }

    /**
     * 最近一次心跳的失败：PING 失败，或心跳任务抛出异常；没有时为 `null`。
     */
    @Volatile
    private var heartbeatError: String? = null

    /**
     * 最近一次心跳结束时仍有未确认的订阅（[heartbeatDegraded]）。
     */
    @Volatile
    private var degradedAtLastHeartbeat = false

    /**
     * 最近一次心跳失败的原因；最近一次心跳成功（或尚未执行心跳）时为 `null`。只读状态，供健康检查查看。
     *
     * 未确认的订阅在心跳时判定、在读取时复核：重新订阅的确认在心跳之后才到达，到达即恢复，不必等到下一次心跳；两次心跳之间的断线重连
     * 不会让它短暂报告失败。
     */
    internal val lastHeartbeatFailure: String?
        get() = heartbeatError ?: if (degradedAtLastHeartbeat) heartbeatDegraded() else null

    /**
     * 心跳任务：任何异常都不能逃出去。`scheduleWithFixedDelay` 的任务抛出异常（包括 `Error`）后不再执行，节点从此失去自愈能力（G1），
     * 例如强制重连时抛出的 `NoClassDefFoundError`。`VirtualMachineError` 也不重新抛出：
     * 停掉心跳无助于 JVM 恢复，`OutOfMemoryError` 也可能只是暂时的。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun beat() {
        try {
            probe()
        } catch (e: Throwable) {
            heartbeatError = e.toString()
            log.error(e) { "Invalidation channel heartbeat task failed - continue with the next heartbeat." }
        }
    }

    /**
     * [ping] 正常返回后仍存在的降级原因：仍有未确认的订阅。PING 成功只说明连接是活的，不说明订阅还在，
     * 所以这时心跳不能报告正常，避免永久失败的重新订阅在健康检查中被掩盖。正常时返回 `null`。
     */
    private fun heartbeatDegraded(): String? {
        val pending = unconfirmed.filter { listeners.containsKey(it) }.sorted()
        return if (pending.isEmpty()) null else "Unconfirmed subscriptions: ${pending.joinToString(", ")}"
    }

    /**
     * 在 [connection] 断开时调用 [onLost]（在它的事件循环上）。断开总是先于重连之后的重放，同一条连接上的确认因此不会早于它：
     * 先记为未确认、再由确认清除，不需要区分确认来自哪一次连接。
     */
    protected fun watchDisconnects(connection: StatefulConnection<ByteArray, ByteArray>, onLost: () -> Unit) {
        connection.addListener(
            object : RedisConnectionStateListener {
                override fun onRedisDisconnected(connection: RedisChannelHandler<*, *>) = onLost()
            }
        )
    }

    /**
     * 承载 [channels] 的连接断开：在各自的确认到达之前都是未确认的。没有订阅者的频道不记。
     */
    protected fun lost(channels: Collection<String>) {
        channels.filterTo(unconfirmed) { listeners.containsKey(it) }
    }

    /**
     * 重置仍未确认的频道的订阅者并逐个重新订阅（每个频道一条命令：一条命令中的频道跨 slot 时会被整条拒绝，见类注释）。
     * 每次心跳在 PING 成功之后调用：PING 失败时全部订阅者已经重置、连接被强制断开，重新订阅只会同样失败，断线期间每次心跳、
     * 每个频道都多一条日志。
     *
     * @param channels 只重试其中的频道
     */
    protected fun retryUnconfirmed(channels: Collection<String> = unconfirmed) {
        channels.filter { it in unconfirmed }.forEach { channel ->
            reset(channel)
            resubscribe(channel)
        }
    }

    /**
     * 重新订阅（不等待）：确认回调负责重置并移出 [unconfirmed]；失败时留在 [unconfirmed] 中等下次心跳。
     * 失败通常是 Redis 的错误应答，应答本身就是原因，不带堆栈。
     */
    protected fun resubscribe(channel: String) {
        if (!listeners.containsKey(channel)) {
            unconfirmed.remove(channel)
            return
        }
        subscribeAsync(channel.toByteArray(Charsets.UTF_8)).whenComplete { _, error ->
            if (error != null) {
                log.warn { "Invalidation channel[$channel] - resubscribe failed, retry on next heartbeat: $error" }
            }
        }
    }

    /**
     * PING 失败（包括抛出 `Error`）时重置全部订阅者并强制重连：重置不能因为 PING 抛出的类型被跳过，否则这一拍本地副本没有清。
     */
    @Suppress("TooGenericExceptionCaught")
    internal fun probe() {
        try {
            ping()
            degradedAtLastHeartbeat = heartbeatDegraded() != null
            heartbeatError = null
        } catch (e: Throwable) {
            heartbeatError = e.toString()
            log.warn(e) { "Invalidation channel heartbeat failed - reset all subscribers and force reconnect." }
            resetAll()
            forceReconnect()
        }
    }

    /**
     * 心跳失败后强制重连订阅连接：半开 TCP 连接上 Lettuce 仍认为已连接，不会自行重连。
     * 断开底层通道后由 Lettuce 的自动重连恢复连接并重新订阅，确认回调再重置订阅者。
     */
    protected open fun forceReconnect() {
        if (!disconnect(connections.pubSub)) {
            log.warn { "Invalidation channel - cannot force reconnect of the subscription connection, rely on TCP keepalive." }
        }
    }

    /**
     * 在心跳线程上执行（不阻塞 Lettuce 事件循环）；通道关闭后忽略。
     */
    protected fun execute(task: Runnable) {
        try {
            scheduler.execute(task)
        } catch (e: RejectedExecutionException) {
            log.debug(e) { "Invalidation channel closed - ignore task." }
        }
    }

    private fun resetAll() {
        listeners.forEach { (channel, channelListeners) -> channelListeners.forEach { resetQuietly(channel, it) } }
    }

    protected fun reset(channel: String) {
        listeners[channel]?.forEach { resetQuietly(channel, it) }
    }

    /**
     * 某个订阅者的重置抛出异常（包括 `Error`）不能让其余订阅者错过重置，也不能跳过随后的强制重连或逃出心跳任务、Lettuce 的回调。
     * `VirtualMachineError` 同样不重新抛出（与 [dispatch] 不同）：重置是消息丢失之后的兜底，跳过它，其余订阅者的陈旧上界就从
     * 心跳周期退回 `localMaxAge`。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun resetQuietly(channel: String, listener: InvalidationListener) {
        try {
            listener.onReset()
        } catch (e: Throwable) {
            log.error(e) { "Invalidation listener reset failed on channel[$channel]." }
        }
    }

    /**
     * 收到消息：解码并分发给该频道的订阅者。读不懂的帧（[InvalidationFrame.decode] 拒绝的未知版本、预留的帧版本 2、截断或尾随字节）
     * 按该频道的重置处理（RFC 0005 §4.7，D3）：清空 L2、递增全部戳，只会多淘汰，不会丢失效；丢弃它丢的就是一次失效。
     *
     * 某个订阅者抛出异常（包括 `Error`，以及 Kotlin 代码抛出的受检异常）记录后继续分发，不能让其余订阅者错过本次失效。
     * `VirtualMachineError` 照常抛出，交给 Lettuce 与 Netty：消息本来就是至多一次投递，因此错过的订阅者由 `localMaxAge` 兜底。
     */
    @Suppress("TooGenericExceptionCaught")
    protected fun dispatch(channel: ByteArray, message: ByteArray) {
        val name = String(channel, Charsets.UTF_8)
        // 订阅时先登记 keyspace、再登记订阅者：没有 keyspace 的频道也没有订阅者
        val keyspace = keyspaces[name] ?: return
        val channelListeners = listeners[name] ?: return
        val decoded = try {
            InvalidationFrame.decode(message)
        } catch (e: IllegalArgumentException) {
            log.warn(e) { "Unreadable invalidation frame on channel[$name] - reset subscribers." }
            channelListeners.forEach { resetQuietly(name, it) }
            return
        }
        val keys = keyspace.encodedKeys(decoded.keys)
        channelListeners.forEach { listener ->
            try {
                listener.onInvalidated(keys, decoded.origin)
            } catch (e: VirtualMachineError) {
                throw e
            } catch (e: Throwable) {
                log.error(e) { "Invalidation listener failed on channel[$name]." }
            }
        }
    }

    /**
     * 订阅得到服务端确认：移出 [unconfirmed]，重置该频道的订阅者，并唤醒等待确认的订阅方。
     */
    protected fun acknowledged(channel: ByteArray) {
        val name = String(channel, Charsets.UTF_8)
        unconfirmed.remove(name)
        log.info { "Invalidation channel[$name] subscribed - reset subscribers." }
        reset(name)
        pendingAcks[name]?.countDown()
    }

    override fun close() {
        scheduler.shutdownNow()
    }

    companion object {
        private val log = KotlinLogging.logger {}

        /**
         * 频道名中前缀之后、命名空间之前的部分：频道为 `{keyPrefix}inv:{namespace}`（RFC 0005 §4.7，随 M4 冻结）。
         */
        private const val CHANNEL_MARK = "inv:"

        /**
         * 至多等待 [timeout] 直到 [latch] 归零，返回是否归零。不响应中断：被中断时接着等到同一个截止时间（不重新计时），
         * 返回前恢复中断标志。
         */
        internal fun awaitUninterruptibly(latch: CountDownLatch, timeout: Duration): Boolean {
            val deadline = System.nanoTime() + timeout.toNanos()
            var interrupted = false
            try {
                while (true) {
                    try {
                        return latch.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        /**
         * [keyspace] 的频道：`{keyPrefix}inv:{namespace}`。
         */
        fun channelOf(keyspace: Keyspace): String = keyspace.keyPrefix + CHANNEL_MARK + keyspace.namespace

        /**
         * 放行 [keyspace] 频道的 ACL 模式：前缀非空时为该前缀下全部频道的 `&{keyPrefix}inv:*`；前缀为空时没有公共前缀，
         * 为这一个频道 `&inv:{namespace}`（`&inv:*` 会放行同一 Redis 上所有空前缀应用的频道）。
         */
        fun channelPatternOf(keyspace: Keyspace): String {
            if (keyspace.keyPrefix.isEmpty()) {
                return "&" + channelOf(keyspace)
            }
            return "&${keyspace.keyPrefix}$CHANNEL_MARK*"
        }

        /**
         * Lettuce 的集群写入器（包私有类）：Cluster 连接的最外层写入器，按 slot 把命令分给节点连接，没有 slot 的命令
         * （经典 Pub/Sub 的 `SUBSCRIBE`、`PING`）走它包着的默认连接。
         */
        private const val CLUSTER_WRITER = "io.lettuce.core.cluster.ClusterDistributionChannelWriter"

        /**
         * [CLUSTER_WRITER] 公开的 `disconnectDefaultEndpoint()`（Lettuce 6.8 与 7.x 都有，Lettuce 自己在拓扑变化时用它断开默认连接）。
         * 类是包私有的，只能经反射调用；取不到（类或方法不存在、不可访问）时为 `null`，[disconnect] 返回 `false`，心跳照旧告警。
         */
        internal val disconnectDefaultEndpoint: Method? by lazy {
            try {
                Class.forName(CLUSTER_WRITER, false, RedisChannelWriter::class.java.classLoader)
                    .getMethod("disconnectDefaultEndpoint")
                    .takeIf { it.trySetAccessible() }
            } catch (e: ReflectiveOperationException) {
                log.warn(e) { "Cannot resolve $CLUSTER_WRITER.disconnectDefaultEndpoint() - rely on TCP keepalive." }
                null
            }
        }

        /**
         * 断开连接的底层通道，触发自动重连：单机与节点连接为 Lettuce 公开的 [DefaultEndpoint.disconnect]；Cluster 连接（如经典
         * Pub/Sub 的默认连接）为集群写入器的 `disconnectDefaultEndpoint()`（[CLUSTER_WRITER]），断开它包着的默认连接。
         * 无法定位到端点时返回 `false`。
         *
         * 端点外可能包着命令超时（[CommandExpiryWriter]，Lettuce 7 的 `MaintenanceAwareExpiryWriter` 是它的子类）与命令监听
         * （[CommandListenerWriter]）的写入器，逐层拆开（集群写入器在内部同样逐层拆开）。不用 Lettuce 7 的 `Delegating` 接口：
         * Spring Boot 4.0 管理的 Lettuce 6.8 没有它，两个写入器的 `getDelegate()` 则在 6.8 与 7.x 上都有。
         */
        fun disconnect(connection: StatefulConnection<*, *>): Boolean {
            var writer: RedisChannelWriter? = (connection as? RedisChannelHandler<*, *>)?.channelWriter
            while (true) {
                writer = when (writer) {
                    is CommandExpiryWriter -> writer.delegate
                    is CommandListenerWriter -> writer.delegate
                    else -> break
                }
            }
            if (writer is DefaultEndpoint) {
                writer.disconnect()
                return true
            }
            return writer != null && disconnectClusterDefault(writer)
        }

        /**
         * 断开集群写入器包着的默认连接；[writer] 不是集群写入器、或它拆不出默认端点（`IllegalStateException`）时返回 `false`。
         */
        internal fun disconnectClusterDefault(writer: Any, method: Method? = disconnectDefaultEndpoint): Boolean {
            if (method == null || !method.declaringClass.isInstance(writer)) {
                return false
            }
            return try {
                method.invoke(writer)
                true
            } catch (e: ReflectiveOperationException) {
                log.warn(e.cause ?: e) { "Cannot disconnect the default endpoint of $writer." }
                false
            }
        }

        fun create(connections: RedisConnections, options: RedisBackendOptions): RedisInvalidationChannel {
            val heartbeat = options.heartbeat
            val ackTimeout = options.commandTimeout
            return when (options.channelMode) {
                RedisChannelMode.PUBSUB -> PubSubInvalidationChannel(connections, heartbeat, ackTimeout)
                RedisChannelMode.SHARDED -> ShardedInvalidationChannel(connections, heartbeat, ackTimeout)
            }
        }
    }
}
