# 企业私有知识库 Agent（RAG Agent）

> 一个可本地一键起、容器化隔离的企业私有知识库问答 Agent。
> **双编排引擎（默认 Spring AI Alibaba ReactAgent，自研 ReAct 状态机可选、Nacos 热切换）** + **RAG 混合检索（向量 + BM25 → RRF → Reranker）** + **工具调用（插件式）** + **子代理上下文隔离** + **高危操作 Human-in-the-loop 人工审批** + **多模型池路由（权重/标签/熔断降级）** + **全链路可观测与离线评测**。
>
> 设计冻结规范见 [`docs/design-contract.md`](docs/design-contract.md)；本 README 描述的版本号与端口均以 `backend/pom.xml`、`docker-compose.yml`、`backend/src/main/resources/application.yml` 实读为准。

---

## 生产化落地状态（P1/P2/P3，2026-10-15）

[`docs/review-report.md`](docs/review-report.md) 第三节提出的 10 项生产化建议已全部闭环（其中「镜像版本追赶」为已实测受限、待网络恢复执行）。逐项跟踪见：

| 批次 | 文档 | 覆盖建议 |
|---|---|---|
| P1 | [`docs/prod-p1.md`](docs/prod-p1.md) | ① 身份认证收敛（login/logout/me + `X-Auth-Token`）② 上传校验（扩展名白名单 + Tika MIME 双检 + 大小/空文件）③ 审批并发 CAS（`@Version` 乐观锁，重复/并发 approve 返回 `3003`） |
| P2 | [`docs/prod-p2.md`](docs/prod-p2.md) | ④ 审批执行异步化（`@Async` 线程池 + 状态表 + 轮询）⑤ Flyway 迁移（`ddl-auto=none`，V1/V2）⑥ 工具防护（超时/重试，删除不重试）+ Reranker demo/llm 切换降级 ⑦ 上下文丢失兜底（拒绝执行 + `3004`） |
| P3 | [`docs/prod-p3.md`](docs/prod-p3.md) | ⑧ 分词器抽象（`Tokenizer` 接口，默认 jieba、可切 HanLP）⑨ 删除一致性（发件箱 outbox + 软删除回收站 7 天，V3 迁移） |
| P3-镜像 | [`docs/prod-p3-images.md`](docs/prod-p3-images.md) | ⑩ 镜像版本追赶：metadata 全部可达、blob 下载链仍受限（~40 分钟零进展），**已实测受限、待网络恢复执行**，运行栈维持缓存版全部 healthy |

构建随批次递增至 **Tests run: 103, Failures: 0**（BUILD SUCCESS）。

### 相对初版的新增 / 变更接口

- **认证**：`POST /api/auth/login`（免认证，body `{userId,password}` 必填，BCrypt 校验，返回 64 位 token）、`POST /api/auth/change-password`、`POST /api/auth/logout`、`GET /api/auth/me`；R2-B 起 token 绑定可选设备指纹（`X-Device-Fingerprint`）与登录 IP，服务端 Redis 会话 + 滑动续期；`X-User-Id` 标注 deprecated 兼容回退；客户端 `?userId=` / body `userId` 已移除。
- **审批轮询**：`GET /api/approvals/{id}` 返回 `executionState`（QUEUED/RUNNING/SUCCEEDED/FAILED）与 `finalAnswer/errorMessage/errorCode`；`approve` 改为立即返回 `QUEUED`，最终结果轮询获取。
- **回收站**：`GET /api/recycle`（软删列表）、`POST /api/recycle/{docId}/restore`（恢复）、`POST /api/recycle/{docId}/purge`（彻底删除）。
- **语义变更**：`DELETE /api/docs/{id}` 由物理删除改为**软删除（移入回收站，保留 7 天）**；聊天里的高危删除话术同步改为「已移入回收站」。

完整字段与错误码（含 1004/1005/2004–2007/3003/3004）见 [`docs/api.md`](docs/api.md) 与 Postman 集合。

---

## 双编排引擎（P26，2026-11-24）

P26 把主 Agent 编排从「唯一自研状态机」升级为「门面 + 双引擎」，业务能力（检索、文档、权限、审计、限流、A/B、负反馈、诊断告警）零改动复用：

| 能力 | 实现 |
|---|---|
| 统一门面 | `AgentFacade`：按 `rag.agent.engine-mode` 实时路由，`steps` 首位插 `ENGINE` 事件 |
| 主线引擎 | `SpringAiAlibabaAgentEngine`：Spring AI Alibaba `ReactAgent` + `ChatModel` + `ToolCallback`，流式走 `streamMessages` |
| 可选引擎 | `SelfBuiltReActAgentEngine`：原 `MainAgent` 状态机原样包装，P7–P25 行为不变 |
| 工具双向适配 | `ToolAdapter`：自研 `Tool` ↔ Spring AI `ToolCallback`，高危工具默认不暴露给模型 |
| HITL 快照 | `AgentApprovalAspect` 入口拦截 + `rag_agent_snapshot`（Flyway V14）+ `SpringAiAgentResumeHook` 审批后续跑 |
| 可观测 | `rag_agent_engine_runs_total{agent_engine,result}` / `rag_agent_engine_latency{agent_engine}`；`GET /internal/agent/engine` 运行态 |
| 双引擎验证 | `scripts/e2e-agent-engine.ps1 -Engine spring-ai-alibaba|self-built`；单测 1034 全绿 |

> 一键回退：Nacos 设 `rag.agent.engine-mode: self-built`（免重启）；总开关 `rag.agent.spring-ai.enabled=false`。

