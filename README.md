# 企业私有知识库 Agent

面向企业私有文档的 RAG 知识库问答平台。以 Spring AI Alibaba 为主 Agent 引擎，自研 ReAct 状态机作为可选备用引擎，通过桥接层统一工具、流式事件与会话模型；检索侧提供向量 + BM25 混合召回、RRF 融合、可插拔排序与二级缓存；工程侧覆盖多租户空间 RBAC、高危工具人工审批、全链路审计、模型池路由熔断、SLO 防护与三套环境容器编排。

- 分支：`feature/springai-alibaba-agent-main`
- 稳定基线：`a77ca1e`（main 为 `b65c475`，未改动）
- 技术栈：JDK 17 / Spring Boot 3.5 / Spring Cloud Alibaba / Spring AI Alibaba / LangChain4j / Milvus / MySQL / Redis / RabbitMQ / Nacos / Sa-Token / Micrometer / Docker Compose

## 1. 项目定位

- **私有部署**：文档、向量、会话、审计数据全部留在内网，不依赖公有云向量库或模型 API。
- **双引擎可切换**：Spring AI Alibaba 负责主线 ReAct 编排，自研状态机负责兜底与可控降级，两者共用工具注册中心、审批链路与会话存储。
- **可运营的 RAG**：检索链路带采样、标注、反馈回流与难例挖掘，质量问题能落到具体 query 与文档。
- **工程闭环**：限流、熔断、SLO、慢查询隔离、优雅停机、启动自检、备份恢复脚本均随仓库提供。

## 2. 能力清单

| 领域 | 能力 | 状态 |
|---|---|---|
| 检索 | Milvus 向量召回 + BM25 关键词召回，RRF 融合（k 默认 60） | 已实现 |
| 检索 | SPI 排序策略扩展、检索结果二级缓存（Caffeine + Redis） | 已实现 |
| 检索 | A/B 检索实验、采样回放、人工标注（三维评分） | 已实现 |
| 检索 | 负反馈回流（赞/无关/幻觉/不完整/文档错误）、难例挖掘与告警工单 | 已实现 |
| Agent | 工具注册中心、参数校验、权限与限流、工具调用审计 | 已实现 |
| Agent | 会话持久化、记忆压缩与 token 预算截断、断连处理 | 已实现 |
| Agent | SSE 流式问答，`meta/chunk/tool_call/tool_result/completion/error` 六类基础事件 | 已实现 |
| Agent | `tool_detail` 工具明细帧（开关控制，默认关闭） | 已实现，端到端实帧未验证 |
| Agent | Spring AI Alibaba 主引擎 + 自研 ReAct 备用引擎，运行时切换与异常回退 | 已实现 |
| 审批 | 高危工具人工审批：创建/列表/详情/修改/撤销/批准/拒绝/回调/审计流水 | 已实现 |
| 审批 | 审批 RBAC 切面、跨租户 403、审批记录关联 session 与 trace | 已实现 |
| 权限 | Sa-Token 认证，多租户逻辑隔离，知识库空间 RBAC（所有者/管理员/编辑/只读） | 已实现 |
| 权限 | 租户配额、全链路脱敏、审计日志 | 已实现 |
| 稳定性 | 模型池路由与熔断、灰度权重、失败降级 | 已实现 |
| 稳定性 | SLO 优先级/QPS/热点 Key 防护、慢查询线程池隔离 | 已实现 |
| 运维 | dev/gray/prod 三套 Compose、分层健康探针、启动自检、优雅停机 | 已实现 |
| 运维 | Nacos 配置变更审计与查询接口、工具调用指标与 Grafana 面板 | 已实现 |
| 运维 | 备份/恢复脚本 | 已实现，全栈恢复演练未完成 |

## 3. 技术栈

