---
title: Deployment
description: Running CoCache in production — Redis versions and topologies, maxmemory-policy, TLS, channel modes, sizing L2 and Redis, rolling deploys, key layout when apps share a Redis, and the ACL permissions CoCache needs.
---

# Deployment

This page covers what to decide before CoCache goes to production. [Observability](./observability.md) covers what to watch afterwards, and [Troubleshooting](./troubleshooting.md) covers what to do when something looks wrong.

## What runs where {#topology}

Every application instance holds its own bounded L2 (Caffeine) for each cache. All instances share one Redis, which holds L1 and carries the invalidation messages. Per instance, CoCache opens:

| Connection or thread | Purpose |
|----------------------|---------|
| 1 command connection | Every cache operation, as one Lua script per call (`EVALSHA`), multiplexed. In Redis Cluster, Lettuce adds a connection per master it routes to. Each is pinged every `heartbeat`, and reconnected after `command-heartbeat-failures` failed pings in a row. |
| 1 subscription connection | Invalidation messages for every cache namespace on this instance. Pinged every `heartbeat`. |
| `cocache-redis-heartbeat` thread | Heartbeat and resubscription |
| `cocache-redis-command-heartbeat` thread | Heartbeat of the command connections |
| `cocache-clock` thread | Updates the cached clock every 100 ms. Absent when a `CacheClock` bean is set. |
| `cocache-refresh-N` threads | Refresh-ahead, at most 4, only when a cache uses `refresh-window`. Absent when `cocache.refresh-executor` is set. |
| `cocache-retry-1` thread | Background retries of invalidations that failed on Redis |
| `cocache-worker-N` virtual threads | The default executor of the async and suspending views, one per task. None when `cocache.executor` names an executor. |
| `cocache-observe-N` virtual threads | One per observed async or suspending load, only when a `LoadObserver` is set ([tracing](./observability.md#tracing)) |

CoCache builds its own Lettuce client from `spring.data.redis.*`. It doesn't share your application's Redis connection factory, so its client options never change yours. Its connections only talk to masters, even if your application reads from replicas.

**Redis must be reachable at startup.** The backend connects and runs its probes when it's created, and the application context fails to start if it can't: CoCache doesn't start with caches that can't reach their only shared copy and find out later. After startup it reconnects on its own ([Redis down](./troubleshooting.md#redis-down)). So when an orchestrator starts Redis and the application together, such as one `kubectl apply` of every manifest, an instance that starts before Redis's address resolves or its port listens exits once, and the restart succeeds. To avoid that restart, start the application after Redis is ready: an init container that waits for the Redis port, `depends_on` with `condition: service_healthy` in Docker Compose, or a separate deploy step.

## Redis requirements {#redis}

| Item | Requirement |
|------|-------------|
| Version | **Redis 7.0 or later.** `sharded` mode uses `SPUBLISH`, and the [ACL](#acl) below is written for Redis 7, which checks the commands and keys a script uses against the caller's permissions. Valkey 7.2+ implements the same commands. CI runs the Redis backend and starter tests on standalone Valkey 9. |
| Client | Lettuce, which the starter brings. Jedis is not supported, and adding Lettuce doesn't affect a Jedis-based application client. |
| Scripting | `EVAL` / `EVALSHA` must be allowed. The scripts carry no shebang flags. A [read-only](#read-only) store sends its reads as `EVALSHA_RO` / `EVAL_RO` instead (Redis 7.0+, Valkey 7.2+). |
| Pub/Sub | `SUBSCRIBE` / `PUBLISH`, or `SSUBSCRIBE` / `SPUBLISH` in `sharded` mode |

### Topologies {#topologies}

The starter picks the topology from Spring Boot's Redis connection details, in this order:

| `spring.data.redis.*` | CoCache connects as | Notes |
|-----------------------|---------------------|-------|
| `cluster.nodes` | Redis Cluster | Adaptive topology refresh. Scripts are routed by key, so there are no `CROSSSLOT` errors. Atomicity holds per slot. |
| `sentinel.master` + `sentinel.nodes` | Sentinel | Follows the current master. Sentinel nodes use `sentinel.username` / `sentinel.password`, data nodes use `username` / `password`. |
| `host` / `port` / `url` | Standalone | `database` is honored for keys. Pub/Sub ignores databases, see [Key layout](#key-layout). |
| `masterreplica.nodes` | **Startup fails** | Static master-replica is not supported: the read script writes leases and refresh tokens, so it must run on a master. Use Sentinel or Cluster, or declare your own `CoherenceBackend` bean. |

Without the starter, build the backend yourself with `RedisBackend.standalone(uri, options)` (standalone or Sentinel URI), `RedisBackend.cluster(uris, options)`, or `RedisBackend.of(client, options)` for a client you own. With `of`, set the client's `disconnectedBehavior` to `REJECT_COMMANDS`, otherwise CoCache logs a warning: Lettuce's default buffers commands while disconnected, so during an outage every command waits the full `command-timeout` instead of failing at once. A buffered write that times out is dropped, not replayed after the reconnect.

### Persistence and failover {#failover}

For a `Cache` or a `VersionedCache`, Redis is a cache: losing data means misses. Asynchronous replication can lose a recent invalidation in a failover, and the old value can come back into L1. It lasts at most until that value's `ttl` expires. If that matters for a cache, keep `ttl` short, or invalidate the affected caches after a failover.

A [`Store`, `VersionedStore` or `SetStore`](../guide/store.md) is different: Redis holds its only copy, so its durability is Redis's durability. Enable persistence (AOF or RDB) on any Redis that holds their data.

## `maxmemory-policy` {#maxmemory-policy}

| Your caches | Allowed policies | Why |
|-------------|------------------|-----|
| Only `Cache` and `VersionedCache` | Any. `allkeys-lru` or `allkeys-lfu` turn Redis into a bounded cache. | An evicted value or negative entry is a miss. An evicted lease means the loader's fill is rejected, and the value stays in that instance's L2 for `degraded-local-max-age`. Nothing goes stale. |
| Any `Store`, `VersionedStore` or `SetStore` | `noeviction`, or a `volatile-*` policy | Redis holds their only copy, so `allkeys-*` would silently lose data. Their values have no expiry by default, so `volatile-*` never evicts them. One given a finite `ttl`, by its policy, its `ttlOf` or a write's own `ttl`, can still be evicted under `volatile-*`, and so can a `VersionedStore` tombstone, which always expires after `tombstoneTtl`: once it is gone, an older version is accepted again. |

At startup, if any `Store`, `VersionedStore` or `SetStore` is declared (created or still lazy), CoCache reads every primary's policy from `INFO memory`. It doesn't need `CONFIG`, which managed services often block. `allkeys-*` on any primary stops startup, whatever `cocache.redis.store-eviction-check` says. If the Redis user can't run `INFO`, the check uses `cocache.redis.assume-maxmemory-policy`; without that setting, startup stops too, rather than skipping the check silently. Under `volatile-*`, an authoritative cache with a finite `ttl`, or one that has written entries with their own ttl, is the only case `store-eviction-check` decides: `warn` (default) logs it, `fail` stops startup, `off` accepts it. An authoritative cache created after startup is checked when it is created, and `cocache.redis.store-eviction-check-interval` re-reads the policy periodically, so a policy changed later is reported too. See [the eviction check](../guide/configuration.md#eviction-check).

When Redis reaches `maxmemory` under `noeviction`:

- Invalidations keep working. Deletes don't need memory, and the scripts carry no flags that would make Redis reject them.
- Reads stop taking leases. Every miss loads from the source, nothing is written to L1, and the result stays in L2 for `degraded-local-max-age`. `cocache.degraded.fills` rises, and cross-instance coalescing stops.
- Writes that allocate memory, such as adding members to an existing set, can fail with an OOM error, which reaches the caller as `CacheWriteException`.
- A write never half-applies. Redis rejects a script at its first memory-allocating command only if the script hasn't written anything yet, so a rejected write changes nothing. A script whose first write is a delete (a `put` replaces the old value this way) runs to the end, even if that takes Redis past `maxmemory`.

## TLS {#tls}

TLS is configured with the standard Spring Boot properties. CoCache applies it to every node it connects to, including Sentinel and Cluster nodes.

| Configuration | Effect |
|---------------|--------|
| `spring.data.redis.ssl.enabled: true` | TLS with the JDK's default trust store |
| `spring.data.redis.ssl.bundle: my-bundle` | TLS with a Spring Boot SSL bundle (`spring.ssl.bundle.*`): key store, trust store, enabled protocols, and cipher suites |
| `spring.data.redis.url: rediss://…` | TLS even without `ssl.enabled`, with the default trust store |

Without the starter, pass a Lettuce `SslOptions` in `RedisBackendOptions(sslOptions = …)` and enable SSL on the `RedisURI`.

## Channel mode {#channel-mode}

`cocache.redis.channel-mode` chooses how invalidations travel. **Every instance that shares a cache must use the same mode.** The two modes don't hear each other.

| | `pubsub` (default) | `sharded` |
|-|--------------------|-----------|
| Commands | `SUBSCRIBE` / `PUBLISH` | `SSUBSCRIBE` / `SPUBLISH` |
| Broadcast | Inside the write script, atomic with the L1 change | Right after the write script succeeds |
| Redis Cluster | Every message crosses the cluster bus to every node | A message stays in the shard that owns the channel's slot |
| Use when | Standalone, Sentinel, small or medium clusters | Large clusters where Pub/Sub fan-out on the cluster bus costs too much |

In `pubsub` mode, the backend checks, when it creates its first read-write store (normally at startup), whether a script may publish to a channel in another slot. A backend that only creates [read-only](#read-only) stores never runs this check. Some managed services, such as ElastiCache Serverless, run `PUBLISH` as `SPUBLISH` and reject that. An ACL that denies the probe channel has the same effect. The backend then publishes after each write instead, and logs `Atomic broadcast is not supported by this Redis deployment - publish after writes instead.` The [health indicator](./observability.md#health) shows `atomicBroadcast: false`. Only these definite errors cause the fallback. A timeout during the probe fails the creation of that store instead of downgrading for good, and the next creation runs the probe again.

::: warning Without atomic broadcast
In `sharded` mode, or after the probe fell back, the publish is a separate command that runs after the write script. So:

- A crash between the write and the publish loses that message.
- A publish that fails after the write succeeded reaches the caller as a failed write. A `put` on a `Store` or `VersionedStore`, or a `Cache.put` with `invalidate-failure: throw`, throws `CacheWriteException` although Redis already holds the new value. Under the default `retry`, a `Cache.put` whose publish failed is compensated instead: the key is invalidated in the background and reloads from the source. `Cache.invalidate` follows `invalidate-failure`, and a retried invalidation publishes again; the authoritative types' deletes throw. Retrying the `put` is safe and publishes again.

In both cases L1 is already correct, and instances that missed the message keep their L2 copy for up to `local-max-age`. The order of a write is in [Consistency](../architecture/consistency.md#writer-order).
:::

## Sizing {#sizing}

### L2 (heap) {#sizing-l2}

Each cache has its own L2 per instance, bounded by `local-maximum-size` (default 10,000 entries; `@CaffeineCache(maximumSize)` on an interface). Heap use is roughly entries × (decoded value + key string + about 100 bytes of entry overhead), summed over every cache. Watch `cocache.local.size`. Size L2 for the hot set, not the whole key space: an L2 miss costs one Redis round trip, not a load.

The L2 hit counter `cocache.hits{level=l2}` is off by default because it slows down the hottest path. To judge L2, compare your request rate with `cocache.misses`, or turn the counter on with [`cocache.metrics.local-hits`](../guide/configuration.md#properties).

### Redis memory {#sizing-redis}

| Entry | Stored as | Size |
|-------|-----------|------|
| Value | String | key + **36-byte header** + codec bytes. A `Store` value adds a 28-byte writer id and a 32-byte digest (60 bytes), a `VersionedStore` value the writer id and an 8-byte version (36 bytes), and a `VersionedCache` value the 8-byte version ([wire format](../architecture/index.md#wire-format)). |
| Negative entry | String | key + 36-byte header, for `absent-ttl`. A versioned tombstone adds the 8-byte version. |
| Evicted versioned key | String | key + 44 bytes (header and version), for the tombstone lifetime |
| Lease | String | key + 36-byte header, while a load runs (at most `lease-ttl`) |
| Set (`SetStore`) | Hash | key + a `!f` field + one `+{member}` field per member |

Add Redis's own per-key overhead. Measure a typical key with `redis-cli MEMORY USAGE cocache:UserCache:42`. Every value has an expiry (`ttl`, plus or minus `ttl-jitter`) unless the cache uses `ttl: forever`, as a `Store`, `VersionedStore` or `SetStore` does by default.

### Redis traffic {#sizing-traffic}

- **Reads.** An L1 hit is one `EVALSHA` (`PTTL` + `GET`). A miss also writes a lease, and refresh-ahead writes a token, so reads cause some replication and AOF traffic.
- **Writes.** `put` and `invalidate` are one script each and publish one message. `invalidateAll` runs one script per `invalidate-batch-size` keys (default 512), and per slot in Redis Cluster.
- **Pub/Sub.** Every instance subscribed to a namespace receives every message for it. A message is about 18 bytes plus each storage key. In `pubsub` mode on Redis Cluster, every node relays every message.
- **Head-of-line blocking.** All of an instance's commands share one connection. Very large values delay everything queued behind them. Keep values small, or put large blobs elsewhere.

## Rolling deploys {#rolling-deploys}

The wire format (key layout, value header and its segments, set fields, message frame, channel names) is frozen within a major version, so instances of one major version can run side by side. A major upgrade is not rolling: stop every instance of the old major version before you start the new one ([upgrading from 6.x](../guide/upgrade.md)). Values in a format this version can't read are reloaded by reads with a source and fail reads without one. A later must-understand change ships in two phases: first a release that reads it but doesn't write it, then, once every instance runs it, a release that writes it. While instances disagree, a value an instance can't read in full is loaded from the source without overwriting it (`cocache.unknown.formats`).

Each new instance starts with an empty L2 and fills it from L1, so a deploy shows a burst of `cocache.misses` and `cocache.hits{level=l1}`, not of loads.

Some configuration changes are not safe to roll out one instance at a time:

| Change | Rolling-safe? | What happens while old and new instances run |
|--------|---------------|-----------------------------------------------|
| Policy fields (`ttl`, `local-max-age`, `lease-*`, `load-*`, failure modes, …) | Yes | Each instance applies its own policy |
| `channel-mode` | L1 yes, L2 no | Instances in different modes don't hear each other. L1 stays correct, but peers' L2 copies can be stale for up to `local-max-age`. Lower `local-max-age` for the switch, or switch every instance at once. |
| `key-prefix`, `namespace`, or the cache name when the namespace defaults to it | **No** | Old and new instances use different keys and ignore each other's invalidations, so a write on one side leaves the other side stale until `ttl`. Switch every instance at once. A changed prefix or namespace also changes the channel. |
| A codec's byte format | Works, but costly | Each side sees the other's values as corrupt, reclaims them, and reloads (`cocache.reclaims`). Prefer a new namespace, or a `decode` that accepts both formats. |

Keys under an old prefix or namespace expire with their `ttl`. Delete them earlier with `redis-cli --scan --pattern 'old-prefix:*' | xargs redis-cli unlink` (run per master in a cluster).

## Key layout and sharing a Redis {#key-layout}

| What | Format | Example |
|------|--------|---------|
| Storage key | `{keyPrefix}{namespace}:{encodedKey}` | `cocache:UserCache:42` |
| Channel | `{keyPrefix}inv:{namespace}` | `cocache:inv:UserCache` |

`keyPrefix` defaults to `cocache:` and may be empty, `namespace` defaults to the cache name, and `encodedKey` is the key's `toString()` or its `keyExpression` result. CoCache's internal keys live under `{keyPrefix}!`, which no namespace can produce; only the atomic-broadcast probe uses a fixed key, `cocache:!probe:{a}`, whatever the prefix. See [storage keys](../guide/caches.md#storage-keys). Instances of different major versions don't share keys: see [rolling deploys](#rolling-deploys).

Several applications can share one Redis:

- **Give each application its own key prefix**, for example `cocache.key-prefix: "${spring.application.name}:"` (quoted in YAML, because a plain value can't end with `:`). Without that, two applications with a cache of the same name read and overwrite each other's values. A cache that you deliberately share between applications needs the same prefix, namespace, codec, and channel mode everywhere.
- **The channel carries the prefix.** Applications with different prefixes never receive each other's messages, even when their namespaces coincide. Redis Pub/Sub ignores the database number, though: applications on different databases with identical prefixes and namespaces share a channel, and messages from the other application evict L2 copies needlessly. Use distinct prefixes.

## Security {#security}

### Redis ACL {#acl}

CoCache needs these permissions on its Redis user:

| Area | Needed |
|------|--------|
| Keys | Read and write on your key prefixes (`~cocache:*` by default). In `pubsub` mode also the probe key `cocache:!probe:{a}`, which `~cocache:*` already covers. |
| Channels | `&{keyPrefix}inv:*` for each prefix (`&cocache:inv:*` by default). In `pubsub` mode also `&cocache:!probe:*`, or the backend falls back to non-atomic broadcast. |
| Commands, direct | `EVALSHA`, `EVAL` (fallback after `NOSCRIPT`), `PING` (heartbeat), `PUBLISH`, `SUBSCRIBE`, `UNSUBSCRIBE`, or in `sharded` mode `SPUBLISH`, `SSUBSCRIBE`, `SUNSUBSCRIBE`, plus the connection commands (`HELLO`, `AUTH`, `CLIENT`, `SELECT`). `INFO` for the [startup eviction check](#maxmemory-policy) when you use a `Store`, `VersionedStore` or `SetStore`. |
| Commands, inside scripts | Redis 7 checks these against the caller's ACL too: `PUBLISH` (in `pubsub` mode), `GET`, `GETRANGE`, `STRLEN`, `SET`, `DEL`, `PTTL`, `TYPE`, `HKEYS`, `HMGET`, `HSET`, `HDEL`, `HLEN`, `PEXPIRE`, `PERSIST`, `SETRANGE`, `TIME` |

A starting point, checked against Redis 7.4 by running every CoCache script as this user:

```
ACL SETUSER cocache on >change-me ~cocache:* &cocache:inv:* &cocache:!probe:* +@connection +evalsha +eval +publish +subscribe +unsubscribe +spublish +ssubscribe +sunsubscribe +info +get +getrange +strlen +set +del +pttl +type +hkeys +hmget +hset +hdel +hlen +pexpire +persist +setrange +time
```

The scripts read a set's format fields with `HMGET`, read only the start of the header with `GETRANGE` when they write back or release a token, read only the header with `GETRANGE` and `STRLEN` for conditional and versioned reads and writes, and use `HKEYS` for set reads and conditional reclaim (`HGETALL` is no longer used). A user that lacks a command the scripts call fails reads, fills and conditional calls with an ACL error, worded differently across Redis versions.

Creating a cache publishes one empty frame to the cache's channel, the way its writes will. If the ACL denies that channel, creation fails with an `IllegalStateException` that names the pattern to allow, for example `[&cocache:inv:*]`. Otherwise every later write would change Redis and then fail at its broadcast, and other instances would stay stale until `local-max-age`.

With a custom `key-prefix`, replace `~cocache:*` with your prefixes and `&cocache:inv:*` with `&{keyPrefix}inv:*`. In `pubsub` mode, keep `~cocache:!probe:*` and `&cocache:!probe:*` for the atomic-broadcast probe, which doesn't use the prefix. An empty prefix leaves keys and channels without a common prefix: list each namespace instead (`~{namespace}:*` and `&inv:{namespace}`), plus `~!*` for internal keys. A creation the ACL denies then names its own channel, for example `[&inv:user]`. On Redis Cluster, also allow the commands Lettuce uses for topology discovery (`+cluster|nodes`, `+info`). Set the user on every node: ACLs aren't replicated.

Denying `PING` is a common mistake. The heartbeat then fails every period, each failure clears every L2, and the health indicator stays `DOWN`.

### Read-only instances {#read-only}

An instance that only reads a `Store`, `VersionedStore` or `SetStore` can declare it [read-only](../guide/store.md#read-only) and then needs only read permission on its keys. Its Redis user can't overwrite the values it reads, and an ACL enforces that, not the application. Every write on a read-only cache fails in the application before anything is sent.

What a read-only cache sends to Redis:

| When | Command | Sent as | Inside the script |
|------|---------|---------|-------------------|
| `get`, `getAll`, `lookup`, `lookupAll`, `lookupRemote`, `getVersioned`, a set's read, the endpoint's inspect | the read script, with no lease and no refresh token | `EVALSHA_RO`, then `EVAL_RO` after `NOSCRIPT` | `PTTL`, `GET`; for a set also `HKEYS`, `HMGET` |
| `getIfChanged`, `getRemoteWithDigest` | the conditional read script | `EVALSHA_RO`, then `EVAL_RO` after `NOSCRIPT` | `TYPE`, `GETRANGE`, `STRLEN`, `GET`; `HMGET` on a set |
| Creating the cache | a read probe on the key prefix, instead of the publish probe | `EVALSHA_RO`, then `EVAL_RO` | every command above, to check each one |
| Creating and closing the cache | `SUBSCRIBE` / `UNSUBSCRIBE` (`SSUBSCRIBE` / `SUNSUBSCRIBE` in `sharded` mode, again when a slot's primary changes on Redis Cluster) to `{keyPrefix}inv:{namespace}` | plain | — |
| Every `heartbeat` | `PING` on the subscription connection and on the command connections | plain | — |
| Connecting and every reconnect | Lettuce's handshake: `HELLO` (or `AUTH`, and `CLIENT SETNAME` on RESP2), `CLIENT SETINFO`, `SELECT` when the database isn't 0; then the subscriptions again. CoCache sends nothing else on a reconnect: the resubscription's acknowledgement clears L2 locally. Channels whose resubscription was refused are subscribed again one by one by the following heartbeats | plain | — |
| Startup, with the starter | `INFO memory` for the [eviction check](#maxmemory-policy) | plain | — |

`EVAL_RO` caches the script like `EVAL`, so a lost script cache (failover, restart) needs no `SCRIPT` permission. A read-only cache never sends `EVALSHA`, `EVAL`, `PUBLISH`, a write command or the atomic-broadcast probe.

A user for instances that only read, checked by `ReadOnlyAclTest` in `cocache-redis` against Redis 7.4 (`pubsub` mode, default prefix):

```
ACL SETUSER cocache-reader on >change-me resetkeys resetchannels -@all %R~cocache:* &cocache:inv:* +evalsha_ro +eval_ro +pttl +type +get +getrange +strlen +hkeys +hmget +subscribe +unsubscribe +ping +info +client|setname +client|setinfo
```

- Narrow the patterns to the namespaces the instance reads: `%R~{keyPrefix}{namespace}:*` and `&{keyPrefix}inv:{namespace}` for each.
- In `sharded` mode, replace `+subscribe +unsubscribe` with `+ssubscribe +sunsubscribe`. On Redis Cluster, add `+cluster|nodes +cluster|myid` (Lettuce's topology discovery and cluster Pub/Sub) and set the user on every node; `ReadOnlyAclTest` runs both lines that way on CI's cluster.
- `+info` is for the starter's eviction check and Lettuce's topology refresh on Redis Cluster. `+client|setname` is needed only when the connection uses RESP2; on RESP3, Lettuce names the client in `HELLO`. `AUTH` and `HELLO` need no permission.
- A missing permission fails the cache's creation and names what to allow: a key pattern (`[%R~cocache:user:*]`), a command (`[+hkeys]`), or the channel pattern for `SUBSCRIBE` (`[&cocache:inv:*]`). On Redis before 7.0 it fails with `read-only caches need Redis 7.0 or later`.
- With this user, declaring a cache read-write fails as before: the publish probe is refused (`Redis denied publishing to the invalidation channel…`).

When one process holds both kinds, for example an application that reads its documents read-only and writes its own reports, its user keeps `%R~` on the read-only prefix and `~` on the read-write one, and still needs everything the read-write caches and the publish probe need. `ReadOnlyAclTest` runs this line too:

```
ACL SETUSER app on >change-me resetkeys resetchannels -@all %R~app:docs:* ~app:reports:* ~cocache:!probe:* &app:inv:* &cocache:!probe:* +evalsha +eval +evalsha_ro +eval_ro +publish +subscribe +unsubscribe +ping +info +client|setname +client|setinfo +get +getrange +strlen +set +del +pttl +type +hgetall +hkeys +hmget +hset +hdel +hlen +pexpire +persist +setrange +time
```

Redis channel permissions don't tell publishing from subscribing, so this user can still publish to `&app:inv:*`. A published frame only makes instances drop local copies and read Redis again; it can't change a value.

Read-only doesn't change where reads go. CoCache's connections talk only to primaries, and the read-only scripts are routed the same way, by the key's slot to its primary. Lettuce could send `EVALSHA_RO` to a replica, but only on a connection configured with a `ReadFrom`, and CoCache never sets one. A replica's answer could be a stale value presented as current.

### The actuator endpoint {#endpoint-security}

`GET /actuator/cocache/{name}/{key}` shows cached values, and `DELETE` invalidates them cluster-wide. Expose the endpoint only on the management port or behind authentication, like other actuator endpoints that read your data. To allow inspection but no deletes, set `management.endpoint.cocache.access: read-only`. Deletes that remove an only copy need a second switch, off by default: `management.endpoint.cocache.allow-store-delete` for a `Store` or `SetStore` key, and `management.endpoint.cocache.allow-purge` for a purge, which drops a versioned key's version. See [the endpoint](./observability.md#invalidate-key).
