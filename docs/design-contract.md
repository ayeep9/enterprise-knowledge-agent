# 企业私有知识库 Agent —— 设计契约（FROZEN SPEC，v1.0，2026-10-14）

> 本文件是全部子任务的唯一冻结规范。各子任务 Agent 必须先完整阅读本文件再动手；
> 你的任务说明与本文件冲突时，以本文件为准；禁止修改本文件。
> 项目根目录：`D:\C_Userfiles\desktop\DSH\agent`（唯一可写目录，禁止写/改/删目录外任何文件）。

---

## 1. 环境事实（已核实，勿重复检查）

| 项 | 值 |
|---|---|
| 操作系统 | Windows 11；**所有 shell 命令必须使用 PowerShell 语法**（Bash 工具被禁用） |
| JDK | Corretto 17.0.19（`D:\java_jdk\jdk17.0.19_10`）—— SpringBoot 3.x 满足 |
| Maven | 3.9.12（`D:\maven\apache-maven-3.9.12-bin\apache-maven-3.9.12`） |
| Docker | Desktop 4.91.0，Docker Engine 29.8.0，Compose v5.5.1（支持顶层 `name:` 字段） |
| Ollama | 0.40.3，运行于宿主机 `http://localhost:11434`（OpenAI 兼容 `/v1` 端点）。**漂移记录（2026-10-15）**：原模型 `qwen2.5-3b-instruct`、`qwen2.5-coder-3b` 已被移除；现存 `qwen3-8b:latest` / `qwen3-4b:latest` / `bge-m3:latest`，聊天默认已对齐为 **`qwen3-4b:latest`**（application.yml 注释记录；生产建议模型名放环境变量/配置中心）。 |
| 既有容器 | `kb-milvus` 占用宿主机 **19530、9091**；`kb-redis` 占用宿主机 **6379**。本项目端口必须避开 |
| 端口冲突结论 | 本任务 Milvus 宿主机 gRPC 端口 = **19531**（容器内 19530）、管理端口 = **19092**（容器内 9091） |

## 2. 容器隔离硬约束（最高优先级，任何代码/脚本不得违反）

1. Docker compose **project name = `rag-agent-prod`**（顶层 `name:` 字段；若环境不支持则用 `-p rag-agent-prod`）。
2. 独立网络：`rag-agent-net`（bridge，显式 `name:`）。容器名：`rag-mysql` / `rag-redis` / `rag-minio` / `rag-etcd` / `rag-milvus` / `rag-attu`。
3. 数据卷（显式 `name:`）：`rag-mysql-data` / `rag-redis-data` / `rag-minio-data` / `rag-etcd-data` / `rag-milvus-data`。
4. 禁止：`docker system prune`、`docker network prune`、`docker volume prune`；禁止删除/修改/停止任何非本项目容器、镜像、卷、网络（尤其 `kb-*` 系列）。
5. 本项目不部署 Ollama 容器——LLM/Embedding 复用宿主机 Ollama（SpringBoot 容器内用 `host.docker.internal:11434`，宿主机运行用 `localhost:11434`）。

### 端口映射（宿主机 → 容器，全部显式高位端口）

| 服务 | 宿主机 | 容器内 | 备注 |
|---|---|---|---|
| SpringBoot 后端 | 18080 | 8080 | 演示默认宿主机直接运行（`mvn spring-boot:run`）；容器模式 18080→8080 |

> ⚠️ **2026-10-20 变更（Docker 隔离拆分）**：本表为 FROZEN SPEC v1.0 的历史快照，端口编排已被
> 后续任务调整——gateway **18180**、agent **18181**、rag **18182**（原 18080 被姊妹项目 rag-dev-backend
> 占用）；其余基础设施端口不变，新增 Seata 18091(RPC)/17091(Console)。以 `docs/docker-isolation.md`
> 与 `docker-compose.yml` 为准，本表仅作基线留档。 |
| MySQL | 13306 | 3306 | |
| Redis | 16379 | 6379 | |
| MinIO API | 19000 | 9000 | |
| MinIO Console | 19001 | 9001 | |
| Milvus gRPC | **19531** | 19530 | ⚠️ 宿主机 19530 被 kb-milvus 占用，必须 19531 |
| Milvus 管理 | **19092** | 9091 | ⚠️ 宿主机 9091 被 kb-milvus 占用，必须 19092 |
| ETCD | 12379 | 2379 | |
| Attu（Milvus UI） | 13000 | 3000 | |

