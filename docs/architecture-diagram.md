# 全链路架构说明

这份文档描述系统当前的实际结构，按“画图时怎么摆、箭头为什么这么连”来写。可以据此画分层图、部署图和数据流图，不需要再从代码里反推。

## 1. 系统边界

系统面向企业内网，有三类参与者：

- 员工：上传文档、提问、查看引用、对回答做反馈；
- 空间管理员：管理知识库成员、导入任务、回收站、评估标注；
- 平台/租户管理员：看租户配额、全局审计、告警工单、SLO 和模型路由状态。

外部依赖只有两个方向：OpenAI 兼容的 LLM/Embedding 服务（默认宿主机 Ollama），以及天气工具使用的 Open-Meteo。对象存储、向量库、关系库、缓存、消息队列都在项目自己的容器网络里。

## 2. 分层视图

```mermaid
flowchart TB
    subgraph Access[接入层]
        WEB[Web 页面 / 调试页]
        API[REST API]
        SSE[SSE 流式接口]
    end

    subgraph Gateway[gateway-service]
        AUTH[认证与用户上下文]
        TENANT[租户拦截 / 空间 RBAC]
        SLO[SLO 过滤 / 优先级 / 热点旁路]
        STREAM[SSE 会话注册 / 断连处理]
        AUDIT[审计与脱敏]
        KBAPI[知识库 / 评估 / 诊断接口]
    end

    subgraph Agent[agent-service]
        FACADE[AgentFacade]
        SAI[Spring AI Alibaba ReactAgent]
        SELF[自研 ReAct 状态机]
        TOOLS[ToolRegistry / ToolAdapter]
        APPROVAL[审批协调 / 快照续跑]
        ROUTE[模型池路由 / 熔断]
        MEM[会话上下文 / 记忆压缩]
    end

    subgraph Rag[rag-service + rag-kb]
        INGEST[导入流水线]
        HYBRID[混合检索]
        CACHE[两级检索缓存]
        EVAL[采样 / 标注 / 反馈 / 诊断]
        MINING[难例挖掘 / 重索引]
    end

    subgraph Infra[基础设施]
        MYSQL[(MySQL)]
        REDIS[(Redis)]
        MINIO[(MinIO)]
        MILVUS[(Milvus)]
        MQ[(RabbitMQ)]
        NACOS[(Nacos)]
        PROM[(Prometheus)]
        GRAF[(Grafana)]
    end

    WEB --> API
    WEB --> SSE
    API --> AUTH --> TENANT --> SLO
    SSE --> STREAM
    SLO --> FACADE
    STREAM --> FACADE
    FACADE --> SAI
    FACADE --> SELF
    SAI --> TOOLS
    SELF --> TOOLS
    SAI --> ROUTE
    SELF --> ROUTE
    SELF --> APPROVAL
    SAI --> APPROVAL
    FACADE --> MEM
    TOOLS --> HYBRID
    HYBRID --> CACHE
    KBAPI --> INGEST
    KBAPI --> EVAL
    KBAPI --> MINING
    INGEST --> MQ
    INGEST --> MINIO
    INGEST --> MILVUS
    HYBRID --> MILVUS
    EVAL --> MYSQL
    MINING --> MYSQL
    MEM --> MYSQL
    MEM --> REDIS
    CACHE --> REDIS
    AUTH --> REDIS
    ROUTE --> NACOS
    FACADE --> NACOS
    API --> AUDIT --> MYSQL
    PROM --> GRAF
```

画图时建议把 `gateway-service` 画成最外面的一层，`agent-service` 和 `rag-service` 放在里面；单机 local 模式下三者可以合并成一个 JVM，但逻辑边界不变。

## 3. 组件职责

