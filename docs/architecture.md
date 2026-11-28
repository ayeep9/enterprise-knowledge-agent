# 架构说明

本文是架构图的配套文字稿：先给出可直接渲染的 Mermaid 分层图与链路时序，再按模块、链路、存储、降级与双引擎切换逐项说明。图中的端口、组件名与仓库代码一致，基线 `a77ca1e`。

## 1. 系统边界

系统对内网提供 HTTP/SSE 接口，不依赖公有云。外部依赖只有两类：

- 基础设施：MySQL、Redis、Milvus、RabbitMQ、MinIO、Nacos、Seata（可选）。
- 模型服务：OpenAI 兼容端点（默认本机 Ollama），对话模型与 embedding 模型分开配置。

## 2. 分层架构图

```mermaid
flowchart TB
  subgraph CLIENT[接入层]
    WEB[SSE 调试面板 / 调用方]
    API[OpenAPI 调用方]
  end

  subgraph GATEWAY[gateway-service :18180]
    AUTH[Sa-Token 认证 / 租户上下文]
    RBAC[空间 RBAC / 审批权限切面]
    SLO[SLO 过滤器 / 租户配额 / 热点 Key]
    SSEOUT[SSE 出口 / 脱敏 / 心跳与终态]
    OPS[健康探针 / 配置审计 / 运维接口]
  end

  subgraph AGENT[agent-service :18181]
    FACADE[AgentFacade 引擎路由]
    SAA[Spring AI Alibaba 引擎]
    SELF[自研 ReAct 状态机]
    BRIDGE[ai-bridge 桥接层]
    APPROVAL[高危审批协调器 / 恢复执行]
    POOL[模型池路由 / 熔断]
    MEM[会话记忆 / 压缩 / 快照]
  end

  subgraph RAG[rag-service]
    HYB[HybridRetriever 向量 + BM25]
    FUSION[RRF 融合 / SPI 排序 / 重排]
    CACHE[检索缓存 Caffeine + Redis]
    QUA[采样 / 评测 / 标注 / 反馈 / 难例]
    DIAG[诊断 / 告警工单]
  end

  subgraph KB[rag-kb :18182]
    IMPORT[导入流水线 / 解析 / 切片]
    SPACE[空间 / 成员 / 配额]
  end

  subgraph TOOL[agent-toolkit]
    REG[工具注册中心 / 参数校验 / 限流]
    AUDIT[工具审计 / 指标切面]
    SESS[会话服务]
  end

  subgraph STORE[存储与中间件]
    MYSQL[(MySQL 8.0)]
    MILVUS[(Milvus 2.5)]
    REDIS[(Redis 7.4)]
    MQ[(RabbitMQ 3.13)]
    MINIO[(MinIO)]
    NACOS[(Nacos 3.0)]
  end

  subgraph OBS[可观测]
    PROM[Prometheus]
    GRAF[Grafana]
  end

  WEB --> GATEWAY
  API --> GATEWAY
  GATEWAY --> AGENT
  GATEWAY --> KB
  AGENT --> RAG
  AGENT --> TOOL
  AGENT --> BRIDGE
  BRIDGE --> POOL
  POOL --> LLM[OpenAI 兼容模型端点]
  RAG --> MILVUS
  RAG --> REDIS
  RAG --> MYSQL
  KB --> MQ
  KB --> MINIO
  KB --> MYSQL
  TOOL --> MYSQL
  TOOL --> REDIS
  GATEWAY --> NACOS
  AGENT --> NACOS
  GATEWAY --> PROM
  AGENT --> PROM
  PROM --> GRAF
```

## 3. 模块职责

