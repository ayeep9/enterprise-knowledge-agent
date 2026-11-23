# ADR-16：检索质量评估（异步采样 + 人工标注工单 + 三维打分 + A/B 报表）

- 状态：已采纳（P23，2026-11-23）
- 关联：P20 检索缓存、P21 融合策略 SPI、P22 检索 A/B 实验、P19 空间 RBAC、P12 工具审计、P13 会话
- 代码入口：`backend/rag-kb/src/main/java/com/rag/kb/evaluation/`（采样/服务/审计）、`backend/rag-kb/src/main/java/com/rag/kb/metric/EvaluationMetrics.java`、`backend/gateway-service/src/main/java/com/rag/gateway/kb/KbEvaluationController.java`（管理接口）、`backend/gateway-service/src/main/resources/db/migration/V11__retrieval_evaluation.sql`（四表）

## 1. 背景与目标

P21 让融合策略可切换、P22 让实验可按空间染色，但「策略/实验到底好不好」缺少**可复核的数据闭环**：线上日志只有命中/耗时，没有人工对召回完整性与答案有用性的判断，也无法把 A/B 实验组与基线拉到同一张报表上对比。

P23 目标（不改检索、实验、缓存主链路）：

1. 检索完成后**异步采样**：落库 query、原始召回分片（vector/bm25 分路）、融合结果、策略签名、实验签名、缓存命中状态、traceId、耗时、命中数，可离线复现当时配置；
2. 采样规则可灰度：按空间、实验、比例、单空间上限、去重窗口、队列容量，全部 Nacos 热生效；
3. 人工标注：评估任务 → 工单分配 → 多人打分（召回完整性/结果精准度/答案有用性，1–5 分）+ 备注 + 坏样本标记（HALLUCINATION / IRRELEVANT / MISSING_DOC）；
4. 报表聚合：按 expId + version 分组输出均分、坏样本率、平均/P95 耗时、缓存命中率，直接用于 A/B 结论；
5. 权限复用 P19 RBAC：平台 ADMIN 建任务/导出，空间 OWNER/ADMIN 派单与看样本，READER 不可标注；
6. 降级优先：队列满、DB 写失败只丢样本，绝不影响在线检索；一键关闭即回 P22 行为；
7. 审计复用 `agent_tool_audit`（tool_name=kb-evaluation），指标复用 Micrometer。

## 2. 架构与切面顺序

```
HTTP -> HybridRetriever.retrieve(query, visibleDocIds)
          ^
          |  ExperimentAspect（P22，order = HIGHEST_PRECEDENCE + 10，最外层）
          |  RetrievalSampleAspect（P23，order = LOWEST_PRECEDENCE - 10）
          |    proceed -> 读 CacheAccessSignal -> sampler.maybeSample(...)
          |  RetrievalCacheAspect（P20，order = LOWEST_PRECEDENCE，最内层）
          v
       HybridRetriever 内部
```

- 采样切面**必须在缓存切面外层**，否则缓存命中时根本不进入检索方法，样本只能采到 MISS，报表「缓存命中率」恒 0。P23 自查发现该缺陷并修复：`RetrievalSampleAspect.getOrder()` 由 `HIGHEST_PRECEDENCE + 20` 改为 `LOWEST_PRECEDENCE - 10`，同时给 `RetrievalCacheAspect` 显式声明 `Ordered.LOWEST_PRECEDENCE`（仅声明，业务逻辑未改）。
- 缓存命中/未命中通过 `CacheAccessSignal`（ThreadLocal）传递：`RetrievalCacheDecorator` 在 L1 命中、L2 命中、回源、各类跳过分支打标（HIT_L1/HIT_L2/MISS/BYPASS），采样切面 `getAndClear()` 后随样本落库。ThreadLocal 在切面入口 clear，避免线程池串味。
- 采样全程 `try/catch` 吞异常：采样失败只 WARN，检索结果原样返回。

## 3. 数据模型（Flyway V11，四表）

> 口令写「Flyway V8」，但仓库迁移已到 V10（V8=kb_import_task、V9=kb_doc_snapshot_recycle、V10=kb_space_member_rbac），P23 实际落 `V11__retrieval_evaluation.sql`。

