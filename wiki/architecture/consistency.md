---
title: Consistency
description: CoCache's consistency model — L1 leases and refresh tokens, L2 invalidation stamps, single-flight ordering, the writer order, the invalidation channel, failure handling, and exact staleness bounds, with the interleavings that matter.
---

# Consistency

This page states what CoCache guarantees and why. It is rigorous enough to check against the code, and every claim maps to [`docs/architecture.md`](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/architecture.md), the normative specification.

## The one interleaving {#the-problem}

Every correctness problem in a cache is the same race: **a copy that started before an invalidation lands after it.**

1. Reader A misses and starts loading. It reads the old row.
2. Writer B commits a new row and invalidates the key.
3. A finishes and writes the old row into the cache, after B's invalidation.

Nothing will remove that copy until it expires. CoCache has two copies that can go stale this way, L1 in Redis and L2 in each instance, and it closes the race at both with one rule.

## The fence rule {#fences}

> **A fill must hold a token taken before its read. An invalidation destroys the token, before and after it changes the level below.**

| Level | Token | Filler | Invalidator |
|-------|-------|--------|-------------|
| L1 (Redis) | A **lease**, taken atomically by the read script on a miss, or a **refresh token**, taken atomically when a value enters its refresh window | The fill script writes only if the key still holds that exact token | `DEL`, an overwrite, or a set update replaces the key, and with it the token |
| L2 (one per instance) | An **invalidation stamp**: a counter per key stripe (4,096 stripes) | Take the stamp, read L1, check the stamp, write L2, check again, undo on mismatch | Bump the stamp and evict L2, change L1, then bump and evict again |

Tokens are built by the client from the runtime's `NodeId` and a sequence number, so they are unique across the cluster and never reissued. A destroyed token can't match again, so there is no ABA problem. Stamp stripes can collide: two keys share a counter, and a fill is occasionally discarded for nothing. That costs a reload, never correctness.

## L1: leases {#l1-fence}

Every key in L1 moves through these states. Each transition is one Lua script, so it is atomic, and each one sets the expiry explicitly, so a lease's or a negative entry's lifetime never leaks onto a value.

```mermaid
stateDiagram-v2
    [*] --> Absent
    Absent --> Leased: read miss, lease granted
    Leased --> Value: fill with matching lease
    Leased --> Absent: release, lease expiry, invalidate
    Value --> Refreshing: read inside refresh window
    Refreshing --> Value: fill with matching token, release
    Refreshing --> Refreshing: token older than lease-ttl taken over
    Value --> Value: put
    Value --> Absent: invalidate, expiry
    Refreshing --> Absent: invalidate
    Leased --> Value: put
```

"Value" includes negative entries and sets. A `put` overwrites any state and destroys any token.

The race from above, with a lease:

```mermaid
sequenceDiagram
    autonumber
    participant A as Instance A (reader)
    participant R as Redis (L1)
    participant DB as Data source
    participant B as Instance B (writer)
    A->>R: read script: key absent, write lease tA
    A->>DB: load
    DB-->>A: old row
    B->>DB: commit new row
    B->>R: invalidate script: DEL key and PUBLISH
    Note over R: lease tA is gone
    R-->>A: invalidation message: bump stamp, evict L2
    A->>R: fill script with tA
    R-->>A: rejected, key does not hold tA
    Note over A: returns the row it loaded.<br>L2 keeps it only if the stamp still matches,<br>and then only for degraded-local-max-age.
```

- If B's invalidation comes **after** A took the lease, it destroys the lease, and A's fill is rejected. The old row never reaches L1.
- If B's invalidation comes **before** A took the lease, A's load starts after B's commit and reads the new row.

Either way, **no load that started before an invalidation appears in L1 after it.** This holds on every instance, for any loader duration, and needs no clock.

