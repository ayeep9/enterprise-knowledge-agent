# ADR-19：双编排引擎——SpringAI Alibaba 主线 + 自研状态机可选模式

- 状态：已落地（P26，2026-11-24）
- 基线：`feature/springai-alibaba-agent-main`，从 P25 基线 `f8999a1` 同步；main 保持 `b65c475` 不动
- 范围：`backend/agent-service/src/main/java/com/rag/agent/engine/**`、`backend/common-core/.../entity/AgentSnapshotEntity.java`、`backend/common-core/.../repository/AgentSnapshotRepository.java`、Flyway `V14__rag_agent_snapshot.sql`、`backend/agent-service/pom.xml`、两份 `application.yml` 的 `rag.agent.*`
- 不改动：混合检索、文档、权限、审计、限流、A/B 实验、负反馈、诊断告警（P7–P25）任何业务分支；SSE 报文格式、接口路径、错误码

## 1. 背景与目标

P1–P25 的主 Agent 是自研状态机：`MainAgent` 用关键词识别意图（RAG / WEATHER / CHITCHAT / HIGH_RISK），
再手工编排子代理、审批、合成答案，`ReActLoop` 名义上存在但运行时无调用方。这条链路可控、可测，但：

1. 没有真正的 LLM 自主 ReAct 循环，多步工具调用要靠代码堆分支；
2. 工具定义（`rag-service` 的 `Tool`/`ToolRegistry`）与模型 function calling 之间缺一层标准适配；
3. 业界主流的 Spring AI / Spring AI Alibaba 生态无法直接复用（ChatMemory、ToolCallback、图编排）。

P26 的目标是**换编排、不换业务**：引入 Spring AI Alibaba `ReactAgent` 作为默认主线，
自研状态机完整保留为可选引擎；两套引擎共用同一套工具、同一套权限/审批/审计/告警设施，
并支持 Nacos 配置热切换与一键回退。

硬性验收口径（口令 m12337）：默认引擎生效、开关热切换、工具双向兼容、HITL 闭环、
子代理摘要隔离、接口/SSE/前端零改造、双引擎回归与指标区分。

## 2. 决策

**采用「门面 + 双引擎实现」而不是「替换 MainAgent」**：

| 方案 | 结论 | 原因 |
|---|---|---|
| A. 直接用 ReactAgent 重写 MainAgent，删除状态机 | 否决 | P7–P25 的全部门禁、E2E、审批/MQ/告警都挂在状态机上，删除等于推翻基线；回滚只能 revert 大提交 |
| B. 在 MainAgent 内部按 if/else 混写两套推理 | 否决 | 状态机语义（`AgentStateMachine` + Redis 上下文）与 ReactAgent 的 thread 状态互相污染，难测试 |
| **C. `AgentFacade` 统一门面 + 两个 `AgentEngine` 实现** | **采用** | 接口不变（仍返回 `MainAgent.MainAgentResult`），网关/SSE/审批链路零改动；每个引擎可独立测试、独立回退 |

配套决策：

- **配置读 `Environment` 而非 `@RefreshScope` Bean**：Nacos 刷新只更新属性源，门面每请求读一次即可热生效，
  避免重量级 Agent Bean 被反复重建（`AgentEngineSettings`）。
- **高危审批切在引擎入口**（`AgentApprovalAspect` 拦截 `SpringAiAlibabaAgentEngine.run`），
  不修改框架源码、不改 ReactAgent 内部 hook，框架升级只需调整适配层。
- **审批挂起复用既有 `AgentContext` + `HumanApprovalService`**，新增的 `rag_agent_snapshot` 只存 SpringAI 侧会话记忆，
  不替代 `sessions`/`chat_messages`。
- **工具只维护一套定义**：以 `rag-service` 的 `ToolRegistry` 为唯一事实源，`ToolAdapter` 双向转换。

## 3. 组件与职责

