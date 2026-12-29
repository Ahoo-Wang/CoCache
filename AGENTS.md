# AGENTS.md — CoCache

CoCache is a two-level coherent cache for Kotlin/Java on Spring Boot 4: bounded Caffeine (L2) per instance in front of shared Redis (L1) and a `CacheLoader`. L1 serializes writes per key: fills are lease-fenced; `put`/`invalidate` write and broadcast over Redis Pub/Sub in one Lua script (1 round trip; 2 in `sharded` mode or when the atomic-broadcast probe fails). Artifacts target JDK 21 (Kotlin 2.5.0 compiler targeting metadata/API floor 2.2, `kotlin-stdlib` 2.2.21, `kotlinx-coroutines` 1.10.2; Spring Boot 4.2.0 compile / 4.0.x CI compat; Gradle 9.9.4 `-Xmx2g`) as `me.ahoo.cocache:*`. `main` is 8.x (`8.0.0` released 2026-11-08, RFC 0005; currently `8.3.1`); 6.x fixes go to `6.x` (JDK 17).

Every rule protects three goals—any change weakening them is wrong, however clean:

1. **Bounded staleness.** Protocol races leave nothing stale; anything outside heals within `ttl` (L1) and `localMaxAge` (L2).
2. **No lost invalidations.** Concurrent loads and out-of-order events never write a stale value back.
3. **Cheap hit path.** L2 hits cost almost nothing and scale with threads; L1 hits take 1 round trip.

## Sources of truth

Each fact has one home—update and link to it instead of copying.

| Fact | Home |
|------|------|
| Design, boundaries, read/write paths, normative **invariants** (Chinese) | `docs/architecture.md` |
| Issues, branches, PR titles, quality gates, versioning, releases | `CONTRIBUTING.md` |
| User docs (en + `zh/`) and wiki conventions | `wiki/`, `wiki/AGENTS.md` |
| Agent skills for apps *using* CoCache | `skills/` (`skills/README.md`; validate via `python3 -S scripts/validate_cocache_skills.py` and `python3 -S -m unittest scripts.test_validate_cocache_skills`) |
| Build, test, and style rules for CoCache itself | this file |

## Commands

Integration tests and benchmarks need Redis on `localhost:6379`: `docker run -d --name cocache-redis -p 6379:6379 redis:7-alpine`.

| Purpose | Command |
|---------|---------|
| Full gate (CI parity): tests, detekt, `checkLicenseHeader`, JMH compile, coverage ≥ 95% lines / ≥ 90% branches (Dokka runs on javadoc jar publish) | `./gradlew check` |
| Compile only / one module | `./gradlew build -x test` / `./gradlew :cocache-core:test` |
| One class or method | `./gradlew :cocache-core:test --tests "me.ahoo.cocache.core.engine.CoherentEngineTest"` |
| Lint (**rewrites files**: `autoCorrect = true` locally, `false` on CI) | `./gradlew detekt` |
| Runtime compat: JDK 25 | `./gradlew test -PtestJavaVersion=25` |
| Runtime compat: Spring Boot 4.0 (`Test (Spring Boot 4.0)`: compiles on Boot 4.2.0, forces test runtime classpath to `spring-boot-dependencies`) | `./gradlew -PtestSpringBootVersion=4.0.10 :cocache-core:test :cocache-redis:test :cocache-spring-boot-starter:test :cocache-example:test` |
| Local 3-master/3-replica Redis Cluster (needs `redis-server` 7+) | `.github/scripts/start-redis-cluster.sh`, then `SPRING_DATA_REDIS_CLUSTER_NODES=127.0.0.1:7000,127.0.0.1:7001,127.0.0.1:7002 ./gradlew :cocache-redis:test :cocache-spring-boot-starter:test` |
| Valkey (`Test (Valkey)`; port 6380 avoids Redis container) | `docker run -d --name cocache-valkey -p 6380:6379 valkey/valkey:9-alpine`, then `SPRING_DATA_REDIS_PORT=6380 ./gradlew :cocache-redis:test --rerun :cocache-spring-boot-starter:test --rerun` |
| Lincheck (flight, L2, stamps; outside `check`; non-blocking CI `Lincheck`; JaCoCo/coroutine debug off; 1 JVM/class, ≤ 4 parallel; default ~1 min, `-Plincheck.full` ~5 min when touching flight/L2/stamps) | `./gradlew :cocache-core:lincheck` |
| TLA+ multi-node model (`docs/spec/README.md`; outside `check`; non-blocking CI `TLC`; pins `tla2tools.jar` in `build/tla/`; `<config>` runs one, `Findings` replays counterexamples) | `scripts/tlc.sh` |
| Replay deterministic multi-node simulation seed (prints every step) | `./gradlew :cocache-core:test --tests "*MultiNodeSimulationTest" -PsimSeed=<n>` |
| Single JMH run (`CoCacheBenchmark`; outside `check`; needs `--rerun`; `-PjmhIncludes` is regex, `l2Hit` matches all `l2Hit*`) | `./gradlew :cocache-redis:jmh --rerun -PjmhThreads=8 -PjmhIncludes=l2Hit` |
| Before/after JMH vs base ref (`docs/architecture.md` §14; PR Markdown table; `--help` for options) | `scripts/jmh-compare.sh -b l2Hit,l2HitViaInterface,l2HitMixed -t 1,8` |
| Wiki build (only dead-link check) | `cd wiki && pnpm install && pnpm build` |