---

## 多模型资源池与路由（P28，2026-11-26）

P28 在双引擎与模型之间加一层路由桥接，模型故障不再直接打穿问答：

| 能力 | 实现 |
|---|---|
| 模型池 | `ModelPoolRegistry`：每引擎独立模型列表、权重/优先级、健康探测（默认 30s，`GET {base}/v1/models`） |
| 路由决策 | `ModelRouteService`：`disabled → manual → sticky → 健康+熔断权重随机 → priority 降级` |
| 熔断降级 | `ModelCircuitBreaker`（`(engine,modelId)` 粒度，连续失败/窗口失败率/半开探测）；失败自动切备用一次 |
| 双引擎桥接 | `RoutingChatModel`（Spring AI `ChatModel`）+ `RoutingModelGateway`（自研 `ModelGateway`，`@Primary`） |
| 热配置 | `rag.model.route.*` 走 Nacos，实测 1466ms 生效、进程不重启 |
| 运维接口 | `GET /internal/model-pool/list`、`GET /audit`、`POST /manual-switch`、`POST /probe`（`X-Internal-Token`） |
| 可观测 | `rag_model_route_total{model_id,engine_mode,route_status}`、`rag_model_call_total{outcome}`、`rag_model_call_duration_seconds`、`rag_model_circuit_state`、`rag_model_health` |
| 告警联动 | 熔断 → P25 工单 `MODEL_CIRCUIT_OPEN`；Prometheus 组 `rag-model-pool` 4 条规则；Grafana 追加 4 面板 |
| 审计 | Flyway V15 `rag_model_route_event`（CIRCUIT_OPEN/HALF_OPEN/CLOSE、MANUAL_SWITCH、HEALTH_DOWN） |

> 一键回退：Nacos 设 `rag.model.route.enabled=false`（4s 内直连原单模型）；详见 [`docs/model-pool-and-routing.md`](docs/model-pool-and-routing.md) 与 [`docs/adr/ADR-20-model-pool-routing.md`](docs/adr/ADR-20-model-pool-routing.md)。

---

## 多租户隔离、脱敏与配额（P30，2026-11-26）

P30 在既有空间 RBAC 之上加一层租户顶层隔离，25 张业务表统一追加 `tenant_id`，隔离、脱敏、配额、审计、指标全部租户化：

| 能力 | 实现 |
|---|---|
| 租户上下文 | `TenantContext`（ThreadLocal）+ `TenantInterceptor`/`UserContextFilter` 注入 + MDC `tenant_id`；登录 token 带 `tenantId` |
| 自动隔离 | 25 个实体 `@TenantId` + `TenantIdentifierResolver`（Hibernate 自动过滤 SELECT/填充 INSERT）；`TenantGuard` 对 kb/会话/文档做跨租户兜底校验 |
| 全链路脱敏 | `SensitiveMasker`（手机/身份证/邮箱/银行卡 + 自定义正则）、`SensitiveDesensitizeAspect`、`MaskingSseSink`、`logback-spring.xml` `%maskedMsg`、导出/工单脱敏 |
| 配额管控 | `TenantQuotaService`：文档/分片/会话/导出/模型调用 5 类额度，超限返回 `1010`（HTTP 429），达 80% 生成 P25 工单 |
| 审计总览 | `GET /api/audit/global`（工具/模型路由/挖掘/重索引 4 类事件 UNION）、`GET /api/audit/export`（CSV + SHA-256） |
| 租户管理 | `GET/POST /api/tenant/list|save|quota`、`GET /api/tenant/overview`；平台超管看全租户，租户管理员仅本租户 |
| 指标 | `rag_tenant_quota_usage{tenant_id,quota_type}`、`rag_tenant_cross_tenant_block{source,target}`；P27/P28/P29 指标追加 `tenant` 标签 |
| 数据迁移 | Flyway V17：25 表加 `tenant_id` + 索引 + 默认租户回填；新增 `rag_tenant`；`users.tenant_role` |

> 一键回退：Nacos 设 `rag.tenant.enabled=false`（回退空间权限，`tenant_id` 数据保留）；脱敏单独关 `rag.tenant.desensitize.enabled=false`。详见 [`docs/multi-tenant-isolation.md`](docs/multi-tenant-isolation.md) 与 [`docs/adr/ADR-22-multi-tenant-isolation.md`](docs/adr/ADR-22-multi-tenant-isolation.md)。

## SLO 管控、慢查询隔离与热点熔断（P31，2026-11-26）

P31 把 SLO 阈值管控、快慢线程池隔离、热点缓存熔断、请求优先级调度做成**网关层前置能力**，不侵入问答主链路；关闭开关即回到 P30 行为：

