# 分布式架构契约（Distributed Design Contract）— feature/distributed-agent

> 分支：`feature/distributed-agent` ｜ 基线来源：`main@35e4a5a`（单机稳定快照）
> 状态：**v0.2（P1 多模块拆分已落地，见 docs/distributed-p1.md）**
> 定位：本契约**仅适用于分布式演进分支**，与单体 main 的 `docs/design-contract.md`（FROZEN SPEC v1.0，单机基线）严格区分。

---

## 1. 分支铁律（最高优先级，先于一切技术决策）

| 规则 | 说明 |
|---|---|
| R1 | main 分支**永久保留单机演示基线**：完整可编译、`e2e-demo.ps1` 10/10 开箱可用；main 后续仅接受 bug 修复与文档微调，**不再新增单体功能** |
| R2 | **禁止将 feature/distributed-agent 的任何代码合并回 main**（含 squash/ cherry-pick/ rebase 到 main） |
| R3 | 分布式演进代码**只允许**在 feature/distributed-agent 分支开发；禁止跨分支交叉提交（feature 的 commit 不得出现在 main，反之亦然） |
| R4 | main 分支**不引入** Nacos / Seata / Sentinel，不做模块拆分、微服务化 |
| R5 | 分布式分支引入 Nacos / Seata / Sentinel 等中间件**不影响 main**（独立配置、独立文档） |

> 违反 R1–R5 中任何一条即视为污染基线，须立即回滚并复盘。

## 2. 目标架构（演进蓝图，P1 起分阶段落地）

单体现状（main）：单进程 SpringBoot3 `rag-agent`，自研 ReAct 状态机 + 混合检索 + 工具路由 + 人工审批 + MQ 异步执行。

分布式目标（feature，三段拆分）：

```
                    ┌──────────────────────────────────────────────┐
   前端(Web) ──────▶│  gateway-service（接入层）                      │
                    │  认证/会话/路由聚合/流式转发/限流(Sentinel)      │
                    └──────────────┬───────────────────────────────┘
                          RPC/HTTP ↓
        ┌─────────────────────────┼───────────────────────────────┐
        ▼                         ▼                               ▼
┌───────────────┐        ┌──────────────────┐            ┌──────────────────┐
│ agent-service │        │   rag-service    │            │ 共享基础设施       │
│ Agent编排/会话  │◀──────▶│ 检索/向量/文档/权限 │◀──────────▶│ MySQL/Redis/Milvus │
│ ReAct/工具/审批 │  RPC   │  RAG/BM25/Rerank │            │ MinIO/RabbitMQ    │
└───────────────┘        └──────────────────┘            └──────────────────┘
```

### 2.1 模块职责（P1 拆分目标）

| 服务 | 职责 | 关键能力（从单体迁移） |
|---|---|---|
| `gateway-service` | 接入层：认证（token/BCrypt 迁移）、会话路由、请求聚合、流式转发、Sentinel 限流熔断、OpenAPI 聚合 | AuthService、SessionService、ChatController 入口 |
| `agent-service` | Agent 编排：自研 ReAct 状态机、工具路由、子代理（Rag/Weather）、人工审批、消息截断、Token 统计 | MainAgent、AgentStateMachine、ReActLoop、HumanApprovalService |
| `rag-service` | 检索与文档：上传解析、分片、Embedding、Milvus 向量 + BM25 + RRF + Rerank、权限过滤、回收站/发件箱补偿 | DocService、HybridRetriever、Bm25Index、MilvusVectorStore、OutboxCompensationScheduler |

### 2.2 端口规划（占位，落地时实测避让）

| 服务/组件 | 端口（占位） | 说明 |
|---|---|---|
| gateway-service | 18080（沿用） | 对外唯一入口 |
| agent-service | 18081 | 内部 RPC/HTTP |
| rag-service | 18082 | 内部 RPC/HTTP |
| Nacos | 18848/18849 | 配置中心 + 注册中心（Docker 优先；D:\Nacos\nacos 兜底） |
| Seata | 18091/18092 | 事务协调器（D:\Seata\seata-server-1.7.1\seata 兜底） |
| Sentinel | 18093 | 控制台（可选） |

> 全部端口沿用「高位端口 + 实测避让 + 冲突调整并同步文档」纪律（同容器启动计划规范）。

## 3. 基础设施选型（feature 分支评估接入，优先 Docker，D 盘兜底）