| 组件 | 主要类 | 职责 |
| --- | --- | --- |
| 统一门面 | `AgentFacade` | 引擎选择、异常回退、`ENGINE` 事件、指标埋点 |
| 主线引擎 | `SpringAiAlibabaAgentEngine` | `ReactAgent` 调用、流式增量、审批后续跑 |
| 可选引擎 | `SelfBuiltReActAgentEngine` | 包装原 `MainAgent`，保留状态机行为 |
| 工具适配 | `ToolAdapter`、`ToolRegistry` | 一份工具定义双向转换；高危工具不暴露 |
| 审批协调 | `HighRiskApprovalCoordinator`、`AgentApprovalAspect` | 命中高危意图后挂起、落快照、生成审批单 |
| 审批接口 | `ApprovalController`、`ApprovalOpsPort`、`ApprovalPermissionAspect`、`ApprovalAuditService` | 审批 CRUD/回调、RBAC、状态流转审计、跨租户 403 |
| 工具明细 | `ToolInvocationAspect`、`AgentMetricsAspect`、`ToolMetricsSink` | 工具入参/出参摘要、耗时、错误类型、租户/空间维度埋点 |
| 配置审计 | `NacosConfigChangeListener`、`ConfigChangeDiffer`、`NacosConfigAuditService` | 监听 `rag-gateway.yaml`、键级 diff、变更审计与查询 |
| 模型路由 | `ModelRouteService`、`ModelCircuitBreaker`、`RoutingChatModel` | 权重选择、粘性、熔断、备用接管 |
| 混合检索 | `HybridRetriever` | 向量 + BM25 召回、权限过滤、融合、重排 |
| 检索缓存 | `RetrievalCacheAspect`、`RetrievalCacheDecorator` | L1/L2 缓存、精准失效、预热、命中率 |
| 导入流水线 | `KbImportPipelineService`、`ImportDocumentConsumer` | 受理、落 MinIO、发 MQ、状态机、重试/死信 |
| 评估闭环 | `RetrievalSampleAspect`、`RetrievalEvaluationService` | 异步采样、标注任务、报表 |
| 负反馈 | `UserFeedbackService` | 五类反馈、门槛判断、回流样本 |
| 诊断 | `DiagnosisScheduler`、`DiagnosisEngine`、`AlarmTicketService` | 窗口聚合、规则、去噪、工单 |
| 难例挖掘 | `HardCaseMiner`、`DatasetExporter` | 四类难例分级、SFT JSONL/CSV、重索引 |
| 租户 | `TenantContext`、`TenantGuard`、`TenantQuotaService` | 上下文、跨租户校验、五类配额 |
| 脱敏 | `SensitiveMasker`、`MaskingSseSink`、`MaskedJsonEncoder` | 日志/SSE/导出/审计统一掩码 |
| SLO | `SloGatewayFilter`、`SloExecutionService`、`SloThreadPoolManager` | 规则解析、QPS、优先级、快慢池、热点 |
| 部署钩子 | `StartupPreCheckService`、`GracefulShutdownManager`、`DependencyProber` | 自检、探针、停机排空 |

## 4. 运行时链路

### 4.1 同步问答

```text
客户端 POST /api/chat
  -> UserContextFilter：token -> userId/tenantId，写 TenantContext + MDC
  -> TenantInterceptor：租户开关、租户状态校验
  -> SloGatewayFilter：QPS、优先级、热点判断，建 SloRequestContext
  -> ChatController -> ChatService.begin()
       校验会话归属、落 user 消息、解析 visibleDocIds
  -> AgentChatPort（local: LocalAgentChatPort；remote: Feign）
  -> AgentFacade.run()
       选引擎 -> ReactAgent/自研状态机
       -> 意图判断：RAG / WEATHER / CHITCHAT / HIGH_RISK
       -> RAG 子代理调用 HybridRetriever
       -> 工具调用经 ToolRegistry，模型路由选择具体模型
  -> ChatService.finish()：落 assistant 消息、记指标、返回 agentSteps
```

`visibleDocIds` 是检索的权限边界，来自当前用户可见文档集合。融合之前先过滤，避免“先召回再过滤”把无权文档带进上下文。

### 4.2 SSE 流式问答

```text
GET /api/chat/stream 或 /internal/agent/stream/chat
  -> SseEmitter 建立，SseSessionRegistry 注册 sessionId/traceId
  -> AgentFacade.run(..., onToken)
       Spring AI：streamMessages 逐 token -> 去重后的 delta
       自研：ReAct 循环的 onToken 回调
  -> SseStreamPacket 封装 meta/chunk/tool_call/tool_result
  -> 开关打开时，按工具 step 配对补发 tool_detail（入参/出参摘要 + 耗时）
  -> MaskingSseSink 脱敏
  -> SseEmitter.send(event)
  -> completion / error / [DONE]
  -> onCompletion/onTimeout/onError：取消上游，注销注册表
```