| 能力 | 实现 |
|---|---|
| 多维 SLO 阈值 | `SloRuleEvaluator` 按 引擎 < 租户 < 空间 < 模型 顺序合并 `p95/p99/错误率/QPS/慢阈值`，全部 Nacos 热刷新 |
| 网关拦截 | `SloGatewayFilter`（`@Order(HIGHEST_PRECEDENCE+20)`）：优先级解析、QPS 预检、流量打标、窗口记账、慢采样、违规打标响应头 `X-Slo-*` |
| 快慢线程池隔离 | `PriorityThreadPoolExecutor` + `SloThreadPoolManager`：正常池 / 慢查询池各自并发度与队列，动态扩容，线程名 `slo-normal-*` / `slo-slow-*` |
| 热点熔断 | `HotKeyDetector`（Caffeine 本地窗口 + Redis 共享计数）+ `SloHotkeyBypassCache`：热点旁路返回缓存兜底，无缓存则 `1014` 限流 |
| 请求优先级 | `SloPriorityService`：平台超管 0 > 租户管理员 1 > 普通用户 2；池饱和时低优先级 `1012`（HTTP 429），高优先级直通 |
| 慢查询采样/回放 | `SlowQuerySampler` 有界队列异步落库（含栈快照、脱敏后 query）；平台超管按 traceId 检索并回放，`replay_count` 累加 |
| 运维接口 | `GET /api/slo/overview|rules|pool|hotkey/list`、`GET /api/slo/slow-query/list`、`POST /api/slo/slow-query/replay` |
| 指标 | `rag_slo_breach_total{dim_type,dim_id,reason}`、`rag_slo_request_duration_seconds{tenant_id,kb_id,engine_mode,model_id,priority,slow_flag,hotkey_flag,outcome}`、`rag_slow_query_total`、`rag_hotkey_trigger_total`、`rag_slo_pool_active|queue` |
| 告警联动 | 网关内 `SloAlertEvaluator`（15s）与 Prometheus 规则组 `rag-slo`：`SLO_P95_BREACH`/`SLO_ERROR_RATE`/`SLO_SLOW_RATIO`/`SLO_HOTKEY_STORM`/`SLO_POOL_SATURATION` → P25 工单 |
| 数据迁移 | Flyway V18 `rag_slow_query_sample`（`tenant_id`、`kb_id`、`trace_id`、耗时、栈快照、`replay_count`） |

> 一键回退：Nacos 设 `rag.slo.enabled=false`（不拦截/不进池/不采样/不告警）；可局部关 `hotkey.enabled`/`slow-sample.enabled`/`priority.enabled`/`pool.enabled`。详见 [`docs/slo-operations.md`](docs/slo-operations.md) 与 [`docs/adr/ADR-23-slo-and-slow-query-isolation.md`](docs/adr/ADR-23-slo-and-slow-query-isolation.md)。

## 生产部署：三套编排、优雅停机与分层探针（P32，2026-11-27）

P32 把「本机手工 java -jar」升级为可部署形态，业务主逻辑零改动；所有新增能力都有开关，关闭即回到 P31：

| 能力 | 实现 |
|---|---|
| 三套编排 | `deploy/compose/docker-compose.{prod,gray,dev}.yml`：prod 项目 `rag-agent-prod-env` 仅暴露 gateway 18180，中间件全部内网；gray 18190；dev 18180/18181/18182。每服务 `deploy.resources.limits` + json-file 100m×10 |
| 镜像 | `deploy/docker/Dockerfile.{gateway,agent,rag}` 多阶段构建，运行镜像 JRE 17 + `MaxRAMPercentage=75` |
| 启动自检 | `StartupPreCheckService` + `DependencyProber`：MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos/Flyway/配置 8 项，`fail-fast` 可拒绝启动 |
| 分层探针 | `/actuator/health/{liveness,readiness,startup}`；liveness 不依赖中间件，readiness 聚合自检（5s 缓存） |
| 优雅停机 | `GracefulShutdownManager`：拒新请求 → SSE 推 `finishReason=server_shutdown` → 停 MQ → 停线程池 → 注销 Nacos → 排空（30s 上限）；`POST /api/ops/deploy/drain` 供无 SIGTERM 环境演练 |
| JSON 日志 | `MaskedJsonEncoder`（复用 P30 脱敏）+ 100MB×10×2GB 轮转；MDC `traceId/tenant_id/engine/model` |
| 配置模板 | `deploy/nacos-templates/rag-{prod,gray,dev}.yaml` + `import-nacos-config.ps1`（发布并回读校验） |
| 运维脚本 | `deploy.ps1` / `reset-env.ps1`（`-KeepData`/`-DryRun`）/ `backup.ps1` / `restore.ps1`（SHA-256 校验）；支持 `-Services` 局部操作 |
| 回退 | `rag.deploy.startup-check.enabled=false`、`rag.deploy.graceful-shutdown.enabled=false`、`deploy.ps1 -Action down`、`git revert` |

> 注意：prod Compose 项目名是 `rag-agent-prod-env`，与根基线 `rag-agent-prod` 故意不同，避免 `docker compose up` 接管并重建基线容器。详见 [生产部署指南](docs/production-deploy-guide.md) 与 [ADR-24](docs/adr/ADR-24-production-deployment.md)。

---

## 1. 项目简介

面向企业内网的私有知识问答助手：员工把制度文档（员工手册 / 产品手册 / 运维规范等）上传入库，之后用自然语言提问，系统自动完成「意图路由 → 子代理检索 → 上下文隔离合成 → 流式作答」。除知识库问答外，Agent 还能调用外部工具（如天气），并对**删除文档这类高危动作强制走人工审批**，审批通过后才级联执行。

核心能力：

