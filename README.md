# 企业私有知识库 Agent

面向企业内网的私有知识库问答系统。文档上传后经过解析、切片、向量化和关键词索引，用户用自然语言提问，系统完成检索、重排、工具调用和流式回答；删除文档这类高危动作会先挂起，等人工审批通过后再执行。

项目按“单机可跑、依赖容器化、能力可开关”的方式开发。默认使用 Spring AI Alibaba 的 `ReactAgent` 编排，保留一套自研状态机作为可选引擎和故障回退路径；检索、会话、权限、审计、限流、模型路由、SLO 防护都在网关侧收敛，业务代码不依赖某一家模型服务。

## 能做什么

- 知识库问答：Milvus 向量召回 + BM25 关键词召回，RRF 融合后重排；支持引用片段、无命中提示和多轮会话。
- 文档入库：上传受理与解析入库拆开，RabbitMQ 驱动解析、切片、Embedding、写 Milvus/BM25，失败可重试，彻底失败进死信队列。
- Agent 编排：工具注册中心、子代理上下文隔离、会话持久化、历史压缩、SSE 逐 token 输出、断连取消。
- 高危操作审批：删除类工具不直接暴露给模型，命中后生成审批单并保存执行快照，审批通过再续跑或执行。
- 多租户与空间权限：租户下再分知识库空间，OWNER/ADMIN/EDITOR/READER 四类角色；日志、SSE、导出、审计工单统一脱敏。
- 稳定性：多模型池权重路由与熔断、SLO 阈值、快慢线程池、热点 Key 旁路、租户配额、Sentinel 入口限流。
- 可观测与评测：Micrometer/Prometheus 指标、Grafana 看板、检索采样、人工标注、A/B 报表、用户负反馈回流、异常诊断工单。
- 部署运维：根目录单套依赖编排，`deploy/compose` 下 prod/gray/dev 三套编排，启动自检、分层探针、优雅停机、备份恢复脚本。

## 整体结构

```mermaid
flowchart LR
    U[浏览器 / 前端] -->|HTTP + SSE| G[gateway-service :18180]
    G --> A[agent-service :18181]
    G --> R[rag-service :18182]
    A --> E{AgentFacade}
    E --> S[Spring AI Alibaba ReactAgent]
    E --> B[自研状态机]
    S --> T[ToolAdapter / ToolRegistry]
    B --> T
    T --> K[(知识库检索)]
    T --> W[天气等外部工具]
    K --> M[(Milvus)]
    K --> BM[BM25 索引]
    G --> DB[(MySQL)]
    G --> RD[(Redis)]
    G --> MQ[(RabbitMQ)]
    G --> OBJ[(MinIO)]
    G --> N[Nacos]
```

网关是唯一对外入口，也是本地单体运行时的聚合点：认证、会话、文档、审批、知识库空间、租户、SLO、审计接口都在这里。`agent-service` 负责编排与工具执行，`rag-service` 负责解析、切片、检索和评测。独立进程模式通过 OpenFeign 调用，内部请求带 `X-Internal-Token`；单机模式用 `agent.call-mode=local` 直接走本地 Bean，省去 Nacos 和跨进程依赖。

## 技术栈

| 层次 | 选型 |
| --- | --- |
| 运行时 | JDK 17（Corretto 17.0.19）、Spring Boot 3.5.3、Maven 3.9 |
| 微服务 | Spring Cloud 2025.0.3、Spring Cloud Alibaba、Nacos 3.0.2、OpenFeign、Sentinel、Seata 2.0 |
| Agent | Spring AI 1.1.2、spring-ai-alibaba-agent-framework 1.1.2.0（ReactAgent）、LangChain4j 1.3.0（桥接/工具链） |
| 检索 | Milvus 2.5.4、bge-m3（1024 维）、jieba/HanLP、BM25、RRF、Reranker |
| 存储 | MySQL 8.0、Redis 7.4、MinIO、RabbitMQ 3.13 |
| 可观测 | Micrometer、Prometheus、Grafana、Actuator |
| 文档与迁移 | Apache Tika 3.3.1、Flyway 11.7.2（V1–V18） |
| 前端 | 原生 HTML/CSS/JS 页面 + TypeScript 流式客户端（`frontend/`） |

模型不绑定厂商。聊天和 Embedding 都走 OpenAI 兼容接口，默认指向宿主机 Ollama（`qwen3-4b:latest`、`bge-m3`），也可以换成云端模型或自建网关。

## 关键设计

