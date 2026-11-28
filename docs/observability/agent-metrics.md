# P27 双引擎可观测指标字典与运维手册

> 适用分支：`feature/springai-alibaba-agent-main`（P26 双编排引擎基线 `b3a06f7` 之后）
> 更新时间：2026-11-25　对应交付口令：P27 双引擎可观测体系标准化
> 相关文档：[ADR-19 双编排引擎](../adr/ADR-19-dual-agent-engine.md)、[Nacos 配置指南 §31](../nacos-container-guide.md)、[Docker 隔离](../docker-isolation.md)

## 1. 设计目标与边界

| 目标 | 实现方式 |
|---|---|
| 双引擎指标隔离、不混算不重复 | 所有引擎维度指标强制带 `engine-mode` 标签，值域仅 `spring-ai-alibaba` / `self-built`；埋点**只**在门面 `AgentFacade.run(..)` 出口记录一次（自研与主线内部原 `AgentEngineMetrics` 指标名不同，互不覆盖） |
| 不侵入主流程 | 全部埋点走 `AgentMetricsAspect`（Spring AOP）+ `AgentMetricsService`（封装 MeterRegistry / 内存窗口），`AgentFacade`、`MainAgent`、`SpringAiAlibabaAgentEngine` 业务代码零改动 |
| 灰度开关、关闭零损耗 | `rag.agent.metrics.enabled`（Nacos 热生效，每次调用实时读 `Environment`）；关闭时切面入口直接 `proceed()`，不创建 meter、不写窗口、不打 MDC |
| 链路标签统一 | `engine-mode` / `tool-name` / `approval-status` / `snapshot-status` 同时写 MDC（日志模式串已输出）与 `io.micrometer.tracing.Tracer.currentSpan()`（反射可选，无 tracing 依赖时自动跳过） |
| 告警联动 P25 | 两条通道：gateway 内置 `AgentMetricsAlertEvaluator` 定时评估内存窗口直接开单；Prometheus 规则 → Alertmanager → `POST /internal/agent/metrics/alerts`。工单 `view().links` 自动追加 `metrics` / `dashboard` |
| 框架升级只改埋点层 | 切面切的是门面/工具/审批/快照的**公共签名**，不依赖 `ReactAgent` 内部类 |

边界（不做）：不引入 OpenTelemetry Collector / SkyWalking 服务端；不修改 `/api/chat`、SSE、内部接口契约；不新增业务表（指标为时序数据，无 DDL）。

## 2. 组件与数据流

```
 HTTP /api/chat  ─┐
 SSE /api/chat/stream ─┼─► AgentFacade.run(...) ──┬─► SpringAiAlibabaAgentEngine (engine-mode=spring-ai-alibaba)
 内部 /internal/**  ─┘        │                   └─► SelfBuiltReActAgentEngine   (engine-mode=self-built)
                              │  @Around 出口：解析 steps[ENGINE].detail.engine
                              ▼
                   AgentMetricsAspect ──► AgentMetricsService ──► Micrometer ──► /actuator/prometheus
                        │  (Tool.execute / approve / reject /      │
                        │   savePending / markResumed ...)         └─► 内存窗口(300s) ──► AgentMetricsAlertEvaluator(@Scheduled)
                        ▼                                                                    │
                 AgentTraceTags(MDC + Tracer span tags)                                     ▼
                                                                        AlarmTicketService.createOrMerge → rag_alarm_ticket
```

## 3. 指标字典（Micrometer 名 → Prometheus 名）

命名规则：Micrometer 以 `.` 分层、计数器自动补 `_total`、计时器自动补 `_seconds`；标签名中的 `-` 在 Prometheus 中变 `_`。

| # | Micrometer | Prometheus | 类型 | 标签 | 语义 |
|---|---|---|---|---|---|
| 1 | `rag.agent.run` | `rag_agent_run_total` | Counter | `engine_mode`, `mode`, `outcome`, `application`, `component` | 引擎调用总量；`outcome` = `success` / `failure`；`mode` = 当前 `rag.agent.engine-mode` 配置值 |
| 2 | `rag.agent.run.duration` | `rag_agent_run_duration_seconds` (+`_bucket`/`_count`/`_sum`) | Timer / Histogram | `engine_mode`, `mode`, `application`, `component` | 引擎端到端耗时；`percentiles-histogram=true`，桶由 Micrometer 默认 SLA 生成，供 `histogram_quantile` 计算 P95 |
| 3 | `rag.agent.tool.calls` | `rag_agent_tool_calls_total` | Counter | `tool_name`, `engine_mode`, `tenant`, `space`, `outcome` | 工具调用次数（`Tool#execute` 级，按实现类 `name()` 归并） |
| 4 | `rag.agent.tool.duration` | `rag_agent_tool_duration_seconds` | Timer / Histogram | `tool_name`, `engine_mode`, `tenant`, `space` | 工具执行耗时 |
| 5 | `rag.agent.tool.errors` | `rag_agent_tool_errors_total` | Counter | `tool_name`, `engine_mode`, `tenant`, `space`, `error_type` | 工具失败次数，`error_type` 取异常类简名 |
| 6 | `rag.agent.approval` | `rag_agent_approval_total` | Counter | `approval_status` | HITL 审批流转：`created` / `approved` / `rejected` / `error` |
| 7 | `rag.agent.snapshot` | `rag_agent_snapshot_total` | Counter | `snapshot_status` | 快照生命周期：`pending` / `resumed` / `rejected`（仅 CAS 成功时计数，避免重复统计） |
| 8 | `rag.agent.engine.switch` | `rag_agent_engine_switch_total` | Counter | `from_engine`, `to_engine` | 引擎切换次数；由服务端观测到的**实际执行引擎**变化触发（Nacos 热切换后首个请求即留痕） |