| 层次 | 选型 |
|---|---|
| 语言与框架 | JDK 17、Spring Boot 3.5.3、Spring Cloud 2025.0.3、Spring Cloud Alibaba 2025.0.0.0 |
| Agent | Spring AI 1.1.2、spring-ai-alibaba-agent-framework 1.1.2.0、LangChain4j 1.3.0 |
| 检索与存储 | Milvus 2.5.4、MySQL 8.0、Redis 7.4、MinIO、BM25 本地索引 |
| 消息与配置 | RabbitMQ 3.13、Nacos 3.0.2 |
| 分布式事务 | Seata 2.0（服务端）/ 2.5（客户端，默认不启用） |
| 安全 | Sa-Token、BCrypt、租户上下文 + Hibernate `@TenantId` |
| 可观测 | Micrometer、Prometheus、Grafana、MDC traceId/engine/tool 标签 |
| 构建与部署 | Maven 多模块、Flyway、Docker Compose |

## 4. 架构总览

```mermaid
flowchart LR
  C[Web / API Client] --> G[gateway-service :18180]
  G --> A[agent-service :18181]
  G --> K[rag-kb :18182]
  A --> R[rag-service]
  A --> T[agent-toolkit]
  A --> B[ai-bridge]
  R --> M[(Milvus)]
  R --> D[(MySQL)]
  R --> C2[(Redis + Caffeine)]
  K --> Q[(RabbitMQ)]
  K --> O[(MinIO)]
  G -. 配置/开关 .-> N[Nacos]
```

完整分层、链路与 Mermaid 源码见 [docs/architecture.md](docs/architecture.md)。

## 5. 仓库结构

```
backend/
  common-core/      通用实体、错误码、租户上下文、脱敏、SSE 协议
  ai-bridge/        Spring AI 与 LangChain4j 的桥接层、流式事件与模型适配
  agent-toolkit/    工具注册中心、工具切面、会话、审计
  rag-service/      检索、融合、重排、缓存、评测、反馈、诊断
  rag-kb/           文档入库流水线、切片、空间与配额
  agent-service/    AgentFacade、双引擎、ReAct、审批、模型池、SLO
  gateway-service/  认证、路由、限流、SSE 出口、运维接口、Flyway
frontend/          SSE 订阅 SDK 与流式调试面板（无构建依赖）
deploy/             compose（dev/gray/prod）、Dockerfile、Nacos 模板、可观测配置
docs/               架构、接口、部署与运维文档
```

## 6. 本地启动

### 6.1 前置

- JDK 17、Maven 3.9+
- Docker Desktop（Compose v2）
- PowerShell 7（部署与运维脚本）

### 6.2 启动中间件

```bash
docker compose -f deploy/compose/docker-compose.dev.yml up -d
docker compose -f deploy/compose/docker-compose.dev.yml ps
```

默认宿主端口：MySQL `13306`、Redis `16379`、Milvus `19531`、MinIO `19000/19001`、RabbitMQ `15672/25672`、Nacos `18848`、Seata `18091`。

### 6.3 导入 Nacos 配置

```powershell
pwsh -File deploy/scripts/import-nacos-config.ps1 -Env dev -BaseUrl http://127.0.0.1:18848
```

脚本发布三个 dataId（`DEFAULT_GROUP`）：`rag-gateway.yaml`、`rag-agent.yaml`、`rag-kb.yaml`。Nacos 不可达时 `optional:nacos:` 会降级为本地 `application.yml`。

### 6.4 构建与启动

```bash
cd backend
mvn -DskipTests package
java -jar gateway-service/target/gateway-service-1.0.0.jar
```

默认监听 `18180`，本地 `agent.call-mode=local` 时 Agent 在网关进程内执行；需要拆分部署时改为 `remote` 并同时启动 `agent-service`。

### 6.5 登录与首问

```bash
curl -s -X POST http://localhost:18180/api/auth/login \
  -H "Content-Type: application/json" \
  -H "X-Device-Fingerprint: local-dev-001" \
  -d '{"userId":"alice","password":"rag123456"}'
```

响应中的 `data.token` 用于后续请求头 `X-Auth-Token`（不是 Bearer）：

```bash
curl -s -X POST http://localhost:18180/api/chat \
  -H "Content-Type: application/json" \
  -H "X-Auth-Token: <token>" \
  -H "X-Device-Fingerprint: local-dev-001" \
  -d '{"sessionId":1,"message":"公司的报销流程是什么？"}'
```

