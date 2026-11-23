# ADR-14：检索结果排序策略 SPI 扩展 + 多策略权重热配置 + 检索质量埋点

- 状态：已落地（P21）
- 日期：2026-11-23
- 分支：feature/distributed-agent（基线 46203e9 → 本次提交）
- 关联：P8 混合检索/RRF 融合、P20 检索多级缓存（strategySig 隔离）、P12 审计、P19 空间 RBAC

## 1. 背景与问题

P8 的融合只有一条硬编码路径：RRF（`score = Σ 1/(k+rank)`），策略名与 k 值虽在
`rag.retrieval.fusion.strategy` / `rag.retrieval.rrf-k` 可配，但**没有第二、第三条可选算法**，
也**无法按策略隔离缓存**：P20 的缓存 key 只含检索参数签名（paramSig），切换融合算法时
key 不变，会读到旧算法算出的分片顺序（缓存污染）。

P21 目标：

1. 融合算法 SPI 化 —— 新增策略不改 `HybridRetriever` 主流程，策略可插拔、可灰度、可降级；
2. 三种内置策略：`rrf`（基线保留）、`linear-weight`（归一化加权）、`raw`（原始分加权）；
3. 权重、RRF k、归一化开关 **Nacos 热刷新**（下一次检索即生效，无需重启）；
4. 缓存 key 追加 `strategySig`：切策略/改权重自动换 key，切回原参数可命中旧缓存；
5. 打分埋点：每分片原始分/融合分/排名 + Micrometer 指标，供检索质量分析；
6. 降级兜底：非法策略名、灰度禁用、策略抛异常 → 自动回基线 RRF，检索不中断。

## 2. 设计总览

```
RagSubAgent
  └─ HybridRetriever#retrieve(query, visibleDocIds)        ← 主流程仅 1 处改动（融合段）
       ├─ 召回：VectorRetriever / Bm25Retriever             ← 未改
       ├─ 可见性过滤：PermissionFilter（融合之前）            ← 未改，顺序不变（门禁⑤）
       ├─ 融合：pickFusionStrategy(P8 基线) → 有工厂则 FusionStrategyFactory#fuse
       │     ├─ RetrievalFusionSettings  ← 每请求读 Environment（Nacos 优先）
       │     ├─ RrfFusionStrategy / LinearWeightFusionStrategy / RawScoreFusionStrategy（SPI 实现）
       │     ├─ FusionMetrics            ← 4 个 Micrometer 指标 + 逐分片日志
       │     └─ 异常/未知/禁用 → 基线 RRF + degraded=true
       ├─ 内容去重 / BGE-M3 重排 / 截断                      ← 未改
       └─ RetrievalCacheDecorator（P20）→ key 追加 strategySig
```

包路径：`backend/rag-service/src/main/java/com/rag/rag/retrieve/strategy/`
（与 P20 的 `com.rag.kb.retrieval.cache`、P6/P7 的 EnvironmentPostProcessor 互不混杂）。

**为什么不用 `@ConfigurationProperties` 承载策略名**：yml 里 `rag.retrieval.fusion.strategy`
已是标量（P8 既有键），若再加 `rag.retrieval.fusion.strategy.name` 会与标量键冲突（同一前缀
既要做标量绑定又要有子键），Spring 绑定时会报错或静默丢值。故：

- 策略名/权重/RRF k/归一化开关的**运行时真源由 `RetrievalFusionSettings` 每次现读 `Environment`**（Nacos 优先、yml 兜底）；
- `RetrievalFusionProperties` 只承载 "给 actuator/env 回显 + yml 默认值" 的扁平字段（`name`、`rrfK` …），不参与决策。

## 3. SPI 契约与三种策略

`strategy/RetrievalFusionStrategy.java`：

```java
String name();                                                   // 规范名（rrf / linear-weight / raw）
List<FusedChunk> fusion(List<VectorChunk> vectorChunks,
                        List<Bm25Chunk> bm25Chunks,
                        FusionParam param);                      // 返回已排序分片
```