Unset exported `SPRING_DATA_REDIS_*` vars (e.g. `SPRING_DATA_REDIS_CLUSTER_NODES`) before local runs, or Redis/starter tests bind there instead of localhost.

## Where code goes

Dirs drop `cocache-` (`core/`, `redis/`, …); Gradle paths/artifactIds keep it (`:cocache-core`, `me.ahoo.cocache:cocache-core`; `settings.gradle.kts`).

One-way deps: `api ← core ← redis`, `api ← codec-jackson`, `core ← spring`; `kotlinx-coroutines-core` is used only by `cocache-core` (RFC 0005 V5 protocol core + suspending views; no other library module depends on it directly). Starter depends on `spring`, `redis`, `codec-jackson`. Only starter may use SpEL or annotation scanning.

- `cocache-api`: user API (`ReadableCache`, `Cache`, `VersionedCache`, `Store`, `VersionedStore`, `SetStore` + async/suspending views; `CacheLoader`, `Codec`, `Lookup`, `ConditionalGet`, `@CoCache`) and SPI (`me.ahoo.cocache.api.spi`); zero runtime deps. Changing it is a public-API change.
- `cocache-core`: `CacheRuntime`, specs (`CacheSpec`, `VersionedCacheSpec`, `StoreSpec`, `VersionedStoreSpec`, `SetStoreSpec`), `CacheFailures`; engines (`engine/AbstractEngine`, `engine/CoherentEngine` + scalar subclasses, `engine/SetEngine`, `engine/SuspendingViews`) and collaborators (`engine/TtlRules`, `engine/SourceCalls`, `engine/ScalarContent`, `engine/ConditionalWrites`, `engine/VersionedWrites`, `engine/RemoteLookups`, `engine/PendingInvalidations`); fencing/coalescing/permits (`internal/InvalidationStamps`, `internal/SingleFlight`, `internal/SemaphorePermits`); policy (`policy/CachePolicy`, `policy/DefaultPolicies`, `policy/PolicyField`s, sentinels `Ttl`, `RefreshWindow`, `Concurrency`); assembly (`CoCacheFactory`, `CacheLayers`, `Locks`, `PolicyReport`—starter and libraries use it; direct `runtime.create` is "unlayered"); proxy (`proxy/CacheProxies`, only via `CoCacheFactory.create(type, spec)`); test helpers (`InMemoryBackend`, `ManualClock`). L2 is always Caffeine (not an SPI).
- `cocache-redis`: Lettuce-native backend (`RedisScripts` Lua/wire format, `TokenReleaser` async token release, `StoreEvictionRisk` eviction checks).
- `cocache-spring`: Spring Cache/tx integration (`CoCacheSpringCacheManager`, `TransactionalInvalidator`, `OpenTransactions`, `TransactionNestingListener`, `CacheNameContributor`).
- `cocache-spring-boot-starter`: 3-layer config (`cocache.defaults` below declaration, `cocache.overrides` only tightens, `cocache.caches.[name]`) merged field-by-field in `PolicyLayering`, parsed in `ConfigValues` (`docs/architecture.md` §10.2); `DeclaredCaches`, `CoCacheSpringCacheAutoConfiguration`, `TransactionNestingRegistrar`.
- Stores run protocol only: TTL, jitter, negative caching, refresh windows, tokens come from engines; stores see relative `Duration?` (`null` = never expires), never a policy (I-13).
- `cocache-test`: **published** TCK (`src/main` is public API for third-party backends).
- `cocache-example`: example app + smoke test.