```
Gateway ChatService / LocalAgentChatPort / InternalAgentController
                    │  run(traceId,sessionId,userId,query,visibleDocIds[,onToken])
                    v
              AgentFacade  ──读──> AgentEngineSettings（rag.agent.engine-mode，Nacos 热刷新）
              │        │
   spring-ai  │        │ self-built
              v        v
 SpringAiAlibabaAgentEngine        SelfBuiltReActAgentEngine
   │  ReactAgent(ChatModel, tools)      │  MainAgent（原状态机，零改动包装）
   │  ├─ RagSubAgent / WeatherSubAgent  │  ├─ 子代理 / 审批 / 合成
   │  ├─ ToolAdapter → ToolCallback     │
   │  └─ AgentApprovalAspect（HITL）    │
   └──────────────┬─────────────────────┘
                  v
     MainAgent.MainAgentResult（steps 首位插 ENGINE 事件）
```

| 交付物 | 实现 |
|---|---|
| #1 统一门面 | `com.rag.agent.engine.AgentFacade` |
| #2 SpringAI 主线 | `SpringAiAlibabaAgentEngine`（`ReactAgent` + `ReactAgent.builder()`） |
| #3 自研适配 | `SelfBuiltReActAgentEngine`（委托 `MainAgent`，仅做接口对齐） |
| #4 工具双向适配 | `ToolAdapter`（`toSpringAiCallbacks` / `toSpringAiCallback` / `toRagTool`） |
| #5 快照 | `AgentSnapshotEntity` + `AgentSnapshotRepository` + `AgentSnapshotService` + V14 |
| #6 审批切面 | `AgentApprovalAspect` + `HighRiskApprovalCoordinator` + `SpringAiAgentResumeHook` |
| #7 流式桥接 | `SpringAiAlibabaAgentEngine#streamAnswer`（`streamMessages` → 增量去重 → `onToken`） |
| #8 配置与文档 | `rag.agent.engine-mode` 等 6 键、本 ADR、README、Nacos 指南 §30 |
| #9 双引擎 E2E | `scripts/e2e-agent-engine.ps1`（`-Engine spring-ai-alibaba|self-built`） |

## 4. 门面路由与热切换

配置键（`backend/agent-service`、`backend/gateway-service` 两份 `application.yml`，均可被 Nacos 覆盖）：

| 键 | 默认 | 作用 |
|---|---|---|
| `rag.agent.engine-mode` | `spring-ai-alibaba` | 引擎选择；别名 `self-built/self/legacy`、`spring-ai/springai/alibaba` 均被 `normalize` 归一 |
| `rag.agent.spring-ai.enabled` | `true` | 主线总开关；`false` 时全部流量走自研（软回滚） |
| `rag.agent.spring-ai.fallback-enabled` | `true` | 主线运行异常时是否自动回退自研；`false` 时返回明确错误话术，不静默降级 |
| `rag.agent.spring-ai.tools-enabled` | `true` | 是否向模型暴露工具（排查用） |
| `rag.agent.spring-ai.summary-max-chars` | `2000` | 子代理摘要进入主上下文的最大字符数 |
| `rag.agent.spring-ai.stream-timeout-seconds` | `120` | 流式 `blockLast` 超时 |

路由优先级（每次请求实时判定）：

1. `engine-mode=self-built` 或 `spring-ai.enabled=false` → 自研；
2. 主线 `available()` 为假（ChatModel 未就绪）→ 自研，`fallback=true`；
3. 主线执行抛异常且 `fallback-enabled=true` → 自研，`fallback=true`，WARN 日志；
4. 主线执行抛异常且 `fallback-enabled=false` → 返回「Agent 推理失败（SpringAI 引擎）：…」，不降级。

`steps` 首位统一插入 `ENGINE` 事件：`{"engine":"spring-ai-alibaba|self-built","fallback":bool,"mode":"配置值"}`，
审计日志与前端据此识别实际执行引擎，也是 E2E 的断言锚点。

## 5. 主线引擎编排

`SpringAiAlibabaAgentEngine.run(...)`：

1. 建 `AgentContext`（RUNNING）并写 Redis，与自研链路同构，保证审批执行服务能读到；
2. 意图识别复用 `AgentIntentPolicy`（与 `MainAgent` 同一份正则/关键词，已抽公共类，避免两套判定漂移）；
3. `RAG` / `WEATHER` 意图仍先调存量子代理：检索、权限过滤、zero-hit 坏例、P24/P25 埋点全部走原实现；
   子代理只把 ≤`summary-max-chars` 的摘要拼进主上下文（原始切片/工具 JSON 不进入），满足门禁⑤；