配套 record：`VectorChunk(docId, chunkIndex, score)`、`Bm25Chunk(同构)`、
`FusedChunk(docId, chunkIndex, fusedScore, vectorScore, bm25Score, source)`、
`FusionParam(name, rrfK, vectorWeight, bm25Weight, normalize, enabledStrategies)`（`signature()` = sha256-12）。

| 策略 | 规范名 | 公式 | 归一化 |
|---|---|---|---|
| RRF | `rrf` | `Σ 1/(k + rank)`，两路各按自己排名累加，rank 从 1 起 | 不需要 |
| 线性加权 | `linear-weight` | `vw * vPart + bw * bPart`；`normalize=true` 时 `vPart/bPart` 为**单路召回集内 min-max**（max==min → 1.0）；某一路缺席时该路贡献 0 | 可开关 |
| 原始分 | `raw` | `vw * rawVector + bw * rawBm25`，不做 RRF、不归一 | 否 |

排序统一用 `FusionOrder.DESC`（融合分降序 + id 升序稳定排序），分片正文始终取自
`pool`（策略只接触 id 与分数，**不参与正文/权限**）；策略返回池外分片会被丢弃并告警。

## 4. 参数解析与优先级

`RetrievalFusionSettings`（每请求 `current()` 现读 Environment）：

| 参数 | 主键（Nacos 推荐） | 兼容键 | 默认 |
|---|---|---|---|
| 策略名 | `rag.retrieval.fusion.strategy.name` | `rag.retrieval.fusion.name`、`rag.retrieval.fusion.strategy` | `rrf` |
| RRF k | `rag.retrieval.fusion.rrf-k` | `rag.retrieval.rrf-k` | 60 |
| 向量权重 | `rag.retrieval.fusion.vector-weight` | `rag.retrieval.fusion.alpha` | 0.5 |
| BM25 权重 | `rag.retrieval.fusion.bm25-weight` | `rag.retrieval.fusion.beta` | 0.5 |
| 归一化 | `rag.retrieval.fusion.normalize` | — | true |
| 灰度启用列表 | `rag.retrieval.fusion.enabled-strategies`（逗号分隔字符串） | — | 空=全启用 |

别名归一（`RetrievalFusionSettings.aliases()`）：`reciprocal-rank` / `reciprocal-rank-fusion` → `rrf`；
`weighted` / `linear` / `linearweight` → `linear-weight`；`raw-score` / `rawscore` → `raw`。
非法数字回退默认并告警；`rrfK` clamp 1–1000，权重 clamp 0–10。

**YAML 注意**：`enabled-strategies` 必须下发**字符串**（`enabled-strategies: rrf` 或 `"rrf,raw"`）；
若写成 YAML 列表，Spring 会拍平成 `enabled-strategies[0]`，`Environment#getProperty` 读不到原键。

## 5. 缓存隔离（strategySig）

`RetrievalCacheKeyGenerator`（P20）key 结构由 7 段扩为 8 段：

```
kb:retrieval:v1:{scope}:{paramSig}:{strategySig}:{queryHash}:{visibleHash}
```

- `strategySig` 来自 `FusionSignatureProvider#strategySignature()`（由 `RetrievalFusionStrategyFactory` 实现）；
- 签名 = sha256-12 of `f1|name|rrfK|vw|bw|normalize|enabled`；**策略名、k、权重、归一化、灰度列表任一变化都会变 key**；
- `base`（12 字符占位）用于无 provider 的进程（如 rag-service 独立进程未装配 SPI），保证既有断言与旧缓存行为不变；
- 实测：rrf `49514a3244fa` → raw `01429d0804bb` → 参数变体 `e0ac9cb37f1a` → 灰度降级 `7523a53bef26` → 复位回 `49514a3244fa` 命中旧缓存。

## 6. 灰度与降级

`RetrievalFusionStrategyFactory#fuse` 的判定顺序：

