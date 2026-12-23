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

package me.ahoo.cocache.core.suspending

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.future
import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.CacheLoader
import me.ahoo.cocache.api.ConditionalDelete
import me.ahoo.cocache.api.ConditionalGet
import me.ahoo.cocache.api.ConditionalPut
import me.ahoo.cocache.api.Lookup
import me.ahoo.cocache.api.ReadableCache
import me.ahoo.cocache.api.SetStore
import me.ahoo.cocache.api.Store
import me.ahoo.cocache.api.SuspendingCache
import me.ahoo.cocache.api.SuspendingReadableCache
import me.ahoo.cocache.api.SuspendingSetStore
import me.ahoo.cocache.api.SuspendingStore
import me.ahoo.cocache.api.SuspendingVersionedCache
import me.ahoo.cocache.api.SuspendingVersionedStore
import me.ahoo.cocache.api.Versioned
import me.ahoo.cocache.api.VersionedCache
import me.ahoo.cocache.api.VersionedPut
import me.ahoo.cocache.api.VersionedStore
import me.ahoo.cocache.api.spi.Digest
import me.ahoo.cocache.core.CacheSpec
import me.ahoo.cocache.core.SuspendingCacheLoader
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.suspendingLoader
import me.ahoo.cocache.core.suspendingVersionedLoader
import me.ahoo.cocache.test.CacheAccess
import java.time.Duration

/**
 * 经挂起视图运行 TCK：用例的每次调用在调用线程上启动一次挂起调用（`Dispatchers.Unconfined`，在第一个挂起点之前就地执行），
 * 再像 [CacheAccess.ASYNC] 一样等待其结果（线程处于 WAITING，异常为原始异常）；声明中的同步数据源换成在调用线程上启动的
 * [SuspendingCacheLoader]（`Dispatchers.Unconfined`），用例中按线程名编排的钩子因此仍作用于发起调用的线程。
 */
internal object SuspendingAccess : CacheAccess {
    override fun <K : Any, V : Any> cache(cache: Cache<K, V>): Cache<K, V> = SuspendingBackedCache(cache.suspending())

    override fun <K : Any, V : Any> versionedCache(cache: VersionedCache<K, V>): VersionedCache<K, V> =
        SuspendingBackedVersionedCache(cache.suspending())

    override fun <K : Any, V : Any> store(store: Store<K, V>): Store<K, V> = SuspendingBackedStore(store.suspending())

    override fun <K : Any, V : Any> versionedStore(store: VersionedStore<K, V>): VersionedStore<K, V> =
        SuspendingBackedVersionedStore(store.suspending())

    override fun <K : Any, E : Any> setStore(store: SetStore<K, E>): SetStore<K, E> =
        SuspendingBackedSetStore(store.suspending())

    override fun <K : Any, V : Any> source(builder: CacheSpec.Builder<K, V>) {
        val loader = builder.loader ?: return
        builder.loader = null
        builder.suspendingLoader(Dispatchers.Unconfined, BlockingSuspendingLoader(loader))
    }

    override fun <K : Any, V : Any> source(builder: VersionedCacheSpec.Builder<K, V>) {
        val versioned = builder.versionedLoader ?: return
        builder.versionedLoader = null
        @Suppress("UNCHECKED_CAST")
        builder.suspendingVersionedLoader(
            Dispatchers.Unconfined,
            BlockingSuspendingLoader(versioned as CacheLoader<K, Versioned<V?>>)
        )
    }

    override fun toString(): String = "SuspendingAccess"
}

private class BlockingSuspendingLoader<K : Any, V : Any>(private val delegate: CacheLoader<K, V>) : SuspendingCacheLoader<K, V> {
    override suspend fun load(key: K): V? = delegate.load(key)

    override suspend fun loadAll(keys: Collection<K>): Map<K, V> = delegate.loadAll(keys)
}

/**
 * 在调用线程上就地启动 [block]，等待其结果（`CacheAccess.await` 解包并断言没有 `CompletionException`）。
 */
private fun <T> call(block: suspend CoroutineScope.() -> T): T =
    CacheAccess.await {
        CoroutineScope(
            Dispatchers.Unconfined
        ).future(start = CoroutineStart.UNDISPATCHED, block = block)
    }

/**
 * 经挂起视图实现的读取（五种同步类型的读取都经它）。
 */
internal abstract class SuspendingBackedReads<K : Any, V : Any>(private val reads: SuspendingReadableCache<K, V>) :
    ReadableCache<K, V> {
    override val name: String
        get() = reads.name

    override fun get(key: K): V? = call { reads.get(key) }

    override fun getAll(keys: Collection<K>): Map<K, V> = call { reads.getAll(keys) }

    override fun lookup(key: K): Lookup<V> = call { reads.lookup(key) }

    override fun lookupAll(keys: Collection<K>): Map<K, Lookup<V>> = call { reads.lookupAll(keys) }
}