4. 主推理 `ReactAgent.builder().name("main-agent").instruction(SYSTEM_PROMPT).model(model).tools(callbacks).build()`；
5. 有 `onToken` 时走 `streamMessages`，无则 `call(UserMessage)`；答案为空时用子代理摘要兜底；
6. 成功 `COMPLETED` + 清理上下文 + `metrics.recordRun(engine, latency, true)`；失败 `FAILED` + `badCase.recordLlmError` 后抛出，由门面决定回退。

`ChatModel` 来源 `SpringAiChatModelProvider`：优先注入容器内 `ChatModel`（`ai-bridge` 提供时），
否则按 `rag.llm.*` 自建 `OpenAiChatModel`。因此 `agent-service` 不强制依赖 `ai-bridge`，
单进程/拆分部署都能跑。

## 6. 工具双向适配（门禁③）

唯一事实源：`com.rag.rag.tool.ToolRegistry`（`knowledge_retrieval` / `weather` / `delete_doc`）。

**方向 A：自研 Tool → Spring AI `ToolCallback`**

- `parameters()`（properties 片段）拼成完整 JSON Schema（`type=object` + `required`）；
- 调用时把 `__userId`、`__visibleDocIds` 注入实参（覆盖模型传入的同名键），权限仍在 `Tool` 实现内部判定；
- 输出按 `rag.agent.tool-output-max-chars` 截断（追加 `…(truncated)`），防上下文爆炸；
- **`isHighRisk()` 的工具默认不暴露给模型**：`delete_doc` 只能走审批链路，杜绝模型绕过 HITL。

**方向 B：Spring AI `ToolCallback` → 自研 `Tool`**

- `toRagTool(callback)` 包装 name/description/inputSchema，`execute` 序列化参数后回调；
- 可注册进 `ToolRegistry`，复用 `ApprovalExecutionService` 与工具审计。

两套引擎因此共享同一份工具定义、同一套审批执行与审计记录；自研引擎的 `MainAgent` 不改一行工具代码。

## 7. HITL：切面 + 快照（门禁④）

```
用户：删除文档 199
  │
  v
AgentApprovalAspect(@Around SpringAiAlibabaAgentEngine.run)
  │ 命中 HIGH_RISK（(删除|删掉|移除)）→ 不进入模型
  v
HighRiskApprovalCoordinator.suspend(...)
  ├─ AgentContext: RUNNING → TOOL_WAIT → WAITING_APPROVAL（Redis）
  ├─ HumanApprovalService.createRequest(taskId,userId,"delete_doc",{docId},"doc#199",reason)
  └─ AgentSnapshotService.savePending(...) → rag_agent_snapshot(status=PENDING_APPROVAL)
  │
  v  返回 approvalId（话术与自研 MainAgent 完全一致）
管理员 POST /api/approvals/{id}/approve
  │
  v
HumanApprovalService.approve → CAS PENDING→APPROVED → executionState=QUEUED → dispatcher
  │
  v
ApprovalExecutionService.doExecute（分布式锁 rag:lock:approval:{id}）
  ├─ 复核 APPROVED+QUEUED，置 RUNNING，载入 AgentContext
  ├─ toolRegistry.get("delete_doc").execute({docId,__userId})
  └─ resumeWithHooks(...) → SpringAiAgentResumeHook.onApproved
        ├─ 快照 status 必须为 PENDING_APPROVAL
        ├─ ReactAgent 续跑：原始问题 + 工具执行结果 → 最终答案
        └─ CAS PENDING_APPROVAL→RESUMED（resume_count+1），返回答案
  │
  v
finalAnswer 落 approvals.final_answer + chat_messages；steps 追加 RESUME 事件
```

拒绝路径：`HumanApprovalService.reject()` CAS→REJECTED 后遍历 `AgentResumeHook.onRejected`，快照置 REJECTED，
会话收到「该操作已被拒绝（理由：…）」，审计留痕。

