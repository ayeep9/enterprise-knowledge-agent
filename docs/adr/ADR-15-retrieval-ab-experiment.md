# ADR-15：检索 A/B 实验框架（按知识库空间流量染色 + 实验分组路由 + 指标/审计）

- 状态：已采纳（P22，2026-11-23）
- 关联：P8 混合检索、P9 BM25 持久化、P20 多级缓存、P21 融合策略 SPI
- 代码入口：`backend/rag-service/src/main/java/com/rag/rag/retrieve/experiment/`（核心）、`backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/audit/ExperimentAuditPublisher.java`（审计落地）、`backend/gateway-service/src/main/java/com/rag/gateway/kb/KbExperimentController.java`（管理接口）

## 1. 背景与目标

P21 之后融合策略（rrf / linear-weight / raw）已可通过 Nacos 全局切换，但**无法按知识库空间灰度**：改一次参数全站生效，无法回答「新策略在 A 空间是否更好、在 B 空间是否更差」。

P22 目标：在不侵入 `HybridRetriever` 与融合策略 SPI 的前提下，以**知识库空间（kbId）**为染色维度做 A/B 实验：

1. 同一空间按百分比切流（0–100%）到指定实验版本，其余流量走基线；
2. 多实验并行，但**同一 kbId 只能归属一个实验**（配置冲突直接拒绝加载）；
3. 实验组可独立覆盖融合策略/权重/rrf-k/topK/重排开关，Nacos 热刷新；
4. 缓存 key 追加 `experimentSig`，不同实验版本缓存互相隔离；
5. 权限过滤与可见集校验顺序不变（染色发生在检索外层，不触碰过滤逻辑）；
6. 配置非法/实验关闭 → 自动回落基线（默认 rrf），检索不中断；支持一键全关；
7. 指标按 expId+version 聚合，实验变更落审计，管理接口仅平台 ADMIN 可写。

## 2. 分层与切面顺序

```
HTTP -> HybridRetriever.retrieve(query, visibleDocIds)
          ^
          |  ExperimentAspect（order = HIGHEST_PRECEDENCE + 10，最外层）
          |    resolve(kbId) -> ExperimentContext(ThreadLocal) -> proceed
          |
          |  RetrievalCacheAspect（P20，默认 LOWEST_PRECEDENCE，内层）
          |    cache(Aspect) 包裹同一方法，读 key 时经 ExperimentSignatureProvider 取 experimentSig
          v
       HybridRetriever 内部：settings.current() / fusionSettings.current()
          ^ 二者都会叠加 ExperimentContext 的实验组覆盖
```

- 实验切面必须**比缓存切面更外层**：否则缓存先算 key，实验签名还没写入 ThreadLocal。
- `ExperimentContext` 用 ThreadLocal 传递 `ExperimentRoute`，切面 finally 清理，避免线程池串味。
- `RetrievalSettings.current()` 与 `RetrievalFusionSettings.current()` 末尾各加一行 `ExperimentContext.applyToParams(...)` / `applyToFusion(...)`，无实验时为恒等变换（P21 行为不变）。

## 3. 数据模型（无新增数据库表）

| 类型 | 位置 | 关键字段 |
|---|---|---|
| `ExperimentSpec` | `experiment/model/ExperimentSpec.java` | `expId/name/enabled/kbIds/trafficPercent/variants/bucketBy/note` |
| `ExperimentGroup` | `experiment/ExperimentGroup.java` | `version/fusionStrategy/rrfK/vectorWeight/bm25Weight/normalize/vectorTopK/bm25TopK/rerankEnabled`（包装类型，null=不覆盖） |
| `ExperimentRoute` | `experiment/ExperimentRoute.java` | `expId/version/baseline/group/signature` |
| 配置 | `RetrievalExperimentProperties`（`rag.retrieval.experiment.*`） | `enabled/bucketBy/metricsEnabled/auditEnabled/maxVariants/experiments` |
| 进程内覆盖 | `ExperimentOverrides` | `ConcurrentHashMap<expId, Override(percent,enabled)>` + `stoppedAll`（重启即失效，Nacos 才是持久真源） |

实验配置全部来自 Nacos（`rag-gateway.yaml` → `rag.retrieval.experiment.experiments` 列表），不落库，因此回滚无 DDL 依赖。

