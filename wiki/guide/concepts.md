---
title: How It Works
description: The mental model behind CoCache — the two levels, the read path, negative caching, refresh-ahead, the write path, how stale data can get, and what happens when Redis fails.
---

# How It Works

This page explains what CoCache does with your reads and writes, at the level you need to use it well. The protocol itself, and the argument that it is correct, are in [Architecture › Consistency](/architecture/consistency).

## Two levels {#levels}

| Level | Where | Holds | Lifetime |
|-------|-------|-------|----------|
| **L2** | Caffeine, inside each instance | A bounded copy of recently read keys (10 000 by default) | The Redis value's remaining TTL, capped at `localMaxAge` (5 min; 30 s for the authoritative types) |
| **L1** | Redis, shared by all instances | The cached value, a negative entry, or a short lease while someone loads | `ttl` ± jitter (1 h ± 1 min) for values, `absentTtl` (1 min) for negative entries; the authoritative types never expire by default |
| **Source** | Your `CacheLoader` | The truth | — |

L2 is what makes reads fast. L1 is what makes instances agree, and what keeps the database from seeing one load per instance.

What L1 holds depends on the cache's [type](./caches.md#types). For a `Cache` or a `VersionedCache` it is a derived copy: losing it costs a reload from the source. For a `Store`, a `VersionedStore` or a `SetStore` it is the only copy: there is no loader, reads never take a lease, and a key Redis doesn't have is simply absent. The read path below is the derived one; the authoritative types skip the lease and the loader.

## The read path {#read-path}

```mermaid
flowchart TD
    G["get(key)"] --> L2{"L2 copy<br>not expired?"}
    L2 -- yes --> R["return it"]
    L2 -- no --> SF["join the in-flight load for this key,<br>or lead a new one"]
    SF --> L1{"Redis"}
    L1 -- value or negative entry --> F2["fill L2, return"]
    L1 -- "absent: lease granted" --> LD["CacheLoader.load(key)"]
    L1 -- "another instance holds the lease" --> W["wait up to lease-wait,<br>then read again"]
    W --> L1
    LD --> F1["write to Redis with the lease,<br>fill L2, return"]
```

1. **L2 hit.** A Caffeine lookup and an expiry check. No I/O, no locks, and no counters unless you turn on the [L2 hit counter](/operations/observability#metrics-reads).
2. **L2 miss.** Concurrent callers on this instance share one load (`SingleFlight`). The leader reads Redis.
3. **L1 hit.** The value (or negative entry) goes into L2 and is returned.
4. **L1 miss.** The same Redis script that found the key absent gives this instance a **lease**. The leader calls your loader on the calling thread, so transactions, security context, and MDC are available. The result is written to Redis only if the lease is still intact.
5. **Leased elsewhere.** Another instance is loading this key. This one polls for up to `lease-wait` (200 ms) and usually picks up the value. If the wait times out, it loads by itself but doesn't write Redis, and keeps the result in L2 for only `degradedLocalMaxAge` (10 s).

The result: for each key, the database sees **one load per cluster**, as long as the load finishes within `lease-wait`.

`getAll(keys)` follows the same path in bulk: L2 for each key, then one batched Redis read, then one `loadAll` call for the keys still missing, then one batched write. It doesn't wait for leases held by other instances; those keys load directly.

### Negative caching {#negative-caching}

When the loader returns `null` (or `loadAll` leaves a key out), CoCache stores a **negative entry** in Redis for `absentTtl`. Reads for that key then return `null` without calling the loader, which protects the database from repeated lookups of keys that don't exist. Use `lookup(key)` when you need to tell a confirmed absence (`Lookup.Absent`) from a value (`Lookup.Present`) and from a read that had no answer because Redis failed (`Lookup.Unknown`, see [reading](./caches.md#unknown)). Its `expiresAt` is the expiry of the copy that answered: on an L2 hit that is the L2 copy, capped at `localMaxAge` (`degradedLocalMaxAge` for a copy that wasn't written to Redis), so it can be earlier than the Redis TTL. Precision is the cache clock's tick (100 ms by default). To see the Redis TTL of a key, use the [actuator endpoint](/operations/observability#inspect-key) or `CacheAdmin.inspect`.

A key that is merely absent from Redis is a miss, never a negative entry. A cache without a source therefore never writes negative entries to Redis. For an externally sourced `Cache` the miss is *unfilled*: a read without a loader returns `null`, only the local instance remembers that answer (for at most `absentTtl`), and a call with its own loader loads anyway. For a `Store` the miss is the answer: the key is absent.

### Refresh-ahead {#refresh-ahead}