| 表 | 关键列 | 索引/约束 |
|---|---|---|
| `rag_retrieval_sample` | `sample_id` PK、`task_id`、`kb_id`、`exp_id`、`version`、`query_text`、`strategy_sig`、`experiment_sig`、`cache_status`、`trace_id`、`latency_ms`、`hit_count`、`recall_json` LONGTEXT、`fused_json` LONGTEXT、`created_at` | idx_sample_kb_time(kb_id,created_at)、idx_sample_task(task_id)、idx_sample_exp(exp_id,version) |
| `rag_evaluation_task` | `task_id` PK、`task_name`、`kb_id`、`exp_id`、`status`(ACTIVE/STOPPED)、`sample_limit`、`note`、`created_by`、`created_at`、`updated_at` | idx_eval_task_kb(kb_id,status) |
| `rag_annotation_ticket` | `ticket_id` PK、`task_id`、`sample_id`、`assignee`、`assigner`、`status`(PENDING/SUBMITTED)、时间戳 | UNIQUE uk_ticket_sample_assignee(sample_id,assignee)、idx_ticket_task、idx_ticket_assignee |
| `rag_annotation_score` | `score_id` PK、`ticket_id`、`sample_id`、`annotator`、`recall_score`、`precision_score`、`usefulness_score`、`remark`、`bad_sample`、`bad_type`、`created_at` | UNIQUE uk_score_sample_annotator(sample_id,annotator) |

- 实体：`RetrievalSampleEntity`/`EvaluationTaskEntity`/`AnnotationTicketEntity`/`AnnotationScoreEntity`（`com.rag.kb.entity`，已在 GatewayApplication `@EntityScan` 覆盖范围）。
- 仓库：`RetrievalSampleRepository`/`EvaluationTaskRepository`/`AnnotationTicketRepository`/`AnnotationScoreRepository`（`com.rag.kb.repository`，已在 `@EnableJpaRepositories` 覆盖范围）。
- `rag_retrieval_sample.task_id` 可空：先采样、后建任务，建任务时把该空间最近 N 条未绑定样本 `bindTask` 回填（`update ... where sample_id in :ids and task_id is null`）。
- 表结构同步进 `init/mysql/init.sql`，便于全新环境一次建库。

## 4. 采样链路与降级

```
HybridRetriever 返回
  -> RetrievalSampleAspect（耗时、CacheAccessSignal）
  -> RetrievalSampleSampler.maybeSample(query, visibleDocIds, chunks, latencyMs, cacheStatus)
       enabled? sampleRate 命中? chunks/query 非空?
       singleKbId(visibleDocIds)         // 必须恰好一个非空 kbId，否则跳过（多空间/无空间）
       ExperimentContext.current()       // expId/version/experimentSig，无实验记 baseline
       SampleDeduper.accept(kb|normalizedQuery|expId|version, now, windowMs)
       FusionSignatureProvider.strategySignature()
       traceId = MDC[traceId] 或 eval-<millis>-<seq>-<uuid8>
       SamplePayloadBuilder.build(...)   // recallJson 分 vector/bm25，fusedJson topN 含正文截断
  -> SampleQueueDispatcher（单线程 retrieval-eval-writer-N + ArrayBlockingQueue）
       submit 时实时读 effectiveQueueSize() 做软上限（热生效），超限 reject + dropped++ + WARN
  -> SamplePersister.write(...)
       二次判 enabled -> 单空间上限 countByKbId >= max-samples-per-kb 则丢弃
       save -> metrics.onSampled -> 日志 [Evaluation] 样本入库 ...
```

- **队列容量热生效**：早期实现把容量固化在 `ArrayBlockingQueue(queueSize)` 构造参数里，Nacos 改 `queue-size` 不生效（实测 queueDepth=19 > queueSize=1）。现改为后备容量 `MAX_QUEUE_CAPACITY=100000`，每次 `submit` 由 `IntSupplier liveLimit` 读当前配置做软上限，超限统一走 `reject()`（计数 + WARN），不再依赖 `RejectedExecutionException` 的默认策略。
- 去重：`SampleDeduper` 用 `ConcurrentHashMap` + `compute` 原子判定，窗口内同 key 只采一条；`window<=0` 表示不去重；GUARD_SIZE=10000 防无界。
- 正文截断：`fused_json` 内单分片正文最多 2000 字符，`query_text` 最多 1000 字符（表列同为 1000）。
- 关闭即回 P22：`enabled=false` 时切面仍存在但采样器直接返回，无样本、无日志、无指标变化。