## 4. 路由算法（RetrievalExperimentRouter）

```
resolve(query, visibleDocIds):
  props 为空 / enabled=false / stoppedAll      -> baseline
  kbIds = documentRepository.findDistinctKbIdsByDocIdIn(visibleDocIds)
  kbIds.size() != 1                            -> baseline（多空间/空集不参与实验）
  accepted = ExperimentValidator.validate(props.experiments)
  找第一个 enabled && percent>0 && matchesKb(kbId) 的实验（overrides 可覆盖 percent/enabled）
  hash   = sha256(kbId + "|" + bucketValue + "|" + expId)
  bucket = parseInt(hash[0:8],16) % 100
  bucket >= percent                            -> experimentBaseline(expId)（该实验的基线分支）
  idx    = parseInt(hash[8:16],16) % variants.size()
  group  = variants[idx]
  signature = sha256(expId + "|" + version + "|" + group.signature())[0:12]
```

- `bucketValue` 由 `bucketBy` 决定：`query`（默认，归一化 query）/ `user`（`UserContext.currentUserId()`，缺失为 `anonymous`）/ `kbId`（空间固定分桶，便于整空间置入某组）。
- 分桶**对同一 (kbId, value, expId) 稳定**：同一 query 永远落同一桶，改动 `trafficPercent` 即时生效且不重排已分桶流量。
- `signature` 只取 12 位 hex，作为缓存 key 的实验段；基线返回 `null`，key 不追加段。

## 5. 缓存隔离（P20 key 兼容）

`RetrievalCacheKeyGenerator` 新增 `ExperimentSignatureProvider`（3 参 `@Autowired` 构造，保留 1/2 参构造给单测）：

```
base key = prefix + "v1:" + scope + ":" + paramSig + ":" + strategySig + ":" + queryHash + ":" + visibleHash   // 8 段
实验命中 = base key + ":" + experimentSig                                                                      // 9 段
```

- **仅当 experimentSig 非空才追加**，因此关闭实验框架时 key 与 P21 逐字一致（P21 单测断言 8 段仍成立）。
- 实验版本变更（改 group 权重/策略/版本名）会改变 group.signature → 新 experimentSig → 自动 miss，无需手工清缓存。
- 停实验后 experimentSig 变 null，同 query 回到 8 段 key，与实验期 9 段 key 互不污染。

## 6. 指标、审计、权限

指标（Micrometer，`ExperimentMetrics`）：

| 指标 | 类型 | 标签 |
|---|---|---|
| `kb.retrieval.experiment.group` | counter | `expId`, `version` |
| `kb.retrieval.experiment.cost` | timer | `expId`, `version` |
| `kb.retrieval.experiment.hit` | counter | `expId`, `version` |
| `kb.retrieval.experiment.miss` | counter | `expId`, `version` |

- 基线统一记 `baseline/baseline`；命中实验但落基线分支记 `exp1/baseline`。
- 快照经管理接口 `GET /api/kb/experiment/list` 的 `metrics` 字段读取（项目不暴露 /actuator/metrics）。

审计：`ExperimentAuditSink` 接口 + `ExperimentAuditPublisher`（rag-kb）→ `agent_tool_audit`，`tool_name=kb-experiment`，事件 `EXPERIMENT_CREATED/UPDATED/STOPPED/STOPPED_ALL/OVERRIDES_RESET`，detail 携带 `operator=<userId>,source=api`，traceId `experiment-<millis>`。

权限：所有写接口（`/update`、`/stop`、`/stop-all`、`/reset-overrides`）先 `rbac.isPlatformAdmin(UserContext.currentUserId())`，普通用户返回业务码 `1003`（项目统一用 HTTP 200 + `code` 表达业务失败，与 P20/P21 一致）。

## 7. 降级与热刷新

- 任何异常（配置绑定失败、仓库查询异常、变体索引越界）一律 `warn` + 返回 `ExperimentRoute.baselineRoute()`，检索继续。
- 配置非法（percent 越界、expId 空/重复、variants 空、variants 超 max、kbId 冲突）由 `ExperimentValidator` 拒绝该条实验并在 `/list.rejected` 展示，其余实验照常加载。
- `ExperimentConfiguration` **不加** `@ConditionalOnProperty`，开关在运行期判断，Nacos 改 `enabled` 免重启。
- 环境变量（`RAG_RETRIEVAL_EXPERIMENT_*`）由 `ExperimentEnvironmentPostProcessor(order=HIGHEST_PRECEDENCE+38)` 映射，仅当变量存在才 `addFirst`。