1. `registry.get(requested)` 为空 → WARN「策略 X 不存在（可用=[...]），自动降级基线 RRF」；
2. `param.enabled(strategy.name())` 为 false → WARN「已被灰度禁用（enabled-strategies=[...]），降级基线 RRF」；
3. `strategy.fusion(...)` 抛 `Throwable` → WARN「执行异常，自动降级基线 RRF」；
4. 以上任一情况：`degraded=true`，仍返回基线结果，**检索不中断**，指标打 `degraded="true"` 标签；
5. 生效策略名对外为 `rrf(降级:xxx)`，与正常 `rrf` 区分，便于日志/监控判别。

## 7. 埋点与可观测

指标（`FusionMetrics`，复用 P20 的 Micrometer，不新增依赖）：

| 指标 | 类型 | 标签 |
|---|---|---|
| `kb.retrieval.fusion.strategy.used` | Counter | `strategy`、`degraded` |
| `kb.retrieval.fusion.cost` | Timer | `strategy` |
| `kb.retrieval.fusion.score.vector` | DistributionSummary | — |
| `kb.retrieval.fusion.score.bm25` | DistributionSummary | — |

逐分片日志（最多 60 行，超出打省略行）：

```
[FusionStrategy] 策略=rrf 排名=1 分片=157:0 向量=0.7560 bm25=3.8886 融合=1.3825 源=both
```

聚合日志：

```
[FusionStrategy] 生效策略=linear-weight 参数=linear-weight(k=30,vw=0.8,bw=0.2,norm=false,enabled=[]) 向量20片 BM2511片 融合29片 耗时2ms degraded=false signature=e0ac9cb37f1a
```

**指标怎么读**：项目未默认暴露 `/actuator/metrics`（Spring Boot 默认仅 `health`），
故 `GET /api/kb/fusion-strategy/current` 的 `metrics` 字段直接给出快照
（`strategyUsed`/`strategyDegraded`/`cost`/`scoreVector`/`scoreBm25`）；
接 Prometheus 时按需在 yml 打开 `management.endpoints.web.exposure.include: health,metrics`。
降级路径的 `fusedOut` 为 null，会由基线结果回填原始分样本（否则 `score.*` 分布会缺样本）。

## 8. 管理接口与权限

`backend/gateway-service/src/main/java/com/rag/gateway/kb/KbFusionStrategyController.java`：

| 方法/路径 | 权限 | 说明 |
|---|---|---|
| `GET /api/kb/fusion-strategy/list` | 任意登录用户（READER 可读） | 可用策略 / 灰度启用列表 / 别名表 / 当前参数 |
| `GET /api/kb/fusion-strategy/current` | 任意登录用户 | 当前策略 + 全部参数 + 签名 + 指标快照 |
| `POST /api/kb/fusion-strategy/switch?name=&reason=` | `KbRbacService#isPlatformAdmin` | 只做**校验 + 审计 + 返回应下发的 Nacos 键值**（`applied=false`） |

为什么 switch 不直接改配置：P21 硬约束要求配置真源是 Nacos，接口直接改内存/库会与
Nacos 下一次推送互相覆盖（配置漂移）。接口返回 `nacosKey=rag.retrieval.fusion.strategy.name`
与 `nacosValue=<规范名>`，由运维/控制台下发。
`rag.retrieval.fusion.enabled=false` 时写接口 503、读接口返回 `spiEnabled=false`。

## 9. 审计

- 接口：`backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/audit/FusionStrategyAuditPublisher.java`
  实现 rag-service 侧 `FusionAuditSink`，复用 P12 `ToolAuditService`（异步、脱敏、失败只 warn）；
- `tool_name=kb-fusion-strategy`，`userId=nacos`（配置变更来源），`traceId=fusion-<millis>`；
- 事件：`STRATEGY_CHANGED`（策略名变）/ `PARAMS_CHANGED`（仅参数变）/ `SWITCH_REQUESTED`（管理员申请）；
- 监听器：`RetrievalFusionChangeListener` 监听 `EnvironmentChangeEvent` 与 `RefreshScopeRefreshedEvent`，
  signature 变化才发事件（同一配置重复推送不刷审计）；