公共标签：`application`（`spring.application.name`：gateway 进程为 `rag-gateway`，独立 agent 进程为 `rag-agent`）、`component=agent-engine`。

### 3.1 标签取值域

| 标签 | 取值 | 说明 |
|---|---|---|
| `engine_mode` | `spring-ai-alibaba`, `self-built` | 实际执行引擎；主线异常自动回退时记 `self-built`，并在 MDC 打 `engine-fallback=true`，**不**产生 `spring-ai-alibaba` 的成功/失败计数（回退请求只算自研一次） |
| `mode` | `spring-ai-alibaba`, `self-built` | 配置期望引擎（`rag.agent.engine-mode`），用于对比「配置意图 vs 实际执行」 |
| `outcome` | `success`, `failure`, `error` | `error` 仅用于审批/工具切面捕获异常 |
| `tool_name` | `delete_doc`, `knowledge_retrieval`, `weather` … | 取自 `Tool#name()`，取不到时退化为实现类简名 |
| `space` | `kb-xxx`, `unknown` | 知识空间：工具入参显式字段 → 请求头 `X-Kb-Id`（MDC）→ `docId` 反查 `documents.kb_id` → 可见文档同属一个 kb → `unknown`；解析失败不阻断工具调用 |
| `error_type` | 异常类简名，如 `ToolExecutionException` | 仅 `rag.agent.tool.errors` 使用 |
| `approval_status` | `created`, `approved`, `rejected`, `error` | 对应 `HumanApprovalService.createRequest/approve/reject` |
| `snapshot_status` | `pending`, `resumed`, `rejected` | 对应 `AgentSnapshotService.savePending/markResumed/markRejected` |

### 3.2 常用 PromQL

```promql
# 各引擎 QPS
sum by (engine_mode) (rate(rag_agent_run_total[5m]))

# 各引擎 P95 延迟（秒）
histogram_quantile(0.95, sum by (le, engine_mode) (rate(rag_agent_run_duration_seconds_bucket[5m])))

# 各引擎错误率
sum by (engine_mode) (rate(rag_agent_run_total{outcome="failure"}[5m]))
  / clamp_min(sum by (engine_mode) (rate(rag_agent_run_total[5m])), 1e-9)

# 工具调用排行 Top10
topk(10, sum by (tool_name) (rate(rag_agent_tool_calls_total[5m])))

# 工具 P95 耗时
histogram_quantile(0.95, sum by (le, tool_name) (rate(rag_agent_tool_duration_seconds_bucket[5m])))

# 审批通过率 / 拒绝率（按 30 分钟窗口）
sum(increase(rag_agent_approval_total{approval_status="approved"}[30m]))
  / clamp_min(sum(increase(rag_agent_approval_total{approval_status=~"approved|rejected"}[30m])), 1)

# 快照恢复成功率
sum(increase(rag_agent_snapshot_total{snapshot_status="resumed"}[30m]))
  / clamp_min(sum(increase(rag_agent_snapshot_total{snapshot_status=~"resumed|rejected"}[30m])), 1)
```

## 4. 配置键（全部 Nacos 热生效，前缀 `rag.agent.metrics.`）