### 双编排引擎

`AgentFacade` 是统一入口，按 `rag.agent.engine-mode` 选择引擎：

- `spring-ai-alibaba`：默认。`ReactAgent` 负责 ReAct 循环、工具选择和流式输出，工具以 Spring AI `ToolCallback` 暴露；
- `self-built`：原来的 `MainAgent` 状态机，状态为 `IDLE → RUNNING → TOOL_WAIT → WAITING_APPROVAL → COMPLETED/FAILED`，保留它主要是为了可回退和审批链路的确定性。

切换通过 Nacos 配置热刷新，不重建 Bean、不重启进程。Spring AI 引擎不可用或调用异常时，`fallback-enabled=true` 会自动回退到自研引擎；关闭回退则直接返回错误，不静默降级。

两套引擎共用工具注册中心、审批服务、审计、限流和指标。`steps` 的第一条是 `ENGINE` 事件，记录本次实际使用的引擎、是否回退、模型 ID，前端和排障脚本不用猜。

### 桥接层与工具适配

项目里有两层适配，解决的问题不同：

1. **模型接入与编排解耦**：`ai-bridge` 把 Spring AI 的 `ChatModel` 适配成 LangChain4j 的 `ChatModel`/`StreamingChatModel`，让 LangChain4j 的 `AiServices`、工具调用和记忆链可以复用同一套模型客户端；反向也保留 Spring AI 原生调用。桥接层统一处理消息映射、usage、异常翻译、URL 归一化和失败降级。
2. **工具定义双向适配**：业务工具只在 `ToolRegistry` 定义一次（名称、描述、参数 Schema、是否高危），`ToolAdapter` 把它转成 Spring AI 的 `ToolCallback`，也能把 Spring AI 工具转回自研 `Tool`。高危工具默认不进入模型可见列表，避免模型直接触发删除。

这样换编排框架时不用重写工具，换模型时不用改编排。

### RAG 链路

离线入库：

```text
上传受理 -> MinIO 暂存 -> RabbitMQ -> Tika 解析 -> 切片(500 字/重叠 50)
        -> bge-m3 向量化 -> Milvus 写入 -> BM25 索引 -> 任务状态 SUCCESS
```

解析或向量化失败按错误类型重试，重试消息走 TTL 退避队列；不可重试或超过次数进死信队列，管理端可以人工重推。文档去重按内容哈希，重复文件不重复入库。

在线检索：

```text
query -> 缓存(L1 Caffeine / L2 Redis) -> 向量召回 + BM25 召回
      -> 权限过滤 -> RRF/加权融合 -> 内容去重 -> Reranker -> TopK
```

融合策略做成 SPI，内置 `rrf`、`linear-weight`、`raw` 三种，可通过 Nacos 切换；非法配置或策略异常回退 RRF，不让检索中断。缓存 key 里带参数签名、策略签名和实验签名，换策略或换实验不会读到旧结果。

### 会话、流式与审批

- 会话和消息落 MySQL，近期窗口放 Redis；历史超过预算时压缩较早消息，压缩失败不阻断本轮回答。
- SSE 使用 `meta/chunk/tool_call/tool_result/completion/error` 六类基础事件，带 `seq`、`traceId`，分片做节流合并；客户端断开后取消上游推理，避免继续消耗模型。打开 `ai.agent.stream.tool-detail-enabled` 后会额外下发 `tool_detail`（工具名、入参/出参摘要、耗时），默认关闭以免放大前端流量。
- 高危工具命中后，`HighRiskApprovalCoordinator` 把状态切到 `WAITING_APPROVAL`，写入审批单和 `rag_agent_snapshot` 快照。审批通过后用快照续跑，审批被拒则把任务置失败并记录原因。审批单用 `@Version` 乐观锁 + 状态 CAS，重复审批返回 `3003`。
- 审批单支持创建、列表、修改、撤销和回调；审批、驳回、回调走 RBAC 切面（平台/租户管理员），跨租户访问返回 403。每次状态流转写 `approval_audit`，记录操作人、前后状态、`sessionId` 和 `traceId`，审计失败只告警、不阻断审批。
- 工具调用指标（`rag_agent_tool_calls_total` / `rag_agent_tool_duration_seconds` / `rag_agent_tool_errors_total`）带 `tool_name`、`engine_mode`、`tenant`、`space` 标签。`space` 依次取工具入参、请求头 `X-Kb-Id`（写入 MDC）、`docId` 反查 `kb_id`；都取不到记 `unknown`，不影响工具执行。
- 服务停机时先拒绝新请求，再给活跃 SSE 推 `finishReason=server_shutdown`，然后停 MQ 消费者、线程池、注销 Nacos，最后限时退出。

