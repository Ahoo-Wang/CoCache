# CoCache 路线图

本文记录 5.1 之后的演进脉络与已交付里程碑：5.x 各版本已全部完成且不再维护；6.x 以 6.10.0 收尾，`6.x` 维护分支只修缺陷；`main` 为 8.x 主干（当前已发布至 v8.3.1）。每一项都对应 [architecture.md](architecture.md) §1 的目标：G1 陈旧度有上界、G2 失效不被吞没、G3 命中路径够便宜。完整发布说明见 [changelog](../wiki/guide/changelog.md)，当前活跃待办见 [todo.md](todo.md)。

## 排序原则

1. **先正确，后功能。** 违反 G1/G2 的缺陷最先修。
2. **先度量，后优化。** 指标先于异步刷新与 lease 上线，否则无基线可比。
3. **先兼容，后破坏。** 线格式变更集中到大版本一次完成。
4. **每项写明目标与验收标准。**

## v5.1.1：修复 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| clientId 唯一性 | G2 | `HostClientIdGenerator` 增加每实例随机后缀，避免 host 网络模式下同机容器 `pid = 1` 导致互滤失效事件 | ✅ 5.1.1 |

## v5.2：陈旧有界、可观测 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 移除 CosId 依赖 | 精简依赖 | 用 JDK（`ProcessHandle`、`NetworkInterface`）替代 `ProcessId` / `LocalHostAddressSupplier`；`cocache-core` 不再传递 `cosid-core` | ✅ 5.2 |
| L2 陈旧上限 | G1 | `@CoCache.clientSideTtl` 限制 L2 副本陈旧上界，命中路径零开销 | ✅ 5.2 |
| 指标 | 验证 G1–G3 | Micrometer（`LongAdder`）：分层命中率、回源耗时与异常、SingleFlight 合并数、戳作废写回数、发布失败数、`onReset` 次数 | ✅ 5.2 |

## v5.3：批量与尾延迟 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 批量读 | G3 | `CacheGetter.getAll` / `CacheSource.loadAll`、L1 一次 Lua 批量读、逐 key 戳保护、JoinCache 走批量 | ✅ 5.3 |
| 过期前刷新 | G3 尾延迟 | 软 TTL 后返回旧值并异步刷新，刷新受戳保护 | ✅ 5.3 |
| Redis 故障保护 | G1 + 保护数据源 | 回源并发上限（bulkhead）；失效通道断开期间 L2 降至 `maxStaleness` | ✅ 5.3 |

## v5.4：失效通道 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| Sharded Pub/Sub | 集群扩展 | 基于 `SPUBLISH` / `SSUBSCRIBE` 的 EventBus（默认关闭，需全集群一致） | ✅ 5.4 |
| 外部失效接入 | G1 | 公开外部失效协议与 CDC（Debezium/Canal）接入示例 | ✅ 5.4 |
| RESP3 client tracking 预研 | G2 | 结论：6.0 不采用，暂缓评估（[RFC 0002](rfc/0002-resp3-client-tracking.md)） | ✅ 结论归档 |

同期产出 6.0 设计 RFC：[RFC 0001](rfc/0001-l1-write-back-lease.md)（已被 [RFC 0003](rfc/0003-target-architecture.md) 取代）。

## v6.0：目标架构重构（[RFC 0003](rfc/0003-target-architecture.md)）— 已完成

不兼容 5.x：API、SPI、模块、Redis 线格式、配置项一次性重做。JMH 对比见 RFC 0003 §7.1。

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| L1 lease 栅栏 | G2 | 协议内竞态不再在 L1 留下旧值；取代 `fillCache`/`evictIfUnchanged` 与写后撤销 L1 | ✅ 6.0.0 |
| 同节点失效吞没（RFC 0003 §10 C1、v3-1） | G2 | 失效方在修改 L1 前后各递增一次戳；`put` 不写 L2 | ✅ 6.0.0 |
| 跨实例回源互斥与单次刷新 | 保护数据源、G3 | 复用 lease 与刷新令牌，全集群同一 key 只回源 / 刷新一次 | ✅ 6.0.0 |
| 原子失效与广播 | G1 | 失效、写入在一次 Lua 中完成 `DEL`/写入 + `PUBLISH`，各 1 次往返；环境不支持时退回非原子并告警 | ✅ 6.0.0 |
| 失效重试 | G1 | L1 写入失败的失效进入有界重试队列，排队期间未命中跳过 L1 | ✅ 6.0.0 |
| 新线格式 | G2、可演进 | 标量 String + 36 字节定长头，集合 Hash（控制字段与成员分离）；去掉 `_nil_` 哨兵；格式版本字段 | ✅ 6.0.0 |
| Lettuce 原生后端 | G3 | 去掉 Spring Data Redis；共享连接多路复用批量读；每后端一条订阅连接；订阅心跳；Sharded 通道（slot 迁移自动重订阅） | ✅ 6.0.0 |
| 声明与装配 | 简化 | `CacheSpec` + `CacheRuntime`、配置分层与启动校验、`@CoCache` 接口式声明 | ✅ 6.0.0 |
| Spring 集成 | 正确性 | `CoCacheSpringCacheManager`（`sync = true` 走 lease 保护的回源）；`TransactionalInvalidator` | ✅ 6.0.0 |
| 可观测与运维 | 验证 G1–G3 | `CacheMetrics` + Micrometer；actuator 端点 `cocache`（含按 key 查看与失效、`CacheAdmin.inspect`）与 `ExternalInvalidator` | ✅ 6.0.0 |
| 精简删除 | 简化 | 删除 5.x 全部包与模块、L2 可替换、Jedis | ✅ 6.0.0 |

