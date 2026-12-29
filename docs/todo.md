# 待办清单

截至 v8.3.1（`main` 为 8.x 主干，当前最新 `8.3.1`；6.x 修复进 `6.x` 维护分支）。本文只列**当前待办、待维护者决定的事项、活跃的测量/工作方式说明以及已知限制**。目标与已交付里程碑见 [roadmap.md](roadmap.md)，完整发布记录见 [changelog](../wiki/guide/changelog.md)，现行规范见 [architecture.md](architecture.md)，设计与论证见 [RFC 0005](rfc/0005-v8-target-architecture.md)，历史审查与测量报告归档在 [docs/investigations/](investigations/)。完成一项后从本文删除，并在 [roadmap.md](roadmap.md) 的对应版本中记为已交付。

## 1. 6.x 维护分支跟进

6.10.0 是 6.x 的最后一个功能版本，之后 `6.x` 分支仅作缺陷修复，由维护者按需排期发布 6.10.x。

- [ ] **6.x 缺陷修复**：[#747](https://github.com/Ahoo-Wang/CoCache/issues/747)（断线时 Lettuce 以同一异常实例使在途命令全部失败，自抑制抛出 `IllegalArgumentException` 导致批量读漏释放其余 key 的 lease；`main` 已在 #746 修复），以及登记在 6.x 的其余 `bug` issue（#761、#804–#807、#884、#890、#900、#903）。
- [ ] **确认 6.9.1 已上 Maven Central**：核实 v6.9.1 的 [Packages Deploy](https://github.com/Ahoo-Wang/CoCache/actions/runs/40867726421) 成功且 `cocache-core`、`cocache-spring-boot-starter` 的 6.9.1 可解析（若尚未确认或需补发）。
- [ ] **仍在 6.x 的下游升级配置提示**（6.9.0 起无 loader 缓存默认 fail closed）：
  - 依赖 6.7–6.8 的应用（如仍停留在 6.x 的撤销表）需显式配置 `read-failure: degrade`，否则 Redis 故障时从放行变为报错。
  - Spring Cache 无 loader 缓存上，`@CacheEvict` 失败改为抛出；如需保留重试，配置 `invalidate-failure: retry`。

## 2. 需要维护者决定（RFC 0005 §11）

已决定的事项（如 Q11 不采用读写锁实现重置严格线性化）已归档至 [roadmap.md](roadmap.md)。当前仍未排期的决策项：

| 问题 | 现状 |
|------|------|
| Q5 `cocache-spring` 可选依赖 Reactor（响应式事务） | 推迟至 8.x 后续版本，视下游需求决定 |
| Q7 接口式代理与受检异常：构建期生成实现 | 推迟至 8.x 后续版本，视下游需求决定 |

## 3. JMH、CI 与工作方式

### JMH 测量

- 改动命中路径（L2 / L1 命中）的 PR 必须附 `scripts/jmh-compare.sh` 与基线（上一版本或 `origin/main`）的 1 线程与 8 线程对比表，且包含 `l2HitMixed`；方法固化在 `scripts/jmh-compare.sh` 与 [architecture.md](architecture.md) §14。
- **精简筛选**：按 diff 改动的开销，每种开销只选占比最大的基准（始终保留 `l2HitMixed`），并在 PR 中写明未跑基准及理由。单次对比控制在 15 分钟内：先以 `-r 3 --warmup-iterations 2 --warmup-time 2s --iterations 3 --time 3s` 筛查，中位数退化落在 2%–4% 的格子按默认 5 轮补跑。
- **本机锁协同**：整套构建会把负载推高到 9–12。`/tmp/cocache-jmh.lock` 存在时，其它会话不开 `./gradlew check`、`lincheck` 与整套测试；逐格补跑间锁会短暂释放，等待锁**连续 2 分钟**不存在再启动重任务：
  ```bash
  while :; do while [ -d /tmp/cocache-jmh.lock ]; do sleep 30; done; sleep 120; [ -d /tmp/cocache-jmh.lock ] || break; done; ./gradlew check
  ```
- 维护者通知本机暂停（借给其它项目测量）时，不跑 Gradle、`lincheck`、JMH，不起 Docker 容器，只提交、推送、改 PR 正文，由 GitHub CI 验证。

### CI 与验证

- `Lincheck`（`./gradlew :cocache-core:lincheck`）与 `TLC`（`scripts/tlc.sh`）是非阻塞作业，不列入必需检查，但失败必须查明原因（见 [lincheck-feasibility.md](investigations/lincheck-feasibility.md)、[docs/spec/README.md](spec/README.md)）。
- 本地跑完改动的测试类与一次 `./gradlew check` 通过即可推送；Redis Cluster、Valkey、Spring Boot 4.0、JDK 25 与 Wiki 构建交由 CI。本地测试前取消所有 `SPRING_DATA_REDIS_*` 环境变量（详见 [AGENTS.md](../AGENTS.md)）。
- 每个修复必须附复现用例。协议改动除常规用例外，另以 `TokenConservationPropertyTest`、`MultiNodeSimulationTest`（`-PsimSeed=<n>`）与 `./gradlew :cocache-core:lincheck` 检验。行为变更同步更新 [architecture.md](architecture.md) 与 `wiki/`（en + zh）。

### 分支与审批边界

- 每个切片一个 `<type>/<short-description>` 分支与一个 squash 合并 PR，标题遵循 Conventional Commits，PR 正文英文。
- 偏离 RFC、未定公开 API、线格式变更、新增依赖或 JMH 未达标，须先由维护者确认。

## 4. 已知限制

下列行为是有意取舍或已知边界，当前不计划修改：

- **格式 2 截断的 `E` 条目不自愈**：带版本段标志却不足 44 字节的 `E`（只能来自外部写入或损坏）在到期前每次未命中都会回源，仅影响活性（[architecture.md](architecture.md) 附录 A）。
- **异步数据源超时使用真实时间**：`completeOnTimeout` 仍由 JDK 延迟线程按真实时间计时；若改为协程计时，须附 JMH 对比。
- **失效戳与 `SingleFlight` 按存储 key**：L2 已按编码 key 存储；除非命中路径之外有明确收益，否则不改动失效戳与 `SingleFlight` 的键形态。
- **同 Redis 上多个独立 `RedisBackend` 实例**：事务把独立后端对象视为两份数据，连接同一 Redis 时应共享一个 `RedisBackend` 实例（见 v8.0.1 changelog）。
- **`sharded` 模式未启用拓扑刷新**：若自定义 Lettuce 客户端未开启拓扑刷新且视图落后于 `MOVED`，心跳会每周期重置未受监视连接承载的频道并记 `WARN`（[architecture.md](architecture.md) §9.1）。