### 权限、租户与脱敏

权限分两层：租户是顶层隔离键，空间是租户内的资源边界。25 张业务表带 `tenant_id`，Hibernate `@TenantId` 自动拼查询条件；知识库、会话、文档入口再用 `TenantGuard` 做一次显式校验，防止漏写条件。平台管理员可以看全租户聚合，租户管理员只看本租户，普通成员只看有权限的空间。

脱敏覆盖日志、SSE 分片、JSONL/CSV 导出、审计工单和告警内容：手机号、身份证、邮箱、银行卡走内置规则，业务特殊字段走 Nacos 下发的自定义正则。SSE 分片按“保留尾部”的方式处理，避免手机号被切在两个 chunk 里漏掉。

需要说清楚的是：这是**逻辑隔离**，不是物理分库，也不是数据库行级安全。原生 SQL 和平台级聚合查询仍需手写租户条件。

### 稳定性

- 模型路由按 `disabled → manual → sticky → 健康且未熔断的权重随机 → priority 降级` 决策，熔断粒度为 `(engine, modelId)`，连续失败或窗口失败率超阈值后切备用，半开探测恢复。
- SLO 规则按“引擎 < 租户 < 空间 < 模型”覆盖，网关入口做 QPS 预检、优先级排队、慢查询池隔离和热点旁路；违规会打 `X-Slo-*` 响应头并生成工单。
- 租户配额覆盖文档数、切片数、会话数、导出次数、模型调用次数，超限返回 `1010`（HTTP 429），达到阈值时合并告警，避免刷屏。
- Sentinel 负责网关入口 QPS 和 Feign 熔断，规则持久化在 Nacos，可整体关闭回到无 Sentinel 的路径。

## 代码结构

```text
backend/
  common-core/       通用响应、异常码、租户/Hibernate 配置、共享实体
  ai-bridge/         Spring AI 与 LangChain4j 的模型桥接、流式协议
  agent-toolkit/     工具注解、注册中心、限流、审计、会话、流式输出
  rag-service/       文档解析/切片/检索/融合/重排/评测
  rag-kb/            知识库空间、导入流水线、缓存、实验、采样、反馈、诊断、难例挖掘
  agent-service/     Agent 引擎、工具执行、审批、模型池路由、会话编排
  gateway-service/   对外 API、认证、SSE、租户、SLO、部署钩子
deploy/
  compose/           prod / gray / dev 三套编排
  docker/            三个服务的 Dockerfile
  nacos-templates/   三套 Nacos 配置模板
  observability/     Prometheus / Grafana 配置
  scripts/           deploy / reset / backup / restore / import-config
frontend/            调试页与 TypeScript 流式客户端
scripts/             本地 E2E、压测、模式切换脚本
docs/                设计说明、ADR、运维手册
```

## 本地运行

### 前置条件

- Docker Desktop 已启动；
- JDK 17、Maven 3.9；
- 宿主机 Ollama 监听 `http://localhost:11434`，至少有 `qwen3-4b:latest` 和 `bge-m3`；
- PowerShell 7（仓库脚本按 PowerShell 写，不依赖 bash）。

### 启动依赖容器

```powershell
cd <项目目录>
docker compose up -d
docker compose ps
```

会起 MySQL、Redis、MinIO、Milvus、RabbitMQ、Seata、Nacos 七个容器，统一挂 `rag-agent-net`，数据落命名卷。Milvus 首次启动要 1–2 分钟，等 healthy 再起服务。

### 启动网关（单进程本地模式）

```powershell
cd backend
mvn -B -DskipTests package
cd gateway-service
java -jar target\gateway-service-1.0.0.jar
```

验证：

```powershell
Invoke-RestMethod http://localhost:18180/api/health
```

`data.status` 为 `UP` 表示 MySQL/Redis/Milvus/MinIO/Ollama 都通；有一项不通会是 `DEGRADED`，看 `services` 里哪项是 `DOWN`。页面在 `http://localhost:18180/`，Swagger 在 `/swagger-ui.html`。

演示账号 `alice` / `bob`，初始密码 `rag123456`，首次登录后建议改密。

### 独立进程模式

需要先有可用的 Nacos，再把 `agent.call-mode` 改成 `remote`，分别启动：

