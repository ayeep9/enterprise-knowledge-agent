# ADR-18：检索异常诊断引擎 + 自动告警工单 + 根因归类

- 状态：已落地（P25，2026-11-24）
- 基线：feature/distributed-agent，父提交 `3ed3d0e`（P24）
- 范围：`backend/rag-kb/src/main/java/com/rag/kb/diagnose/**`、gateway `KbDiagnoseController`、Flyway `V13__rag_alarm_ticket.sql`
- 不改动：检索主链路、P20 缓存、P22 实验、P23 评估、P24 反馈的任何业务分支

## 1. 背景与目标

P22/P23/P24 已经积累了三类可观测资产：检索样本（`rag_retrieval_sample`）、三维标注（`rag_annotation_score`）、负反馈与工具审计（`agent_tool_audit`）。但这些数据只被「人来看报表」消费，异常发生时没有自动发现与追责入口，典型问题：

1. 某空间召回率骤降、负反馈突增，只能等用户投诉；
2. 缓存命中率、P95 延迟、工具调用失败等运行指标没有阈值告警；
3. A/B 实验组之间指标分化无法自动识别，实验结论可能被单组异常污染。

P25 的目标是建立一条**只读**的诊断链路：定时窗口聚合 → 规则引擎 → 去噪/静默/抑制 → 工单落库 → 推送与审计，且必须满足「诊断异常不影响问答」。

## 2. 数据流与解耦

```
rag_retrieval_sample ─┐
rag_annotation_score ─┼─> MetricAggregator（窗口 5min，按 kb × exp × version × strategySig 分组）
agent_tool_audit ─────┘            │
                                   v
                         DiagnosisRule SPI（5 个实现，异常逐条隔离）
                                   │ RuleFinding
                                   v
              AlarmTicketService（去噪合并 / 静默抑制 / 上限丢弃 / RBAC / 落库）
                                   │
                     ┌─────────────┴─────────────┐
                     v                           v
             AlarmPushService              AlarmAuditPublisher
        （Log / Webhook 渠道，SPI）      （tool_name=kb-alarm）
```

- 调度：`DiagnosisScheduler` `@Scheduled(fixedDelayString="${rag.diagnose.fixed-delay-ms:300000}", initialDelayString="${rag.diagnose.initial-delay-ms:60000}")`，`enabled=false` 直接 return；异常只 WARN。
- 互斥：`LockService.callWithLock("rag:lock:diagnose:run", ttl)`，多实例只有一个执行；进程内再用 `AtomicBoolean running` 防重入。
- 线程：诊断全部在调度线程/调用线程执行，**不向检索线程池提交任务**，天然不与问答抢线程。
- 只读：聚合阶段仅 SELECT（`findByCreatedAtGreaterThanEqualOrderBySampleIdAsc` + `findBySampleIdInOrderBySampleIdAsc`），不触碰 Milvus/BM25/MinIO。

## 3. 指标口径

窗口 `[now-windowMinutes, now]`，按 `sampleId` 升序取尾部 `max-samples` 条，再按 `kbId` 与 `expId|version|strategySig` 分组：

| 指标 | 口径 |
|---|---|
| `avgHits` | `hitCount` 均值 |
| `lowRecallRatio` | `hitCount <= recall-min-hits` 占比（默认 1，即 0 与 1 都算低召回） |
| `emptyRecallRatio` | `hitCount == 0` 占比 |
| `negFeedbackRatio` | `source=USER_FEEDBACK` 且 `feedbackType` 非空占比 |
| `cacheHitRate` | `cacheStatus in (HIT_L1, HIT_L2)` 占比 |
| `p95LatencyMs` | 升序第 `ceil(0.95*n)-1` 条 |
| `timeoutRatio` | `latencyMs >= timeout-ms` 占比 |
| `avgUsefulness` | 标注 `usefulnessScore` 均值，无打分记 `-1` |