## 5. 标注工单与打分聚合

- 建任务（平台 ADMIN）：绑定该空间 `sample_limit` 条未绑定样本（`sampleLimit` 上限 5000），状态 ACTIVE。
- 派单（空间 ADMIN+）：`sampleIds[]` + `assignee`；受派人需该空间 **EDITOR 及以上**；`(sample_id, assignee)` 唯一，重复派单幂等复用既有工单；不属于该任务的样本进 `skipped`。
- 打分：三个维度各 1–5（null/越界 → `EVAL_SCORE_INVALID(2018)`）；必须存在派给自己的工单，平台 ADMIN 可直接打分；`bad_sample=true` 且未给 `bad_type` 默认 IRRELEVANT，非白名单报错；`(sample_id, annotator)` 唯一 → 重复提交为 upsert，工单转 SUBMITTED。
- 均值：`sampleAvg` 由该样本全部打分的算术平均（召回/精准/有用性三维分别求），`annotators` 为人数；报表组内再对样本均分求均值。

## 6. 报表与导出

- `GET /api/kb/evaluation/report`：`taskId` 优先，否则 `kbId`（可选 `expId`）；按 `expId|version` 分组输出 `samples`、`annotatedSamples`、`annotationCount`、`avgRecall/avgPrecision/avgUsefulness`、`badSampleCount/badSampleRate`、`avgLatencyMs`、`p95LatencyMs`、`cacheHitRate`（HIT_L1/HIT_L2 计命中），groups 按 version 排序。
- `GET /api/kb/evaluation/export?taskId=`：平台 ADMIN；CSV 含 `sampleId,kbId,expId,version,query,strategySig,experimentSig,cacheStatus,traceId,latencyMs,hitCount,recallJson,fusedJson`，带 UTF-8 BOM、引号/逗号/分号转义、`\r\n` 归空，行数受 `export-max-rows` 限制。
- 报表/导出只读样本表，不做实时检索，因此可离线复现；样本内已保存策略签名、实验签名、缓存状态，配合当次 Nacos 配置即可还原检索条件。

## 7. 权限模型

| 操作 | 平台 ADMIN | 空间 OWNER | 空间 ADMIN | 空间 EDITOR | 空间 READER | 非成员 |
|---|---|---|---|---|---|---|
| 建任务 / 导出 | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| 任务列表 | 全量 | 本空间 | 本空间 | — | — | 空 |
| 看样本 / 报表 | ✅ | ✅ | ✅ | ✅ | ✅ | 1003 |
| 派单 | ✅ | ✅ | ✅ | ❌ | ❌ | 1003 |
| 打分 | ✅（可无工单） | ✅ | ✅ | ✅ | ❌ | 1003 |

- 复用 `KbRbacService.require(...)`；越权抛 `KbAccessDeniedException`。全局 `KbImportExceptionHandler`（`@Order(HIGHEST_PRECEDENCE)`）会把它翻成 **HTTP 403**，与项目「HTTP 200 + code=1003」惯例不一致，故在 `KbEvaluationController` 内加控制器级 `@ExceptionHandler(KbAccessDeniedException.class)` 返回 `ResponseEntity.ok(ApiResponse.fail(1003, msg))`（控制器本地 handler 优先于全局 advice，只影响评估端点）。