- **双编排引擎**：默认 **Spring AI Alibaba `ReactAgent`** 主线（原生 ReAct + function calling + 流式），自研状态机 `IDLE → RUNNING → TOOL_WAIT → WAITING_APPROVAL → COMPLETED / FAILED` 完整保留为 `self-built` 可选模式；`rag.agent.engine-mode` 由 Nacos 热刷新，免重启切换，主线异常可自动回退（`rag.agent.spring-ai.fallback-enabled`）。两套引擎共用同一套工具/审批/审计/告警设施，AgentContext 仍持久化到 Redis。详见 [`docs/adr/ADR-19-dual-agent-engine.md`](docs/adr/ADR-19-dual-agent-engine.md)。
- **混合检索**：Milvus 向量召回（bge-m3，1024 维）+ jieba 分词 BM25 关键词召回 → RRF 融合（k=60）→ 精排 Reranker，兼顾语义匹配与关键词命中。
- **子代理上下文隔离**：RAG / 天气子代理各自维护消息缓冲，只把 ≤200 字摘要回灌主代理，检索原文与工具 JSON 不污染主上下文。
- **工具插件式注册**：实现 `Tool` 接口 + `@Component` 即自动进 `ToolRegistry`，新增工具零改动编排层。
- **人工审批（HITL）+ 软删除回收站**：高危工具（`delete_doc`）触发即落 PENDING 审批单、状态机挂起；审批通过用乐观锁 CAS 抢锁后投递线程池**异步执行**，前端轮询 `GET /api/approvals/{id}` 查 `QUEUED/RUNNING/SUCCEEDED/FAILED`；删除已改为**软删除进回收站（保留 7 天）**，可恢复或彻底 purge。
- **认证收敛**：登录签发 `X-Auth-Token`（Redis 存，TTL 24h），服务端解析身份，移除客户端可传的 `?userId=`；`X-User-Id` 仅作 deprecated 兼容回退。
- **可观测与评测**：MDC traceId 全链路日志、MetricsService 聚合指标、bad_cases 坏例登记、离线评测集（recall@k / precision@k / MRR / 幻觉率）。
- **容器隔离生产实践**：独立 Docker Compose 工程（`rag-agent-prod`）、私有网络 `rag-agent-net`（172.20.0.0/16）与全部命名卷（零匿名卷）；MySQL/Redis/MinIO/Milvus/RabbitMQ/Seata 六容器统一入网，业务端口段 18180–18182 与 `kb-*`、`rag-dev-*` 姊妹项目彻底隔离，无端口抢占、无数据交叉（见 `docs/docker-isolation.md`）。

---

## 2. 四层架构

```mermaid
flowchart TB
    subgraph L1[接入层 Access]
        A1[Web 前端 static/index.html]
        A2[REST / SSE API :18180]
        A3[Swagger UI /swagger-ui.html]
    end
    subgraph L2[能力层 Agent & Tools]
        B1[MainAgent 意图路由]
        B2[RagSubAgent 子代理]
        B3[WeatherSubAgent 子代理]
        B4[ToolRegistry 插件式工具]
        B5[HumanApprovalService 人工审批]
    end
    subgraph L3[服务层 Services]
        C1[HybridRetriever 向量+BM25 RRF Rerank]
        C2[DocService 上传解析分片入库]
        C3[ModelGateway OpenAI 兼容 LLM/Embedding]
        C4[SessionService Redis窗口+MySQL持久化]
    end
    subgraph L4[可观测层 Observability]
        D1[TraceFilter traceId/MDC]
        D2[MetricsService 指标聚合]
        D3[BadCaseService 坏例]
        D4[EvalService recall/MRR/幻觉率]
    end
    A1 --> A2
    A2 --> B1
    B1 --> B2 & B3
    B1 --> B4
    B1 --> B5
    B2 --> C1
    B4 --> C1
    C1 --> C2
    C3 -.调用.-> Ollama(host:11434)
    C1 --> VDB[(Milvus :19531)]
    C2 --> OBJ[(MinIO :19000)]
    C4 --> DB[(MySQL :13306)]
    C4 --> RDS[(Redis :16379)]
    B1 -.埋点.-> L4
```

分层说明：

| 层 | 职责 | 主要组件 |
|---|---|---|
| **接入层** | 对前端暴露 REST + SSE，统一 `ApiResponse{code,message,data}` 包装，`X-Auth-Token` 鉴权（`X-User-Id` deprecated 兼容回退） | `controller/*`、`static/index.html`、springdoc |
| **能力层** | Agent 编排核心：意图路由、子代理调度、工具注册、HITL 挂起/恢复 | `service/agent/*`、`service/tool/*` |
| **服务层** | 混合检索、文档全链路、多模型网关、会话记忆 | `service/retrieve/*`、`service/doc/*`、`service/llm/*`、`service/session/*` |
| **可观测层** | traceId 日志串联、指标聚合、坏例登记、离线评测 | `service/obs/*`、`service/eval/*` |

---

## 3. 技术栈与精确版本

> 版本号以 `backend/pom.xml` 实际坐标为准（核实日期 2026-10-14）。标注「官方最新稳定版」的项表示该坐标与 Maven Central / Docker Hub 当时最新稳定线对齐。

### 3.1 后端依赖（`backend/pom.xml`）