## 8. 门禁实测证据（2026-11-23，gateway 18180 pid 15228 + 真实 Ollama bge-m3）

| 门禁 | 实测 |
|---|---|
| ① 流量染色 | 300 个不同 query 走 `/current` → variant 80 次（26.7%，配置 30%）；`kb-bob` 20/20 全 baseline（不在白名单） |
| ② 参数覆盖 | `[Experiment] 路由 kb=kb-alice exp=exp1 version=variant-A baseline=false percent=30 bucket=27 signature=42d09a5e92ee` + `[FusionStrategy] 生效策略=linear-weight 参数=linear-weight(k=30,vw=0.9,bw=0.1,norm=true)`；基线 query 仍 `rrf(k=60,vw=0.5,bw=0.5)` |
| ③ 缓存隔离 | variant key 9 段 `kb:retrieval:v1:kb-alice:811e732fecc4:ce69767048ae:5aa2a8c9a143cafb:8e9226f042f7:42d09a5e92ee`（miss→L1 命中）；同 query 基线 key 8 段 `…:93f231d626583c2f:8e9226f042f7`；`/stop` 后变 8 段 `…:5aa2a8c9a143cafb:8e9226f042f7`（miss→L1 命中）；恢复到 100% 后重命中 9 段 key（0ms） |
| ④ 互斥校验 | 发布 exp1+exp2 同 `kb-alice` → `WARN [Experiment] 实验 exp2 与实验 exp1 冲突（kb-alice 已归属 exp1），拒绝加载`；`/list.rejected=[{expId:exp2, reason:与实验 exp1 冲突…}]` |
| ⑤ 热生效/降级 | Nacos 依次下发 100% / 框架 `enabled=false` / `traffic-percent: 200`：`/current` 分别 variant→baseline→baseline，`rejected=[{exp1, 流量占比 200 越界（0-100）}]`，`/internal/retrieve` 均 200 且 hitCount=2，进程 pid 未变 |
| ⑥ 指标/审计/权限 | metrics `group={baseline/baseline:4, exp1/baseline:2, exp1/variant-A:3}`、`hit/miss` 同维度、`hitRate=0.5556`；审计 4 条（OVERRIDES_RESET/UPDATED/STOPPED）；bob 调 update/stop-all → `code=1003 检索实验管理需要平台管理员权限` |
| ⑦ 回归 | `mvn -B -o test` = FILES 144 / TESTS **807** / FAIL 0（772 + 35）；E2E `scripts/e2e-demo.ps1` 10/10（sessionId=213、docId=171/193、approvalId=84）；框架关闭时检索 key 8 段、无 `[Experiment]` 路由日志 |

## 9. 偏差与限制（重要）

1. **真实链路多为多空间可见集 → 不参与实验**：alice 的可见文档横跨 `kb-alice`、`kb-alice-c019c7`、历史空间等，`findDistinctKbIdsByDocIdIn` 返回多个 kbId，路由直接回落基线（`/api/chat` 首次实测 key 为 `multi-72ea2c6e`）。门禁②③因此用 `POST /internal/retrieve` 显式传单空间 `visibleDocIds`（doc 157/174）取证。**这是设计约束而非缺陷**：跨空间检索无法定义「属于哪个实验」。
2. **管理接口权限失败是 HTTP 200 + code=1003**（项目全局异常处理器约定），不是 HTTP 403。门禁判定以业务码为准（与 P20 检索缓存、P21 融合策略一致）。
3. **`/stop` 后路由为纯基线 `baseline/baseline`**（不是 `exp1/baseline`）：实验被 override 关闭后不再参与匹配，指标相应记到基线组。
4. **`ExperimentOverrides` 仅进程内**：`/update`、`/stop`、`/stop-all` 重启即失效；持久化必须改 Nacos（接口返回的 note 已提示）。`/reset-overrides` 供测试与应急恢复。
5. **预览与真实路由可能不一致**：`/current?kbId=...` 按显式 kbId 计算，真实检索按可见集推导 kbId；多空间场景下预览会显示 variant 而实际走基线。
6. 与 P20 相同，缓存只在含 rag-kb 的进程生效（gateway 单进程 OK；`rag.call-mode=remote` 时 rag-service 独立进程无缓存，实验路由仍生效）。