With `refreshWindow` set, a read that finds a value close to its Redis expiry returns the value immediately and schedules a background reload. Only the instance that wins a refresh token in Redis calls the loader, so the cluster reloads each key once. The others re-read the refreshed value from Redis. Expired values are never served; refresh-ahead only removes the latency spike when a hot key expires. See [tuning](./freshness.md#refresh-ahead).

## The write path {#write-path}

You change data in two steps: **write the source of truth, then invalidate**.

```mermaid
sequenceDiagram
    autonumber
    participant A as Instance A
    participant R as Redis
    participant B as Instance B
    A->>A: write the database and commit
    A->>A: drop the local L2 copy
    A->>R: delete the key and publish (one script)
    R-->>B: invalidation message
    B->>B: drop its L2 copy
    Note over A,B: the next read on any instance reloads from the source
```

- **`invalidate(key)`** deletes the key from both levels everywhere. It also destroys any lease, so a load that started before the invalidation can't write its stale result back. This is the operation to use after a write.
- **`put(key, value)`** overwrites the Redis value and broadcasts the same invalidation. Use it only when the writer has the final value in hand. `put` deliberately **doesn't fill the local L2**: only reads fill L2, from Redis, which keeps L2 in the same order as Redis when two writes race. The next local read costs one Redis round trip.

Either way, the next read **on the same instance** sees the change (read-your-writes). Other instances see it as soon as the message arrives.

By default the delete and the publish run in one Lua script, so there is no window where Redis has changed and peers weren't told. With `channel-mode: sharded`, the publish follows the script as a separate command.

## How stale can data get? {#staleness}

| Situation | Staleness bound |
|-----------|-----------------|
| A load racing an invalidation (any instance) | None: the stale result is discarded |
| Another instance, message delivered | The Pub/Sub delivery delay (milliseconds) |
| Another instance, message lost | `localMaxAge` (5 min), or sooner when the heartbeat (5 s) detects the broken connection and clears L2 |
| A write that bypasses CoCache without invalidating | `ttl` (1 h). Never, with `ttl` forever |
| A new row after a lookup cached its absence, with no invalidation | `absentTtl` (1 min) |
| A load that couldn't be written to Redis (Redis down, lease-wait timeout) | `degradedLocalMaxAge` (10 s) |
| An invalidation that failed on Redis and exhausted its retries | The Redis value's remaining TTL |

`ttl` is a safety net, not the mechanism: races inside the protocol are prevented by the lease, not healed by expiry. That is why `ttl` forever is safe when every writer invalidates.

## When Redis fails {#failures}

| What fails | Default behavior | Opt-in alternative |
|------------|------------------|--------------------|
| Reading Redis | A read with a source loads from it and keeps the result in L2 for `degradedLocalMaxAge`, without writing Redis. Your callers keep working; the database takes the load. A read without a source (a `Store`, a `VersionedStore`, a `SetStore`, or an externally sourced `Cache` read without a loader) has no answer: the result is `Lookup.Unknown`, `get` throws `CacheReadException`, and nothing is cached. | `read-failure: throw` makes reads with a source `Unknown` too. `unknownRead = ABSENT` on the spec makes sourceless `get`, `getAll`, `lookup` and `lookupAll` return `null` (`Absent`) instead (not on `SetStore`, `getVersioned`, or direct remote reads). |
| `Cache.invalidate` | Local effects happen first. The Redis delete goes to a bounded background retry queue and the call **doesn't throw** (it usually runs after a commit, where throwing can't help, and deleting a derived copy is always safe). Until it succeeds, misses for that key on this instance skip Redis. | `invalidate-failure: throw` throws `CacheWriteException` instead |
| `Store.delete` | Throws `CacheWriteException` and is never retried: Redis holds the only copy, and a delayed delete would remove a newer value. | — |
| `Cache.put`, `putAll` | When the outcome is unknown (a timeout), CoCache queues an invalidation of those keys, as for a failed `invalidate`, and the call doesn't throw. When the write certainly didn't happen (rejected before it was sent), it throws `CacheWriteException`. | `invalidate-failure: throw` throws on every failure |
| Writes to the other types | Throw `CacheWriteException`. Its `outcomeUnknown` says whether the write may have happened (a timeout) or certainly didn't (rejected before it was sent). Nothing is retried in the background. | — |
| The Pub/Sub connection | The heartbeat detects it within seconds. On reconnect every instance clears its L2, and local copies are capped at `localMaxAge` regardless. The health indicator reports `DOWN` meanwhile. | — |
| Your loader | The exception reaches the caller and every caller waiting on the same load. Nothing is cached. | — |

While Redis is down, every miss reaches the database. Protect it with `load-max-concurrent`: a load beyond the limit waits up to `load-acquire-timeout` (default 1 s) for a slot, then fails with `SourceLoadRejectedException` instead of piling up. [Keeping Data Fresh](./freshness.md#redis-down) covers write failures in detail, and [Troubleshooting](/operations/troubleshooting) covers diagnosis.

## Further reading {#further-reading}

- [Architecture › Consistency](/architecture/consistency): the fences and why they are sufficient.
- [Declaring Caches](./caches.md): turning this model into code.
- [Keeping Data Fresh](./freshness.md): writes, TTL choices, and external writers.