## 7. 配置与开关

所有开关均支持 Nacos 配置热更新，按请求读取，重启非必需。

| 配置键 | 默认 | 作用 |
|---|---|---|
| `ai.agent.engine-mode` | `spring-ai-alibaba` | 主引擎；`self-built` 切换自研状态机 |
| `rag.agent.spring-ai.fallback-enabled` | `true` | 主引擎异常时自动回退自研引擎 |
| `ai.agent.stream.tool-events-enabled` | `true` | 是否下发 `tool_call` / `tool_result` |
| `ai.agent.stream.tool-detail-enabled` | `false` | 是否追加 `tool_detail` 明细帧 |
| `rag.approval.rbac.enabled` | `true` | 审批接口 RBAC 切面 |
| `rag.approval.audit.enabled` | `true` | 审批审计落库 |
| `rag.nacos.audit.enabled` | `true` | 监听 `rag-gateway.yaml` 并记录配置变更 |
| `rag.slo.enabled` | `true` | SLO 优先级/QPS/热点防护 |
| `rag.tenant.enabled` | `true` | 租户隔离与配额 |
| `rag.model.route.enabled` | `true` | 模型池路由与熔断 |
| `ai.kb.retrieval.cache.enabled` | `true` | 检索二级缓存 |
| `rag.retrieval.evaluation.enabled` | `false` | 检索采样（A/B 与评测） |
| `rag.retrieval.feedback.enabled` | `true` | 负反馈回流 |
| `ai.kb.import.enabled` | `true` | 文档异步入库流水线 |

关闭双引擎中的某一侧示例：

```yaml
ai:
  agent:
    engine-mode: self-built
rag:
  agent:
    spring-ai:
      fallback-enabled: false
```

## 8. 接口分组

| 分组 | 路径前缀 | 说明 |
|---|---|---|
| 认证 | `/api/auth` | 登录、登出、当前用户 |
| 会话 | `/api/sessions` | 创建、列表、消息、删除 |
| 问答 | `/api/chat`、`/api/chat/stream` | 同步问答、SSE 流式问答 |
| 审批 | `/api/approvals` | 创建/列表/详情/修改/撤销/批准/拒绝/回调/审计 |
| 知识库 | `/api/kb` | 文档上传、导入任务、空间与成员、配额 |
| 检索 | `/api/retrieval` | 检索、评测、标注、反馈、A/B |
| 运维 | `/api/health`、`/api/ops`、`/actuator` | 健康、配置审计、指标与探针 |
| 管理 | `/api/tenant`、`/api/slo` | 租户与 SLO 管理 |

接口明细见 [docs/api.md](docs/api.md)。

## 9. 部署

- 三套编排：`deploy/compose/docker-compose.dev.yml`、`docker-compose.gray.yml`、`docker-compose.prod.yml`。
- 一键操作：`pwsh -File deploy/scripts/deploy.ps1 -Env dev -Action up -Build`，支持 `ps/logs/restart/down`。
- 健康探针：liveness = `livenessState,ping`；readiness = `readinessState,db,redis,rag,ping`。
- 优雅停机：收到 SIGTERM 后先置 draining 拒绝新请求与新 SSE，再给活跃流发送 `completion(server_shutdown)`，排空在途任务后注销。Windows 本地无 SIGTERM 时可调用 `/api/ops/deploy/drain` 走同一流程。
- 备份/恢复：`deploy/scripts/backup.ps1`、`deploy/scripts/restore.ps1`，恢复脚本支持 `-DryRun` 与逗号分隔的服务列表。

生产部署细节见 [docs/production-deploy-guide.md](docs/production-deploy-guide.md)。

## 10. 可观测与运维入口

| 入口 | 用途 |
|---|---|
| `GET /api/health` | 聚合 MySQL / Redis / Milvus / MinIO / Ollama 健康状态 |
| `GET /actuator/prometheus` | Micrometer 指标，含工具调用、检索、模型路由、SLO |
| `GET /api/ops/config-audit` | Nacos 配置变更审计（平台管理员） |
| Grafana | `deploy/observability/grafana/rag-agent-dual-engine-dashboard.json` |
| 日志 | MDC 统一输出 `traceId/engine/tool/approval/snapshot/model/route` |