### 凭据（冻结，全链路一致）

- MySQL：`root` / `rag_root_2026`，库 `rag_agent`（`docker-entrypoint-initdb.d` 挂载 init.sql 建表+种子数据）
- Redis：密码 `ragredis2026`（compose 中 `redis-server --requirepass ragredis2026`）
- MinIO：`minioadmin` / `minioadmin`，桶 `rag-docs`
- Milvus：无认证
- 天气 API：Open-Meteo（无需 key）：预测 `https://api.open-meteo.com/v1/forecast`、地理编码 `https://geocoding-api.open-meteo.com/v1/search`
- LLM：`http://localhost:11434/v1`，模型 `qwen3-4b:latest`（2026-10-15 由 `qwen2.5-3b-instruct` 对齐：该原模型已随本机 Ollama 模型变更移除；可配置）
- Embedding：`http://localhost:11434/v1`，模型 `bge-m3`，维度 **1024**（可配置；支持任意 OpenAI 兼容远端 Embedding API）

## 3. 技术栈与版本要求（须联网核实为最新稳定版并标注版本号+核实日期）

**后端（Java 17，SpringBoot 3.x 最新稳定版，禁止 4.x、禁止 alpha/beta/RC/废弃版）**
- `org.springframework.boot:spring-boot-starter-web`、`spring-boot-starter-webflux`（WebClient 调用 LLM/Embedding/天气）
- `spring-boot-starter-data-jpa`（MySQL）、`spring-boot-starter-data-redis`（会话+缓存）
- `io.milvus:milvus-sdk-java` 最新稳定（2.5.x，使用新客户端 `io.milvus.v2.client.MilvusClientV2`，禁用废弃的旧客户端）
- `io.minio:minio` 最新稳定（8.5.x+）
- `com.mysql:mysql-connector-j` 最新稳定
- `org.apache.tika:tika-core` + `org.apache.tika:tika-parsers-standard-package` 最新 3.x
- `com.huaban:jieba-analysis:1.0.2`（P2 使用；该版本即官方最新稳定版，说明其维护状态）
- `org.springdoc:springdoc-openapi-starter-webmvc-ui` 最新 2.x
- `org.springframework.boot:spring-boot-starter-actuator` + Micrometer（可观测）
- `org.projectlombok:lombok` 最新稳定、`spring-boot-starter-validation`

**镜像（Docker Hub / Quay 官方最新稳定 tag，联网核实并标注 tag + 日期）**
- `mysql`（8.4 LTS 系列最新 patch）、`redis`（最新稳定大版本）、`minio/minio`（最新 RELEASE tag）、
- `quay.io/coreos/etcd`（3.5.x 最新）、`milvusdb/milvus`（2.5.x 最新 standalone 版）、`attuai/attu`（最新稳定）

**原型验证侧（仅 README 说明，不部署）**：Python LangChain + LangGraph + Ollama + Chroma；可选降级方案在 README 写明：Chroma(Java) 替代 Milvus、本地文件替代 MinIO、文件日志替代 SkyWalking。

## 4. 后端包结构（冻结，`com.rag.agent`）