## v6.1：可部署性 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| Spring AOT / GraalVM 原生镜像 | 可部署 | 构建期登记接口代理、SpEL 根对象与默认 Jackson codec 值类型的 RuntimeHints，支持 AOT 生成初始化代码与原生冒烟构建 | ✅ 6.1.0 |
| 执行器可配置 | 运维 | 按 bean 名指定刷新与异步执行器，用户提供的执行器不随运行时关闭 | ✅ 6.1.0 |
| `SetCache` 驱逐检查 | 安全 | 启动检查各主节点 `maxmemory-policy`（`warn \| fail \| off`，默认 `warn`），防止 `allkeys-*` 驱逐唯一副本 | ✅ 6.1.0 |

## v6.3：异步 API 与 6.1 之后的改进 — 已完成

6.2 未单独发布，内容随 6.3.0 一并交付。

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 异步 API（[RFC 0004](rfc/0004-async-api.md)） | G3 尾延迟、非阻塞栈 | `cache.async()` 视图、`AsyncCacheLoader`、原生异步 Redis 后端、Spring Cache `retrieve` 与异步 TCK | ✅ 6.3.0 |
| `putAll` 批量写入 | G3 | 按 slot 分组、单脚本写入并广播，逐 key 遵守写入方顺序 | ✅ 6.3.0 |
| 链路追踪 | 可观测 | 仅在未命中与回源路径接入 Micrometer `Observation`（`LoadObserver`、`MicrometerLoadObserver`），命中路径零开销 | ✅ 6.3.0 |
| TCK `MultiNodeSpec` 与 `FaultSpec` | G1、G2 验收 | 三运行时多节点交错与计数断言；断线不重放、降级限龄、重试放弃、`NOSCRIPT` 回退等故障场景 | ✅ 6.3.0 |
| Valkey CI | 兼容性 | CI 任务 `Test (Valkey)` 在单机 Valkey 上运行 `cocache-redis` 与 starter 测试 | ✅ 6.3.0 |
| 集合基准与 `HKEYS` 读优化 | G3 | `SetCacheBenchmark` 验证保留 Hash 编码；集合读脚本改用 `HKEYS` + `HGET !f`（1000 成员服务端读吞吐约 1.76×） | ✅ 6.3.0 |
| L2 命中计数 | 可观测 | 分条带计数器（`LongAdder`），默认关闭（开启时 8 线程 `l2HitViaInterface` 约 −8.9%，#655），由 `cocache.metrics.local-hits` / `recordLocalHits(true)` 开启 | ✅ 6.3.0（#655） |

## v6.3.1：修复 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 非原子模式下执行器拒绝写入收尾 | G2 | 派发被拒时在完成线程直接 `publishAsync`，保留写入原始结果或异常 | ✅ 6.3.1 |
| 命令超时后的补发广播评估 | G2 | 评估后维持现状（有上界的追加等待无法关闭窗口却拖慢失败路径），理由记入 `architecture.md` | ✅ 6.3.1 |

## v6.4：Kotlin 协程 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| `cocache-coroutines` | 易用 | Kotlin 挂起视图、`SuspendingCacheLoader` 与 `suspendingLoader`（8.0 起并入 `cocache-core`） | ✅ 6.4.0 |

