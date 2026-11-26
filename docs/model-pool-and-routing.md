# 多模型资源池与路由（P28）

> 适用范围：`feature/springai-alibaba-agent-main`（基线 P27 `f92847d`）
> 关联文档：[ADR-20 多模型路由设计](adr/ADR-20-model-pool-routing.md)、[ADR-19 双编排引擎](adr/ADR-19-dual-agent-engine.md)、[Agent 指标字典](observability/agent-metrics.md)

## 1. 目标与范围

P28 在双编排引擎（Spring AI Alibaba ReactAgent / 自研状态机）之上增加一层**模型路由桥接**，解决四类问题：

1. **多模型池化**：同一引擎可配置多个模型端点（本地 Ollama、云端 OpenAI 兼容服务），按权重/优先级调度。
2. **双引擎隔离**：`spring-ai-alibaba` 与 `self-built` 拥有各自独立的模型池与熔断状态，同一模型（甚至同一 `model_id`）在两侧互不影响。
3. **故障自愈**：单模型连续失败或超时 → 熔断 → 自动切备用模型 → 半开探测 → 自动回切，全程留审计与告警工单。
4. **热配置**：权重、熔断阈值、健康探测周期、标签路由规则全部走 Nacos，**4s 内生效、进程不重启**。

不改动 `AgentFacade.run/runStream` 签名，路由层位于引擎内部对 `ChatModel` / `ModelGateway` 的获取点，对上层 Agent 业务零侵入。

## 2. 组件与职责

包路径：`backend/agent-service/src/main/java/com/rag/agent/modelpool/`

| 组件 | 职责 |
|---|---|
| `ModelPoolProperties` | Nacos 配置绑定（`rag.model.route.*`）：池、权重、优先级、熔断器、标签路由、探测周期 |
| `ModelRouteSettings` | 每秒重绑 + 1s 缓存读取配置，保证热更新；对外暴露 `enabled()/pool(engine)/breaker()/stickyRules()` |
| `ModelPoolRegistry` | 模型元数据注册、健康状态缓存、手动覆盖、定时健康探测（`@Scheduled`，默认 30s 到期才探测） |
| `ModelRouteService` | 决策核心：关闭开关 → 手动覆盖 → 标签路由 → 健康+熔断过滤后按权重随机 → 全不可用时按优先级降级 |
| `ModelCircuitBreaker` | 进程内熔断器，`(engine, modelId)` 粒度；连续失败/滑动窗口失败率触发，半开探测恢复 |
| `ModelRouteInterceptor` | 路由埋点：MDC（`model-id`/`model-provider`/`route-status`）、路由计数、熔断 Gauge 注册、备用选择 |
| `RoutingChatModel` | Spring AI `ChatModel` 装饰器：按决策构建 `OpenAiChatModel`，失败自动切备用一次 |
| `RoutingModelGateway` | 自研 `ModelGateway` 装饰器（`@Primary`）：`chat/chatWithTools/streamChat` 全部走路由 |
| `ModelRouteAuditService` | 审计落库（`rag_model_route_event`）+ 日志，关联 `traceId` |
| `ModelRouteAuditListener` | 监听 `ModelCircuitEvent`，把熔断状态迁移写入审计 |
| `ModelRouteMetrics` | Micrometer 指标：路由计数、调用耗时/结果、熔断状态、健康状态 |
| `ModelPoolController` | 运维内部接口：池视图、审计、手动切流、立即探测 |

网关侧联动：`backend/gateway-service/src/main/java/com/rag/gateway/obs/ModelCircuitAlertListener.java`（熔断 → P25 告警工单）。

## 3. 配置模型（Nacos `rag-gateway.yaml`）

### 3.1 完整样例

```yaml
rag:
  model:
    route:
      enabled: true                 # 总开关；false = 直连原有单模型（软回滚）
      health-interval-seconds: 30   # 健康探测周期，下限 5s
      breaker:
        failure-threshold: 3        # 连续失败次数阈值
        failure-rate-threshold: 0.5 # 滑动窗口失败率阈值
        window-size: 10             # 滑动窗口样本数
        open-seconds: 30            # 熔断保持时长，之后进入半开
        half-open-probes: 2         # 半开期连续成功次数（达到即闭合）
        timeout-ms: 60000           # 单次调用超时阈值（超时按失败计）
      pools:
        spring-ai-alibaba:
          - id: sa-main
            provider: ollama
            base-url: http://127.0.0.1:11434/v1
            model: qwen3-4b:latest
            weight: 70
            priority: 0
            temperature: 0.1
          - id: sa-backup
            provider: ollama
            base-url: http://127.0.0.1:11434/v1
            model: qwen3-4b:latest
            weight: 30
            priority: 1
            temperature: 0.1
        self-built:
          - id: sb-main
            provider: ollama
            base-url: http://127.0.0.1:11434/v1
            model: qwen3-4b:latest
            weight: 100
            priority: 0
            temperature: 0.1
      sticky:
        - name: vip-alice
          model-id: sa-backup
          user-ids: [alice]
          spaces: []
          session-ids: []
```