| 能力 | 选型 | 优先级 | 兜底 | 落地阶段 |
|---|---|---|---|---|
| 配置中心/注册中心 | **Nacos**（配置中心 + 服务注册发现） | Docker 容器 | `D:\Nacos\nacos` 本地启动 | P2 |
| 分布式锁 | **Redis**（Redisson 或 SETNX+重试） | 既有 rag-redis（16379） | `D:\redis` | P3 |
| 分布式事务 | **Seata AT 模式**（或 发件箱+本地消息表演进） | Docker 容器 | `D:\Seata\seata-server-1.7.1\seata` | P4 |
| 限流熔断 | **Sentinel**（gateway 入口限流、RPC 熔断） | Docker/接入依赖 | `D:\Sentinel` 控制台 | P5 |
| 链路追踪 | **Micrometer Tracing + Zipkin/SkyWalking** | 容器 | 文件日志 + traceId（现有） | P6 |
| 消息队列 | RabbitMQ（**已落地**，多实例演进 quorum queue） | rag-rabbitmq（15672） | — | 已具备 |

### 3.1 Nacos 配置中心约束（P2 生效）
- 配置项按 `{service}-{profile}.yaml` 分组；单体 `application.yml` 的 `rag.*` 全量配置迁移为 Nacos dataId，**保留本地 bootstrap 兜底**（Nacos 不可达时降级本地配置启动）。
- 密钥类配置（api-key/DB 密码）走 Nacos 加密配置或环境变量注入，禁止明文入库。

### 3.2 分布式锁约束（P3 生效）
- 适用点：`OutboxCompensationScheduler` 重扫、`RecyclePurgeScheduler` 过期清理、发件箱补偿（多实例必须防并发重扫，目前单实例同步锁）。
- 锁 key 规范：`rag:lock:{业务域}:{目标}`；TTL 必须覆盖任务最长执行时间；释放必须校验持有者（防误删他人锁）。
- 演示代码可用 SETNX+expire 简化；生产推荐 Redisson `tryLock`（看门狗自动续期）。

### 3.3 Seata 约束（P4 生效）
- AT 模式 + MySQL 共享库；**禁止**把 Seata 引入 main 分支。
- 现有「事务性发件箱」（recycle_outbox，REQUIRES_NEW 留痕）作为**不依赖 Seata 的降级/并行方案**保留：跨服务一致性优先消息驱动 + 幂等消费，Seata 仅用于确需强一致的单体事务拆分场景。
- 全局事务超时、回滚日志清理（undo_log）纳入运维规范。

### 3.4 Sentinel 约束（P5 生效）
- gateway 入口：QPS 限流 + 慢调用熔断；agent-service RPC：熔断降级（返回降级文案不拖垮下游）。
- 规则文件版本化入库（`resources/sentinel/*.json`），生产从 Nacos 动态下发。

### 3.5 链路追踪约束（P6 生效）
- 现有 `TraceFilter`（MDC traceId）升级为 Micrometer Tracing 标准（W3C traceparent），跨服务透传 traceId/spanId。
- 采样策略：演示全量；生产按流量比例采样 + 错误必采。

## 4. 数据层策略

| 数据 | 现状（main） | 分布式规划 |
|---|---|---|
| MySQL `rag_agent` | 单库单表（文档/权限/审批/会话/outbox） | 按服务拆库或逻辑隔离：`rag_doc`（文档/权限/回收站）、`rag_agent`（会话/审批/评测）；跨库事务走 Seata 或发件箱 |
| Milvus `rag_chunks` | 共享 collection | 保持共享（写入方仅 rag-service），collection 名不变避免重嵌 |
| MinIO `rag-docs` | 共享桶 | 保持共享，对象键含服务前缀 |
| Redis | 会话/token/锁 | 保持共享实例，key 加服务前缀（`rag:{svc}:...`） |
| RabbitMQ | 审批异步（已落地） | 多实例 quorum queue；新增跨服务事件（文档变更→检索重建） |

## 5. 兼容与演进纪律

1. **逐步迁移**：每阶段先在 feature 分支内保持「单体可运行」退化路径（配置开关/Profile），分布式能力逐步点亮，禁止一次性大爆炸重构。
2. **契约冻结**：对外 API（聊天/文档/审批/评测/回收站）语义与 main 保持一致，gateway 层做协议兼容，前端零改动。
3. **Flyway 纪律**：数据库迁移仍走版本化脚本；各服务共享库时以 `V{n}__{svc}_*.sql` 命名分区，禁止跨服务脚本互相依赖。
4. **观测**：Metrics（Micrometer）+ 日志 traceId + bad case 体系随服务拆分同步迁移，不降级。

## 6. 开放问题 / ADR 占位