```powershell
java -jar backend\agent-service\target\agent-service-1.0.0-exec.jar
java -jar backend\rag-service\target\rag-service-1.0.0-exec.jar
```

`agent-service` 和 `rag-service` 用的是 classifier 打出的 `-exec.jar`，瘦 jar 没有 `Main-Class`。两个服务都依赖 Nacos 注册与配置，Nacos 不通时会重连后退出，这是预期行为。

### 三套环境编排

`deploy/compose` 下是 prod/gray/dev 三套，项目名、端口段、Nacos 配置集和资源限制都分开。prod 只暴露网关 18180，中间件不映射宿主端口；gray 用 18190；dev 保留 18180/18181/18182 方便调试。首次使用先复制 `.env.*.example` 为 `.env.*` 并改密码，再执行：

```powershell
pwsh -File deploy/scripts/deploy.ps1 -Env dev -Action up
```

prod 编排的项目名是 `rag-agent-prod-env`，故意和根目录基础编排的 `rag-agent-prod` 区分，避免 `docker compose up` 把开发机上的基线容器接管重建。

## 常用开关

| 配置 | 默认 | 作用 |
| --- | --- | --- |
| `rag.agent.engine-mode` | `spring-ai-alibaba` | 切 `self-built` 回自研状态机 |
| `rag.agent.spring-ai.enabled` | `true` | Spring AI 引擎总开关 |
| `rag.agent.spring-ai.fallback-enabled` | `true` | 主线异常是否自动回退 |
| `rag.model.route.enabled` | `true` | 关掉后直连单模型 |
| `rag.slo.enabled` | `true` | 关掉后退回无 SLO 拦截 |
| `rag.tenant.enabled` | `true` | 关掉后退回空间权限，`tenant_id` 数据保留 |
| `rag.tenant.desensitize.enabled` | `true` | 单独关闭脱敏 |
| `ai.kb.import.enabled` | `true` | 关闭异步导入，回到同步上传 |
| `ai.kb.retrieval.cache.enabled` | `true` | 关闭检索缓存 |
| `rag.retrieval.evaluation.enabled` | `false` | 打开检索采样（默认关闭） |
| `rag.retrieval.feedback.enabled` | `true` | 关闭用户反馈回流 |
| `rag.diagnose.enabled` | `true` | 关闭诊断定时任务 |
| `rag.mining.enabled` | `true` | 关闭难例挖掘 |
| `rag.deploy.startup-check.enabled` | `true` | 关闭启动自检 |
| `rag.deploy.graceful-shutdown.enabled` | `true` | 关闭优雅停机 |
| `ai.agent.stream.tool-detail-enabled` | `false` | 打开后 SSE 追加 `tool_detail` 帧 |
| `rag.approval.rbac.enabled` | `true` | 关闭审批 RBAC 切面，回到仅登录校验 |
| `rag.approval.audit.enabled` | `true` | 关闭审批流转审计 |
| `rag.nacos.audit.enabled` | `true` | 关闭 `rag-gateway.yaml` 变更审计 |

大部分键在 Nacos 的 `rag-gateway.yaml` / `rag-agent.yaml` 里，改完下一次请求生效；涉及线程池、连接池的键需要重启。

## 接口分组

| 前缀 | 内容 |
| --- | --- |
| `/api/auth` | 登录、登出、当前用户、改密 |
| `/api/docs`、`/api/recycle` | 文档上传/列表/删除、回收站恢复/彻底删除 |
| `/api/kb/import` | 批量导入、任务查询、失败重推 |
| `/api/kb/spaces` | 空间、成员、角色、配额 |
| `/api/kb/retrieval-cache` | 缓存命中率、失效、预热 |
| `/api/kb/fusion-strategy` | 融合策略查询与切换 |
| `/api/kb/experiment` | A/B 实验配置 |
| `/api/kb/evaluation` | 评估任务、样本、标注、报表 |
| `/api/kb/feedback` | 用户反馈提交 |
| `/api/kb/diagnose` | 诊断结果、告警工单 |
| `/api/kb/mining` | 难例挖掘、SFT 导出、重索引 |
| `/api/chat`、`/api/sessions` | 同步问答、SSE、会话历史 |
| `/api/approvals` | 审批创建/列表/详情/修改/撤销/批准/拒绝/回调，审计流水 |
| `/api/tenant`、`/api/audit` | 租户管理、全局审计与导出 |
| `/api/slo` | SLO 总览、规则、慢查询、热点 Key |
| `/api/ops/deploy` | 停机演练、运行态 |
| `/api/ops/config-audit` | `rag-gateway.yaml` 变更历史（平台管理员） |
| `/internal/*` | 服务间接口，需 `X-Internal-Token` |