### 3.2 字段说明

| 字段 | 默认 | 说明 |
|---|---|---|
| `enabled` | `true` | 路由总开关；关闭后 `SpringAiChatModelProvider` 返回原单模型、`RoutingModelGateway` 委托原网关 |
| `health-interval-seconds` | `30` | 健康探测周期，最小 5s；每个端点单独计时，未到期不探测 |
| `breaker.failure-threshold` | `3` | 连续失败达到即 OPEN |
| `breaker.failure-rate-threshold` | `0.5` | 窗口内失败率 ≥ 该值且样本数 ≥ `window-size` 时 OPEN |
| `breaker.window-size` | `10` | 滑动窗口容量 |
| `breaker.open-seconds` | `30` | OPEN 保持时间，结束后转 HALF_OPEN |
| `breaker.half-open-probes` | `2` | 半开期连续成功次数，达到即 CLOSED |
| `breaker.timeout-ms` | `60000` | 调用耗时超此值按失败计（同时作为 HTTP 读超时） |
| `pools.<engine>[]` | 空 | 每引擎独立列表；引擎名取 `spring-ai-alibaba` / `self-built` |
| `pools.<engine>[].id` | — | 模型唯一标识，进指标/MDC/审计 |
| `pools.<engine>[].provider` | `ollama` | 仅作标签（`model_provider`）与展示 |
| `pools.<engine>[].base-url` | — | OpenAI 兼容地址，需带 `/v1` |
| `pools.<engine>[].api-key` | 空 | 云端模型密钥；本地可空 |
| `pools.<engine>[].model` | — | 传给提供方的模型名 |
| `pools.<engine>[].weight` | `1` | 权重随机分流；0 表示不参与正常分流（仍可手动/标签指定） |
| `pools.<engine>[].priority` | `0` | 降级顺序：数值小优先 |
| `pools.<engine>[].timeout-seconds` | `120` | 端点级逻辑超时（展示/审计用） |
| `pools.<engine>[].temperature` | `0.1` | 采样温度 |
| `pools.<engine>[].health-check` | `true` | 是否参与定时健康探测 |
| `sticky[].model-id` | — | 标签路由强制命中的模型 id |
| `sticky[].user-ids` / `session-ids` / `spaces` | 空 | 任一命中即强制（用户 / 会话 / 空间标签） |

### 3.3 热更新机制

- `ModelRouteSettings` 每次 `current()` 检查缓存是否超过 1s，超过则用 `Binder.get(environment)` 重新绑定 `rag.model.route` 并刷新快照；
- Nacos 配置推送到达 Spring `Environment` 后，**下一个 1s 窗口**即可读到新值，无需重启；
- 实测：新增模型 `sa-flaky` 从发布到路由生效 **1466ms**（门禁① 要求 ≤4s）。

## 4. 路由决策

### 4.1 决策顺序（`ModelRouteService.decide(engine)`）

```text
1. 路由开关关闭        → passthrough（status=disabled，routed=false，走原单模型）
2. 手动覆盖命中        → status=manual
3. 标签路由命中        → status=sticky
4. 池内 健康 && 熔断放行 的端点 → 权重随机 → status=ok
5. 池内全部不可用      → 按 priority 取第一个 → status=degraded
6. 池为空              → status=default（交由原默认模型）
```

决策结果 `RouteDecision{engine, modelId, provider, endpoint, status, reason, routed}`。

### 4.2 权重随机

`ThreadLocalRandom.nextInt(totalWeight)` 命中区间；权重 0 的端点不参与常规分流，但仍可被标签/手动/降级选中。

实测：`sa-main:70 / sa-backup:30`，10 次串行问答 hit `sa-main=7 / sa-backup=3`，与配比一致（门禁③）。