| 组件 | 坐标 | 版本 | 说明 |
|---|---|---|---|
| 语言 / 运行时 | JDK | **17**（Corretto 17.0.19） | SpringBoot 3.x 基线 |
| 框架父 POM | `org.springframework.boot:spring-boot-starter-parent` | **3.5.3** | 官方最新稳定 3.x（禁 4.x/alpha/RC） |
| AI 基础抽象 | `org.springframework.ai:spring-ai-bom` | **1.1.2** | ChatModel / ToolCallback / Message 抽象（P26） |
| Agent 编排框架 | `com.alibaba.cloud.ai:spring-ai-alibaba-agent-framework` | **1.1.2.0** | P26 默认引擎：`ReactAgent`（传递引入 graph-core 1.1.2.0） |
| Web / SSE | `spring-boot-starter-web` | 随 BOM | REST + SseEmitter |
| 响应式 HTTP 客户端 | `spring-boot-starter-webflux` | 随 BOM | 仅用 WebClient 调 LLM/Embedding/天气 |
| 数据持久化 | `spring-boot-starter-data-jpa` | 随 BOM | MySQL 元数据 |
| 缓存 / 会话 | `spring-boot-starter-data-redis` | 随 BOM | 会话近期窗口 + AgentContext |
| 参数校验 | `spring-boot-starter-validation` | 随 BOM | multipart / DTO |
| 密码哈希 | `org.springframework.security:spring-security-crypto` | **6.5.1**（Spring Boot 3.5.3 BOM 托管） | R2-B1：仅用 BCryptPasswordEncoder，**不**引入完整 Spring Security 过滤链 |
| 可观测基础 | `spring-boot-starter-actuator` + **Micrometer** | 随 BOM | Actuator 指标；Micrometer 随 Boot BOM |
| 向量库 SDK | `io.milvus:milvus-sdk-java` | **2.5.10** | 新客户端 `MilvusClientV2`（禁旧 client），官方最新稳定 2.5.x |
| 对象存储 SDK | `io.minio:minio` | **8.5.17** | 官方最新稳定 8.5.x+ |
| MySQL 驱动 | `com.mysql:mysql-connector-j` | **9.3.0**（BOM 对齐） | runtime scope |
| 文档解析 | `org.apache.tika:tika-core` / `tika-parsers-standard-package` | **3.3.1** | 官方最新稳定 3.x（4.0 alpha 禁用） |
| 中文分词（BM25，默认） | `com.huaban:jieba-analysis` | **1.0.2** | 经 `Tokenizer` 抽象注入；2015-06 后停维护但功能稳定，默认仍用它 |
| 中文分词（可切换备选） | `com.hankcs:hanlp` | **portable-1.8.6** | Apache-2.0，2024-12 活跃维护；`rag.retrieval.tokenizer=hanlp` 切换，非默认 |
| API 文档 UI | `org.springdoc:springdoc-openapi-starter-webmvc-ui` | **2.9.1** | 官方最新稳定 2.x |
| 简化样板 | `org.projectlombok:lombok` | **1.18.38**（BOM 管理） | provided/optional |
| 数据库迁移 | `org.flywaydb:flyway-core` / `flyway-mysql` | **11.7.2**（Spring Boot 3.5.3 BOM 托管） | `ddl-auto=none`，schema 变更走 `V{n}__*.sql`（已到 V4：users.password_hash） |

### 3.2 中间件镜像（`docker-compose.yml`，本机离线缓存 tag）

| 服务 | 镜像 tag（实际运行） | 官方最新稳定（网络恢复后升级方向） |
|---|---|---|
| MySQL | `mysql:8.0`（实际 8.0.46） | 官方 8.4 LTS 线最新 8.4.12（离线回退 8.0） |
| Redis | `redis:7.4-alpine` | 官方最新稳定 8.8.2-alpine（离线回退 7.4） |
| MinIO | `minio/minio:RELEASE.2025-04-22T22-12-26Z` | 社区最新 RELEASE 2025-09-07T16-13-09Z |
| Milvus Standalone | `milvusdb/milvus:v2.5.4` | 官方 2.5 线最新 v2.5.27（离线用缓存 v2.5.4） |
| etcd | **嵌入式**（`ETCD_USE_EMBED=true`，无独立容器） | quay etcd 3.5.x（CDN 被阻断，本期嵌入式） |
| Attu（Milvus UI） | 本期不部署（镜像不可达） | 官方最新稳定 v3.0.1，端口 13000 预留 |
| Ollama | **不容器化**，复用宿主机 Ollama 0.40.3 | 聊天默认模型 **`qwen3-4b:latest`**、Embedding `bge-m3`（维度 1024） |

> 「官方最新稳定版」标注：上表 Java 依赖与镜像 tag 在 2026-10-14 与官方最新稳定线比对后定稿；因 Docker Hub / quay 直连被阻断，中间件镜像一律使用**本机已缓存的官方稳定 tag**。
> **2026-10-15 镜像复测**（[`docs/prod-p3-images.md`](docs/prod-p3-images.md)）：四个目标升级 tag（mysql:8.4 / redis:8.8.3-alpine / milvus v2.5.27 / minio 2025-09 线）metadata 全部可达，但 blob 下载链仍受限（最小镜像 ~40 分钟零进展），故**运行栈维持缓存版**，升级路径（含回滚纪律）见 [`docs/container-startup-plan.md`](docs/container-startup-plan.md) 与 prod-p3-images.md。

> **LLM 模型漂移（2026-10-15 已对齐）**：本机 Ollama 模型列表变更，原冻结配置 `qwen2.5-3b-instruct` 已移除；`application.yml` 的 `rag.llm.model` 已改为 `qwen3-4b:latest`（注释记录漂移原委）。生产建议模型名放环境变量/配置中心。

### 3.3 关键配置项（`application.yml`，可被环境变量覆盖）