**快照模型**（`rag_agent_snapshot`，V14）：`task_id` 唯一（=traceId，对齐 `approvals.task_id`）、
`status ∈ PENDING_APPROVAL/APPROVED/REJECTED/RESUMED/EXPIRED`、`messages_json` 存 SpringAI 对话记忆、
`pending_tool/pending_args/approval_id`、`resume_count`、`final_answer`、`version` 乐观锁，
索引 `uk_snapshot_task`、`idx_snapshot_approval`、`idx_snapshot_status`。

幂等与容错：

- 快照 CAS 失败（重复审批/并发恢复）→ 放弃续跑，保留工具已执行事实；
- 续跑抛异常或答案为空 → 只 WARN，最终答案退回「高危操作已执行完成：doc#199。…」，不丢执行结果；
- 自研链路没有快照 → 钩子直接 `Optional.empty()`，行为与 P25 完全一致。

## 8. 流式桥接（门禁⑥）

- 网关 `GET /api/chat/stream` 与 `POST /internal/chat/stream` 均未改路径/帧名；
- 引擎侧 `streamMessages(...)` 可能返回「增量片段」或「累积全文」，`acceptDelta` 统一折算为 delta 再 `onToken.accept`；
- 流式失败且尚未产出任何 token → 回退一次性 `call()`；已有部分输出则保留，避免重复吐字；
- 超时 `stream-timeout-seconds`；客户端断开时 `onToken` 抛异常只记 DEBUG，不中断后续收尾；
- 实测帧序列：`event:delta`（逐 token）→ `event:step`（ANSWER/ENGINE 等）→ `event:done` → `data:[DONE]`，与 P5-C 规范一致。

## 9. 指标与审计（门禁⑦）

`AgentEngineMetrics`（不触碰 P25 诊断指标）：

| 指标 | 标签 | 含义 |
|---|---|---|
| `rag_agent_engine_runs_total` | `agent_engine`, `result=success/failure` | 各引擎请求数 |
| `rag_agent_engine_latency` | `agent_engine` | 各引擎耗时 |

- 引擎标识：`spring-ai-alibaba`、`self-built`、`spring-ai-alibaba-resume`（审批续跑单独计量）；
- 内存快照 `snapshot()` 由 `GET /internal/agent/engine` 暴露（需 `X-Internal-Token`），返回 mode/activeEngine/开关/可用性/分引擎 runs·failures·avgLatencyMs；
- 审计：`steps` 的 `ENGINE` 事件随会话消息落库；`rag_agent_snapshot` 保留引擎类型与审批关联，可追溯。

## 10. 兼容性与回归

| 面 | 结论 |
|---|---|
| 网关接口 / SSE 帧 / 错误码 | 不变（`ChatService` 仅把 `MainAgent` 注入换成 `AgentFacade`） |
| 自研引擎 | `SelfBuiltReActAgentEngine` 直接委托 `MainAgent`，P7–P25 逻辑零改动 |
| 审批 / MQ / 分布式锁 | 复用 `HumanApprovalService`、`ApprovalExecutionService`、`ApprovalTaskDispatcher`，只新增钩子列表参数 |
| 检索 / 权限 / 审计 / 限流 / A/B / 负反馈 / 诊断告警 | 未改业务代码；SpringAI 主线同样调用 `RagSubAgent` 与 `ToolRegistry` |
| 单测 | 1034 通过（P25 基线 986 + P26 新增 48） |
| E2E | spring-ai-alibaba 10/10；self-built 10/10（`scripts/e2e-agent-engine.ps1` 可分别复跑） |

## 11. 备选与取舍

- **为什么不用 Spring AI Alibaba 的 `HumanInTheLoopHook`**：hook 在 ReactAgent 内部执行，审批单与工具调用存在竞态，
  且需要把业务状态塞进框架 state；切面在入口拦截，挂起时模型根本没跑，语义更干净，也不绑定框架版本。
- **为什么把引擎代码放 `agent-service` 而不是新建模块**：Agent 编排与审批、上下文、子代理强耦合，
  新模块会引入循环依赖；`agent-service` 增加 3 个依赖（agent-framework、spring-ai-openai、aop）即可。
- **为什么快照表放 `common-core`、迁移放 `gateway-service`**：项目 Flyway 只在网关模块执行，实体/仓库需被
  `@EntityScan("com.rag.common.entity")` 覆盖；`agent-service` 的 `flyway.enabled=false`，与既有约定一致。