```
com.rag.agent
├── RAGAgentApplication
├── common/            ApiResponse<T> / PageResult / BizException / ErrorCode / IdGenerator
├── config/            MilvusConfig / RedisConfig / MinioConfig / WebClientConfig / OpenApiConfig / CorsConfig
│                      + 属性类：LlmProperties / EmbeddingProperties / AgentProperties / MilvusProperties / MinioProperties / WeatherProperties
├── controller/        DocController / ChatController / SessionController / ApprovalController / EvalController / ObservabilityController / HealthController
├── entity/            DocEntity / ChunkEntity / UserEntity / DocPermissionEntity / SessionEntity / ChatMessageEntity / ApprovalEntity / BadCaseEntity / ToolRecordEntity
├── repository/        （JPA Repository）
├── dto/               request / response（与 §6 API 契约一一对应）
├── service/
│   ├── doc/           DocService（上传→解析→分片→Embedding→入库 全链路编排）
│   ├── parser/        DocParser（Tika）/ TextChunker（按字符 500/重叠 50）/ ChunkStrategy
│   ├── embedding/     EmbeddingClient（接口，多实现扩展点）/ OllamaEmbeddingClient（OpenAI 兼容 /v1/embeddings）
│   ├── vector/        MilvusVectorStore / MilvusCollectionManager（启动时幂等建 collection）
│   ├── retrieve/      HybridRetriever / Bm25Index / RrfFusion / Reranker（接口+实现）/ PermissionFilter
│   ├── llm/           ModelGateway（接口，多模型扩展点：Qwen/DeepSeek/Gemini）/ OpenAiCompatModelGateway / TokenCounter / Usage
│   ├── agent/         AgentStateMachine / AgentContext / AgentStep / ReActLoop / QueryAnalyzer / ToolRouter / MessageTruncator
│   │                  / MainAgent / RagSubAgent / WeatherSubAgent / HumanApprovalService
│   ├── tool/          Tool（统一接口）/ ToolRegistry（@Component 自动注册）/ KnowledgeBaseTool / WeatherTool / DeleteDocTool（高危）
│   ├── session/       SessionService / SessionMemoryStore（Redis 会话窗口 + MySQL 持久化）
│   ├── obs/           TraceFilter（MDC traceId）/ MetricsService / BadCaseService / TokenUsageRecorder
│   └── eval/          EvalService / EvalCase / RagMetrics（recall@k / precision@k / MRR / 幻觉统计）
```

**阶段归属（文件所有权，互斥）**：P1 Agent 拥有除 `static/` 外 backend 全部 + `sample-docs/`；前端 Agent 独占 `backend/src/main/resources/static/`；P2 Agent 新增 `service/agent/**`、`service/tool/**`、`service/retrieve/**`（混合检索）、`service/llm/**` 内 ModelGateway 细化；P3 Agent 新增 `service/agent/**` 子代理/HITL、`service/obs/**`、`service/eval/**`。后续阶段只能**追加**与**修改契约标注的接口**，不得删除 P1/P2 已有能力。

## 5. 代码注释与质量规范（强制）

1. 每个 Java 类：顶部**中文**注释块（类职责、关键成员、生产注意事项）。
2. 每个方法：**中文**注释（入参/出参/关键逻辑/边界情况）。
3. 关键逻辑段：行内中文注释。
4. 明确标注「演示代码（Demo）」与「生产推荐写法（Prod）」两种注释，写明简化点与生产需补充能力（如鉴权、限流、事务边界、幂等、可观测增强）。
5. 依赖坐标、框架语句、镜像 tag：必须带版本号；pom.xml 中每个 dependency 注释核实日期（2026-10-14）。
6. Agent 核心循环采用**状态机模式**：状态 `IDLE → RUNNING → TOOL_WAIT → WAITING_APPROVAL → COMPLETED / FAILED`，步骤可中断、可恢复、可回溯（AgentContext 持久化到 Redis，支持任务续跑与步骤回溯）。
7. 工具**插件式注册**：实现 `Tool` 接口 + `@Component` 即自动注册进 `ToolRegistry`。
8. 多模型扩展点：`ModelGateway` 接口 + OpenAI 兼容实现 + 配置切换（README 说明对接 Gemini/DeepSeek 的扩展路径）。
9. 支持**流式输出**：SSE（`/api/chat/stream`）。