| 模块 | 端口 | 职责 | 关键类 |
|---|---|---|---|
| `gateway-service` | 18180 | 认证、路由、SLO、租户配额、SSE 出口、审批 RBAC、配置审计、Flyway | `AuthController`、`ChatController`、`ApprovalController`、`SloGatewayFilter`、`SpaceMdcFilter`、`NacosConfigChangeListener` |
| `agent-service` | 18181 | 引擎路由、ReAct、工具调用、审批协调、模型池、会话记忆、SLO 执行 | `AgentFacade`、`SpringAiAlibabaAgentEngine`、`SelfBuiltReActAgentEngine`、`ReActLoop`、`HighRiskApprovalCoordinator`、`ModelRouteService` |
| `ai-bridge` | - | Spring AI 与 LangChain4j 的模型/流式事件适配 | `SseStreamHandle`、`SseAgentStreamAdapter`、`StreamingMaskSupport` |
| `agent-toolkit` | - | 工具注册、切面（校验/权限/限流/审计/指标）、会话持久化 | `ToolRegistry`、`ToolInvocationAspect`、`SessionService` |
| `rag-service` | - | 混合检索、融合、重排、缓存、采样、评测、反馈、难例、诊断 | `HybridRetriever`、`RrfFusionStrategy`、`RetrievalCacheAspect`、`HardCaseMiner` |
| `rag-kb` | 18182 | 文档上传、异步入库、解析切片、空间成员与配额 | `KbImportPipelineService`、`ImportDocumentConsumer`、`KbSpaceService` |
| `common-core` | - | 实体、错误码、租户上下文、脱敏、SSE 协议常量、全局异常 | `ErrorCode`、`TenantContext`、`GlobalExceptionHandler`、`SseStreamEvent` |

## 4. 五条核心链路

### 4.1 同步问答

**入口**：`POST /api/chat`。

1. 网关完成 Sa-Token 校验、租户上下文绑定、空间 RBAC 与 SLO 准入。
2. `AgentFacade.run` 读取 `ai.agent.engine-mode`，选择 Spring AI Alibaba 或自研引擎，并在 `steps` 首位写入 `ENGINE` 事件。
3. 引擎按 ReAct 循环调用工具；工具经 `ToolRegistry` 解析，切面依次做开关、参数、权限、分布式限流、审计与指标。
4. 需要知识时调用 `HybridRetriever`：Milvus 向量召回 + BM25 召回，按 `rrf-k` 融合，经 SPI 排序策略与重排后返回。
5. 答案写入会话消息与审计；模型调用经 `ModelRouteService` 选路，失败按熔断与优先级降级。

**异步节点**：检索采样、工具审计落库、指标上报均为异步或旁路，不阻塞回答。

**降级分支**：主引擎异常且 `fallback-enabled=true` → 自研引擎；模型全部不可用 → 返回模型不可用错误并记录路由事件；Milvus 不可用 → 返回 `5001`，不返回空答案冒充成功。

### 4.2 SSE 流式问答

**入口**：`GET /api/chat/stream`。

```mermaid
sequenceDiagram
  participant C as Client
  participant G as gateway
  participant A as agent-service
  participant L as LLM / Tools

  C->>G: GET /api/chat/stream?sessionId&message
  G->>G: 认证 / 租户 / SLO 准入
  alt call-mode=local
    G->>A: 进程内 MainAgent.runStream
  else call-mode=remote
    G->>A: POST /internal/chat/stream (WebClient)
  end
  A->>L: ReAct 循环（模型 + 工具）
  A-->>G: event: meta
  A-->>G: event: chunk（逐 token）
  A-->>G: event: step（工具/决策）
  A-->>G: event: tool_call / tool_result（开关）
  A-->>G: event: tool_detail（开关，默认关）
  A-->>G: event: completion
  G-->>C: 同名事件透传（delta 统一脱敏）
```

- **事件协议**：`meta`、`chunk`、`tool_call`、`tool_result`、`completion`、`error`，可选 `tool_detail`。
- **脱敏**：所有文本出口经 `StreamingMaskSupport` 做边界脱敏，避免跨 chunk 敏感串漏出。
- **异步节点**：流结束后落库会话消息、写审计、上报耗时。
- **降级分支**：客户端断开 → 取消上游订阅并停止工具执行；服务端停机 → 先置 draining，再给活跃流发 `completion(server_shutdown)`；超过 `sseTimeoutSeconds`（默认 120s）→ 关闭连接，前端按中断处理。

### 4.3 文档入库流水线