`seq` 单调递增，前端按 `seq` 去重和排序。脱敏按“尾部保留”策略切分，避免 11 位手机号被拆成两个 chunk 后两边都不匹配。

### 4.3 文档入库

```text
POST /api/kb/import/upload
  -> 批量数/并发数/扩展名/大小/Tika MIME 校验
  -> KbSpaceGuard 解析 kbId（空 -> 个人空间 kb-{user}）
  -> MinIO: kb/{kbId}/{taskId}/{safeFilename}
  -> kb_import_task: UPLOADED + 审计
  -> RabbitMQ rag.kb.import.exchange
  -> ImportDocumentConsumer
       SUCCESS -> 结束
       RETRY   -> TTL 退避队列 -> 回主队列
       DEAD    -> DLX，人工重推
  -> ImportTaskProcessor: PARSING -> CHUNKING -> EMBEDDING -> SUCCESS
```

处理阶段的状态落库，前端查任务而不是等 HTTP 超时。重复消息按 `taskId` 幂等，避免重投把同一文档写两遍。

### 4.4 高危审批与恢复

```text
用户：删除文档 123
  -> 意图识别 HIGH_RISK（删除/删掉/移除 + docId）
  -> 状态 RUNNING -> TOOL_WAIT -> WAITING_APPROVAL
  -> HumanApprovalService.createRequest(taskId, user, delete_doc, {docId}, reason)
  -> rag_agent_snapshot: PENDING_APPROVAL + messages/pending_tool
  -> 返回 approvalId，前端展示审批卡片

管理员 POST /api/approvals/{id}/approve
  -> ApprovalPermissionAspect：非平台/租户管理员 -> 403（TENANT_FORBIDDEN）
  -> 审批单归属校验：tenantId 不一致 -> 403
  -> @Version CAS：PENDING -> APPROVED
  -> 状态 QUEUED，投递 async 线程池或 MQ
  -> ApprovalExecutionService：复核 APPROVED + QUEUED
  -> 加载 AgentContext + 快照
  -> toolRegistry.get("delete_doc").execute()（软删除）
  -> 写审计、更新 executionState=SUCCEEDED
  -> SpringAiAgentResumeHook / 自研 resume hook 续跑，生成最终答复
```

审批单同时支持创建、列表、修改（仅 PENDING）、撤销（CAS 到 `CANCELLED`）和回调；每次状态流转写一条 `approval_audit`（操作人、前后状态、`sessionId`、`traceId`），审计写入失败只告警，不回滚审批。

审批被拒：`REJECTED`，上下文置 FAILED，回调 `onRejected`。上下文丢失：`FAILED` + `APPROVAL_CONTEXT_LOST (3004)`，不执行删除。

### 4.5 检索质量闭环

```text
在线检索
  -> RetrievalCacheAspect（L1 Caffeine -> L2 Redis -> 原方法）
  -> ExperimentAspect（按 kbId 染色，覆盖融合参数）
  -> RetrievalSampleAspect（异步采样，不阻塞检索）
  -> rag_retrieval_sample

人工/自动消费
  -> 评估任务 -> 标注工单 -> 三维评分/坏样本标记
  -> 用户反馈（负反馈达门槛自动回流为样本）
  -> 诊断任务（5 分钟窗口，规则引擎）
  -> 告警工单 / Grafana / 难例挖掘 / SFT 导出
```

切面顺序是有意的：实验切面必须在缓存切面外层，否则缓存 key 算完才知道实验分组；采样切面也必须在缓存切面外层，否则缓存命中时根本不进检索方法，命中率会恒为 0。

### 4.6 工具明细与配置变更审计

```text
工具调用
  -> ToolInvocationAspect（校验/限流/权限）
  -> 成功或失败都生成 ToolCallRecord（traceId/sessionId/tool/耗时/错误类型）
  -> ToolAuditService：异步落 agent_tool_audit
  -> ToolMetricsSink：Micrometer 指标（tool/engine/tenant/space/outcome/error-type）
  -> 结构化日志 [ToolDetail]：入参/出参摘要（300 字符内）

配置变更
  -> Nacos 发布 rag-gateway.yaml
  -> NacosConfigChangeListener（ApplicationReadyEvent 后注册）
  -> ConfigChangeDiffer：YAML 压平 + 键级 diff
  -> NacosConfigAuditService：落 nacos_config_audit（GLOBAL）
  -> GET /api/ops/config-audit 查询新旧值对比
```