## 10. 踩坑记录

1. **record 组件名与静态工厂冲突**：`ExperimentRoute` 有 `boolean baseline` 组件，静态工厂 `baseline()` 与之签名冲突，编译报「记录中的存取方法无效」并连带 `ExperimentContext` 报 `||` 操作数类型错误；工厂改名 `baselineRoute()` 解决。
2. **Integer/Boolean 三元拆箱 NPE**：`update` 里 `Integer oldPercent = cond ? spec.effectivePercent() : overrides.percentOf(expId)` 会按 int 提升，`percentOf` 返回 null 时拆箱 NPE（`KbExperimentController.java:217`）；改 `Integer.valueOf(...)`。
3. **linear-weight 不能经 `RetrievalParams` 覆盖**：P8 的 `RetrievalParams.fusionStrategy` 只接受 `rrf|weighted`，实验组的 `linear-weight` 必须经 `applyToFusion(FusionParam)` 生效，否则日志仍显示 rrf。
4. **Nacos 读后写延迟约 1s**：连续发布（100%→off→invalid）时 `/list` 可能仍读到上一版；取证需 >3s 等待并回读 Nacos 内容确认。
5. **`rag-service` 原先没有 aop**：新增实验切面前必须补 `spring-boot-starter-aop` 依赖，否则 `@Aspect` 静默不生效（无报错）。
6. **实验切面必须是 @Bean 而非 @Component**（与 P18/P19/P20 同规则）：`@Aspect` 同时被组件扫描与 @Bean 装配会产生双代理，导致指标/开销翻倍。
7. **切面顺序错会导致缓存永不命中实验段**：缓存切面默认 LOWEST，实验切面必须 `HIGHEST_PRECEDENCE + 10`。
8. `@ConfigurationProperties` 列表热刷新依赖 `@RefreshScope`/绑定刷新：实测 Nacos 发布后 0 秒生效、pid 不变。

## 11. 禁用场景

- 需要按**用户**而非空间做实验：当前仅 `bucketBy=user` 支持（同空间内不同用户可落不同组），但缓存 key 仍含 visibleHash，实验组之间不会串数据；若要求「同用户跨空间一致」需另加一致性哈希。
- 多空间联合检索实验：不支持（见 §9.1）。
- 需要实验报表落库、长期留存：当前指标只在内存 Micrometer + 审计表，未做离线聚合。

## 12. 回滚

1. **软回滚（推荐，免重启）**：Nacos 下发 `rag.retrieval.experiment.enabled=false`（或 252 字节基线整体覆盖）→ 框架旁路，检索回到 P21 行为。
2. 单实验关闭：`POST /api/kb/experiment/stop?expId=exp1` → 该实验下所有 kb 切回基线。
3. 缓存清理：`POST /api/kb/retrieval-cache/invalidate-all`（平台管理员）清掉带 experimentSig 的旧 key。
4. 代码回滚：`git revert <P22 commit>` 回到 `677cab7`，无新增数据库表/迁移，无需清库。

## 13. 交付物对照

| 交付物 | 落点 |
|---|---|
| 流量染色与版本路由 | `RetrievalExperimentRouter.java`（253 行） |
| 实验定义/分组 | `model/ExperimentSpec.java`、`ExperimentGroup.java` |
| 配置与 EPP | `RetrievalExperimentProperties.java`、`config/ExperimentEnvironmentPostProcessor.java`（order=MIN+38） |
| 缓存 key experimentSig | `RetrievalCacheKeyGenerator`（3 参构造 + 仅非空追加） |
| 指标 | `ExperimentMetrics.java`（4 指标 + snapshot） |
| 管理接口 | `KbExperimentController.java`（list/current/update/stop/stop-all/reset-overrides） |
| 冲突校验 | `ExperimentValidator.java`（181 行，含指纹缓存） |
| 审计 | `ExperimentAuditSink` + `ExperimentAuditPublisher`（tool_name=kb-experiment） |
| 单测 | 35 例（rag-service 25 + rag-kb 3 + gateway 7） |
| 文档 | 本 ADR + nacos 指南 §26 + SESSION_STATE |