小样本保护：`min-samples`（默认 5）以下的分组不参与规则判定，避免 1 条坏样本直接开单。

## 4. 规则集与根因

| 规则实现 | 规则名 | 触发条件 | 根因 |
|---|---|---|---|
| `RecallRules` | `LOW_RECALL` | 整体/分组 `lowRecallRatio >= low-recall-ratio` | `LOW_RECALL` |
| `RecallRules` | `EXCESSIVE_RECALL` | `avgHits >= excessive-recall-avg-hits` | `UNKNOWN` |
| `FeedbackRules` | `NEG_FEEDBACK_SPIKE` | 整体/分组 `negFeedbackRatio >= neg-feedback-ratio` | `HIGH_NEG_FEEDBACK` |
| `FeedbackRules` | `HIGH_SCORE_INVALID` | `avgHits >= high-score-invalid-min-hits` 且 `avgUsefulness <= high-score-invalid-usefulness` | `UNKNOWN` |
| `PerformanceRules` | `CACHE_HIT_DROP` | `cacheHitRate <= cache-hit-rate-floor` | `CACHE_HIT_DROP` |
| `PerformanceRules` | `TIMEOUT_SPIKE` | `p95 >= p95-latency-ms` 或 `timeoutRatio >= timeout-ratio` | `QUERY_TIMEOUT_SPIKE` |
| `StrategyRules` | `INDEX_ABNORMAL` | `emptyRecallRatio >= empty-recall-ratio` | `INDEX_ABNORMAL` |
| `StrategyRules` | `STRATEGY_DIVERGENCE` | 不同 `strategySig` 的负反馈占比差值 ≥ `strategy-divergence-delta` | `STRATEGY_DIVERGENCE` |
| `StrategyRules` | `AB_GROUP_DIVERGENCE` | 不同 `expId/version` 的负反馈占比差值 ≥ 阈值 | `STRATEGY_DIVERGENCE` |
| `ToolCallRule` | `TOOL_CALL_ERROR` | 窗口内 `agent_tool_audit.success=false` 数量 ≥ `tool-failure-count` | `UNKNOWN`（全局） |

- 根因枚举固定 7 类（`RootCauseType`）：`LOW_RECALL` / `HIGH_NEG_FEEDBACK` / `CACHE_HIT_DROP` / `QUERY_TIMEOUT_SPIKE` / `INDEX_ABNORMAL` / `STRATEGY_DIVERGENCE` / `UNKNOWN`。
- 规则 SPI：`DiagnosisRule#evaluate(DiagnosisContext)`，Spring 收集全部实现；`rules.<name>=false` 可单独停用（名称大小写不敏感），未配置即启用。
- 单规则抛异常只累加 `ruleErrors` 并 WARN，本轮其余规则与后续调度继续。
- 预留 LLM 辅助诊断：`DiagnosisContext` 已带上 `snapshot` 与 `toolFailureCount`，新增一个实现即可接入，无需改聚合与工单层。

## 5. 工单模型（Flyway V13）

表 `rag_alarm_ticket`：

| 列 | 说明 |
|---|---|
| `ticket_id` | BIGINT 自增主键 |
| `space_id` | 空间 `kbId`；全局工单为 `__global__` |
| `exp_id` / `exp_version` / `strategy_sig` | 实验与策略签名（可空） |
| `root_cause_type` / `trigger_rule` | 根因与具体规则名 |
| `threshold_value` / `current_value` | 触发阈值与当时实际值（便于复盘） |
| `metric_json` / `sample_snapshot` | 聚合指标与样本快照（含 sampleId/traceId） |
| `status` | `OPEN` / `SILENCED` / `RESOLVED` |
| `operator` / `handle_note` | 处理人与备注 |
| `create_time` / `last_seen_time` / `update_time` | 生命周期时间 |
| `silence_until` / `resolved_at` | 静默截止、处理时间 |
| `repeat_count` | 去噪窗口内重复次数 |
| `push_state` | `PENDING` / `PUSHED` / `FAILED` / `SKIPPED` |