## 12. 风险与边界

1. **模型能力依赖**：主线质量取决于 `rag.llm.model`（当前 qwen3-4b）；工具调用不稳定时门面会回退自研，
   日志 `[AgentFacade] SpringAI 失败，自动回退自研引擎` 是排查入口。
2. **双引擎行为差异**：主线把工具选择交给模型，自研按关键词固定路由；同一问题的 `steps` 结构可能不同，
   但 `reply`、审批单、审计字段契约一致。
3. **快照增长**：每次高危挂起一行，审批结束后置终态但不自动清理；后续可按 `create_time` 归档（未在 P26 实现）。
4. **框架版本**：`spring-ai-alibaba-agent-framework:1.1.2.0` 与 `spring-ai 1.1.2` 对齐；升级需复核
   `ReactAgent.call/streamMessages` 签名（已在 `SpringAiAlibabaAgentEngine` 内集中封装）。
5. **actuator**：P26 时仅暴露 `health`，Micrometer 指标未通过 HTTP 暴露；**P27 已解决**（`health,info,prometheus,metrics`，见 §15）。

## 13. 回滚

| 级别 | 操作 | 影响 |
|---|---|---|
| 软回滚（免重启） | Nacos 设 `rag.agent.engine-mode: self-built` | 下一请求即切自研，容器/进程不动 |
| 总开关 | Nacos 设 `rag.agent.spring-ai.enabled: false` | 主线禁用，全部流量自研 |
| 关闭自动回退 | `rag.agent.spring-ai.fallback-enabled: false` | 主线异常显式报错，便于定位 |
| 代码回滚 | `git revert <P26 commit>` | 回到 P25 `f8999a1`；V14 表可保留（无业务写入） |
| 数据清理 | `DROP TABLE rag_agent_snapshot`（先导出） | 不影响 sessions/approvals/告警工单 |

## 14. 验证记录（2026-11-24）

- 单测：**1035 通过**（common 55 / ai-bridge 83 / agent-toolkit 146 / rag-service 189 / rag-kb 367 / agent-service 92 / gateway 103）；
- 默认引擎 E2E：`scripts/e2e-demo.ps1` 10/10，删除审批 approvalId=90 通过后由 `SpringAiAgentResumeHook` 续跑出最终答案；
- 快照：`rag_agent_snapshot` 行 `status=RESUMED, engine=spring-ai-alibaba, approval_id=90, resume_count=1`；
- 热切换：Nacos 发布 `rag.agent.engine-mode: self-built` → 下一请求 `ENGINE.engine=self-built`，进程 pid 不变；
  改回 `spring-ai-alibaba` → `ENGINE.engine=spring-ai-alibaba`，随后删除该 dataId 恢复原状；
- SSE：`/api/chat/stream` 逐 token `delta` + `step(ANSWER mode=spring-ai)` + `done` + `[DONE]`；
- P25 链路：`/api/kb/diagnose/status`、`/api/kb/diagnose/root-causes`（7 类根因）在两套引擎下均正常；
- 双引擎 E2E（交付物 #9）：`pwsh -File scripts/e2e-agent-engine.ps1 -Engine self-built` 与 `-Engine spring-ai-alibaba` 各 **11/11 PASS**（含各自跑 `e2e-demo.ps1` 10/10，审批 91/92 通过后续跑落库）；
- 双引擎指标运行时证据（`GET /internal/agent/engine`，X-Internal-Token + X-Auth-Token）：
  `{"mode":"spring-ai-alibaba","activeEngine":"spring-ai-alibaba","metrics":{"self-built":{"runs":1,"failures":0,"avgLatencyMs":20600},"spring-ai-alibaba":{"runs":1,"failures":0,"avgLatencyMs":16789}}}`
  —— 两套引擎各自分桶，无失败；切换前后网关 pid 不变（2272），删除 dataId 后回到默认 `spring-ai-alibaba`。

## 15. 可观测指标层（P27，2026-11-25）

### 15.1 决策

指标层与编排层**解耦**：业务代码（`AgentFacade` / `MainAgent` / `SpringAiAlibabaAgentEngine`）零埋点，全部经
`AgentMetricsAspect`（AOP）→ `AgentMetricsService`（Micrometer 门面 + 内存窗口）采集。理由：