## v6.4.1：修复与异步性能 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 8 线程异步闭环性能 | G3 | 减少多余执行器派发（[调查报告](investigations/async-8t-gap.md)），L1 命中 1/8 线程提升 +5.5%/+8% | ✅ 6.4.1 |
| 异步命令超时改用 Lettuce `TimeoutOptions` | G3 | 单机由 Lettuce 计时、集群以时间轮兜底，不再依赖 JDK 单线程延迟调度器 | ✅ 6.4.1 |
| Lettuce 6.8（Spring Boot 4.0）兼容 | G1 | 去掉强制重连对 `Delegating` 的依赖，CI 增加 Spring Boot 4.0 兼容性任务 | ✅ 6.4.1（#675） |
| 协程示例 | 易用 | `cocache-example` 新增 WebFlux + 协程示例 `CoroutineController` | ✅ 6.4.1 |

## v6.5：5.x 数据迁移 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 读不懂的内容不再静默丢弃 | G1 | 新增 `foreignFormat` 策略（`fail` / `reclaim`），无数据源时默认 `fail` | ✅ 6.5.0 |
| `CoCache5Migrator` | 易用 | 5.x 数据原地迁移工具（备份、`dryRun` / `rollback` / `dropBackups`；v8 已移除） | ✅ 6.5.0 |

## v6.6：外来格式写入 fail closed — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 增删成员与更高格式 fail closed | G1 | 集合增删不再覆盖读不懂的内容；无数据源读取遇到更高格式版本抛出 `CacheReadException`（保留 key、不写 L2） | ✅ 6.6.0（#679） |

## v6.7：按摘要的条件读写 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 条件写入与条件读取 | G1、G3 | 原子 `putIfMatch` 与省载荷 `getIfChanged`，读写对外来格式分类一致 | ✅ 6.7.0（#683） |

## v6.8：按版本有序的写入 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 按版本写入与带版本回源 | G1、G2 | 原子 `putIfNewer` / `invalidateIfNewer`、`versionedLoader`、墓碑与 `getVersioned`、TCK `VersionedSpec` | ✅ 6.8.0（#693、#694） |

## v6.9 / v6.9.1：架构审查修复 — 已完成

审查与编号见 [RFC 0005](rfc/0005-v8-target-architecture.md) 附录 A、B。

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 无数据源 fail closed 与 Redis 失败路径 | G1、G2 | 无数据源读失败抛出、`invalidate` 默认抛出、超时脚本不再写出、读超时释放 lease、订阅与退订串行化 | ✅ 6.9.0（#700、#701） |
| 事务内失效与提前刷新退避 | G2、G3 | 回滚与未知提交结果同样失效、迟到登记不丢失、无令牌重填退避与短寿命不设刷新点 | ✅ 6.9.0（#697、#698） |
| 中断与 fill/reclaim/release 未知失败释放令牌 | G1、G2 | 中断与超时一致取消命令并释放令牌 | ✅ 6.9.1（#704） |

## v6.10：6.x 收尾 — 已完成

6.10.0（2026-11-01 发布）是 6.x 的最后一个功能版本，之后在 `6.x` 维护分支上只修缺陷（RFC 0005 §9）。

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 运维与核心审查项 | G1、G2、运维 | 驱逐检查改读 `INFO memory`（`assume-maxmemory-policy`）、未知缓存 `DELETE` 返回 404、监听器异常隔离、注册失败释放 namespace、单调时钟、同步跟随者可中断、确定性竞态测试 | ✅ 6.10.0（#707–#711） |

## v8.0.0：目标架构（[RFC 0005](rfc/0005-v8-target-architecture.md)）— 已完成（2026-11-08）