| 配置 | 取值 / 默认 | 说明 |
|---|---|---|
| `rag.llm.model` | `qwen3-4b:latest` | 聊天模型（2026-10-15 对齐本机 Ollama） |
| `rag.embedding.model` / `dimension` | `bge-m3` / `1024` | 向量维度 |
| `rag.retrieval.tokenizer` | `jieba`（可切 `hanlp`） | BM25/精排分词器，切换无需重建索引 |
| `rag.retrieval.reranker` | `demo`（可切 `llm`） | demo=jieba 词重叠；llm 精排异常自动回退 demo |
| `rag.tool.timeout-seconds` / `retry-max-attempts` / `retry-backoff-ms` | `15` / `2` / `300` | 工具超时与只读重试；删除类绝不重试 |
| `rag.auth.token-key-prefix` / `token-ttl-hours` | `auth:token:` / `24` | 登录 token 存 Redis（结构化 JSON：userId/设备指纹/IP/纪元），TTL 24h |
| `rag.auth.seed-demo-password` | `rag123456` | 种子用户 alice/bob 演示默认密码，DataSeeder 启动 backfill BCrypt 哈希 |
| `rag.auth.ip-strict` / `sliding-renewal-enabled` / `sliding-renewal-threshold-seconds` | `false` / `true` / `21600` | R2-B2 IP 漂移严格开关；R2-B3 滑动续期（剩余 TTL<6h 续满） |
| `rag.upload.allowed-extensions` / `max-file-size-bytes` | `pdf,txt,md,doc,docx` / `52428800` | 白名单 + 50MB 上限 |
| `rag.recycle.retention-days` / `auto-purge-enabled` | `7` / `true` | 回收站保留 7 天，每日 03:00 自动 purge 过期软删 |
| `spring.jpa.hibernate.ddl-auto` / `spring.flyway.enabled` | `none` / `true` | 结构变更一律 Flyway `V{n}__*.sql` |
| `rag.agent.engine-mode` | `spring-ai-alibaba`（可切 `self-built`） | P26 编排引擎；Nacos 热刷新，免重启 |
| `rag.agent.spring-ai.enabled` / `fallback-enabled` | `true` / `true` | 主线总开关（软回滚）/ 主线异常自动回退自研 |
| `rag.agent.spring-ai.tools-enabled` / `summary-max-chars` / `stream-timeout-seconds` | `true` / `2000` / `120` | 工具暴露 / 子代理摘要预算 / 流式超时 |

### 3.4 外部服务

- **天气**：Open-Meteo（无 key）——预测 `https://api.open-meteo.com/v1/forecast`、地理编码 `https://geocoding-api.open-meteo.com/v1/search`。

---

## 4. 启动步骤

前置：Docker Desktop 已启动；宿主机 Ollama 已跑起 `http://localhost:11434`（含 `qwen3-4b:latest` 与 `bge-m3`）；JDK 17 + Maven 3.9 在 PATH。

### 4.1 一键起依赖栈（MySQL / Redis / MinIO / Milvus / RabbitMQ / Seata）

```powershell
# 在项目根目录 D:\C_Userfiles\desktop\DSH\agent
docker compose up -d
# 等待六容器 healthy（Milvus 启动较慢，约 1–2 分钟）
docker compose ps
```

> Compose 工程名固定 `rag-agent-prod`，私有网络 `rag-agent-net`、命名卷 `rag-{组件}-data`（含 `rag-seata-data`、`rag-minio-cache-data`），与既有 `kb-*` 容器互不影响。
> 镜像拉取策略为 `pull_policy: missing`——本机已有缓存即用本地镜像、不联网校验，保证离线可起。
> 六容器（mysql/redis/minio/milvus/rabbitmq/seata）一律 `restart: unless-stopped` + 健康检查，全部只挂项目私有网络（不挂默认 bridge）。

### 4.2 启动后端 jar（宿主机直跑，演示默认）

```powershell
# 首次需构建（也可复用已构建产物 backend/target/rag-agent-backend-1.0.0.jar）
cd backend
mvn clean package -DskipTests
java -jar target\rag-agent-backend-1.0.0.jar
```

启动成功标志：日志出现 `Tomcat started on port 18180`（gateway；agent 18181 / rag 18182 独立启动时各自日志）、`MinIO 建桶完成: rag-docs`、`collection 创建成功: rag_chunks`。

> 若以后端容器方式运行（`--spring.profiles.active=docker`），MySQL/Redis/Milvus/MinIO 走容器服务名，**Ollama 仍在宿主机，容器内必须用 `host.docker.internal:11434` 访问**（见 `application-docker.yml`）；宿主机直跑则用 `localhost:11434`。

### 4.3 访问前端 / 接口

- 前端页面：<http://localhost:18180/>
- 健康检查：<http://localhost:18180/api/health>
- Swagger UI：<http://localhost:18180/swagger-ui.html>
- Postman 集合：[`postman/rag-agent.postman_collection.json`](postman/rag-agent.postman_collection.json)

---

## 5. 端口清单（宿主机）

| 端口 | 服务 | 容器内端口 | 备注 |
|---|---|---|---|
| **18180** | SpringBoot 后端（gateway） | 8080 | API + 前端静态页；⚠️ 原 18080 被姊妹项目 rag-dev-backend 占用，2026-10-20 隔离拆分后迁至 18180 |
| **18181** | agent-service（独立进程） | — | 仅内部调用（X-Internal-Token）；宿主 jar 直跑，不占容器端口 |
| **18182** | rag-service（独立进程） | — | 仅内部调用；宿主 jar 直跑，不占容器端口 |
| **13306** | MySQL | 3306 | 库 `rag_agent` |
| **16379** | Redis | 6379 | 宿主机 6379 被既有 kb-redis 占用 |
| **19000** | MinIO API | 9000 | S3 |
| **19001** | MinIO Console | 9001 | 浏览器管理台 |
| **19531** | Milvus gRPC | 19530 | ⚠️ 宿主机 **19530 被既有 kb-milvus 占用**，本项目改用 **19531** |
| **19092** | Milvus 管理 / 健康 | 9091 | ⚠️ 宿主机 9091 被 kb-milvus 占用，改用 19092 |
| **12379** | etcd | 2379 | **预留**（本期 Milvus 用嵌入式 etcd，未独立部署） |
| **13000** | Attu（Milvus UI） | 3000 | **预留**（本期镜像不可达未部署，取消注释 compose 段即可启用） |
| **15672** | RabbitMQ AMQP | 5672 | 凭据 ragmq/ragmq2026；async 默认模式不连接 |
| **25672** | RabbitMQ Management | 15672 | <http://localhost:25672> |
| **18091** | Seata RPC | 8091 | 分布式事务 TC（file store；卷 rag-seata-data） |
| **17091** | Seata Console | 7091 | <http://localhost:17091> |