| 键 | 默认 | 约束 | 说明 |
|---|---|---|---|
| `enabled` | `true` | 布尔 | **总开关**；`false` 时切面直接放行，零 meter / 零窗口 / 零 MDC，且评估器与 webhook 不行动 |
| `alert-enabled` | `true` | 布尔 | 内置告警评估器开关（独立于采集，可只观测不告警） |
| `window-seconds` | `300` | ≥30 | 内存滑动窗口长度，用于评估器计算错误率 / P95；直方图桶不受其影响 |
| `min-samples` | `5` | ≥1 | 窗口内样本数下限，低于则不开单（防冷启动误报） |
| `error-rate-threshold` | `0.2` | 0–1 | 错误率阈值（20%） |
| `p95-threshold-ms` | `5000` | >0 | P95 延迟阈值（毫秒） |
| `evaluate-interval-ms` | `30000` | ≥5000 | 评估周期（同时作为 `@Scheduled` 的 fixedDelay 占位值） |
| `initial-delay-ms` | `20000` | >0 | 启动后首次评估延迟 |
| `alert-cooldown-seconds` | `300` | ≥0 | 同一 `engine|rule` 的开单冷却，防止工单风暴 |
| `dashboard-url` | `/grafana/d/rag-agent-dual-engine` | 路径 | 写入工单 `links.dashboard` 与告警 detail |

对应环境变量：`RAG_AGENT_METRICS_ENABLED` 等（Spring 宽松绑定）。Nacos dataId 与其它 `rag.agent.*` 同在 `rag-gateway.yaml` / `rag-agent.yaml`。

### 4.1 灰度关闭 / 恢复（免重启）

```powershell
# 关闭采集（Nacos 配置中心 → rag-gateway.yaml，或 HTTP 发布）
Invoke-WebRequest -Uri "http://127.0.0.1:8848/nacos/v1/cs/configs" -Method Post -UseBasicParsing -Body @{
  dataId  = "rag-gateway.yaml"; group = "DEFAULT_GROUP";
  content = "rag:`n  agent:`n    metrics:`n      enabled: false`n"
}
# 生效判据：日志出现 metrics disabled 分支（无新 meter），/actuator/prometheus 中 rag_agent_* 计数停止增长
# 恢复：enabled: true（下一请求即恢复）
```

> 注意：Nacos 的 **删除 dataId** 不会让运行进程回退默认值，需显式发布 `true` 或重启进程（P26 已记录的坑）。

## 5. HTTP 端点

| 端点 | 鉴权 | 用途 |
|---|---|---|
| `GET /actuator/prometheus` | 白名单（`/actuator` 前缀） | Prometheus 抓取入口；含 `rag_agent_*` 全部指标 |
| `GET /actuator/metrics` | 同上 | 按指标名查询（调试用） |
| `GET /internal/agent/metrics` | `X-Internal-Token` | 运行时状态：开关、窗口参数、阈值、`metrics.snapshot()`（按引擎 runs/failures/avgLatencyMs/windowStats） |
| `POST /internal/agent/metrics/evaluate` | `X-Internal-Token` | 立即执行一次评估（手工触发告警链路验证） |
| `POST /internal/agent/metrics/alerts` | `X-Internal-Token` | Alertmanager webhook；载荷 `{alerts:[{status,labels,annotations,value}]}`，仅 `firing` 处理，`labels.alertname` 含 `P95` 走延迟规则，否则错误率规则 |

`/internal/agent/metrics/` 已加入 `UserContextFilter` 白名单前缀，安全由 `InternalAuthFilter`（`rag.internal.token`，默认 `rag-internal-2026`）兜底。

## 6. 部署物与启动

| 文件 | 说明 |
|---|---|
| `deploy/observability/docker-compose.observability.yml` | Prometheus `19090:9090` + Grafana `13000:3000`，外部网络 `rag-agent-net`，命名卷 `rag-obs-prometheus-data` / `rag-obs-grafana-data` |
| `deploy/observability/prometheus/prometheus.yml` | 15s 抓取 `host.docker.internal:18180/actuator/prometheus`（分布式模式可启用 18181） |
| `deploy/observability/prometheus/rag-agent-alerts.yml` | 3 条规则：错误率 >20% 持续 1m、P95 >5s 持续 2m、15m 无流量 |
| `deploy/observability/grafana/provisioning/` | 数据源（uid `prometheus`）与看板自动装配 |
| `deploy/observability/grafana/rag-agent-dual-engine-dashboard.json` | 8 面板：QPS / P95 / 错误率 / 工具排行 / 审批 / 快照 / 引擎切换 / 工具 P95 |

```powershell
# 1) 启动观测栈（业务 gateway 需先在 18180 运行）
docker compose -f deploy/observability/docker-compose.observability.yml up -d
# 2) 抓取目标健康
curl.exe -s http://127.0.0.1:19090/api/v1/targets | Select-String rag-gateway
# 3) 规则已加载
curl.exe -s http://127.0.0.1:19090/api/v1/rules | Select-String AgentEngine
# 4) 看板已装配（匿名 Viewer 可读）
curl.exe -s http://127.0.0.1:13000/api/search?query=dual-engine
# 5) 关停（保留数据） / 彻底清理
docker compose -f deploy/observability/docker-compose.observability.yml stop
docker compose -f deploy/observability/docker-compose.observability.yml down
```