## Invariants that "simple" refactors break

Read `docs/architecture.md` before changing coherence, storage, codec, proxy, or Spring wiring; update it in the same PR on behavior changes. Normative IDs live in §15; test mappings in Appendix A.

- **Fence every fill (I-1, I-C).** Fills hold a token taken *before* reading (L1 lease/refresh token; L2 stamp). Writers (`invalidate`, `put`, set writes) bump the stamp and evict L2 *before and after* L1 writes. Only L1-reading paths fill L2; writers never write L2. Version-advancing fills count as writes on their own node.
- **L1 miss ≠ negative entry (I-2).** Absent key, lease placeholder (`L`), and version-keeping eviction (`E`) are misses; negative entries exist only as state `M`.
- **Read path never deletes unconditionally (I-3, I-L).** Reclaim unreadable content only by fingerprint compare (`reclaim`) and only when the read has a source; sourceless reads fail with `CacheReadException` and keep it. `RECLAIM` refuses versioned, digest-segment, and `E` entries. Newer formats and unknown must-understand flags are neither reclaimed nor written back.
- **Release every token (I-F).** Release the lease if loader, `ttlOf`, or codec throws or load is rejected. On token-bearing L1 failures (`read`, `reclaim`, `fill`, `release`) except pre-write rejection, the store releases asynchronously without waiting and retries with backoff (`TokenReleaser`; stale `RELEASE` is a no-op). Stores never report faults as `CancellationException`. Core never cancels L1 calls: every variant calls suspending `L1Store` in `NonCancellable` (`uncancellable`), so interrupts never reach the store, rejected dispatches never cancel in-flight calls, and cancelled coroutines release tokens at the next suspension point. Never return a token-carrying result via a coroutine return value (cancellation drops it).
- **Explicit expiry on L1 state changes (I-8).** Lease/negative lifetimes never leak into new values. In-place token edits (granting refresh token or lease on `E`, `RELEASE`, version-refused `FILL` clearing token) keep old expiry.
- **`SingleFlight` deregisters before publishing (I-5).** Read-your-writes relies on this order. Same-thread reentry on a key fails fast; batches finish own keys before waiting on others.
- **Loader and continuation threads (I-6).** Sync API runs loaders on caller's thread; async/suspending views run blocking loaders on runtime's executor. Futures wrap I/O only: continuations never run on completing threads (never on Lettuce event-loop threads).
- **Runtime owns stateful components (I-11).** Pass specs and stateless functions to `runtime.create`/`CoCacheFactory`, never L2, store, or connection.
- **L1 connections and timeouts (I-12).** Reach primaries only; reject commands while disconnected (no buffered replay of failed `put`). On timeout, `RedisConnections` completes the outermost command from `StatefulConnection.dispatch` (in Cluster, `ClusterCommand`, whose `isDone` ignores inner `AsyncCommand`) so timed-out scripts are never written later. Interrupts never reach the store; remaining blocking waits (atomic-broadcast/channel probes, `INFO`, subscribe, heartbeat) ignore interrupts and keep the flag.
- **Proxy never wraps exceptions (I-14).** Callers see original exceptions, except JDK proxy's rule: undeclared checked exceptions arrive as cause of `UndeclaredThrowableException`.
- **Role-safe operations only (I-A).** Derived (`Cache`, `VersionedCache`) hold rebuildable copies; authoritative (`Store`, `VersionedStore`, `SetStore`) hold the only copy without a loader. Never add unsafe methods or throwing API defaults.
- **Sourceless L1 faults are `Unknown` (I-B).** Never written to either layer or broadcast; `unknownRead = ABSENT` converts only on return. Sourced reads see `Unknown` only under explicit `readFailure = THROW`.
- **Set-element writes only on `SetStore` (I-10).** Authoritative sets only (no loader). Source-owned sets use `Cache<K, Set<E>>` with `invalidate`.
- **Wire format frozen within major version (I-9, I-L).** Covers key layout (namespace charset, `!` internal keys), scalar header/segments (flags, version, SHA-256 digest, extension TLVs), states `V`/`M`/`L`/`E`, set fields, invalidation frame, channel names. New must-understand segment/flag/state ships in 2 phases within 8.x (readers first, writers once all instances read it). Unreadable invalidation frames reset channel subscribers and are never dropped.
- **Hit-path changes need numbers (I-15).** Run `scripts/jmh-compare.sh` against base at 1 and 8 threads (default 5 rounds, `/tmp/cocache-jmh.lock`, never fetches base ref; method in `docs/architecture.md` §14), include `l2HitMixed`, and paste its table into the PR. 8-thread variance is ~±4% on one machine; don't conclude from smaller deltas.