## 6. API 契约（冻结，前端与后端必须逐字对齐）

通用：演示鉴权用请求头 `X-User-Id`（取值 `alice` / `bob`，缺省视为 `alice`）。响应统一 `{ "code": 0, "message": "ok", "data": ... }`；错误时 code≠0。

| 方法 | 路径 | 请求 | 响应 data |
|---|---|---|---|
| GET | `/api/health` | - | `{ status:"UP", services:{mysql,redis,milvus,minio,ollama} }`（每项 `UP/DOWN`） |
| POST | `/api/docs/upload` | multipart：`file`、`title?` | `{ docId, title, filename, status, chunkCount, ownerId, createdAt }`（status: `PROCESSING/PROCESSED/FAILED`；接口为同步完成则直接 `PROCESSED`） |
| GET | `/api/docs` | `?userId=` | `[ { docId, title, filename, status, chunkCount, ownerId, createdAt } ]` |
| DELETE | `/api/docs/{docId}` | `?userId=`（仅 owner 可删） | 直接删除（演示简化；README 注明生产应走审批） |
| POST | `/api/sessions` | `{ userId, title? }` | `{ sessionId, title, userId, createdAt }` |
| GET | `/api/sessions` | `?userId=` | `[ ... ]` |
| GET | `/api/sessions/{sessionId}/messages` | `?userId=` | `[ { messageId, role, content, createdAt } ]` |
| DELETE | `/api/sessions/{sessionId}` | `?userId=` | - |
| POST | `/api/chat` | `{ sessionId, message }` | `{ reply, traceId, latencyMs, tokens:{prompt,completion,total}, agentSteps:[...], sessionId }` |
| GET | `/api/chat/stream` | `?sessionId=&message=` | SSE（见下） |
| GET | `/api/approvals/pending` | `?userId=` | `[ { approvalId, action, params, target, reason, status, requesterId, createdAt } ]` |
| POST | `/api/approvals/{approvalId}/approve` | `{ userId, note? }` | `{ status:"APPROVED" }` |
| POST | `/api/approvals/{approvalId}/reject` | `{ userId, reason }` | `{ status:"REJECTED" }` |
| GET | `/api/badcases` | `?limit=20` | `[ { badCaseId, question, type, detail, createdAt } ]` |
| GET | `/api/observability/metrics` | - | `{ totalRequests, avgLatencyMs, totalPromptTokens, totalCompletionTokens, toolCallCount, badCaseCount }` |
| POST | `/api/eval/run` | `{ testSet:"demo" }` | `{ metrics:{recallAtK,precisionAtK,mrr,hallucinationRate}, cases:[{question,hit,reason}] }` |

### SSE 协议（`/api/chat/stream`）

```
event: step    data: {"type":"QUERY_REWRITE"|"DECISION"|"TOOL_CALL"|"TOOL_RESULT"|"SUB_AGENT"|"ANSWER","detail":{...},"ts":1234}
event: delta   data: {"text":"..."}          # 最终答案流式增量
event: done    data: {"reply":"...","tokens":{"prompt":..,"completion":..,"total":..},"latencyMs":..,"traceId":"..","sessionId":".."}
```
结尾发送 `data: [DONE]`。`detail` 字段示例：
- TOOL_CALL：`{"tool":"knowledge_retrieval","input":{"query":"...","topK":5},"outputSummary":"命中3段: docId=1,2,3"}`
- DECISION：`{"intent":"RAG"|"WEATHER"|"CHITCHAT"|"HIGH_RISK","reason":"..."}`
- SUB_AGENT：`{"subAgent":"RAG","summary":"..."}`
- ANSWER：`{"mode":"direct"|"agent"}`

### Milvus Collection（启动幂等创建，冻结）