- 查询：`GET /internal/tool-audit/list?toolName=kb-fusion-strategy`（需 `X-Internal-Token` + 登录态）。

## 10. 门禁实测证据（2026-11-23，gateway 单进程 18180 + 真实 Ollama bge-m3）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 多策略切换 | ✅ | Nacos `name=raw` → `生效策略=raw … signature=01429d0804bb`；`name=no-such-strategy` → WARN「不存在（可用=[rrf, linear-weight, raw]），自动降级基线 RRF」+ `生效策略=rrf(降级:no-such-strategy) degraded=true` |
| ② 参数热生效 | ✅ | `name=linear-weight rrf-k=30 vector-weight=0.8 bm25-weight=0.2 normalize=false` → `参数=linear-weight(k=30,vw=0.8,bw=0.2,norm=false)`；分片验算 `排名=1 向量=0.7560 bm25=3.8886 融合=1.3825`（=0.8×0.756+0.2×3.8886）、`排名=2 融合=0.6403`（=0.2×3.2017） |
| ③ 缓存隔离 | ✅ | 同 query：rrf key `…:49514a3244fa:…` 首查 14064ms 回源写缓存 → 二查 L2 57ms → 三查 L1 10ms；切 raw 变 `01429d0804bb` 且 `未命中已回源`；切回 rrf 复原 252 字节后 `L2 命中 …:49514a3244fa:… 22ms` |
| ④ 打分与埋点 | ✅ | 29 行逐分片日志（排名/分片/向量/bm25/融合/源）；`/current.metrics` = `strategyUsed{rrf:1}, strategyDegraded{rrf:1}, cost{rrf:{count:2,maxMs:6.071}}, scoreVector{count:42,mean:0.5525,max:0.58}, scoreBm25{count:42,mean:0.07,max:1.48}` |
| ⑤ 权限顺序 | ✅ | alice 融合池 `向量20片 BM2511片 融合29片` 含 `157:0`；bob 同问句 `向量6片 BM254片 融合6片`，分片仅 183/186/185/167/181/188（无 157），cache key visibleHash 不同（`e41c48127340` vs `a25b01934fac`）→ 可见过滤仍在融合前 |
| ⑥ 灰度与降级 | ✅ | `name=linear-weight enabled-strategies=rrf` → WARN「已被灰度禁用（enabled-strategies=[rrf]），降级基线 RRF」+ `degraded=true`；未知策略/异常降级见①，检索均正常返回 |
| ⑦ 回归与单测 | ✅ | `mvn -B -o test` = FILES 135 / **TESTS 772** / FAIL 0 / ERR 0（728 基线 + 44 新增）；E2E `scripts/e2e-demo.ps1` **10/10 PASS**（sessionId=208、docId=171、approvalId=83）；缓存关闭（`ai.kb.retrieval.cache.enabled=false`，Nacos 热生效）后同问句连查两次均打印 `[FusionStrategy] 生效策略` 且无任何 `[RetrievalCache]` 行 → 策略独立可用 |

## 11. 踩坑与局限

1. **yml 不能写 `rag.retrieval.fusion.strategy.name`**：`fusion.strategy` 已是标量（P8），
   与子键冲突；网关 yml 只写扁平 `rag.retrieval.fusion.name`，门禁①的 `strategy.name` 只经 Nacos 下发。
2. **Nacos 推送必须整块重发**：Nacos 删除键不会回落到本地默认值（P19 教训），复位要重发 252 字节基线；
   连续下发需 sleep ~1s 并回读校验。
3. **`enabled-strategies` 不要写成 YAML 列表**（见 §4），否则热刷新读不到。
4. **Bean 命名冲突**：P8 已有 `@Component` 的 `RrfFusionStrategy`/`WeightedFusionStrategy`（`com.rag.rag.retrieve`），
   P21 的 SPI 实现用 `@Bean` 名 `rrfFusionSpi`/`linearWeightFusionSpi`/`rawScoreFusionSpi` 规避覆盖。