```mermaid
sequenceDiagram
  participant U as Client
  participant G as gateway
  participant KB as rag-kb
  participant S as MinIO
  participant Q as RabbitMQ
  participant W as Consumer
  participant M as Milvus

  U->>G: POST /api/kb/documents（multipart）
  G->>KB: 转发上传
  KB->>S: 存原文件
  KB->>KB: 建 kb_import_task(PENDING)
  KB-->>U: 返回 taskId
  KB->>Q: 投递导入消息
  Q->>W: 消费
  W->>S: 下载原文件
  W->>W: Tika 解析 → 切片(size=500, overlap=50)
  W->>W: bge-m3 生成向量
  W->>M: 写入向量
  W->>W: 更新 BM25 索引 / 快照
  W->>KB: task=SUCCESS / FAILED(可重试)
```

- **幂等**：按文件哈希登记，重复上传不重复建切片。
- **异步节点**：解析、embedding、写 Milvus、更新 BM25 全部在消费线程内完成，接口只返回任务号。
- **降级分支**：MQ 不可用 → 任务停留 PENDING 并可由补偿任务重投；解析失败 → task 置 FAILED 并记录原因，不影响其他文档。

### 4.4 工具审批链路

```mermaid
sequenceDiagram
  participant A as Agent
  participant C as Coordinator
  participant D as MySQL
  participant U as Approver
  participant E as Executor

  A->>C: 高危工具调用（delete_doc 等）
  C->>D: 保存快照 savePending
  C->>D: approvals 插入 PENDING（session_id + traceId）
  C-->>A: 返回待审批
  U->>D: approve / reject（RBAC 校验）
  D->>D: CAS PENDING → APPROVED
  U->>D: 写 approval_audit
  D->>E: dispatcher 派发
  E->>D: 恢复快照并执行工具
  E->>D: execution_state=SUCCEEDED / FAILED
```

- **入口**：两个引擎统一经 `AgentApprovalAspect` → `HighRiskApprovalCoordinator`，审批单的 `task_id` 即 traceId，`session_id` 来自当前会话。
- **人工操作**：创建、列表、详情、修改、撤销、批准、拒绝、回调、审计流水；跨租户访问在网关返回 403。
- **异步节点**：批准后由 dispatcher 异步恢复执行，执行结果回写 `execution_state` 与最终答案。
- **降级分支**：快照缺失 → `APPROVAL_CONTEXT_LOST`，不执行并提示重新发起；状态已被并发修改 → `APPROVAL_STATE_CHANGED`；MQ 模式不可用 → 本地执行器接管。

### 4.5 RAG 质量闭环

```mermaid
flowchart LR
  Q[线上 query] --> S[检索采样]
  S --> AB[A/B 实验分组]
  S --> T[人工标注工单]
  T --> SC[三维评分：召回/精准/有用]
  Q --> F[用户反馈：赞/无关/幻觉/不完整/文档错误]
  F --> BAD[bad_cases]
  BAD --> MINE[难例挖掘：零召回/低分/幻觉/AB 分歧]
  S --> MINE
  MINE --> ALARM[诊断与告警工单]
  SC --> EVAL[评测任务 / 回归集]
  ALARM --> FIX[调参 / 重建索引 / 修文档]
  EVAL --> FIX
```

- **采样**：`rag.retrieval.evaluation.enabled` 控制（默认关闭），采样记录落 `rag_retrieval_sample`。
- **反馈**：五类反馈经 `rag.retrieval.feedback.enabled` 回流；低分样本进入难例池。
- **难例分级**：CRITICAL（幻觉或 ≥3 标签）、HIGH（零召回或 2 标签）、MEDIUM（单标签）。
- **异步节点**：挖掘、告警合并、评测执行均为定时或队列驱动。
- **降级分支**：采样关闭时链路整体旁路；工单系统不可用时只落库不派单。

## 5. 存储设计

