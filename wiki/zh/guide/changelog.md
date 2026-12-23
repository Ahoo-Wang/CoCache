---
title: 更新日志
description: CoCache 版本发布历史和重要变更。
---

# 更新日志

## v8.3.1（当前版本） {#v8-3-1}

**模块组：** `me.ahoo.cocache` · 发布于 2026-12-23 · 修订版本：修复过载下回源许可泄漏、Pub/Sub 重新订阅被拒绝后收不到失效、`degrade-on-error` 绕过加载上限、多事务管理器嵌套事务，以及 Spring/JPA/JDBC 提交结果未知时推迟的 `@CachePut` / `@CacheEvict(allEntries = true)` 处理（#1064、#1066、#1067），并包含 skills 问题反馈入口（#1063）以及构建、CI 与依赖更新（#1037、#1047、#1049–#1051、#1065、#1068–#1070）。仅在 `cocache-spring` 中新增一个公开类（`TransactionNestingListener`），`cocache-api`、线格式与频道都不变，8.3.1 实例可以与 8.3.0、8.2.x、8.1.x、8.0.x 实例共用 Redis，逐台升级。有两处修复改变了可能察觉到的行为：`/actuator/health/cocache` 现在在 `pubsub` 与 `sharded` 两种模式下都以 `Unconfirmed subscriptions: …`（原为 `Unconfirmed sharded subscriptions: …`）报告未确认的订阅（[详情](#v8-3-1-resubscribe)）；开启 `cocache.spring-cache.degrade-on-error: true` 时，被限流（`SourceLoadRejectedException`）或超时（`SourceLoadTimeoutException`）的加载现在抛出异常，不再放行直接执行被注解的方法（[详情](#v8-3-1-degrade-on-error)）。

### 修复：过载时不再丢失回源许可 {#v8-3-1-load-permits}

- 设置了 `load-max-concurrent` 时，许可交给等待中的加载的同一刻，它的 `load-acquire-timeout` 恰好到期，这个许可就永久丢失。持续过载时许可逐个泄漏，直到这个缓存拒绝所有加载，过载结束之后也不恢复，只能重启。现在与到时同时到达的许可算取得，与取消同时到达的先归还。（#1064）

### 修复：重新订阅被拒绝之后不再收不到失效 {#v8-3-1-resubscribe}

- 订阅连接断开之后，Lettuce 用一条命令重新订阅它的全部频道，被拒绝时只记录日志。这时连接上没有任何订阅，却照样应答 `PING`：实例从此错过所有失效，健康检查仍是 `UP`。Redis Cluster 的 `sharded` 模式下，一条节点连接上有两个以上不同槽的频道时，每次重连都会如此（`CROSSSLOT`）；默认的 `pubsub` 模式下，需要恰好在那一刻被拒绝，如长时间运行的脚本期间的 `BUSY`。现在断开的连接上的每个频道都算未确认，直到 Redis 确认它：每次得到 `PONG` 的心跳清空它的 L2 副本，并单独重新订阅。
- `sharded` 模式下，Lettuce 跟随 `MOVED` 应答、经一条 CoCache 没有监视的连接订阅时，也会如此：目标是刚加入集群的主节点，或 `MOVED` 给出的地址与客户端拓扑视图中的不同（如设置了 `cluster-announce-hostname`，`MOVED` 仍给出 IP）。这条连接断开，或被拓扑刷新关闭之后，其上的频道再也收不到失效。现在心跳会一直重新订阅这些频道，直到由它监视的连接确认。
- **行为变更：** 订阅尚未确认期间，`/actuator/health/cocache` 现在在 `sharded` 与 `pubsub` 两种模式下都报告 `DOWN`，详情文本为 `Unconfirmed subscriptions: …`（原为仅限 `sharded` 模式的 `Unconfirmed sharded subscriptions: …`）。若监控或告警匹配旧文本，请同步更新。（#1064）

### 修复：`degrade-on-error` 不再绕过加载的上限 {#v8-3-1-degrade-on-error}

- **行为变更：** 开启 `cocache.spring-cache.degrade-on-error: true` 时，`DegradingCacheErrorHandler` 原来放行 CoCache 缓存的全部读取失败，由 Spring 直接执行被注解的方法。对 `@Cacheable(sync = true)`，这包括被 `load-max-concurrent` 拒绝的加载（`SourceLoadRejectedException`）与超过 `load-timeout` 的加载（`SourceLoadTimeoutException`），Redis 故障期间数据源因此失去保护。现在只有这个缓存自己的 Redis 读取失败（`CacheReadException`）会降级；被限流或超时的加载、不合法的 key、声明的 loader 失败，以及方法体读取另一个缓存失败，现在会抛出异常（或交给已配置的 `CacheErrorHandler`），与未开启 `degrade-on-error` 时相同。
- 没有数据源的读取（`Store`，或外部来源的 `Cache` 上不带 loader 的读取）不再继承它合并到的、别的调用方的加载失败：那次加载失败、被拒绝或超过 `load-timeout` 时，它自己读 Redis，而不是抛出那次加载的异常。（#1064）

### 修复：多个事务管理器的事务相互嵌套 {#v8-3-1-nested-managers}