---

## 6. 默认凭据（冻结，全链路一致）

| 系统 | 用户名 | 密码 | 其他 |
|---|---|---|---|
| MySQL | `root` | `rag_root_2026` | 库 `rag_agent`，seed 用户 `alice`(管理员) / `bob`(普通成员) |
| Redis | - | `ragredis2026` | `requirepass ragredis2026` |
| MinIO | `minioadmin` | `minioadmin` | 桶 `rag-docs` |
| Milvus | 无认证 | - | collection `rag_chunks`，向量维度 1024 |
| 应用鉴权 | `alice` / `bob` | **`rag123456`**（演示默认密码，BCrypt 哈希存 `users.password_hash`） | `POST /api/auth/login` body `{userId,password}` 换 token；可选头 `X-Device-Fingerprint` 绑定设备；`X-User-Id` 为 deprecated 兼容回退 |

---

## 7. 避坑说明（踩过的坑，务必先读）

1. **离线镜像 + `pull_policy: missing`**：本机 Docker Hub / quay 直连被阻断，compose 全部使用本机已缓存官方稳定镜像，并显式声明 `pull_policy: missing`（本地存在即不联网）。不要随意改 `--pull always`，否则会卡在 blob 下载。
2. **Milvus v2.5.4 嵌入式 etcd 变量名**：必须用 **`ETCD_USE_EMBED=true`**（不是 `ETCD_USE_EMBEDDED`）。用错变量名时 Milvus 仍去连外置 `localhost:2379`，容器内无 etcd 进程 → panic → 每 ~18s 崩溃重启循环，后端 `milvusClient` 连接超时导致启动失败。
3. **BM25 索引是内存态**：BM25 倒排索引构建在 JVM 内存中，**重启后端即清空**。重启后新提问召回不到旧文档时，需**重新上传文档**重建索引（向量侧在 Milvus 不丢，但 BM25 侧必须重传）。
4. **`chat_messages.content` 长文本列**：该列必须为 **`MEDIUMTEXT`**。Hibernate `ddl-auto=update` 不会把已存在的 `TINYTEXT(255)` 自动加宽；长 RAG 回复落库会报 `Data too long for column 'content'`。若线上表被漂移成 TINYTEXT，需 `ALTER TABLE chat_messages MODIFY content MEDIUMTEXT NOT NULL`。
5. **PowerShell 5.1 发中文 JSON 会乱码**：`Invoke-RestMethod` / `curl.exe` 直接 `-d '{"中文"}'` 在 PS5.1 下会按 GBK 编码发出，服务端收到 `???????`。**正确做法**：把请求体写成 **UTF-8 文件**，再用 `curl.exe -H "Content-Type: application/json" --data-binary @body.json` 发送。SSE 端点加 `curl.exe -N` 不缓冲。
6. **端口避让既有 `kb-*` 容器**：本机已有 `kb-milvus`（占 19530/9091）、`kb-redis`（占 6379）。本项目所有端口必须高位避让（见端口表）。
7. **严禁破坏性 Docker 命令**：不要执行 `docker system prune` / `network prune` / `volume prune`；不要触碰、停止、删除任何 `kb-*` 既有容器、镜像、卷、网络。本项目数据卷为 `rag-*-data`，与 `kb-*` 完全隔离。
8. **容器内访问宿主机 Ollama**：后端跑在容器里时，Ollama 在宿主机，地址写 `host.docker.internal:11434`（不要写 `localhost:11434`，那是容器自己）。

---

## 8. 目录结构

```
agent/
├── README.md                     # 本文件
├── docker-compose.yml            # 依赖栈编排（rag-agent-prod）
├── .env                          # 端口/凭据环境变量（冻结）
├── backend/                      # 完整 SpringBoot 工程
│   ├── pom.xml                   # 依赖坐标与版本
│   └── src/main/
│       ├── java/com/rag/agent/   # controller / service / dto / entity / config
│       └── resources/
│           ├── application.yml          # 宿主机直跑配置
│           ├── application-docker.yml    # 容器 profile（host.docker.internal）
│           └── eval/demo.json           # 离线评测集
├── docs/
│   ├── design-contract.md        # 冻结设计规范 v1.0
│   ├── api.md                    # 接口文档（本交付物）
│   └── container-startup-plan.md
├── postman/
│   └── rag-agent.postman_collection.json   # Postman v2.1 集合
├── scripts/
│   └── e2e-demo.ps1              # 端到端 Demo 自动化脚本
├── init/                         # MySQL init.sql / MinIO 建桶脚本
├── sample-docs/                  # 员工手册.txt / 产品手册V3.txt / 运维规范.txt / Employee_Handbook.pdf
└── logs/                         # 各阶段验证日志（含 g1-verification.md）
```

---

## 9. 如何验证（快速指引）