工具指标：`rag_agent_tool_calls_total`、`rag_agent_tool_duration_seconds`、`rag_agent_tool_errors_total`，标签包含 `tool_name`、`engine_mode`、`tenant`、`space`，可按空间筛选。

## 11. 已知边界

- **租户为逻辑隔离**：共享库表 + `tenant_id` 过滤，未做物理分库；跨租户数据依赖应用层与 `@TenantId` 双重约束。
- **SLO 与热点统计为进程内滑窗**：多实例部署时各实例独立计数，平台级阈值存在近似偏差。
- **慢查询隔离是标记式**：首次慢请求仍会执行，命中标记后的同类请求才切到隔离线程池。
- **`tool_detail` 实帧未做端到端验证**：协议、开关、配对逻辑与单测已就绪，默认关闭。
- **熔断器全时序未验证**：半开探测、并发恢复等长时序场景未做专项压测。
- **全栈备份恢复未演练**：脚本与 DryRun 可用，生产数据恢复流程仍需在预发验证。
- **SSE 超时为设计边界**：默认 120s，超时后连接关闭，长任务应走异步任务或审批恢复。
- **存量库 Flyway 校验和漂移**：历史环境 V12/V16 校验和不一致，启动前需 `flyway repair`；新库从 V1 顺序迁移正常。
- **Caffeine 本地缓存不跨实例一致**：多实例下依赖短 TTL 与 Redis 层兜底，不保证强一致。
- **prod 编排未在本机完整实跑**：compose 与配置已提供，生产参数需按实际拓扑调整。

## 12. 快速上手示例

```bash
# 1) 登录
TOKEN=$(curl -s -X POST http://localhost:18180/api/auth/login \
  -H "Content-Type: application/json" -H "X-Device-Fingerprint: demo-001" \
  -d '{"userId":"alice","password":"rag123456"}' | jq -r .data.token)

# 2) 创建会话
SID=$(curl -s -X POST http://localhost:18180/api/sessions \
  -H "Content-Type: application/json" -H "X-Auth-Token: $TOKEN" \
  -H "X-Device-Fingerprint: demo-001" -d '{"title":"demo"}' | jq -r .data.sessionId)

# 3) SSE 流式问答
curl -N http://localhost:18180/api/chat/stream \
  -H "X-Auth-Token: $TOKEN" -H "X-Device-Fingerprint: demo-001" \
  -G --data-urlencode "sessionId=$SID" --data-urlencode "message=总结一下知识库里的制度文档"

# 4) 高危操作触发审批后批准
curl -s -X POST http://localhost:18180/api/approvals/1/approve \
  -H "Content-Type: application/json" -H "X-Auth-Token: $TOKEN" \
  -H "X-Device-Fingerprint: demo-001" -d '{"note":"ok"}'
```

## 13. 贡献说明

- 提交前跑全量单测：`cd backend && mvn test`（当前 1249 例）。
- 新增 SSE 事件必须同步 `SseStreamEvent`、前端 `agentStreamClient.ts` 与文档。
- 新增开关必须写入 `application.yml` 与 Nacos 模板，并在 README 开关表登记。
- 数据库变更只允许新增 Flyway 迁移，禁止修改已应用脚本。
- 提交信息按模块前缀：`feat(web):`、`fix(gateway):`、`docs:`。

## 14. 文档索引

| 文档 | 内容 |
|---|---|
| [docs/architecture.md](docs/architecture.md) | 分层架构、五条核心链路、存储与降级路径、Mermaid 源码 |
| [docs/api.md](docs/api.md) | 接口清单与请求/响应示例 |
| [docs/production-deploy-guide.md](docs/production-deploy-guide.md) | 生产部署、健康探针、备份恢复 |
| [docs/observability/agent-metrics.md](docs/observability/agent-metrics.md) | 指标定义与标签 |