1. 框架升级（`spring-ai-alibaba-agent-framework`）只影响切面切点所在的公共签名，不动业务实现；
2. 关闭开关时只需在切面入口短路，即可实现「零 meter、零窗口、零 MDC」的严格零损耗；
3. 双引擎指标天然隔离：`engine-mode` 标签取自门面出口的 `steps[ENGINE].detail.engine`（实际执行引擎），
   而不是配置值——主线异常自动回退时只记 `self-built` 一次，不产生虚假的 `spring-ai-alibaba` 计数。

### 15.2 指标与标签

| Micrometer | Prometheus | 标签 |
|---|---|---|
| `rag.agent.run` | `rag_agent_run_total` | `engine_mode`, `mode`, `outcome` |
| `rag.agent.run.duration` | `rag_agent_run_duration_seconds`（含 `_bucket`） | `engine_mode`, `mode` |
| `rag.agent.tool.calls` | `rag_agent_tool_calls_total` | `tool_name`, `engine_mode`, `outcome` |
| `rag.agent.tool.duration` | `rag_agent_tool_duration_seconds` | `tool_name`, `engine_mode` |
| `rag.agent.approval` | `rag_agent_approval_total` | `approval_status` |
| `rag.agent.snapshot` | `rag_agent_snapshot_total` | `snapshot_status` |
| `rag.agent.engine.switch` | `rag_agent_engine_switch_total` | `from_engine`, `to_engine` |

标签清单与 P26 既有 `AgentEngineMetrics`（内存快照，指标名 `rag_agent_engine_runs_total` / `rag_agent_engine_latency`）**不同名**，
两者并存、互不覆盖：前者供 Prometheus 与看板，后者供 `GET /internal/agent/engine` 的轻量运行时视图；
`engine-mode`（切面实际引擎）与 P26 的 `agent_engine`（引擎内部自记）双轨，可交叉校验无重复计数。

### 15.3 开关与灰度

`rag.agent.metrics.enabled`（默认 `true`）经 `Environment` 实时读取，Nacos 发布即生效、进程不重启；
关闭时切面入口 `if (!metrics.enabled()) return pjp.proceed();`，评估器与 webhook 同时短路。
告警独立开关 `rag.agent.metrics.alert-enabled` 支持「只观测不告警」。

### 15.4 告警联动 P25

`AgentMetricsAlertEvaluator`（gateway，`@Scheduled`）读内存窗口（默认 300s、≥5 样本），超阈值调用
`AlarmTicketService.createOrMerge(RuleFinding)` 开单，规则名 `AGENT_ENGINE_ERROR_RATE` / `AGENT_P95_LATENCY`，
`rootCauseType` 复用 `UNKNOWN`（**不新增枚举值**，避免破坏 P25 `root-causes` 的 7 类断言）。
`AlarmTicketService.view()` 对 `AGENT_*` 工单追加 `links.metrics` 与 `links.dashboard`，与 P25 既有链接兼容（additive）。
Prometheus 规则（`deploy/observability/prometheus/rag-agent-alerts.yml`）触发后经 Alertmanager →
`POST /internal/agent/metrics/alerts` 回到同一开单逻辑。

### 15.5 导出与看板

- `/actuator/prometheus` 开启（`health,info,prometheus,metrics`），公共标签 `application` / `component=agent-engine`；
- `rag.agent.*` 计时器开启 `percentiles-histogram`（p50/p95/p99），供 `histogram_quantile`；
- `MeterFilter` 过滤 `lettuce.` / `rabbitmq.` / `spring.data.repository.` 噪声；
- Grafana 看板 `rag-agent-dual-engine`（8 面板）与数据源、Prometheus 抓取/规则随 `deploy/observability/` 交付，
  单命令起停，命名卷持久化，复用 `rag-agent-net`，不新增匿名卷。

### 15.6 影响与回滚

业务接口、SSE、内部接口契约零变更；无 DDL。回滚优先级：`metrics.enabled=false` → `alert-enabled=false` →
回滚 `management` 暴露配置 → `git revert`（回 `b3a06f7`，双引擎能力保留）。