1. 依赖栈与后端按第 4 节起好，`GET /api/health` 五项 `mysql/redis/milvus/minio/ollama` 全 `UP`。
2. 跑端到端脚本（自动完成：健康检查 → 上传员工手册 → 知识库问答 → 天气问答 → 高危删除审批闭环 → 汇总 PASS/FAIL）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts\e2e-demo.ps1
   ```
3. 逐项验收对照：
   - 验收摘要：[`docs/acceptance-summary.md`](docs/acceptance-summary.md)
   - 生产化落地跟踪：[`docs/prod-p1.md`](docs/prod-p1.md) / [`prod-p2.md`](docs/prod-p2.md) / [`prod-p3.md`](docs/prod-p3.md) / [`prod-p3-images.md`](docs/prod-p3-images.md)
   - 历史验证记录（G1/G3、状态机与 MEDIUMTEXT 修复复测）：[`logs/g1-verification.md`](logs/g1-verification.md)

---

## 10. 简历项目话术

**一句话定位**：企业私有知识库 Agent——基于 SpringBoot 3.5 + Milvus/MinIO/Redis/MySQL，自研 ReAct 状态机编排与 RAG 混合检索，覆盖文档入库、子代理问答、工具调用、人工审批与可观测评测的全栈智能体系统。

**STAR 式项目要点（可直接写进简历）**：

- **自研状态机 ReAct 编排，零 AI 框架依赖**：手写 `IDLE→RUNNING→TOOL_WAIT→WAITING_APPROVAL→COMPLETED/FAILED` 状态机驱动推理循环，AgentContext 持久化到 Redis 实现任务挂起与恢复，刻意不引入 LangChain/LangGraph，循环步数、上下文 token 预算、工具输出截断均可控，避免编排框架黑盒。
- **RAG 混合检索 + RRF + 精排**：Milvus 向量召回（bge-m3，1024 维）与 jieba 中文分词 BM25 关键词召回双路并行，用 RRF（k=60）融合后经 Reranker 精排取 top-N，在小样本下同时兼顾语义相似与精确关键词命中。
- **子代理上下文隔离**：RAG / 天气子代理各自维护消息缓冲，仅回灌 ≤200 字摘要给主代理合成，检索原文与工具 JSON 不进主上下文，显著降低长上下文噪声与子代理幻觉扩散。
- **高危操作 Human-in-the-loop**：删除文档等高危工具触发即落 PENDING 审批单、状态机挂起 `WAITING_APPROVAL`；审批通过后从 Redis 恢复上下文同步执行级联删除（MySQL→MinIO→Milvus→BM25→权限行），拒绝则任务置 FAILED，形成可审计的人在回路闭环。
- **可观测与离线评测**：MDC traceId 串联全链路日志、MetricsService 聚合请求量/耗时/token/工具调用/坏例数，并内置 demo 评测集产出 recall@k / precision@k / MRR / 幻觉率，支持检索质量回归。
- **Docker Compose 容器隔离生产实践**：独立 Compose 工程、独立 bridge 网络与命名卷，与机器上既有向量库项目端口/卷完全隔离；踩通并固化 Milvus v2.5.4 嵌入式 etcd 变量名、BM25 内存索引需重传、PS5.1 中文 JSON 编码等一系列生产坑。

---

## 11. 审批异步执行模式（P4c：async / mq 双开关）

- 默认 `rag.approval.executor=async`：审批通过后高危工具投到内存线程池执行，**零外部 MQ 依赖、零连接**；
  重启会丢「排队中」任务，单实例演示够用。
- 切 `rag.approval.executor=mq`：改发 RabbitMQ 持久化消息，消费者按 approval_id 幂等执行（重启不丢、可水平扩展）。
  **前置**：须先拉起 `rag-rabbitmq` 容器（端口 15672→5672 / 25672→15672，ragmq/ragmq2026），
  且本机已缓存 `rabbitmq:3.13-management` 镜像——详见 [docs/prod-p4c.md](docs/prod-p4c.md) 与
  container-startup-plan.md §10。回滚：把开关切回 `async` 重启即恢复。
- 当前状态：**MQ 已落地**（rag-rabbitmq 部署、144 测试全绿、mq 真实联调 a-f 通过、DLQ 接线已按 V1 复核补齐）；
  后端默认仍以 `async` 运行。接口无变化（轮询 GET /api/approvals/{id}）。
- DLQ 语义：业务异常（工具失败/上下文丢失）收敛为 DB 终态后 ack，不进 DLQ；只有基础设施/转换异常（Redis/DB 挂、毒消息）
  才经重试耗尽进 DLQ 留痕（`RejectAndDontRequeueRecoverer` + `defaultRequeueRejected=false`，杜绝静默丢弃/无限 requeue）。

---

## 12. LLM/Embedding 网关配置（P5：通用化）

- 网关为 OpenAI 兼容协议（默认连本地 Ollama qwen3-4b:latest / bge-m3）。切换厂商/模型改 `rag.llm.*` / `rag.embedding.*` 后**需重启进程，无热更新**。
- 关键配置：`base-url` / `model` / `gateway-type`(默认 openai-compat) / `api-key`（走环境变量 `RAG_LLM_API_KEY` / `RAG_EMBEDDING_API_KEY`，空则不发鉴权头）/ `connect-timeout-seconds`(5) / `timeout-seconds`(读取超时，LLM 120 / Embedding 60)。
- 异常统一收口：HTTP 4xx/连接失败/超时/空响应 → LLM_UNAVAILABLE(5004) 或 EMBEDDING_UNAVAILABLE(5003)，上层不区分厂商。详见 [docs/prod-p5-modelgateway.md](docs/prod-p5-modelgateway.md)。
