# ADR-20：多模型资源池与按引擎路由（权重 / 标签 / 熔断降级）

- 状态：已采纳（2026-11-26，P28）
- 关联：ADR-19（双编排引擎）、ADR-15（检索 A/B）、P25（告警工单）、P27（Agent 指标）
- 分支：`feature/springai-alibaba-agent-main`，基线 `f92847d`

## 1. 背景

P26 引入双编排引擎后，模型获取收敛到两个点：

1. Spring AI 侧：`SpringAiChatModelProvider.get()` → `ChatModel`；
2. 自研侧：`ModelGateway`（`OpenAiCompatModelGateway`）→ `chat/chatWithTools/streamChat`。

当时两侧都只支持**单模型直连**（`rag.llm.*`），带来三个问题：

- 模型故障（端口不通、404、超时）直接导致整轮问答失败，没有备用；
- 无法按比例灰度新模型，也无法给特定用户/空间绑定模型；
- 双引擎共用同一份 `rag.llm` 配置，无法分别调参、分别熔断。

P28 要在**不改门面签名、不侵入业务编排**的前提下补齐模型层韧性。

## 2. 决策

在引擎与模型之间插入一层**路由桥接**，用装饰器模式实现：

- Spring AI：`RoutingChatModel implements ChatModel`，包装原 `ChatModel`；
- 自研：`RoutingModelGateway implements ModelGateway`（`@Primary`），包装原 `OpenAiCompatModelGateway`；
- 两者共用 `ModelRouteService`（决策）、`ModelCircuitBreaker`（熔断）、`ModelPoolRegistry`（健康）、`ModelRouteMetrics`（指标）。

关键取舍：

| 决策点 | 选择 | 理由 |
|---|---|---|
| 拦截位置 | 引擎内部取模型处，而非 `AgentFacade` | 门面签名零改动；流式/非流式、双引擎天然覆盖 |
| 配置来源 | Nacos `rag.model.route.*` + 每秒重绑 | 满足 4s 热生效；避免 `@RefreshScope` 重建 Bean 导致连接池抖动 |
| 熔断粒度 | `(engine, modelId)` | 满足双引擎隔离；同一模型在两侧独立熔断 |
| 熔断实现 | 进程内滑动窗口 | 无外部依赖、低延迟；集群全局熔断留待后续（Redis） |
| 备用选择 | 决策时排除失败模型再选一次 | 复用同一套权重/健康/优先级逻辑，无额外状态 |
| 重试次数 | 备用仅重试 1 次 | 防止故障时延迟放大；与 Feign 关闭自动重试的既有约束一致 |
| 手动切流 | 内存覆盖 + 审计 | 运维应急要快；持久化交给 Nacos 权重/标签 |
| 指标命名 | 新前缀 `rag_model_*` | 与 P27 `rag_agent_*` 语义分离，避免重复计数 |

## 3. 备选方案与否决理由

### 3.1 在网关层做模型路由（否决）

网关只看到 HTTP 请求，不知道引擎内部选的是哪个模型；且自研引擎的 `ModelGateway` 调用不经过网关。放引擎内部才能同时覆盖两条链路。

### 3.2 用 Spring Cloud LoadBalancer / 自定义 `ChatModel` Bean 池（否决）

`ChatModel` 是有状态客户端（含 RetryTemplate、连接工厂），按请求切换需要重建，成本高；且自研侧根本不走 `ChatModel`。装饰器 + 端点级客户端缓存更直接。

### 3.3 引入 Resilience4j 熔断（否决）

Resilience4j 的 CircuitBreaker 是“按 name 注册”的全局注册表，做 `(engine, modelId)` 动态维度需要自己管理注册生命周期；而本项目只需要“连续失败 + 窗口失败率 + 半开探测”三条规则，自研 200 行更可控，也避免新增依赖。

### 3.4 熔断状态放 Redis 做全局（暂缓）

会引入跨节点一致性与额外 RT；当前部署是单网关进程 + 单 agent 进程，进程内熔断已能覆盖故障场景。作为已知边界记录（见 §6）。

## 4. 组件与数据流

```text
ChatService
  └─ AgentFacade.run(traceId, sessionId, userId, query, visibleDocIds)
       ├─ ModelRouteContext.set(userId, sessionId, spaceId)
       ├─ self-built  → MainAgent → ModelGateway(RoutingModelGateway)
       │                                 ├─ interceptor.begin(engine)
       │                                 ├─ routeService.decide(engine)
       │                                 ├─ gatewayFor(endpoint).chat(...)
       │                                 ├─ breaker.onSuccess/onFailure
       │                                 └─ 失败 → decideFallback → 重试一次
       └─ spring-ai   → ReactAgent → ChatModel(RoutingChatModel)
                                         ├─ interceptor.begin(engine)
                                         ├─ routeService.decide(engine)
                                         ├─ build(endpoint) → OpenAiChatModel
                                         └─ 失败 → 备用模型重订阅/重试
```

审计与告警旁路：

```text
ModelCircuitBreaker --ModelCircuitEvent--> ModelRouteAuditListener --> rag_model_route_event
                                       --> ModelCircuitAlertListener(gateway) --> P25 AlarmTicket
```

## 5. 决策顺序与不变量

```text
disabled → manual → sticky → (healthy && breaker-allowed) weighted → degraded(priority) → default
```

不变量：

1. `enabled=false` 时**绝不**做健康/熔断判断，直接返回原模型（软回滚必须绝对可靠）；
2. 池为空时返回 `default`，由调用方回落到 `rag.llm.*` 单模型；
3. 手动覆盖只影响路由结果，不改变熔断状态；
4. 熔断 `OPEN` 只影响“常规分流”，手动/标签仍可强制命中（排障需要）；
5. 任何路由异常都不得让请求失败——最差回落到原单模型。

## 6. 后果

### 6.1 正面

- 模型故障自动切备，问答可用性提升；
- 权重灰度 + 标签路由，支持新模型小流量验证与 VIP 绑定；
- 双引擎可独立调参、独立熔断；
- 模型维度指标/日志/审计齐全，可按 `model_id` 追责与排障；
- 全部配置热更新，运维无需重启。

### 6.2 负面 / 边界

- 熔断是进程内状态，多节点不一致；
- 手动覆盖不持久；
- 健康探测假设提供方实现 `GET /models`；
- `timeout-ms` 同时承担读超时与慢调用判定，需按场景调；
- 审计表无自动清理。

## 7. 回滚

1. Nacos `rag.model.route.enabled=false`（4s 生效，零重启）；
2. 清空模型池配置；
3. `git revert <P28 commit>` 回到 `f92847d`；
4. 观测侧移除 `rag-model-pool` 告警组与 4 个面板。

## 8. 验证记录（2026-11-26）

- 门禁①：新增模型 1466ms 生效；开关关闭回退单模型；
- 门禁②：`sb-flaky` OPEN 时 `sa-flaky/sa-main/sb-main` 均 CLOSED；
- 门禁③：70/30 权重 10 次采样 7/3；sticky `alice → sa-backup` 命中；
- 门禁④：3 次失败 → OPEN → 备用接管 → 半开 → CLOSE；P25 工单 `MODEL_CIRCUIT_OPEN`；
- 门禁⑤：`rag_model_*` 4 类指标 + MDC `mdl/rte`；
- 门禁⑥⑦：E2E 双引擎各 11/11，单测全绿。