`tool_detail` 与 Nacos 监听都放在开关后：指标先于明细帧上线，明细帧默认关闭，避免旧前端或大流量场景被额外帧放大。

## 5. 数据与存储

| 存储 | 放什么 | 说明 |
| --- | --- | --- |
| MySQL | 用户、会话、消息、文档元数据、空间/成员/配额、导入任务、审批、快照、审计、样本、标注、工单、路由事件、慢查询样本 | Flyway V1–V19；业务表统一 `tenant_id`；V19 新增 `approval_audit`、`nacos_config_audit`，`approvals` 增 `session_id` |
| Redis | 登录 token、会话近期窗口、AgentContext、分布式锁、限流计数、热点计数、配额告警去重 | 有 TTL，丢数据可重建 |
| Milvus | 文档切片向量、docId/kbId 标量字段 | 集合 `rag_chunks`，bge-m3 1024 维 |
| MinIO | 原始文档、导入暂存文件 | 桶 `rag-docs`，按 `kb/{kbId}/{taskId}/` 分层 |
| RabbitMQ | 导入任务、审批执行、缓存失效、重试/死信 | 持久化队列，消费端幂等 |
| 本地文件 | BM25 倒排快照 `data/bm25/bm25-index.tsv` | 启动加载，Milvus 可全量重建兜底 |

MySQL 是元数据事实源，Milvus 是向量事实源，MinIO 是原文事实源。删除文档时三者要一致：先软删元数据，再删 Milvus/BM25；索引删除失败置 `CLEAN_FAILED`，由重试任务补删，不能只留 warn。

## 6. 部署视图

```text
                         ┌──────────────────────────────┐
  浏览器 ── 18180 ──────▶ │ gateway-service              │
                         │ 认证/租户/SLO/SSE/知识库 API │
                         └───────┬──────────────┬───────┘
                                 │ Feign        │ local Bean
                         ┌───────▼──────┐  ┌────▼─────────┐
                         │ agent-service│  │ rag-service  │
                         │ 18181        │  │ 18182        │
                         └───────┬──────┘  └────┬─────────┘
                                 └──────┬───────┘
                    rag-agent-net 172.20.0.0/16
     ┌──────────┬──────────┬──────────┬──────────┬──────────┐
     │ MySQL    │ Redis    │ MinIO    │ Milvus   │ RabbitMQ │
     │ 13306    │ 16379    │ 19000/1  │ 19531/92 │ 15672/72 │
     └──────────┴──────────┴──────────┴──────────┴──────────┘
     ┌──────────┬──────────┐        ┌──────────────────────┐
     │ Nacos    │ Seata    │        │ Prometheus 19090     │
     │ 18848/49 │ 18091/91 │        │ Grafana 13000        │
     └──────────┴──────────┘        └──────────────────────┘
```

端口按“宿主端口 -> 容器端口”记：MySQL `13306:3306`、Redis `16379:6379`、MinIO `19000:9000`/`19001:9001`、Milvus `19531:19530`/`19092:9091`、RabbitMQ `15672:5672`/`25672:15672`、Seata `18091:8091`/`17091:7091`、Nacos `18848:8848`/`18849:8080`/`19848:9848`/`19849:9849`/`17848:7848`。

数据卷全部命名：`rag-mysql-data`、`rag-redis-data`、`rag-minio-data`、`rag-minio-cache-data`、`rag-milvus-data`、`rag-rabbitmq-data`、`rag-seata-data`、`rag-nacos-data`。MinIO 镜像声明了 `/data`，不显式挂载会生成匿名卷，所以用 `rag-minio-cache-data` 占位，真实数据仍在 `/minio_data`。

`deploy/compose` 的三套环境：prod 项目名 `rag-agent-prod-env`，只暴露 18180；gray 用 18190；dev 暴露 18180/18181/18182。prod/gray 的中间件不映射宿主端口，服务和中间件都加 CPU/内存上限，日志用 json-file 100MB × 10 轮转。

## 7. 安全链路

```text
请求
  -> token 解析（Redis 会话，校验设备指纹、改密纪元、过期）
  -> TenantContext（tenantId + tenantRole）
  -> 空间权限（KbRbacService，OWNER/ADMIN/EDITOR/READER）
  -> 资源归属（TenantGuard：kb/session/doc 是否属于当前租户）
  -> 业务方法
  -> 审计（agent_tool_audit / kb-space / kb-alarm / model route）
  -> 输出脱敏（日志 %maskedMsg、SSE MaskingSseSink、导出 maskIfEnabled）
```