Leases also coalesce loads across the cluster. A miss that finds another instance's lease re-reads with a backoff from 2 to 50 ms, for up to `lease-wait` (or the lease's remaining time, if shorter). If the value appears, it is used. If not, the instance loads itself without writing L1. Leases are always released when unused: when the loader, `ttlOf`, or the codec throws (anything, an `Error` included, and in `getAll` also while decoding another key's hit), when the load is rejected by `load-max-concurrent`, and when a read has no source. The authoritative types never take one. A crashed instance's lease expires after `lease-ttl`.

A rejected fill still returns its result to the caller and keeps it in L2 for `degraded-local-max-age` (10 s by default). Otherwise a key whose loader is slower than `lease-ttl` would miss forever.

## L2: invalidation stamps {#l2-fence}

Each instance has a stamp counter per key stripe. A fill takes the stamp **after** registering with single-flight and **before** reading L1, and keeps that one stamp for the whole call, including lease waits:

```
stamp = stamps.current(k)
value = read L1 (and maybe load and fill)
if stamps.current(k) != stamp: discard              // check before writing
L2.put(k, value)
if stamps.current(k) != stamp: L2.invalidate(k)     // re-check after writing
```

An invalidator bumps the stamp and evicts L2 both **before and after** changing L1. Here is why the second bump is needed, for a reader and a writer on the same instance:

```mermaid
sequenceDiagram
    autonumber
    participant W as Writer thread
    participant S as Stamps and L2
    participant Rd as Reader thread
    participant R as Redis (L1)
    W->>S: bump stamp, evict L2
    Rd->>S: take stamp s
    Rd->>R: read key
    R-->>Rd: old value
    W->>R: DEL and PUBLISH (own message is ignored)
    W->>S: bump stamp, evict L2
    Rd->>S: check s
    S-->>Rd: changed, discard the old value
```

With only the first bump, the reader takes its stamp after it, reads the old value before the script runs, and both checks pass. The instance ignores its own message, so nothing would ever remove that copy. With the second bump, the reader either fails its check, or it wrote L2 before the second bump and the eviction right after the bump removes it.

**A remote invalidation is the same step.** An instance that receives a message bumps the stamp and evicts L2, exactly like the second bump. Serving the old value before the message arrives is the allowed "event delay".

**L2 is only ever filled from a read of L1.** Writers never write L2. A stamp can tell whether an invalidation happened during a fill, but not which of two writes reached Redis first. If `put` wrote L2, two concurrent `put`s on one instance could leave the older value in L2 while Redis holds the newer one. Filling L2 only from L1 keeps L2 in L1's order. The cost is one extra Redis round trip on the first read after a `put`.

## Read-your-writes {#read-your-writes}

After `invalidate` or `put` returns, the same instance never serves the previous value. This needs one more ordering, because a read can join a load that is already in flight.

A read records the key's stamp before it joins single-flight. If the load it joined started with an older stamp, that load began before an invalidation this reader has already seen, so the reader discards the result and runs once more.

```mermaid
sequenceDiagram
    autonumber
    participant T1 as Thread 1
    participant SF as SingleFlight
    participant T2 as Thread 2
    T1->>SF: miss, lead load F1 with stamp s0
    T2->>T2: invalidate key, stamp becomes s2
    T2->>SF: get key, observed s2, join F1
    SF-->>T2: F1 result with stamp s0
    Note over T2: s0 older than s2, discard
    T2->>SF: run again
    Note over SF: F1 deregistered before publishing,<br>so this starts a new load F2
    SF-->>T2: fresh value
```

This works because **single-flight deregisters a call before it publishes the result**. A waiter that wakes up and retries can't join the same stale call again, so one retry is always enough.

Single-flight also guarantees:

- One load per key per instance at a time.
- Every waiter gets the leader's result or its original exception, with two exceptions:
  - If the leader was interrupted or cancelled, the leader alone gets that exception, and each waiter runs its own load. An `InterruptedException` from an `AsyncCacheLoader`'s future means the source was interrupted on its own thread, not the leader: it is shared like any other failure.
  - A sourceless waiter (a `Store`, or an externally sourced `Cache` read without a loader) never inherits another caller's load failure, rejection (`SourceLoadRejectedException`), or timeout (`SourceLoadTimeoutException`): it accepts only an L1 `CacheReadException` and otherwise reads Redis itself.
- A synchronous waiter that is interrupted stops waiting on its own: it throws `InterruptedException` with its interrupt flag set, while the leader and the other waiters carry on.
- Waits are bounded. A waiter gives up when the load has been in flight for `load-timeout` (30 seconds by default) and fails with `SourceLoadTimeoutException`. A reader that arrives after that starts a new load instead of joining one that may be stuck. The stuck load's result goes only to its own caller, and its write is still fenced.
- A loader that reads its own key on the same thread fails fast instead of deadlocking, even after its load has run past `load-timeout`.
- A batch leader finishes its own keys before waiting on keys led by others.

## Writer order {#writer-order}

| Operation | Steps | Round trips |
|-----------|-------|-------------|
| `invalidate`, `invalidateAll`, `Store.delete`, `purge` | bump, evict L2 → script: `DEL` + `PUBLISH` → bump, evict L2 | 1 (per batch of 512 keys, and per slot in Cluster) |
| `put`, `putAll` | bump, evict L2 → script: overwrite + expiry + `PUBLISH` → bump, evict L2. L2 is not written. | 1 (per batch of 512 keys, and per slot in Cluster) |
| `putIfMatch`, `deleteIfMatch`, `putIfNewer`, `invalidateIfNewer`, `deleteIfNewer`, `evict` | bump, evict L2 → script: compare the digest or version, then write + expiry + `PUBLISH`, or leave the key as it is → bump, evict L2. See [conditional](../guide/store.md#conditional-writes) and [versioned writes](../guide/freshness.md#versioned-writes). | 1 |
| `SetStore.add` / `remove` / `clear` / `put` | bump, evict L2 → script: member update + expiry + `PUBLISH` → bump, evict L2 | 1 |
| Message from another instance | bump, evict L2. Messages from this instance's own `NodeId` are skipped, except after a write whose outcome is unknown: for `local-max-age` from the failure, the instance handles its own messages for those keys like remote ones (bump, evict L2), so a late write's broadcast also drops the copy this instance loaded in between. Only on backends that broadcast atomically. | — |
| Reset (subscription confirmed, heartbeat failed), `clearLocal` | bump every stripe, clear L2 | — |

The second bump happens whether or not the script succeeded. With a backend that can't broadcast atomically, the engine publishes after the script, one more round trip: after a success, and after a failure whose outcome is unknown, never after a write that was rejected before it was sent. A failed publish counts as a failed write.

**The caller's part: change the source first, then invalidate.** Invalidating before the commit is itself the race: a concurrent miss can load the uncommitted row after the invalidation. Inside transactions, `TransactionalInvalidator` defers invalidations to `afterCommit`.

## The invalidation channel {#invalidation-channel}

Each instance has one subscription connection and dispatches messages to caches by channel, one per prefix and namespace: `{keyPrefix}inv:{namespace}`. Delivery is **at most once**: a message published while an instance is disconnected, or dropped by an output-buffer limit, is gone. Three mechanisms bound the damage:

1. **Reset on (re)subscription.** When Redis confirms a subscription, every cache on that channel bumps all its stamps and clears its L2. The first subscription waits for that confirmation (up to `command-timeout`), so a reset never lands after the cache starts filling. Lettuce resubscribes after a reconnect, and the confirmation resets again. Adding a cache doesn't reset the others.
2. **Heartbeat.** The subscription connection is pinged every `heartbeat` (5 s). A failed or slow ping resets every cache and forces a reconnect, so a half-open connection is detected within seconds. A ping also succeeds on a connection without subscriptions, so every channel of a dropped connection counts as unconfirmed until Redis confirms its new subscription; the heartbeat subscribes it again on its own if Redis refused the automatic one. In `sharded` mode on Redis Cluster, the heartbeat also checks that each channel is subscribed on a watched connection to the master that owns its slot — resubscribing after a failover, slot migration, or a `MOVED` redirect onto an unwatched connection. Until Redis confirms the new subscription on a watched connection, every heartbeat resets the caches on that channel again, as a failed ping does.
3. **`local-max-age`.** No L2 copy outlives it, whatever happens to messages. It must be finite, and it is the bound when a message is lost without the connection noticing.

A frame the channel can't read (an unknown version, a truncated frame, trailing bytes) resets every cache on that channel, the same as a resubscription. Dropping it would lose an invalidation; resetting only evicts copies. A later 8.x can therefore add frames without a two-phase rollout: version `2` is reserved for a namespace reset, and an 8.0 instance that receives one resets, which is the right thing to do. A frame with no keys is valid and does nothing: each instance publishes one when it creates a cache, to check that it may publish on the channel.

| Mode | Broadcast | Consequence |
|------|-----------|-------------|
| `pubsub` (default) | `PUBLISH` inside the write script | The L1 change and the broadcast are one atomic step. No client-side window. |
| `sharded` | `SPUBLISH` right after the script | A crash between the two loses the message. Peers then serve their L2 copy for up to `local-max-age`. L1 is already correct. |

In `pubsub` mode the backend probes at startup whether a script may publish to a channel in another slot (`cocache:!probe:{a}` to `cocache:!probe:{b}`). Where it may not (some managed services, or an ACL), it publishes after the write, like `sharded`. It also publishes when a write fails with an unknown outcome, because a failed write may have partly taken effect (a `putAll` that spans several slot groups, or a write applied in Redis whose reply was lost). An extra invalidation only evicts copies. See [Deployment](../operations/index.md#channel-mode).

## Read path {#read-path}

```mermaid
flowchart TD
    G["get(key)"] --> L2{"L2 copy<br>not expired?"}
    L2 -- yes --> R1["return it<br>(start a refresh if due)"]
    L2 -- no --> F{"KeyFilter:<br>cannot exist?"}
    F -- yes --> R2["return null<br>(nothing cached)"]
    F -- no --> SF["single-flight per key,<br>take stamp"]
    SF --> P{"invalidation of<br>this key pending?"}
    P -- yes --> BY["load from source,<br>skip L1"]
    P -- no --> RD["read script<br>(lease on a miss)"]
    RD -- hit --> FL["fenced L2 fill"]
    RD -- "miss, lease granted" --> LD["load, then fill L1<br>with the lease"]
    LD -- "fill accepted" --> FL
    LD -- "fill rejected" --> DG["fenced L2 fill,<br>degraded max age"]
    RD -- "another lease" --> W["re-read with backoff,<br>up to lease-wait"]
    W -- hit --> FL
    W -- timeout --> BY
    RD -- "Redis failed" --> BY
    BY --> DG
```

- **L2 expiry** is `min(L1 remaining TTL, local-max-age)` for a copy filled from or into L1, and `min(TTL, degraded-local-max-age)` for a copy that bypassed L1. Both count from just before the Redis command that reported or set the TTL (one instant for a whole batch), so time spent decoding, waiting for a slow fill reply, or refreshing never keeps a copy past the Redis value. A copy that has already expired when the read completes is returned to the caller but not kept in L2. A hit is one map lookup and one comparison against the ticking clock.
- **An L1 miss is a miss.** For a `Cache` or `VersionedCache`, an absent key, a lease, or unreadable content never means "doesn't exist". Only a stored negative entry (state `M`) does, written when the loader returns `null` (or omits a key from `loadAll`), for `absent-ttl`. For an authoritative type Redis holds the only copy, so an absent key is the answer: "absent".
- **An externally sourced `Cache`** releases its lease on a miss, writes nothing to L1 (a negative entry would hide another instance's later `put`), and remembers the key as *unfilled* in L2 for `absent-ttl`. A read without a loader returns `null`; `get(key, loader)` ignores the unfilled entry and loads with the caller's loader.
- **A read without a source has no answer when Redis fails** ([`Lookup.Unknown`](../guide/caches.md#unknown)). Nothing is cached in either level, and a caller that brings its own loader never accepts a shared `Unknown`: it loads.
- **The read path never deletes unconditionally.** Unreadable content (foreign bytes, or a value the codec can't decode) is converted to a lease only if Redis still holds exactly what was read: the same bytes, the same kind (value, negative entry or set) and the same format, compared by a SHA-1 fingerprint in the script. A value written after the read with the same bytes in the current format is not what was read, so it stays. Then it reloads normally. If the content changed, the read loads without writing L1. Content in a newer format is never reclaimed or overwritten.
- **Batch reads** (`getAll`) check L2 per key, then the leader takes stamps, reads every missed key from L1 in one pipelined round trip (requesting leases), calls `loadAll` once, and fills once. They join in-flight single-key loads. They don't wait for other instances' leases: those keys load without writing L1. A shared result that started before an invalidation this reader has seen goes through the single-key path.
- **The loader runs on the caller's thread**, so transactions, security context, and MDC are available. Redis futures are awaited on the caller's thread. Nothing runs on the event loop.

### Refresh ahead {#refresh-ahead}

With a `refresh-window`, an L2 copy records when its L1 value enters the window. A hit after that point returns the current value and submits one background refresh per key per instance. The refresh reads with a **refresh token** request. Redis grants the token only to a value whose remaining TTL is within the window and that has no live token, so one instance in the cluster reloads and fills with the token. The others refill L2 from L1. `invalidate`, `put`, and set updates destroy the token, so a refresh is fenced like any fill. A token older than `lease-ttl` can be taken over. A refresh that fails only logs, and one that the executor rejects counts in `cocache.refresh.rejections`. Either way the value expires normally.

An instance that doesn't get the token finds the value still inside the window, so a plain refill would leave its copy due for refresh on every hit, polling Redis at the hit rate until the holder fills (or, if the holder crashed, until its token outlives `lease-ttl`). Instead the refilled copy's refresh point is `min(b, remaining / 2)` from now, where `b` is `lease-wait` with a 100 ms floor. Each such refill counts in `cocache.refresh.skipped`. The next read comes after the holder has had time to fill, and always before the old value expires. The fill doesn't broadcast (a broadcast would turn every instance's next hit into a miss), so this re-read is how the other instances get the new value. If the token has outlived `lease-ttl` by then, the re-reader takes it over.

Any other copy created with no more than the window left (a fill, an L1 hit, a degraded fill) gets no refresh point. Each fill clears the token, so a value whose lifetime is within the window, from a short `ttlOf` or `put(key, value, ttl)`, would otherwise be reloaded by the token holder on every hit. Such values just expire. See [`docs/architecture.md`](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/architecture.md).

## Failure handling {#failures}

| Failure | What happens | Why it stays safe |
|---------|--------------|-------------------|
| Redis read fails | A read with a source: load from it, L2 only, `degraded-local-max-age`; or `Lookup.Unknown` with `read-failure: throw`. A read without a source: `Lookup.Unknown` (`get` throws `CacheReadException`), or `null` with `unknownRead = ABSENT`. | No L1 write without a lease. The L2 copy is stamp-fenced and short-lived. Without a source there is no answer to degrade to, and caching "absent" would hide the value in L1, so nothing is cached either way. |
| Fill or release fails, or times out | Logged and counted. The result is returned. | A fill is token-guarded: if it was applied, it was applied before any invalidation, because an invalidation would have destroyed the token. An unreleased lease expires after `lease-ttl`. |
| `Cache.invalidate` fails | Local effect first (both bumps and evictions). Default: retried in the background (8 attempts, 100 ms to 10 s backoff, 10,000 queued), not thrown. Meanwhile, misses for the key on this instance skip L1. After success, the instance bumps and evicts once more. With `invalidate-failure: throw`: `CacheWriteException`. | This instance never serves or refills the old value. Other instances are bounded by L1's remaining TTL. A give-up is counted in `invalidations.dropped` and logged as an error. Deleting a derived copy late is harmless: the next read reloads. |
| `Cache.put` / `putAll` fails | Local effect first. With an unknown outcome and `invalidate-failure: retry` (the default): a compensating invalidation goes to the retry queue instead of an exception, and misses for the key on this instance skip L1 meanwhile. Rejected before it was sent, or with `invalidate-failure: throw`: `CacheWriteException`. | A late `put` may still land. Deleting the key makes the next read reload from the source; if the late write lands after the compensating delete, its staleness is bounded by its own `ttl`. |
| Any other write fails: an authoritative `put`, a conditional or versioned write, `evict`, an authoritative delete, a set write | Local effect first, then `CacheWriteException`, never retried. `outcomeUnknown` is `false` when the command was rejected before it was sent, `true` on a timeout, when Redis may have applied it. | L2 was evicted on both sides of the attempt, so no stale local copy. A delayed delete of an only copy could remove a value written after the failure, and a retried `DEL` would drop a version, so the caller decides. |
| Redis disconnected | Commands are rejected, not buffered. | A buffered `put` that already failed for the caller could otherwise replay later and overwrite a newer value. |
| Loader throws | The lease is released at once. The exception goes to the caller and every coalesced waiter. | Other instances don't wait for `lease-ttl`. |
| Instance crashes holding a lease | Others wait up to `lease-wait`, then load without writing L1. The lease expires after `lease-ttl`. | No fill without a live token. |
| Subscription lost | Heartbeat or resubscription resets every L2. | Messages lost during the outage can't leave L2 stale past the reset. |
| Script cache lost (failover, restart) | `NOSCRIPT` is retried with `EVAL`. | — |
| Redis failover loses recent writes | A deleted value can reappear in L1. | Outside the protocol: bounded by `ttl`. |

## Staleness bounds {#staleness-bounds}

These bounds are the precise form of goal G1. "Stale" means serving a value older than the source's latest committed value.

| Situation | Bound | Exact condition |
|-----------|-------|-----------------|
| Races inside the protocol, in L1 | **0** | Writers change the source first, then invalidate or `put` through CoCache |
| The same instance after `invalidate` / `put` returns | **0** | Read-your-writes |
| Other instances' L2, message delivered | Message latency | Normally milliseconds |
| Other instances' L2, message lost and the connection noticed | `min(local-max-age, heartbeat + reconnect time)` | The heartbeat fails or the subscription is re-established, which resets L2 |
| Other instances' L2, message lost silently | `local-max-age` | Default 5 minutes. Also the bound in `sharded` mode when a writer crashes between script and publish. A `putIfMatch` or `putIfNewer` whose publish failed is published again when the caller replays it. |
| L2 copy that bypassed L1 (degraded fill) | `degraded-local-max-age` | Redis failure, lease wait timeout, rejected fill, unknown format, pending invalidation |
| Invalidation still being retried | Until the retry succeeds | The writing instance skips L1. Others may refill L2 from the old L1 value. |
| Invalidation dropped | L1's remaining TTL, on every instance | Each L2 copy expires and refills from the old L1 value. Unbounded with `ttl: forever`. Counted and logged. |
| Writes outside the protocol, lost writes in a failover, a loader reading a lagging replica | The value's remaining TTL in L1 (`ttl`, plus or minus jitter) | Unbounded with `ttl: forever`. Negative entries: `absent-ttl`. |
| `@Cacheable` without `sync = true` | `ttl` | Spring's unconditional `put` bypasses the lease |

## What is not guaranteed {#not-guaranteed}

- **Linearizable reads.** Two instances can briefly disagree, between a write and the arrival of its message.
- **Changes CoCache never sees.** A write that bypasses CoCache without the [invalidation protocol](../operations/troubleshooting.md#external-invalidation) leaves the old value until `ttl`.
- **Durability of Redis.** A failover can lose recent writes, both values and invalidations.
- **Atomic snapshots across caches.** A [join view](../guide/join-cache.md) reads two caches, each with its own guarantees, not one consistent snapshot.

## Authoritative types {#authoritative}

`Store`, `VersionedStore` and `SetStore` are the deliberate exception to "Redis is a copy": Redis holds the **only** copy ([the five types](../guide/caches.md#types)).

- There is no loader, and reads take no lease. A miss caches "absent" in L2, stamp-fenced, for at most `absent-ttl` and `local-max-age`. A failed Redis read has no answer ([`Lookup.Unknown`](../guide/caches.md#unknown)), because there is no source to fall back to.
- Every scalar write carries a new writer id, and a `Store` value its SHA-256 digest, which readers verify. `putIfMatch` and `deleteIfMatch` compare that digest inside Redis, and `putIfNewer` and `deleteIfNewer` on a `VersionedStore` compare versions, so concurrent writers don't overwrite each other blindly.
- `SetStore` element `add` and `remove` are atomic in Redis, so concurrent updates from any instances are all kept, in Redis's order.
- Deletes (`delete`, `deleteIfMatch`, `purge`, `SetStore.clear`) are synchronous and never retried: a delayed delete could remove a value written after the failure.
- The default `ttl` is forever, and durability is Redis's durability, so the Redis `maxmemory-policy` must not be `allkeys-*`. See [Deployment](../operations/index.md#maxmemory-policy).

If the data lives in your database, declare a `Cache` (for a set, `Cache<K, Set<E>>`) instead and invalidate after each change. Incremental updates can't be ordered correctly against database commits.
