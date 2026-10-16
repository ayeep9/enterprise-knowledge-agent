# 分布式 P1：多模块拆分落地记录

> 分支：`feature/distributed-agent` ｜ 基线：`main@35e4a5a`（144 测试 / E2E 10/10 / 5 容器 healthy）
> 目标：单体 backend 拆为 common-core / gateway-service(18080) / agent-service(18081) / rag-service(18082) 四模块
> 纪律：业务逻辑零变更（同包名物理迁移 + Maven 重构）；不引入 Nacos/Seata/Sentinel/远程 RPC（服务间本地调用）；DB schema 零变更；仅 gateway 跑 Flyway。

---

## 1. 模块划分清单

| 模块 | artifactId | 端口 | 职责 | 依赖方向 |
|---|---|---|---|---|
| common-core | common-core | —（库） | 公共类、DTO、JPA 实体/仓储、ModelGateway 接口+OpenAI 实现+Usage+TokenCounter、obs 可观测、session 域、基础设施 Bean | 最底层 |
| rag-service | rag-service | 18082 | 文档/解析/分片/Embedding/Milvus/BM25/RRF/Rerank/工具/MinIO/Tika | → common-core |
| agent-service | agent-service | 18081 | ReAct 编排/子代理/工具路由/人工审批 MQ/eval 评测 | → rag-service → common-core |
| gateway-service | gateway-service | 18080 | 全部 controller、auth、chat 入口、启动类、application.yml、Flyway 脚本、静态页 | → agent → rag → common |

依赖有向无环：`common-core ← rag-service ← agent-service ← gateway-service`，禁止反向依赖。

## 2. 包迁移清单（源包 → 目标模块，包名保持 com.rag.agent.* 不变）

| 源包/类 | 目标模块 | 说明 |
|---|---|---|
| common/*、dto/*、context/UserContext | common-core | 错误码/异常/ApiResponse/PageResult/IdGenerator、入参出参 DTO、登录主体 |
| service/llm/*（ModelGateway/OpenAiCompat/Usage/TokenCounter） | common-core | LLM 网关 agent 与 rag 都消费，放公共层 |
| entity/*、repository/*（全部 9 实体+9 仓储） | common-core | JPA 共享模型（P2 拆库再按域下沉） |
| service/session/*（SessionService/SessionMemoryStore） | common-core | agent(ReAct/审批) 与 gateway 共用，下沉公共 |
| service/obs/*（BadCase/Metrics/TokenRecorder/TraceFilter） | common-core | rag(DocService) 与 agent 共用，下沉公共 |
| config：LlmProperties、WebClientConfig、RedisConfig、AgentProperties、ObsProperties | common-core | 跨域基础设施/属性 |
| service/doc、parser、retrieve、embedding、vector、tool | rag-service | RAG 域全部 |
| config：EmbeddingProperties、Milvus*/Minio*Config/Props、RetrievalProperties、ToolProperties、WeatherProperties、Upload/Recycle/OutboxRescanProperties | rag-service | RAG 域配置 |
| service/agent/*、service/eval/* | agent-service | ReAct/审批 MQ/评测 |
| config：AsyncConfig、RabbitMqConfig、ApprovalProperties | agent-service | MQ/审批归属 agent 域 |
| controller/*（全部 9 个）、service/auth、service/chat、context/UserContextFilter、RAGAgentApplication | gateway-service | 接入层 |
| config：AuthProperties、CorsConfig、OpenApiConfig、DataSeeder、AuthBeans | gateway-service | 网关层配置 |

> 与契约 §2.1 的偏差（编译期依赖现实倒逼，记录决策）：
> - SessionService、obs(BadCaseService)、AgentProperties/ObsProperties 因被 rag(DocService/TextChunker) 与 agent 同时引用，
>   为避免 agent↔gateway 循环依赖，下沉到 common-core。P2 拆库后再按域下沉。

## 3. 双模式说明与决策

- **聚合启动（默认/对外）**：gateway 的 `RAGAgentApplication`（包 com.rag.agent）扫描全包，classpath 上同时有
  agent/rag/common 的 Bean，本地注入跑完整业务链路（无 RPC）。对外唯一入口 18080。
- **独立启动（模块自检）**：`AgentApplication`(18081)/`RagApplication`(18082) 各自带模块依赖的 classpath，
  因不依赖 gateway JAR，控制器不会被加载；仅做 Bean 装配 + actuator/health 自检。
- 包名纪律：四模块共用同一根包 com.rag.agent.*（split package），仅物理 JAR 边界不同——这是「业务逻辑零变更」
  下 import 零改动的关键。P2 引入 Nacos 后按服务拆独立包/独立 artifact 消除 split package。

## 4. Flyway 防重

- 仅 gateway-service 的 resources 含 db/migration/V1–V4，且 application.yml `spring.flyway.enabled=true`。
- agent/rag 独立 application.yml `spring.flyway.enabled=false`（注释说明），防止多服务重复迁移同一 schema。
- DB schema 与 main 完全一致，零新增表/字段。

## 5. 测试归属与 144 全绿证据

| 模块 | 测试数 | 内容 |
|---|---|---|
| common-core | 14 | llm 网关单测、TokenCounter、obs BadCase |
| rag-service | 64 | doc 回收/outbox/upload、embedding、parser、retrieve(BM25/RRF/rerank/permission/tokenizer)、tool |
| agent-service | 41 | 状态机/审批执行/MQ consumer/人审/截断/query/子代理、eval、RabbitMq 条件装配 |
| gateway-service | 25 | auth(18)、Flyway 资源断言(5)、GatewayProperties(2) |
| **合计** | **144** | 与 main 基线完全一致，零删减 |

`mvn clean package` BUILD SUCCESS（Reactor：common-core→rag-service→agent-service→gateway-service）。

## 6. 冒烟/联调证据

- gateway 聚合 18080 `/api/health`：`{status:UP, mysql/redis/milvus/minio/ollama 全 UP}`。
- agent 独立 18081 `/actuator/health`：`{status:UP}`；rag 独立 18082：`{status:UP}`（自检后已关闭独立实例）。
- e2e `scripts/e2e-demo.ps1` 打 gateway 18080：**PASS=10 FAIL=0**（上传→RAG→Agent→审批全链路）。
- async 默认模式日志 MQ 连接数 = 0（零 amqp）；5 容器 healthy 未动。

## 7. 已知局限 / P2 前置

- split package（同包多 JAR）仅 P1 过渡形态；P2 Nacos 阶段拆独立包/独立 artifact。
- 服务间目前本地方法调用（同进程）；P2 引入 Nacos 注册中心后改 RPC（OpenFeign 选型 ADR-01）。
- JPA 实体/仓储仍集中 common-core；P2 按 rag_doc / rag_agent 逻辑拆库后下沉。
- agent/rag 独立启动为临时 `spring-boot:run` 自检；生产独立部署需补镜像/启动脚本。
- 未引入 Sentinel/Seata（按契约 P3/P4 阶段）。