权限失败统一按业务错误返回，部分接口故意返回 HTTP 200 + `code=1003`，避免调用方通过状态码探测资源是否存在。导出接口额外做 SHA-256 校验，便于确认文件未被篡改。

## 8. 稳定性控制点

| 位置 | 机制 | 失败时 |
| --- | --- | --- |
| 网关入口 | Sentinel QPS、SLO QPS 预检 | 429 / `1013` |
| 线程池 | normal/slow 双池、优先级队列 | 低优先级 `1012`，高优先级直通 |
| 热点 Key | Caffeine + Redis 计数，命中后旁路缓存 | 有缓存返回缓存，无缓存 `1014` |
| 模型调用 | 权重路由 + 熔断 + 备用一次 | 切备用；全熔断返回错误并告警 |
| 检索 | 策略异常回退 RRF、缓存回源 | 降级结果带 `degraded=true` |
| 导入 | MQ 重试 + TTL 退避 + DLX | 任务 DEAD，可人工重推 |
| 审批 | CAS + 分布式锁 + 快照；RBAC 切面 + 审计 | 重复审批 `3003`，上下文丢失 `3004`，越权 `403` |
| 启动 | 8 项依赖自检 + Flyway 版本 | 不就绪或按 `fail-fast` 退出 |
| 停机 | 拒新请求、SSE close 帧、停 MQ/池/注册 | 超时强制退出 |

## 9. 可观测信号

- `rag_agent_run_total{engine_mode,mode,outcome}`、`rag_agent_run_duration_seconds`：引擎维度的请求量、失败量、耗时。
- `rag_agent_tool_calls_total`、`rag_agent_tool_duration_seconds`：工具调用次数与耗时（按 tool/engine/tenant/space/outcome）。
- `rag_agent_tool_errors_total{tool_name,engine_mode,tenant,space,error-type}`：工具失败分类，用于定位某类工具在租户/空间维度的错误率。
- `rag_model_route_total{model_id,engine_mode,route_status}`、`rag_model_call_total{outcome}`、`rag_model_circuit_state`：模型路由与熔断。
- `rag_tenant_quota_usage{tenant_id,quota_type}`、`rag_tenant_cross_tenant_block{source,target}`：配额与越权。
- `rag_slo_breach_total{dim_type,dim_id,reason}`、`rag_slo_pool_active`、`rag_slo_pool_queue`、`rag_slow_query_total`、`rag_hotkey_trigger_total`：SLO 与隔离。
- `rag_retrieval_cache_hit_total` / `rag_retrieval_cache_miss_total`：缓存命中。
- `rag_mining_mined_total{level}`：难例挖掘分级数量。

日志走 JSON encoder，MDC 带 `traceId`、`tenant_id`、`engine`、`model_id`、`route_status`。Grafana 看板按“入口 -> 引擎 -> 模型 -> 检索 -> 租户/SLO”分组，Prometheus 规则组覆盖模型熔断、模型健康、P95、回退突增、SLO 五类。

## 10. 降级与故障路径

| 故障 | 系统行为 | 恢复 |
| --- | --- | --- |
| Spring AI 引擎异常 | 回退自研引擎（`fallback-enabled=true`） | 修模型/工具后切回；指标 `fallback=true` |
| 主模型超时/5xx | 熔断该模型，切备用一次 | 半开探测成功自动关闭熔断 |
| Milvus 不可用 | 健康检查 DOWN，检索报 `5001` | 容器恢复；启动自检不就绪 |
| Nacos 不可用 | 本地缓存配置兜底启动，注册失败重试 | Nacos 恢复后重新注册 |
| RabbitMQ 不可用 | 导入受理失败返回错误；审批走 async | 恢复后重投；DLQ 人工处理 |
| Redis 不可用 | 登录/会话/锁/限流受影响，接口报错 | 恢复后 token 需重新登录 |
| 慢查询堆积 | 慢池排队，超过阈值拒绝低优先级 | 扩容/降级/优化 SQL |
| 停机 | 拒新请求，SSE 推 close，排空 | 重启后探针恢复 |

## 11. 画图建议