```
collection: rag_chunks
fields:  pk int64(AUTO, id) / doc_id int64 / chunk_index int64 / content varchar(65535)
         / vector float_vector dim=1024(由配置 EMBEDDING_DIM 决定，默认1024) / title varchar(255)
index:  vector AUTOINDEX(HNSW)，metric COSINE
过滤:   Milvus 表达式 doc_id in [1,2,...]（权限过滤在检索时下推）
```

### MySQL 表（init.sql，冻结）

`users(user_id PK, display_name, role)`、`documents(doc_id PK AI, title, filename, file_path, owner_id, status, chunk_count, created_at)`、
`doc_permission(id PK AI, doc_id, user_id, UNIQUE(doc_id,user_id))`、
`sessions(session_id PK AI, user_id, title, created_at)`、`chat_messages(message_id PK AI, session_id, role, content, token_count, created_at)`、
`approvals(approval_id PK AI, task_id, action, params, target, reason, status[PENDING/APPROVED/REJECTED], requester_id, approver_id, created_at, resolved_at)`、
`bad_cases(bad_case_id PK AI, question, type, detail, created_at)`、
`tool_records(record_id PK AI, trace_id, session_id, tool_name, input, output, latency_ms, created_at)`。
种子：`alice`(管理员) / `bob`(普通成员)；alice 上传文档后自动对 alice 授权（owner 隐式权限），演示权限过滤用 bob 无权限视角。

### Redis Key 约定

- `session:{sessionId}:recent`（list，最近 N 条消息，LRU 窗口）+ MySQL 全量
- `agent:ctx:{taskId}`（AgentContext 状态机持久化，支持恢复/回溯）
- `recall:cache:{sha256(query)}`（召回缓存，P4 可选）
- `metrics:*`（可观测统计，P3）

## 7. 样例文档（sample-docs/，P1 Agent 创建，QA 演示有据可查）

| 文件 | 内容要点（中文，800~1500 字） | 演示问题示例 |
|---|---|---|
| `员工手册.txt` | 考勤 9:00-18:00 弹性半小时；年假 5 天起；请假流程：提交申请→直属主管审批→HR 备案；加班调休规则 | “请假的流程是什么？” |
| `产品手册V3.txt` | 产品功能清单（知识库、搜索、权限）；定价：标准版 ¥99/月、企业版 ¥399/月；客服电话 | “企业版多少钱一个月？” |
| `运维规范.txt` | 发布窗口每周三 22:00-24:00；回滚命令与流程；变更需审批 | “回滚流程是什么？” |
| `Employee_Handbook.pdf` | **手写最小合法 PDF**（英文内容 1 页，Tika 可解析），证明 PDF 解析链路 | 单元测试用 |

## 8. 验收门槛（每阶段 Agent 完成前必须自检）

1. `mvn clean package` 构建通过（含单元测试）。
2. 配置项、端口、凭据与本文档一致。
3. 每个 Java 文件满足 §5 注释规范。
4. 不触碰项目目录外任何文件；不执行任何 docker 破坏性命令。
5. 交付物落盘于项目目录，返回绝对路径 + 自检记录（构建日志尾部、文件清单、启动命令、冒烟用例）。

## 9. 交付物清单（最终）

`README.md`（简介/架构图/技术栈版本表/启动步骤/端口清单/避坑/简历话术）、`docker-compose.yml`、`.env`、
`backend/`（完整工程 + 单元测试 + 关键集成测试 + `static/` 前端）、`init/`（SQL/MinIO 桶脚本）、
`api/`（API.md + Postman collection JSON）、`logs/`（各阶段验证日志）、`sample-docs/`、`docs/`（本契约 + 容器启动计划 + 架构图）。
## §10 LLM/Embedding 模型网关通用化约束 & 容器环境隔离强化约束

### 10.1 模型网关通用化目标
`ModelGateway` 为系统唯一对外大模型、Embedding 访问入口；**解除系统与 Ollama 的强耦合依赖**。
支持随时切换：本地 Ollama、OpenAI、DeepSeek、通义千问、兼容 OpenAI‑API 协议的私有推理服务；不需要修改上层 Agent、检索、评测业务代码。