- 在另一个事务管理器的读写事务中开始的事务看得到外层未提交的数据，它的缓存操作却随内层结束。外层回滚之后，未提交的值留在 Redis 中直到 `ttl`；失效也可能早于外层的提交执行，被并发的读取抵消。现在失效在外层结束之后再执行一次，外层回滚时失效内层加载的内容，内层的 `@CachePut` 改为失效它的 key，不写入可能来自未提交数据的值。starter 为应用上下文中的全部事务管理器接好这一机制，只有一个时什么也不做。见[在事务中失效](./freshness.md#transactions)。
- 新增公开 API：`cocache-spring` 的 `TransactionNestingListener`，供不用 starter 的应用使用。（#1064）

### 修复：提交结果未知时，`@CachePut` 改为失效它的 key {#v8-3-1-unknown-commit}

- 提交抛出异常、数据库却可能已经提交时（例如应答到达之前连接断开），CoCache 直接丢弃这个事务中推迟的 `@CachePut`，也不失效它们的 key。如果数据库其实已经提交，缓存一直返回旧值，直到 `ttl`。现在失效这些 key，下一次读取加载数据库中实际的值。推迟的 `@CacheEvict(allEntries = true)` 在这种情况下现在也会执行。
- Spring 把提交失败报告为回滚时同样如此：`JpaTransactionManager` 加 Hibernate 的提交失败都这样报告，`JdbcTransactionManager` 在随后的回滚成功时这样报告。提交真的失败时（如约束冲突）现在会多失效一次。没有尝试提交的回滚仍然丢弃两者。
- 不用 starter 时，如果事务第一次用到 CoCache 可能是在另一个同步的 `beforeCommit` 中，只有一个事务管理器也要登记 `TransactionNestingListener`。见 [Spring Cache](./spring-cache.md#transactions)。（#1066、#1067）

### 改进：文档、构建、CI 与依赖更新 {#v8-3-1-misc}

- **Skills 反馈入口**：在 `skills/` 与 `CONTRIBUTING.md` 中新增专用 GitHub Issue 表单及指引错误反馈链接。（#1063）
- **构建与 CI**：将 Gradle 与 Kotlin daemon 堆内存提升至 2 GB（`org.gradle.jvmargs`），将 `:cocache-example` 与已发布库的 Kotlin 2.2 API/语言/标准库兼容下限对齐，并在 Dependabot Pull Request 上跳过 Codecov 上传。（#1068、#1069、#1070）
- **依赖更新**：升级 Kotlin 至 `2.5.0`（已发布库仍按 Kotlin `2.2` 兼容下限编译）、Gradle 至 `9.9.4`、Node 至 `26.15.1`、pnpm 至 `12.30.1`、Python 至 `3.15.3`，以及 wiki 的 `es-toolkit` 至 `1.54.0`。（#1037、#1047、#1049、#1050、#1051、#1065）

## v8.3.0 {#v8-3-0}

**模块组：** `me.ahoo.cocache` · 发布于 2026-12-15 · 次版本：新增 `Store.getRemoteWithDigest` / `ConditionalGet.Current<V>` 与 `CacheFailures.recoverTransient` / `recoverTransientCompose`，停止已发布库元数据向外泄漏内部 BOM，并包含核心引擎、Redis 后端、Spring Boot starter、示例应用、文档与依赖更新等多项修复与改进（#1045–#1060）。仅向后兼容地新增公开 API，线格式与频道都不变，8.3.0 实例可以与 8.2.x、8.1.x、8.0.x 实例共用 Redis，逐台升级。

### 新增：`Store.getRemoteWithDigest` 与 `ConditionalGet.Current<V>` {#v8-3-0-get-remote-with-digest}

- **`ConditionalGet.Current<V>`（`cocache-api`）**：新增由 `ConditionalGet.Present<V>` 与 `ConditionalGet.Absent` 实现的密封父类型（不含 `Unchanged`），支持完备的二分支 Kotlin `when` 与 Java 21 `switch`，同时保持既有三分支 `ConditionalGet<V>` 匹配的源码与二进制兼容。
- **`Store.getRemoteWithDigest(key)`**：覆盖 `Store`、`AsyncStore`、`SuspendingStore` 以及 `@CoCache` 接口代理派发，让读-改-写调用方直接读取当前 L1 值与 SHA-256 摘要，无需向 `getIfChanged` 传入 `ifNoneMatch = null` 或处理不可达的 `Unchanged` 分支，同时保持能力校验与 `CacheReadException` 错误上报（`operation = "getRemoteWithDigest"`）。见[条件写入](./store.md#conditional-writes)。（#1060）

### 新增：`CacheFailures.recoverTransient` 与 `recoverTransientCompose` {#v8-3-0-recover-transient}

- **`CacheFailures` 辅助方法（`cocache-core`）**：新增 `recoverTransient`（覆盖 Kotlin 同步与 `suspend` 的 `@JvmSynthetic inline` 重载、Java 同步 `Supplier` / `Function` 重载及异步 `CompletionStage` 重载）与 `recoverTransientCompose`（返回 `CompletionStage` 的异步回退）。
- **聚焦暂时性故障恢复**：先解包 `CompletionException` / `ExecutionException` 链再调用 `CacheFailures.isTransient` 判断，让非暂时性错误（`Error`、`CancellationException`、`InterruptedException`、`ForeignFormatException`、loader 自身异常等）原样传播，不再需要宽泛的 `catch (Exception)`。见[读取：存在、不存在与未知](./caches.md#unknown)。（#1059）

### 变更：已发布库元数据不再泄漏内部 BOM {#v8-3-0-publication-metadata}

- **精简 `.pom` 与 `.module` 元数据**：不再通过 `api(platform(...))` 从已发布库向外导出 `cocache-dependencies`，避免下游构建继承 `spring-boot-dependencies` 或内部测试/检查约束（`fluent-assert-bom`、`mockk`、`lincheck`、`detekt-formatting`、`springdoc`）。各已发布库的依赖均输出精确解析版本（`kotlin-stdlib` 2.2.21、`kotlinx-coroutines-core` 1.10.2，保持 Spring Boot 4.0–4.2 兼容）；`cocache-bom` 与 `cocache-dependencies` 发布保持不变。
- **CI 加固**：将 `-PtestJavaVersion` 与 JUnit 发现告警提升扩展到 `:cocache-example:test`，并将 Detekt `autoCorrect` 在 CI 环境下默认设为 `false`（本地仍为 `true`）。（#1056）

### 修复：核心引擎取消、指标、分配与亚毫秒时长 {#v8-3-0-core}

- **取消检查与加载指标顺序**：`ensureNotInterrupted()` 现在在内联模式短路前检查协程取消状态（`ensureActive()`），`SourceCalls.guardedLoad` 在获取并发许可与记录加载耗时前执行该检查；`CoherentEngine.refreshThrough` 遇到关闭后的致命故障时立即中止，不再回退到 `loadThrough`。
- **`SetEngine` `misses` 指标对齐与 L2 命中分配**：将 `SetEngine` 的 `misses` 统计与 `CacheMetrics` / `CacheCounters` 对齐（在合并前、key 校验后按 key 统计 L2 未命中，覆盖同步/异步/挂起视图与 `getAll`），为 `value == null` 保护 `recordEntryTtl`，并预分配跨视图复用的命中路径 lambda。
- **误报 `refreshSkipped` 与其它清理**：`FillOutcome.ADVANCED` / `UNKNOWN` 条目与无数据源缓存不再安排 `refreshAt` 或误增 `refreshSkipped`；`SingleFlight.SourceInterrupts.exit(null)` 清理 `ThreadLocal`；`CoherentEngine.putsOf` 先完成批量值编码再调用 `ttlOf`；在 `MultiNodeSimulationTest` 中补充异步带版本乱序/故障仿真覆盖。（#1052）
- **亚毫秒 `Duration` 截断归零**：防止正的亚毫秒时长在 `RetryPolicy.backoff`、`InvalidationRetrier.schedule`、`SourceCalls.acquirePermit`、`CachePolicy.valueTtl()`、`TtlRules.fillTtl`、引擎与 `InMemoryBackend` 中静默截断为 `0 ms`，同时保持 `Duration.ZERO` 语义不变。（#1058）

### 修复：Redis 时钟回拨、分片心跳、驱逐检查、关闭路径与 `JacksonCodec` {#v8-3-0-redis}

- **抗时钟回拨的租约与刷新抢占**：`READ` Lua 脚本对 `E` 租约与 `V` 刷新令牌改用 `not (held >= 0 and held <= ttl)`，使 NTP 回拨或 `NaN` 时间戳下仍可安全抢占，不再返回大于 `lease.ttl` 的剩余时间。
- **分片 Pub/Sub 心跳健康状态**：当存在仍处于 `unconfirmed` 的活跃订阅时，`ShardedInvalidationChannel` 报告不健康并在重新确认后自动恢复，且不干扰健康分片。
- **单 key `fill` 拒绝异常映射**：单 key `RedisL1Store.fill` 现在与 `write()` 一致，将同步派发拒绝映射为 `L1RejectedException`。
- **并发 Cluster `maxmemory-policy` 检查与空白策略拒绝**：并发查询 Cluster 所有主节点（受单次 `commandTimeout` 约束），并在 `maxmemoryPolicyOf()` 与 `StoreEvictionRisk.assess()` 中拒绝空白策略值。
- **稳健的 `close()` 路径**：`RedisBackend` 与 `RedisConnections` 在某一步清理失败时仍会关闭其余自有连接、客户端与 Netty 资源，并将次生清理异常附加为 suppressed 异常。
- **脚本与编解码效率**：`VERSIONED_STATE` 改用 `GETRANGE` + `STRLEN` 仅读取头部，`RECLAIM` 改用 `HKEYS` 计算哈希指纹而非 `HGETALL`，`decodeScalar` 在截断的格式 2 `V` 上保留 `refreshGranted`，`Subscription.close()` 保证幂等，且 `JacksonCodec` 预缓存 `ObjectReader`。（#1053）

### 修复：Spring 分层策略、配置校验、驱逐检查快照与 Actuator 端点 {#v8-3-0-spring}

- **按不等式拆分的刷新窗口钳位（`PolicyLayering`）**：将全局/按缓存的刷新窗口冲突检查分别限定在 `{REFRESH_WINDOW, LOCAL_MAX_AGE}` 与 `{REFRESH_WINDOW, TTL, TTL_JITTER}` 内，无匹配定制器时跳过中间草稿构建，并在 `fillModes == null` 时按规则上报/校验事务填充配置键。
- **绑定期校验与宽松绑定**：`CoCacheProperties.caches` 在绑定期对仅大小写不同的缓存名快速失败（`Locale.ROOT`）；`storeEvictionCheckInterval` 与 `invalidateBatchSize > 0` 在绑定期校验；`cocache.metrics.local-hits` 通过 Spring Boot `Binder` 支持宽松绑定（`local-hits` / `localHits`）。
- **`StoreEvictionCheck` 原子快照与 `AnnotatedCacheFactory`**：通过不可变原子 `Snapshot` 发布驱逐结论（保持 Redis I/O 在 `stateLock` 之外），失败时清理 `checkedOnCreation`，避免驱逐检查提前实例化延迟编解码器，并检测权威存储上的 `<K, Versioned<V>>` / `<K, Set<E>>` loader。
- **Actuator 与错误处理器日志**：`CoCacheEndpoint` 将非法 key 引起的 `IllegalArgumentException` 转为 HTTP 400（`InvalidEndpointRequestException`）而非 500；`DegradingCacheErrorHandler` 始终以 `WARN` 级别记录日志（开启 `DEBUG` 时在 `WARN` 日志中附带堆栈）。（#1055）

### 改进：示例 WebFlux 控制器、文档与依赖更新 {#v8-3-0-misc}

- **非阻塞示例控制器**：将 `cocache-example` 的 WebFlux 控制器迁移为非阻塞的 `suspending()` 视图与 `Mono` `@Cacheable`，并统一使用默认 `cocache:` `keyPrefix`。（#1057）
- **文档、skills、TLA+ 规约与 `jmh-compare.sh`**：同步中英文 wiki、`docs/architecture.md`、agent skills、TCK KDoc 与 `docs/spec/CoCache.tla`，并加固 `scripts/jmh-compare.sh` 的模块目录解析。（#1054）
- **依赖更新**：升级 `org.graalvm.buildtools.native` 至 `1.1.21`、`org.jetbrains.dokka` 至 `2.3.1`、`renovatebot/github-action` 至 `v48.0.2`。（#1045、#1046、#1048）

## v8.2.1 {#v8-2-1}

**模块组：** `me.ahoo.cocache` · 修订版本：包含核心引擎、Redis 后端与 Spring 集成中的 23 处缺陷修复（#1040–#1043）以及依赖更新。API、线格式与频道都不变，8.2.1 实例可以与 8.2.0、8.1.x、8.0.x 实例共用 Redis，逐台升级。

### 修复：核心引擎并发、围栏、只读检查与墓碑预刷新 {#v8-2-1-core-engine}

- **`CacheRuntime.close()` 与异步派发竞态**：`AsyncContext.runAsync` 现在在开始执行前检查协程取消状态（`ensureActive()`），防止 `close()` 返回之后异步或挂起写入与租约获取仍然启动。
- **`SingleFlight` 批量读取的失败与重入隔离**：批量读取现在将成功 key 的结果发布给合并等待的 follower，仅让失败的 key 抛出错误（同时仍向批量调用方抛出首个失败）。注册调用前先检查全部 key 的重入情况，注册中途取消时唤醒 follower 重试，不再因其他 key 的错误连带失败。
- **`InvalidationRetrier` 关闭竞态**：协调任务注册、关闭排空与取消归属，避免并发 `close()` 与重试执行或拒绝时重复触发 `onGiveUp`、`pending` 变为负数或静默丢失重试。
- **`VersionedCache` 墓碑预刷新**：墓碑条目（`Versioned(null, v)`）不再安排 `refreshAt`、触发提前刷新或误增 `refreshSkipped`。
- **只读检查与过早的 TTL / 截断记录**：写入方法现在先校验 `requireWritable()`，再执行空输入短路、key 校验、编码与 TTL 计算；`ttlOf`、`perCall` 与 `recordEntryTtl` 延后到可写性、非空输入、key 校验和编码全部通过后再执行。
- **L1 故障下批量读取的待失效 key 处理**：在 `readFailure = THROW` 或外部源缓存下 `readAllRemote` 失败时，仅将远端读取的 key 标记为未应答，待失效的 key 仍正常绕过 L1 完成读取。
- **批量回收的中断处理**：`reclaimAll` 遇到 `InterruptedException` 或关闭后的异步故障时立即中止，不再发出额外的 `RECLAIM` 或 `RELEASE` 调用。
- **`unknownRead = ABSENT` 下的 `VersionedStore.getVersioned`**：与设计约定保持一致，`UnknownReadMode` 不作用于带版本读取。（#1040）

### 修复：策略、接口代理与重试退避 {#v8-2-1-core-policy-proxy}

- **`CachePolicy.Builder.tombstoneTtl(Ttl.FOREVER)`**：`Ttl.FOREVER` 现在按 L1 永不过期持久化，不再回退为 `valueTtl()`，同时保持校验与报告一致。
- **`suspend` 默认代理方法的受检异常**：`DefaultMethods.invoke` 与 `ViewHandler.forward` 现在直接用原始异常恢复末尾的 `Continuation`，避免 JDK 代理将受检异常包装成 `UndeclaredThrowableException`。
- **通配 `Continuation<*>` 校验**：接口代理校验现在明确以 `IllegalStateException` 拒绝上界与无界通配的 `Continuation` 返回类型。
- **`RetryPolicy` 指数退避位移溢出**：指数退避计算在封顶前避免位移溢出。（#1041）

### 修复：Redis 协议、分片 Pub/Sub、超时取消与驱逐检查 {#v8-2-1-redis}

- **不存在 key 上的 `RECLAIM`**：`RECLAIM` Lua 脚本在 key 不存在（`kind == 'none'`）时立即返回 `0`，避免不存在的 key 误匹配空标量指纹并获取租约。
- **`ShardedInvalidationChannel.ping()` 自抑制异常**：多个分片共享同一个超时异常实例时避免将其添加为自身的 suppressed 异常，确保故障分片正常断开而不抛出 `IllegalArgumentException`。
- **`NOSCRIPT` 回退与超时取消竞态**：协调 `NOSCRIPT` 回退派发与命令取消，确保已超时的脚本绝不会派发未被取消的 `EVAL` / `EVAL_RO` 回退命令。
- **分片重订阅后清理陈旧节点标记**：重订阅确认后清除 `staleNodes` 中的对应记录，避免后续真正的槽迁移 `sunsubscribed` 通知被误判为过期回执。
- **无主节点时的 Cluster `maxmemory-policy` 检查**：Cluster 没有 `UPSTREAM` 分区时 `maxmemoryPolicies()` 抛出异常，`StoreEvictionRisk.assess()` 将空策略映射视为不可读，确保检查 fail closed 或回退到 `assume-maxmemory-policy`。
- **`RedisBackend` 初始化失败资源回收与亚毫秒 `heartbeat`**：后端初始化失败时释放已创建的自有客户端资源、频道、连接与心跳；正的亚毫秒 `heartbeat` 间隔向上钳位至至少 1 ms，避免调度抛出 `IllegalArgumentException`。（#1042）

### 修复：Spring 事务集成、驱逐检查与分层配置 {#v8-2-1-spring}

- **`StoreEvictionCheck.evaluateCreation` 结论污染**：启动后被拒绝的权威存储创建不再在抛出异常前修改 `assessed` 与 `verdict`，防止 `/actuator/health/cocache` 永久报告被拒绝的缓存。
- **`TransactionalFillObserver` 提交后填充门控**：事务离开 `OPEN` 阶段后，后续 `afterCommit` 回调或完成补偿阶段的读取不再被误判为事务内私有加载。
- **`CoCacheSpringCache.evictIfPresent` 重复失效**：分别处理 `OPEN`、`COMPLETING` 与 `COMPLETED` 阶段，避免 `evictIfPresent` 触发重复的 L1 失效或重复的错误处理器回调。
- **解锁 `key-prefix` 时的 `WARN` 日志**：在 `cocache.caches.[name].unlock` 中解锁库锁定的 `key-prefix` 时按文档输出 `WARN` 警告。
- **亚毫秒 `store-eviction-check-interval`**：正的亚毫秒间隔在调度前钳位至至少 1 ms，避免启动时抛出 `IllegalArgumentException`。（#1043）

## v8.2.0 {#v8-2-0}

**模块组：** `me.ahoo.cocache` · 次版本：启动时的驱逐检查不再因一次慢应答失败、评审发现的七个修复、按 Spring Boot 4.2.0 构建，以及 Spring Boot 4.2 上的 Redis Cluster 用户需要的修复。只新增一个公开方法（`RedisBackend.readMaxmemoryPolicies()`）、不删除任何内容；线格式与频道都不变，8.2.0 实例可以与 8.1.x、8.0.x 实例共用 Redis，逐台升级。有两处修复改变了可能察觉到的行为：解码为 `null` 的内容现在让没有数据源的读取失败，而不是读作不存在（[详情](#v8-2-0-null-decode)）；按缓存的条目消除了 `defaults` 引起的冲突时，未锁定的刷新窗口现在保留（[详情](#v8-2-0-per-cache-window-repair)）。

### 修复：一次慢应答不再让启动时的驱逐检查失败 {#v8-2-0-eviction-check-retry}

- 有权威缓存时，starter 在启动时读取 Redis 的 `maxmemory-policy`。这次读取只做一次、以 `command-timeout` 为限，超时就让启动失败，信息只建议授予 `+info`，也没有 cause。许多 JVM 在一台机器上同时启动、客户端没能及时处理应答时就会这样，尽管 Redis 是健康的。现在读取超时、连接失败或遇到暂时的应答（`LOADING`、`BUSY`、`TRYAGAIN`、`MASTERDOWN`、`CLUSTERDOWN`）时会重试，至多 5 次，间隔 0.5、1、2、2 秒；Redis 拒绝 `INFO` 不重试。检查仍然 fail closed：重试之后仍读不到策略时启动失败，同以前一样。信息说出发生了什么：超时就说超时，拒绝 `INFO` 才说是权限问题，并以最后一次的失败为 cause。启动之后经 starter 创建权威缓存时同样如此；周期重读仍只读一次。（#1009）
- 新增公开 API：`RedisBackend.readMaxmemoryPolicies()`，读不到时抛出原因，而不是像 `maxmemoryPolicies()` 那样返回 `null`。

### 修复：`Store` 读到带版本段的内容时拒绝，即使摘要正确 {#v8-2-0-store-versioned-digest}

- `Store` 读到同时带版本段和正确摘要段的值时曾当作正常的值：`get`、`getAll`、`lookup`、`lookupAll` 与 `lookupRemote` 返回它并填入本地副本，`inspect` 显示 `VALUE`，而 `getIfChanged` 却拒绝同一个条目。这样的值属于共用 namespace 的 `VersionedStore` 或 `VersionedCache`。现在每种读取都以 `CacheReadException` 失败并保留条目，`inspect` 显示 `UNREADABLE`，与不带摘要段的带版本值一样。`VersionedStore` 照常读取它。（#1001）

### 修复：解码为 `null` 的载荷是读不懂的内容，不是不存在 {#v8-2-0-null-decode}

- 编解码器把存储的值解码为 `null`（Jackson 解码 JSON `null` 时就是这样）时，`Store` 曾把这个存在的条目报告为不存在：`get` 返回 `null`，`lookup` 返回 `Absent` 并留在本地副本，`getIfChanged` 返回 `Present(null)`，而 `putIfMatch(key, null, …)` 却与存储的摘要冲突。`VersionedStore` 把它读成墓碑，`SetStore` 把 `null` 成员放进集合。现在这样的内容按无法解码处理：没有数据源的读取以 `CacheReadException` 失败并保留条目，有 loader 的缓存回收并重新加载。（#997）

### 修复：畸形的失效帧重置频道 {#v8-2-0-malformed-frames}

- `InvalidationFrame.decode` 曾接受两种畸形帧而不是拒绝：不是合法 UTF-8 的 key 按替换字符解码，失效落到另一个 key 上；溢出 `Int` 的计数或长度（如 `80 80 80 80 10`，即 2^32）被截断，帧可能被当作空的探测帧。两种情形下频道都不重置，旧的本地副本保留到 `local-max-age`。现在两者都抛出 `IllegalArgumentException`，频道重置订阅者，与其它读不懂的帧一样。CoCache 自己的编码器从不写出这样的帧；key 中合法的 U+FFFD 照常解码。（#995）

### 修复：CacheManager 的别名不再绕过 Spring Cache 的启动检查 {#v8-2-0-cache-manager-alias}

- 启动检查跳过指定了其它 `cacheManager` 的缓存操作。指定 `cocacheCacheManager` 的 Spring 别名的操作曾同样被跳过，尽管它进入的是同一个管理器：不带 `sync = true` 的 `@Cacheable` 通过了 `require-sync=true`，指向 `Store` 的操作要到第一次调用才以“Cannot find cache”失败。现在 `cocacheCacheManager` 的别名与原名同样检查。（#999）

### 修复：别名替换作用域 Codec 时，AOT 与运行时一致 {#v8-2-0-aot-scoped-codec-alias}

- 同级的 Spring 别名把作用域代理 `Codec` 的名称重定向到别的 bean 时，运行时正确地忽略被替换的代理的隐藏目标，构建期的判断却仍按旧的代理定义把目标算作候选。`CoCacheAotProcessor` 于是以为有自定义 Codec，漏掉了值类型的 Jackson 绑定提示，原生镜像可能缺少 JVM 路径需要的反射元数据。构建期的判断现在先按别名换名（与 `getBean` 一致），且从不创建目标。（#998）

### 修复：按缓存的条目可以消除 `defaults` 引起的刷新窗口冲突 {#v8-2-0-per-cache-window-repair}

- starter 曾在 `cocache.defaults` 之后、定制器与 `cocache.caches.[name]` 之前检查一次刷新窗口。库锁定或固定的窗口与全局的 `local-max-age` 冲突时，创建缓存就在这里失败，尽管 `caches.[name].local-max-age`（或 `unlock: [refresh-window]` 加 `refresh-window: "off"`）让最终配置合法，信息还建议去改 `caches.[name]`。未锁定的窗口在这一步就被关闭，即使之后的层消除了冲突。现在只按全部层叠加之后的结果检查；前面那一步只为构建交给定制器的策略暂时关闭窗口。无效的最终配置照旧失败。（#996）

### 修复：加载被接管之后，重入自己 key 的 loader 同样快速失败 {#v8-2-0-reentry-after-takeover}

- 同步 loader 再读自己的 key 时快速失败，而不是死锁。但它的加载超过 `load.timeout`、被另一个线程接管并完成之后，这个 key 已没有登记的加载，而检查只在有登记的加载时运行：旧 loader 的读取成了新的 leader，又调用了一次数据源。现在注册之前先查本线程正在回源的 key（`get` 与 `getAll`），与加载有没有被接管无关。（#1000）

### 修复：Spring Boot 4.2（Lettuce 7.8）上的 Redis Cluster {#v8-2-0-lettuce-7-8-cluster}

- Spring Boot 4.2 管理的 Lettuce 7.8.0 在客户端断线时拒绝命令的配置下（CoCache 正是如此），发往 Cluster 节点连接仍在建立中的节点的命令立即被拒绝。Lettuce 按需建立节点连接，所以每个主节点的第一条命令都以 `Currently not connected. Commands are rejected.` 失败：创建第一个读写缓存失败，`sharded` 模式下订阅也失败。**CoCache 8.1.0 及更早的版本在 Spring Boot 4.2 加 Redis Cluster 上同样受影响**；单机与 Sentinel 不受影响。现在后端创建时就建立到每个主节点的节点连接（至多等待 `command-timeout`），按 host 与端口取得，正是 Lettuce 路由命令时使用的连接；`sharded` 模式的订阅先取得所属主节点的连接。命令连接的心跳现在探测的也是这些连接，它曾探测另一条按节点 id 取得、命令从不使用的连接。（#1023）

### 变更：按 Spring Boot 4.2.0 构建 {#v8-2-0-spring-boot-4-2}

- CoCache 8.2.0 按 Spring Boot 4.2.0 构建与测试（8.1.0 为 4.1.2）。它仍可在 Spring Boot 4.0 与 4.1 上运行：按这两条线管理的 kotlinx-coroutines 1.10.2 编译，CI 也在 Spring Boot 4.0 上运行它的测试。CoCache 不依赖 Spring Cloud，不限制应用的 Spring Cloud 版本（含 2026.0.0）。（#1022）

## v8.1.0 {#v8-1-0}

**模块组：** `me.ahoo.cocache` · 次版本：新增只读的 store。只新增公开 API、不删除任何内容；线格式与频道都不变，8.1.0 实例可以与 8.0.x 实例共用 Redis，逐台升级。写入方的行为有一处变化：[原子广播探测](#v8-1-0-probe)改为在第一个读写存储创建时执行。

### 新增：只读的 store {#v8-1-0-read-only}

- `Store`、`VersionedStore` 或 `SetStore` 可以在只读取它的实例上声明为只读：spec 的 `readOnly`（构建器的 `readOnly()`）、`@CoCache(readOnly = true)` 或 `cocache.caches.[name].read-only`。读取与失效照旧；每个写入在改变任何东西之前抛出 `UnsupportedOperationException`。Redis 上读取以 `EVALSHA_RO` / `EVAL_RO` 发出（Redis 7.0+），实例的 Redis 用户只需要对 key 的读权限（`%R~`），由 ACL 保证它无法改写唯一副本。创建这样的缓存时检查读权限（而不是发布权限），并指明缺少什么。见[只读实例](./store.md#read-only)与 [Redis 用户](../operations/index.md#read-only)。
- 新的 SPI 方法 `CoherenceBackend.readOnlyStore(keyspace)`，默认返回 `null`（不支持）。Redis 与内存后端实现了它，`HookedBackend` 转交它。`CacheAdmin.readOnly` 报告这项声明。
- `Cache` 与 `VersionedCache` 不能只读：它们读取时会写 Redis（回源的 lease、刷新令牌、填充）。

### 变更：原子广播探测在第一个读写存储创建时执行 {#v8-1-0-probe}

- `pubsub` 模式下，`RedisBackend` 原来在构造时检查脚本能否向另一个 slot 的频道发布。现在在创建第一个读写存储时检查，每个后端一次：只有只读缓存的实例从不执行它，它的只读 Redis 用户不在 `ACL LOG` 中留下拒绝。
- 对写入方的影响：探测超时现在让第一个读写缓存的创建失败，而不是让后端的构造失败，下一次创建重新探测。使用 starter 时两者都在启动时发生。第一个读写存储创建之前，`RedisBackend.atomicBroadcast` 读作 `false`；读取它从不探测、从不阻塞，新的 `RedisBackend.atomicBroadcastIfProbed` 在探测之前为 `null`。这期间健康检查的 `atomicBroadcast` 详情为 `not-probed`。

### 变更：订阅被拒绝时指明频道模式 {#v8-1-0-subscribe}

- ACL 拒绝对缓存失效频道的 `SUBSCRIBE` 时，创建缓存现在以指明要放行的频道模式（例如 `[&cocache:inv:*]`）的 `IllegalStateException` 失败，而不是 Redis 原样的 `NOPERM` 回复。

## v8.0.1 {#v8-0-1}

**模块组：** `me.ahoo.cocache` · 修订版本：修复审查 8.0.0 时发现的两个缺陷。API、线格式与频道都不变，8.0.1 实例可以与 8.0.0 实例共用 Redis，逐台升级。

### 修复：跨两个独立后端的事务 {#v8-0-1-transactions}

- 一个事务在两个独立后端上使用相同的 key 前缀、命名空间与 key 时，它们被当成了同一份数据。回滚时只失效第一个后端的填充，第二个后端留着未提交的值直到 `ttl`；提交时，对一个后端的 `evict` 会丢掉另一个后端推迟的 `put`。现在两者被区分开，各自失效、各自写入。同一个后端上的两个运行时仍是同一份数据：后登记的失效照旧取代更早的 `put`。（#977）
- 连接同一个 Redis 的两个后端对象被当作两份数据：回滚时各失效一次，但经其中一个登记的失效不取代经另一个推迟的 `put`。这样的部署应共用一个后端对象。

### 修复：超时的 Redis 命令先放弃，再通知调用方 {#v8-0-1-timeout}

- 命令由后端自己的计时器判定超时时（传给 `RedisBackend.of` 的客户端、Redis Cluster 客户端，或短于 `command-timeout` 的读取 `timeout`），调用方先得知超时，命令随后才被放弃。尚未写入 Redis 的脚本可能在这个间隙里写出，而调用方已经看到 `Command timed out`。现在先放弃命令，单条与批量相同。Redis 已经收到的命令仍可能执行：它的结果照旧是未知。（#974）

## v8.0.0 {#v8-0-0}

**模块组：** `me.ahoo.cocache` · 8.x 的第一个正式版本，是一次包含不兼容变更的主版本发布（[RFC 0005](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。它的代码就是 [8.0.0-rc.2](#v8-0-0-rc-2) 的代码，CoSec 与 Wow 在 rc.2 上跑通了各自的测试套件。8.x 不能与 6.x 在同一个 Redis 上同时运行：先停掉 6.x，再启动 8.x（见[从 6.x 升级](./upgrade.md)）。6.x 的修复继续在 `6.x` 分支上发布。

**兼容性承诺自此开始。** 在 8.x 之内，各发布模块的公开 API（包括用户 API 与 SPI）、发布的 TCK、starter 的注解与配置项、指标名、端点路径以及 Redis 线格式只做兼容的变更（承诺覆盖的范围见 [CONTRIBUTING](https://github.com/Ahoo-Wang/CoCache/blob/main/CONTRIBUTING.md#versioning-and-releases)）。读取方必须理解的新线格式部分分两个版本发布：先发读取方，所有实例都能读懂之后再发写入方。

### 从 6.x 升级 {#v8-0-0-from-6x}

没有迁移工具：停掉所有 6.x 实例，删除没有数据源的缓存的 key，再启动 8.x，有数据源的缓存从数据源重新加载。[从 6.x 升级](./upgrade.md)给出 6.x 的类型、配置项、Redis ACL 与后端 SPI 在 8.0 中的对应。变更本身按预发布版本记录在下面：[8.0.0-alpha.1](#v8-0-0-alpha-1) 带来 8.0 的设计，列出相对 6.x 的每一项变更；之后的每个预发布版本列出相对前一个版本的变更，不兼容的变更在前。

### 从预发布版本升级 {#v8-0-0-from-pre-release}

- **从 8.0.0-rc.2：** 不用改任何东西。代码相同，rc.2 写入的 key 仍然有效。
- **从更早的预发布版本：** 先删除所有 CoCache 的 key，与预发布版本之间升级时一样：更早的预发布版本写入的 key 不一定能读懂。然后按顺序阅读之后每个预发布版本的说明，先看不兼容的变更：[rc.2](#rc-2-breaking) 把 `CacheNameContributor` 移到 `cocache-spring`，[rc.1](#rc-1-breaking) 有四处。

### 预发布版本 {#v8-0-0-pre-releases}

8.0.0 经过了八个预发布版本，从 alpha.1（2026-11-04）到 rc.2（2026-11-08）。下面是它们原样保留的说明，从新到旧。

### v8.0.0-rc.2（预发布） {#v8-0-0-rc-2}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第二个发布候选版本，包含 CoSec 与 Wow 在 rc.1 上试用后的修复，以及此后报告的缺陷的修复。有一处不兼容的变更，列在最前：`CacheNameContributor` 移到 `cocache-spring`。与所有预发布版本一样，GA 之前不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 不兼容的变更 {#rc-2-breaking}

- `CacheNameContributor` 从 starter（`me.ahoo.cocache.spring.boot`）移到 `cocache-spring`（`me.ahoo.cocache.spring.CacheNameContributor`）。在运行时创建缓存的库通常依赖 `cocache-core` 而不依赖 starter，原来要发布这个 bean 就得引入 Spring Boot。要改导入，以及以字符串写出类名的地方，如 `@ConditionalOnClass(name = "me.ahoo.cocache.spring.boot.CacheNameContributor")`：旧类名不会报错，条件只是不再成立，贡献者 bean 不会注册。starter 照常读取这个 bean，未声明缓存的提示改为给出接口的全名。 (#964)

#### 修复 {#rc-2-fixed}

- 权威缓存的策略 `ttl` 为 `forever` 时，驱逐检查一律把它当作不会过期，即使它写入自带寿命的条目：`put(key, value, ttl)`、`putAll(entries, ttl)`、`putIfMatch(…, ttl)`、`VersionedStore.putIfNewer(…, ttl)`、`SetStore.put(key, set, ttl)`，或 spec 的 `ttlOf`。这些 key 在 Redis 中带到期时间，`volatile-*` 可能在到期前驱逐它们，检查却判 `volatile-*` 为安全，`store-eviction-check: fail` 下也一样。这样写入的吊销表可能提前丢失条目，被吊销的令牌又会生效。现在引擎在每个实例上记下第一次观察到的这类寿命：来自本实例的写入，或从 Redis 读到这样的条目，只读的实例也由此得知（`CacheAdmin.observedEntryTtl`），`StoreEvictionRisk` 把这个缓存计入会过期的缓存；starter 的健康检查详情不再读取 Redis 就计入它，出现新的风险时记录告警。启动时看不到这样的写入，所以写入自带寿命的条目的权威缓存应当用 `noeviction`。 (#965)
- Spring Boot starter：同一容器的别名把作用域代理的名称 `x` 改指别的 bean 时（允许覆盖定义才可能），被替换的代理的隐藏目标 `scopedTarget.x` 仍被当作按类型匹配的候选。按类型匹配 loader 或编解码的缓存因此看到两个候选而启动失败，而 Spring 自己按类型注入时会跳过这个目标。隐藏目标不再是候选；名称只是以 `scopedTarget.` 开头的普通 bean 仍按原名使用。(#899)
- 接口重新声明 `equals`、`hashCode` 或 `toString`（如 Kotlin 的 `override fun toString(): String`）时，接口式缓存与组合视图在创建时被当作声明了不支持的抽象方法而拒绝，而 JDK 代理把这些调用当作 `Object` 的方法分派。与 `Object` 签名相同的重新声明现在可以使用，并按代理身份处理；其它抽象方法仍在注册缓存之前被拒绝。(#902)
- Spring Boot starter：库固定（`Locks.pin`）的刷新窗口与全局层比较时，用的是被固定值替换之前的声明值。声明 30 秒、固定为 10 秒或 `off` 时，`cocache.defaults.cache.local-max-age: 20s` 让缓存创建失败，消息还把被替换掉的 30 秒说成固定值。现在固定值在叠加任何一层之前生效，每一次校验看到的都是它；固定的窗口确实与全局层冲突时照常失败，消息给出它自己的值。(#967)
- Spring Boot starter：关于 `cocache.caches.[name]` 条目的提示写出的路径不带方括号（`cocache.caches.user.ttl`），缓存名含点时这不是有效的配置键。现在写成文档所用的 `cocache.caches.[user].ttl`，可以原样复制。覆盖固定字段被拒绝时，固定值按配置的写法给出（`throw`），而不是枚举名（`THROW`）。 (#966)

### v8.0.0-rc.1（预发布） {#v8-0-0-rc-1}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第一个发布候选版本，包含 GA 前的架构审查：四份模块审查，以及 CoSec 与 Wow 下游试用提出的改进。相对 alpha.6 有四处不兼容的 API 变更，列在最前；引擎拆成更小的协作者，行为不变；对 6.10 的性能预算（RFC 0005 §7）仍全部满足。与所有预发布版本一样，GA 之前不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 不兼容的变更 {#rc-1-breaking}

- SPI：`SetL1Store.addMembers` / `removeMembers`（及 `FutureSetL1Store`）改为返回密封的 `L1SetWrite`（`Written` 或 `Unreadable(format)`），不再返回 `Int?`；Java 实现以 `null` 完成时失败，不再表示“已写入”。(#912)
- `CachePolicy` 不再有公开的构造器与无参 `builder()`。整体策略从类型默认值构建（`DefaultPolicies.STORE.toBuilder()` 或 `CachePolicy.builder(DefaultPolicies.STORE)`），权威缓存因此不会再意外继承派生缓存 1 小时的 `ttl`（`storeSpec { policy = CachePolicy(localMaxAge = …) }` 原来会静默地这样做）。(#913)
- `putIfNewer`、`invalidateIfNewer` 与 `deleteIfNewer` 的 `ttl` 可以为 `null`，表示策略寿命（`ttlOf` 优先；墓碑为墓碑寿命），寿命可选的调用方不必再分两个分支。调用方不用改代码；只有手写的这些接口的实现要改签名。(#922)
- `Store` 与 `VersionedStore`（及其异步、挂起视图）新增 `lookupRemote(key)`：直接读一次 Redis 中的唯一副本，不经 L2、不取 lease、不合并，返回 `Lookup.Known`（`Present` 或 `Absent`），Redis 失败时抛出，与 `unknownRead` 无关。`Lookup.Known` 是 `Present` 与 `Absent` 新的密封父类型。调用方不用改代码；只有手写的这些接口的实现要加上这个方法（[读取 Store](./store.md#reading)）。(#955)

#### 新增 {#rc-1-added}

- `HookedBackend.failReads`（`cocache-test`）只让读取失败（单 key、批量与条件读取），应用测试可以检查读取如何降级，而写入照常。
- 异步视图的 `suspending()` 与挂起视图的 `sync()`（default 方法，返回类型协变），三种视图两两直达：写 `asyncStore.suspending()`，不必写 `asyncStore.sync().suspending()`。(#917)
- `CacheFailures.isTransient(error)` 判定失败是否是暂时的：回源超时、被拒绝或被取消，以及不是因为读不懂的内容而失败的 L1 读写。调用方不必再逐个捕获异常类型（[重试还是降级](./caches.md#unknown)）。(#919)
- Spring Boot starter 的 `CacheNameContributor`。在运行时创建缓存的库以它声明可能创建的缓存名，应用为这些缓存写下的 `cocache.caches.[name]` 不再因“未声明的缓存”让启动失败。贡献者在全部单例创建之后读取（延迟初始化的也读得到），只放宽贡献的名称（[启动校验](./configuration.md#validation)）。(#921)
- 类型化的哨兵 setter `ttl(Ttl)`、`tombstoneTtl(Ttl)`、`refreshWindow(RefreshWindow)`、`maxConcurrent(Concurrency)`，常量 `Ttl.FOREVER`、`RefreshWindow.OFF`、`Concurrency.UNLIMITED`，以及 `PolicyFields`（每个策略字段一个 Java 常量）。Java 中 `ttl(null)`、`tombstoneTtl(null)`、`refreshWindow(null)` 与 `maxConcurrent(null)` 改为有歧义，用这些常量代替。(#927)
- `Locks.Builder.pin(field, value)`（`CoCacheFactory.create(spec) { … }` 的 DSL 中同样可用），一步完成锁定与固定取值；报告为 `pinned by <锁定者>`，`cocache.caches.[name]` 不能覆盖它，`unlock` 也不行（[锁定字段](./configuration.md#locks)）。(#936)
- Redis 后端：命令连接也有了心跳，每个 `heartbeat` 周期 PING 一次。连续 `cocache.redis.command-heartbeat-failures`（默认 3）次失败后断开它，由 Lettuce 重连，半开的命令连接不再让每条命令一直超时到内核发现。`RedisBackend.commandConnectionHealthy` 与健康检查的 `commandConnection` 详情报告它的状态，健康状态本身不变（[命令超时](../operations/troubleshooting.md#command-timeouts)）。(#925)
- Redis 后端：放弃的令牌释放计数（`RedisBackend.abandonedTokenReleases`，指标 `cocache.redis.releases.abandoned`）；对应的告警每 10 秒至多一条，其余汇总一次，命令超时风暴不再刷屏。(#937)
- Spring Boot starter：新增 `CacheRuntimeBuilderCustomizer` 与 `RedisBackendOptionsCustomizer`，在 starter 自己的接线之后按 `@Order` 顺序调整运行时的 builder 与 Redis 后端选项。不必再替换 `cocacheRuntime` 或 `cocacheBackend`；替换会丢掉 starter 接好的时钟、观测器、执行器与关闭超时（[定制器](./configuration.md#customizers)）。(#923)
- SPI：新增默认方法 `CoherenceBackend.unwrap(type)`，返回后端本身，包装其它后端的实现（如 `HookedBackend`）返回被包装的后端。需要具体后端的检查（如 Redis 的驱逐检查）不再跳过被包装的后端（[扩展](../architecture/extending.md#backend)）。(#946)

#### 变更 {#rc-1-changed}

- `cocache.defaults` 或 `cocache.overrides` 下 CoCache 没有定义的键，现在与 `cocache.caches.[name]` 下的一样（#846）按 `cocache.caches-validation` 处理：默认的 `fail` 启动失败，`warn` 告警。这样的键多半是 6.x 留下的，如 `cocache.defaults.ttl`（8.x 的字段在 `cocache.defaults.cache` 或 `cocache.defaults.store` 之下）或 `cocache.defaults.key-prefix`（现在是 `cocache.key-prefix`），原来被 Spring Boot 静默忽略；被静默忽略的 `key-prefix` 会让原来用不同前缀共用一个 Redis 的应用落到同一组 key 与频道上。信息给出每一层的键该放在哪里。`cocache` 下的其它配置项（如 `cocache.redis.*`）不受影响（见[启动校验](./configuration.md#validation)）。
- `CacheReadException` 与 `CacheWriteException` 的消息末尾附上原因的摘要（类名与消息），日志只打一行时也能看出原因，例如 `Cache[x] - putIfNewer failed on the remote store (not executed): ForeignFormatException: …`。原来原因只在 cause 中。
- `cocache.caches` 下不认识的键看起来像是漏了方括号的带点缓存名时（如 `cocache.caches.wow.shop.order.ttl`），启动信息提示方括号的写法 `cocache.caches.[wow.shop.order].ttl`。
- `KeyFilter.notExist` 现在收到编码后的 key（`KeyEncoder` 的输出，不含 `{keyPrefix}{namespace}:`），不再是完整的存储 key，与 `CacheAdmin`、`ExternalInvalidator` 和失效监听使用的 key 相同，运维改了 `key-prefix` 之后过滤器照常回答；按存储 key 建的过滤器要改按编码后的 key 重建。`CacheAdmin` 的按 key 操作、actuator 端点与 `ExternalInvalidator` 以 `IllegalArgumentException` 拒绝以缓存的 `{keyPrefix}{namespace}:` 开头的 key（粘贴进来的完整 Redis key）；以前它指向没有缓存读取的 key，调用看起来成功。(#915)
- 没有显式时钟的运行时沿用构造 `InMemoryBackend` 时给出的时钟（`InMemoryBackend.clock`），测试只需交一次 `ManualClock`；`ManualClock.advance` 拒绝不足一毫秒的时长，不再静默截掉。(#924)
- Redis 后端：标量写入改为一条 `SET … PX`，集合成员按块以多字段 `HSET` / `HDEL` 写入，脚本内的 Redis 调用更少。线格式不变；脚本 SHA 变化，滚动升级期间 `EVALSHA` 照常回退到 `EVAL`。(#938)
- Redis 后端：一批命令（`getAll`、`putAll`、批量失效与填充）共享一个截止时间，不再为每条命令安排一个计时任务、分配一个 future；超时的行为不变。(#939)
- Spring Boot starter：移除 `cocacheMeterBindingPostProcessor` bean。`CoCacheMeterBinder` 在每个缓存创建时就会绑定指标（含延迟初始化的缓存 bean），指标不变。(#940)
- Spring Boot starter：常量的 `@JoinCacheable.joinKeyExpression`（没有 `#{...}` 的模板）与常量的 `@CoCache.keyExpression` 一样，以 `IllegalArgumentException` 让启动失败，不再是 `IllegalStateException`。(#942)
- Spring：`CoCacheSpringCacheManager` 的第二个构造参数（首次查找时创建声明的缓存）改为 `java.util.function.Consumer<String>`，不再是 Kotlin 函数类型，Java 调用方不必返回 `Unit.INSTANCE`。(#951)
- Redis 后端：单 key 写入的命令在写出之前失败时，与批量写入中失败的那一组一样按确定未执行报告（`CacheWriteException.outcomeUnknown = false`）。(#944)
- 权威缓存（`Store`、`VersionedStore`、`SetStore`）的 Redis 驱逐检查在启动之后创建这类缓存时同样执行：经 starter 的 `CoCacheFactory` 创建时致命的风险让这次创建失败，其余方式创建的告警。可以周期重读 `maxmemory-policy`（`cocache.redis.store-eviction-check-interval`），健康检查的详情列出对全部权威缓存最近一次的结论。不经 Spring 也能用 `cocache-redis` 的 `StoreEvictionRisk.check(runtime)` 复用它。驱逐检查、Redis 的健康详情、放弃的令牌释放指标与关闭超时都看穿被包装的后端（如 `HookedBackend`）（[驱逐检查](./configuration.md#eviction-check)）。(#947)
- 没有显式时钟的运行时，对包装过的 `InMemoryBackend`（如 `HookedBackend(InMemoryBackend(clock))`）同样沿用它的时钟（经 `CoherenceBackend.unwrap` 取得）。(#952)
- Spring Boot starter：Spring Cache 的接线（`cocacheCacheManager`、`cocacheDegradingCacheErrorHandler`、`cocacheSpringCacheSyncCheck`）移到独立的 auto-configuration `CoCacheSpringCacheAutoConfiguration`。bean 名不变；只想关掉 CoCache 的 Spring Cache 集成时排除这个类（[与其它缓存管理器并存](./spring-cache.md#other-managers)）。(#954)

#### 修复 {#rc-1-fixed}

- 原生镜像：报告中有空列表时，`GET /actuator/cocache` 返回 500（`KotlinReflectionInternalError: Unresolved class: class kotlin.collections.EmptyList`）：jackson-module-kotlin 会内省 Kotlin 的空集合单例，而原生镜像里没有它们的反射提示。starter 现在登记 `EmptyList`、`EmptySet` 与 `EmptyMap`，经 `JacksonCodec` 编码的含空集合的缓存值也因此可用。(#960)
- 在运行时自己的协程中、却不在其调度器派发的线程上关闭 `CacheRuntime` 时，`close` 会等待自己直到 `closeTimeout`（默认 5 秒），再告警“CacheRuntime closed with N coroutines still running”。`LoadObserver` 在观测异步或挂起的回源时关闭运行时，或数据源在调用第一次挂起之前（这一段在调用方线程上执行）关闭运行时，都会这样。现在这些线程与派发的任务（#872）一样带有这个运行时自己的标记，`close` 不再等待自己；在其中关闭另一个运行时，照常等待那个运行时排空。(#892)
- `invalidationsReceived`（`cocache.invalidations.received`）在应用别的实例的失效消息之前就计数。等计数增加之后再读缓存的代码（TCK 套件就是这样做的）仍可能读到将被淘汰的副本，跨节点的 TCK 用例因此偶发失败（在 Valkey 上出现过）。现在消息先生效：计数增加时，它的 key 的本地副本已经淘汰。
- `InMemoryBackend.writeForeign` 接受任意 `key`，而它需要的是完整的存储 key（`keyspace.storageKey(encodedKey)`）。传入编码后的 key（下游测试手里自然是它）时，内容写进了没有缓存读取的槽位，随后的断言因错误的原因通过。现在不以 keyspace 存储前缀开头的 key 以 `IllegalArgumentException` 拒绝。
- 创建缓存时后端抛出 `Error`（如未实现的 SPI 方法中的 `TODO()`、`ExceptionInInitializerError`），`CacheRuntime.create` 不回滚注册：缓存名与 keyspace 一直被占用、引擎不关闭，同名重试报“已存在”。现在任何异常都回滚，并原样抛出。
- 没取得刷新令牌的提前刷新重读 Redis 时，把编解码器抛出的 `Error` 当作读不懂的内容、改走一次完整的加载；现在与其它读路径一样原样抛出。运行时关闭时仍在进行、随后 Redis 读取失败的 `SetStore` 异步读取以 `CacheReadException` 失败；现在与标量缓存一样以原始异常失败。没有 loader、声明了 `refresh-window` 的缓存，窗口内的每次本地命中不再分配内存。(#911)
- Redis Cluster 的 `pubsub` 模式：心跳失败时与单机相同，强制订阅连接重连，不再只告警、等 TCP keepalive（期间每次心跳都清空 L2）。`sharded` 模式的心跳并发 PING 各个承载订阅的节点，多个坏节点不再让检测各多等一个命令超时。(#914)
- Spring Boot starter：`spring.main.lazy-initialization` 下，指向未分层缓存的 `cocache.caches.[name]` 恢复告警；只经 `@Cacheable` 使用的 `Cache` 在第一次调用时创建，不再以 “Cannot find cache” 失败（`CoCacheSpringCacheManager` 为此新增可选的 `createDeclared` 函数）。子容器的别名遮蔽父容器的 `Codec` 时，Spring AOT 按与运行时相同的规则判断是否回退到 Jackson，原生镜像因此有对应的绑定提示。(#918)
- 按调用寿命的上限（`CachePolicy.ttlCeiling`，由 `cocache.overrides.cache.ttl` 设定）按代码路径而不是按类型生效：`VersionedCache` 回源时会钳制 `ttlOf` 的结果，`Store` 的 `put` 也会钳制它。现在与文档一致，只作用于 `Cache`；策略带着 `ttlCeiling` 的 `Store`、`VersionedStore`、`SetStore` 或 `VersionedCache` 的 spec 以 `IllegalArgumentException` 构建失败，不再在部分路径上生效。(#929)
- Spring AOT：starter 登记 Redis Cluster 强制重连经反射调用的 Lettuce 方法，原生镜像中经典 Pub/Sub 连接心跳失败时同样强制重连，不再只告警。(#950)
- Spring Boot starter：全局层与库固定、锁定或约束的提前刷新窗口冲突时，创建缓存失败并说明原因，不再静默关掉窗口（[启动校验](./configuration.md#validation)）。(#953)

### v8.0.0-alpha.6（预发布） {#v8-0-0-alpha-6}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第六个预发布版本，包含 GA 不变量审查第三轮的修复。与所有预发布版本一样，不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。一处行为变化：`JacksonCodec` 改为按声明类型编码，声明类型不是多态类型时，不再写入只有子类才有的属性（#873）。

#### 修复：Spring Boot 配置与启动 {#alpha-6-startup}

- 子应用上下文定义了与父上下文中作用域代理（`@Scope(proxyMode = …)`）的 loader、编解码或 `JoinKeyExtractor` 同名的 bean 时，父上下文内部的 `scopedTarget.<name>` 仍按类型匹配，启动因“Multiple CacheLoader beans … [loader, scopedTarget.loader]”失败；子 bean 是别的类型时，被遮蔽的父目标反而作为数据源注入，绕过了它的作用域。现在同名的子 bean 连同目标一起遮蔽父上下文的代理。(#865)
- 子应用上下文用别名把名称指向父上下文中的 bean 时，starter 的名称判断忽略了这个别名：`firstCacheName` 或 `joinCacheName` 是这个别名的组合视图，静默关联了父上下文中缓存名相同的 spec 缓存，而不是别名的目标；被这样的别名重定向到另一类型 bean 的 loader 名称仍按类型匹配，启动因误报的 “Multiple CacheLoader beans” 失败。现在子上下文的别名与 `getBean` 一样遮蔽父上下文中同名的 bean。(#887)
- 子应用上下文中，`@JoinCacheable.firstCacheName` 与 `joinCacheName` 只能按 bean 名引用父上下文中 spec 声明的缓存，按缓存名引用时启动因“does not match any cache”失败。现在名称经父上下文按缓存名或 bean 名解析，子上下文的 bean 仍遮蔽父上下文中同名的 bean。(#875)
- 应用中另一个绑定到 `cocache` 前缀的 `@ConfigurationProperties` 类（如只读取 `cocache.enabled` 的类）会替换未知配置项的记录，合法的配置项（如 `cocache.caches.user.ttl`）因此被当作未知、启动失败。现在只检查 CoCache 自身配置属性的绑定。(#867)
- 应用自建 `CacheRuntime`、没有另外把后端暴露为 `CoherenceBackend` bean 时，启动在 `cocacheStoreEvictionCheck` 处失败（“No qualifying bean of type CoherenceBackend”）。驱逐检查现在使用运行时自己的后端，建在 Redis 上的自建运行时照样受检查。(#874)
- 有两个 `ObjectMapper` bean 而没有 `@Primary` 时，即使没有缓存需要 Jackson 编解码（每个接口式缓存都指定了编解码或匹配到 `Codec` bean，或应用只声明了 spec），启动也因 `NoUniqueBeanDefinitionException` 失败。现在只在接口式缓存回退到 Jackson 时才取 `ObjectMapper`，这时这个缓存启动失败，消息指出缓存名与候选。(#883)

#### 修复：接口式缓存、组合视图与编解码 {#alpha-6-interfaces}

- `CoCacheFactory.create(type, spec)` 传入 `sealed` 接口时，先创建并注册缓存、通知创建监听器，之后才因 JDK 代理不能实现 sealed 接口而失败；随后用有效接口重试时因 “Cache[users] already exists.” 失败。现在 sealed 接口以及 JDK 代理不能实现的其它接口在创建任何东西之前就被拒绝。(#879)
- `JoinView.get` 把不存在的 `SetStore` 集合当作存在（`SetStore.get` 对不存在的 key 返回空集合）：主 key 不存在时返回 `JoinValue([], null, null)` 而不是 `null`，关联的集合不存在时 `secondValue = []`，而 `getAll` 都不包含它们。现在单条与批量读取一致，标量缓存中作为值存储的空集合仍是存在的值。(#870)
- `JacksonCodec` 按值的运行时类型编码、按声明类型解码，泛型容器中的多态元素类型（带 `@JsonTypeInfo` 的 `List<Animal>`、`Map<String, Animal>`）因此丢失类型 id：`Store.put` 成功，之后的读取抛出 `CacheReadException`。现在编码同样按声明类型。声明类型不是多态类型时，只有子类才有的属性不再写入；解码本来也读不回它们。(#873)

#### 修复：事务 {#alpha-6-transactions}

- 缓存创建期间由创建监听器发起、在它的 `fill-in-transaction` 与 `invalidate-fills-on-rollback` 生效之前开始的加载，可能一个模式取生效之前的值、另一个取生效之后的值。配置 `private` 与 `invalidate-fills-on-rollback: false` 时，这次加载的填充于是进入共享层、回滚时却不失效，回滚的值留在 Redis 中直到 `ttl`。现在一次调用只取一次两个模式，整次调用都用它们。(#868)
- `CacheErrorHandler` 在提交期间经它收到的事务感知缓存补偿一次失败的失效（对另一个 key 的 `evict` 或 `put`）时，事务中更早登记的这个 key 的 `put` 随后执行，把旧值写了回去。现在事务的缓存操作执行期间发起的操作取代同一个 key 尚未执行的写入。(#878)

#### 修复：读取、回源与本地副本 {#alpha-6-consistency}

- 从 Redis 读到的值，本地副本的寿命从解码完成时算起，而不是从读取 Redis 时算起。`Codec.decode` 较慢、或同一次 `getAll` 中前面的 key 解码耗时时，本地副本因此活过 Redis 中的值，新的读取在它于 Redis 中到期之后仍返回它。现在本地副本的寿命从发出读取（以及写回）之前算起，各种缓存类型都是如此，包括 `SetStore`。(#877)
- `getAll` 的 key 中有无法无损编码为 UTF-8 的 key（未配对的代理项）时抛出 `IllegalArgumentException`，但批次中排在前面、处于 `refresh-window` 内的 key 已经从数据源开始了提前刷新。现在整批检查过之后才开始刷新，与 key 的顺序无关。(#866)
- 批量读取中，`Codec.decode` 对在 Redis 中命中的 key 抛出 `Error`（如 `AssertionError`）时，这次读取为批次中未命中的 key 取得的 lease 不会释放，之后对这些 key 的读取虽能回源，却绕过 Redis，直到 lease 到期（默认 10 秒）。现在先释放这次读取取得的全部 lease，再原样抛出原始错误。(#886)
- `LoadObserver` 在记录失败时读取另一个缓存，外层加载的 `AsyncCacheLoader` future 以 `InterruptedException` 失败时，又被当作 leader 调用方被中断，同一个 key 的其它同步读取者各自再回源一次；alpha.5 的修复只覆盖了没有嵌套的加载。现在每次同步加载各有自己的记录。(#864)
- `@Cacheable(sync = true)` 的方法（或传给 Spring 缓存 `get(key, valueLoader)` 的 `Callable`）被中断时，等待同一个 key 的调用方收到被中断调用方的失败，而不是自己执行方法。现在它们各自回源，被中断的调用方看到的异常与之前相同。(#871)

#### 修复：观测与关闭 {#alpha-6-runtime}

- 在传播的父观测之下（打开父观测 scope 的 `ThreadContextElement`）的挂起加载，loader 开始执行时当前观测是父观测，而不是新建的 `cocache.load`；声明的 `AsyncCacheLoader` 与调用级的挂起 loader 都是如此。现在 loader 在 `cocache.load` 之下开始，调用方的其它上下文元素（如 MDC）照常保留。(#876)
- 在运行时的执行器拒绝任务之后执行的异步结果回调中调用 `CacheRuntime.close()`，会等满 `closeTimeout`（默认 5 秒）等它自己。现在与执行器接受任务时一样，不等待直接返回。(#872)

### v8.0.0-alpha.5（预发布） {#v8-0-0-alpha-5}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第五个预发布版本，包含 GA 不变量审查第二轮的修复。与所有预发布版本一样，不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 修复：配置与启动 {#alpha-5-startup}

- alpha.4 新增的 `cocache.caches.[name]` 未知配置项检查用 Spring Boot 的默认转换器把配置再绑定一次，只有应用的 `@ConfigurationPropertiesBinding` 转换器才接受的值（如 `read-failure` 的自定义别名）因此让启动失败。检查现在在 `CoCacheProperties` 的正式绑定中进行，使用相同的转换器。
- 经 `CoCacheFactory` 被拒绝的创建（例如重名）已经改写了已有缓存的 `fill-in-transaction` 与 `invalidate-fills-on-rollback`，已回滚的数据可能留在缓存中。现在这两个模式只在算出它们的那个缓存创建成功时生效。
- 缓存接口按类型匹配时忽略父容器中声明的 `CacheLoader`、`AsyncCacheLoader`、`Codec` 与 `JoinKeyExtractor`。`Cache` 因此以“没有数据源”启动失败，没有指定编解码的缓存则静默退回 Jackson，而不是使用父容器的 `Codec<V>`。按类型匹配现在包含祖先容器；子容器中同名的 bean 仍遮蔽父容器的，两个容器各有一个匹配时是歧义。
- 声明为作用域代理（`@Scope(proxyMode = …)`）、按类型匹配到的 loader、编解码或 `JoinKeyExtractor` 注入的是它的目标，作用域因此失效（prototype 的 loader 始终是同一个实例）。现在注入代理。用 `joinKeyExtractor = "…"` 指定作用域代理的 `JoinKeyExtractor` 不再以“is not a `JoinKeyExtractor<V1, K2>`”启动失败。
- 以 `FactoryBean` 声明、写全了泛型的 spec bean（`fun recordsSpec(): FactoryBean<StoreSpec<String, String>>`）以“must declare its generic types”启动失败。`K` 与 `V` 现在取自工厂的产品类型，不创建工厂。
- `@CaffeineCache(maximumSize = 10000)` 这样显式写出、恰好等于默认值的容量没有记为写出，被 `cocache.defaults.*.local-maximum-size` 替换。现在不是 `UNSET` 的 `maximumSize` 都算写出。`CachePolicy.Builder` 新增 `localMaximumSize`（Java：`localMaximumSize(Long)`），赋值即算写出。
- 经中间泛型接口继承类型参数的缓存接口（`interface UserStore : BaseStore<User>`，`BaseStore<V> : Store<String, V>`）使用默认的 Jackson 编解码时，从 Redis 读回的值解码为 `LinkedHashMap`，读取抛出 `ClassCastException`；`List<User>` 的元素与集合成员同样受影响。编解码与 AOT 的绑定提示现在使用继承之后的类型。

#### 修复：缓存的创建与关闭 {#alpha-5-lifecycle}

- `CacheRuntime.create` 与 `close()` 并发时，创建可能在关闭返回之后完成，多出一个缓存并遗留它的失效订阅。现在缓存只在订阅确认之后、运行时仍开启时交给运行时；否则创建的调用关闭它已建立的部分，并以 `CacheRuntime is closed.` 失败。
- 订阅尚未确认的缓存已经出现在 `cacheNames`、`cache`、`admin` 与 `metrics` 中，Micrometer 绑定器可能绑定随后回滚的引擎；同名重试之后，指标仍读取被丢弃的引擎。现在缓存创建完成之后才对外可见。
- 存储前缀 `{keyPrefix}{namespace}:` 相等或一个是另一个开头的两个缓存（例如 `app:` + `users` 与 `app:users:` + `v2`）都能创建，在 Redis 中相互覆盖 key，也收不到彼此的失效。现在在同一个 `CacheRuntime` 中创建第二个时失败，并指出第一个。不同运行时或共用一个 Redis 的不同应用之间不检查：给它们互不为开头的前缀。
- `CacheRuntime.close()` 之后发起的异步或挂起调用仍会执行：`put` 修改了 Redis、其它实例读到新值，调用方却收到 `IllegalStateException("CacheRuntime closed.")`。现在这样的调用不执行，直接失败。
- `CacheRuntime.close()` 之前排进调用方给出的 `refreshExecutor`、关闭之后才开始的提前刷新仍会回源，并把新值写进 Redis。现在这样的刷新被跳过。

#### 修复：事务 {#alpha-5-transactions}

- 事务内为空业务 key `""`（或自定义 `KeyEncoder` 编码为 `""` 的 key）加载的值，回滚与回滚到 savepoint 时现在会失效。此前这次失效被当作空的编码 key 拒绝，未提交的值留在缓存中直到 `ttl`。`VersionedCache` 保留版本栅栏。（#823）
- 其它同步的 `savepointRollback` 回调在 Spring 把数据库回滚到 savepoint 之前加载的值，不再在外层提交之后留下。回滚过 savepoint 的事务提交时现在同样失效它加载过的内容，`registered-keys` 下当时已经加载过的 key 在事务的其余部分私有加载。（#814）
- CoCache 自己的同步执行之后，其它同步在 `afterCommit` 中做的失效或 `put(key, null)` 失败时，现在交给 `CacheErrorHandler`，不再抛进已经提交的事务、跳过后面的 `afterCommit` 回调。（#838）

#### 修复：接口式缓存 {#alpha-5-interfaces}

- 接口式缓存可以收窄固定的返回类型，如 `Store` 中的 `override fun getAll(keys: Collection<String>): SortedMap<String, String>`（或 `suspend` 方法的结果类型），创建照常成功，第一次调用才因缓存返回的是 `LinkedHashMap` 而 `ClassCastException`。现在创建缓存时即失败，不注册任何东西。收窄值类型（`get` 返回 `User` 而不是 `V`）照常可用。（#843）
- 组合视图接口可以声明目标接收不了其参数的抽象方法，如 `getAll(keys: String)`，第一次调用才 `ClassCastException`。现在与接口式缓存一样，创建代理时即失败。（#833）
- 声明在包可见接口中的 default 方法（声明的接口本身，或 `public` 接口的包可见基接口）每次调用都以 `IllegalAccessException`（包装为 `UndeclaredThrowableException`）失败。现在接口式缓存、它们的异步与挂起视图，以及组合视图中都能正常执行。在具名模块中要把这个包开放给 CoCache，否则创建缓存失败。（#827）

#### 修复：Redis 命令与失效频道 {#alpha-5-redis}

- Redis 在 Lettuce 交回命令之前就以 `NOSCRIPT` 回复脚本的 `EVALSHA` 时，命令超时之后排队中的回退 `EVAL` 仍可能稍后执行。现在超时时尚未写出的写入总是被丢弃，不会在稍后覆盖更新的值。
- 批量加载的 L1 填充部分在写出之前被拒绝时，整批被报告为确定未执行；`VersionedCache` 上确实推进了版本的填充因此跳过本节点的栅栏，同一实例上开始更早的读取者可能把旧版本留在 L2。现在结果混合的一批是结果未知，其中每个带版本的填充都按写入递增戳。
- `!m` 字段为显式空串的 `SetStore` Hash 可以读取，写入却把它当作更高的格式拒绝。现在读取同样把它当作更高的格式：以 `CacheReadException` 失败并保留内容。
- 在中断标志已置位的线程上创建缓存时，等待 Redis 确认订阅可能以 `InterruptedException` 失败并清除中断标志。现在这段等待不响应中断：缓存照常创建，中断标志保留。
- 失效订阅者加入已有频道时其 `onReset` 抛出，`subscribe` 失败但订阅者仍被登记，照常收到失效且无法退订。现在 Redis 与内存后端记录这个失败，`subscribe` 返回可关闭的句柄。

#### 修复：回源、刷新与写入 {#alpha-5-consistency}

- `FillScope.filled` 钩子（记录写事务内的填充）抛出时，读取取得的 Redis lease 没有释放，这些 key 的其它读取要等满 `lease-wait`、并绕过 Redis，直到 lease 过期（默认 10 秒）。读取仍以钩子的异常失败，现在先释放全部 lease（单 key，以及 `getAll` 的每个 key），也不填入任何一层。
- 同步 loader 运行超过 `load-timeout` 之后再读自己的 key 时，开始了这个 key 的第二次加载，而不是以 `IllegalStateException` 失败，递归的 loader 因此可以无限地加载下去。现在无论加载是否已超时，重入都快速失败；别的线程仍可接管超时的加载。
- `AsyncCacheLoader` 返回的 future 以 `InterruptedException` 失败（数据源在它自己的线程上被中断）时，同一 key 的同步读取把它当作领头调用方被中断，每个读取各自再调用一次数据源。现在它与其它回源失败一样共享：只调用一次数据源，每个调用方收到同一个异常，中断标志都不置位。调用方线程自己被中断（包括 `loadAsync` 返回 future 之前被中断）时，其它读取仍各自加载。
- 同一 key 的两次并发写入结果都未知、先读时钟的那次后登记时，会缩短本实例处理自己迟到的失效的窗口（较晚那次失败之后的 `localMaxAge`）。在较晚的窗口内迟到执行的写入因此被过滤，本实例继续返回旧的本地副本，直到 `localMaxAge`。现在窗口总是以这个 key 登记过的最晚截止时刻为准。
- 同时含非空集合与空集合的 `SetStore.putAll`，在替换已到达 Redis 之后删除被拒绝时报告 `outcomeUnknown = false`；在没有原子广播的后端上，其它实例还保留被替换的 key 的旧副本。现在报告 `outcomeUnknown = true`，并广播整批的失效。
- `VersionedCache` 的刷新因数据源返回更旧的版本（或不带版本的 `null`）被拒绝时，保留的本地副本沿用加载之前 Redis 报告的剩余寿命，慢加载之后它活过了 Redis 中的值。现在它随那个值到期，加载期间已在 Redis 中到期的副本不再放回 L2。
- `Cache` 的同步、异步与挂起视图上的 `get(key, loader)` 命中 `refresh-window` 内的本地副本时不触发提前刷新。现在它同 `get` 一样经声明的 loader 安排刷新；调用级 loader 仍只用于未命中。
- `Cache` 的读取读到旧格式（或不是 CoCache 写入）的内容后，若在它回收这个 key 之前另有一次 `put` 写入了相同的字节，它会回收这个新值并把自己回源的结果写回，其它实例读到这个旧结果直到 `ttl`。回收比较的指纹现在还包含内容类别（值、负缓存或集合）与读取报告的格式，新值得以保留。SPI：`ContentFingerprint.of(envelope)` 改为 `ContentFingerprint.of(envelope, format)`；测试可用 `InMemoryBackend.writeForeign` 与 `EngineSpec.writeForeign` 钩子写入低于本格式的内容。（#834）

#### 修复：key 与诊断 {#alpha-5-keys}

- 编码后含未配对 UTF-16 代理的 key（如 `"bad-\uD800"`）被接受，而 Redis key 与失效帧按 UTF-8 编码，把它变成 `?`。这个 key 于是与另一个 key 共用同一个 Redis key，其它实例收到失效时淘汰的也是那个 key，自己的旧副本留到 `localMaxAge`。现在这样的 key 在到达 Redis 之前以 `IllegalArgumentException` 失败，读取、写入、`CacheAdmin` 与 `ExternalInvalidator` 都一样；emoji、中文等合法的 key 不受影响（见 [key](./caches.md#keys)）。
- `CacheAdmin.inspect` 与 `cocache` 端点把本实例自己冷加载的带版本墓碑（数据源给出的 `Versioned(null, v)`）展示为本地 `VALUE`，值是内部的 `Versioned` 包装对象。现在展示为 `ABSENT`、没有值，与 `get` 及 L1 的展示一致。

#### 后端与测试作者 {#alpha-5-spi}

- `ContentFingerprint.of(envelope, format)` 取代 `of(envelope)`：条件回收比较的指纹现在以内容的类别（标量、负缓存、集合）与读取报告的格式开头，后端的 `reclaim` 要对当前内容按同样的方式计算。客户端与它的脚本随同一版本发布，混合版本部署保持一致（见[扩展](../architecture/extending.md)）。
- `InMemoryBackend.writeForeign` 为测试写入旧格式的内容；`CachePolicy.Builder.localMaximumSize`（Java：`localMaximumSize(Long)`）的赋值总是记为写出，同 `maxConcurrent`。

### v8.0.0-alpha.4（预发布） {#v8-0-0-alpha-4}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第四个预发布版本。与所有预发布版本一样，不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 变更：按缓存的未知配置项让启动失败 {#unknown-cache-keys}

- `cocache.caches.[name]` 下 CoCache 没有定义的配置项（通常是拼写错误，如 `ttl-forever`，或应为 `load-max-concurrent` 的 `max-concurrent`）现在让启动失败。此前 Spring Boot 忽略它，这条覆盖静默不生效。`cocache.caches-validation: warn` 时改为告警。能按宽松规则绑定的写法（如 `localMaxAge`）照常生效，`cocache.defaults` 与 `cocache.overrides` 中不认识的键仍被忽略（见[启动校验](./configuration.md#validation)）。

#### 修复：故障下的一致性 {#consistency-fixes}

- 没有原子广播的后端（`sharded` 频道模式，或原子广播探测失败）上，写入之后单独发布的失效帧被拒绝（如断线时）的写入被报告为确定未执行（`outcomeUnknown = false`）。`Cache.put` 因此不登记补偿失效，其它实例的 L2 旧副本留到 `localMaxAge`。现在这样的写入是结果未知：`put` 登记补偿失效，`invalidate` 重试。
- `Cache` 的挂起视图的 `put(key, value, ttl)` 与 `putAll(entries, ttl)` 不受按调用寿命的上限（`cocache.overrides.cache.ttl`）约束。现在与同步、异步视图一样钳制，并计入 `cocache.ttl.clamped`。
- 外部来源的 `Cache` 上不带 loader 的 `getAll`，对其它实例持有 lease、更高格式或失效重试中的 key，本地副本以 `localMaxAge` 限龄。现在与 `get` 一样以 `degradedLocalMaxAge` 限龄，并计入 `cocache.degraded.fills`。
- Redis 后端上，集合除 `!f` 之外还带元数据字段（显式的 `!m = "0"`，或预留的 `!` 字段）时，移除最后一个成员之后 key 作为空的 Hash 留下，没有 TTL 时永不过期。现在不剩成员即删除集合。

#### 修复：另一种缓存类型写入的内容 {#type-mismatch-fixes}

- `Store` 把同一 namespace 上 `VersionedCache` 或 `VersionedStore` 写入的值（带版本段、不带摘要段）当作自己的值读出，而它的条件读取拒绝这样的值。现在与缺摘要段的值一样失败：抛出 `CacheReadException`，Redis 中的副本保留。
- `SetStore` 读到读不懂的内容时失败方式不一致：更高的格式抛出 `ForeignFormatException`，集合 key 上的标量抛出 `IllegalStateException`，元素解码失败抛出编解码器的异常，后两者不计数。现在都与 `Store` 一样抛出 `CacheReadException`（`cause` 为 `ForeignFormatException`），并计入 `cocache.unknown.formats`。
- 派生缓存读到 `Store` 写入（带摘要段）、解码失败的值时计入 `cocache.reclaims`，但这类值从不回收。现在只计入 `cocache.type.mismatch`。
- `VersionedCache` 的 `evict` 因 key 中是 `Store` 写入的值而被拒绝时，每次都记一条 WARN。现在与读到这类值时一样，每个缓存只告警一次，之后记为 DEBUG；`cocache.type.mismatch` 仍逐次计数。

#### 修复：配置 {#configuration-fixes}

- `maxConcurrent = unlimited()` 无法声明。文档中的写法 `load = LoadPolicy(maxConcurrent = unlimited())` 与默认值相同，嵌套赋值不把它记为写出，`cocache.defaults.*.load-max-concurrent` 于是替换了它。`CachePolicy.Builder` 新增 `maxConcurrent`（Java：`maxConcurrent(Int?)`），赋值总是记为写出：`policy { maxConcurrent = unlimited() }`。
- YAML 中不带引号的 `refresh-window: off` 让启动因 `"false" is not a duration` 失败，因为 YAML 把不带引号的 `off` 读作 `false`。现在它关闭提前刷新。
- `cocache.defaults.store.tombstone-ttl: forever` 让每个没有自己设置的 `VersionedStore` 创建失败，因为它的墓碑需要有限的寿命。现在它对 `VersionedStore` 跳过，与其它不能生效的全局层条目相同：记录一条 `WARN`，并以原因 `a VersionedStore needs a finite tombstone-ttl` 列在端点的 `skippedConfiguration` 中。`VersionedCache` 照常接受 `cocache.defaults.cache.tombstone-ttl: forever`；`cocache.caches.[name]` 中为 `VersionedStore` 写 `tombstone-ttl: forever` 仍让启动失败。

#### TCK：`evict` 的故障注入 {#tck-evict-faults}

- `HookedBackend` 的 `failWrites`、`rejectWrites`、`beforeInvalidate` 与 `afterInvalidate` 现在也作用于 `evictKeepingVersion`，`VersionedSpec` 因此可以对 `evict` 注入故障。

### v8.0.0-alpha.3（预发布） {#v8-0-0-alpha-3}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第三个预发布版本。与所有预发布版本一样，不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 性能：声明的挂起接口 {#suspending-proxy}

- 经声明的挂起接口（`interface UserCache : SuspendingCache<String, User>`）的 L2 命中，比直接调用 `suspending()` 只多约 2 ns，此前多约 10 ns，吞吐约为 alpha.2 的两倍。代理改经方法句柄调用视图的读取（`get`、`getAll`、`lookup`、`lookupAll`、`getVersioned`），视图的命中路径不再占用调用方的 JIT 内联预算。行为不变：命中不挂起，异常原样到达。

#### 新增：`CacheAdmin` 与端点给出缓存的 keyspace {#admin-keyspace}

- `CacheAdmin.keyspace` 给出缓存的 key 前缀与命名空间，运维与集成方不必重复配置就能拼出存储 key（`{keyPrefix}{namespace}:{encodedKey}`）与 ACL 模式。端点的缓存报告（`GET /actuator/cocache` 与 `GET /actuator/cocache/{name}`）新增 `keyPrefix` 与 `namespace` 两项（[可观测性](../operations/observability.md)）。

#### 文档：升级说明的更正 {#upgrade-corrections}

- 切换时，所有 `VersionedCache` 的旧 key 也要删：按版本的写入（`putIfNewer`、`invalidateIfNewer`、`evict`）遇到 6.x 的值以 `CacheWriteException` 拒绝，而不是覆盖它（[切换](./upgrade.md#steps)）。
- 含多段 `:` 的命名空间把最后一个 `:` 及之前的部分移到 `keyPrefix`，由此得到的每个 key 前缀都要一条 `&{keyPrefix}inv:*` 频道模式（[Redis ACL](./upgrade.md#acl)）。
- 内部 key 在 `{keyPrefix}!` 之下，原子广播探测固定的 key `cocache:!probe:{a}` 除外。

### v8.0.0-alpha.2（预发布） {#v8-0-0-alpha-2}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第二个预发布版本。与所有预发布版本一样，不作兼容性承诺；升级说明与 8.0 的完整变更见 [v8.0.0-alpha.1](#v8-0-0-alpha-1)。

#### 新增：把缓存声明为它的异步或挂起视图 {#declared-views}

- `@CoCache` 接口、以及传给 `CoCacheFactory.create(type, spec)` 的类型，可以继承异步或挂起视图，而不是同步类型：`interface UserCache : SuspendingCache<String, User>`。十种视图都可以声明（`AsyncCache` … `AsyncSetStore`、`SuspendingCache` … `SuspendingSetStore`）。它们声明的缓存与各自的同步类型相同，所以 `SuspendingStore` 接口对应 `storeSpec`（见[接口式声明](./caches.md#interface)、[协程](./coroutines.md#declare)、[异步](./async.md#declare)）。
- 代理把每次调用交给缓存的 `async()` 或 `suspending()` 视图，挂起调用的 continuation 原样传过去：L2 命中不挂起、直接返回，重入快速失败，异常原样到达，包括挂起调用在挂起之前抛出的受检异常。
- starter 把这些接口注册为接口类型的 bean，并登记原生镜像提示。Spring Cache 仍按名称使用缓存，所以声明为 `SuspendingCache` 的缓存上的 `@Cacheable` 用的是它背后的 `Cache`。

| 之前 | 现在 | 说明 |
|------|------|------|
| `CoCacheFactory.create(type: Class<C>, spec)`，`C : ReadableCache<*, *>` | `C : Any` | 源码兼容。针对 8.0.0-alpha.1 编译的代码需要重新编译：擦除后的返回类型变了。 |
| `@EnableCoCache(caches: Array<KClass<out ReadableCache<*, *>>>)` | `Array<KClass<*>>` | 源码兼容。不是十五种可声明类型之一的类型照旧在创建缓存时失败。 |

### v8.0.0-alpha.1（预发布） {#v8-0-0-alpha-1}

**模块组：** `me.ahoo.cocache` · 8.0.0 的第一个预发布版本，8.0.0 是包含破坏性变更的大版本（[RFC 0005](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。8.x 不与 6.x 同时运行在一个 Redis 上：先停 6.x，再启动 8.x（见[从 6.x 升级](./upgrade.md)）。6.x 的修复继续在 `6.x` 分支上进行。

**预发布版本，不作兼容性承诺。** 8.0.0 之前，任何预发布版本都可能改变 API、SPI 与 TCK、配置项、指标名、端点路径以及 Redis 线格式。在预发布版本之间升级时，删除全部 CoCache 的 key：有数据源的缓存会重新加载，没有数据源的缓存从空开始。不要用预发布版本保存无法重建的数据。

#### 从 6.x 升级 {#upgrading-from-6x}

8.x 不与 6.x 同时运行在一个 Redis 上，也没有迁移工具：停止所有 6.x 实例，删除没有数据源的缓存的 key，再启动 8.x，有数据源的缓存从数据源重新加载。[从 6.x 升级](./upgrade.md)给出操作步骤，并把 6.x 的类型、配置项、Redis ACL 与后端 SPI 对应到 8.0。下面各节列出全部变更。

#### 用户 API 按角色拆分 {#api-types}

8.0 用每个角色一个类型取代了 6.x 中有没有 loader 都叫 `Cache` 的接口与 `SetCache`（[RFC 0005 §4.1](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。派生类型持有数据源可以重建的副本；权威类型持有唯一副本（在 Redis 中），没有 loader。每个类型只有对它的角色安全的操作，所有方法都是抽象的：不会因为缓存的声明方式而抛出 `UnsupportedOperationException`。见[选择类型](./caches.md#types)。

| 6.x | 8.x | 变化 |
|-----|-----|------|
| 有 loader 的 `Cache<K, V>` | `Cache<K, V>`，`cacheSpec { loader(…) }` | 去掉了 `getIfChanged`、`putIfMatch`、`putIfNewer`、`invalidateIfNewer` 与 `getVersioned`。 |
| 没有 loader、由 Spring Cache 或其它系统填充的 `Cache<K, V>` | 带 `externallySourced()` 的 `Cache<K, V>`，或 `@CoCache(source = EXTERNAL)` | `CacheSpec` 必须恰好声明 `loader`、`asyncLoader` 与 `externallySourced()` 之一，都没有时创建失败。它写入的值不带写入标识与摘要，失败的 `invalidate` 与有 loader 的缓存一样在后台重试。 |
| 没有 loader、Redis 是唯一副本的 `Cache<K, V>` | `Store<K, V>`，`storeSpec` | `delete` 与 `deleteIfMatch` 取代 `invalidate`：同步完成，失败时抛出，从不重试。`getIfChanged` 与 `putIfMatch` 在这里。读取不申请 lease。存储必须提供 `conditional()`。 |
| 带 `versioned` 与带版本的 loader 的 `Cache<K, V>` | `VersionedCache<K, V>`，`versionedCacheSpec` | `getVersioned`、`putIfNewer`、`invalidateIfNewer`、`evict`（保留版本，状态 `E`）与 `purge`（丢掉版本）。没有 `put` 与普通的 `invalidate`。 |
| 带 `versioned`、没有 loader 的 `Cache<K, V>` | `VersionedStore<K, V>`，`versionedStoreSpec` | `deleteIfNewer` 取代 `invalidateIfNewer`；`purge` 丢掉版本。墓碑在 `tombstoneTtl`（默认 1 天）之后过期。 |
| `SetCache<K, E>`、`SetCacheSpec` | `SetStore<K, E>`、`SetStoreSpec`、`setStoreSpec` | 没有 `invalidate`，改用 `clear(key)`。 |
| `AsyncCache`、`AsyncSetCache` | `AsyncCache`、`AsyncVersionedCache`、`AsyncStore`、`AsyncVersionedStore`、`AsyncSetStore`（都是 `AsyncReadableCache`） | 异步视图按同样的方式拆分，挂起视图也是。 |
| `cocache-coroutines`：`SuspendingCache`、`suspending()` 扩展函数、`suspendingLoader` | `suspending()` 是每个类型的成员，`SuspendingCache` 等在 `cocache-api` 中；`suspendingLoader` 与 `suspendingVersionedLoader` 在 `me.ahoo.cocache.core` 中 | 删除 `cocache-coroutines` 模块与它在 BOM 中的条目。去掉这个依赖与 `me.ahoo.cocache.coroutines` 的导入。 |
| 任意两个缓存上的 `JoinCache` | 任意可读缓存上的 `JoinView`（只读）；`JoinCache` 只用于两个派生 `Cache` | `JoinCache` 是带两个失效操作的 `JoinView`。 |
| `CacheRuntime.create(CacheSpec)` 返回 `Cache` | 每种 spec 一个 `create`，返回对应的类型；`create(spec: Spec)` 按类型分派；`cache(name)` 返回 `ReadableCache` | 创建时检查类型需要的能力：`Store` 需要 `conditional()`，`VersionedCache` 与 `VersionedStore` 需要 `versioned()`，`SetStore` 需要 `sets()`。 |

读取与失败：

- `Lookup` 有第三种结果 `Unknown(error)`：L1 失败，又没有数据源可以回退，或者读取有数据源但 `read-failure` 为 `throw`。它只来自 L1 故障，从不来自内容。`Lookup.valueOrThrow()` 抛出它的 `CacheReadException`。见[读取：存在、不存在与未知](./caches.md#unknown)。
- `CacheSpec`、`StoreSpec` 与 `VersionedStoreSpec` 上的 `unknownRead`（默认 `THROW`，或 `ABSENT`）决定不带 loader 的读取遇到 `Unknown` 时返回什么；`ABSENT` 读到不存在，两层都不缓存。`SetStore` 总是抛出。`CacheSpec` 只有同时声明 `externallySourced()` 才能设置 `ABSENT`。`readFailure` 现在只作用于带 loader 的读取，默认仍是 `DEGRADE`；不带 loader 的读取上的 `readFailure = DEGRADE` 不再把失败变成不存在。
- 部分 key 为 `Unknown` 的 `getAll` 先完成其余 key，再抛出 `CacheReadException`，带 `unknownKeys` 与其余 key 的 `partialResult`。新的 `lookupAll` 改为逐个 key 返回 `Lookup`。
- `CacheWriteException.outcomeUnknown` 表示写入是否可能已到达 Redis。只有写入没有发出、或存储拒绝了它且没有修改 Redis 时为 `false`。SPI：存储以新的 `L1RejectedException` 报告发出之前被拒绝的命令，Redis 后端在断线期间即是如此。
- 带版本的 loader 返回不带版本的 `null`、而 Redis 中是带版本的内容时，这次填充被拒绝：不写入任何东西，计入 `cocache.fill.unversioned.absent`，缓存第一次告警。
- 新指标：`cocache.reads.unknown`（`CacheMetrics.readsUnknown`）与 `cocache.fill.unversioned.absent`（`CacheMetrics.unversionedAbsentRefusals`）。端点的本地状态 `UNRESOLVED` 改名为 `UNFILLED`。

默认值与线格式：

- 权威类型（`Store`、`VersionedStore`、`SetStore`）从自己的策略开始：`ttl` 永不过期、`localMaxAge` 30 秒、`absentTtl` 10 秒（[默认策略](./caches.md#store-defaults)）。它们的 `ttl` 只由声明与 `cocache.caches.[name].ttl` 设置（见[三层配置](#three-layer-config)）。
- `Store` 与 `VersionedStore` 写入写入标识，`Store` 另写入摘要，也只有这两个类型校验它。`Cache`（无论是否外部来源）两者都不写。派生缓存读到带摘要的值计入类型不符，`evict` 拒绝它。
- SPI：`ConditionalL1Store.deleteIfMatch(key, expected, frame)`（抽象方法；`FutureConditionalL1Store` 与 `ForwardingConditionalL1Store` 同样）在保存的摘要等于 `expected` 时删除值并发布帧。API 中它的结果是 `ConditionalDelete`。
- Spring：`@CoCache` 接口按它继承的类型创建，五个类型都不继承时启动失败。没有匹配的 loader bean 的 `Cache` 接口启动失败，除非声明 `source = EXTERNAL`；6.x 中它静默地没有 loader。权威类型上设置 `loader` 或 `source = EXTERNAL` 时启动失败。Spring Cache 与 `TransactionalInvalidator` 只接受派生的 `Cache`。`cocache.redis.set-cache-eviction-check` 改名为 `cocache.redis.store-eviction-check`，同时覆盖 `Store` 与 `VersionedStore`。删除 `CoCacheProperties.setPolicyFor`（见[三层配置](#three-layer-config)）。
- TCK：`CacheAccess` 创建每个类型（`cache`、`versionedCache`、`store`、`versionedStore`、`setStore`）。`EngineSpec` 覆盖 `Cache` 与 `Store`，`VersionedSpec` 覆盖 `VersionedCache` 与 `VersionedStore`，`SetEngineSpec` 覆盖 `SetStore`。`HookedBackend.rejectWrites` 让写入在发出之前以 `L1RejectedException` 被拒绝。

#### 库经 `CoCacheFactory` 创建缓存 {#cocache-factory}

- `CoCacheFactory`（`cocache-core`）是创建缓存的入口（[RFC 0005 §4.8](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）：每种 spec 一个 `create(spec)`；接口式声明用 `create(type, spec)`，`type` 必须是继承 spec 声明的那个类型的接口。starter 发布一个 `CoCacheFactory` bean，自己的接口式声明与 spec bean 也经它创建；注入它的库得到同样的定制器与 `cocache.*` 配置、端点与指标。见 [CoCacheFactory](./caches.md#factory)。
- 直接用 `CacheRuntime.create` 创建的缓存是*未分层*的：定制器与 `cocache.*` 配置对它不生效。它的启动日志以 `unlayered: …` 结尾，端点报告 `layered: false`；指向它的 `cocache.caches.[name]` 告警，并列在端点的 `ignoredConfiguration` 中。
- `CacheAdmin` 新增 `apiType`（缓存的 API 类型）、`layered` 与 `policyReport`；端点的缓存报告新增 `type`、`layered`、`ignoredConfiguration`、`policy` 与 `skippedConfiguration`（见[三层配置](#three-layer-config)）。
- `CacheRuntime.addCreationListener` 在之后创建的每个缓存之后回调 `CacheCreationListener`。starter 用它为每个缓存绑定指标，包括启动之后直接创建的缓存。

#### 三层配置 {#three-layer-config}

缓存的策略现在由声明前后的三个配置层逐字段合并而成（[RFC 0005 §4.8](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。见[配置如何叠加](./configuration.md#precedence)。

- **层**，由低到高：类型默认值（`DefaultPolicies`）、`cocache.defaults.cache.*` / `cocache.defaults.store.*`、声明、`CacheSpecCustomizer` bean、`cocache.overrides.cache.*` / `cocache.overrides.store.*`、`cocache.caches.[name].*`。`cache` 一节作用于 `Cache` 与 `VersionedCache`，`store` 一节作用于 `Store`、`VersionedStore` 与 `SetStore`。
- **默认值低于声明**：只填充声明没有写出的字段。设置了注解属性、`policy { … }` 中赋值（包括 `ttl = forever()`；嵌套的 `lease`、`load` 或 `local` 只写出值有变化的字段），或 spec 整体赋值 `policy`（写出全部字段），都算写出。`Spec.declaredFields` 列出这些字段。
- **覆盖只收紧**：`local-max-age`、`degraded-local-max-age`、`absent-ttl` 与 `Cache` 的 `ttl` 取最小值，`read-failure`、`fill-in-transaction` 与 `invalidate-fills-on-rollback` 取更严的模式。`overrides.cache.ttl` 还限制按调用给出的寿命（`ttlOf`、`put(key, value, ttl)`、`putAll(entries, ttl)`），计入新指标 `cocache.ttl.clamped`（`CacheMetrics.ttlClamped`，端点字段 `ttlClamped`）；更长的 `cocache.caches.[name].ttl` 把该缓存的上限抬到它，`forever` 取消上限。`overrides` 中的其它配置项一律跳过。
- **适用性**。全局层按缓存跳过不适用于其类型、该层不允许或被库锁定的配置项：创建时记录一行 `WARN`，并列在端点新增的 `skippedConfiguration` 中。`cocache.caches.[name]` 中不适用的配置项与未知的缓存名一样让启动失败；`cocache.caches-validation: warn`（默认 `fail`）对两者都只告警。指向未分层缓存的条目仍然只告警。见[哪些配置项适用](./configuration.md#applicability)与[校验](./configuration.md#validation)。
- **取值**。每个时长都必须带单位，包括 `cocache.redis.*`：`500ms`、`5s`、`2m`、`PT2M`。哨兵值显式：`forever`（`ttl`、`tombstone-ttl`）、`off` 或 `0s`（`refresh-window`）、`unlimited`（`load-max-concurrent`）。值在绑定时解析，写错的值让启动失败并指明配置键，例如 `cocache.defaults.cache.ttl: "60" needs a unit, e.g. 60s, 5m, PT2M.`。注解仍按秒。
- **新增的配置项**：`read-timeout`（`CachePolicy.readTimeout`）、`tombstone-ttl`，以及只能写在 `cocache.caches.[name]` 中的 `unknown-read` 与 `unlock`。`cocache.key-prefix` 在分层之外为所有缓存设置前缀；`cocache.caches.[name].key-prefix` 仍优先于它。
- **库的锁定**。`CoCacheFactory.create(spec) { lock(…); lockLayout(…); constrain(field) { … }; verify { … } }`（Java：`create(spec, Locks.builder("my-lib")….build())`）固定策略字段与存储布局。被锁定的字段报告为 `LOCKED`（`locked by …`），全局层跳过它们，`cocache.caches.[name]` 写出它们时启动失败，除非 `unlock` 列出了它们（该字段随之报告为 `UNLOCKED` 并告警），修改它们的定制器抛出异常。锁定的 `KEY_PREFIX` 不受 `cocache.key-prefix` 影响。见[锁定字段](./configuration.md#locks)。
- **校验连锁**。全局层让 `refresh-window` 不再小于 `local-max-age` 或 `ttl` 减去抖动、且 `cocache.caches.[name]` 没有设置这些字段时，这个缓存的窗口被关闭（`CLAMPED`，并告警）。只由声明引起的冲突，或牵涉 `cocache.caches.[name]` 所设字段的冲突，让启动失败。
- **报告**。每个已分层的缓存记录一行 `INFO`，列出不是来自类型默认值的字段及其来源。`GET /actuator/cocache/{name}` 新增 `policy`（每个字段的生效值与来源：`TYPE_DEFAULT`、`DEFAULTS`、`DECLARATION`、`CUSTOMIZER`、`OVERRIDES`、`CACHES`、`CLAMPED`、`LOCKED`、`UNLOCKED`）与 `skippedConfiguration`。`CacheAdmin.policyReport` 返回同一个 `PolicyReport`，未分层的缓存为 `null`。见[生效值与来源](./configuration.md#policy-report)。
- **驱逐检查**。存在权威缓存时，`allkeys-*` 总是让启动失败；读不到 `maxmemory-policy` 又没有配置 `cocache.redis.assume-maxmemory-policy` 时同样如此。`cocache.redis.store-eviction-check`（`warn`、`fail`、`off`）现在只决定 `volatile-*` 且有 `ttl` 有限的权威缓存这一种情形，`fail` 在这里让启动失败。见[驱逐检查](./configuration.md#eviction-check)。
- API（`cocache-core`）：`DefaultPolicies`；每个可配置字段一个对象的 `PolicyField`；哨兵类型 `Ttl`（`Forever`、`Finite`、`finiteOr`、`min`）、`RefreshWindow`（`Off`、`Of`）与 `Concurrency`（`Unlimited`、`Max`）；`Locks`、`LayoutField`、`PolicyReport` 与 `Layered`；`CachePolicy.ttlCeiling`；构建器辅助方法 `forever()`、`off()` 与 `unlimited()`。

升级时需要修改的地方：

| 之前 | 8.x | 须知 |
|------|-----|------|
| `cocache.defaults.<field>`，如 `cocache.defaults.ttl` | `cocache.defaults.cache.<field>`（`Cache`、`VersionedCache`）或 `cocache.defaults.store.<field>`（`Store`、`VersionedStore`、`SetStore`） | **语义变了。** `cocache.defaults.<field>` 覆盖声明（包括注解）；新的配置项低于声明，只填充声明没有写出的字段。要继续让某个值压过所有声明，用 `cocache.overrides.cache.<field>`（只限陈旧界限、`read-failure` 与两个事务模式）或 `cocache.caches.[name].<field>`。Spring Boot 静默忽略旧的配置项。 |
| `ttl-forever: true` | `ttl: forever` | Spring Boot 静默忽略 `ttl-forever`，依赖它的缓存于是取类型默认值：派生缓存为 1 小时。 |
| `cocache.defaults.key-prefix` | `cocache.key-prefix` | 配置仍优先于声明，库锁定了 `KEY_PREFIX` 时除外。Spring Boot 静默忽略旧的配置项，缓存于是退回声明的前缀（默认 `cocache:`）：派生缓存相当于冷启动，权威缓存则读到空的数据。 |
| 不带单位的数字：`cocache.defaults` 与 `cocache.caches` 下按秒（`ttl: 600`），`cocache.redis` 下按毫秒（`command-timeout: 2000`） | `ttl: 10m`、`command-timeout: 2s` | 不带单位的数字现在让启动失败，并指明配置键。 |
| `refresh-window: 0`、`ttl-jitter: 0` | `refresh-window: "off"`（或 `0s`）、`ttl-jitter: 0s` | `off` 要加引号：YAML 把不带引号的 `off` 读作 `false` |
| `load-max-concurrent: 0`（不限制） | `load-max-concurrent: unlimited` | `0` 让启动失败。 |
| `LoadPolicy(maxConcurrent = 0)` | `LoadPolicy(maxConcurrent = null)`，或在 `policy { … }` 中用 `unlimited()` | `maxConcurrent` 是 `Int?`，`0` 抛出 `IllegalArgumentException`。 |
| `CachePolicy.DEFAULT`、`StoreSpec.DEFAULT_POLICY`、`VersionedStoreSpec.DEFAULT_POLICY`、`SetStoreSpec.DEFAULT_POLICY` | `DefaultPolicies.CACHE`、`VERSIONED_CACHE`、`STORE`、`VERSIONED_STORE`、`SET_STORE` | `CachePolicy.builder()` 以 `DefaultPolicies.CACHE` 为起点。 |
| 在 spec 上用 `policy = …` 修改几个字段 | `policy { … }` / `updatePolicy(…)` | 整体策略视为写出全部字段，`cocache.defaults` 于是不再作用于这个缓存。 |
| — | `CacheLayers.apply(spec, locks)`，返回 `Layered`（`spec`、`report`） | 新增。`CacheLayers.NONE` 只保留声明，并执行约束。 |
| `CoCacheProperties.policyFor`、`setPolicyFor`、`versionedPolicyFor`、`keyPrefixFor`、`PolicyProperties.applyTo` | 删除 | 由 starter 的 `CacheAssembler` 合并各层。`CoCacheProperties.defaults` 与 `overrides` 是 `Layer(cache, store)`，策略与 `cocache.redis` 的时长按字符串绑定。 |
| `cocache.caches` 中未声明的名称总是让启动失败 | 默认启动失败；`cocache.caches-validation: warn` 时只告警 | 不适用于缓存类型的按缓存配置项同样处理。 |
| 驱逐检查：`allkeys-*` 与读不到策略只在 `store-eviction-check: fail` 时启动失败；`volatile-*` 且 `ttl` 有限时即使 `fail` 也只告警 | `allkeys-*`，以及读不到策略又没有 `assume-maxmemory-policy`，总是启动失败；`store-eviction-check` 只决定 `volatile-*` 且 `ttl` 有限的情形，`fail` 在这里启动失败 | `off` 不再跳过 `allkeys-*` 的检查。 |

#### 破坏性变更

- 配置由声明前后的三层合并而成：`cocache.defaults.<field>` 改为 `cocache.defaults.cache.<field>` 或 `cocache.defaults.store.<field>`，并且**低于**声明；`cocache.overrides.*` 只收紧；每个时长都必须带单位；若干配置项与常量改名。见[三层配置](#three-layer-config)。
- 接口代理只经 `CoCacheFactory.create(type, spec)` 取得：`CacheProxies.create` 改为内部方法，`CacheAssembler` 不再创建缓存（它是 starter 的 `CacheLayers`）。见[库经 `CoCacheFactory` 创建缓存](#cocache-factory)。
- 用户 API 拆分为 `Cache`、`VersionedCache`、`Store`、`VersionedStore` 与 `SetStore`，删除 `cocache-coroutines`：见[用户 API 按角色拆分](#api-types)。
- 挂起视图上的调用级 loader（`suspending().get(key) { … }`）不再在调用方的 dispatcher 或 `Dispatchers.Default` 上执行：它在这次加载之中执行，第一次挂起之后在 CoCache 的执行器上继续，`load-timeout` 会取消它。见[挂起视图直接调用缓存的核心](#suspending-native)。
- 基线改为 JDK 21（原为 JDK 17）。
- 存储 key 保持 6.x 的形状 `{keyPrefix}{namespace}:{encodedKey}`。失效频道改为 `{keyPrefix}inv:{namespace}`（6.x 为 `cocache:inv:{namespace}`，不含前缀），命名空间相同、前缀不同的应用不再收到彼此的失效。`pubsub` 模式的启动探测使用 `cocache:!probe:{a}` 与 `cocache:!probe:{b}`（6.x 为 `cocache:probe:{a}`，它也是命名空间 `probe` 的 key）。内部 key 放在 `{keyPrefix}!` 之下，任何命名空间都产生不了这个位置，`{keyPrefix}!meta:{namespace}` 预留。见[存储 key](./caches.md#storage-keys)。
- 命名空间必须符合 `[A-Za-z0-9._-]+`。含 `:`（或字符集之外任何字符）的命名空间在创建时以 `IllegalArgumentException` 失败，信息给出把前缀移到 `keyPrefix` 的写法：`namespace = "app:user"` 改为 `keyPrefix = "cocache:app:"` 与 `namespace = "user"`。6.x 中命名空间 `a` 与 `a:b` 的重叠因此不再可能。
- 缓存按前缀与命名空间登记。命名空间相同、前缀不同的两个缓存现在可以在同一个运行时中创建。重复时的错误为 `Namespace[x] with keyPrefix[p] is already used by another cache.`
- Redis ACL：频道模式为 `&{keyPrefix}inv:*`（默认 `&cocache:inv:*`），`pubsub` 模式另加 `&cocache:!probe:*`（6.x 为 `&cocache:probe:*`）；key 前缀不是 `cocache:` 时，探测的 key 还需要 `~cocache:!probe:*`。`keyPrefix` 为空时，key 与频道没有公共前缀：逐个列出命名空间（`~{namespace}:*`、`&inv:{namespace}`），另加 `~!*`，探测另加 `~cocache:!probe:* &cocache:!probe:*`。探测被拒绝时退回非原子广播并记录 `WARN`，不让启动失败。见 [Redis ACL](../operations/index.md#acl)。
- 在 Redis 上创建缓存时，向该缓存的频道发布一个不带 key 的帧，原子广播时在写脚本中发布。ACL 不放行这个频道时，创建以 `IllegalStateException` 失败并给出要放行的模式，而不是每次写入都在修改 Redis 之后才在广播处失败。暂时性错误照旧失败，ACL 拒绝也从不把后端降级为非原子广播。`ExternalInvalidator` 第一次用到一个命名空间时同样探测。
- 频道读不懂的失效帧（未知版本、截断、尾随字节）现在会重置该频道上的每个缓存，清空它的 L2。6.x 告警后丢弃，丢的就是一次失效。帧版本 `2` 预留给之后的 namespace 重置（`InvalidationFrame.NAMESPACE_RESET_VERSION`）。不带 key 的帧什么也不做，也不计入 `cocache.invalidations.received`。
- SPI：新增值类型 `Keyspace(keyPrefix, namespace)`，标识一个缓存的 key 与频道。`CoherenceBackend.store`、`InvalidationChannel.subscribe` / `publish` 与 `FutureInvalidationChannel.subscribe` / `publish` 改收 `Keyspace`，不再收命名空间字符串。后端按两者构造频道名，解码失败的帧重置订阅者，不带 key 的帧照常投递。每种 spec 都有 `Spec.keyspace`，给出缓存的 keyspace。
- `LoadPolicy.asyncTimeout` 改为 `LoadPolicy.timeout`，配置项 `load-async-timeout` 改为 `load-timeout`（默认 `30s`）。它不再只约束异步加载：等待别的调用方加载的读取，在这次加载进行了这么久之后以 `SourceLoadTimeoutException` 失败，之后的读取开始新的加载，不再排在卡住的同步 loader 后面。6.x 中同步读取会一直等下去。`cocache.load.timeouts` 两种超时都计数。
- `cocache-core` 在运行时依赖 `kotlinx-coroutines-core`。每种类型的阻塞、异步与挂起 API 都运行在同一份协议的协程实现上。开启断言（`-ea`，测试时的默认值）时，读取运行期间 kotlinx 会给线程名加上协程后缀（如 ` @coroutine#3`），阻塞的 loader 里也看得到。
- 运行时不再启动 `cocache-timer` 线程：等待 lease 与等待回源许可都是协程挂起。
- 异步与挂起视图只用一个执行器：`cocache.executor` 取代 `cocache.async-executor` 与 `cocache.blocking-executor`，`CacheRuntime.Builder.executor(…)` 取代 `asyncExecutor(…)` 与 `blockingExecutor(…)`，`CacheRuntime.executor` 取代 `CacheRuntime.blockingExecutor`。每次续接都派发给它，所以它必须容得下阻塞的任务。见[只用一个执行器](#one-executor)。
- `LoadObserver.observeAsync` 已删除：`observe` 同样看到异步与挂起的加载，由 CoCache 在自己的观测线程上调用。见[只用一个执行器](#one-executor)。
- `cocache-redis` 不再包含 CoCache 5.x 迁移工具：删除了 `CoCache5Migrator`、`CoCache5Migration`、`CoCache5Format`、`CoCache5KeyMapper`、`CoCache5MigrationOptions`、`CoCache5MigrationReport`、`CoCache5CacheReport` 与 `CoCache5MigrationException`（包 `me.ahoo.cocache.redis.migration`）。8.x 不需要读 5.x 的数据，因此不再附带这个转换工具。以 Redis 为唯一副本的 5.x 数据，先用 CoCache 6.x（6.5 起）迁移，见[用 `CoCache5Migrator` 迁移](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)。
- 回源许可（`load.max-concurrent`）对同步与异步调用方一律按到达顺序交接。6.x 的阻塞调用方直接争用释放出来的许可，可能抢在已在等待的异步调用方之前。
- `CacheRuntime` 关闭时仍在进行的异步读取以 `IllegalStateException("CacheRuntime closed.")` 失败。仍在进行的异步写入先做完 Redis 修改、广播与本地淘汰：成功时再以这个异常完成，失败时以自己的异常完成。
- 阻塞调用（`get`、`getAll`、`put`、`invalidate` 等）不再为每条 Redis 命令阻塞线程：命令与异步 API 一样发出，调用方停在 `runBlocking` 中等它们完成。因此中断调用方线程不再放弃 Redis 命令：被中断的调用方至多多等一个 `command-timeout`（默认 `2s`）。6.x 中等待立即以 `RedisException("Interrupted while waiting for Redis.")` 失败：写入把它包装为 `CacheWriteException` 抛出，读取把它当作 Redis 故障（默认从数据源加载）。在途的命令先完成或超时；之后读取释放它取得的 lease、不再调用 loader，调用抛出 `InterruptedException`。在中断生效之前已经完成的调用（如 L1 命中、命令已在途的 `put`）照常返回。两种情形都保留中断标志。超时而放弃的命令仍然不会在之后发出。
- **线格式 2**：8.x 写入的全部内容都是格式 2，lease、负缓存与集合也是（见[线格式](../architecture/index.md#wire-format)、[RFC 0005 §4.7](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。36 字节头部的第 3 字节（6.x 的保留字节）改为标志位，头部之后是段：版本（8 字节，标志位 bit 0）与 TLV 组成的扩展区（标志位 bit 7）。带版本的值把版本放在版本段而不是令牌位置，6.8 的 `VERSION_MARK` 已删除。集合的 `!f` 字段为 `"2"`；`!m` 字段存在且不是 `"0"` 时集合读不懂。`Cache` 的值、lease 与负缓存的头部仍是 36 字节，带版本的值另加 8 字节的版本段；`Store` 与 `VersionedStore` 写入的每个值另带 28 字节的写入标识。
- 8.x 不读 6.x 的数据。格式 1（6.x 的格式）与不是 CoCache 写入的内容一样，是缓存读不懂的内容：有 loader 的缓存回收它并从数据源重新加载，没有 loader 的缓存读取失败。8.x 与 6.x 的实例不能共用一个缓存。格式 2 中带本版本不认识的必须理解的标志位（bit 2–6）或状态的内容是更高的格式，存储把它报告为格式 3：有 loader 的缓存绕过它回源，任何读取都不回收、不覆盖它。读取只对没有这类标志位的格式 2 内容授予 lease 或刷新令牌，填充与释放只读 36 字节的头部（`GETRANGE`），版本段中从不是 `Versioned.NO_VERSION`。
- Redis ACL：脚本现在调用 `GETRANGE`、`STRLEN` 与 `HMGET`，不再调用 `HGET` 与 `HEXISTS`。升级前给已有用户加上 `+getrange +strlen +hmget`，见 [Redis ACL](../operations/index.md#acl)。
- 删除 `foreign-format`：`CachePolicy.foreignFormat`、`CachePolicy.Builder.foreignFormat`、`ForeignFormatMode`，以及配置项 `cocache.defaults.foreign-format` 与 `cocache.caches.[name].foreign-format`。有 loader 的读取回收读不懂的内容并重新加载，没有 loader 的读取以 `CacheReadException` 失败。6.x 中没有 loader 的缓存上的 `reclaim` 会删除唯一副本（[RFC 0005](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md) §4.7、§12 决定 6）。Spring Boot 与对待任何不认识的配置项一样忽略它。
- 条件写入（`putIfMatch`、`deleteIfMatch`）、按版本写入（`putIfNewer`、`invalidateIfNewer`、`deleteIfNewer`）与 `SetStore.add` / `remove` 遇到缓存读不懂的内容时一律拒绝：抛出 `CacheWriteException`（`cause` 为 `ForeignFormatException`），不修改 key；`getIfChanged` 同样抛出 `CacheReadException`。6.x 中 `foreign-format: reclaim` 让它们把不是 CoCache 写入的内容（格式 0）当作没有值：`putIfMatch(key, null, …)` 与 `putIfNewer` 覆盖它，`getIfChanged` 返回 `Absent`，`add` 用新成员替换整个 key。
- SPI：存储读不懂的内容从不被覆盖。条件写入与按版本写入没有 `foreignAsAbsent` 参数，遇到这类内容返回 `Unreadable`；集合成员的写入 `SetL1Store.addMembers` / `removeMembers` 原子地拒绝它，并返回它的格式（见下面挂起的 L1 SPI）。6.x 中会覆盖这类内容的集合成员写入，以及 Redis 脚本 `ADD_MEMBERS` 与 `REMOVE_MEMBERS` 已删除。
- SPI：L1 SPI 改为挂起形状（[RFC 0005 §4.3](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。`CoherenceBackend.store` 返回 `L1Store`，它的操作都是 `suspend` 函数。条件读写、按版本写入与集合成员的增删移到能力面上，由 `conditional()`、`versioned()` 与 `sets()` 返回，存储不支持时返回 `null`。删除 `CoherenceBackend.versionedWrites`，由 `versioned()` 取代。`InvalidationChannel.publish` 改为 `suspend`，`subscribe` 仍是阻塞的。Java 后端实现 `FutureL1Store` 与 `FutureInvalidationChannel`（方法返回 `CompletableFuture`），返回 `FutureL1Store.adapt(…)` 与 `FutureInvalidationChannel.adapt(…)`；装饰器继承 `ForwardingL1Store`。实现自己取消的 future 按 L1 故障处理，不当作调用方被取消。`L1Store` 没有 `close`：连接属于后端，运行时不再关闭存储。引擎从不取消 L1 调用，实现可以用可取消的 `await()` 等待。只实现阻塞的 `RemoteStore` 的后端不再可用：引擎不再把这样的存储放到阻塞执行器上执行。删除 `RemoteStore`、`AsyncRemoteStore` 与 `AsyncInvalidationChannel`。
- `CacheRuntime.create` 检查缓存需要的 L1 能力：`Store` 需要 `conditional()`，`VersionedCache` 与 `VersionedStore` 需要 `versioned()`，`SetStore` 需要 `sets()`；缺少时创建以 `UnsupportedOperationException` 失败，不注册任何东西。每个缓存创建时的日志给出它的类型，并列出它的命名空间的存储提供的能力，例如 `created as Store … L1 capabilities[conditional, versioned, sets]`。6.x 在这样的存储上 `getIfChanged` 退回普通读取。
- SPI：L1 的结果类型改名：`RemoteRead` 改为 `L1Read`，`RemoteConditionalRead` / `RemoteConditionalWrite` 改为 `L1ConditionalRead` / `L1ConditionalWrite`，`RemoteVersionedWrite` 改为 `L1VersionedWrite`。
- SPI：`Envelope.Scalar` 新增 `writer: Token?`（默认 `null`），即写入标识，引擎在 `Store` 与 `VersionedStore` 的每次标量写入中给出它。存储在每个写入标量的操作（`put`、`putAll`、`fill`、`fillAll`、`putIfMatch`、`putIfNewer`）中保存它，`read` 与 `readAll` 原样返回；它参与相等比较，不影响摘要。`VersionedL1Store.putIfNewer` 以 `IllegalArgumentException` 拒绝 `Versioned.NO_VERSION`。引擎只读与 `CoherenceBackend.format` 完全相同的内容，更低的格式与格式 `0` 一样是读不懂的内容（6.x 只对 `0` 如此）；更高的格式照旧绕开。`InMemoryBackend.FORMAT` 为 `2`。
- `ForeignFormatException` 带上本节点的格式：构造函数为 `(cacheName, storageKey, format, nodeFormat, cause)`，`newer` 由两者算出。删除 6.x 的两个构造函数。`SetStore` 读到更新格式的集合时抛出这个异常（仍是 `IllegalStateException`），不再是普通的 `IllegalStateException`。
- SPI：`L1Store.fill` 返回 `L1Fill`，不再返回 `Boolean`：写入时为 `Filled(advanced)`，没有写入时为 `Rejected(currentVersion)`；`fillAll` 逐项返回它。令牌不匹配是 `Rejected(currentVersion = null)`；版本规则见下。`reclaim` 比较 SPI 自己的 `ContentFingerprint`（内容的 SHA-1，由脚本计算），不再收 `Digest`。
- SPI：`L1Store.read`、`readAll` 与 `ConditionalL1Store.readIfChanged` 增加这次调用的 `timeout: Duration?`。`null` 为存储自己的命令超时；给出时必须为正，以命令超时为上限，存储以两者中较短的一个限定这次调用。`FutureL1Store`、它的能力面、`adapt` 与各 `Forwarding*` 类同样增加这个参数。引擎传入缓存的 `CachePolicy.readTimeout`（见下）。
- SPI 约定：取得或交回令牌的命令（`read`、`readAll`、`fill`、`fillAll`、`release`、`reclaim`）失败之后，除非命令在发出之前就被拒绝，存储都异步释放该令牌。令牌已不匹配的 `RELEASE` 什么也不做，所以迟到或重复的释放都无害。存储从不以 `CancellationException` 报告失败：在 JVM 上它就是协程的取消，引擎会把它当作调用方被取消。
- **摘要段**：`Store` 写入的值在头部带载荷的 SHA-256（标志位 bit 1，32 字节），与写入标识并列：这样的值比 `Cache` 的值多 60 字节（[线格式](../architecture/index.md#wire-format)，[RFC 0005 §4.7](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。CoCache 在客户端计算它，拿到载荷时校验：`Store` 读到载荷与摘要不一致的值，或不带摘要的值，读取以 `CacheReadException`（`cause` 为 `ForeignFormatException`）失败，key 不被修改。带摘要的值从不取得刷新令牌、从不被回收。`Cache` 或 `VersionedCache` 读到它时计入新指标 `cocache.type.mismatch`（`CacheMetrics.typeMismatches`）并记录一次日志：同一个 namespace 上还有 `Store`。
- `Digest` 是载荷的 SHA-256，带算法标识：`Digest(algorithm, bytes)`（`Digest.SHA_256`）、`Digest(bytes)`、`Digest.ofPayload(bytes)`、`bytes`，`toString()` 输出 `SHA-256:<hex>`。删除 `Digest.sha1`；6.x 保存的摘要（SHA-1）不会再匹配。
- 条件读写（`getIfChanged`、`putIfMatch`、`deleteIfMatch`）只作用于 `Store` 写入的值。没有摘要的值（`Cache` 写入的）、带版本的值、墓碑与被淘汰的带版本 key 都是读不懂的内容：`getIfChanged` 抛出 `CacheReadException`，`putIfMatch` 抛出 `CacheWriteException`，`cause` 都是 `ForeignFormatException`。对没有值的 key，`putIfMatch(key, null, value)` 照常写入。脚本只读头部（`GETRANGE` 与 `STRLEN`）、比较保存的摘要，摘要未变的 `getIfChanged` 在 Redis 中的成本与值的大小无关；Lua 不再读取整个值或计算 SHA-1。`getIfChanged` 返回值时，CoCache 重算摘要，不一致就抛出。
- **带版本的缓存提前刷新**：带版本的值取得刷新令牌，`cocache.defaults.cache.refresh-window` 作用于声明没有写出 `refreshWindow` 的 `VersionedCache`；带 `refreshWindow` 的 `VersionedCacheSpec` 是合法的。刷新只写回不比 Redis 中更旧的版本：loader 返回更旧的版本时，实例保留自己的副本，退避之后再试。写入方推送每一个版本的带版本缓存可以设置 `refreshWindow = off()`（或 `cocache.caches.[name].refresh-window: off`）。
- 带版本的缓存的本地副本从不退回更旧的版本：刷新的令牌被别的读取抢走、或写回失败，而 loader 返回比副本更旧的版本时，实例保留副本，退避之后再试；被丢弃的填充计入 `cocache.stale.discards`。
- 结果未知的带版本写回（填充）按写入处理：实例递增戳、丢掉本地副本（非原子广播时发布失效），因为超时或被排空的 `FILL` 仍可能稍后让版本前进，而这个实例上的读取者可能已经读到了旧版本。原子广播的后端上，它迟到的广播同样淘汰这个实例上的副本（[结果未知之后自己的消息](#own-frames)）。
- 填充遵循 Redis 中的版本：带版本的内容上，凭刷新令牌或 lease 的填充在版本更旧（或没有版本）时被拒绝，令牌在同一个脚本中清零；版本相等时续期，不发失效消息；版本更新时写入并广播，加载所在的实例按写入处理：丢掉本地副本，不把结果填进 L2。
- 端点的按 key `DELETE`（`CacheAdmin.invalidateEncoded`）在 `VersionedCache` 上保留版本：key 变为仍然拒绝旧版本的淘汰标记（状态 `E`，44 字节，寿命同墓碑）。下一次读取在其上取得 lease；loader 落后时，它的结果照常返回并在 L2 中保留 `degraded-local-max-age`，但不写入 Redis（`cocache.fill.rejections`）。失败时抛出，不在后台重试。见[`evict` 与 `purge`](./versioned-cache.md#evict)。
- 端点的按 key `DELETE` 默认拒绝删除唯一副本：`Store` 与 `SetStore` 需要 `management.endpoint.cocache.allow-store-delete=true`，`VersionedStore` 需要 `management.endpoint.cocache.allow-purge=true`。没有开启时请求返回 `403`，不做任何修改。见[删除唯一副本需要开关](#endpoint-switches)。
- 结果未知的 `Cache.put` 或 `putAll` 在默认的 `invalidate-failure: retry` 下不再抛出，而是登记补偿失效。见[补偿结果未知的写入](#compensated-puts)。
- **修复**：Redis 中已是给出的版本时，`putIfNewer` 与 `invalidateIfNewer` 在所有后端上都发布失效（不写入）；此前只有非原子广播的路径这样做。在 lease 上填充这个版本的加载不广播，写入方自己的 `putIfNewer` 返回 `Stale` 之后，别的实例仍可能持有更旧的副本直到 `local-max-age`。更旧的版本照常不发布。
- SPI：`Envelope.Scalar` 新增 `digest: Digest?`（默认 `null`），由引擎与写入标识一起给出。存储在每个写入标量的操作中把它保存为摘要段，`read`、`readAll` 与 `readIfChanged` 原样返回，不校验、不重算。`readIfChanged` 与 `putIfMatch` 比较保存的摘要，拒绝没有摘要的值与带版本的内容。`L1Fill` 现在承载版本规则：填充让版本前进或替换了淘汰标记、并且存储广播了它（只含这个 key，来源为填充令牌的节点）时为 `Filled(advanced = true)`，版本规则拒绝时为 `Rejected(currentVersion)`。`VersionedL1Store` 与 `FutureVersionedL1Store` 新增 `evictKeepingVersion(key, ttl, frame)`，返回新的 `L1Eviction`（`Evicted`、`Authoritative`、`Unreadable(format)`）。`L1ConditionalRead.Changed` 按值相等。

- Spring：classpath 中有 `spring-tx` 时，starter 的 `cocacheCacheManager` 是 CoCache 的 `TransactionAwareSpringCacheManager`，它的缓存是 `TransactionAwareSpringCache`。它们取代 Spring 的 `TransactionAwareCacheManagerProxy` 与 `TransactionAwareCacheDecorator`，检查或解包这两个类型的代码不再找到它们。事务内的 `@CacheEvict` 现在回滚时同样失效，之后对同一 key 的驱逐取代之前的 `@CachePut`，提交之后的失败交给 `CacheErrorHandler`，不再抛出。不用 Spring Boot 时，用 `TransactionAwareSpringCacheManager` 代替 `TransactionAwareCacheManagerProxy` 包装 `CoCacheSpringCacheManager`。见 [Spring：CoCache 自己的事务装饰器](#spring-transaction-decorator)。
- Spring：`TransactionalInvalidator` 每个事务一份登记，不再每个实例一份。经多个实例与 `evictIfPresent` 对同一缓存登记的失效在提交之后合并为一次 `invalidateAll`，失败一起抛出（第一个异常，其余作为 suppressed）。
- Spring：删除 `CoCacheSpringCacheManager(runtime, executor)` 与 `CoCacheSpringCacheManager.DEFAULT_EXECUTOR`，改用 `CoCacheSpringCacheManager(runtime)`。`CoCacheSpringCache(cache, admin, executor)` 保留：其执行器执行 `retrieve(key, loader)` 的方法体。配置项 `cocache.spring-cache.retrieve-executor` 同样删除：Spring Boot 不再绑定它，设置它也不再告警。

- `SourceLoadCancelledException` 从 `me.ahoo.cocache.coroutines` 移到 `me.ahoo.cocache.core`，并覆盖全部数据源：`CacheLoader` 自己抛出 `CancellationException`，或 `AsyncCacheLoader` 的 future 以它完成（其中的 `withTimeout`、HTTP 客户端取消了请求）时，共享这次加载的每个调用方都以 `SourceLoadCancelledException` 失败，原始异常是它的 `cause`。6.x 中这些调用方收到的就是那个 `CancellationException`，异步调用方的 future 因此看起来像是被取消了。

- starter 不再检查 6.0 删除的配置项（`cocache.redis.strict-failure`、`cocache.redis.eviction-channel`、`cocache.redis.missing-guard-sentinel`、`cocache.metrics.client-side-hits`、`cocache.load.*`、`cocache.next.*`）。它们不再以 `CoCache 6.0 removed these properties` 让启动失败，与其它未知的配置项一样被 Spring Boot 忽略。配置元数据中的相应条目也已删除。
- 运行时的默认执行器总是每个任务一个虚拟线程。为没有虚拟线程的 JDK 准备的后备（最多 512 个 `cocache-blocking-*` 守护线程的线程池）已删除，starter 也不再为 `Executors` 登记原生镜像的反射提示。
- wiki 不再收录 5.x 升级指南（`guide/migration-6`），[6.x 分支](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)保留它。删除 `cocache-migrate` agent skill，8.x 不提供升级 skill。

- SPI：`InvalidationListener.onInvalidated` 收到的是**编码后的 key**，即存储 key 中 `{keyPrefix}{namespace}:` 之后的部分（`KeyEncoder` 的输出、`ExternalInvalidator` 的参数），不是存储 key。通道用新增的 `Keyspace.encodedKeys(…)` 转换帧中的 key（同时去掉不属于这个 keyspace 的 key），并按订阅的先后依次回调同一 keyspace 的订阅者，因此缓存创建之后加入的订阅者被回调时，缓存已经丢弃了本地副本。自己订阅通道、从 key 中剥掉 `"$namespace:"` 的代码必须改为直接使用收到的 key，否则每一条通知都被静默忽略。`BackendProtocolSpec` 的用例 `listenersReceiveEncodedKeysInSubscriptionOrder` 检查这两条规则。

- Spring：`CoCacheSpringCache.retrieve(key)`（Spring 在返回 `CompletableFuture`、`Mono` 或 `Flux` 的 `@Cacheable` 方法上调用它）在 Redis 没有答案（`Lookup.Unknown`）时与 `get(key)` 一样以 `CacheReadException` 失败，不再当作未命中。三种方法上 Spring 都把失败交给 `CacheErrorHandler`；`unknownRead = ABSENT` 仍然读作未命中。见 [Redis 故障时](./spring-cache.md#failures)。
- Spring：缓存操作（`@Cacheable`、`@CachePut` 或 `@CacheEvict`，不论 `sync`）指向不是 `Cache` 的 CoCache 缓存（`Store`、`VersionedStore`、`SetStore`、`VersionedCache`）时启动失败。之前要到第一次调用才以“找不到缓存”失败。见[启动检查](./spring-cache.md#sync-check)。
- Spring：默认关注 Spring 读写事务内的加载（见下一节）。回滚的事务现在失效它加载的内容，事务内驱逐过的 key 在该事务内私有加载：设置 `cocache.defaults.cache.invalidate-fills-on-rollback: false` 与 `cocache.defaults.cache.fill-in-transaction: allow` 可保持 6.x 的行为。

#### 新增：Spring 事务内的加载 {#transactional-loads}

见 [Spring Cache：事务内的回源](./spring-cache.md#transactional-loads)。

- 读写事务内带数据源的同步读取（`@Cacheable(sync = true)`、`get`、`lookup`、`getAll`、`get(key, loader)`）可能加载到事务写入、却永远不会提交的行。CoCache 现在记录这类加载写入 Redis 或 L2 的每个 key（包括因 Redis 故障只写入本实例 L2 的填充），在事务回滚、提交结果未知或 `NESTED` 事务回滚到 savepoint 时失效它们（`invalidate-fills-on-rollback`，默认开启）。6.x 中除非事务内驱逐过这个 key，这一行会留在 Redis 中直到 `ttl`。
- `fill-in-transaction`（默认 `registered-keys`）：一个 key 在事务中登记失效之后，事务内再次加载它是私有的：不申请 lease、不写 Redis 与 L2、不与其它调用方共享。登记时还会立即丢弃本实例的副本。`private` 让写事务内的全部加载都私有，`allow` 关闭这一机制。私有加载计入新增的指标 `cocache.fills.gated`（`CacheMetrics.fillsGated`）。
- 这类事务内的调用方领头加载时，同一实例上并发的调用方不再拿它的结果，而是各自加载。
- 两项配置按缓存生效，与策略字段一样分层：`cocache.defaults.cache.*`、`cocache.overrides.cache.*`（取更严的值：`private` 严于 `registered-keys` 严于 `allow`，`true` 严于 `false`）与 `cocache.caches.[name].*`，作用于 `Cache` 与 `VersionedCache`。端点的 `policy` 列出它们及来源。两项都关闭的缓存不感知事务，如同没有安装钩子。未分层的缓存取两者的默认值。
- 只读事务、异步与挂起调用、提前刷新与响应式事务都不受关注。读取未命中 L2 时，在调用方线程上读一次事务状态。
- 登记到事务的 key 按 namespace 与编码后的 key 匹配，所以经接口缓存的代理调用 `TransactionalInvalidator`，同样取代经 Spring Cache 对同一 key 的 `@CachePut`。
- `cocache-core` 新增钩子 `FillObserver`、`FillScope` 与 `FillKey`，经 `CacheRuntime.Builder.fillObserver(…)` 设置（默认 `FillObserver.NONE`）。引擎调用 `FillObserver.enter(cacheName)`，默认同 `enter()`。`cocache-spring` 的实现是 `TransactionalFillObserver(Predicate<String>, Function<String, FillInTransaction>)`，两个值都按缓存名查找。classpath 中有 `spring-tx` 时 starter 把它注册为 `cocacheFillObserver`，读取 `TransactionalFillModes`。

#### 新增：按缓存的读取时限与只广播的失效

- `CachePolicy.readTimeout`（`CachePolicy.Builder.readTimeout(…)`，默认不设置）限定缓存的每次 Redis 读取（`get`、`getAll`、`getIfChanged`），存储以它的命令超时为上限。超时按 Redis 读取失败处理：带 loader 的读取由 `read-failure` 决定，不带 loader 的读取为 `Unknown`（由 `unknownRead` 决定），`getIfChanged` 抛出，读取取得的 lease 被释放。用于不能回退到 loader、又不能在 Redis 卡顿时等满 `command-timeout` 的缓存，例如撤销表。它的配置项是 `read-timeout`（见[三层配置](#three-layer-config)）。`EngineSpec` 增加可选的 `pause()` 钩子，用例 `readTimeoutBoundsEveryL1Read` 检查它。
- `ExternalInvalidator.broadcast(namespace, encodedKeys)` 只发布失效消息、不修改 Redis：各实例丢弃本地副本并从 Redis 重新读取。Redis 中已是正确的值时使用它。`POST /actuator/cocache/{name}/{key}` 在端点上为一个 key 做同样的事（`CacheAdmin.broadcastEncoded`）：对任何类型都不需要开关，只需要端点的写权限（见[只广播失效](../operations/observability.md#broadcast-key)）。`invalidate` 会删除 key，用在没有 loader 的缓存的命名空间上就是删除唯一的一份数据。
- 以空的 `keyPrefix` 创建缓存时记录告警：它的 key 与频道没有公共前缀，ACL 与按前缀的运维只能逐个写出命名空间。

#### 行为变化：挂起视图直接调用缓存的核心 {#suspending-native}

挂起视图不再包装异步视图，而是直接调用缓存的核心（[RFC 0005 §4.4](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。

- L2 命中返回时不挂起、不切换 dispatcher、不分配 future。
- 未命中、写入与条件读取从第一次挂起起在 CoCache 的执行器上执行，调用方从 CoCache 的线程上恢复，从不从 Redis 客户端的线程上恢复。用 `Dispatchers.Unconfined` 的调用方（Spring WebFlux 处理器）因此不会再在 Lettuce 的事件循环上继续执行。
- 调用方的上下文元素（追踪上下文、`MDCContext` 等 `ThreadContextElement`，协程名）随共享加载传递，不带调用方的 `Job` 与 dispatcher；声明的 `AsyncCacheLoader` 现在也看得到它们。
- 调用级 loader 在这次加载之中执行：在调用方线程上开始，之后在 CoCache 的执行器上继续（之前：在调用方的 dispatcher 上执行，没有 dispatcher 或在 `runBlocking` 的事件循环上时在 `Dispatchers.Default` 上）。`load-timeout` 到期与运行时关闭都会取消它。阻塞调用请包在 `withContext(Dispatchers.IO)` 中。
- 挂起方法抛出原始的异常实例，协程的调试模式下也是。

#### 行为变化：异步与挂起视图只用一个执行器 {#one-executor}

异步执行器与阻塞执行器合并为一个（[RFC 0005 §4.4、§5](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。

- `cocache.executor` 取代 `cocache.async-executor` 与 `cocache.blocking-executor`。它指定一个 `Executor` bean 的名称，规则与 `cocache.refresh-executor` 相同：只按名称解析，bean 不存在或不是 `Executor` 时启动失败，由容器管理（`CacheRuntime.close()` 不会关闭它），并在运行时之后才销毁。Spring Boot 的 `applicationTaskExecutor` 仍可显式指定：`cocache.executor=applicationTaskExecutor`。不用 Spring 时，`CacheRuntime.Builder.executor(…)`（Kotlin DSL：`executor = …`）取代 `asyncExecutor(…)` 与 `blockingExecutor(…)`，`CacheRuntime.executor` 取代 `CacheRuntime.blockingExecutor`。
- 不设置时，运行时为每个任务启动一个虚拟线程，线程名 `cocache-worker-N`。之前的默认值是执行续接的 `ForkJoinPool`（`cocache-async-*`）加上执行阻塞 loader 的未命名虚拟线程。
- 异步与挂起视图的每一步都在它上面执行：Redis 命令或 loader 的 future 完成之后的每次恢复都是它上面的一个新任务，从不在完成上一步的线程（Lettuce 的 I/O 线程、loader 自己的线程）上就地继续。“上一步在执行器上完成时就地执行续接”的捷径已删除。共享加载、经异步与挂起视图调用的同步 loader、Spring Cache `retrieve(key, loader)` 的方法体（异步或响应式方法上的 `@Cacheable(sync = true)`）也在它上面执行。阻塞 API 从不使用它。
- 因此它必须容得下阻塞的任务：不要给它队列，也不要只给少量线程。JDK 21–23 上，在 `synchronized` 块内阻塞的 loader 会钉住虚拟线程的载体线程（JEP 491 在 JDK 24 修复），因此建议 JDK 24 及以上，或使用平台线程池。见[执行器](./configuration.md#executors)。
- `LoadObserver.observeAsync` 已删除，`LoadObserver` 只有 `observe`。对异步与挂起的加载，CoCache 在自己的虚拟线程上调用 `observe`，每次被观测的加载一个（`cocache-observe-N`），从不在调用方线程上，也不在 `cocache.executor` 上。这个线程在整个加载期间等待，观测因此覆盖整个加载，直到 loader 的 future 完成；引擎超时记为结果 `timeout`。加载从这个线程上开始，`loadAsync` 的同步部分因此看得到观测器设置的线程局部状态（如 Micrometer 的当前 `Observation`），追踪上下文可以传下去。只实现了 `observe` 的观测器现在也能看到异步加载，之前什么也看不到。`MicrometerLoadObserver` 不再有异步的覆盖方法，标签不变：`cocache.load`，带 `cache`、`operation`、`outcome`（`success`、`error`、`timeout`）与 `key.count`。

#### 行为变化：关闭运行时会等待在途的 Redis 步骤

- `CacheRuntime.close()` 在关闭执行器之前至多等待 `closeTimeout`（默认 5 秒，`CacheRuntime.Builder.closeTimeout`；Spring Boot starter 取 `cocache.redis.command-timeout` 的两倍、至少 5 秒，命令超时高于 5 秒时 `close()` 因此不会在命令仍在途时返回），让在途的异步调用做完不能跳过的 Redis 步骤：释放 lease、后端不支持原子广播时写入之后的广播，以及已经发出的命令。后端要晚于运行时关闭；Spring Boot starter 已经如此，因为运行时 bean 依赖后端。之前 `close()` 立即返回，紧接着关闭的后端可能让这些步骤失败：其它节点的本地旧副本留到 `local-max-age`，lease 留到 `lease-ttl`。同步调用在调用方自己的线程上运行，不在等待之列。

#### 行为变化：补偿结果未知的写入 {#compensated-puts}

- 结果未知（超时、应答途中断线）的 `Cache.put` 或 `putAll`，在 `invalidate-failure` 为 `retry`（派生缓存的默认值）时不再抛出。它的值现在或之后可能在 Redis 中，所以 CoCache 用与失败的 `invalidate` 相同的重试队列登记这些 key 的失效，这些 key 收敛到“从数据源重新加载”（[RFC 0005 §4.6](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。登记期间，该实例上的未命中跳过 Redis。迟到的写入晚于补偿的删除执行时，它的值保留到自己的 TTL。
- 确定未执行的写入（`CacheWriteException.outcomeUnknown = false`）照常抛出，不登记任何东西。`invalidate-failure: throw` 时，失败的写入一律抛出。`Store` 与 `SetStore` 的写入从不补偿。
- 告警日志为 `Cache[…] - put […] failed, retrying the invalidation.`（失败的 `invalidate` 为 `invalidate […] failed, retrying the invalidation.`）。

#### 新增：`@CoCache(unknownRead)`

- `@CoCache(unknownRead = CoCache.UnknownRead.ABSENT)` 在接口式声明上设置 spec 的 `unknownRead`：不带 loader 的读取遇到 Redis 故障时返回 `null`，而不是抛出（[`Unknown`](./caches.md#unknown)）。它用于 `Store`、`VersionedStore` 与 `source = EXTERNAL` 的 `Cache`；其它接口上的 `ABSENT` 会启动失败。

#### 行为变化：删除唯一副本需要开关 {#endpoint-switches}

- `Store` 或 `SetStore` 上的 `DELETE /actuator/cocache/{name}/{key}` 需要 `management.endpoint.cocache.allow-store-delete=true`，`VersionedStore` 上的（即 purge）需要 `management.endpoint.cocache.allow-purge=true`。两者默认都是 `false`；没有开启时请求返回 `403`，说明要开启的开关，不做任何修改。失效 `Cache` 的 key 与淘汰 `VersionedCache` 的 key 不需要开关（[可观测性](../operations/observability.md#invalidate-key)）。
- `DELETE /actuator/cocache/{name}/{key}?purge=true` 清除 `VersionedCache` 或 `VersionedStore` 的 key 并丢掉版本，需要 `allow-purge`；其它类型返回 `400`。
- 按 key `DELETE` 的报告新增字段 `deletion`（`INVALIDATE`、`EVICT`、`DELETE`、`PURGE` 或 `CLEAR`），`CacheAdmin` 新增 `keyDeletion` 与 `purgeEncoded(encodedKey)`。

#### 行为变化：被中断的加载的等待者改为自己加载

- 多个读取等待同一次加载、而执行它的线程被中断（或它的协程被取消）时，这个线程仍收到原始异常；等待的读取不再随之失败，而是各自重试一次，再合并到被中断的加载时就自己加载。批量读取对受影响的 key 同样处理。6.x 中所有等待者都以被中断线程的异常失败。
- 只有执行加载的线程被中断、或它的协程被取消时，才算加载被中断。其余失败与 6.x 一样交给等待的读取，包括 loader 自己的 `CancellationException`（见上面的 `SourceLoadCancelledException`），以及调用方线程之外的线程上的 `InterruptedException`。

#### 性能：编译 key 模板

- `@CoCache(keyExpression)` 与 `@JoinCacheable(joinKeyExpression)` 的模板每次调用都要求值，现在以 SpEL 的编译模式（`SpelCompilerMode.MIXED`）执行：先解释执行，求值一定次数之后编译成字节码。不能编译的模板（如投影与选择）一直解释执行；编译后的代码失败时（如 key 的类变了）退回解释执行。结果与之前相同。原生镜像中一律解释执行。

#### 性能：L2 命中不再拼接 Redis key

- 本地（L2）副本改以编码后的 key 为 key，不再用完整的 Redis key（`{keyPrefix}{namespace}:{key}`），由 L2 回答的读取因此不再拼接、哈希一个新字符串。命中路径基准中，单个缓存的 L2 命中吞吐约为之前的 2.6 倍（同步、异步与接口代理都一样），在三个配置不同的缓存之间交替读取时 1 线程快 68%、8 线程快 8%。L1 命中不变。Redis 中的 key 与失效消息不变。

#### 修复：运行时关闭时不再放弃异步读取的 Redis 命令

- `CacheRuntime` 关闭时，正在等待 Redis 的异步读取会立即停止等待，并发出一条不等待结果的释放。后端不按发出顺序执行命令时（或遇到 Redis Cluster 重定向），释放可能先生效，读取随后取得的 lease 要到 `lease-ttl` 才回收，其间其它实例对这个 key 的未命中都要等 `lease-wait`。现在读取等到命令完成、释放取得的令牌，再像以前一样以 `IllegalStateException("CacheRuntime closed.")` 失败。配置了 `LoadObserver` 时，等待 lease 的重读取得的 lease 同样被释放。

#### 修复：写入返回之后不再出现旧的本地副本

- 在并发写入之前刚读过 Redis 的加载，仍可能在写入返回之后把旧值写进本地（L2）副本，直到它自己的复核撤销为止；这段时间里本实例紧接着写入的读取可能读到旧值。现在本地副本在 key 的锁内一步完成校验与写入，写入返回之后，本实例的本地副本不会再出现更旧的值。

#### 修复：迟到执行的写入的广播淘汰写入方自己的旧副本 {#own-frames}

- 结果未知的写入（超时或连接断开的 `put`、`putAll`、`invalidate`、集合写入或按版本写入；发出之前就被拒绝的不算）可能稍后才执行，并广播它的失效。写入方实例因为这条消息来自自己而跳过它，于是它在失败与迟到执行之间加载的旧副本留在 L2 中，直到 `local-max-age`。现在从失败起 `local-max-age` 之内，该实例对这些 key 上自己的消息按其它实例的消息处理：丢掉自己的副本。这些消息不计入 `cocache.invalidations.received`。结果未知的带版本写回（填充）同样如此（[RFC 0005 §4.6](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。
- 只对原子广播的后端（Redis 的默认模式）。`channel-mode: sharded`，或原子广播探测失败时，迟到执行的命令不带广播，上界仍是 `local-max-age`。

#### 修复：`SetStore` 的批量读取一次批量读 Redis

- `SetStore` 的 `getAll` 与 `lookupAll`（同步、异步与挂起视图）对 L2 未命中的 key 发出一次 `readAll`（与同一 key 在途的读取合并），不再逐个 key 读 Redis（[RFC 0005 §9](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0005-v8-target-architecture.md)）。内容读不懂的 key 仍让这次调用失败，其余 key 先填充完。

#### 新增：`cocache.refresh.skipped`

- 到期却没有运行的提前刷新的计数：刷新令牌在别的实例手里，本实例只重新读了 Redis 并退避；或缓存提前刷新、副本却没有刷新点，因为它的剩余寿命不长于 `refresh-window`，或刷新只会读到同样的内容。`CacheMetrics.refreshSkipped`，见[刷新的指标](../operations/observability.md)。

#### 修复：批量读取中一个 key 重新加载失败，不再拖累整批

- `getAll` 先整批回源并写回，再逐个回收损坏的 key。损坏的 key 重新加载失败时，其余 key 照常写回 Redis（或释放 lease），整批随后以第一个失败结束。6.x 的阻塞路径先回收损坏的 key、失败即中断，其余 key 的 lease 留到过期，其它实例读这些 key 时要先等 `lease.wait`。

#### 修复：Spring 事务不再丢失失效

`6.x` 分支同样修复。见 [Spring Cache 的事务](./spring-cache.md#transactions)。

- **事务内的 `@CacheEvict(beforeInvocation = true)`**：Spring 对它调用 `evictIfPresent`，Spring 的 `TransactionAwareCacheDecorator` 直接委托这个调用，所以 key 只在提交之前失效。驱逐与提交之间，另一个实例上的读取可能把已提交的旧行重新加载进 Redis，之后再没有失效，所有实例在 `ttl` 内都读到旧值。`evictIfPresent` 仍按 Spring 的要求立即失效，事务内现在还把 key 登记到 `TransactionalInvalidator`，提交、回滚或回滚到 savepoint 时再失效一次。没有事务或没有 `spring-tx` 时行为不变。
- **回滚到 savepoint（`NESTED`）**：嵌套事务回滚到 savepoint 时，Spring 不对外层事务的同步调用 `afterCompletion`，外层之后提交时报告的是提交。嵌套段内的读取放进 Redis 的未提交行，在外层事务结束之前对所有实例（包括外层事务自己）可见。`TransactionalInvalidator` 现在处理 `savepointRollback`（Spring 6.2 起）：失效本事务到目前为止登记的全部 key，登记保留，事务结束时再失效一次。这里的失败只记录日志、不抛出：Spring 在把数据库回滚到 savepoint 之前调用 `savepointRollback`，抛出会跳过这次回滚。
- `6.x` 分支上，嵌套事务内的 `@CachePut` 在嵌套事务回滚到 savepoint 之后，仍会在外层事务提交时写入它的值。8.0 丢弃它，见下一节。

#### Spring：CoCache 自己的事务装饰器 {#spring-transaction-decorator}

见 [Spring Cache 的事务](./spring-cache.md#transactions)。

- **`@CacheEvict` 回滚时同样失效**。Spring 的装饰器只在提交之后执行它。同一事务内的 `@Cacheable(sync = true)` 读取可能把未提交的行加载进 Redis，回滚之后这一行留到 `ttl`；6.9.0 changelog 把它列为不覆盖的情形。现在 key 登记到事务，提交之后与回滚之后都失效。
- **后面的驱逐优先**。提交时先执行登记的失效，再执行推迟的、之后没有同一 key 失效的 `@CachePut` 写入。对同一个 key 先 `@CachePut` 再 `@CacheEvict`，结果是 key 被驱逐。
- **savepoint**：`NESTED` 事务或编程式 savepoint 回滚时，丢弃 savepoint 之后登记的写入。此前回滚了的嵌套事务里的 `@CachePut` 仍在外层提交时写入。
- **提交之后的失败交给 `CacheErrorHandler`**（缓存拦截器的，与事务之外一样），不再抛给数据已经提交、会去重试的调用方。处理器重新抛出时（Spring 默认的处理器就是如此），以 `ERROR` 记录日志，不再抛出。Spring 也因此照常调用其余同步的 `afterCommit`，抛出时它们会被跳过。
- `@CacheEvict(allEntries = true)` 仍只清空本实例的 L2，现在每个缓存第一次调用时记录一条 `WARN`。全集群清空随之后 8.x 的 namespace 重置加入。
- 缓存通知与事务通知的 order 相同时，starter 在启动时记录一条 `WARN`。两者默认都是 `LOWEST_PRECEDENCE`，谁在外层取决于注册顺序。声明 `@EnableTransactionManagement(order = Ordered.LOWEST_PRECEDENCE - 1)` 让事务在外层。见[事务通知在外层](./spring-cache.md#advice-order)。

#### Spring：可选的降级 `CacheErrorHandler`

- `cocache.spring-cache.degrade-on-error: true` 为 Spring 的缓存拦截器换上 `DegradingCacheErrorHandler`。它只对 CoCache 缓存生效：读写失败只记录日志、不重新抛出，Redis 故障期间不带 sync 的 `@Cacheable` 因此执行方法，与 `sync = true` 一样。失败的失效与清空、其它缓存的失败仍交给原来配置的处理器，它成为委托。见 [Redis 故障时](./spring-cache.md#failures)。

#### Redis：存储原生挂起

- `RedisBackend.store` 返回原生挂起的存储：以 Lettuce 的异步命令发出，等待期间不占线程；`readAll` 与 `fillAll` 先发出全部命令再一起等待。失效通道的 `publish` 同样挂起。命令、脚本与线格式不变。
- **Lettuce 取消的命令按 Redis 故障处理。** Lettuce 在重置或关闭连接时取消的命令，现在以 `RedisException` 失败，cause 是那次取消。6.x 中它以 `CancellationException` 到达核心，被当作调用方自己的取消：读取不降级回源，等待它的读者各自加载。
- **断线之后 lease 更早收回。** 读取、回收、填充或释放失败时，除非命令在发出之前就被拒绝，现在都释放它的令牌；断线期间被拒绝的释放按退避（100 ms 起倍增，至多 2 s）重发，直到执行、令牌过期或后端关闭。6.x 只在超时或中断时释放，所以断线时在途的读取取得的 lease 要留到 `lease-ttl`，期间全集群对该 key 的未命中都要先等 `lease-wait`。
- **修复：断线导致失败的批量读取会释放其余的 lease。** Lettuce 以同一个异常结束全部在途的命令。6.x 中 `getAll` 因此抛出 `IllegalArgumentException: Self-suppression not permitted`，而不是 Redis 的错误，批量中其余读取取得的 lease 留到 `lease-ttl`；批量写入（`putAll`、`invalidate`）同样抛出这个 `IllegalArgumentException`。现在抛出的是 Redis 的错误，lease 也被释放。
- 应答的解析（解析头部、拷贝值或集合成员）在阻塞 API 的调用方线程上、异步 API 的运行时执行器上进行，不再在 Lettuce 的 I/O 线程上。
- 跨多个组的批量写入（`putAll`、`invalidate`）同时发出全部组，失败时约等一个 `command-timeout`，不再每组各等一个。

#### TCK

- **破坏性变更：** 每个套件（`BackendProtocolSpec`、`EngineSpec`、`SetEngineSpec`、`MultiNodeSpec`、`FaultSpec`、`VersionedSpec`）都有抽象的 `expectedCapabilities: Set<L1Capability>`（`CONDITIONAL`、`VERSIONED`、`SETS`），没有默认值：没有声明它的子类不再能编译。每个套件新增的 `storeProvidesExactlyTheDeclaredCapabilities` 在以下情形失败：存储提供了没有声明的能力、缺少声明了的能力，或 `conditional()`、`versioned()`、`sets()` 再次调用时返回另一个对象。需要某个能力的用例只在它没有声明时跳过：没有 `SETS` 或 `VERSIONED` 时，`SetEngineSpec` 与 `VersionedSpec` 跳过全部用例。删除 `EngineSpec.supportsConditionalWrites`，改为不声明 `CONDITIONAL`。`L1Capability` 只存在于 TCK 中：存储的访问器仍是表达能力的唯一方式。见[声明能力](../architecture/extending.md#expected-capabilities)。
- `FaultSpec.cancelledCommandsAreL1FaultsNotCancellations` 检查存储底下的客户端取消的命令（`FutureL1Store` 取消的 future、Lettuce 的连接重置）：读取回退到 loader，并把结果交给等在它上面的读取方；`put` 以 `CacheWriteException` 失败；没有调用方看到 `CancellationException`；L1 恢复之后，被取消的读取的 lease 已不存在。覆盖新钩子 `commandCancellation()`（返回 `CommandCancellation`：`hold`、`cancel`、`close`）时运行，默认的 `null` 跳过它。CoCache 在经 `FutureL1Store.adapt` 的内存后端与单机 Redis 上运行它。`HookedBackend.puts` 为单 key 的 `put` 计数。
- CoCache 在经 `FutureL1Store.adapt` 的内存后端（Java 后端走的路径）与没有任何可选能力的存储上运行整套 TCK。两种视图现在调用同一个存储，所以 Redis 上的异步视图只在经典 Pub/Sub 上把每个引擎套件重跑一遍。
- **破坏性变更：** TCK 删除了 `AsyncEngineSpec`、`AsyncSetEngineSpec`、`AsyncMultiNodeSpec`、`AsyncFaultSpec` 与 `AsyncVersionedSpec`。改为继承 `EngineSpec`、`SetEngineSpec`、`MultiNodeSpec`、`FaultSpec` 或 `VersionedSpec`；还想经异步视图运行某个套件时，覆盖 `access = CacheAccess.ASYNC`。异步专有的用例（取消、完成线程、等待不占线程、超时、重入）测的是核心而不是后端，已移到 CoCache 自己的测试中。
- **破坏性变更：** `BackendProtocolSpec` 改为挂起形状：用例经 `Suspending.await`（TCK 新增，只用 Kotlin 标准库）直接调用 `L1Store`，集合成员的用例要求 `sets()`。删除 `AsyncBackendProtocolSpec`；Java 后端对 `FutureL1Store.adapt` 返回的存储运行 `BackendProtocolSpec`。`HookedBackend` 以 `ForwardingL1Store` 与 `Forwarding*` 能力面包装存储，只保留被包装的存储有的能力面；钩子在调用所在的协程里、被包装的存储返回之后执行，`ioExecutor` 送达每个调用的结果。`HookedBackend.versionedWrites` 随 SPI 属性一起删除。
- **破坏性变更：** TCK 随上面的 SPI 变化：`L1Fill`、`ContentFingerprint`、`timeout` 参数与 `L1*` 结果类型。`HookedBackend.afterFill` 收到 `L1Fill` 结果，不再是 `Boolean`。
- **破坏性变更：** TCK 随摘要段与状态 `E` 变化。新用例 `BackendProtocolSpec.segmentsRoundTripThroughEveryScalarWrite` 检查存储经 `put`、`putAll`、`fill`、`fillAll`、`putIfMatch` 与 `putIfNewer` 保存 `Envelope.Scalar.writer` 与 `digest`（声明了 `VERSIONED` 时还有 `version`），`read` 与 `readAll` 原样返回它们；其他新用例检查带摘要的值不取得刷新令牌、从不被回收，条件读写比较保存的摘要并拒绝没有摘要的值，`E` 上的 lease 在超过 lease 寿命之后被抢占。`VersionedSpec.versionedContentIsNeverRefreshedOrReclaimed` 改名为 `versionedContentIsRefreshedButNeverReclaimed`，新用例覆盖填充的版本规则、`E` 上的每个脚本、`evictKeepingVersion`、带版本的缓存的提前刷新与按 key 淘汰。`EngineSpec` 检查只有 `Store` 写入摘要、它的读取遇到被篡改或缺失的摘要时失败、`Cache` 计入类型不符、条件读取校验它返回的值；`writeRemoteSilently` 新增可选的 `digest` 参数，`writeAuthoritativeSilently` 写入带摘要的值。
- `BackendProtocolSpec` 增加 `pause()` 钩子，新用例 `readTimeoutBoundsTheCallAndReleasesItsLease` 检查：L1 卡顿时，带短 `timeout` 的读取在大约这么长的时间内以 L1 故障失败，它请求的 lease 在之后被释放。`pause()` 返回 `null`（默认）时跳过。`InMemoryBackend` 为此增加 `stall()` 与构造参数 `commandTimeout`：卡顿期间的操作最多等它的时限，超时的操作永远不执行。
- `FaultSpec.lateOutcomeUnknownPutEvictsTheWritersOwnStaleCopy` 在原子广播的后端上覆盖[自己的消息的修复](#own-frames)，其它后端上跳过。`HookedBackend.deferPuts` 让单 key put 以结果未知的故障失败并暂不执行；`applyDeferredPuts()` 随后执行它们，照常广播。
- `SetEngineSpec.getAllReadsTheMissesInOneBatch` 检查 `SetStore` 的批量读取对 L2 未命中的 key 只发出一次 `readAll`、没有单 key 读取，因此后端的 `readAll` 必须像 `read` 一样读取集合 key。
- `Concurrency.currentThreadName()` 返回去掉 kotlinx 协程后缀的线程名。`HookedBackend.issuer()` 与各规范都用它，按线程名编排竞态的钩子不论是否开启断言都能工作。
- `EngineSpec.corruptKeyFailingItsReloadStillCompletesTheRestOfTheBatch` 覆盖上面的批量修复，`EngineSpec.getAllAfterOwnInvalidateNeverSharesALoadStartedBefore` 覆盖批量读取的读己之写。
- `Concurrency.Forked.parked` 在线程等待时（`WAITING` 或 `TIMED_WAITING`）为真。阻塞调用的跟随者现在在 `runBlocking` 中等待，以限时停顿挂起，所以各规范不再只认 `WAITING`。
- `BackendProtocolSpec` 用“检查并写入”的操作（`SetL1Store.addMembers` / `removeMembers`）写集合成员。新增的 `memberWritesRefuseUnreadableContentAndKeepIt` 检查标量值上的元素写入返回其格式版本、不修改任何东西，取代 `removeMembersOnScalarIsNoOp`；`membersAreAddedAtomicallyOverAnyNonSetState` 改名为 `membersAreAddedAtomicallyOverLeases`。
- `EngineSpec` 与 `SetEngineSpec` 删除没有数据源时的 `reclaim` 用例。`EngineSpec.conditionalOperationsFailOnUnreadableContent` 覆盖条件读写，并检查它们从不回收。随着 `foreign-format` 删除，`EngineSpec` 删除 `foreignContentWithoutLoaderIsReclaimedWhenConfigured` 与 `foreignContentFailsWithLoaderWhenConfigured`。`SetEngineSpec.unrecognizedContentFailsByDefault` 与 `SetEngineSpec.memberWritesOverUnreadableContentFailByDefault` 去掉 `ByDefault` 后缀。
- `BackendProtocolSpec.putIfNewerRejectsNoVersion` 检查 `putIfNewer` 拒绝 `Versioned.NO_VERSION` 且不修改任何东西。`EngineSpec.onlyStoresWriteAWriterIdAndADigest` 与 `VersionedSpec.onlyVersionedStoresWriteAWriterId` 检查只有 `Store` 与 `VersionedStore` 写入它。

## v6.10.0

**模块组：** `me.ahoo.cocache` · 次版本（新增一项配置与 `CacheRuntime.policy`），也是 6.x 的最后一个功能版本：之后的 6.x 版本只修缺陷。修复 6.8.0 架构审查中余下的 6.x 项，并隔离失败的失效监听器。没有删除任何 API。Redis 线格式与失效频道不变，可以与任何 6.x 实例共用 Redis，逐台升级。

### 行为变化：`SetCache` 驱逐检查不再静默跳过

- 启动检查从 `INFO memory` 读取 `maxmemory-policy`，不再用 `CONFIG GET`。禁用 `CONFIG` 的托管服务通常允许 `INFO`。使用 `SetCache` 时 Redis 用户需要 `+info`，[ACL 起点](../operations/index.md#acl)已加上它。
- 仍然读不到策略时不再静默跳过：设置了新增的 `cocache.redis.assume-maxmemory-policy` 时按它判断，否则记录告警，`cocache.redis.set-cache-eviction-check: fail` 时启动失败。要在禁止 `INFO` 的 Redis 上保留 `fail` 模式，请授予 `+info`，或把 `assume-maxmemory-policy` 设为部署实际使用的策略。
- 检查所有已声明的 `SetCache`，包括启动时尚未创建的延迟初始化 bean（如 `spring.main.lazy-initialization=true`）。它们的 `ttl` 与创建时一样叠加注解、定制器与配置文件得到。检查不会创建它们。
- `volatile-*` 下为每个 `ttl` 有限的 `SetCache` 告警：Redis 可能在到期前淘汰它。这只是告警，`fail` 模式下也一样。
- 见 [maxmemory-policy](../operations/index.md#maxmemory-policy)。

### 行为变化：端点对未知缓存的 `DELETE` 返回 `404`

- 缓存名不存在时，`DELETE /actuator/cocache/{name}` 与 `DELETE /actuator/cocache/{name}/{key}` 返回 `404`，不再返回 `204`，拼错的缓存名不再看起来成功了。已知缓存仍返回 `204` 与 `200`。
- `CoCacheEndpoint.clearLocal` 返回 `Boolean`（缓存是否存在），不再返回 `Unit`。经 JMX 调用时返回这个值。

### 修复：抛出异常的失效订阅者不再让其它订阅者错过消息

- 失效订阅者抛出 `Error`（或 Kotlin 代码抛出的受检异常）时，排在它之后的订阅者照常收到这条消息。6.9.1 及之前 Redis 通道对每个订阅者只兜住 `RuntimeException`；现在兜住任何 `Throwable`，记录后继续，只重新抛出 `VirtualMachineError`。重置本来就互不影响。
- 内存后端（`InMemoryBackend`，供测试使用）同样隔离订阅者。订阅者的异常不再传给发布这条消息的 `put` 或 `invalidate` 的调用方。

### 修复：被中断的等待者停止等待

- 合并到别人对同一 key 的加载的同步调用（`get`、`getAll`）现在响应中断：抛出 `InterruptedException` 并保留中断标志，只有这个调用方停止等待，加载照常进行，其它等待者照常拿到结果。6.9.1 及之前等待者在加载结束前忽略中断，`Future.cancel(true)`、`TimeLimiter` 或 `ExecutorService.shutdownNow` 都停不下它。
- 经 `@CoCache` 接口调用时，这个 `InterruptedException` 被 JDK 包装为 `UndeclaredThrowableException`：JDK 对接口方法没有声明的受检异常都这样处理（见下）。

### 修复：L2 副本不受墙钟跳变影响

- 默认时钟启动时读一次墙钟，之后按 `System.nanoTime()` 推进。6.9.1 及之前每 100 ms 重读墙钟，墙钟回拨一小时（NTP 校正、人工调整）会让 L2 副本多活一小时，向前跳则让它提前到期。命中路径仍然只是一次 volatile 读。

### 修复：创建缓存失败后可以重试

- 创建缓存时 `backend.store` 或构造引擎失败，namespace 会一直被占用，重试同一个缓存以 `Namespace[…] is already used by another cache.` 失败。现在会释放 namespace，并关闭已创建的存储。

### 文档

- `Subscription.close()` 不等待已在投递中的回调，这样的回调可能在 `close()` 返回之后才到达。它只保证之后到达的消息与重置不再投递。见[扩展 CoCache](../architecture/extending.md)。
- [部署](../operations/index.md#channel-mode)写明了没有原子广播时（`sharded` 模式，或探测降级之后）写入成功、随后的发布失败意味着什么。
- `@CoCache` 接口的代理原样传递异常，只有 JDK 另有规定的情形例外：接口方法没有声明的受检异常（如 Kotlin loader 抛出的 `IOException`）被包装为 `UndeclaredThrowableException`，原始异常是它的 `cause`。spec 声明注入的是引擎本身，不受影响。见[架构](../architecture/index.md)。

### API

- `CacheRuntime.policy(name)` 返回已创建缓存生效的 `CachePolicy`。
- 新增配置 `cocache.redis.assume-maxmemory-policy`（见[配置](./configuration.md)）。

## v6.9.1

**模块组：** `me.ahoo.cocache` · 修订版本：补全 6.9.0 两项 Redis 修复漏掉的路径，由 RFC 0005 第二轮审查发现（附录 B）。API、线格式与频道都不变，6.9.1 实例可以与任何 6.x 实例共用 Redis，逐台升级。

### 修复：被中断的 Redis 调用

- **被中断的脚本**：等待 Redis 时调用方线程被中断，按超时处理：脚本之后永远不会再写入 Redis，调用以 `RedisException("Interrupted while waiting for Redis.")` 失败，中断标志保留。6.9.0 中被中断的 `put` 仍可能迟到执行（Redis Cluster 中等待节点连接时），覆盖更新的值。中断来自 `Future.cancel(true)`、Resilience4j `TimeLimiter` 或 `ExecutorService.shutdownNow`。中断标志在时，同一线程上之后的等待都立即以同样的方式失败，例如 `getAll` 其余的 key。
- **读取被中断后的 lease**：等待被中断的读取在后台尽力释放它可能已取得的 lease 或刷新令牌，与超时的读取相同。`getAll` 中所有尚未返回的 key 都会释放。6.9.0 中这些 key 的 lease 留到 `lease-ttl`，其它实例对它的每次未命中都先等 `lease-wait`。

### 修复：填充失败后的 lease

- 超时或等待被中断的填充（回源结果写回 L1）在后台尽力释放它的 lease。6.9.0 中发出之前就被丢弃的填充，lease 留到 `lease-ttl`。填充已经执行时，释放找不到匹配的令牌，什么也不改变。断线时被拒绝的填充，lease 仍由 `lease-ttl` 回收。
- 批量填充（`getAll`）在第一个失败处停止，放弃其余的填充：释放它们的 lease，不再逐个等待，失败的批量最多等待一个 `command-timeout`。
- 超时或被中断的 lease 释放会再发一次：它可能在发出之前就被丢弃。

## v6.9.0

**模块组：** `me.ahoo.cocache` · 次版本：没有 loader 的缓存（Redis 是唯一副本）有两项默认值变化；另有对 6.8.0 架构审查发现的修复：事务内的失效、提前刷新、Redis 命令超时与订阅，以及条件写入与按版本写入的一项广播修复。没有删除任何 API。`CachePolicy.invalidateFailure` 与 `CachePolicy.readFailure` 改为可空，JVM 签名不变，已编译的调用方照常运行。Redis 线格式与失效频道不变，6.9.0 实例可以与任何 6.x 实例共用 Redis，逐台升级。

### 行为变化：没有 loader 的读取在 Redis 故障时失败

- `read-failure`（`CachePolicy.readFailure`）默认改为未设置，按这次读取决定：有 loader 时与以前一样是 `degrade`，没有 loader 时是 `throw`。显式设置的 `degrade` 或 `throw` 照常生效。
- 因此默认情况下，没有 loader 的读取（没有 loader 的 `Cache` 经 `get`、`lookup` 或 `getAll` 读取）在 Redis 读取失败时抛出 `CacheReadException`，也不在 L2 中缓存任何东西。这样的读取没有可降级的数据源：跳过 Redis 只能得到“不存在”。这与 `getIfChanged` 和 `SetCache` 一致。
- 把“读不到”当作安全答案的无 loader 缓存（如撤销表：Redis 故障即视为未撤销）显式设置 `read-failure: degrade`。读取随后返回 `null`（`getAll` 中缺席，`lookup` 返回 `Absent`），计入 `cocache.remote.failures`，但不写入 L1 或 L2，故障期间的每次读取都会再次访问 Redis。
- 6.8.0 及以前，读取返回 `null`，并把这个 `null` 作为负缓存在 L2 中保留 `degraded-local-max-age`（10 秒）。故障期间调用方把存在的 key 读成不存在；恢复后的这 10 秒内 `get(key)` 仍返回 `null`，`get(key, loader)` 也返回 `null`、不调用它的 loader。显式设置 `degrade` 不会恢复这份缓存。
- `get(key, loader)` 有数据源，照常降级。它合并到一次失败的、没有 loader 的读取时，改用自己的 loader 加载，而不是跟着失败。
- 没有 loader 时其余跳过 Redis 的读取（等待 lease 超时、失效仍在重试、更高格式版本且 `foreign-format: reclaim`、回收失败）仍返回 `null`，但不再把它缓存为负缓存，`get(key, loader)` 因此不会被它挡住。
- Spring Cache：不带 sync 的 `@Cacheable` 是没有 loader 的读取，Redis 读取失败会交给 Spring 的 `CacheErrorHandler`（见 [Spring Cache](./spring-cache.md#failures)）。

### 行为变化：没有 loader 时 `invalidate-failure` 默认为 `throw`

- `invalidate-failure`（`CachePolicy.invalidateFailure`）默认改为未设置，按缓存决定：有 loader 时与以前一样是 `retry`，没有 loader 时是 `throw`。显式设置的 `retry` 或 `throw` 照常生效。
- 没有 loader 时延迟的重试会丢失更新：实例 A 的 `invalidate` 失败、进入重试队列；实例 B 随后 `put` 写入这个 key；约 100 ms 后 A 的重试删掉了 B 的值。有 loader 时删除总是安全的，下一次读取会重新加载。
- Spring Cache 的缓存通常没有 loader，`@CacheEvict` 失败因此改为抛出 `CacheWriteException`（经 Spring 的 `CacheErrorHandler`），不再重试。那里被注解的方法就是数据源、删除是安全的：在这些缓存上设置 `invalidate-failure: retry` 即可保持 6.8 的行为。
- `CachePolicy.invalidateFailure` 与 `CachePolicy.Builder.invalidateFailure` 的类型改为 `InvalidateFailureMode?`，`readFailure` 改为 `ReadFailureMode?`。读取这个属性的 Kotlin 代码看到可空类型。针对 6.8 及以前编译的二进制（包括 6.4 的构造函数）得到新的默认值。

### 修复：没有原子广播时，重放的条件写入与按版本写入会广播

- 没有原子广播时（`sharded` 频道模式，或启动探测回退时），`putIfNewer` 或 `putIfMatch` 可能已写入 Redis，而单独的发布失败了。调用方得到 `CacheWriteException` 并按文档重放，但重放返回 `Stale(version)` 或 `Conflict(自己的摘要)`，不发布任何消息，其它实例的 L2 副本一直陈旧到 `local-max-age`。
- 现在 `putIfNewer` / `invalidateIfNewer` 返回的 `Stale` 版本等于给出的版本时，以及 `putIfMatch` 冲突且当前摘要等于自己的值的摘要时，引擎也发布失效。多余的失效只会丢弃副本。更旧的版本与其它冲突仍不发布。原子广播不变。

### 修复：事务内的失效

以下修复针对 `TransactionalInvalidator`，见[事务](./freshness.md#transactions)。

- **回滚**：事务回滚、或提交结果未知时，现在同样失效本事务中登记的 key。事务内的加载在调用方线程上执行，可能读到本事务未提交的行，并凭 lease 写入 Redis；6.8.0 中回滚会让这个值在 Redis 中留到 `ttl`。
- **迟到的登记**：在另一个同步的 `afterCommit` 中登记、或在本类的同步执行之后才登记的失效，不再丢失，而是在 `afterCompletion` 中执行，或立即执行。排在前面的同步的 `afterCommit` 抛出时同样如此。
- **失败**：一个缓存失败不再影响其余缓存。全部登记的缓存都失效之后，抛出第一个异常，其余作为它的 suppressed。`afterCompletion` 中的异常（回滚、兜底）由 Spring 记录日志，不抛给调用方。
- **不覆盖的情形**：`@CacheEvict` 与 `@CachePut` 经 Spring 的 `TransactionAwareCacheDecorator`，它只在提交之后执行，所以回滚时仍不执行。响应式事务（R2DBC、`@Transactional` 挂起函数）本类看不到，会在提交之前立即失效；这类事务请在事务结束之后失效。

### 修复：提前刷新

- **没取得令牌时退避**：没取得刷新令牌的实例，再次读取 Redis 之前先退避，退避时长取 `max(lease-wait, 100 ms)` 与值剩余寿命的一半中较小的一个。以前另一个实例回源期间，它每次命中都重读 Redis；那个实例崩溃时，这种重读会持续到 `lease-ttl`。现在刷新期间每个实例、每个 key 的 Redis 读取次数不再随命中频率增长，并且仍会在旧值到期之前取到新值。
- **寿命较短的值**：剩余寿命不长于 `refresh-window` 的值不再提前刷新，它照常到期，下一次未命中时重新加载。`ttlOf` 或 `put(key, value, ttl)` 设置的寿命同样适用。6.8.0 中这样的值每次命中都会回源。

### 修复：Redis 超时与订阅

- **超时的脚本**：超时的脚本之后永远不会再写入 Redis。以前 Lettuce 尚未发出的命令，可能在调用方看到超时之后照样执行，覆盖更新的值。这类命令有两种：Redis Cluster 中等待节点连接的命令；`RedisBackend.of` 配合断线时缓冲命令的客户端时，被缓冲的命令。已经发出的命令仍会在 Redis 上执行，应答被丢弃，与以前相同。使用 `RedisBackend.of` 时请保留 `DisconnectedBehavior.REJECT_COMMANDS`，否则命令要等满 `command-timeout` 才失败，而不是立即失败。
- **读取超时后的 lease**：超时的读取在后台尽力释放它可能已取得的 lease 或刷新令牌。其它实例不再在 `lease-ttl` 内，对这个 key 的每次未命中都先等 `lease-wait`。
- **`sharded` 频道模式**：订阅丢失、尚未重新确认的频道，在每次心跳时都重置订阅者，而不只重置一次。陈旧度保持在心跳周期加重新订阅时长之内。
- **并发的订阅与退订**：同时订阅与退订同一频道（多个运行时共用一个后端）时，订阅者不再永久收不到失效。
- **格式字节**：Redis 中值的格式字节按无符号读取。只有格式号 ≥ 128 时才有区别。

### TCK

- `EngineSpec`、`FaultSpec` 与 `VersionedSpec`（及其异步版本）新增上述行为的用例，包括没有 loader 时的 `read-failure: degrade`。`VersionedSpec.refusedVersionsChangeNothingAndDoNotBroadcast` 现在要求没有原子广播的后端上相等的版本会广播。
- `EngineSpec` 新增两个提前刷新的用例：没取得令牌的实例会退避；寿命不长于 `refresh-window` 的值不提前刷新。`MultiNodeSpec.refreshAheadLoadsOncePerKeyAcrossNodes` 先把时钟推过退避，再检查其它实例。

## v6.8.0

**模块组：** `me.ahoo.cocache` · 次版本，只有新增：`Cache`、`AsyncCache` 与 `SuspendingCache` 以 default 方法新增按版本有序的写入（没有覆盖它们的实现抛出 `UnsupportedOperationException`），`CacheSpec` 可以把缓存声明为带版本的，`cocache-api` 的 SPI 新增 `CoherenceBackend.versionedWrites` 与 `RemoteStore.putIfNewer` / `AsyncRemoteStore.putIfNewerAsync`（都带默认实现）。已有的调用方、自定义 `Cache` / `SuspendingCache` 实现与自定义后端照常编译与运行。Redis 的 key 布局、头部布局、格式版本与失效频道不变；6.0 到 6.7 的实例能读取带版本的值（见下文），6.8.0 实例可以与任何 6.x 实例共用 Redis 并逐台升级。

### 按版本写入

供知道每个值的版本的写入方使用，例如只有一个写入方、版本递增、事件可能被重投的事件溯源聚合。见[按版本写入](./freshness.md#versioned-writes)。

- 用 `versioned = true`，或返回 `Versioned(value, version)` 的 `versionedLoader` / `versionedAsyncLoader`（`cocache-coroutines` 中为 `suspendingVersionedLoader`）把缓存声明为带版本的。后端没有 `versionedWrites` 时创建立即失败；Redis 与内存后端都支持。
- `putIfNewer(key, value, version[, ttl])` 在一个 Lua 脚本中，只在 `version` 大于 Redis 中的版本时写入。版本相等是幂等的空操作，更小则被拒绝；两者都返回 `Stale(current)`，不写入、不广播、不改寿命。写入成功就是一次 `put`：在途的加载都写不回，包括持有 lease、读到更高版本的那一次。
- `invalidateIfNewer(key, version[, ttl])` 写入墓碑：带版本的负缓存，在值的寿命内挡住迟到的旧版本。
- 带版本的 loader 回源时保存版本，之后的写入与它比较。loader 返回 `Versioned(null, n)`（在版本 `n` 时已删除）时写入与 `invalidateIfNewer(key, n)` 相同的墓碑；返回 `null`（从来不存在）时仍是普通负缓存。`getVersioned(key)` 读穿透并返回值及其版本，不存在与墓碑都返回 `null`。
- 版本顺序只在条目存活期间成立：值或墓碑到期之后，任何版本都能再次写入。按重投的时间窗口设置 `ttl`。
- 带版本的缓存不支持 `refresh-window`，`cocache.defaults.refresh-window` 不作用于它。
- 新指标 `cocache.versioned.stale`（[可观测性](../operations/observability.md#metrics-writes)）。

### 线格式

带版本的值或墓碑是格式 1 的 String，36 字节头与载荷照旧，只有令牌位置的内容是新的：16 字节的标记、8 字节的版本，签发时间为 `+inf`。旧实例照常读取载荷，它们的读脚本（6.8 中没有改动）不会在这样的值上授予刷新令牌，它们的 fill 与 release 也不会匹配它。它们的写入（`put`、`invalidate`、`putIfMatch`）会用没有版本的内容替换它，所以只有带版本的缓存的全部写入方都运行 6.8 之后才有顺序保证。见[线格式](../architecture/index.md#wire-format)。

### SPI

- `CoherenceBackend.versionedWrites`（默认 `false`）、`RemoteStore.putIfNewer` / `AsyncRemoteStore.putIfNewerAsync`（默认以 `UnsupportedOperationException` 拒绝：“先读后写”的默认实现会让迟到的版本覆盖更新的版本）、`RemoteVersionedWrite`、`Fill.version`（新的构造函数；6.7 的构造函数、`copy` 与 `componentN` 不变）与 `Envelope.Scalar.version`。支持版本的后端原子地覆盖两个方法，在 `fill`、`put` 与 `putAll` 时保存 `Envelope.Scalar.version`、读取时原样返回。见[扩展](../architecture/extending.md#l1-store)。
- TCK 新增 `VersionedSpec` 与 `AsyncVersionedSpec`，用于支持 `versionedWrites` 的后端。

## v6.7.0

**模块组：** `me.ahoo.cocache` · 次版本，只有新增：`Cache`、`AsyncCache` 与 `SuspendingCache` 以 default 方法新增条件读写（没有覆盖它们的实现抛出 `UnsupportedOperationException`），`cocache-api` 的 SPI 新增 `RemoteStore.readIfChanged` / `putIfMatch` 及 `AsyncRemoteStore` 中对应的异步方法（都带默认实现）。已有的调用方、自定义 `Cache` / `SuspendingCache` 实现与自定义后端照常编译与运行。Redis 线格式与失效频道不变（新脚本只读取现有格式），6.7.0 实例可以与任何 6.x 实例共用 Redis 并逐台升级。

### 条件读写

用于 Redis 是唯一副本、值以“读取—修改—写回”更新的缓存，见[条件写入](./store.md#conditional-writes)。

- `putIfMatch(key, expected, value[, ttl])` 只在 Redis 中仍是摘要为 `expected` 的值时写入（`null`：只在 Redis 中没有值时写入）。比较与写入是一个 Lua 脚本，只在写入时广播失效。返回 `Written(digest)` 或 `Conflict(current)`。写入成功时的寿命与栅栏规则同 `put`。
- `getIfChanged(key, known)` 读 Redis、从不读 L2，值的摘要仍等于 `known` 时返回 `Unchanged`，不传输值；否则返回 `Present(value, digest)` 或 `Absent`。它省的是网络传输，不是 Redis 的 CPU：脚本每次调用都读取并哈希这个值，在 Redis 7.4 上 8 MB 的值约 20 ms（其中约 13 ms 是普通的 L1 读取同样要付的读取）。摘要不在写入时保存，因为那需要改变线格式。
- 摘要是值编码后的字节的 SHA-1，即 `reclaim` 对标量值一直使用的摘要。
- 读与写对读不懂的内容分类相同。更高版本的 CoCache 写入的值与集合总是抛出，`cause` 为 `ForeignFormatException`，内容不被修改；`reclaim` 也从不把它们当作没有值。不是 CoCache 6 写入的内容按 `foreign-format` 处理：`fail`（默认）抛出，`reclaim` 视为没有值。编解码器无法解码的值使 `getIfChanged` 抛出，`putIfMatch` 遇到它只会冲突。Redis 故障时 `getIfChanged` 抛出 `CacheReadException`，与 `read-failure` 无关。
- 新指标 `cocache.conditional.conflicts` 与 `cocache.conditional.unchanged`（[可观测性](../operations/observability.md#metrics-writes)）。

### SPI

- `RemoteStore.readIfChanged` / `putIfMatch`、`AsyncRemoteStore.readIfChangedAsync` / `putIfMatchAsync`，以及结果类型 `RemoteConditionalRead` / `RemoteConditionalWrite`。`readIfChanged` 的默认实现先读、在客户端比较：正确，只是总是传输值。`putIfMatch` 的默认实现抛出 `UnsupportedOperationException`（异步版本以它失败）：先读后 `put` 的默认实现在并发下会丢失更新。后端只有像 Redis 与内存后端那样用一次原子操作覆盖两者，才支持条件写入。见[扩展](../architecture/extending.md#l1-store)。
- TCK（`EngineSpec`）覆盖这两个操作。没有实现 `putIfMatch` 的后端设置 `supportsConditionalWrites = false` 跳过这些用例；否则必须全部通过，其中的并发用例让所有写入方在同一个摘要上竞争。

## v6.6.0

**模块组：** `me.ahoo.cocache` · 次版本：`cocache-api` 的 SPI 新增 `RemoteStore.addMembersIfReadable` / `removeMembersIfReadable` 及 `AsyncRemoteStore` 中对应的异步方法，都带默认实现，已有的后端照常编译与运行。两项行为变化收紧没有数据源的缓存的 fail closed 处理：`SetCache` 的写入遇到读不懂的内容时失败，没有数据源的读取遇到更高版本写入的值时失败（见下文）。Redis 线格式与失效频道不变，6.6.0 实例可以与任何 6.x 实例共用 Redis 并逐台升级。

### 行为变化：`SetCache` 的写入遇到读不懂的内容时失败

- `SetCache.add` 与 `remove` 现在与读取一样遵循 `foreign-format`。为 `fail` 时（`SetCache` 的默认值），在本缓存读不懂的内容上增删成员抛出 `CacheWriteException`（`cause` 为 `ForeignFormatException`）。这类内容包括未迁移的 5.x 原生 Set、String 或 Hash，没有 6.x 格式字段的 Hash，6.x 的标量值，以及更高版本的 CoCache 写入的集合。检查与写入是一个原子步骤：key 的内容与 TTL 不变，不广播，这次写入计入 `cocache.unknown.formats` 与 `cocache.write.failures`。
- 6.5.0 及以前，对未迁移的原生 Set 调用一次 `add` 就会替换它的全部成员，之后 key 看起来已经迁移，`CoCache5Migrator` 跳过它，旧成员永久丢失；`remove` 静默地什么也不做并报告成功。给缓存设置 `foreign-format: reclaim` 即可保留这一行为。
- 整体写入（`put`、`putAll`，`Cache` 与 `SetCache` 都是）照旧覆盖任何内容，因为调用方给出的是完整的值。被覆盖的 5.x 内容不会被迁移工具备份，迁移工具之后会跳过这个 key。见 [Redis 是唯一副本的缓存](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)。

### 行为变化：没有数据源时更高格式版本的值读取失败

- 没有数据源的读取命中更高版本的 CoCache 写入的值（混合版本滚动升级期间）时，现在与 `foreign-format: fail` 下读不懂的内容一样失败：抛出 `CacheReadException`（`cause` 为 `ForeignFormatException`，`newer = true`），保留 key、不写 L2，计入 `cocache.unknown.formats`。此前读作不存在，在 Redis 是唯一副本时就是悄悄丢数据。`foreign-format: reclaim` 保留旧行为。有数据源的读取不变：回源，且不改动更高版本的值。

### SPI

- `RemoteStore.addMembersIfReadable` / `removeMembersIfReadable` 及 `AsyncRemoteStore` 中对应的异步方法：同 `addMembers` / `removeMembers`，但不改动不是本协议集合的内容，并返回它的格式版本。默认实现先读后写，不原子，也认不出更高的格式版本；后端应覆盖为一次原子的检查加写入，Redis 与内存后端即如此。见[扩展](../architecture/extending.md#l1-store)。
- `ForeignFormatException` 新增 `newer` 属性与构造参数，保留 6.5.0 的构造函数。

## v6.5.0

**模块组：** `me.ahoo.cocache` · 次版本。`cocache-core` 与 `cocache-redis` 新增 API；没有数据源的读取有一项默认行为变化（见下文）。Redis 线格式与失效频道不变，6.x 实例可以共用 Redis 并逐台升级。

### 迁移 Redis 是唯一副本的缓存

`CoCache5Migrator`（`cocache-redis`）把 CoCache 5.x 的数据转换为 6.x 格式，用于没有数据源、以 Redis 为权威存储的缓存，以及 5.x 的 `SetElementsCache`。它覆盖 5.x 的全部值格式：JSON 或普通字符串、原生 Set（迁移为 `SetCache` 或 `Cache<K, Set<String>>`）、Hash 与负缓存，并保留每个 key 的剩余寿命。它可以重复执行，按缓存报告读取、写入、跳过与失败的 key 数，遇到第一个无法解码的 key 即中止，并提供只读的 `dryRun`。原地迁移先备份每个 5.x 值，`rollback` 从备份恢复。见 [Redis 是唯一副本的缓存](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)。

```kotlin
CoCache5Migrator.standalone(uri).use { migrator ->
    migrator.migrate(CoCache5Migration.scalar(policySpec, CoCache5Format.string()).sourcePrefix("app:policy:").build())
}
```

### 行为变化：没有数据源的读取遇到读不懂的内容时失败

- 新策略 `foreignFormat`（`fail` 或 `reclaim`；配置项 `foreign-format`）决定 key 中是本缓存读不懂的内容时读取怎么做：不是 6.x 写入的值（格式 0，例如 5.x 遗留的值、原生 Set 或 Hash），或编解码器无法解码的值。
- **没有数据源的读取（`SetCache`，以及没有 loader 的 `Cache`）默认改为 `fail`**：抛出 `CacheReadException`（`cause` 为 `ForeignFormatException`），Redis 与 L2 都不改动，计入 `cocache.unknown.formats`；`read-failure: degrade` 时同样如此。6.4 及以前，这样的读取会回收这个 key（即删除唯一副本）并返回 `null`，`SetCache` 返回空集合，调用方都会当作真实的“不存在”。
- 有数据源的读取（包括 `get(key, loader)`）照旧回收并重新加载（`reclaim`）。给缓存设置 `foreign-format: reclaim` 即可恢复旧行为。`cocache.defaults.foreign-format` 不作用于 `SetCache`。
- 受影响的只有在没有数据源的缓存下存在读不懂内容的应用；6.5 之前这些内容在第一次读取时被静默丢弃。

## v6.4.1

**模块组：** `me.ahoo.cocache` · 修订版本。API 与配置都没有变化。Redis 线格式与失效频道都没有变化，6.4.1 的实例可以与任何 6.x 实例共用 Redis，逐台升级。

### 异步 Redis 命令的超时

- 异步 Redis 命令的超时不再经 JDK 的单线程延迟调度器（`CompletableFuture.orTimeout`）计时（[RFC 0004 §14](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0004-async-api.md)）。CoCache 自建的客户端改由 Lettuce 自己的命令超时（`TimeoutOptions`，固定为 `cocache.redis.command-timeout`）为每条命令计时，它替换 Lettuce 默认的 60 秒超时，不增加开销。单机 Redis 上只有这一个计时器。Cluster 中 Lettuce 在命令写入节点连接时才开始计时，所以等待建立节点连接的命令仍由 CoCache 另外计时，改用 Lettuce 的 Netty 时间轮。传给 `RedisBackend.of` 的客户端保留自己的选项，它的异步命令由 CoCache 在同一个时间轮上计时。
- 超时仍以同样的 `RedisException("Command timed out after …")` 失败，同步与异步路径相同。异步路径上，`NOSCRIPT` 之后重试的 `EVAL` 是一条新命令，单独计时。

行为变化：

- 异步超时的精度为时间轮的一个刻度（默认 100 毫秒），最多比 `command-timeout` 晚一个刻度触发；此前精确到毫秒。
- CoCache 自建的客户端上，Lettuce 的命令超时从 60 秒改为 `command-timeout`（默认 2 秒），并关闭 Lettuce 7 在服务端维护期间的超时放宽。这也约束 Lettuce 自己发出的命令：重连后的自动重订阅，以及 Cluster 拓扑刷新时的 `CLUSTER NODES` / `INFO`。超时的重订阅在服务端照常执行，连接真的断开时由心跳强制重连；超时的拓扑刷新由下一次自适应触发重试。很大或很忙的 Cluster 中 `CLUSTER NODES` 慢于 `command-timeout` 时，应调大它。建立连接时的握手不受影响。
- CoCache 自建的客户端上，超时异常的 cause 可能是 Lettuce 的 `RedisCommandTimeoutException`，而不再是 `TimeoutException`；外层异常的类型与消息不变。

### 异步视图减少线程切换

- 上一步在同一个异步执行器正在执行的任务中完成时，异步续接就地执行，不再重新提交给执行器（[调查报告](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/investigations/async-8t-gap.md)）。经异步视图的一次 L1 命中只切换 1 次线程（原为 4 次），一次未命中至多 3 次（原为 7 次）。在 Lettuce 的 I/O 线程、定时器线程、阻塞执行器或数据源自己的线程上完成的结果仍交给异步执行器，续接从不在 I/O 线程上执行。就地执行最多嵌套 16 层，超过后重新派发。
- 在默认的 `ForkJoinPool` 上，每次多余的切换都可能唤醒一个空闲线程。与 6.4.0 交替对比（同轮配对中位数），异步 L1 命中 1 线程快 5.5%、8 线程快 8%，异步未命中 8 线程至少快约 8%（只有 2 对有效数据）。写入与 L2 命中不变。

### 修复

- **Lettuce 6.8（Spring Boot 4.0）上心跳永久停止。** 自 6.0.0 起，在 Spring Boot 4.0 管理的 Lettuce 版本上，心跳失败后的强制重连会抛出 `NoClassDefFoundError`（它用到了 Lettuce 7 的 `Delegating` 接口）。这个错误逃出了心跳任务，订阅连接从此不再被检查，半开连接之后节点无法自愈。强制重连已不再使用这个接口。心跳任务现在也会记录任何错误（包括 `Error`），然后继续下一次心跳。`cocache-redis` 的全部测试在 Lettuce 6.8.2 与 7.5.2 上都通过。
- **就地续接不再误判重入。** 线程在加载某个 key 期间（作为同步调用的 leader，或在数据源中），在这个线程上完成的其它 key 的异步续接不再就地执行。这包括数据源完成另一个 key 的加载，以及同步 leader 把回源许可交给另一个 key 的异步等待者。修复之前，那个 key 的回调再读正在加载的 key 会以 `IllegalStateException`（"Recursive call on the same key"）失败。问题来自 6.4.0 之后的改动，没有任何已发布版本受影响。

## v6.4.0

**模块组：** `me.ahoo.cocache` · 次版本，仅新增 API。已有模块没有 API 变化，Redis 线格式与失效频道也不变，6.x 实例可以共用 Redis，逐台升级。

### Kotlin 协程

新的可选模块 `cocache-coroutines` 在异步 API 之上提供挂起视图（[RFC 0004 §7](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0004-async-api.md)），见 [Kotlin 协程](./coroutines.md)。

```kotlin
val users = userCache.suspending()
val user = users.get("42")                    // 挂起而不是阻塞；L2 命中不挂起

cacheSpec<String, User>("user") {
    suspendingLoader { id -> userRepository.findById(id) }
}
```

- `Cache.suspending()` / `SetCache.suspending()` 返回 `SuspendingCache` / `SuspendingSetCache`，方法与同步 API 相同，共享同一个 L2、栅栏、在途加载与 lease。
- `SuspendingCacheLoader` 是挂起的数据源：用 `suspendingLoader(context)`（默认 `Dispatchers.Default`）设置，或用 `asAsyncCacheLoader()` 转换。调用级 loader `get(key) { … }` 在调用方的协程上下文去掉 `Job` 之后的上下文中执行。
- 取消等待的协程不会取消共享的加载；异常是原始异常。loader 读取同一缓存中自己正在加载的 key 立即以 `IllegalStateException` 失败，挂起之后同样如此。
- 以取消结束的加载，对共享它的每个调用方（同步、异步与挂起）都以 `SourceLoadCancelledException`（`RuntimeException`）失败：包括 loader 自己抛出的 `CancellationException`（如其中的 `withTimeout`），以及 spec 的 `context` 中已被取消的 `Job`。spec 级加载都在同一个 `SupervisorJob` 下，一次失败不取消之后的加载。
- Java 经门面类 `SuspendingCaches` 与 `SuspendingCacheLoaders` 看到这些扩展函数。
- 本模块依赖 `kotlinx-coroutines-core` 1.10.2。其它模块的运行时都不依赖协程；`cocache-dependencies` 平台声明了 1.10.2 的版本约束，与 Spring Boot 4.1 管理的版本相同。模块在类路径上时，starter 为挂起视图登记原生镜像提示。
- 同步与异步的命中路径不变。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-coroutines:6.4.0")
```

## v6.3.1

**模块组：** `me.ahoo.cocache` · 修订版本。API 与配置都没有变化。Redis 线格式与失效频道都没有变化，6.3.1 的实例可以与任何 6.x 实例共用 Redis，逐台升级。

### 修复

- **异步执行器拒绝任务不再吞掉写入的广播。** 只影响以单独命令广播失效的后端（`channel-mode: sharded`，或启动时原子广播探测失败）。异步的 `put`、`putAll`、`invalidate` 或集合写入之后，如果你配置的 `cocache.async-executor` 拒绝了发送广播的任务，广播会被跳过，写入的结果也被换成 `RejectedExecutionException`：其它实例可能在 `localMaxAge` 内继续返回旧的本地副本，成功的写入被计为写入失败，成功的 `invalidate` 还会登记多余的重试。现在执行器拒绝时广播在完成线程上直接发出，写入保留自己的结果或异常。如果执行器同样拒绝完成返回给你的 future，该 future 仍以 `RejectedExecutionException` 失败，与此前相同。默认执行器（`ForkJoinPool`）不拒绝任务，默认配置不受影响。
- **命令超时后的广播：只补充文档，不改行为。** 同步 `putAll` 或 `invalidate` 超时后补发的广播，可能先于超时的命令在 Redis 端执行而到达其它实例。我们评估了等待命令真正结束的做法，决定维持现状：超时后无从得知命令是否、何时执行，任何有上界的等待都只能缩小窗口、不能关闭它。这个窗口内的旧副本仍受 `localMaxAge` 限制。见 [architecture.md §4.2](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/architecture.md)。

## v6.3.0

**模块组：** `me.ahoo.cocache` · 次版本。6.2 没有单独发布：原计划在 6.2 交付的内容随 6.3.0 一并发布。Redis 线格式与失效频道都没有变化，6.0、6.1 与 6.3 的实例可以共用 Redis，逐台升级。

### 异步 API

每个缓存都有一个基于同一个引擎的异步视图（[RFC 0004](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0004-async-api.md)），见[异步 API](./async.md) 指南。

```kotlin
val async = userCache.async()                 // 同一个 L2、栅栏、在途加载与 lease
async.get("42").thenAccept { user -> ... }
async.put("42", user).thenCompose { async.get("42") }
```

- `Cache.async()` / `SetCache.async()` 返回 `AsyncCache` / `AsyncSetCache`，方法与同步 API 同名、语义相同，返回 `CompletableFuture`。L2 命中返回已完成的 future。
- `AsyncCacheLoader`（`loadAsync`、`loadAllAsync`）从非阻塞的数据源加载。在 spec 中设为 `asyncLoader`；`@CoCache` 接口按类型或 `loader = "…"` 找到它。两种 loader 都能配合两种 API。
- 不挂起线程：等待其它实例的 lease 与回源许可都经调度完成，future 在异步执行器上完成，从不在 Lettuce 的 I/O 线程上。future 以原始异常失败，取消一个 future 不会取消共享的加载，异步方法从不同步抛出。
- 新配置：
  - `cocache.async-executor` 与 `cocache.blocking-executor`，各自指定一个 `Executor` bean 的名称；
  - 每个缓存的 `load-async-timeout`（默认 30 秒），以及新的 `SourceLoadTimeoutException` 与 `cocache.load.timeouts` 指标；
  - `cocache.observation.enabled`（默认 `true`），用于[回源路径追踪](#回源路径追踪)。类路径上有 Spring Boot Actuator 与 Micrometer tracing bridge 时追踪默认开启，设为 `false` 可关闭。
- Redis 后端原生实现新的可选 SPI `AsyncRemoteStore` / `AsyncInvalidationChannel`。第三方后端无需改动：引擎在阻塞执行器上调用它们的同步方法。
- **Spring Cache：** `retrieve` 经异步视图，异步与响应式的 `@Cacheable(sync = true)` 方法回源时不占用线程。
- **性能：** 同步命中路径不变（JMH 在 1 与 8 线程下与异步改动之前的代码相比，差异在噪声内）。一次异步 L2 命中约为同步命中的 90%。32 个在途请求下，一个线程完成的 Redis 读写约为一个阻塞线程的 12 倍。

### 用 putAll 批量写入

`putAll(entries)` 与 `putAll(entries, ttl)` 把多个 key 作为一次写入：每个 Redis slot 组一个脚本、广播一次，防止旧值写回的保护与 `put` 相同。见[保持数据新鲜](./freshness.md)。

### 回源路径追踪

容器中有 `ObservationRegistry` bean 时，starter 注册 `MicrometerLoadObserver`：每次回源与每次等待其它实例的 lease 都包在一个 `cocache.load` 观测中，标签为 `cache`、`operation` 与 `outcome`。命中不产生观测。新的 `LoadObserver` SPI 可以接入你自己的实现。见[可观测性](../operations/observability.md#tracing)。

### SetCache 读取更快

`SetCache` 的读脚本用 `HKEYS` 取成员、用 `HGET` 取格式版本，不再用 `HGETALL` 连同每个成员的空值一起返回。存储布局不变。服务端吞吐在 10、100、1000 个成员时分别是原来的 1.33、1.55、1.76 倍。读脚本内的 ACL 错误现在会抛给调用方，不再被当作无法识别的内容。

### L2 命中计数

`cocache.metrics.local-hits=true`（不用 Spring 时：`CacheRuntime.builder().recordLocalHits(true)`）把由 L2 回答的读取计入 `cocache.hits{level=l2}` 与端点字段 `localHits`，读取因此能精确地分成 L2 命中、未命中与被过滤三类。默认关闭，因为它给每次 L2 命中加一次原子自增：开启后 L2 命中吞吐下降约 3%–9%（JMH，1 与 8 线程，视调用点而定）；关闭时与 6.1 持平。5.x 的 `cocache.metrics.client-side-hits` 现在提示改用它。见[可观测性](../operations/observability.md#metrics-reads)。

### 修复

- 非原子广播（`channel-mode: sharded`，或原子广播探测失败）时，失败但已部分生效的写入现在也会广播。之前一组 slot 失败的 `putAll`，或 Redis 已执行但应答丢失的 `put`，会让其它实例一直读旧的本地副本，直到 `local-max-age`。Redis 上同步的 `putAll` 与 `invalidateAll` 现在等全部 slot 组结束后才抛出。
- 读到刷新窗口内的本地副本时，若上一次刷新恰好刚完成，同一实例可能对同一 key 再刷新一次。这次多余的刷新只多一次 Redis 读取，现在不再发生。
- 按 bean 名指定的执行器（`cocache.refresh-executor`，以及新的 `cocache.async-executor` / `cocache.blocking-executor`）在应用关闭时可能先于 CoCache 运行时被销毁，运行时关闭期间提交的任务因此被拒绝。这个问题从 6.1 起就存在。现在运行时先关闭。

### 兼容性测试套件与 CI

- 新的 TCK 套件：`MultiNodeSpec`（三个运行时、所有失效交错、全集群每个 key 只回源一次与刷新一次）、`FaultSpec`（L1 故障、重试、已生效但报错的写入、重连后不重放），以及每个套件的异步版本（`AsyncBackendProtocolSpec`、`AsyncEngineSpec`、`AsyncSetEngineSpec`、`AsyncMultiNodeSpec`、`AsyncFaultSpec`）。
- Redis 后端与 starter 在 CI 中于 Valkey 8 上测试。
- `SetCache` 读取基准（`setRead`）确认保留 Hash 编码。

### 升级注意

- `cocache.spring-cache.retrieve-executor`、`CoCacheSpringCacheManager(runtime, executor)` 与 `CoCacheSpringCacheManager.DEFAULT_EXECUTOR` 已弃用：执行器被忽略，配置项在启动时告警。7.0 删除。`CoCacheSpringCache(cache, admin, executor)` 没有弃用：其执行器执行方法体。
- **异步与响应式的 `@Cacheable(sync = true)` 方法**有两处行为变化：
  - 方法体在 `cocache.blocking-executor` 上执行：JDK 21+ 为虚拟线程；JDK 17 上是最多 512 个线程的线程池，满了就拒绝新的加载（`RejectedExecutionException`）。原来的 retrieve 执行器满时会改在调用方线程上执行。
  - 加载受 `load-async-timeout`（默认 30 秒）约束：超时后调用以 `SourceLoadTimeoutException` 失败，方法体仍会继续执行。
- `Cache.async()` 是默认抛出 `UnsupportedOperationException` 的 default 方法。你自己实现的 `Cache`（例如测试替身）只有在调用方使用异步视图时才需要覆盖它。
- 自定义的 `LoadObserver` 只有覆盖 `observeAsync` 才能看到异步加载。
- **Kotlin 调用方需要针对 6.3 重新编译**，否则报 `NoSuchMethodError`。`LoadPolicy` 新增 `asyncTimeout`，改变了 `copy` 与 Kotlin 默认参数背后的合成构造函数，调用 `copy` 或省略 `LoadPolicy` 参数的 Kotlin 代码都受影响。`CoCacheProperties` 与 `PolicyProperties` 的构造函数和 `copy` 也变了，自己构造 starter 配置属性的代码同样受影响。Java 调用方不受影响。
- **Redis ACL**：使用最小 ACL 的用户须在升级前加上 `+hkeys +hget`，否则 `SetCache` 读取会以 ACL 错误失败。`+hgetall` 仍需保留：条件回收与 6.0 / 6.1 实例还在使用它。见 [ACL](../operations/index.md#acl)。
- TCK：`HookedBackend.closesDelegate`（默认 `false`，与之前相同）与各套件的 `closesBackend` 让套件关闭每个用例新建的后端，后端会打开连接或线程时请开启。`BackendProtocolSpec` 与 `AsyncBackendProtocolSpec` 总是关闭自己创建的后端，没有这个开关。按调用方筛选的钩子请改用 `HookedBackend.issuer()`，因为异步调用在其它线程上完成。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:6.3.0")
```

## v6.1.0

**模块组：** `me.ahoo.cocache` · 次版本。Redis 线格式与失效频道不变，6.0 与 6.1 实例可以共享 Redis，并逐台升级。

### Spring AOT 与 GraalVM 原生镜像

使用 starter 的应用现在可以用 Spring AOT 构建，并以 GraalVM 原生镜像运行。CoCache 在构建期登记它需要的提示：

- `@CoCache` 与 `@JoinCacheable` 接口的 JDK 代理，以及这些接口的反射（包括 default 方法）；
- 默认 key 编码器用到的 key 类型的 `toString()`；
- `keyExpression` 与 `joinKeyExpression` 的 SpEL 根对象类型；
- 使用默认 codec 时值类型的 Jackson 绑定。

缓存 bean 由 AOT 能够生成代码的工厂方法创建。自定义 `Codec`，以及只有你自己的代码通过反射访问的类型，仍需要你自己提供提示。见[原生镜像](./native.md)。

### 执行器可配置

```yaml
cocache:
  refresh-executor: applicationTaskExecutor          # 提前刷新的回源
  spring-cache:
    retrieve-executor: applicationTaskExecutor       # Spring Cache 的异步 retrieve
```

两者都按 bean 名指定一个 `Executor`。名字不存在或 bean 不是 `Executor` 时启动失败。CoCache 不会关闭你提供的执行器。`retrieve` 建议使用虚拟线程执行器：会把任务排在等待它的任务之后的线程池，可能让嵌套的异步 `@Cacheable(sync = true)` 死锁。见[配置参考](./configuration.md#executors)。

### SetCache 驱逐检查

有 `SetCache` 时，CoCache 启动时读取各主节点的 `maxmemory-policy`。`allkeys-*` 可能淘汰集合的唯一副本，默认记录告警。`cocache.redis.set-cache-eviction-check` 可选 `warn`、`fail` 或 `off`。`CONFIG` 不可用（托管 Redis、ACL）时跳过检查。不使用 Spring 的应用可以调用 `RedisBackend.maxmemoryPolicies()` 自行检查。

### Agent Skills 与文档

- Agent Skills 按交付结果拆分为 `cocache-develop`、`cocache-migrate` 与 `cocache-extend`，各自带 `claude plugin eval` 用例，并在 CI 中校验。
- 文档站点首页新增展示读写路径的动效，并更换了 logo。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:6.1.0")
```

## v6.0.0

**模块组：** `me.ahoo.cocache` · **主版本。** CoCache 按 [RFC 0003](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0003-target-architecture.md) 的一致性协议重建。**不能滚动升级：** Redis 中的值格式与失效频道都已改变，5.x 与 6.0 实例不能共享 Redis。请按[迁移指南](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)整体切换。

### 主要变化

- **消除了陈旧回写。** 回源只有持有 lease 令牌时才写 Redis，每次填充 L2 都校验失效戳。5.x 的“已知固有窗口”不再存在：协议内的竞态不会在 Redis 中留下陈旧值。
- **命中路径更快。** L2 命中比 5.4 快 54–59%，接口代理命中快 28–64%，`put` / `invalidate` 约快一倍（JMH，RFC 0003 §7.1）。
- **全集群每个 key 只回源一次**；提前刷新全集群每个 key 只刷新一次；批量 `getAll` 先读 L2，再一次往返读 Redis，最后一次 `loadAll` 回源。
- **可选择的失败模式：** `read-failure: degrade | throw`、`invalidate-failure: retry | throw`、有界的失效重试队列、回源并发上限（`load-max-concurrent`）。
- **基于原生 Lettuce 的 Redis 后端**（`cocache-redis`，不依赖 Spring）：单机、Sentinel、Cluster；TLS 通过 Spring Boot SSL bundle 或 `rediss://`；Pub/Sub 或 Sharded Pub/Sub（`cocache.redis.channel-mode`）。
- **Spring：** `@EnableCoCache` 配合 `@CoCache` 接口或 `CacheSpec` bean；`CacheSpecCustomizer`；分层的 `cocache.defaults.*` / `cocache.caches.[name].*` 配置并带完整的 IDE 元数据；`CoCacheSpringCacheManager`（一致的回源请用 `@Cacheable(sync = true)`）；`TransactionalInvalidator`（事务提交后失效）。
- **可观测性：** actuator 端点 `cocache`，以及按 `cache` 打标签的 `cocache.*` Micrometer 指标。

### 开发体验

- **`JoinCache`**：两个缓存的只读组合视图，内部是两次批量读；用 `@JoinCacheable` 声明，`@EnableCoCache(joinCaches = […])` 注册。见 [JoinCache](./join-cache.md)。
- **本地开发与测试不需要 Redis**：`cocache.backend: memory` 让所有缓存运行在进程内后端上（仅限单进程）。声明 `CacheClock` bean（如 `ManualClock`）即可在测试中推进时间。
- **按 key 排查**：`GET /actuator/cocache/{name}/{key}` 查看某个 key 的 L2 副本与 L1 状态，不回源；同一路径的 `DELETE` 在全集群失效它。见[运维](../operations/observability.md#inspect-key)。
- **健康检查** `cocache`：Redis 心跳失败时为 DOWN；仍在重试的失效列在详情中。
- **Spring Cache 检查**：用在 CoCache 缓存上、但没有 `sync = true` 的 `@Cacheable` 会逐个告警（非 sync 路径不受 lease 保护）；`cocache.spring-cache.require-sync=true` 时改为启动失败。
- **全局 key 前缀**：`cocache.defaults.key-prefix`（以及按缓存的 `cocache.caches.[name].key-prefix`），例如多个应用共用一个 Redis 时设为 `${spring.application.name}:`。
- **key 类型检查**：默认的 `toString()` 编码器拒绝没有重写 `toString()` 的 key 类型，否则缓存永远不会命中。
- **`ExternalInvalidator`**：CDC 消费者、批处理任务按同一协议失效，不需要创建缓存。
- 面向 Java：`LeasePolicy`、`LoadPolicy`、`LocalPolicy`、`RetryPolicy`、`RedisBackendOptions` 加了 `@JvmOverloads`，spec 构建器新增 `updatePolicy(Consumer)`。

### 迁移速查

| 5.x | 6.0 |
|-----|-----|
| `me.ahoo.cache.*` | `me.ahoo.cocache.*`；`@EnableCoCache` 位于 `me.ahoo.cocache.spring.boot` |
| `cocache-spring-redis`、`cocache-spring-cache` | `cocache-redis`、`cocache-spring`（另有 `cocache-codec-jackson`） |
| `ttlAmplitude`、`missingTtl`、`clientSideTtl`、`refreshAhead` | `ttlJitter`、`absentTtl`、`localMaxAge`、`refreshWindow` |
| `{name}.CacheSource` bean | 按泛型匹配的 `CacheLoader<K, V>` bean，或 `@CoCache(loader = …)` |
| `{name}.ClientSideCache` 等 bean 名后缀 | `CacheSpecCustomizer`、`cocache.caches.[name].*` |
| `getCache` / `set(key, ttlAt, value)` / `evict` | `get` / `lookup` / `put(key, value, ttl)` / `invalidate` |
| `SetElementsCache` | `SetCache` |
| `cocache.redis.strict-failure=true` | `cocache.defaults.read-failure=throw` |
| `cocache.redis.eviction-channel=sharded` | `cocache.redis.channel-mode=sharded` |
| `cocache.load.*` | `cocache.defaults.load-max-concurrent` / `load-acquire-timeout` |
| actuator `cocacheClient` | 已删除，改用 `cocache` |
| `JoinCache`（`me.ahoo.cache.api.join`） | `me.ahoo.cocache.api.join.JoinCache`：两个缓存的只读组合视图，用 `@EnableCoCache(joinCaches = […])` 注册；`evict` → `invalidate`，不再有 `set`（见 [JoinCache](./join-cache.md)） |
| Jedis、可替换的 L2、显式写入负缓存 | 已删除 |

已删除的 5.x 配置项会让启动失败，错误信息会给出替代项（如果有的话）。部分改名同时改变了语义（例如 L2 现在总受 `localMaxAge` 限龄，默认 5 分钟），详见[行为变化](https://github.com/Ahoo-Wang/CoCache/blob/6.x/wiki/zh/guide/migration-6.md)。

### 依赖

| 依赖 | 版本 |
|------|------|
| JDK（最低） | 17（在 17 与 25 上测试） |
| Spring Boot | 4.1.1 |
| Kotlin | 2.4.21（产物的 Kotlin API 与语言级别为 2.2） |
| Lettuce | 7.5.2.RELEASE |
| Caffeine | 3.2.4 |
| Jackson | 3.1.5（`tools.jackson`） |

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:6.0.0")
```

## v5.4.0

**模块组：** `me.ahoo.cocache` · 次版本，仅新增 API。默认失效通道与 Redis 线格式不变，5.3.x 与 5.4 实例可共享 Redis。新通道默认关闭。

### Sharded Pub/Sub 失效通道

```yaml
cocache:
  redis:
    eviction-channel: sharded   # 默认 pubsub
```

Redis Cluster 中普通 `PUBLISH` 会到达每个节点；`SPUBLISH`/`SSUBSCRIBE`（Redis 7+）只在频道所属 slot 的分片内传播，开销不随集群规模增长。

- 需要 Lettuce（`ShardedRedisCacheEvictedEventBus` 直接使用 Lettuce，Spring Data Redis 尚不支持 Sharded Pub/Sub）。
- 频道名与消息格式不变；断线重连后重新订阅同样会清空 L2。
- **两种通道互不相通，所有实例必须同时切换。**
- 两种通道的发布失败都计入 `cocache.eviction.publish.failures`（新接口 `EvictionPublishStats`）。

### 从 CoCache 之外淘汰

[运维指南](../operations/troubleshooting.md#external-invalidation)公开了失效协议（存储 key、频道、`key@@publisherId` 消息），并给出 `redis-cli` 与 CDC 消费者示例：绕过 CoCache 的写入方先 `DEL` 存储 key，再 `PUBLISH`。

### Redis Cluster 测试

CI 新增 “Test (Redis Cluster)” 任务，Redis、Spring Cache 与 starter 的测试同时在 3 主 3 从的集群上运行。本地可用 `.github/scripts/start-redis-cluster.sh` 启动同样的集群。

### TCK

`SetElementsCacheSpec` 的两个并发用例改为：立即断言 L1（权威副本）内容，各实例的读取以带超时的轮询断言。此前它们在失效事件较慢的环境（如 Redis Cluster）下会偶发失败。

### 设计文档

- [RFC 0001](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0001-l1-write-back-lease.md)：6.0 的 L1 写回 lease，关闭跨实例的旧值写回窗口。
- [RFC 0002](https://github.com/Ahoo-Wang/CoCache/blob/main/docs/rfc/0002-resp3-client-tracking.md)：RESP3 client tracking 预研结论（6.0 不采用）。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.4.0")
```

## v5.3.0

**模块组：** `me.ahoo.cocache` · 次版本，仅新增 API（新接口方法都带默认实现）。Redis 线格式与失效消息格式不变，5.2.x 与 5.3 实例可共享 Redis。新行为默认关闭。

### 批量读取：`getAll` / `getCaches` / `loadCacheValues`

读取 N 个 key 不再需要 N 次 Redis 往返和 N 次回源：

```kotlin
val users: Map<String, User> = userCache.getAll(ids)
```

- 先读 L2，剩余 key 用一次 pipeline 读 Redis，仍未命中的 key 一次调用 `CacheSource.loadCacheValues(keys)` 加载（结果中缺少的 key 写入负缓存）。100 个 key 的 L1 读取从约 13.6 ms 降到约 1 ms（JMH）。
- 每个 key 的回填与写回都受失效戳保护，与单 key 读取相同。
- `CacheSource.loadCacheValues` 默认逐个调用 `loadCacheValue`，覆盖为一次查询（如 `findAllById`）即可。
- `SimpleJoinCache` 以两次批量读取完成组合。
- 新增 API：`CacheGetter.getCaches` / `getAll`、`CacheStore.getCaches`、`CacheSource.loadCacheValues`、`CodecExecutor.executeAndDecodeAll`，均带默认实现。

### 提前刷新：`@CoCache.refreshAhead`

```kotlin
@CoCache(ttl = 600, refreshAhead = 60)
interface UserCache : Cache<String, User>
```

值的剩余存活时间不超过 `refreshAhead` 秒时，读取照常返回当前值，并在后台刷新一次（每个实例每个 key 同一时刻至多一次）。热点 key 过期时不再出现回源延迟尖刺。不会返回已过期的值，负缓存不刷新。默认 `0` 关闭。指标：`cocache.refreshes`。

### 回源并发上限

```yaml
cocache:
  load:
    max-concurrent: 32
    acquire-timeout: 1s
```

Redis 故障期间每次 L2 未命中都会回源。设置后，每个缓存同时进行的回源数最多为 `max-concurrent`，超出的回源等待 `acquire-timeout` 后抛出 `SourceLoadRejectedException`。指标：`cocache.load.rejections`。默认不限制。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.3.0")
```

## v5.2.0

**模块组：** `me.ahoo.cocache` · 次版本，仅新增 API。Redis 线格式与失效消息格式不变，5.1.x 与 5.2 实例可共享 Redis。

### L2 陈旧上限：`@CoCache.clientSideTtl`

失效事件经 Redis Pub/Sub 至多投递一次。事件丢失时，其它实例会一直使用 L2 副本，直到值的 `ttl`（默认 3600 秒）到期。

```kotlin
@CoCache(clientSideTtl = 30)
interface UserCache : Cache<String, User>
```

- L2 副本最多存活 `clientSideTtl` 秒，过期后从 Redis 重新填充；L1 仍保留完整 TTL。
- 默认 `0` 不限制，与 5.1 行为一致。
- 只在写入 L2 时计算，命中路径没有额外开销；每次 L2 过期需要一次 Redis 往返。
- 启用后，L2 命中时 `getTtlAt` 返回 L2 副本的到期时间。

### Micrometer 指标

classpath 上有 Micrometer 时（`spring-boot-starter-actuator` 会引入），starter 绑定 `cocache.*` 指标，按 `cache` 标签区分：`hits{level=l2|l1}`、`misses`、`loads`（timer）、`load.failures`、`filtered`、`stale.discards`、`evictions.received`、`resets`、`l2.size`，以及不带标签的 `eviction.publish.failures`。完整说明见[运维](../operations/observability.md#metrics)。

- 统计由编排层以 `LongAdder` 累计，可通过 `CoherentCache.stats` 直接读取。
- L2 命中计数（`hits{level=l2}`）默认关闭，用 `cocache.metrics.client-side-hits=true` 开启：在最热的路径上计数会使 L2 命中吞吐下降 8%–15%（JMH，1–8 线程）。其余指标都不在命中路径上，命中路径吞吐不变。
- `RedisCacheEvictedEventBus.publishFailureCount` 记录发布失败次数。

### 移除 CosId 依赖

`cocache-core` 只用 CosId 生成 clientId，现改用 JDK 实现。

- `cosid-core` 不再随 CoCache 传递引入。直接使用 CosId 的项目需要自行声明依赖。
- 移除 `CosIdHostAddressSupplierAutoConfiguration`：容器中的 CosId `HostAddressSupplier` 不再用于 clientId 的 host 部分。clientId 的唯一性由随机后缀保证，host 只影响可读性。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.2.0")
```

## v5.1.1

**模块组：** `me.ahoo.cocache` · 补丁版本，与 5.1.0 向后兼容，Redis 线格式与失效消息格式不变。

- **clientId 在实例间保证唯一。** `HostClientIdGenerator` 此前以 `{计数器}:{pid}@{host}` 作为 clientId，但 host + pid 并不唯一：同一宿主机上以 host 网络模式运行的两个容器 IP 相同、pid 都可能为 1。订阅方会忽略 publisherId 等于自身 clientId 的失效事件，因此这两个实例会互相丢弃对方的失效，L2 中的旧值要等到 TTL 才过期。clientId 现为 `{计数器}:{pid}:{随机后缀}@{host}`；`ClientIdGenerator` 的契约补充了“必须在所有实例间唯一”。
- 依赖：CosId 3.4.1，fluent-assert 1.2.1。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.1.1")
```

## v5.1.0

**模块组：** `me.ahoo.cocache` · 次版本，仅新增 API。Redis 线格式与失效消息格式不变，5.0.x 与 5.1 实例可共享 Redis。

### 集合值缓存的原子元素增删

并发的“读整集 → 修改 → 写整集”会在实例间丢失更新。缓存接口现在可以再声明 `SetElementsCache<K, E>`，每次增删都是一次原子的 L1 操作：

```kotlin
@CoCache(ttl = TtlAt.FOREVER)
interface PolicyIndexCache : Cache<String, Set<String>>, SetElementsCache<String, String>

policyIndexCache.addElements(key, listOf(policyId))
policyIndexCache.removeElements(key, listOf(policyId))
```

- **装配**：分布式缓存须实现新的 SPI `SetElementsStore`。Redis 使用 `RedisSetDistributedCache(redisTemplate)`（原生 Redis Set，与 `SetToSetCodecExecutor` 布局相同），`InMemoryDistributedCache` 同样支持。代理声明了 `SetElementsCache` 而存储不支持时，创建代理即失败，错误信息给出修复方法。
- **语义**：L1 是权威副本，增删不访问 `CacheSource`。加入时替换负缓存（哨兵不会残留在集合中）。每次增删后，key 的到期时间按缓存的 `TtlPolicy` 重置（`TtlAt.FOREVER` → 无到期时间，即使此前是 60 秒的负缓存）。对不存在的 key 或负缓存执行移除不做任何事；移除最后一个元素会删除 key。
- **一致性**：失效戳 → L1 原子增删（一次 Lua 往返）→ 淘汰 L2 → 广播失效事件。读己之写与在途加载保护同 `setCache`。
- **失败总会暴露**：元素增删是显式写入，L1 失败时总是抛出异常，即使 `strictFailure = false`。更新仍可能已生效（例如响应超时），因此仍会淘汰本地副本并广播失效。两个操作都是幂等的，调用方可以重试。
- **写回安全**：对实现 `SetElementsStore` 的存储，回源写回改为条件写入（仅当 key 不存在或为负缓存时写入），撤销改为比较后删除。此前，开始于 `addElements` 之前的回源（例如写入负缓存）可能覆盖或删除新加入的元素。`InMemoryDistributedCache` 实现了该 SPI，因此对任意值类型都使用条件写回。
- 新增 `TtlPolicy.valueTtlAt()`（含抖动的命中值到期时间）；`RedisDistributedCache` 改为 `open`。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.1.0")
```

## v5.0.1

**模块组：** `me.ahoo.cocache` · 补丁版本，与 5.0.0 向后兼容，Redis 线格式不变。

- **读取时不再删除损坏载荷。** 无法解码的载荷仍按未命中处理，由一致性缓存回源后的写回（受失效戳保护）覆盖。此前读取会无条件 `DEL`，可能误删其他实例刚写入的有效值。
- **`cocache-spring-boot-starter` 移除 `actuator-support` / `cloud-support` Gradle capability。** Actuator 改为 `compileOnly`，端点仍只在应用自行引入 `spring-boot-starter-actuator` 时启用。POM 不再列出 actuator 可选依赖；未使用这两个 capability 的 Maven/Gradle 用户不受影响。
- 构建：为 Gradle 10 做好准备（构建脚本不再使用已弃用 API），改用 Kotlin `-jvm-default=enable`（字节码与 `-Xjvm-default=all-compatibility` 相同）。测试同时在 JDK 25 上运行。
- 文档站：修复 3 张无法渲染的时序图，修复文档工具链的全部 Dependabot 安全告警。

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.0.1")
```

## v5.0.0

**模块组：** `me.ahoo.cocache`

5.0 以三条第一性目标重建一致性内核：陈旧度有上界、失效不被吞没、命中路径够便宜。这是不提供兼容桥接的破坏性版本。**Redis 存储结构与失效消息格式保持不变**，滚动升级期间 4.x 与 5.0 实例可以共享同一 Redis。

### 正确性修复

- **L1 读不到绝不视为负缓存**：Redis 读取改为一次原子往返（Lua 脚本同时返回 TTL 与值）。key 不存在、读取期间被删除、载荷损坏都按未命中处理并回源。此前若在 `TTL` 与 `GET` 之间发生并发淘汰，会被解码为负缓存并写入 L2，直到旧 TTL 到期（默认永久）。
- **本地写入使在途回源失效**：同实例上的 `evict`/`setCache` 现在会让并发回源放弃陈旧写回（此前只有远端事件生效）；L1 → L2 填充受同样保护。
- **代理抛出原始异常**：代理解包 `InvocationTargetException`，调用方不再收到 `UndeclaredThrowableException`。
- **默认陈旧度有界**：默认 `ttl` 为 3600 秒（原为永久）；负缓存使用独立的 `missingTtl`（默认 60 秒，原与命中值共用 TTL）；默认 L2 为有界 Caffeine（10000 条）；失效通道每次（重新）订阅都会清空 L2，丢失的 Pub/Sub 消息不会让 L2 永久陈旧。
- **读己之写**：同一线程 `evict`/`setCache` 之后的 `get`，不会返回开始于该次失效之前的加载结果，而是重新加载一次。
- **Spring Cache**：`get(key, valueLoader)` 按 key 只加载一次（满足 `@Cacheable(sync = true)`）；`retrieve` 改用专用线程池，不再占用 ForkJoin 公共池。
- **有状态组件不再共享**：`ClientSideCache`、`DistributedCache`、`KeyConverter` bean 只按名称解析；此前按泛型类型匹配的 bean 会被同值类型的所有缓存共享。
- **JoinCache.evict(key) 不再回源**：只淘汰主缓存。

### 架构

- `cocache-api` 承载全部 SPI：`CacheStore` → `ClientSideCache` / `DistributedCache`、`CacheEvictedEventBus` / `CacheEvictedSubscriber` / `CacheEvictedEvent`、`KeyConverter`、`KeyFilter`、`CacheSource`。
- `CacheValue` 为密封类型：`PresentValue(value, ttlAt)` | `MissingValue(ttlAt)`。
- 存储层只存不判；TTL 策略（`TtlPolicy`）由编排层持有。
- `DefaultCoherentCache` 以 `SingleFlight` 按 key 合并回源（无分段锁碰撞），以 `InvalidationStamps` 保护写回。
- CoCache 与 JoinCache 代理共用一个 `CacheInvocationHandler`。

### 性能

JMH，4.3.0 对比 5.0.0，同一机器、同一 Redis（ops/s）：

| 基准 | 4.3.0 · 1 线程 | 5.0.0 · 1 线程 | 4.3.0 · 8 线程 | 5.0.0 · 8 线程 |
|---|---:|---:|---:|---:|
| L2 命中 | 31.1M | 32.6M | 217.5M | 235.9M |
| L1 读取 | 3,188 | 6,144 | 5,438 | 10,758 |
| 未命中回源 | 1,487 | 3,082 | 2,467 | 5,173 |
| 写入 | 2,779 | 2,804 | 4,714 | 4,694 |

一次 Lua 往返取代 `TTL` + `GET`，L1 读取与未命中回源约快 2 倍。L2 命中保持随线程扩展：有界 Caffeine 在读取时对照缓存时钟 `CacheClock` 判断过期。基准随仓库提供：`RedisCacheBenchmark`（`./gradlew :cocache-spring-redis:jmh`）。

### 从 4.x 迁移

| 4.x | 5.0 |
|-----|-----|
| `me.ahoo.cache.DefaultCacheValue(value, ttlAt)` / `.forever(v)` / `.missingGuard(...)` | `CacheValue.of(value, ttlAt)` / `CacheValue.forever(v)` / `CacheValue.missing(ttlAt)` |
| `cacheValue.isMissingGuard` | `cacheValue.isMissing`（或 `is MissingValue`） |
| `ComputedTtlAt.at(ttl)`、`ComputedTtlAt.FOREVER`、`CacheSecondClock.INSTANCE.currentTime()` | `TtlAt.at(ttl)`、`TtlAt.FOREVER`、`TtlAt.currentTime()` |
| `ClientSideCache` / `DistributedCache` 继承 `Cache`（`cache[key] = v`） | 二者是 `CacheStore`：`getCache` / `setCache` / `evict` |
| `me.ahoo.cache.distributed.DistributedCache`、`me.ahoo.cache.consistency.CacheEvicted*`、`me.ahoo.cache.converter.KeyConverter`、`me.ahoo.cache.KeyFilter` | `me.ahoo.cache.api.distributed.DistributedCache`、`me.ahoo.cache.api.consistency.CacheEvicted*`、`me.ahoo.cache.api.converter.KeyConverter`、`me.ahoo.cache.api.filter.KeyFilter` |
| `@GuavaCache`、`GuavaClientSideCache`、`GuavaCacheEvictedEventBus` | `@CaffeineCache`、`CaffeineClientSideCache.build(...)`、`LocalCacheEvictedEventBus` |
| `MockDistributedCache` | `InMemoryDistributedCache` |
| `CoherentCache.clientSideCache` / `.distributedCache` / ... | `CoherentCache.configuration.clientSideCache` / ... |
| 自定义 `CacheEvictedSubscriber` | 实现 `onReset()`（放弃本地副本） |
| 自定义 `CodecExecutor` | `executeAndDecode(key)` 自行读取值与 TTL；继承 `StringCodecExecutor` / `HashCodecExecutor` 或 `AbstractCodecExecutor` |
| 按类型匹配的 `ClientSideCache<User>` bean | 命名为 `UserCache.ClientSideCache` |
| `TtlConfiguration`、`TtlConfigurationAware`、`ComputedCache` | 已移除，TTL 来自 `@CoCache`（`TtlPolicy`） |
| `@CoCache` 不指定 `ttl` 即永久 | 现为 3600 秒；如需旧行为请显式设置 `ttl = TtlAt.FOREVER` |
| `JoinCache.evict(key)` 同时淘汰两个缓存 | 只淘汰主缓存；同时淘汰请用 `evict(firstKey, joinKey)` |
| `CacheSource` 内部读同一缓存的同一 key 会重入锁 | 改为抛出 `IllegalStateException` 快速失败（原行为会导致错误淘汰） |

### 依赖版本

| 依赖 | 版本 |
|------|------|
| Spring Boot | 4.1.1 |
| CosId | 3.2.1 |
| Guava | 33.7.2-jre |
| Kotlin | 2.4.21 |
| JUnit | 6.1.3 |

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:5.0.0")
```

```xml
<dependency>
  <groupId>me.ahoo.cocache</groupId>
  <artifactId>cocache-spring-boot-starter</artifactId>
  <version>5.0.0</version>
</dependency>
```

## v4.3.0

**模块组：** `me.ahoo.cocache`

### 亮点

- **击穿防护加固** —— `DefaultCoherentCache` 的 per-key 锁映射（存在锁对象回收竞态，可能导致并发重复回源）替换为 Guava `Striped` 锁（#519）。
- **时钟线程启动竞态修复** —— `CacheSecondClock` 计时线程启动不再与字段初始化竞态；杜绝"时钟冻结 → 缓存永不过期"的故障模式（#519）。
- **旧值回填竞态修复** —— 引入 per-key 失效代际计数器，在途回源可检测加载期间到达的失效事件：过期结果被丢弃（或补偿淘汰），不再钉死在两级缓存直至 TTL（#519）。
- **生命周期管理** —— `CoherentCache` 继承 `AutoCloseable`，新增幂等 `close()`（注销事件订阅 + 关闭分布式缓存）；Spring 容器关闭时自动销毁缓存（#519）。
- **脏载荷自愈** —— 无法解码的 Redis 值被删除并按缓存未命中处理（回源重建），不再每次读取都抛异常（#520）。
- **null 值归一化** —— null 值在所有 codec 下一致写入为负缓存哨兵（此前：空串损坏、NPE 或 codec 各异的语义）（#520）。
- **Redis 故障降级** —— 默认情况下，Redis 读失败降级为缓存未命中语义（回源，业务无感），写/evict 失败仅记录告警。设置 `cocache.redis.strict-failure=true` 可恢复严格抛出行为（#520）。
- **Hash/Set 原子写入** —— 结构型 codec 写入使用单 key Lua 脚本（`DEL` + `HSET`/`SADD` + `EXPIRE`），消除并发写"字段混合"脏值。空 Map/Set 写入改为静默淘汰而非抛异常（#520）。
- **哨兵值可配置** —— 新属性 `cocache.redis.missing-guard-sentinel` 缓解业务数据与 `"_nil_"` 哨兵的碰撞（#520）。

### 破坏性变更与行为说明

- **API 移除（唯一破坏性变更）**：`AbstractCodecExecutor.setPipelined`/`serialize` 成员被移除——仅影响直接继承该抽象类的第三方 codec。
- `CodecExecutor.executeAndDecode` 返回类型可空化（`CacheValue<V>?`）——对实现者协变兼容；直接调用方重编译时需处理 `null`。
- Redis 故障默认降级（此前为抛异常）；JSON codec 的 null 值从 `"null"` 字面量往返变为负缓存哨兵。
- Spring 容器关闭时自动 close 缓存；`FactoryBean.getObject()` 返回记忆化实例（消除重复事件订阅）。
- `strict-failure` / `missing-guard-sentinel` 仅作用于自动装配（fallback）创建的缓存；自定义 `DistributedCache` Bean 不受影响。
- 线上格式（存储结构、失效消息）零变更——滚动升级完全兼容。

### 依赖版本

| 依赖 | 版本 |
|------------|---------|
| Spring Boot | 4.1.0 |
| CosId | 3.2.0 |
| Guava | 33.6.0-jre |
| Kotlin | 2.4.10 |
| JUnit | 6.1.3 |

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:4.3.0")
```

```xml
<dependency>
  <groupId>me.ahoo.cocache</groupId>
  <artifactId>cocache-spring-boot-starter</artifactId>
  <version>4.3.0</version>
</dependency>
```

## v4.2.0

**模块组：** `me.ahoo.cocache`

### 依赖版本

| 依赖 | 版本 |
|------|------|
| Spring Boot | 4.1.0 |
| CosId | 3.2.0 |
| Guava | 33.6.0-jre |
| Kotlin | 2.4.0 |
| JUnit | 6.1.1 |

### Gradle 配置

```kotlin
implementation("me.ahoo.cocache:cocache-spring-boot-starter:4.2.0")
```

```xml
<dependency>
  <groupId>me.ahoo.cocache</groupId>
  <artifactId>cocache-spring-boot-starter</artifactId>
  <version>4.2.0</version>
</dependency>
```

## 历史版本

完整的发布历史请查看 [GitHub Releases](https://github.com/Ahoo-Wang/CoCache/releases)。