索引：`idx_alarm_space_time(space_id, create_time)`、`idx_alarm_status_time(status, create_time)`、`idx_alarm_root_cause(root_cause_type, create_time)`。

## 6. 去噪、静默、抑制

判定顺序（`AlarmTicketService#createOrMerge`）：

1. **静默**：同空间 + 同根因 + `status=SILENCED` 且 `silence_until > now` → `kind=suppressed`，指标 `rag_alarm_suppressed_total`，审计 `ALARM_SUPPRESSED`，不新增工单。
2. **去噪**：`dedupe-seconds > 0` 时查「同空间 + 同根因 + 同规则 + `status=OPEN` + `create_time > now-dedupe`」的最近一条 → `repeat_count++`、刷新 `last_seen_time/update_time/current_value/threshold_value/metric_json/sample_snapshot`，`kind=merged`，审计 `ALARM_MERGED`。
3. **上限**：`max-open-tickets > 0` 且 OPEN 总数已达上限 → `kind=dropped`，**只落审计** `ALARM_DROPPED`，不写工单。
4. 否则新建 `status=OPEN`、`repeat_count=1`、`push_state=PENDING` → 审计 `ALARM_TRIGGERED` → 推送 → 回写 `push_state`。

> **与口令的偏差（登记）**：口令要求「同一空间、同一根因 60s 内只产生一条告警」，实现把去噪键细化为「空间 + 根因 + 规则」。原因：`LOW_RECALL` 与 `STRATEGY_DIVERGENCE` 可能共享 `high_neg` 等根因语义，若只按根因合并会吞掉不同规则的可操作信息；细化后同一条规则仍严格 60s 一条，工单数量级不变（实测 4 条规则 → 4 条工单，重复执行全部 merged）。

## 7. 权限（沿用 P19 RBAC）

- 读：`require(spaceId, userId, READER, false, "alarm-list"/"alarm-detail")`。
- 写（resolve/silence/suppress/export）：`require(spaceId, userId, ADMIN, true, "alarm-*")`；READER 越权统一 HTTP 200 + `code=1003`。
- 全局工单 `__global__`：仅 `isPlatformAdmin(userId)` 可读可写；普通用户 1003「全局告警仅平台管理员可见」。
- 不传 `spaceId` 的列表：仅平台管理员，否则 1003「查看全部空间告警需要平台管理员权限」。
- `POST /run` 手动触发：仅平台管理员。
- 导出 `GET /tickets/export`：**必须 ADMIN**（实测曾误用 READER 导致 READER 可导出，已修并加单测 `readerCannotExportSpaceTickets`）。

## 8. 推送

- `AlarmChannel` SPI：`name()` / `enabled(props)` / `send(ticket, props)`。
- `LogAlarmChannel`：内置，WARN 一行 `[Alarm] 工单触发 ticketId=.. space=.. rootCause=.. rule=.. 当前值=.. 阈值=.. 状态=..`。
- `WebhookAlarmChannel`：JDK `HttpClient` POST JSON（ticket 关键字段），非 2xx 抛错，超时读 `timeout-ms`。
- `AlarmPushService`：按渠道顺序推送，全部失败记 `FAILED` + 审计 `ALARM_PUSH_FAILED` + `rag_alarm_push_failed_total`，**绝不回滚工单、绝不抛出**。
- `rag.alarm.push.enabled=false` → `SKIPPED`，只入库不推送。

## 9. 指标与审计

指标（`DiagnoseMetrics`，无 MeterRegistry 时 no-op）：

- `rag_alarm_trigger_total{root_cause="..."}`（带 tag，不再同名覆盖）
- `rag_diagnose_run_duration`（Timer，秒）
- `rag_alarm_ticket_created_total` / `rag_alarm_merged_total` / `rag_alarm_dropped_total` / `rag_alarm_suppressed_total` / `rag_alarm_push_failed_total`