internal class SuspendingBackedCache<K : Any, V : Any>(private val view: SuspendingCache<K, V>) :
    SuspendingBackedReads<K, V>(view),
    Cache<K, V> {
    override fun get(key: K, loader: CacheLoader<K, V>): V? = call { view.get(key) { loader.load(it) } }

    override fun put(key: K, value: V) = call { view.put(key, value) }

    override fun put(key: K, value: V, ttl: Duration) = call { view.put(key, value, ttl) }

    override fun putAll(entries: Map<K, V>) = call { view.putAll(entries) }

    override fun putAll(entries: Map<K, V>, ttl: Duration) = call { view.putAll(entries, ttl) }

    override fun invalidate(key: K) = call { view.invalidate(key) }

    override fun invalidateAll(keys: Collection<K>) = call { view.invalidateAll(keys) }

    override fun async() = view.async()

    override fun suspending() = view
}

internal class SuspendingBackedVersionedCache<K : Any, V : Any>(private val view: SuspendingVersionedCache<K, V>) :
    SuspendingBackedReads<K, V>(view),
    VersionedCache<K, V> {
    override fun getVersioned(key: K): Versioned<V>? = call { view.getVersioned(key) }

    override fun putIfNewer(key: K, value: V, version: Long): VersionedPut = call {
        view.putIfNewer(
            key,
            value,
            version
        )
    }

    override fun putIfNewer(key: K, value: V, version: Long, ttl: Duration?): VersionedPut =
        call { view.putIfNewer(key, value, version, ttl) }

    override fun invalidateIfNewer(key: K, version: Long): VersionedPut = call { view.invalidateIfNewer(key, version) }

    override fun invalidateIfNewer(key: K, version: Long, ttl: Duration?): VersionedPut =
        call { view.invalidateIfNewer(key, version, ttl) }

    override fun evict(key: K) = call { view.evict(key) }

    override fun purge(key: K) = call { view.purge(key) }

    override fun async() = view.async()

    override fun suspending() = view
}

internal class SuspendingBackedStore<K : Any, V : Any>(private val view: SuspendingStore<K, V>) :
    SuspendingBackedReads<K, V>(view),
    Store<K, V> {
    override fun put(key: K, value: V) = call { view.put(key, value) }

    override fun put(key: K, value: V, ttl: Duration) = call { view.put(key, value, ttl) }

    override fun putAll(entries: Map<K, V>) = call { view.putAll(entries) }

    override fun putAll(entries: Map<K, V>, ttl: Duration) = call { view.putAll(entries, ttl) }

    override fun delete(key: K) = call { view.delete(key) }

    override fun deleteIfMatch(key: K, expected: Digest): ConditionalDelete = call { view.deleteIfMatch(key, expected) }

    override fun lookupRemote(key: K): Lookup.Known<V> = call { view.lookupRemote(key) }

    override fun getRemoteWithDigest(key: K): ConditionalGet.Current<V> = call { view.getRemoteWithDigest(key) }

    override fun getIfChanged(key: K, known: Digest?): ConditionalGet<V> = call { view.getIfChanged(key, known) }

    override fun putIfMatch(key: K, expected: Digest?, value: V): ConditionalPut = call {
        view.putIfMatch(key, expected, value)
    }

    override fun putIfMatch(key: K, expected: Digest?, value: V, ttl: Duration): ConditionalPut =
        call { view.putIfMatch(key, expected, value, ttl) }

    override fun async() = view.async()

    override fun suspending() = view
}

internal class SuspendingBackedVersionedStore<K : Any, V : Any>(private val view: SuspendingVersionedStore<K, V>) :
    SuspendingBackedReads<K, V>(view),
    VersionedStore<K, V> {
    override fun getVersioned(key: K): Versioned<V>? = call { view.getVersioned(key) }

    override fun lookupRemote(key: K): Lookup.Known<V> = call { view.lookupRemote(key) }

    override fun putIfNewer(key: K, value: V, version: Long): VersionedPut = call {
        view.putIfNewer(
            key,
            value,
            version
        )
    }

    override fun putIfNewer(key: K, value: V, version: Long, ttl: Duration?): VersionedPut =
        call { view.putIfNewer(key, value, version, ttl) }

    override fun deleteIfNewer(key: K, version: Long): VersionedPut = call { view.deleteIfNewer(key, version) }

    override fun deleteIfNewer(key: K, version: Long, ttl: Duration?): VersionedPut =
        call { view.deleteIfNewer(key, version, ttl) }

    override fun purge(key: K) = call { view.purge(key) }

    override fun async() = view.async()

    override fun suspending() = view
}

internal class SuspendingBackedSetStore<K : Any, E : Any>(private val view: SuspendingSetStore<K, E>) :
    SuspendingBackedReads<K, Set<E>>(view),
    SetStore<K, E> {
    override fun get(key: K): Set<E> = requireNotNull(call { view.get(key) })

    override fun add(key: K, elements: Collection<E>) = call { view.add(key, elements) }

    override fun remove(key: K, elements: Collection<E>) = call { view.remove(key, elements) }

    override fun clear(key: K) = call { view.clear(key) }

    override fun put(key: K, value: Set<E>) = call { view.put(key, value) }

    override fun put(key: K, value: Set<E>, ttl: Duration) = call { view.put(key, value, ttl) }

    override fun putAll(entries: Map<K, Set<E>>) = call { view.putAll(entries) }

    override fun putAll(entries: Map<K, Set<E>>, ttl: Duration) = call { view.putAll(entries, ttl) }

    override fun async() = view.async()

    override fun suspending() = view
}