跳过 v7，直接发布 8.0.0（基线 JDK 21，不兼容 6.x，不提供迁移工具；8.x 内线格式冻结、兼容性承诺自 8.0.0 生效）。M1–M8 与 GA 前架构审查（[ga-architecture-review](investigations/ga-architecture-review.md)）全部完成，JMH 对比满足 RFC 0005 §7 预算（[jmh-8.0-ga](investigations/jmh-8.0-ga.md)）。

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 权威与派生分型与能力即类型 | G1、G2、简化 | 按能否从数据源重建分为 `Cache` / `VersionedCache` 与 `Store` / `VersionedStore` / `SetStore`；派生缓存必须声明来源（`externallySourced()`）；`Unknown` 仅表示故障；删除抛出默认方法，带版本 `evict` 编码为状态 `E`（V1–V3） | ✅ 8.0.0（M3–M5） |
| 一份协程实现、三种变体 | 简化、可检验 | 协议写成一份 `suspend` 实现，同步/异步/挂起共用；`L1Store` 为 `suspend`（Java 用 `FutureL1Store` 适配）；`cocache-coroutines` 并入 `cocache-core`；引擎拆分为 `AbstractEngine` 与独立协作者（V4、V5） | ✅ 8.0.0（M1–M5、#929–#935） |
| 失败路径确定与令牌守恒 | G1、G2 | 区分确定未执行（`L1RejectedException`）与结果未知、`Cache` 补偿失效、`TokenReleaser` 异步退避释放、`CacheFailures.isTransient`、命令连接心跳（V7） | ✅ 8.0.0（M2–M5、#919、#925、#937） |
| 线格式 2 与布局冻结 | G3、可演进、安全 | 唯一格式 2（版本段、客户端 SHA-256 摘要段、可跳过 TLV 扩展区、状态 `E`）；key 为 `{keyPrefix}{namespace}:{encodedKey}`，频道带前缀（V8、V13） | ✅ 8.0.0（M4） |
| 可检验的栅栏 | G2 | 确定性多节点仿真、Lincheck 单节点模型检验、TLA+ 与 TLC 模型检验（V9） | ✅ 8.0.0（M2、M8） |
| 三层配置、Spring 集成与驱逐风险检查 | 正确性、易用 | `defaults` / `overrides`（只收紧） / `caches.[name]` 三层合并、`CoCacheFactory` 与 `lock` / `pin`、`CacheNameContributor`（`cocache-spring`）、`CoCacheSpringCacheAutoConfiguration`、`StoreEvictionRisk` 与 `CacheAdmin.observedEntryTtl`（覆盖按条目寿命的写与只读实例）、事务内回源门控与回滚失效、端点默认只读（V10、V11） | ✅ 8.0.0（M6–M7、#921、#946–#954、#964–#965） |

## v8.0.1：事务与超时修复 — 已完成（2026-11-14）

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 多独立后端事务隔离 | G2 | `FillKey` 将后端对象计入身份，独立后端上同名 keyspace 的回滚与提交不再互相覆盖 | ✅ 8.0.1（#990） |
| 超时先放弃命令再通知调用方 | G1、G2 | 单条与批量命令超时先放弃底层命令再交付超时异常，关闭超时与写出之间的竞态窗口；多节点仿真带版本填充判据回归 | ✅ 8.0.1（#991、#992） |

## v8.1.0：只读权威存储 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 只读权威存储（`readOnly`） | 安全、最小权限 | `Store` / `VersionedStore` / `SetStore` 支持只读声明（spec、`@CoCache(readOnly = true)`、`cocache.caches.[name].read-only`）；Redis 侧走 `EVALSHA_RO` / `EVAL_RO` 与只读 `READ_PROBE`，新增 SPI `CoherenceBackend.readOnlyStore` 与 `CacheAdmin.readOnly` | ✅ 8.1.0 |
| 延迟原子广播探测与订阅 ACL 报错 | 运维 | 原子广播探测延迟至首个读写存储创建（新增 `RedisBackend.atomicBroadcastIfProbed`），只读实例不触碰写权限；ACL 拒绝订阅时明确给出需放行的频道模式 | ✅ 8.1.0 |

## v8.2.0：Spring Boot 4.2、Cluster 加固与审查修复 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| Spring Boot 4.2.0 与 Cluster（Lettuce 7.8）连接预建 | 兼容性、G1 | 构建基线升级至 Spring Boot 4.2.0（保持 `kotlinx-coroutines` 1.10.2 与 Boot 4.0 兼容）；Cluster 构造时预建各主节点连接并使心跳与路由连接一致（`host:port`），避免 `REJECT_COMMANDS` 下懒建连首命令即失败 | ✅ 8.2.0（#1022、#1023） |
| 启动期驱逐检查退避重试 | 运维、G1 | 暂态超时/断线/集群恢复期最多重试 5 次，新增 `RedisBackend.readMaxmemoryPolicies()` 保留失败根因 | ✅ 8.2.0（#1009） |
| 协议、AOT 与配置边界修复 | G1、G2 | `Store` 拒绝带版本+摘要条目、解码为 `null` 按不可读处理、非法失效帧触发重置、`CacheManager` 别名纳入启动检查、AOT 作用域代理别名一致化、按缓存配置修复全局刷新窗口冲突、加载被接管后的同线程重入快速失败 | ✅ 8.2.0（#995–#1001） |

## v8.2.1：核心、Redis 与 Spring 边界修复 — 已完成

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 核心、Redis 与 Spring 23 项修复 | G1、G2 | `CacheRuntime.close()` 与异步派发竞态、`SingleFlight` 批量失败与重入隔离、`InvalidationRetrier` 关闭竞态、`VersionedCache` 墓碑不触发刷新、`tombstoneTtl(Ttl.FOREVER)`、挂起 default 方法受检异常透传、`RECLAIM` 空 key、`NOSCRIPT` 与超时取消协同、分片重订阅陈旧节点标记、事务后阶段与 `evictIfPresent` 去重等 | ✅ 8.2.1（#1040–#1043） |