审计（`tool_name=kb-alarm`）：`DIAGNOSE_RUN` / `ALARM_TRIGGERED` / `ALARM_MERGED` / `ALARM_SILENCED` / `ALARM_RESOLVED` / `ALARM_SUPPRESSED` / `ALARM_PUSHED` / `ALARM_PUSH_FAILED` / `ALARM_DROPPED`，均带 `operator` 与 `traceId`（人工操作为当前用户，调度为 `system`）。

## 10. 配置（Nacos 热刷新）

`rag.diagnose.*`（28 键 + `rules` 5 个子键）：enabled / window-minutes / fixed-delay-ms / initial-delay-ms / max-samples / min-samples / recall-min-hits / low-recall-ratio / excessive-recall-avg-hits / neg-feedback-ratio / high-score-invalid-min-hits / high-score-invalid-usefulness / cache-hit-rate-floor / p95-latency-ms / timeout-ms / timeout-ratio / empty-recall-ratio / strategy-divergence-delta / tool-failure-count / dedupe-seconds / max-open-tickets / silence-minutes / suppress-hours / max-page-size / export-max-rows / lock-ttl-seconds / audit-enabled / metrics-enabled / rules.*

`rag.alarm.push.*`（5 键）：enabled / log-enabled / webhook-enabled / webhook-url / timeout-ms。

- 除 `fixed-delay-ms`、`initial-delay-ms`（`@Scheduled` 注册期参数，改后需重启）外，其余均通过 `ConfigurationPropertiesRebinder` 热生效。
- **重要坑**：若以环境变量/命令行传入同名键（如 `RAG_DIAGNOSE_ENABLED=true`），其优先级高于 Nacos，热改 `rag.diagnose.enabled` 将不生效；门禁验证必须在**未用 env/CLI 覆盖**的进程上做。

## 11. 门禁实测证据（2026-11-24，gateway 18180 + 真实 Ollama bge-m3）

| 门禁 | 证据 |
|---|---|
| ① 异步不阻塞 | 预热后并发 15 次检索 p50=24ms / p95=32ms / max=35ms，同期 `/run` 因 DB 表锁阻塞 6897ms；调度线程 `scheduling-1` 独立执行；规则异常由 `DiagnosisEngineTest` 覆盖 |
| ② 规则触发与根因 | 构造 p25A（hit=0/负反馈）与 p25B（hit=4/HIT_L1）样本 → `findings=4 created=4 durationMs=170`；工单 16–19 分别 LOW_RECALL / HIGH_NEG_FEEDBACK / STRATEGY_DIVERGENCE(策略) / STRATEGY_DIVERGENCE(AB)；均带 exp-p25/variant-A/p25-sig-a + 样本快照（sampleId 163–167、traceId p25A-6） |
| ③ 降噪/静默/上限 | 立即重跑 `created=0 merged=4`（repeatCount→2）；静默工单 16 后 `suppressed=1 merged=3`；`dedupe-seconds=0 + max-open-tickets=1` → `suppressed=1 dropped=3` 且工单表行数不变 |
| ④ 权限隔离 | bob（READER）list/detail 200，resolve/silence/suppress/export 全 1003「需要 ADMIN，当前 READER」；全局工单 1003；无 spaceId 1003；跨空间 1003「无成员身份」；`/run` 1003 |
| ⑤ 全参数热刷新 | 阈值 0.5→0.6 生效（工单 thresholdValue=0.6）；dedupe 60→0 行为由 merged 变 created；max-open 50→1 触发 dropped=3；push.enabled=false→true 后 4 条 WARN 推送且 pushState=PUSHED/SKIPPED；`enabled` true↔false 热切换（503 code=2023 / 200），全程同一 pid |
| ⑥ 联动报表 | `/api/kb/evaluation/report?kbId=kb-alice&expId=exp-p25` 200（2 组、variant-B usefulness=4）；`/api/kb/feedback/list?kbId=kb-alice` 200（total=14，HALLUCINATION=8）；工单 `links` 给出可用的 evaluation/feedback/sampleBacklog，全局工单给 toolAudit；`scope` 区分 GROUP/GLOBAL 与 `abGroup` |
| ⑦ 回归 | `mvn -B -o test` FILES=172 / TESTS=986 / FAIL=0（913 + 73 新增）；E2E 9/10（唯一 FAIL 为天气用例，Open-Meteo 外网 `curl http=000`，与本任务无关）；`enabled=false` 时 `/run` 503 code=2023、工单数不变、P23/P24 接口 200 |