> 历史现状说明：旧实现默认绑定宿主机 Ollama，仅作为演示部署方式；业务层全部通过 `ModelGateway` 抽象接口调用，禁止业务代码直接硬编码访问 Ollama 地址与路径。

#### 硬性约束
1. **业务层零感知**：`MainAgent`、子代理、`EvalService`、Embedding 调用，全部依赖 `ModelGateway` 接口，**不允许在 Controller / Service 业务代码写死 `localhost:11434`、ollama 路径字符串**。所有连接信息从配置文件读取。
2. 协议统一：优先兼容 **OpenAI HTTP 兼容协议**（`/v1/chat/completions`、`/v1/embeddings`）。不同厂商差异在网关实现类内部适配封装。
3. 可配置多实例：`application.yml` 支持配置：网关类型、base‑url、api‑key、model‑name、embedding‑model‑name、connect‑timeout、read‑timeout。支持运行期切换配置（重启生效，本期不做热更新）。
4. 内置至少两个实现：
   - `OpenAiCompatModelGateway`：OpenAI 兼容协议实现（Ollama / DeepSeek / 阿里云通义 / 各类私有化推理服务全部复用此实现）；
   - 预留扩展点：可新增独立实现类（例如 Anthropic 原生协议），上层业务完全不用改动。
5. 配置开关：`rag.llm.gateway‑type: openai‑compat`，后续新增类型在此枚举扩展。
6. 错误统一封装：网关层捕获 HTTP 异常、连接超时、鉴权失败、模型不存在，统一转换为业务异常 `LLM_UNAVAILABLE(5003)`，上层不需要感知底层是 Ollama 还是云端服务。
7. 密钥安全：api‑key 支持从环境变量读取，禁止明文硬编码进 yaml 提交仓库；配置支持 `${RAG_LLM_API_KEY:}` 环境变量注入。
8. 原有默认配置保留兼容：默认配置仍然指向本机 Ollama，保证现有 demo、e2e‑demo.ps1 脚本开箱可用，**不破坏现有演示流程**。

#### 禁止行为
❌ 禁止在 Agent、Retrieval、Eval 业务代码直接构造 HTTP 请求访问模型服务；全部走网关抽象层。
❌ 禁止写死模型服务 IP、端口、接口路径。

#### 测试要求
- 单元测试：Mock `ModelGateway`，业务单测不需要启动真实 LLM；
- 冒烟测试：可通过修改配置切换到其他兼容 OpenAI 的服务，验证问答、工具调用、Embedding、评测集全链路可用。

### 10.2 容器环境隔离强化约束（防止本机多个 Docker 项目互相干扰）
> 本项目 compose 工程名称固定：`rag‑agent‑prod`，不得修改；与本机 `kb‑*` 系列项目严格隔离。

#### 网络约束
1. 独立 bridge 网络名称固定为 `rag‑agent‑net`；**绝不复用外部项目的 docker 网络**。
2. 本项目所有容器（mysql / redis / minio / milvus / rabbitmq（如启用））全部加入本项目专属网络；不挂载、不连接其他项目网络。

#### 数据卷约束
1. 所有命名卷必须带 `rag‑` 前缀：`rag‑mysql‑data`、`rag‑redis‑data`、`rag‑minio‑data`、`rag‑milvus‑data`、`rag‑rabbitmq‑data`；
2. ❌ **绝对禁止复用 kb‑* 开头的数据卷，禁止挂载其他项目的数据卷**。
3. 不使用匿名卷，全部显式命名；便于识别归属本项目，防止误清理其他业务数据。

#### 端口约束
1. 宿主机映射端口全部采用高位端口策略，规避本机已被 `kb‑*` 项目占用端口；
2. 新增任何容器服务，上线前必须执行本机端口占用探测，已占用端口绝不选用；
3. 容器内部端口可以使用标准端口，**冲突只允许出现在宿主机映射层，容器内部端口维持标准协议端口**。