### 4.3 标签路由（sticky）

`ModelRouteContext` 由 `AgentFacade.run` 在入口写入 `userId/sessionId/spaceId`（ThreadLocal，finally 清理）；规则任一维度命中即强制绑定该 `model-id`。

实测：`user-ids: [alice] → sa-backup`，alice 的请求 `rag_model_route_total{route_status="sticky", model_id="sa-backup"}` 计数 +1（门禁③）。

### 4.4 与限流 / A-B 实验的关系

顺序：**A/B 染色（P22）→ 模型路由（P28）→ 模型调用 → 限流（P12 在网关 HTTP 层）**。
路由只决定“用哪个模型”，不改检索、工具、会话逻辑，因此与既有能力正交。

## 5. 熔断器语义

`ModelCircuitBreaker` 以 `(engine, modelId)` 为 key，状态机：

```text
CLOSED --连续失败≥threshold 或 窗口失败率≥rate--> OPEN
OPEN --经过 openSeconds--> HALF_OPEN
HALF_OPEN --连续成功≥halfOpenProbes--> CLOSED
HALF_OPEN --任意失败--> OPEN
```

| 状态 | stateCode | 导出值 | 行为 |
|---|---|---|---|
| `CLOSED` | 0 | `rag_model_circuit_state=0` | 正常放行 |
| `HALF_OPEN` | 1 | `=1` | 放行探测流量 |
| `OPEN` | 2 | `=2` | 路由跳过；若无可选端点则降级 |

状态迁移产生 `ModelCircuitEvent`，由 `ModelRouteAuditListener` 落审计、`ModelCircuitAlertListener`（网关侧）生成 P25 工单。

### 5.1 自动降级与回切

- 调用失败（异常或耗时 > `breaker.timeout-ms`）→ `onFailure` → 本次请求立即用 `decideFallback(engine, 失败模型)` 选备用模型重试一次；
- 备用选择：排除失败模型后按 **健康 + 熔断放行 + 权重** 选；无候选时按 priority 兜底；
- 主模型进入 HALF_OPEN 后，下一次请求恢复正常路由；探测成功则 CLOSED，自动回切。

实测（门禁④）：`sa-flaky`（死端口 11999）连续 3 次失败 → `circuit_state=2`、审计 `CIRCUIT_OPEN`、工单 `MODEL_CIRCUIT_OPEN`；改回真实地址并等待 12s → `CIRCUIT_HALF_OPEN` → 两次成功 → `CIRCUIT_CLOSE`，`circuit_state=0`。

## 6. 双引擎隔离

- 池按引擎分键：`pools.spring-ai-alibaba`、`pools.self-built`；
- 熔断器 key 含引擎：同一 `model_id` 在两侧是两个独立熔断器；
- 指标标签 `engine_mode` 区分；
- Spring AI 侧通过 `SpringAiChatModelProvider` 返回 `RoutingChatModel`；自研侧通过 `@Primary RoutingModelGateway` 包装 `OpenAiCompatModelGateway`。

实测（门禁②）：`engine-mode=self-built` 下把 `sb-flaky` 打到 OPEN（`state=2`），同一时刻 `sa-flaky/sa-main/sb-main` 均为 `0`。

## 7. 健康探测

- `ModelPoolRegistry` 每 5s 扫描一次（`@Scheduled(fixedDelay=5000)`），对“距上次探测 ≥ health-interval”且 `health-check=true` 的端点发 `GET {base-url}/models`（5s 超时）；
- 结果写 `healthMap`：`UP` / `DOWN` / `UNKNOWN`，DOWN 时写审计 `HEALTH_DOWN`；
- `rag_model_health{model_id,engine_mode}`：UP/UNKNOWN=1，DOWN=0；
- 手动触发：`POST /internal/model-pool/probe`（把 `lastProbeAt` 归零后立即探测）。

> 注意：健康探测只影响“是否参与常规分流”，DOWN 端点仍可被手动/标签指定（便于排障）。

## 8. 运维接口

所有接口位于 `/internal/model-pool/**`，由 `InternalAuthFilter` 校验 `X-Internal-Token`；手动切流额外要求 `operator` 用于审计留痕。

### 8.1 池视图

```powershell
$h = @{ 'X-Internal-Token' = 'rag-internal-2026' }
Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/list' -Headers $h | ConvertTo-Json -Depth 6
```