## v8.3.0：摘要直读、暂态恢复与元数据净化 — 已完成（2026-12-15）

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| `Store.getRemoteWithDigest` 与 `ConditionalGet.Current<V>` | 易用、G1 | `cocache-api` 新增二分支穷尽密封父类型 `ConditionalGet.Current<V>`，三视图与接口代理直接获取 L1 值与 SHA-256 摘要，免去不可达的 `Unchanged` 分支 | ✅ 8.3.0（#1060） |
| `CacheFailures.recoverTransient` / `recoverTransientCompose` | 易用 | `cocache-core` 提供覆盖 Kotlin 同步/`suspend`、Java 同步与 `CompletionStage` 的聚焦暂时性故障恢复，不掩盖非暂态异常与 `Error` | ✅ 8.3.0（#1059） |
| 发布元数据净化 | 兼容性 | 发布库不再导出内部 `cocache-dependencies`（停止向用户泄漏 `spring-boot-dependencies` 及测试约束），显式锁定发布的 `kotlin-stdlib` 2.2.21 与 `kotlinx-coroutines-core` 1.10.2 | ✅ 8.3.0（#1056） |
| 引擎、Redis 与 Spring 加固 | G1、G2、G3 | 时钟回拨安全的租约/刷新抢占、`ShardedInvalidationChannel` 未确认订阅健康状态、`StoreEvictionCheck` 不可变快照与并发 Cluster 策略查询、子毫秒时长防截断、取消与指标对齐、WebFlux 非阻塞示例 | ✅ 8.3.0（#1052–#1058） |

## v8.3.1：许可守恒、重订阅与多事务安全 — 已完成（2026-12-23）

| 项 | 目标 | 内容 | 状态 |
|----|------|------|------|
| 回源许可守恒与无源读取隔离 | G1、保护数据源 | 修复高负载下 `load-acquire-timeout` 并发交接导致的许可泄漏（`SemaphorePermits`）；无源读取不再继承同 flight 其它调用方的加载失败；`degrade-on-error` 仅对 `CacheReadException` 降级，不再绕过限流与超时保护 | ✅ 8.3.1（#1064） |
| 失效通道重订阅与 `MOVED` 加固 | G1、G2 | `pubsub` 与 `sharded` 断连后均将频道标为未确认并逐个重试；`sharded` 仅信任受监视连接上的确认，消除 Cluster `CROSSSLOT` 重订阅拒绝与 `MOVED` 未监视连接静默失聪；`/actuator/health/cocache` 统一报告 `Unconfirmed subscriptions: …` | ✅ 8.3.1（#1064） |
| 多事务管理器嵌套与未知提交结果安全 | G2 | 新增 `TransactionNestingListener`（`cocache-spring`）与 `TransactionNestingRegistrar`（starter），保障多事务管理器嵌套事务的失效与回滚；提交结果未知（含 Spring/JPA/JDBC 报告为回滚的失败提交）时失效延迟 `@CachePut` 并执行延迟 `@CacheEvict(allEntries = true)` | ✅ 8.3.1（#1064、#1066、#1067） |
| 构建与技能治理 | 工程质量 | 升级 Kotlin 编译器至 2.5.0（保持 2.2 发布地板）与 Gradle 9.9.4（`-Xmx2g`）、对齐 `:cocache-example` 2.2 地板、增加 Agent Skills 反馈表单 | ✅ 8.3.1（#1063、#1065、#1068–#1070） |

## 暂缓

下列方向当前未排期，等实测指标或下游需求明确后再评估：

- 按字节限制 L2 容量与压缩 codec。
- Sharded 模式的原子广播（分桶布局，RFC 0003 §8 Q2）。
- 外部失效 CLI（非 JVM 环境构造失效帧并原子执行 `DEL` + `PUBLISH`）。
- RESP3 client tracking 通道（[RFC 0002](rfc/0002-resp3-client-tracking.md)）。
- `cocache-spring` 可选依赖 Reactor 以支持响应式事务（RFC 0005 Q5）。
- 接口式代理与受检异常的构建期生成实现（RFC 0005 Q7）。

已否决：不采用读写锁对重置做严格线性化（RFC 0005 Q11，维护者 2026-11-04 决定：会在 L2 命中路径引入锁，与 G3 冲突；现行程序顺序界由 `architecture.md` I-C、TLA+ 与 Lincheck 保证）。