#### 破坏性命令禁令（强制执行）
1. 项目脚本、文档、开发流程中，严格禁止执行：
`docker system prune` / `docker network prune` / `docker volume prune`；
2. 禁止任何脚本/compose 操作停止、删除、修改、重启本机 `kb‑*` 前缀容器、镜像、卷、网络。

#### Ollama 部署模式约束（两种模式均可，互不干扰其他项目）
> 两种模式，由配置区分，不强制修改现有默认行为
1. 当前默认模式：**Ollama 复用宿主机已有实例**；容器内通过 `host.docker.internal` 访问；不启动 ollama 容器，不干涉本机其他项目使用同一套宿主机 Ollama。
2. 可选模式（文档记录，非默认）：本项目compose可选择内置ollama容器；**此时必须使用本项目独立卷，不共享模型存储目录给kb‑*项目**。
> main分支维持默认：复用宿主机Ollama，保持现有开箱演示能力。

#### 向后兼容保证
- 现有全套 `docker‑compose.yml`、`.env` 维持不变；新增容器（例如rabbitmq）必须遵循上面网络、卷、端口规则；
- 所有变更不能破坏现有e2e‑demo.ps1端到端脚本执行。

### 10.3 演进说明
1. main分支：优先完成 `ModelGateway` 配置化、通用兼容层改造；保持默认Ollama配置保证demo可跑。
2. `feature/distributed‑agent`分布式分支：继承本章节全部约束；微服务各节点同样通过统一ModelGateway访问模型服务，模型配置集中化管理。
3. 本契约章节新增，原有§1‑§9条款效力不变。
## §11 补充约束（基于全局审查追加，不修改 §1‑§10 原有条款）
### 11.1 环境与模型漂移约束
1. Ollama模型发生删除、版本漂移变更时，必须同步更新 `application.yml`注释、README文档、`scripts/e2e‑demo.ps1`端到端脚本，保证端到端演示脚本可正常运行。

### 11.2 依赖引入约束
1. 新增Maven依赖必须评估开源许可证；优先MIT / Apache‑2.0协议；规避GPL强传染类许可证。每个新增dependency必须在pom.xml添加核实版本与日期注释。

### 11.3 异常、日志与审计强制规范
1. 业务逻辑必须统一抛出 `BizException`，**禁止裸抛出原生RuntimeException等底层异常**；全局异常处理器接管，统一返回标准 `ApiResponse` 包装结构。
2. 关键高危业务操作：文档软删除、恢复、彻底purge、人工审批变更，必须输出审计日志；MDC `traceId` 必须全链路透传日志。

### 11.4 定时调度说明
> `@Scheduled` 定时任务（OutboxCompensationScheduler、RecyclePurgeScheduler）main分支面向**单机演示场景**；多实例部署会出现重复调度；多实例场景分布式锁解决方案在 `feature/distributed‑agent` 分支实现。

### 11.5 交付验收补充
1. 阶段交付门禁追加：除 `mvn clean package` 单元测试全绿外，**必须运行 `scripts/e2e‑demo.ps1`，全部用例PASS才算交付完成**。

### 11.6 docker compose pull_policy说明
`pull_policy: missing` 为本机网络blob下载受限环境的特殊适配；**公网生产部署需要改为 pull_policy: always**，该配置不写入冻结契约，仅在README/docker‑compose.yml注释记录。

### 11.7 P4‑C RabbitMQ方案引用
审批任务RabbitMQ持久化完整方案见 `docs/prod‑p4c.md`；受镜像缓存前置条件限制，待网络恢复后实施；使用配置开关 `rag.approval.executor=async|mq` 支持回滚，DB schema不改动。

### 11.8 分支演进纪律
1. `main`：稳定单机可运行演示基线；所有分布式微服务改造仅在 `feature/distributed‑agent` 分支开发；该分支**禁止合并回main**，仅用于架构演进演示。
2. main分支只接受bug修复、契约范围内的功能演进，不引入破坏性大改动。

