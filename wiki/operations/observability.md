---
title: Observability
description: Every cocache.* Micrometer meter and what it means, which ones to alert on, tracing of source loads with Micrometer Observation, the cocache health indicator, the actuator endpoint (list caches, clear L2, inspect and invalidate one key), and the log lines worth alerting on.
---

# Observability

CoCache reports through four channels, all provided by the starter when `spring-boot-starter-actuator` is on the classpath:

| Channel | What for |
|---------|----------|
| [Metrics](#metrics) (`cocache.*`) | Trends and alerts |
| [Tracing](#tracing) (`cocache.load`) | Where a slow miss spent its time |
| [Health indicator](#health) (`cocache`) | Is this instance receiving invalidations? |
| [Actuator endpoint](#actuator-endpoint) (`/actuator/cocache`) | Per-instance counters, inspecting one key, forcing or broadcasting an invalidation |

Plus the [logs](#logs). None of them touch the L2 hit path, except the [L2 hit counter](#metrics-reads), which is off by default.

## Metrics {#metrics}

The starter binds these meters to every `MeterRegistry`. Each carries a `cache` tag with the cache name. They read counters the engine keeps anyway, are cumulative since startup, and can't be turned off one by one. A cache created later, such as a lazily initialized cache bean or one a library creates at runtime, is bound when it is created.

Prometheus names follow Micrometer's conventions: `cocache.misses` becomes `cocache_misses_total`, the timer `cocache.loads` becomes `cocache_loads_seconds_count` and `cocache_loads_seconds_sum`, and the gauge becomes `cocache_local_size`.

### Reads {#metrics-reads}

| Meter | Type | Counts |
|-------|------|--------|
| `cocache.misses` | counter | Reads that missed L2, counted per key before concurrent misses for a key are coalesced. Reads answered by the `KeyFilter` are not included. Applies equally to `SetStore`. |
| `cocache.hits{level=l2}` | counter | Reads answered by L2, including negative entries. Registered only with `cocache.metrics.local-hits=true`. |
| `cocache.hits{level=l1}` | counter | L2 misses answered by L1, including negative entries |
| `cocache.filtered` | counter | Reads the `KeyFilter` answered as "doesn't exist", without touching Redis |
| `cocache.lease.waits` | counter | Misses that found another instance loading the key and waited for it |
| `cocache.lease.wait.timeouts` | counter | Misses that stopped waiting (after `lease-wait`, or after the other lease's remaining time if that is shorter) and loaded themselves without writing L1 |
| `cocache.reads.unknown` | counter | Reads that had no answer because Redis failed ([`Lookup.Unknown`](../guide/caches.md#unknown)), counted per caller: those that threw `CacheReadException`, `lookup` calls that returned `Unknown`, and those that `unknownRead = ABSENT` turned into `null`. The Redis failure itself also counts in `cocache.remote.failures`. |

Every read (every key of a `getAll`) counts exactly once in `hits{level=l2}`, `misses`, or `filtered`. An L2 miss then counts in `hits{level=l1}` if Redis had the key, or in `loads` if the loader ran.

The L2 hit counter is **off by default**. Counting adds an atomic increment to every L2 hit, the hottest path, and costs measurable throughput under many threads. Turn it on with `cocache.metrics.local-hits=true` (without Spring: `CacheRuntime.builder().recordLocalHits(true)`). It applies to every cache of the runtime. With it off, L2 hits are your request rate minus `cocache.misses` and `cocache.filtered`.

### Loads {#metrics-loads}

| Meter | Type | Counts |
|-------|------|--------|
| `cocache.loads` | function timer | Loader calls, with total time. A `loadAll` batch counts once. Includes calls that threw. |
| `cocache.load.failures` | counter | Loader calls that threw. The exception reaches the caller and every coalesced waiter. |
| `cocache.load.rejections` | counter | Loads rejected by `load-max-concurrent`: no permit within `load-acquire-timeout`. The caller got `SourceLoadRejectedException`. |
| `cocache.load.timeouts` | counter | Loads that exceeded `load-timeout`: `AsyncCacheLoader` loads (the lease was released), and readers that waited that long for another caller's load. Each got `SourceLoadTimeoutException`. See [Async API](../guide/async.md#timeouts). |
| `cocache.refreshes` | counter | Refresh-ahead tasks that ran |
| `cocache.refresh.rejections` | counter | Refreshes the refresh executor rejected. The value is served until it expires normally. |
| `cocache.refresh.skipped` | counter | Refreshes that were due but didn't run: another instance held the refresh token, so this one only re-read Redis and backed off; or a copy got no refresh point although the cache refreshes ahead (its remaining lifetime was no longer than `refresh-window`, or refreshing it would only read the same content: a newer format, an evicted version, a value written by a `Store`). Such a copy is served until it expires. |

### Fills and fences {#metrics-fills}

| Meter | Type | Counts |
|-------|------|--------|
| `cocache.fill.rejections` | counter | Loads that held a lease or refresh token, but Redis refused the fill: an invalidation destroyed the token, the loader outlived `lease-ttl`, the fill failed, or (versioned caches) the loader returned an older version than Redis holds |
| `cocache.degraded.fills` | counter | Loads written to L2 only, for `degraded-local-max-age`: Redis read failed, lease wait timed out, fill rejected, value in an unknown format, or an invalidation of the key still pending. A read without a source isn't counted when Redis fails: it has no answer and caches nothing (counted in `cocache.reads.unknown` and `cocache.remote.failures`). |
| `cocache.fills.gated` | counter | Loads inside a read-write Spring transaction that stayed private (`fill-in-transaction`), per key: no lease, no write to Redis or L2, not shared with other callers. Each also counts as a miss and a load. See [loads inside a transaction](../guide/spring-cache.md#transactional-loads). |
| `cocache.fill.unversioned.absent` | counter | Loads of a `VersionedCache` whose versioned loader returned a plain `null` while Redis held versioned content for the key. Redis refused the negative entry, the read returned "absent", and the next miss loads again. Express deletions as `Versioned(null, version)` ([versioned loaders](../guide/versioned-cache.md#versioned-loaders)). The first one per cache logs a warning. |
| `cocache.stale.discards` | counter | L2 fills dropped because an invalidation of the key arrived while the read was in flight, or (versioned caches) because L2 already held a newer version than the fill, for example from a loader that reads a lagging replica. This is the L2 fence working. |
| `cocache.reclaims` | counter | L1 values this instance couldn't decode (foreign content or codec failure). A separate reclaim script then converts the value into a lease, if it is still unchanged, and the instance reloads. |
| `cocache.unknown.formats` | counter | L1 values in a newer wire format than this instance knows, or with a must-understand flag it doesn't know: a read with a source loads around it and overwrites nothing, an externally sourced `Cache` read without a loader treats the key as unfilled, and an authoritative read fails (`CacheReadException`). Also unreadable content read without a source (the read throws `CacheReadException`); `SetStore.add` / `remove`, `putIfMatch` / `deleteIfMatch`, `putIfNewer` / `invalidateIfNewer` / `deleteIfNewer` and `evict` calls refused on unreadable content (they throw `CacheWriteException` and also count in `cocache.write.failures`); and `getIfChanged` / `getRemoteWithDigest` calls that hit unreadable content. |

### Writes, invalidations, channel {#metrics-writes}

| Meter | Type | Counts |
|-------|------|--------|
| `cocache.remote.failures` | counter | Redis operations on the read side that failed: read, fill, release, reclaim, refresh |
| `cocache.write.failures` | counter | Writes and deletes of every type that failed on Redis (first attempt): `put`, `putAll`, `invalidate`, `delete`, the conditional and versioned writes, `evict`, `purge`, and `SetStore` writes. A conflict or a stale version isn't a failure. |
| `cocache.conditional.conflicts` | counter | `putIfMatch` and `deleteIfMatch` calls that didn't write because Redis held a different value ([conditional writes](../guide/store.md#conditional-writes)). A steady rate means writers often race on the same key. |
| `cocache.conditional.unchanged` | counter | `getIfChanged` calls that confirmed the value without transferring it |
| `cocache.versioned.stale` | counter | `putIfNewer` / `invalidateIfNewer` / `deleteIfNewer` calls that didn't write because Redis held that version or a newer one ([versioned writes](../guide/freshness.md#versioned-writes)): duplicate deliveries and late, older versions |
| `cocache.type.mismatch` | counter | Reads by a `Cache` or `VersionedCache` of a value a `Store` wrote (it carries a digest segment), and `VersionedCache.evict` calls refused on one. A `Store` shares the namespace: the value is read but never reclaimed or refreshed, and the eviction throws. Logged once per cache. See [the five types](../guide/caches.md#types). |
| `cocache.invalidation.retries` | counter | Retry attempts of failed invalidations |
| `cocache.invalidations.dropped` | counter | Invalidations given up after all retries, on a full retry queue, or at shutdown. L1 still holds the old value. |
| `cocache.invalidations.received` | counter | Invalidation messages from other instances or external writers (one per message, which may carry many keys), counted once the message has taken effect: when the count rises, the local copies of its keys are already evicted |
| `cocache.resets` | counter | Times this cache cleared its whole L2 because messages may have been lost: each confirmed (re)subscription, including the first one at startup and a cache's own subscription to a channel this instance already subscribes to, each failed heartbeat, each unreadable frame on its channel, each subscription lost to a slot migration in `sharded` mode, and every heartbeat while the channel's subscription isn't confirmed |
| `cocache.ttl.clamped` | counter | Per-call lifetimes (`ttlOf` results, the `ttl` of `put(key, value, ttl)` and `putAll(entries, ttl)`) longer than `cocache.overrides.cache.ttl`, written with that override instead. The first one per cache logs a warning. See [what each layer may set](../guide/configuration.md#field-layers). |
| `cocache.local.size` | gauge | Entries in this instance's L2 (estimated) |

### Redis backend {#metrics-backend}

This meter belongs to the backend, not to a cache, so it has no `cache` tag. It is registered once per registry, and only for the Redis backend, also when it is wrapped (for example in `HookedBackend`).

| Meter | Type | Counts |
|-------|------|--------|
| `cocache.redis.releases.abandoned` | counter | Lease and refresh-token releases given up. When a Redis command that takes or gives back a token fails with an unknown outcome, CoCache releases the token and resends the release with backoff; it gives up once the token's lifetime has passed, the connection is closed, or the release can't be sent at all. The token is then reclaimed when its lifetime ends (`lease-ttl` for a lease), and until then misses for that key on every instance wait up to `lease-wait`. Rises during command-timeout storms ([command timeouts](./troubleshooting.md#command-timeouts)). |

### Alerts {#alerts}

| Condition | Severity | Meaning | Runbook |
|-----------|----------|---------|---------|
| `increase(cocache_invalidations_dropped_total[5m]) > 0` | page | An invalidation never reached Redis. Every instance may serve the old value until its `ttl`. | [Invalidations dropped](./troubleshooting.md#invalidations-dropped) |
| health `cocache` is `DOWN` for more than a minute | page | This instance can't receive invalidations, and its L2 is cleared at every heartbeat | [Hit rate collapsed](./troubleshooting.md#resets) |
| `rate(cocache_remote_failures_total[5m]) > 0` sustained | warn | Redis is failing. Reads with a source go to the source. | [Redis down](./troubleshooting.md#redis-down) |
| `rate(cocache_reads_unknown_total[5m]) > 0` | warn | Reads without a source have no answer: callers get `CacheReadException` | [Redis down](./troubleshooting.md#redis-down) |
| `increase(cocache_fill_unversioned_absent_total[10m]) > 0` | warn | A versioned loader returns a plain `null` for deleted rows, so every miss on those keys reloads | [Versioned loaders](../guide/versioned-cache.md#versioned-loaders) |
| `rate(cocache_load_rejections_total[5m]) > 0` | warn | Callers are getting `SourceLoadRejectedException` | [Load rejections](./troubleshooting.md#load-rejections) |
| `rate(cocache_resets_total[5m])` above zero outside deploys | warn | The subscription connection is unstable | [Hit rate collapsed](./troubleshooting.md#resets) |
| `rate(cocache_lease_wait_timeouts_total[5m]) / rate(cocache_lease_waits_total[5m])` above 10% | warn | Loaders are slower than `lease-wait`, so concurrent misses across instances each load | [Lease wait timeouts](./troubleshooting.md#lease-wait-timeouts) |
| `increase(cocache_unknown_formats_total[10m]) > 0` outside a deploy | warn | Some instance writes a newer format | [Unknown format](./troubleshooting.md#unknown-format) |
| `rate(cocache_reclaims_total[5m]) > 0` sustained | warn | Something writes values this instance can't decode | [Corrupt payloads](./troubleshooting.md#corrupt-payloads) |
| `rate(cocache_degraded_fills_total[5m])` rising | info | More loads bypass L1, so the source carries more load | [Redis down](./troubleshooting.md#redis-down) |

## Tracing {#tracing}

When `micrometer-observation` is on the classpath and the context has an `ObservationRegistry` bean (Spring Boot's `ObservationAutoConfiguration` provides one with the actuator), the starter registers the bean `cocacheLoadObserver`, a `MicrometerLoadObserver`. It wraps every source load in a Micrometer `Observation`. Your tracing bridge (for example `micrometer-tracing-bridge-otel`) turns it into a span, and Spring Boot's metrics handler into a timer.

| Field | Value |
|-------|-------|
| Name | `cocache.load` |
| Contextual (span) name | `cocache {operation} {cache}`, for example `cocache load UserCache` |
| `cache` (low cardinality) | The cache name |
| `operation` (low cardinality) | `load` (a miss, `get(key, loader)`, or a batch falling back to one key), `loadAll` (one batch load), `refresh` (a refresh-ahead load), `lease.wait` (waiting for another instance's lease) |
| `outcome` (low cardinality) | `success` or `error`, plus `timeout` when an async load exceeds `load-timeout`. On `error` the exception is recorded on the observation and rethrown unchanged. |
| `key.count` (high cardinality, spans only) | Keys in the call: 1, or the batch size for `loadAll` |

What is observed, and what isn't:

- Only the loader call itself, and the wait for another instance's lease when there is one. L2 hits, L1 reads, and fills create no observation, and with no observer configured the engine doesn't even allocate. A load rejected by `load-max-concurrent` is not observed.
- The key is never recorded: it is high cardinality and may be personal data.
- With the blocking API, the loader runs on the caller's thread inside the observation's scope, so spans your loader creates (JDBC, HTTP) become children of `cocache.load`, which is itself a child of the request span. Refresh-ahead runs on the refresh executor, so its spans have a parent only if that executor propagates context.
- An async or suspending load is observed on a virtual thread of its own, one per observed load (`cocache-observe-N`), never on the caller's thread and never on the runtime's executor. That thread waits while the whole load runs, so the observation lasts until the loader's future completes. `observe` runs with the suspending caller's coroutine context elements installed (`ThreadContextElement`s such as MDC or the tracing context), so the load's observation nests under the caller's; a caller of the async (`CompletableFuture`) view has no such elements. The load starts on that thread inside the observation's scope, without installing the caller's elements again, so the synchronous part of `loadAsync` (or of a call-level suspending loader) sees `cocache.load` as the current observation, even when the caller propagates its own observation through a `ThreadContextElement`, and a reactive client that captures the context there (through Micrometer context propagation) creates child spans. After the loader's first suspension, its code resumes with the caller's elements installed again: MDC is still there, and the current observation is the caller's.
- With Spring Boot's metrics, each observation also feeds a `cocache.load` timer, tagged `cache`, `operation`, `outcome` and Micrometer's own `error`, and a `cocache.load.active` long task timer, tagged only `cache` and `operation` (the outcome isn't known while a load runs). They overlap with the [`cocache.loads`](#metrics-loads) function timer, which stays the cheap always-on one.

Turn it off with `cocache.observation.enabled: false`, or with Spring Boot's `management.observations.enable.cocache: false`. A `LoadObserver` bean of your own replaces the Micrometer one. Without Spring, pass it to `CacheRuntime.builder().loadObserver(…)`. `LoadObserver` has one method, `observe`. An implementation must run the block exactly once, synchronously on the thread that calls `observe`, return its result and rethrow its exceptions unchanged. The same method sees async and suspending loads: CoCache calls it on the observation thread described above.

## Health indicator {#health}

The starter registers the health contributor `cocache` (bean `cocacheHealthIndicator`). It reads in-memory state only and never calls Redis, so it is cheap to poll. Turn it off with `management.health.cocache.enabled: false`.

| Status | When |
|--------|------|
| `DOWN` | The last heartbeat of the Redis subscription connection failed, or a channel's subscription isn't confirmed (`Unconfirmed subscriptions: …`). Invalidations from other instances may be missed, and L2 has been cleared: of every cache after a failed heartbeat, of the caches on the unconfirmed channels otherwise. L1 may still work. |
| `UP` | Otherwise, including while invalidations are being retried and while a command connection fails its heartbeat |

`GET /actuator/health/cocache` (with `management.endpoint.health.show-details` allowing details):

```json
{
  "status": "UP",
  "details": {
    "backend": "RedisBackend",
    "format": 2,
    "atomicBroadcast": true,
    "channelMode": "pubsub",
    "heartbeat": { "healthy": true },
    "commandConnection": { "healthy": true },
    "pendingInvalidations": 0,
    "caches": {
      "UserCache": { "pendingInvalidations": 0, "localSize": 8123 }
    }
  }
}
```

| Detail | Meaning |
|--------|---------|
| `backend` | `RedisBackend`, `InMemoryBackend`, or your own class |
| `format` | Wire format version this instance writes |
| `atomicBroadcast` | `false` means writes publish after the script, see [channel mode](./index.md#channel-mode). `not-probed` on Redis in `pubsub` mode until the first read-write cache is created: an instance with only [read-only](./index.md#read-only) caches never probes |
| `channelMode` | `pubsub` or `sharded` (Redis only) |
| `heartbeat` | `healthy`, and `error` with the last failure (Redis only). Recovers on the next successful ping. |
| `commandConnection` | The heartbeat of the command connections (Redis only): `healthy`, and `error` naming each connection that failed the last ping (`redis` on a single node, `host:port` of the master on Cluster) with the reason. Recovers when every command connection answers the next ping. |
| `pendingInvalidations` | Keys whose invalidation failed on Redis and is being retried, in total and per cache. Until a retry succeeds, misses for these keys skip L1. |
| `caches.*.localSize` | L2 entries (estimated) |
| `storeEviction` | The last verdict of the [eviction check](../guide/configuration.md#eviction-check) for the authoritative caches: `safe`, `policies` (each primary's `maxmemory-policy`, keyed `host:port`, `redis` on a single node, `assumed` when it came from `assume-maxmemory-policy`) and `checkedAt`; when not safe, also `risk` (`unreadable-policy`, `evicts-any-key` or `evicts-expiring-keys`) and the `caches` concerned. Absent on a backend other than Redis, without authoritative caches, or before the first check. |

The Redis details come from the backend the runtime uses, seen through a wrapper such as `HookedBackend` (`backend` then names the wrapper). `storeEviction` is a snapshot taken at startup, when an authoritative cache is created, and at each `cocache.redis.store-eviction-check-interval`; reading it doesn't call Redis, and it never changes the status.

Pending invalidations don't change the status: the retry queue converges on its own, and a final failure shows in `cocache.invalidations.dropped`. Neither does a failing command connection: one ping can time out behind a large value, a command connection that is down sends reads to the source and fails writes, and marking the instance unhealthy wouldn't bring Redis back. After `cocache.redis.command-heartbeat-failures` failed pings in a row (3 by default) CoCache drops that connection and Lettuce reconnects it ([command timeouts](./troubleshooting.md#command-timeouts)).

**Readiness.** Leave `cocache` out of the liveness group: a restart doesn't fix Redis. Whether to add it to readiness (`management.endpoint.health.group.readiness.include: readinessState,cocache`) is a trade-off. While `DOWN`, the instance serves from L1 and the source, with staleness bounded by `local-max-age`, so it usually is still fit to serve. Add it only if missing invalidations is worse than losing capacity. Be aware that a Redis outage then takes every instance out of rotation.

## Actuator endpoint {#actuator-endpoint}

The endpoint `cocache` exists only when it is available, so expose it:

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health, cocache
```

| Request | Effect | Scope |
|---------|--------|-------|
| `GET /actuator/cocache` | Report for every cache | this instance |
| `GET /actuator/cocache/{name}` | Report for one cache | this instance |
| `DELETE /actuator/cocache/{name}` | Clears L2 for this cache. L1 is untouched. Loads in flight don't write their result into L2. | this instance |
| `GET /actuator/cocache/{name}/{key}` | [Inspects one key](#inspect-key) in L2 and L1 | this instance, plus one Redis read |
| `DELETE /actuator/cocache/{name}/{key}` | [Deletes one key](#invalidate-key), by type; `?purge=true` purges a versioned key | **every instance** |
| `POST /actuator/cocache/{name}/{key}` | [Broadcasts an invalidation](#broadcast-key) for one key: every instance drops its L2 copy, Redis is untouched | **every instance** |

`{name}` is the cache name. For an unknown name, `GET`, `DELETE` and `POST` return `404` and change nothing. A successful `DELETE /actuator/cocache/{name}` returns `204`, and a successful per-key `DELETE` or `POST` returns `200` with a report. `DELETE` and `POST` are write operations: `management.endpoint.cocache.access: read-only` leaves only the `GET` requests, and per-key `DELETE` / `POST` on a cache declared [`read-only`](../guide/store.md#read-only) on this instance return `400` (run them on a read-write instance instead). An invalid `{key}` (empty, a full storage key starting with `{keyPrefix}{namespace}:`, or containing an unpaired UTF-16 surrogate) is rejected with `400`. Spring drops empty path segments and surrounding whitespace, so a key containing `//`, a leading or trailing `/`, or surrounding spaces can't be addressed exactly through the endpoint.

A cache report:

```json
{
  "name": "UserCache",
  "type": "Cache",
  "keyPrefix": "cocache:",
  "namespace": "UserCache",
  "layered": true,
  "ignoredConfiguration": [],
  "policy": [
    { "field": "ttl", "value": "PT10M", "source": "CACHES" },
    { "field": "ttl-jitter", "value": "PT1M", "source": "TYPE_DEFAULT" },
    { "field": "absent-ttl", "value": "PT1M", "source": "TYPE_DEFAULT" },
    { "field": "local-max-age", "value": "PT2M", "source": "OVERRIDES", "detail": "tightened from PT5M" },
    { "field": "degraded-local-max-age", "value": "PT10S", "source": "TYPE_DEFAULT" },
    { "field": "refresh-window", "value": "off", "source": "TYPE_DEFAULT" },
    { "field": "lease-ttl", "value": "PT10S", "source": "TYPE_DEFAULT" },
    { "field": "lease-wait", "value": "PT0.2S", "source": "TYPE_DEFAULT" },
    { "field": "load-max-concurrent", "value": "32", "source": "CACHES" },
    { "field": "load-acquire-timeout", "value": "PT1S", "source": "TYPE_DEFAULT" },
    { "field": "load-timeout", "value": "PT30S", "source": "TYPE_DEFAULT" },
    { "field": "read-timeout", "value": "command-timeout", "source": "TYPE_DEFAULT" },
    { "field": "local-maximum-size", "value": "100000", "source": "DECLARATION" },
    { "field": "invalidate-failure", "value": "retry", "source": "TYPE_DEFAULT" },
    { "field": "read-failure", "value": "degrade", "source": "TYPE_DEFAULT" }
  ],
  "skippedConfiguration": [
    { "key": "cocache.overrides.cache.lease-wait", "layer": "cocache.overrides.cache", "reason": "not allowed in cocache.overrides: only staleness bounds, read-failure, fill-in-transaction and invalidate-fills-on-rollback tighten" }
  ],
  "localSize": 8123,
  "loads": 5120,
  "loadNanos": 912000000,
  "metrics": { "remoteHits": 40211, "misses": 45342, "filtered": 0, "loadFailures": 2, "loadRejected": 0, "loadTimeouts": 0, "leaseWaits": 31, "leaseWaitTimeouts": 0, "fillRejected": 1, "degradedFills": 1, "staleFillsDiscarded": 3, "reclaims": 0, "unknownFormats": 0, "refreshes": 0, "refreshRejected": 0, "refreshSkipped": 0, "remoteFailures": 0, "invalidationsReceived": 977, "writeFailures": 0, "invalidationRetries": 0, "invalidationsDropped": 0, "resets": 1, "conditionalUnchanged": 0, "conditionalConflicts": 0, "staleVersions": 0, "typeMismatches": 0, "readsUnknown": 0, "unversionedAbsentRefusals": 0, "fillsGated": 0, "ttlClamped": 0 }
}
```

- **Identity & layout:** `type` is the cache's API type (`Cache`, `VersionedCache`, `Store`, `VersionedStore` or `SetStore`). `keyPrefix` and `namespace` are the cache's keyspace (`CacheAdmin.keyspace`), with [`cocache.key-prefix`](../guide/configuration.md#key-prefix) and `cocache.caches.[name].key-prefix` already applied: Redis keys are `{keyPrefix}{namespace}:{key}`, where `{key}` is the [encoded key](#encoded-key). Build storage keys and [ACL](./index.md#acl) patterns from them instead of duplicating prefixes. `layered: false` marks a cache created directly with `CacheRuntime.create` (no config layers apply), and `ignoredConfiguration` lists any `cocache.caches.[name]` entries naming it ([CoCacheFactory](../guide/caches.md#factory)).
- **Policy & skipped config:** `policy` lists every applicable field in the order of [policy properties](../guide/configuration.md#policy-properties), with its effective value, `source` ([sources](../guide/configuration.md#policy-report)), and optional `detail` (the pre-override value, customizer class, library lock/constraint, or why the validation chain clamped `refresh-window`). With `spring-tx` on the classpath (and no custom `FillObserver` bean), `policy` ends with `invalidate-fills-on-rollback` and `fill-in-transaction`. `skippedConfiguration` lists skipped global-layer entries with `layer` and `reason` (not applicable, not allowed, or locked). An unlayered cache has both lists empty.
- **Metrics:** `loads` and `loadNanos` match the `cocache.loads` timer. Most keys under `metrics` match their `cocache.*` meter names directly; the renamed ones are:

| Endpoint `metrics` key | Micrometer meter |
|------------------------|------------------|
| `localHits` (only when `cocache.metrics.local-hits=true`) | `cocache.hits{level=l2}` |
| `remoteHits` | `cocache.hits{level=l1}` |
| `loadRejected`, `fillRejected`, `refreshRejected` | `cocache.load.rejections`, `cocache.fill.rejections`, `cocache.refresh.rejections` |
| `staleFillsDiscarded` | `cocache.stale.discards` |
| `loadTimeouts` | `cocache.load.timeouts` |
| `staleVersions` | `cocache.versioned.stale` |
| `typeMismatches` | `cocache.type.mismatch` |
| `readsUnknown` | `cocache.reads.unknown` |
| `unversionedAbsentRefusals` | `cocache.fill.unversioned.absent` |
| `fillsGated` | `cocache.fills.gated` |
| `ttlClamped` | `cocache.ttl.clamped` |

### Encoded keys {#encoded-key}

`{key}` is the **encoded key**: the part of the Redis key after `{keyPrefix}{namespace}:`. That is the key's `toString()`, or the result of the cache's `keyExpression`, so the endpoint works for any key type.

| Cache key | Encoded key | Request |
|-----------|-------------|---------|
| `"42"` in `UserCache` | `42` | `/actuator/cocache/UserCache/42` |
| `OrderId(tenant=7, id=9)` as a data class | `OrderId(tenant=7, id=9)` | `/actuator/cocache/OrderCache/OrderId(tenant=7,%20id=9)` |
| `keyExpression = "#{tenant}/#{id}"` | `7/9` | `/actuator/cocache/OrderCache/7/9` |

- Pass the encoded key, not the whole Redis key: a key that starts with the cache's `{keyPrefix}{namespace}:` is rejected, here and in `CacheAdmin`, and the message names the encoded key to use.
- A `/` in the key is written as is: every path segment after the cache name is joined with `/`.
- Percent-encode spaces, `%`, `?`, and `#`.
- Keys with empty segments (`a//b`, a leading or trailing `/`), `.` or `..` segments, `;`, or an encoded `%2F` may be changed or rejected by the web server's path handling. For those, call `CacheAdmin` from code: `runtime.admin("OrderCache")?.inspect(encodedKey)`.

### Inspecting a key {#inspect-key}

```bash
curl -s localhost:8080/actuator/cocache/UserCache/42
```

```json
{
  "cache": "UserCache",
  "storageKey": "cocache:UserCache:42",
  "local": { "state": "VALUE", "value": "User(id=42, name=Ada)", "expiresAt": "2026-10-19T08:05:00Z", "refreshAt": null, "expired": false },
  "remote": { "state": "VALUE", "value": "User(id=42, name=Ada)", "ttl": "PT58M", "format": 2, "error": null },
  "invalidationPending": false
}
```

| Field | Values |
|-------|--------|
| `storageKey` | The full Redis key, for `redis-cli` |
| `local` | This instance's L2 copy, or `null`. `state`: `VALUE`, `ABSENT` (a negative entry, or a key an authoritative cache confirmed absent), or `UNFILLED` (a key an externally sourced `Cache` found absent: a read without a loader sees `null`, a read with one loads). `expired: true` is a copy past its `expiresAt` that Caffeine hasn't removed yet. It is never served. |
| `remote.state` | `VALUE`, `ABSENT` (negative entry), `SET` (`SetStore`), `LEASED` (an instance is loading it, `ttl` is the lease's remaining time), `MISS`, `UNREADABLE` (foreign content, a newer format, wrong shape, or a codec failure, with the reason in `error`), or `ERROR` (the Redis read failed) |
| `remote.ttl` | Remaining lifetime in L1, `null` if it never expires |
| `value` | The value decoded with the cache's codec, as `toString()`, cut at 256 characters |
| `invalidationPending` | An invalidation of this key failed on Redis and is still being retried. Until it succeeds, misses skip L1. |

Inspecting is read-only. It doesn't call the loader, take a lease or refresh token, fill either level, coalesce with loads, count in metrics, reclaim corrupt values, or disturb Caffeine's eviction statistics. It costs one Redis read.

How to read the result:

| `local` vs. `remote` | Meaning |
|----------------------|---------|
| Same value | Consistent |
| `local` older than `remote` | This instance missed an invalidation. It heals by `local.expiresAt` at the latest. See [stale on one node](./troubleshooting.md#stale-one-node). |
| `local` present, `remote` `MISS` | The key was invalidated or expired in L1. If `local` is older than the invalidation, this instance missed the message. |
| Both old | Nothing invalidated the key after the source changed. See [stale everywhere](./troubleshooting.md#stale-everywhere). |
| `remote` `UNREADABLE` | See [corrupt payloads](./troubleshooting.md#corrupt-payloads) or [unknown format](./troubleshooting.md#unknown-format) |

### Invalidating a key {#invalidate-key}

```bash
curl -fsS -X DELETE localhost:8080/actuator/cocache/UserCache/42
# {"cache":"UserCache","key":"42","deletion":"INVALIDATE"}
```

This deletes the key cluster-wide: L1 is changed, and every instance drops its L2 copy. It is idempotent. What it runs depends on the cache's [type](../guide/caches.md#types), and the report's `deletion` names it:

| Type | Runs (`deletion`) | Needs | If Redis fails |
|------|-------------------|-------|----------------|
| `Cache` | `invalidate(key)` (`INVALIDATE`): the next read loads from the source | — | Follows `invalidate-failure`: by default queued for retry and `200` returned; with `throw`, an error |
| `VersionedCache` | `evict(key)` (`EVICT`): the key becomes an eviction marker that still refuses older versions ([versioned writes](../guide/freshness.md#versioned-writes)) | — | An error, never retried |
| `Store` | `delete(key)` (`DELETE`): **deletes the only copy** | `allow-store-delete` | An error, never retried |
| `VersionedStore` | `purge(key)` (`PURGE`): **deletes the only copy and its version** | `allow-purge` | An error, never retried |
| `SetStore` | `clear(key)` (`CLEAR`): **deletes the set's only copy** | `allow-store-delete` | An error, never retried |

Deleting the only copy can't be undone from a source, so those deletions need a switch, off by default: `management.endpoint.cocache.allow-store-delete=true` for `Store` and `SetStore`, `management.endpoint.cocache.allow-purge=true` for `VersionedStore`. Without it, the request returns `403`, says which switch to set, and changes nothing. These switches are on top of `management.endpoint.cocache.access`, which opens the endpoint's write operations at all.

`DELETE /actuator/cocache/{name}/{key}?purge=true` on a `VersionedCache` or `VersionedStore` runs `purge(key)`: it drops the version too, so any version, even an older one arriving late, can be written afterwards. It needs `allow-purge`. On other types it returns `400`.

### Broadcasting an invalidation {#broadcast-key}

```bash
curl -fsS -X POST localhost:8080/actuator/cocache/UserCache/42
# {"cache":"UserCache","key":"42"}
```

This only publishes the invalidation message for the key. Every instance, this one included, drops its L2 copy and reads Redis again on the next access. Redis is unchanged: nothing is deleted and no version moves, so the request is safe on every type and needs no switch beyond `management.endpoint.cocache.access`. Use it when Redis already holds the right value but instances may still serve an old copy, for example after a tool rewrote the key in Redis directly. It is the endpoint counterpart of `ExternalInvalidator.broadcast` ([writers outside your application](../guide/freshness.md#external-writers)).

Delivery is at most once, like every invalidation message. If the publish fails, the request fails and can be repeated. If the message is lost on the way, the other instances keep their copies until `local-max-age`.

## Logs {#logs}

Loggers live under `me.ahoo.cocache`. Lines worth an alert or a dashboard:

| Level | Message (prefix) | Meaning |
|-------|------------------|---------|
| `ERROR` | `Cache[…] - invalidate […] dropped: L1 keeps the stale value until its remote TTL[…] expires.` | An invalidation was given up. Same as `cocache.invalidations.dropped`. |
| `WARN` | `Cache[…] - invalidate […] failed, retrying the invalidation.` | An invalidation failed on Redis and was queued |
| `WARN` | `Cache[…] - put […] failed, retrying the invalidation.` (or `putAll`) | A `Cache.put` with an unknown outcome was [compensated](../guide/freshness.md#redis-down) with a queued invalidation |
| `WARN` | `Invalidation channel heartbeat failed - reset all subscribers and force reconnect.` | The subscription connection failed its ping. Every L2 is cleared. |
| `WARN` | `Invalidation channel - cannot force reconnect of the subscription connection, rely on TCP keepalive.` | CoCache couldn't drop the failed subscription connection (on Redis Cluster, a Lettuce version without the internal method CoCache calls), so it relies on TCP keepalive |
| `WARN` | `Command connection[…] heartbeat failed (N in a row): …` | A command connection didn't answer its ping within `command-timeout`. A single one is often head-of-line blocking behind a large value. |
| `WARN` | `Command connection[…] failed N heartbeats in a row - force reconnect; commands in flight on it fail with an unknown outcome.` | CoCache dropped a half-open command connection and Lettuce reconnects it. Writes in flight on it fail with an unknown outcome ([command timeouts](./troubleshooting.md#command-timeouts)). |
| `WARN` | `Command connection[…] - cannot force reconnect, rely on TCP keepalive.` | CoCache couldn't drop the failed command connection, so it relies on TCP keepalive |
| `WARN` | `Invalidation channel[…] unsubscribed by server (slot migration) - reset subscribers and resubscribe.` | `sharded` mode, slot moved. Normal during resharding. |
| `WARN` | `Invalidation channel[…] - subscribed on […] but slot is owned by […] - reset subscribers and resubscribe.` | `sharded` mode, failover detected by the heartbeat |
| `WARN` | `Invalidation channel[…] - resubscribe failed, retry on next heartbeat: …` | Redis or Lettuce refused the resubscription, for the reason at the end of the line. It will be retried |
| `WARN` | `Invalidation channels[…] - subscribed on a connection this node does not watch, the client's topology view may be outdated - reset subscribers and resubscribe.` | `sharded` mode, a slot moved to a node or address that the client's topology view doesn't have yet. Invalidations still arrive, but every heartbeat clears the L2 copies of these channels. Stops after the next topology refresh. If it doesn't, enable topology refresh on the `RedisClusterClient` you pass in. |
| `WARN` | `Invalidation channel[…] - subscribe acknowledgement not received in …` | Redis didn't confirm a subscription within `command-timeout` |
| `WARN` | `Unreadable invalidation frame on channel[…] - reset subscribers.` | A frame this version can't read reached a CoCache channel: someone publishes non-CoCache messages there, or a newer CoCache sends a frame type this one doesn't know. Every cache on the channel clears its L2, so the cost is reloads. See [external invalidation](./troubleshooting.md#external-invalidation). |
| `WARN` | `Cache[…] - key[…] - remote … failed, degrading.` | A Redis read, fill, release, or reclaim failed. The read was served from the source. |
| `WARN` | `Release token of key[…] failed - reclaimed after its lifetime.` | A lease or refresh token couldn't be released before its lifetime ran out, so it expires on its own. At most one such line every 10 seconds; counted in `cocache.redis.releases.abandoned`. |
| `WARN` | `N more token releases failed in the last PT10S - reclaimed after their lifetime (M abandoned in total).` | The releases given up in the same 10 seconds after the line above, reported once |
| `WARN` | `Cache[…] - key[…] - remote … failed: the read has no answer (Unknown).` | A Redis read failed and the read has no source to fall back to, or the cache has `read-failure: throw`. `get` throws `CacheReadException` (or returns `null` with `unknownRead = ABSENT`). Counted in `cocache.reads.unknown`. |
| `WARN` | `SetStore[…] - key[…] - remote read failed: the read has no answer (Unknown).` | The same for a `SetStore` |
| `WARN` | `Cache[…] - key[…] - corrupted payload, reclaim and reload.` | An L1 value couldn't be decoded |
| `WARN` | `Cache[…] - key[…] - refresh failed.` / `refresh rejected.` | Refresh-ahead didn't run or failed. The value expires normally. |
| `WARN` | `Atomic broadcast is not supported by this Redis deployment - publish after writes instead.` | The probe at the first read-write cache's creation fell back, see [channel mode](./index.md#channel-mode) |
| `WARN` | `@Cacheable on … uses CoCache cache … without sync = true …` | A Spring Cache method isn't lease-protected, see [Spring Cache](../guide/spring-cache.md#use-sync-true) |
| `WARN` | `CoCache uses the in-memory backend …` | `cocache.backend=memory` in a deployed environment is a misconfiguration |
| `WARN` | `… The cache was not created through the starter's CoCacheFactory (but directly through CacheRuntime.create or a library's own CoCacheFactory), so this can't stop it.` | An authoritative cache created after startup outside the starter's `CoCacheFactory` has an eviction risk; the line starts with the [eviction check](../guide/configuration.md#eviction-check)'s message ([startup failures](./troubleshooting.md#startup-failures) lists them). Through the factory, a fatal risk would have failed the creation. |
| `WARN` | `Authoritative caches […] …` or `Cannot read maxmemory-policy …`, after startup | A cache created through the starter's `CoCacheFactory` with a risk that isn't fatal (`volatile-*` and a finite `ttl` under `store-eviction-check: warn`), the periodic re-read (`cocache.redis.store-eviction-check-interval`) found a new risk, for example after `maxmemory-policy` was changed, or the health check found an authoritative cache that has started writing entries with their own ttl |
| `WARN` | `Store eviction re-check failed - retry in ….` | A periodic re-read failed, for example because Redis was unreachable; the next one runs on schedule |
| `WARN` | `Cache[…] - keyPrefix is empty: the keys and the channel of namespace[…] share no prefix, …` | The cache's key prefix is empty, so ACLs and prefix-based operations can't be scoped by prefix and must name each namespace ([key prefix](../guide/configuration.md#key-prefix)) |
| `INFO` | `Cache[…] - policy: ttl=PT10M (caches), local-max-age=PT2M (overrides, tightened from PT5M), ….` | One line per layered cache at creation: the fields whose value doesn't come from the type default, with their source ([effective values](../guide/configuration.md#policy-report)) |
| `WARN` | `Cache[…] - cocache.defaults.store.ttl skipped: not allowed in cocache.defaults.` | A global-layer entry skipped for this cache: not applicable to its type, not allowed in that layer, or locked by a library. Listed under the endpoint's `skippedConfiguration` too. |
| `WARN` | `Cache[…] - refresh-window=off (clamped, turned off: …).` / `Cache[…] - … (unlocked, was locked by …).` | The validation chain turned a refresh window off after a global layer caused a conflict, or `cocache.caches.[name].unlock` overrode a library's lock |
| `WARN` | `Cache[…] - per-call ttl[…] exceeds the ceiling[…] from cocache.overrides and was clamped …` | The first per-call lifetime clamped by `cocache.overrides.cache.ttl`; later ones count in `cocache.ttl.clamped` |
| `WARN` | `Cache[…] - [cocache.caches.…] don't apply: the cache was created directly through CacheRuntime.create, not CoCacheFactory, …` | A per-cache entry names an unlayered cache, so nothing in it takes effect ([CoCacheFactory](../guide/caches.md#factory)) |
| `WARN` | `cocache.caches configures undeclared caches […]; declared caches: […].` | A per-cache entry names no cache, with `cocache.caches-validation: warn` (the default `fail` stops startup) |
| `INFO` | `Invalidation channel[…] subscribed - reset subscribers.` and `Cache[…] - reset: clear local copies.` | A (re)subscription cleared L2. Expected at startup and after reconnects. |