## Tests

- Use JUnit 6, MockK, fluent-assert (`import me.ahoo.test.asserts.assert`, `x.assert()…`): `assert()` accepts nullable receivers; no `isTrue {}` (use `.withFailMessage { … }`); prefer `requireNotNull(…)` to `!!` chains; never use AssertJ `assertThat()` except `assertThat(context)` on Spring `ApplicationContextRunner` in starter tests and `Offset.offset(n)` as an argument.
- New implementations must pass the `cocache-test` TCK:

  | Implement | Extend |
  |-----------|--------|
  | `CoherenceBackend` (L1 + invalidation channel) | `BackendProtocolSpec` |
  | Real engines (2 runtimes, 1 backend) | `EngineSpec` (`Cache`, `Store`), `VersionedSpec` (`VersionedCache`, `VersionedStore`), `SetEngineSpec` (`SetStore`) |
  | Cross-node interleavings & counts (3 runtimes); L1 faults | `MultiNodeSpec`, `FaultSpec` (override `disconnect()` and `commandCancellation()` if backend has connections) |

  Every spec declares `expectedCapabilities` (no default) and fails closed if store accessors differ; capability-gated cases skip only for undeclared capabilities. `HookedBackend` wraps any backend for faults/races; expiry is millisecond-precise (no drift offset).
- Redis tests use `RedisTestSupport`: standalone (`SPRING_DATA_REDIS_HOST`/`SPRING_DATA_REDIS_PORT`, default `localhost:6379`) or Cluster (`SPRING_DATA_REDIS_CLUSTER_NODES`), `shiftTtl` for time, `killPubSubConnections` for reset. Stall commands via `RedisTestSupport.pausable()` + `pause`—never send server-wide `CLIENT PAUSE` (shared Redis breaks parallel tasks' 2 s timeouts). `subscribe` returns only after ack and `onReset`.
- Concurrency tests:
  - Orchestrate races with latches, never sleeps; await a `finished` latch so dead background threads fail; assert cross-instance effects by polling with timeout.
  - `MultiNodeSimulationTest` searches cross-node interleavings (seeded, test scheduler + virtual time, checked against source commit history; replay via `-PsimSeed`). Engine deadlines must use runtime `Ticker`, never `System.nanoTime()`.
  - `*LincheckTest` (`./gradlew :cocache-core:lincheck`): `CoherentEngineLincheckTest`, `EngineOperationsLincheckTest` (extra scenarios in `EngineWritesLincheckTest`), `ExternalSourceLincheckTest`, `StoreLincheckTest`, `VersionedCacheLincheckTest`. Add a targeted scenario when fixing a single-node race.
- Every fixed defect gets a reproducing test (same-node races in `EngineSpec` are the model).
- Coverage is an aggregate gate across modules (TCK excluded): untested branches can fail `check` even when all tests pass.

## Code style

- Detekt (`config/detekt/detekt.yml`): `MaxLineLength` 300, `ArgumentListWrapping` 120 (wrap long multi-arg calls like `log.warn(e) { … }`). Per-source-set `detektMain`/`detektTest` are outside `check` with a different config; not the gate, but don't add findings.
- Kotlin compiles with `-Xjsr305=strict` and `-jvm-default=enable` (interface method with body = Java default method, binary-compatible).
- Every source file and build script requires the Apache-2.0 header (`checkLicenseHeader`); copy from a neighboring file.
- Write comments and KDoc in Chinese.

## Boundaries

- ✅ Run `./gradlew check` with Redis up before committing.
- ✅ Update `docs/architecture.md` and wiki (en + zh) in the same PR as a behavior change.
- ⚠️ Ask first before adding a dependency, changing a `cocache-api` interface, or changing a wire format.
- 🚫 Never push to `main`. Work on `<type>/<short-description>`; changes land as squash-merged PRs with Conventional Commit titles.