| 存储 | 关键数据 | 说明 |
|---|---|---|
| MySQL | `documents`、`kb_space`、`kb_space_member`、`kb_import_task`、`sessions`、`agent_session_message`、`approvals`、`approval_audit`、`agent_tool_audit`、`rag_retrieval_sample`、`rag_annotation_*`、`rag_evaluation_task`、`bad_cases`、`rag_alarm_ticket`、`nacos_config_audit` | Flyway V1–V19，仅 gateway 执行迁移 |
| Milvus | 文档切片向量（bge-m3） | 检索时按租户/空间元数据过滤 |
| Redis | 检索缓存、分布式限流计数、热点计数、会话热数据 | 与 Caffeine 组成二级缓存 |
| MinIO | 原始文档、回收站快照 | 按环境独立部署 |
| RabbitMQ | 文档导入、审批执行（可选） | 失败重试 + 任务状态兜底 |
| Nacos | `rag-gateway.yaml`、`rag-agent.yaml`、`rag-kb.yaml` | 配置热更新与变更审计 |

## 6. 流量路径与关键控制点

```
Client → 网关 → 认证 → 租户上下文 → 空间 RBAC → SLO 准入 → 业务路由
       → Agent/RAG → 模型池（路由/熔断） → 工具（校验/限流/审计） → 存储
```

控制点：

1. 入口：Sa-Token、设备指纹、租户头。
2. 准入：优先级（平台管理员 0 / 租户管理员 1 / 成员 2）、QPS、热点 Key。
3. 资源：慢查询线程池与普通线程池隔离。
4. 出口：脱敏、SSE 终态、审计。

## 7. 故障降级路径

| 故障 | 表现 | 降级/处置 |
|---|---|---|
| 主引擎异常 | Spring AI 调用失败 | `fallback-enabled=true` 时切自研引擎，`steps` 记录 ENGINE 切换 |
| 模型不可用 | 路由无健康节点 | 按优先级降级；仍不可用返回模型错误，不伪造答案 |
| 单个模型熔断 | 失败率/连续失败超阈值 | 跳过该模型，半开探测恢复 |
| Milvus 不可用 | 向量检索失败 | 返回 `5001`；不静默退化 |
| Redis 不可用 | 分布式缓存/计数失效 | 退回本地 Caffeine 与进程内计数 |
| MQ 不可用 | 导入/审批执行堆积 | 任务状态保留，补偿重投；审批可切本地执行 |
| Nacos 不可用 | 配置拉取失败 | `optional:nacos:` 降级本地 `application.yml` |
| 停机 | SIGTERM / drain | 拒绝新请求 → 活跃 SSE 收尾 → 排空 → 注销 |

## 8. 双引擎切换逻辑

```mermaid
flowchart TD
  REQ[AgentFacade.run] --> MODE{engine-mode}
  MODE -->|self-built| SELF[自研 ReAct]
  MODE -->|spring-ai-alibaba| ENABLED{spring-ai.enabled 且 ChatModel 可用?}
  ENABLED -->|是| SAA[Spring AI Alibaba]
  ENABLED -->|否| FB{fallback-enabled?}
  SAA -->|运行异常| FB
  FB -->|是| SELF
  FB -->|否| ERR[返回错误]
```

- `ai.agent.engine-mode` 与 `rag.agent.spring-ai.fallback-enabled` 均从 `Environment` 按请求读取，Nacos 修改后新请求生效，无需重启。
- 两套引擎共用：工具注册中心、审批协调器、会话存储、SSE 协议、指标标签（`engine_mode`）。
- 桥接层职责：把 Spring AI 的 `ToolCallback` 与自研 `Tool` 互转，把模型输出统一成 `ReActStep`，保证切换不改变上层协议。

## 9. 绘图说明

- 第 2 节 `flowchart TB` 可直接粘贴到支持 Mermaid 的编辑器（GitHub、Typora、VS Code 插件）渲染成分层架构图。
- 4.2/4.3/4.4 为时序图，适合放在“核心链路”章节；4.5 为质量闭环流程。
- 若需要 PPT/Visio 版本，按 subgraph 边界拆成三列：接入与网关、Agent 与 RAG、存储与可观测，箭头保留图中方向与虚线（配置/异步）语义。



