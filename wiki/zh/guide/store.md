---
title: Store
description: 唯一副本在 Redis 中的值的权威类型：何时用 Store，声明它，不申请 lease 的读取，put 与同步完成的 delete，用 getRemoteWithDigest、getIfChanged、putIfMatch 与 deleteIfMatch 做条件写入，摘要，默认值，持久性，以及 Redis 故障。
---

# Store

`Store<K, V>` 在 Redis 中保存它的值的**唯一副本**：控制面发布的策略快照、撤销表、会话、一次性验证码、幂等键、只能由离线作业重建的投影。没有 loader。Redis 丢了一个 key，它就没了，所以 `Store` 从不自行删除、从不重试删除，读取失败时明确抛出，而不去猜测。

| | `Store<K, V>` |
|-|---------------|
| 数据来自 | 你的写入 |
| 读取 | `get`、`getAll`、`lookup`、`lookupAll`；`lookupRemote` 读取 Redis 此刻的值；`getRemoteWithDigest` 与 `getIfChanged` 连同摘要读取 Redis |
| 写入 | `put`、`putAll`（后写者胜）；`putIfMatch`（比较后写入） |
| 删除 | `delete`、`deleteIfMatch`：同步完成，从不重试 |
| Redis 读失败时 | `Lookup.Unknown`：`get` 抛出 `CacheReadException`，除非设置了 `unknownRead = ABSENT` |
| Redis 写失败时 | 抛出 `CacheWriteException`；从不补偿，也从不重试 |
| 默认寿命 | `ttl` 永不过期，`local-max-age` 30 秒，`absent-ttl` 10 秒 |
| 需要 | 不驱逐其 key 的 Redis（见[驱逐检查](./configuration.md#eviction-check)） |

## 声明 {#declare}

::: code-group

```kotlin [Kotlin]
@CoCache(keyPrefix = "flag:")
interface FeatureFlagStore : Store<String, String>

@EnableCoCache(caches = [FeatureFlagStore::class])
@SpringBootApplication
class App

// 或者声明为 spec bean
@Bean
fun snapshotSpec(mapper: ObjectMapper): StoreSpec<String, PolicySnapshot> =
    storeSpec("policy-snapshot") {
        codec = jacksonCodec<PolicySnapshot>(mapper)
    }
```

```java [Java]
@CoCache(keyPrefix = "flag:")
public interface FeatureFlagStore extends Store<String, String> {}

@Bean
StoreSpec<String, PolicySnapshot> snapshotSpec(ObjectMapper mapper) {
    return StoreSpec.<String, PolicySnapshot>builder("policy-snapshot")
        .codec(JacksonCodec.of(mapper, PolicySnapshot.class))
        .build();
}
```

:::

`Store` 没有数据源：`Store` 接口上的 `@CoCache(loader)` 或 `source = EXTERNAL` 让启动失败。对 `Store` 接口，存在 key 与值类型都与它相同的 `CacheLoader` 或 `AsyncCacheLoader` bean 时，启动时记录告警：loader 能重建的数据属于 [`Cache`](./cache.md)。创建 `Store` 还需要后端的存储支持条件读写；Redis 与内存后端都支持。

## 读取 {#reading}

```kotlin
flags["dark-mode"]                  // Redis 中没有时为 null
flags.lookup("dark-mode")           // Present、Absent 或 Unknown
```

- **读取从不申请 lease。** Redis 中没有的 key，包括其中是别的缓存的加载 lease 的 key，读作 `Lookup.Absent`，这个答案像值一样进入 L2，至多保留 `absent-ttl`（10 秒）。
- **Redis 故障没有答案**：[`Lookup.Unknown`](./caches.md#unknown)。`get` 抛出 `CacheReadException`；`getAll` 先完成其余的 key，再抛出带 `unknownKeys` 与 `partialResult` 的异常。要逐个 key 自行处理，用 `lookupAll`。
- **`unknownRead = UnknownReadMode.ABSENT`** 改为返回 `null`，什么也不缓存，下一次读取重新访问 Redis。只在“不存在”是安全答案的地方声明它：对撤销表而言，它意味着 Redis 宕机期间一律“未撤销”。在 spec 中、用 `@CoCache(unknownRead = CoCache.UnknownRead.ABSENT)`、在定制器中，或用 `cocache.caches.[name].unknown-read: absent` 设置；全局层都不设置它。依赖它的库[锁定](./configuration.md#locks) `UNKNOWN_READ`。
- **`read-timeout`** 限定这个 store 的每次 Redis 读取。无法退回数据源的 store 仍可以不为卡住的 Redis 等满 `command-timeout`：超时的读取算作失败，由 `unknownRead` 决定结果。
- **每个值的头部都带写入标识与载荷的 SHA-256。** 读取时重算摘要；载荷与摘要不符、或因为由其它类型写入而没有摘要的值抛出 `CacheReadException`，并原样保留。

`lookup` 先读 L2，它的答案（包括“不存在”）可能比 Redis 旧，至多旧 `absent-ttl` 或 `local-max-age`。决策需要唯一副本此刻的答案时（比如撤销检查），用 `lookupRemote`：

::: code-group

```kotlin [Kotlin]
when (val answer = revoked.lookupRemote(tokenId)) {
    is Lookup.Present -> reject(answer.value)
    is Lookup.Absent -> accept()
}
```

```java [Java]
switch (revoked.lookupRemote(tokenId)) {
    case Lookup.Present<Revocation> p -> reject(p.getValue());
    case Lookup.Absent a -> accept();
}
```

:::

- **它读一次 Redis，返回 `Lookup.Known`**：`Present` 或 `Absent`，从不是 `Unknown`，所以 `when` 或 `switch` 只需这两种情形。Redis 中没有的 key，包括其中是别的缓存的加载 lease 的 key，是 `Absent`。值的 `expiresAt` 是 Redis 中这个值的到期时间（永不过期时为 `null`）。
- **它不读也不填充 L2，不申请 lease，不与并发的读取合并**，所以每次调用都是一次往返，受 `read-timeout` 限定。
- **Redis 故障时抛出 `CacheReadException`**，与 `unknownRead` 无关；读不懂的内容（包括摘要不符）同样抛出，key 原样保留。

## 写入与删除 {#writing}

```kotlin
flags.put("dark-mode", "on")                       // 后写者胜
flags.put("banner", "on", Duration.ofHours(1))     // 显式指定寿命
flags.delete("dark-mode")                          // 同步完成；Redis 失败时抛出
```

- `put` 与 `putAll` 覆盖 Redis、销毁加载 lease 并广播，每个实例因此丢弃自己的 L2 副本。`put(key, value, ttl)` 与 `putAll(entries, ttl)` 指定寿命（收敛到 `[1 毫秒, 100 年]`）。它们不填充本实例的 L2；本地的下一次读取需要一次往返。
- `delete` 在返回之前完成，否则抛出 `CacheWriteException`。它从不进入后台重试队列：对唯一副本延迟执行的删除可能删掉失败之后写入的值。删除必须扛住重试与乱序时，使用 [`VersionedStore`](./versioned-store.md) 与 `deleteIfNewer`。
- 失败的 `put`、`putAll` 或 `delete` 无论结果如何都抛出。`CacheWriteException.outcomeUnknown` 说明它是否可能已经到达 Redis。重试 `put` 是一次新的后写者胜的写入。

## 条件写入 {#conditional-writes}

多个写入方以“读出、修改、写回”的方式更新同一个值时（比如一个包含许多记录的文档），普通的 `put` 会丢失更新：两个写入方读到同一个值，后一个 `put` 覆盖了前一个。`putIfMatch` 只在 Redis 中仍是写入方读到的那个值时写入，`getRemoteWithDigest` 从 Redis 读出这个值及其摘要：

```kotlin
fun update(key: String, change: (Document?) -> Document) {
    while (true) {
        val (document, digest) = when (val current = store.getRemoteWithDigest(key)) { // 读 Redis，从不读 L2
            is ConditionalGet.Present -> current.value to current.digest
            ConditionalGet.Absent -> null to null                                       // 还没有值
        }
        when (store.putIfMatch(key, digest, change(document))) {
            is ConditionalPut.Written -> return
            is ConditionalPut.Conflict -> continue               // 别人先写了：重新读取
        }
    }
}
```

- **摘要**是编解码输出的字节的 SHA-256（`Digest.algorithm` 为 `SHA-256`，`toString()` 输出 `SHA-256:<hex>`）。`Store` 在每次写入时计算它，保存在值的头部。`ConditionalGet.Present` 与 `ConditionalPut.Written` 都会返回它。把相等的值编码成不同字节的编解码（比如无序的 map）会得到不同的摘要。
- **`getRemoteWithDigest(key)`** 读一次 Redis，返回 `ConditionalGet.Current`：`Present(value, digest)` 或 `Absent`，从不是 `Unchanged`，所以 `when` 或 Java 21 的 `switch` 只需这两种情形。供 `putIfMatch` / `deleteIfMatch` 的“读—改—写”使用；不需要摘要、只想知道 Redis 此刻存着什么及其到期时间时，用 [`lookupRemote`](#reading)。与 `getIfChanged` 一样，它重算 SHA-256，与保存的摘要不一致时抛出。
- **`putIfMatch(key, expected, value)`** 在一个 Redis 脚本中比较并写入。`expected = null` 时只在 Redis 中没有值时写入：key 不存在、处于加载 lease 占位，或是负缓存。否则只在值的摘要等于 `expected` 时写入。冲突返回 `Conflict(current)`（Redis 中没有值时为 `null`），什么也不改：不写入、不改 TTL、不发失效消息。写入成功就是一次 `put`：同样的 TTL 规则（`ttlOf` 或策略，或 `ttl` 参数），同样使每个实例的 L2 失效，本实例的下一次读取能看到它。
- **`deleteIfMatch(key, expected)`** 只在值的摘要等于 `expected` 时删除，返回 `Deleted` 或 `Conflict(current)`（Redis 中没有值时为 `null`）。与 `delete` 一样，它在返回之前完成，从不重试。
- **`getIfChanged(key, known)`** 询问 Redis 这个值的摘要是否仍是 `known`。是则返回 `Unchanged`，不传输值。脚本只读值的头部、比较保存的摘要，所以确认一个值在 Redis 端的成本与它的大小无关，Redis 只回复两个整数。否则返回 `Present(value, digest)` 或 `Absent`。返回值时，CoCache 重算 SHA-256，与保存的摘要不一致时抛出。用它重新确认你在内存中持有的值：保存摘要，定期或收到失效时调用 `getIfChanged`。调用 `getIfChanged(key, null)` 的行为与 `getRemoteWithDigest(key)` 相同，只是返回类型仍包含 `Unchanged`。
- **四者都绕过 L2。** 它们只读写 Redis，从不填充 L2。这个 store 的 L2 可能比 `getRemoteWithDigest` 或 `getIfChanged` 返回的更旧，旧不过 `local-max-age`。
- **失败：** Redis 故障时 `getRemoteWithDigest` 与 `getIfChanged` 抛出 `CacheReadException`，与 `unknownRead` 无关，因为没有可以降级的答案。`putIfMatch` 与 `deleteIfMatch` 抛出 `CacheWriteException`。它们不是幂等的：异常的 `outcomeUnknown` 为 `true`（比如超时）时，先调用 `getRemoteWithDigest`（或 `getIfChanged`）；当前摘要等于 `Written` 本该返回的摘要，就说明写入已经生效。`outcomeUnknown = false` 表示写入没有发生。
- **ABA：** 摘要相等只证明值是你读到的那一份，不证明其间什么都没发生。结果未知的写入可能迟到执行，匹配上之后又以相同内容写入的值；迟到的 `deleteIfMatch` 会删掉它。需要严格顺序的写入方使用 [`VersionedStore`](./versioned-store.md)。
- **没有原子广播时**（`sharded` [频道模式](../operations/index.md#channel-mode)，或原子广播探测退回时），失效消息在脚本之后发布。写入在 Redis 中生效而发布失败时，调用抛出 `CacheWriteException`。重放同一个写入会返回 `Conflict(current)`，其中的摘要就是你自己的值的摘要（`deleteIfMatch` 则是当前没有值的冲突），CoCache 会再发一次失效消息，让其它实例丢弃旧副本。其它冲突不发布任何东西。
- **读不懂的内容**不会被一个方法当作空值、被另一个方法当作值。更高版本的 CoCache 写入的值、集合、没有摘要的值（派生缓存写入的）、带版本的值、墓碑或被淘汰的带版本 key，都会让四者抛出异常（`cause` 为 `ForeignFormatException`），key 原样保留。编解码无法解码的值，或载荷与摘要不符的值，让 `getRemoteWithDigest` 与 `getIfChanged` 抛出；`putIfMatch` 与 `deleteIfMatch` 在 Redis 中执行、不调用编解码，所以在格式有效但编解码无法解码的值上仍照常比较保存的摘要（对 `expected = null` 或不匹配的摘要返回 `Conflict`）。本版本读不懂的格式的内容（比如其它程序写入的值）同样让它们抛出：它永远不算“没有值”，`putIfMatch(key, null, value)` 不会覆盖它。
- **所有写入方都必须用 `putIfMatch`。** 普通的 `put` 不做检查，仍会压过并发的“读—改—写”。

[异步视图](./async.md)与[挂起视图](./coroutines.md)有同样的方法。

## 默认值与寿命 {#defaults}

`Store` 以 `DefaultPolicies.STORE` 为起点：`ttl` 永不过期，`local-max-age` 30 秒，`absent-ttl` 10 秒（见[各类型的默认策略](./caches.md#store-defaults)）。L2 的寿命比 `Cache` 的短，是因为丢失的失效无法靠重新加载纠正：剩下的上界只有 L2 自己的寿命。需要更长时在声明中写出，或用 `cocache.defaults.store.*` 为所有权威缓存设置。

寿命即语义的数据（会话、一次性验证码、幂等键）需要在声明中显式写出 `ttl`，或按调用用 `put(key, value, ttl)` 或 `ttlOf` 指定。只有声明与 `cocache.caches.[name].ttl` 能设置 `Store` 的 `ttl`；`cocache.defaults` 与 `cocache.overrides` 从不设置它，一行全局配置因此不会让所有 store 过期（见[各层能设置什么](./configuration.md#field-layers)）。

## 只读实例 {#read-only}

有的实例只读取一个 store 时，例如读取控制面发布的文档的数据面实例，在这些实例上把它声明为只读。它们的 Redis 用户因此只需要对它的 key 有读权限，由 ACL 而不是应用保证它们无法改写唯一副本（见 [Redis 用户](../operations/index.md#read-only)）。

::: code-group

```kotlin [Kotlin]
@CoCache(readOnly = true)
interface PolicySnapshotReader : Store<String, PolicySnapshot>

// 或者在 spec 中
storeSpec<String, PolicySnapshot>("policy-snapshot") {
    codec = jacksonCodec<PolicySnapshot>(mapper)
    readOnly = true
}
```

```java [Java]
@CoCache(readOnly = true)
public interface PolicySnapshotReader extends Store<String, PolicySnapshot> {}

StoreSpec.<String, PolicySnapshot>builder("policy-snapshot")
    .codec(JacksonCodec.of(mapper, PolicySnapshot.class))
    .readOnly()
    .build();
```

:::

```yaml
cocache:
  caches:
    "[policy-snapshot]":
      read-only: true      # false 让声明为只读的 store 在本实例上可写
```

- **读取照旧**：`get`、`getAll`、`lookup`、`lookupAll`、`lookupRemote`、`getRemoteWithDigest` 与 `getIfChanged`，L2、失败与往返次数都不变。Redis 上以只读脚本（`EVALSHA_RO`）发出，各一次往返。
- **照常收到失效。**其它实例的 `put` 或 `delete` 经频道到达本实例，本实例丢掉 L2 副本。
- **每个写入都在应用内拒绝**，抛出 `UnsupportedOperationException`，在触及 L2、Redis 或频道之前：同步、异步与挂起视图的 `put`、`putAll`、`delete`、`putIfMatch`、`deleteIfMatch`，以及端点的按 key `DELETE` 与 `POST`（`400`）。清空本实例的 L2（`clearLocal`）照常可用。经把 store 声明为读写的实例写入。
- **创建时检查它要用到的权限**：对 key 前缀的一次读取，然后是订阅。缺少权限时创建失败，并指明要放行什么。它不需要读写 store 创建时检查的权限（发布、原子广播探测）。
- **只有权威类型可以只读**：`Store`、[`VersionedStore`](./versioned-store.md) 与 [`SetStore`](./set-store.md)。`Cache` 与 `VersionedCache` 读取时会写 Redis（未命中时的 lease、刷新令牌、回源的值、负缓存），在它们上设置 `readOnly` 启动失败，`cocache.caches.[name].read-only` 按 [`caches-validation`](./configuration.md#validation) 处理。
- **需要 Redis 7.0 或更高版本**（Valkey 7.2 或更高），它们才有只读脚本；更早的 Redis 上创建失败并说明原因。内存后端同样支持。[自定义后端](../architecture/extending.md)实现 `readOnlyStore` 即支持；没有实现时创建失败。
- **`CacheAdmin.readOnly`** 说明本实例是否把缓存声明为只读。启动日志写作 `created as read-only Store`。

## 持久性 {#durability}

- **持久性等于 Redis 的持久性。** 在保存 store 的 Redis 上开启持久化（AOF 或 RDB）。异步复制下的故障切换可能丢失最近的写入（见[持久化与故障切换](../operations/index.md#failover)）。
- **Redis 不能驱逐这些 key。** 声明了 `Store` 时，启动时读取每个主节点的 `maxmemory-policy`：`allkeys-*` 一律让启动失败；读不到策略时同样启动失败，除非 `cocache.redis.assume-maxmemory-policy` 指明了它。在 `volatile-*` 下，`ttl` 有限的 store 可能在到期之前被驱逐，写入时自带 `ttl` 的条目（`put(key, value, ttl)`、`putIfMatch(…, ttl)`、`ttlOf`）也一样；如何处理都由 `cocache.redis.store-eviction-check` 决定（见[驱逐检查](./configuration.md#eviction-check)）。
- **读不懂的内容**（本版本读不懂的格式的内容、其它程序写入的值、更高版本的 CoCache 写入的值）抛出 `CacheReadException`，从不删除，因为删除它就是删除唯一副本。

## 运维 {#operations}

- 端点的按 key `DELETE` 会删除唯一副本，因此需要 `management.endpoint.cocache.allow-store-delete=true`；没有开启时请求返回 `403`，不做任何修改（见[失效一个 key](../operations/observability.md#invalidate-key)）。
- 在 store 的 namespace 上调用 `ExternalInvalidator.invalidate` 同样会删除唯一副本。Redis 中已是正确的值、只需要让其它实例丢弃陈旧的 L2 副本时，用 `ExternalInvalidator.broadcast`，它不修改 Redis（见[应用之外的写入方](./freshness.md#external-writers)）。在端点上，`POST /actuator/cocache/{name}/{key}` 为一个 key 做同样的事，不需要开关（见[只广播失效](../operations/observability.md#broadcast-key)）。
- 同一个 namespace 的所有声明必须是同一类型。`Cache` 或 `VersionedCache` 读到 `Store` 写入的值时计入 `cocache.type.mismatch`，并记录一次日志。

## 视图 {#views}

`async()` 返回 `AsyncStore`，`suspending()` 返回 `SuspendingStore`。`Store` 不能放在 Spring Cache 或 `TransactionalInvalidator` 后面：它没有 `invalidate`，指名它的缓存操作会让启动失败。