返回：`enabled`、`healthIntervalSeconds`、`manual`（当前手动覆盖）、`pools`（每引擎端点 + health + weight + circuit）。

### 8.2 手动切流

```powershell
$body = @{ engine='spring-ai-alibaba'; modelId='sa-backup'; operator='ops-zhang'; reason='主模型抖动，手动切备' } | ConvertTo-Json
Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/internal/model-pool/manual-switch' -Headers $h -ContentType 'application/json' -Body $body
# 清除覆盖：modelId 传空字符串
```

手动覆盖优先于标签与权重，直到被清除或进程重启（内存态）。

### 8.3 审计查询

```powershell
Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/audit' -Headers $h | ConvertTo-Json -Depth 5
```

事件类型：`CIRCUIT_OPEN` / `CIRCUIT_HALF_OPEN` / `CIRCUIT_CLOSE` / `MANUAL_SWITCH` / `HEALTH_DOWN`；记录 `engine_mode`、`model_id`、`detail`、`trace_id`、`create_time`。

### 8.4 立即探测

```powershell
Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/internal/model-pool/probe' -Headers $h | Out-Null
```

## 9. 指标字典

| 指标（Prometheus） | 类型 | 标签 | 含义 |
|---|---|---|---|
| `rag_model_route_total` | Counter | `model_id, model_provider, engine_mode, route_status` | 路由决策次数；`route_status` ∈ ok/sticky/manual/fallback/degraded/disabled/default |
| `rag_model_call_total` | Counter | `model_id, engine_mode, outcome(success/failure)` | 模型调用结果 |
| `rag_model_call_duration_seconds` | Histogram | `model_id, engine_mode` | 模型调用耗时（含 P95 分位） |
| `rag_model_circuit_state` | Gauge | `model_id, engine_mode` | 0=CLOSED，1=HALF_OPEN，2=OPEN |
| `rag_model_health` | Gauge | `model_id, engine_mode` | 1=UP/UNKNOWN，0=DOWN |

与 P27 的 `rag_agent_*` 指标互补：`rag_agent_*` 描述“引擎一次运行”，`rag_model_*` 描述“模型一次调用”，不重复计数。

### 9.1 常用 PromQL

```promql
# 各模型分流占比
sum by (model_id, route_status) (rate(rag_model_route_total[5m]))
# 模型 P95 耗时
histogram_quantile(0.95, sum by (le, model_id) (rate(rag_model_call_duration_seconds_bucket[5m])))
# 模型错误率
sum by (model_id) (rate(rag_model_call_total{outcome="failure"}[5m]))
  / sum by (model_id) (rate(rag_model_call_total[5m]))
# 处于熔断的模型
rag_model_circuit_state == 2
```

## 10. 看板与告警

### 10.1 Grafana

看板 `rag-agent-dual-engine`（`http://127.0.0.1:13000/d/rag-agent-dual-engine`）在 P27 基础上追加 4 个面板：

| 面板 | 查询要点 |
|---|---|
| 模型路由分布（按模型/状态） | `sum by (model_id, route_status) (rate(rag_model_route_total[5m]))` |
| 模型调用 P95（按模型） | `histogram_quantile(0.95, ... rag_model_call_duration_seconds_bucket)` |
| 熔断与健康状态 | `rag_model_circuit_state`、`rag_model_health` |
| 模型健康探测 | `rag_model_health` 时间序列 |

### 10.2 Prometheus 告警（`deploy/observability/prometheus/rag-agent-alerts.yml`，组 `rag-model-pool`）

| 告警 | 表达式 | for | 级别 |
|---|---|---|---|
| `ModelCircuitOpen` | `max by (model_id, engine_mode) (rag_model_circuit_state) >= 2` | 30s | critical |
| `ModelHealthDown` | `min by (model_id, engine_mode) (rag_model_health) == 0` | 1m | warning |
| `ModelP95LatencyHigh` | P95 > 60s | 2m | warning |
| `ModelFallbackBurst` | `rate(rag_model_route_total{route_status=~"fallback|degraded"}[5m]) > 0.5` | 5m | warning |

熔断事件同时由 `ModelCircuitAlertListener` 直接生成 P25 告警工单（`triggerRule=MODEL_CIRCUIT_OPEN`），工单 `links.metrics` / `links.dashboard` 指向 Prometheus 与 Grafana。