- 第一张画**分层图**：接入层、网关层、Agent 层、RAG 层、基础设施层，箭头只画主要调用，不要把每个类都塞进去。
- 第二张画**时序图**：用户提问 -> 网关 -> AgentFacade -> 检索/工具 -> 模型 -> SSE 回传，重点标出权限过滤、缓存、脱敏的位置。
- 第三张画**部署图**：一个 `rag-agent-net` 网络，七个基础容器 + 三个业务进程，标宿主端口和命名卷。
- 第四张画**审批状态图**：`RUNNING -> TOOL_WAIT -> WAITING_APPROVAL -> QUEUED -> RUNNING -> COMPLETED/FAILED`，旁边标快照和 CAS。
- 颜色建议：接入层浅蓝，业务层浅绿，基础设施灰色，异步链路虚线，失败/降级路径红色虚线。

## 12. 选型与理由

| 选型 | 为什么 | 代价 |
| --- | --- | --- |
| Spring Boot 多模块，而不是一上来微服务 | 先保证单机可跑、可演示，再按边界拆进程；local/remote 双模式让拆不拆都能工作 | 模块间依赖要克制，gateway 容易变成聚合点 |
| Nacos 做注册 + 配置 | 配置热刷新、服务发现、灰度规则放在一处；本地文件兜底 | Nacos 本身要运维，配置冲突会直接影响运行 |
| OpenFeign 做内部 RPC | 和 Spring Cloud/Nacos 集成成本低，HTTP/JSON 调试简单，SSE 不受 gRPC 双向流约束 | 性能不如 gRPC，超时/重试要显式关掉避免放大故障 |
| Spring AI Alibaba 做主引擎 | `ReactAgent` 自带 ReAct/工具循环/流式，少维护一套状态机；和 Spring AI `ChatModel`、`ToolCallback` 对齐 | 框架版本升级要复核 API；调试链路比自研长 |
| 保留自研状态机 | 审批、挂起、恢复的行为完全可控，框架异常时可回退 | 两套引擎的 `steps` 结构不同，测试要覆盖两遍 |
| LangChain4j 桥接层 | 复用 LangChain4j 的 `AiServices`/工具链，同时把模型接入收敛到 Spring AI 一处 | 多一层消息/异常/流式适配，URL 和 usage 容易出细节问题 |
| Milvus | 独立向量库，支持标量过滤和较大规模集合，和现有镜像/运维一致 | 多一个中间件，内存占用高，开发机要限 2 GiB |
| BM25 本地文件快照 | 不新增中间件、不改 Schema，143 片启动恢复约 17ms | 只适合万级切片，整份重写；多实例各有一份 |
| RabbitMQ | 导入/审批是任务队列，需要 TTL 退避、DLX、人工重推，量不大 | 不擅长高吞吐日志流；消息积压要监控 |
| JPA + Hibernate `@TenantId` | 项目本来就是 JPA，自动过滤比手写切面可靠 | 原生 SQL 绕过租户过滤，必须人工补条件 |
| Caffeine + Redis 两级缓存 | 本地命中快，Redis 跨实例共享；失效走消息广播 | 两级一致性有窗口，key 设计错了会读到旧策略结果 |
| Micrometer + Prometheus + Grafana | 和 Spring Boot 集成简单，指标/告警/看板一条链 | 高基数标签要克制，租户/模型维度不能无限膨胀 |

## 停机与自检时序（P29 更新）

```
docker stop (SIGTERM, stop_grace_period=45s)
  └─ Spring SmartLifecycle (phase=Integer.MAX_VALUE)
       └─ GracefulShutdownManager: stop-new-sse → drain-sse(finishReason=server_shutdown)
            → stop-mq-consumers → stop-thread-pools → deregister-nacos → drain-inflight
  └─ Tomcat graceful shutdown（等待剩余请求）
  └─ JVM 退出（143）
```

启动自检在 `ApplicationReadyEvent` 后执行 8 项依赖探测（mysql/redis/milvus/minio/rabbitmq/nacos/flyway/config），地址全部来自 Spring Environment（`MINIO_*`、`SPRING_RABBITMQ_*`），探测总预算 `RAG_DEPLOY_PROBE_TOTAL_TIMEOUT_MS`（默认 2500ms）；Seata 开关在容器刷新前由 `SeataEnvironmentPostProcessor` 校验，避免网关进入 CrashLoop。