Grafana：`http://127.0.0.1:13000`（admin / `ragadmin2026`，或匿名 Viewer）；看板 UID `rag-agent-dual-engine`，默认 6 小时窗口、30s 刷新，支持右上角时间范围筛选。

## 7. 告警与 P25 工单联动

两条通道，最终都落 `rag_alarm_ticket`（P25 表，无 DDL 变更）：

1. **内置评估器**（无需 Prometheus）：`AgentMetricsAlertEvaluator.evaluate()` 每 `evaluate-interval-ms` 读内存窗口，超阈值即 `AlarmTicketService.createOrMerge(new RuleFinding(...))`；规则名 `AGENT_ENGINE_ERROR_RATE` / `AGENT_P95_LATENCY`，`kbId=__global__`，`rootCauseType=UNKNOWN`（不新增枚举值，避免破坏 P25 `root-causes` 数量断言），`detail` 带引擎、窗口样本数、指标入口与看板地址。
2. **Prometheus 规则** → Alertmanager → `POST /internal/agent/metrics/alerts`：由 `labels.alertname` 判定规则，`labels.engine` / `engine_mode` 取引擎，热度值取 `value`。

工单查询 `GET /api/kb/alarm/tickets/{id}` 时，`view()` 对 `triggerRule` 以 `AGENT_` 开头的工单追加：

```json
"links": { "metrics": "/actuator/prometheus", "dashboard": "/grafana/d/rag-agent-dual-engine" }
```

原有 space 工单链接（`evaluation` / `feedback` / `sampleBacklog`）与全局工单链接（`toolAudit`）保持不变（additive）。

手工验证告警链路（临时调低阈值，验证后立即复原）：

```powershell
# 1) Nacos 发布：window-seconds=60, min-samples=1, error-rate-threshold=0.01
# 2) 触发一次失败请求（如停掉 Ollama 后发一次 /api/chat）
# 3) 立即评估并查看工单
curl.exe -s -X POST http://127.0.0.1:18180/internal/agent/metrics/evaluate -H "X-Internal-Token: rag-internal-2026"
# 4) 复原阈值：error-rate-threshold=0.2, min-samples=5, window-seconds=300
```

## 8. 链路标签（门禁③）

- 日志模式串（gateway / agent 的 `logging.pattern.level`）：
  `%5p [%X{traceId:-}] [eng=%X{engine-mode:-} tool=%X{tool-name:-} appr=%X{approval-status:-} snap=%X{snapshot-status:-}]`
- `AgentTraceTags` 在切面入口写入 MDC，并在 `finally` 中恢复旧值（不污染调用方上下文）；若容器内存在 `io.micrometer.tracing.Tracer`，同一组键值同步打到当前 span（反射调用，未引入 tracing 依赖）。
- 检索方式：按 `eng=spring-ai-alibaba` / `tool=delete_doc` / `appr=approved` 在日志平台过滤；接入 SkyWalking/Pinpoint 后同标签可直接作为 trace 过滤条件。

## 9. 已知限制

1. `rag_agent_run_duration_seconds` 的桶为 Micrometer 默认 SLA，长尾（>10s）分辨率较低；如需精细化，可在 `AgentMetricsConfiguration` 增加 `serviceLevelObjectives`。
2. 内存窗口以进程为单位，多实例部署时各实例独立评估、各自开单（`createOrMerge` 的 dedupe 窗口会按 `space+rootCause+triggerRule+OPEN` 合并，但跨实例仍可能产生多条）。
3. 引擎切换计数按「首次观测到的实际引擎」触发，进程重启后 `lastEngine` 为空，首个请求不计切换。
4. 未引入 Alertmanager 容器（规则在 Prometheus `/alerts` 可见，webhook 通道以 `POST /internal/agent/metrics/alerts` 直连验证）；生产接入时取消 `prometheus.yml` 中 `alerting` 段注释并部署 Alertmanager。

## 10. 回滚

| 级别 | 操作 | 影响 |
|---|---|---|
| 软回滚（首选） | Nacos `rag.agent.metrics.enabled=false` | 停止采集与告警，业务零影响，免重启 |
| 仅停告警 | `alert-enabled=false` | 保留指标导出，停止开单 |
| 局部回退 | 回滚 `management` 暴露配置（改回仅 `health`） | `/actuator/prometheus` 404，指标埋点仍在内存（无导出） |
| 代码回滚 | `git revert <P27 commit>` | 回到 P26 基线 `b3a06f7`，双引擎能力保留，移除埋点/看板/规则 |
| 数据侧 | 无 | 指标为时序数据，无业务表 DDL；已开出的 `AGENT_*` 工单可手工 `resolved` |