## 8. 配置项（11 键，全部热刷新）

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.retrieval.evaluation.enabled` | false | 采样总开关（关=回 P22） |
| `rag.retrieval.evaluation.sample-rate` | 0.1 | 0–1 采样比例 |
| `rag.retrieval.evaluation.max-samples-per-kb` | 2000 | 单空间样本上限（写入前 count 判定） |
| `rag.retrieval.evaluation.queue-size` | 512 | 异步队列软上限（热生效） |
| `rag.retrieval.evaluation.dedup-window-seconds` | 60 | 同 key 去重窗口，0=不去重 |
| `rag.retrieval.evaluation.sample-top-chunks` | 5 | 融合结果落库条数 |
| `rag.retrieval.evaluation.max-page-size` | 50 | 样本分页上限 |
| `rag.retrieval.evaluation.export-max-rows` | 5000 | 报表/导出最大行数 |
| `rag.retrieval.evaluation.annotation-enabled` | true | 派单/打分开关 |
| `rag.retrieval.evaluation.audit-enabled` | true | 评估审计开关 |
| `rag.retrieval.evaluation.metrics-enabled` | true | Micrometer 指标开关 |

- 迁移前缀 `RAG_RETRIEVAL_EVALUATION_*`（`EvaluationEnvironmentPostProcessor`，order=`HIGHEST_PRECEDENCE + 40`，addFirst 仅在环境变量存在时；默认值 addLast，不压 Nacos）。
- 指标：`kb.retrieval.evaluation.sampled{kbId,expId,version}`、`.annotation.score{dimension,score}`、`.bad_sample{badType}`、`.queue.delay`（Timer）、`.queue.drop`、`.write.failed`、`.dedup`。

## 9. 门禁实测证据（2026-11-23，gateway 18180 pid 9368 + 真实 Ollama bge-m3）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 异步采样不阻塞 | ✅ | 顺序对比 OFF p50=135ms / ON p50=147ms（典型 +12ms）；`LOCK TABLES rag_retrieval_sample WRITE; SELECT SLEEP(25)` 卡住写线程 + queue-size=1 → 20 并发检索全部 200、p50=1648ms、`submitted=2 written=0 dropped=18`，日志 `[Evaluation] 采样队列已满，丢弃样本（不阻塞检索） dropped=18` |
| ② 样本元信息完整 | ✅ | sample_id=1：kb_id=kb-alice、exp_id/version、query_text、strategy_sig=49514a3244fa、experiment_sig、cache_status=MISS、latency_ms=13414、hit_count=4、trace_id、recall_json 301B、fused_json 4096B（含正文）；切面顺序修复后补证 sample_id=121 cache_status=HIT_L1 latency=2ms |
| ③ 工单+多人打分 | ✅ | taskId=1 boundSamples=50 → 派单 bob assigned=2 → bob 4/5/3 → alice 2/3/4+bad → `sampleAvg={recall:3.0,precision:4.0,usefulness:3.5}, annotators=2` |
| ④ A/B 分组报表 | ✅ | report?kbId=kb-alice → totalSamples=118 groupCount=2：baseline n=110 avgR/P/U=3.00/4.00/3.50 badRate=0.009 avgMs=2015 p95=5112；exp-p23/variant-A n=8 avgMs=136 p95=262 |
| ⑤ 权限隔离 | ✅ | bob(READER) submit/assign → 200 code=1003「需要 EDITOR/ADMIN」；跨空间 samples → 1003「无成员身份」；alice(平台 ADMIN) export → 229607 字节 CSV/51 行含 BOM |
| ⑥ 热开关+降级 | ✅ | enabled=false 热生效（status 立即 false，3 次检索正常、样本 121→121 不变、无 [Evaluation] 日志），恢复即续采；queue-size/dedup-window/sample-rate 均免重启；DB 卡住只丢样本 |
| ⑦ 回归稳定 | ✅ | `mvn -B -o test`：FILES 153 / TESTS 867 / FAIL 0 / ERR 0（807 基线 + 60 新增）；`scripts/e2e-demo.ps1` PASS=10 FAIL=0；关闭采样后缓存 key 回 8 段、无实验日志 |

## 10. 偏差与限制

1. **迁移版本**：口令写 V8，实际 V11（V8–V10 已被占用）。
2. **E2E/agent 路径不产生样本**：采样要求可见集恰好一个非空 kbId；agent/chat 对平台 ADMIN 传入空可见集（全库可见）→ 无法定空间 → 按设计跳过。门禁①④用 `POST /internal/retrieve` 显式传 kb-alice 文档取证。
3. **A/B 分组依赖样本自带 exp_id/version**：只有走实验路由的检索才带 variant 标签；实验关闭后新样本全为 baseline。
4. **报表 P95** 为组内样本耗时的线性插值近似（样本量小时参考意义有限）。
5. **打分人必须是空间 EDITOR+**：纯外部标注团队需先加入空间并授 EDITOR，没有独立「标注员」角色。
6. **样本正文有截断**（单分片 2000 字符、query 1000），超长文档无法 100% 离线还原原文，但足以复核排序与相关性。
7. **任务绑定样本是「建任务时刻最近 N 条未绑定」**，不是时间区间；需要精确区间时应先停采样再造任务。

## 11. 踩坑记录

1. **切面顺序致缓存命中不可见**（最严重）：采样切面原本比缓存切面更内层 → 命中时不被调用，报表 cacheHitRate 恒 0。改为 `LOWEST_PRECEDENCE - 10` 并给缓存切面显式 `LOWEST_PRECEDENCE` 后，HIT_L1 样本才出现。
2. **队列容量热失效**：容量固化在构造参数，Nacos 改 queue-size 无效；改为 `IntSupplier` 实时软上限。
3. **拒绝策略双计**：最初在 `RejectedExecutionHandler` 里 `dropped++` 且不抛异常 → `submit` 恒 true、队列满也不计丢弃；改为 handler 抛 `RejectedExecutionException`，`submit` 统一 catch 计数。
4. **越权返回 403**：`KbImportExceptionHandler` 抢先处理 `KbAccessDeniedException`；需控制器级 handler 才能回到 200+1003。
5. **YAML 重复顶层键被静默丢弃**：Nacos 片段必须同时带 `evaluation` 与 `experiment` 两块，否则后发的一块会覆盖另一块。
6. **登录触发 Sentinel 限流**：连续登录返回 data=null，脚本必须缓存 token（`logs/p23-token-*.txt`）。
7. **`docker exec` 连 MySQL**：需 `sh -c 'mysql -uroot -p$MYSQL_ROOT_PASSWORD rag_agent'`，库名 `rag_agent`；控制台 GBK 会把中文显示成 `?`，DB 内仍是 UTF-8。
8. **实验/采样都要求单一 kbId**：`documents.kb_id` 为 NULL 的存量文档（158/165/168/171/193）会让 visibleDocIds 变成「多空间」而静默回落基线。
9. **`RetrievalCacheAspect` 原先未实现 Ordered**：默认最低优先级虽然是期望行为，但显式声明后采样层级的相对关系才稳定。

## 12. 禁用场景

- 对延迟极敏感且无评估需求的在线集群：`enabled=false`（零采样开销）。
- 单空间样本量已到上限：先清理历史样本或调大 `max-samples-per-kb`，否则新样本被静默丢弃。
- 多空间联合检索为主的服务：采样命中率天然很低（只会采单空间请求），报表代表性不足。

## 13. 回滚

1. 软回滚（免重启）：Nacos 下发 `rag.retrieval.evaluation.enabled=false` → 停止采样与派单/打分接口（接口返回 503 code=9999），存量样本与工单只读可查。
2. 任务级：`POST /api/kb/evaluation/task/stop` 停用任务，不再分配新工单。
3. 代码回滚：`git revert <commit>` 回 P22 基线 `2eea881`；四表为独立新表，不影响业务表。
4. 数据清理：`TRUNCATE rag_annotation_score, rag_annotation_ticket, rag_retrieval_sample, rag_evaluation_task`。

## 14. 交付物对照

| 交付物 | 落点 |
|---|---|
| 异步采样装饰器/切面 | `evaluation/sample/RetrievalSampleSampler.java`、`RetrievalSampleAspect.java`、`SampleQueueDispatcher.java`、`SamplePersister.java`、`SampleDeduper.java`、`SamplePayloadBuilder.java`、`RetrievalSamplePayload.java` |
| 四实体 | `entity/RetrievalSampleEntity.java`、`EvaluationTaskEntity.java`、`AnnotationTicketEntity.java`、`AnnotationScoreEntity.java` |
| Flyway | `V11__retrieval_evaluation.sql` + `init/mysql/init.sql` |
| 配置+EPP | `config/EvaluationProperties.java`、`EvaluationEnvironmentPostProcessor.java`（order=MIN+40）、`EvaluationConfiguration.java` |
| 服务 | `evaluation/service/RetrievalEvaluationService.java` |
| 指标 | `metric/EvaluationMetrics.java`（4 主指标 + 3 辅助） |
| 接口 | `gateway/kb/KbEvaluationController.java`（create/list/stop/samples/assign/submit/mine/report/export/status） |
| 报表聚合 | 同 Service 的 `report(...)`（按 expId+version 分组） |
| 审计 | `evaluation/audit/EvaluationAuditPublisher.java`（tool_name=kb-evaluation） |
| 单测 | 9 类 60 用例（Properties 6、EPP 6、Deduper 6、PayloadBuilder 5、Dispatcher 6、Sampler 8、Metrics 6、Service 10、Controller 7） |
| 文档 | 本文 + `docs/nacos-container-guide.md` §27 + `SESSION_STATE.md` |