- [ ] ADR-01：RPC 选型（OpenFeign + Spring Cloud / 自研 HTTP 客户端 / gRPC）
- [ ] ADR-02：库拆分粒度（拆库 vs 逻辑隔离）与 Seata 引入时机
- [ ] ADR-03：Nacos 配置中心迁移顺序与灰度
- [ ] ADR-04：Sentinel 规则来源（文件 vs Nacos 动态）

## 7. 文档版本

| 版本 | 日期 | 变更 |
|---|---|---|
| v0.1 | 2026-10-16 | 分支初始化：契约骨架、目标架构、中间件选型、铁律 |
| v0.2 | 2026-10-16 | P1 落地：拆为 common-core/rag-service/agent-service/gateway-service 四 Maven 模块；同包名物理迁移、业务零变更；144 测试全量迁移；gateway 聚合 18080 + agent 18081/rag 18082 独立自检；仅 gateway 跑 Flyway。详见 docs/distributed-p1.md |
| v0.3 | 2026-10-16 | P2/P3：Nacos 注册发现（standalone 18848），三服务名 rag-gateway/rag-agent/rag-rag；独立可执行 jar 用 classifier=exec 避免破坏依赖布局 |
| v0.4 | 2026-10-17 | P4-1 首commit：OpenFeign 接入，仅打通 gateway→rag /internal/retrieve 边界；call-mode=local 默认回滚 |
| v0.5 | 2026-10-17 | P4-1 全链路补完：三进程独立（gateway 18080/agent 18081/rag 18082）；gateway→agent chat+approval、agent→rag retrieve、gateway→rag doc 全契约 Feign 远程化；/internal 全端点 + X-Internal-Token 内部鉴权；Feign 重试关闭；call-mode 三模式可切；e2e 跨进程 10/10；153 测试全绿。详见 docs/distributed-p4-openfeign.md |
| v0.6 | 2026-10-17 | P4-2 Seata AT 分布式事务：client org.apache.seata:2.5.0 + server seataio/seata-server:2.0.0（Docker，file 注册 18091，因 Nacos3.x 与内置 nacos-client1.4.2 不兼容）；undo_log 走 gateway Flyway V5（feature 专属，main Schema 零变更）；场景=审批态(agent RM1)+文档软删(rag RM2)，@GlobalTransactional 包裹，XID 经 TX_XID 头跨 Feign 传播；成功/回滚/降级三组实测通过；e2e 10/10；153 测试全绿。详见 docs/distributed-p4-seata.md |
| v0.7 | 2026-10-17 | P5-A SSE 流式远程化：sse.mode=local(默认)|remote 双模式；gateway 唯一维持 SSE 长连接，agent 新增内部 POST /internal/chat/stream（X-Internal-Token 强制，不对外开 SSE）；gateway 用 WebClient Streaming（不用 Feign）逐事件透传 step/delta/done；SseSessionRegistry 连接池断连回收；local e2e 10/10、remote curl -N 透传+401 拦截+连接 active1→0 无泄漏；155 测试全绿（+2）；业务逻辑零变更（MainAgent 编排不动）。详见 docs/distributed-p5a-sse.md |
| v0.8 | 2026-10-18 | P5-B Sentinel 流控：gateway 入口 HTTP QPS 限流（自实现 OncePerRequestFilter 用 SphU，/api/** 纳入；SSE 超限下发 event:error 禁静默断）+ Feign RPC 熔断降级（feign.sentinel.enabled，agent/rag 容错）；规则 dataId rag-gateway-flow/degrade-rules.json 存 Nacos，类路径 sentinel-rules.json 兜底；sentinel.enabled 默认 true，false 退回 P5-A；实测入口限流 4299/SSE error 事件/agent 宕机优雅降级/开关反 e2e 10/10；155 零回归。详见 docs/distributed-p5b-sentinel.md |

### 2.1.1 P1 落地后包结构（v0.2）

```
common-core   ← common/dto/UserContext、service/llm、entity+repository、service/session、service/obs、Llm/WebClient/Redis/Agent/Obs 配置
rag-service   ← service/{doc,parser,retrieve,embedding,vector,tool} + Milvus/MinIO/Tika/分词配置
agent-service ← service/{agent,eval} + AsyncConfig/RabbitMqConfig/ApprovalProperties
gateway-service← controller/*、service/{auth,chat}、UserContextFilter、RAGAgentApplication、application.yml、db/migration
```
- 依赖 DAG：common-core ← rag-service ← agent-service ← gateway-service（禁止反向）。
- 双模式：gateway 聚合扫描全包本地调用（无 RPC）；agent/rag 独立启动仅做 health 自检。
- 偏差记录：SessionService/obs/AgentProperties/ObsProperties 因 rag 与 agent 共用下沉 common-core（P2 拆库再下沉）。