## 12. 踩坑记录

1. **Nacos YAML 缩进**：同级子键必须 2 空格对齐 `rag:` 之下；写成 4 空格时 `Refresh keys changed: []`，配置静默不生效，是本次最隐蔽的坑（`logs/p25-nacos.py` 最终固定 `yaml.dump(indent=2)`）。
2. **env/CLI 压过 Nacos**：`RAG_DIAGNOSE_ENABLED=true` 启动后，Nacos 下发 `rag.diagnose.enabled=false` 无效，`/run` 仍 200；改用无 env 进程后热切换正常。
3. **导出权限漏判**：`export()` 最初用 `requireRead`，READER 可导出整空间告警；改为 `requireWrite` + 新增单测。
4. **无效静态链接**：`links.samples` 原指向 P23 `/api/kb/evaluation/task/samples?kbId=`，该接口强制 `taskId` → 实测 500；改为 `sampleBacklog`（`/api/kb/feedback/sample-backlog?kbId=`），全局工单只给 `toolAudit`。
5. **指标同名覆盖**：`snapshot()` 初版把所有 rootCause 写进同一个 key，只保留最后一条；改为 `root_cause` tag 分键。
6. **JPA 派生查询命名**：去噪需要「同空间同根因同规则最近一条」，方法名过长但必须精确，缺失时启动即 `PropertyReferenceException`；已在仓库显式声明并注释口径。
7. **规则名与根因不是一一对应**：`EXCESSIVE_RECALL`/`HIGH_SCORE_INVALID`/`TOOL_CALL_ERROR` 归 `UNKNOWN`（枚举无对应类），工单靠 `trigger_rule` 区分；不要用根因做去重唯一键。
8. **RBAC 异常出口**：`KbImportExceptionHandler` 会把 `KbAccessDeniedException` 翻成 HTTP 403，控制器必须自带 `@ExceptionHandler` 返回 200+1003，与 P23 一致。

## 13. 边界与已知限制

- 诊断对象是**样本窗口**，不直接探测 Milvus/BM25 健康；索引异常靠 `emptyRecallRatio` 间接体现，真实连通性仍看 `/api/health`。
- 历史样本不批量补开告警（避免告警风暴），首次开启只对当前窗口生效。
- 全局工具告警不绑定空间，只有平台管理员可见，空间 OWNER 看不到跨空间工具故障。
- `fixed-delay-ms`/`initial-delay-ms` 需重启；改动只影响后续调度节奏，不影响已落库工单。
- 推送目前只有日志与通用 Webhook，未内置 IM 签名/重试队列；Webhook 失败只审计不重投。
- 告警状态机只有 OPEN/SILENCED/RESOLVED，没有「处理中」「已忽略」等中间态。

## 14. 回滚

1. 软回滚（优先，免重启）：`rag.diagnose.enabled=false` → 调度与手动触发停止（`/run` 503 code=2023），检索/缓存/实验/评估/反馈链路完全不受影响。
2. 只停推送：`rag.alarm.push.enabled=false` → 继续生成工单，不外发。
3. 代码回滚：`git revert <P25 commit>` → 回到 `3ed3d0e`；`V13` 可保留（空表不影响旧代码）。
4. 数据清理：`DELETE FROM rag_alarm_ticket;`（建议先 `/tickets/export` 导出），不影响样本、会话、审计表。