统一响应是 `{code,message,data}`，`code=0` 成功；SSE 不走这个包装。错误码和字段细节见 [`docs/api.md`](docs/api.md)。

## 测试与脚本

```powershell
cd backend
mvn -B test
```

当前测试集约 1200 个用例，覆盖公共模块、桥接、工具、检索、知识库、Agent 和网关。运行完整测试需要本地依赖可用；只跑某个模块用 `mvn -pl agent-service -am test`。

端到端脚本：

```powershell
pwsh -File scripts/e2e-demo.ps1
pwsh -File scripts/e2e-agent-engine.ps1 -Engine spring-ai-alibaba -SkipDemo
pwsh -File scripts/e2e-agent-engine.ps1 -Engine self-built -SkipDemo
```

`e2e-demo.ps1` 覆盖登录、上传、问答、审批、回收站；`e2e-agent-engine.ps1` 覆盖引擎切换、检索断言、审批续跑和 Nacos 回滚。天气用例依赖 Open-Meteo，外网不通时会失败，其余用例不受影响。

## 已知边界

- 多租户是共享库的逻辑隔离，平台级 SQL 仍要手写 `tenant_id` 条件；老 token 没有租户字段时按默认租户处理。
- 检索缓存只在 classpath 含 `rag-kb` 的进程生效。gateway 单进程模式没问题，`rag.call-mode=remote` 时 rag-service 独立进程没有这层缓存。
- SLO 的 P95/P99 窗口在单进程内存里，多个网关实例之间不聚合；跨实例要依赖 Prometheus。
- 慢查询池按“归一化 query”标记，第一次慢请求仍在正常池执行，第二次同 query 才进慢池；不是按 SQL 执行计划自动分类。
- prod 全栈编排和脚本已经提供，但受开发机 7.6 GiB 内存限制，没有在单机上完整跑过 prod 全部服务；镜像构建链和探针逻辑是在 dev 环境验证的。
- 审批快照目前只落终态，没有定时清理；数据量上来后需要补归档任务。
- 工具指标的 `space` 依赖请求头 `X-Kb-Id` 或 `docId` 反查；不经空间上下文直接调工具时只能记 `unknown`，不会猜。
- Windows 没有真正的 SIGTERM，容器内靠 JVM shutdown hook，开发机用 `POST /api/ops/deploy/drain` 模拟同一套停机流程。

## 文档

- [全链路架构说明（绘图用）](docs/architecture-diagram.md)
- [技术复盘与故障记录](docs/technical-review.md)
- [生产部署指南](docs/production-deploy-guide.md)
- [Docker 隔离说明](docs/docker-isolation.md)
- [Nacos 运维](docs/nacos-container-guide.md)
- [模型池与路由](docs/model-pool-and-routing.md)
- [多租户隔离](docs/multi-tenant-isolation.md)
- [SLO 与慢查询](docs/slo-operations.md)
- [可观测指标](docs/observability/agent-metrics.md)
- [接口文档](docs/api.md)
- [ADR 目录](docs/adr/)
- [P29 缺陷修复说明](docs/p29-defect-fixes.md)

## P29 配置开关速查

| 变量 | 默认 | 用途 |
| --- | --- | --- |
| `SEATA_ENABLED` | `false` | 关闭时不连 TC、不代理数据源；开启需配 `SEATA_GROUPLIST`，启动前校验 TC |
| `RAG_EMBEDDING_BASE_URL` | `http://localhost:11434/v1` | Embedding 服务地址，prod 默认走 `host.docker.internal` |
| `RAG_DEPLOY_FAIL_ON_EMBEDDING_MISSING` | `false` | 地址为空时是否拒绝启动 |
| `RAG_DEPLOY_PROBE_TOTAL_TIMEOUT_MS` | `2500` | readiness 依赖探测预算，超时立即 DOWN |
| `MINIO_ENDPOINT` / `SPRING_RABBITMQ_HOST` / `SPRING_RABBITMQ_PORT` | 本地默认值 | 自检与业务共用，容器内必须注入 |

prod 编排给 gateway/agent/kb 统一加 `stop_grace_period: 45s`，与自研 drain 30s 窗口对齐。Flyway V12/V16 已改为幂等 DDL，存量库升级前需 `flyway repair`（详见修复说明）。