```powershell
# 重载规则（prometheus 启动参数含 --web.enable-lifecycle）
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:19090/-/reload'
# 查看规则组
(Invoke-RestMethod 'http://127.0.0.1:19090/api/v1/rules').data.groups | ForEach-Object { $_.name + ' -> ' + (($_.rules.name) -join ',') }
```

## 11. 日志与链路

MDC 三个键写入日志 pattern：

```text
[eng=spring-ai-alibaba tool= appr= snap= mdl=sa-main rte=ok]
```

- `mdl`：本次调用命中的 `model_id`；
- `rte`：路由状态（ok/sticky/fallback/...）；
- 同一 `traceId` 贯穿 `ChatService → AgentFacade → RoutingChatModel → SpringAiAlibabaAgentEngine`，可按模型过滤整条链路。

## 12. 回滚

| 层级 | 操作 | 影响 |
|---|---|---|
| 软回滚（首选） | Nacos `rag.model.route.enabled=false` | 路由层直通原单模型，4s 内生效，进程不重启 |
| 局部回退 | 清空 `pools`、删除路由 Bean 条件 | 仅保留单模型 |
| 代码回滚 | `git revert <P28 commit>` | 回到 P27 基线 `f92847d`，双引擎与可观测保留 |
| 观测侧 | 删除 `rag-model-pool` 告警组、移除 4 个面板 | 不影响既有 Agent 指标 |

> 关闭路由开关后：`SpringAiChatModelProvider.get()` 返回原 `defaultModel()`；`RoutingModelGateway` 委托原 `OpenAiCompatModelGateway`。熔断器与健康探测仍在内存中但不再影响调用。

## 13. 风险与边界

1. **单机熔断**：熔断状态是本进程内存态，集群多节点不共享；节点间状态可能不一致。若需全局熔断，后续可接 Redis 共享状态（P28 未做）。
2. **手动覆盖不持久**：`manual-switch` 只写内存，重启失效；需长期生效请改 Nacos 的 `sticky` 或权重。
3. **健康探测依赖 `/models`**：部分云端 OpenAI 兼容服务不实现该端点，会误判 DOWN；此类端点应设 `health-check: false`。
4. **超时阈值单一**：`breaker.timeout-ms` 同时作为读超时与“慢调用判失败”阈值，长文生成场景需调大。
5. **备用重试一次**：失败后只重试一次备用，不做多轮链式重试，避免放大延迟。
6. **审计表增长**：`rag_model_route_event` 只增不删，需按运维周期归档（当前无自动清理）。

## 14. 验证记录（2026-11-26）

| 门禁 | 结论 | 证据 |
|---|---|---|
| ① 配置热生效 | ✅ | 新增模型 1466ms 生效；`enabled=false` 直连原模型 |
| ② 双引擎隔离 | ✅ | `sb-flaky` OPEN 时 `sa-*` 全为 0 |
| ③ 权重分流 | ✅ | 70/30 配置下 10 次采样 7/3；sticky 命中 `sa-backup` |
| ④ 熔断+降级 | ✅ | 3 次失败 → OPEN → 备用接管 → 半开 → CLOSE；工单 `MODEL_CIRCUIT_OPEN` |
| ⑤ 指标/链路 | ✅ | 4 类 `rag_model_*` 指标；日志 MDC `mdl=sa-main rte=ok` |
| ⑥ 正交兼容 | ✅ | A/B、缓存、工具、SSE、会话均无回归（E2E） |
| ⑦ 单测+E2E | ✅ | 全量单测（见交付回执）；双引擎 E2E 各 11/11 |

## 15. 运维速查

```powershell
# 1. 看池与熔断
$h=@{'X-Internal-Token'='rag-internal-2026'}
(Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/list' -Headers $h).pools | ConvertTo-Json -Depth 5

# 2. 主模型故障，手动切备
Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/internal/model-pool/manual-switch' -Headers $h -ContentType 'application/json' `
  -Body (@{engine='spring-ai-alibaba';modelId='sa-backup';operator='ops';reason='incident-123'} | ConvertTo-Json)

# 3. 恢复自动路由
Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/internal/model-pool/manual-switch' -Headers $h -ContentType 'application/json' `
  -Body (@{engine='spring-ai-alibaba';modelId='';operator='ops';reason='recover'} | ConvertTo-Json)

# 4. 看审计
Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/audit' -Headers $h | ConvertTo-Json -Depth 5

# 5. 紧急关闭路由（软回滚）
#    Nacos 发布 rag.model.route.enabled=false，等 2s 生效
```