5. **`FusionOutcome` 是顶层 record**（不是工厂内部类），首版写成内部类导致 `HybridRetriever` 编译失败。
6. **指标端点默认不可见**：`/actuator/metrics/*` 未暴露时请求会落到全局 `ApiResponse(9999)`，别误判成指标缺失。
7. **`strategySig` 改变 key 段数**：P20 的 key 是 7 段，P21 起 8 段，旧缓存（7 段）不会被读到——属于预期隔离，
   `/invalidate-all` 可清理残留。
8. **局限**：SPI 只在 classpath 含 rag-service 的进程生效；`rag.call-mode=remote` 时 rag-service 独立进程
   也会装配 SPI（同模块），但若未含 rag-kb 则无缓存隔离（仍可切策略）。
9. **`raw` 策略分数不可跨 query 比较**：BM25 原始分随语料长度变化，适合做 A/B，不适合直接当阈值。

## 12. 回滚

1. 软回滚（免重启）：Nacos 下发 `rag.retrieval.fusion.strategy.name=rrf`（或 `rag.retrieval.fusion.name=rrf`），
   下一次检索即走基线 RRF；再清一次 `/api/kb/retrieval-cache/invalidate-all` 消除策略签名缓存；
2. 彻底关闭 SPI：`rag.retrieval.fusion.enabled=false`（需重启，条件装配），检索回 P8 单一路径；
3. 代码回滚：`git revert <本次提交>` 回到 P20 基线 `46203e9`（无新增表、无数据变更）；
4. 配置复位：重发 Nacos 252 字节基线（`logs/p21/nacos-base.yaml` 同内容），或 `python logs/p21_nacos.py reset`（临时脚本，不随仓库提交）。

## 13. 交付物清单与存量改动

新增（rag-service，`com.rag.rag.retrieve.strategy`）：`VectorChunk`、`Bm25Chunk`、`FusedChunk`、`FusionParam`、
`RetrievalFusionStrategy`、`RrfFusionStrategy`、`LinearWeightFusionStrategy`、`RawScoreFusionStrategy`、
`FusionOrder`、`FusionOutcome`、`FusionSignatureProvider`、`RetrievalFusionSettings`、`FusionMetrics`、
`FusionAuditSink`、`RetrievalFusionStrategyFactory`、`RetrievalFusionChangeListener`、
`config/RetrievalFusionProperties`、`config/RetrievalFusionEnvironmentPostProcessor`、
`config/RetrievalFusionConfiguration`、`config/EnableFusionStrategy`。

新增（rag-kb）：`com.rag.kb.retrieval.cache.audit.FusionStrategyAuditPublisher`。

新增（gateway）：`com.rag.gateway.kb.KbFusionStrategyController`。

单测 44 例：`RrfFusionStrategyTest`(2)、`LinearWeightFusionStrategyTest`(4)、`RawScoreFusionStrategyTest`(2)、
`RetrievalFusionStrategyFactoryTest`(10)、`RetrievalFusionSettingsTest`(8)、`RetrievalFusionChangeListenerTest`(3)、
`FusionMetricsTest`(3)、`RetrievalCacheKeyGeneratorStrategySigTest`(3)、`KbFusionStrategyControllerTest`(9)。

存量改动（4 个文件，均为最小增量）：

- `backend/rag-service/.../retrieve/HybridRetriever.java`：新增 `fusionFactory` setter 注入 + 融合段条件委派（构造器签名未动）；
- `backend/rag-kb/.../retrieval/cache/RetrievalCacheKeyGenerator.java`：key 加 `strategySig` + `FusionSignatureProvider` 构造器；
- `backend/rag-service/src/main/resources/META-INF/spring.factories`：追加 `EnvironmentPostProcessor` 键；
- `backend/gateway-service/src/main/resources/application.yml`：追加 `rag.retrieval.fusion.*` 8 键与说明。
