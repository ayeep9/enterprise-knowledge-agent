# P2 短期改进落地报告（评审报告第三节 项 4–7）

> 落地日期：2026-10-15
> 范围：仅 P2 四项（审批执行异步化 / Flyway 迁移 / 工具执行防护+Reranker / 上下文丢失兜底）。
> 基线：Spring Boot 3.5.3、Java 17、原 80 测试全绿；本批新增 10 个用例，合计 **90 全绿**。

---

## 0. P2 验收摘要（每项实测）

| 项 | 验收点 | 实测结果 |
|---|---|---|
| 4 审批异步化 | approve 立即返回 QUEUED，不阻塞 HTTP | ✅ approve 响应 `latencyMs=44`，`executionState=QUEUED`，`finalAnswer=null` |
| 4 | 线程池异步执行高危工具 | ✅ 后台 `approval-exec-*` 线程执行删除 |
| 4 | 轮询接口看到状态流转 | ✅ 0.8s 后轮询 `GET /api/approvals/9`：`executionState=SUCCEEDED`，`finalAnswer` 含「已彻底删除」 |
| 4 | 文档被真正删除 | ✅ doc#14 已删（documents 10→9，接口列表无 14） |
| 5 Flyway | 既有库 baseline 后启动成功 | ✅ `baselined schema with version: 0` → 应用 V1/V2，数据完好（10 docs/13 sessions/67 msgs） |
| 5 | schema_history 落库 | ✅ `flyway_schema_history` 三行：baseline=0 / V1=init / V2=approval async execution，均 success=1 |
| 5 | 全新库从零建表 | ✅ 临时库 `rag_agent_flywaytest` 空库直接跑 V1+V2 成功，8 表+alice/bob 种子+新列齐全，验完已 DROP |
| 6 工具防护 | 只读瞬态失败重试、删除不重试 | ✅ ResilientExecutorTest：重试成功 / 耗尽停止 / 删除只调一次 |
| 6 Reranker | demo/llm 切换 + LLM 失败回退 demo | ✅ HybridRetrieverRerankTest：llm 抛异常回退 demo 输出 |
| 7 上下文丢失 | Redis ctx 缺失→拒绝执行+FAILED+错误码 | ✅ 删 Redis ctx 后 approve：`executionState=FAILED`、`errorCode=APPROVAL_CONTEXT_LOST`、doc#11 未被删 |
| 回归 | 天气 / 知识库问答 | ✅ 均正常返回，无报错 |

---

## 1. 改动文件清单

### 1.1 新增
| 文件 | 说明 |
|---|---|
| `config/AsyncConfig.java` | `@EnableAsync` + `approvalExecutor` 线程池 Bean（core/max/queue 可配，CallerRunsPolicy 不丢任务） |
| `config/ToolProperties.java` | `rag.tool.*`：timeout-seconds=15、retry-max-attempts=2、retry-backoff-ms=300 |
| `dto/response/ApprovalDetailDTO.java` | 审批详情轮询 DTO（含 executionState/finalAnswer/errorMessage/errorCode） |
| `service/tool/ResilientExecutor.java` | 统一重试工具类：只读重试、写/删不重试 |
| `resources/db/migration/V1__init.sql` | Flyway 基线迁移（8 表 + alice/bob 种子，去掉 CREATE DATABASE/USE） |
| `resources/db/migration/V2__approval_async_execution.sql` | approvals 加 4 列（execution_state/final_answer/error_message/error_code） |
| 测试 `db/FlywayMigrationTest.java` | 迁移脚本资源/关键语句断言（3 用例） |
| 测试 `tool/ResilientExecutorTest.java` | 重试/不重试路径（3 用例） |
| 测试 `retrieve/HybridRetrieverRerankTest.java` | reranker 切换与降级（2 用例） |

### 1.2 修改
| 文件 | 改动 |
|---|---|
| `entity/ApprovalEntity.java` | 新增 executionState/finalAnswer/errorMessage/errorCode 四字段 |
| `common/ErrorCode.java` | 新增 `APPROVAL_CONTEXT_LOST(3004)` |
| `repository/ApprovalRepository.java` | 新增 `updateExecutionState(id,state,finalAnswer,errorMessage,errorCode)` |
| `service/agent/HumanApprovalService.java` | approve 仅置位+投递异步任务；新增 `runApprovedTask`（异步线程重载 ctx、复核 APPROVED、执行/失败落库）与 `getDetail`；ApprovalResult 记录加 executionState/errorCode/errorMessage |
| `config/ApprovalProperties.java` | 新增嵌套 `execution` 线程池参数 |
| `controller/ApprovalController.java` | 新增 `GET /api/approvals/{id}` |
| `service/tool/WeatherTool.java` | geo/forecast 包 ResilientExecutor，超时改 `rag.tool.timeout-seconds` |
| `service/embedding/OllamaEmbeddingClient.java` | embed 包 ResilientExecutor（幂等纯计算） |
| `service/retrieve/HybridRetriever.java` | llm rerank 异常时回退 demo 策略 |
| `pom.xml` | 新增 flyway-core + flyway-mysql（BOM 托管 11.7.2） |
| `resources/application.yml` | ddl-auto=none + flyway 配置 + rag.approval.execution.* + rag.tool.* |
| `resources/application-docker.yml` | ddl-auto=none + flyway 配置 |
| `init/mysql/init.sql` | 头部加「已由 Flyway V1 托管，此文件仅为独立初始化参考」说明 |
| `docs/api.md`、`postman/rag-agent.postman_collection.json` | 新端点 + 3004 错误码 + approve 异步响应说明 |
| 测试 `HumanApprovalServiceTest`、`WeatherToolTest`、`EmbeddingClientTest` | 构造签名同步更新（注入执行器/重试器），新增异步流转与上下文丢失用例 |

---

## 2. 构建统计

- `mvn clean package` → **BUILD SUCCESS**
- 测试：**Tests run: 90, Failures: 0, Errors: 0, Skipped: 0**（原 80 + 新增 10）
- 产物 jar：`backend/target/rag-agent-backend-1.0.0.jar`（约 160 MB，2026-10-15 17:18:41）
- 运行后端 PID：**37288**，端口 **18080**，日志 `logs/prod-p2-backend.log`

---

## 3. 项 4：审批执行异步化 —— 为何选 @Async + 任务状态表，而非 RabbitMQ

### 3.1 选择
当前实现：`@EnableAsync` + 独立 `ThreadPoolTaskExecutor`（Bean 名 `approvalExecutor`），
approve 仅做 CAS 置位 `PENDING→APPROVED` + `executionState=QUEUED`，把高危工具投递到线程池异步执行；
执行进度/结果落 `approvals` 表，前端轮询 `GET /api/approvals/{id}`。

### 3.2 为什么暂不上 MQ
1. **无需新增中间件与运维面**：当前单机演示，引入 RabbitMQ 要多一个容器、集群、监控与重平衡，
   对「单实例、低审批量」的现状是过度设计；本项目已有的 Redis/MySQL 足够承载状态。
2. **状态天然落库**：执行状态（QUEUED/RUNNING/SUCCEEDED/FAILED）直接写 `approvals` 表，
   轮询接口即查库，无需额外状态存储；线程池只是「待执行队列」。
3. **任务规模匹配**：高危删除是低频人工操作，内存队列 + 库表状态完全够用。

### 3.3 多实例时迁移 MQ 的路径（已在代码注释标注）
- 把 `approvalExecutor.execute(...)` 换成 MQ 投递（RabbitMQ/RocketMQ），消息体 = approvalId；
- 消费者按 approvalId 执行高危工具，**幂等键 = approval_id**：消费前先查 `execution_state`，
  已 `RUNNING/SUCCEEDED` 则跳过，避免重启重投导致重复删除；
- 多实例下内存线程池无法跨节点共享队列，这是迁移 MQ 的触发点；
- 注意：MQ 投递后审批服务宕机会丢「QUEUED」任务，生产需结合「启动时扫描 QUEUED 超时任务重投」兜底。

### 3.4 关键纪律（已实现）
- 异步线程内用 taskId 从 Redis **重新 load 上下文**，不读请求线程 ThreadLocal；
- 执行前复核审批单仍为 `APPROVED` 且 `executionState=QUEUED`（防状态漂移/重复执行）；
- `__userId` 来自重载的 ctx，不信任模型；失败如实记 reason 审计 + bad case。

---

## 4. 项 5：Flyway 迁移说明

### 4.1 依赖
- `org.flywaydb:flyway-core` + `org.flywaydb:flyway-mysql`（Flyway 10+ MySQL 须独立模块），
  版本 **11.7.2**，均由 spring-boot-dependencies 3.5.3 BOM 托管（`mvn dependency:list` 实测）。

### 4.2 迁移脚本
- `V1__init.sql`：等价于 `init/mysql/init.sql` 的 8 表 + alice/bob 种子（去掉 `CREATE DATABASE/USE`，
  保留 `CREATE TABLE IF NOT EXISTS` + `INSERT IGNORE` 幂等）。
- `V2__approval_async_execution.sql`：给 `approvals` 加 `execution_state/final_answer/error_message/error_code`。
- `init/mysql/init.sql` 保留为独立初始化参考副本（头部注释说明），compose 挂载不动，双轨一致。

### 4.3 配置（application.yml / application-docker.yml）
```yaml
spring.jpa.hibernate.ddl-auto: none
spring.flyway:
  enabled: true
  baseline-on-migrate: true
  baseline-version: 0
```

### 4.4 两条路径验证结果
1. **既有库（当前 rag_agent，有数据）**：
   `Creating Schema History ... Successfully baselined schema with version: 0`
   → `Migrating to version 1 - init`（表已存在，IF NOT EXISTS 仅 warn，数据不动）
   → `Migrating to version 2 - approval async execution`（补 4 列）
   → `Successfully applied 2 migrations ... now at version v2`。
   文档/会话/消息数据完好（10 docs / 13 sessions / 67 msgs）。
2. **全新库（临时 rag_agent_flywaytest）**：
   空库直接 `Migrating to version 1` → `version 2` → `now at v2`，8 表 + alice/bob 种子 + 新列齐全；
   验完已 `DROP DATABASE rag_agent_flywaytest`。

---

## 5. 项 6：工具执行防护 + Reranker

### 5.1 ResilientExecutor（service/tool）
- 配置 `rag.tool.timeout-seconds=15`、`retry-max-attempts=2`、`retry-backoff-ms=300`。
- **只读/幂等工具**（weather geocode/forecast、embedding）：瞬态失败最多重试 N 次，固定退避；
- **删除类工具（delete_doc）：绝不重试**（副作用操作，注释已说明，一次失败即上抛）。
- 已接入：WeatherTool 两个 WebClient 调用（超时统一用 rag.tool.timeout-seconds）、OllamaEmbeddingClient.embed。
- 生产推荐：换 Resilience4j 指数退避 + 抖动 + 熔断。

### 5.2 Reranker demo ↔ llm 切换与降级
- 项目已有 `OverlapReranker`(demo=jieba 词重叠) 与 `LlmReranker`(llm=ModelGateway 打分)，
  `HybridRetriever` 按 `rag.retrieval.reranker=demo|llm` 选择（配置项早已存在）。
- 本批补齐：**llm 精排抛异常时回退 demo 词重叠**，不阻断问答主链路（HybridRetriever 内 try/catch + 找 demo 实现兜底）。
- LlmReranker 本身逐片段打分失败已回退 0 分；生产建议换交叉编码器（bge-reranker-v2-m3）。

---

## 6. 项 7：上下文丢失兜底

`HumanApprovalService.runApprovedTask` 在异步线程重载 Redis 上下文：
- `ctx == null` → **拒绝执行高危工具**：`executionState=FAILED`、`errorMessage=任务上下文已过期，请重新发起任务`、
  `errorCode=APPROVAL_CONTEXT_LOST`、reason 审计追加 `[上下文丢失]`、登记 bad case；
- 绝不无权限注入执行删除（实测：doc#11 在删 Redis ctx 后 approve，未被删除）。

---

## 7. 新增 / 变更接口

### 新增：`GET /api/approvals/{approvalId}`
轮询审批详情（P2 项4）。返回 `ApprovalDetailDTO`：
`approvalId, taskId, action, params, target, reason, status, executionState, finalAnswer, errorMessage, errorCode, requesterId, approverId, createdAt, resolvedAt`。

### 变更：`POST /api/approvals/{id}/approve`
由「同步执行并返回 finalAnswer」改为「仅置位 + 异步执行，立即返回」：
```json
{ "status":"APPROVED", "executionState":"QUEUED", "finalAnswer":null,
  "errorCode":null, "errorMessage":null, "agentSteps":[],
  "tokens":{...0}, "latencyMs":44, "taskId":"..." }
```
最终结果轮询 `GET /api/approvals/{id}` 获取。

### 新增错误码
`3004 APPROVAL_CONTEXT_LOST`（任务上下文已过期，请重新发起任务）。

### curl 示例
```powershell
# 1) 登录拿 token
curl.exe -s -X POST http://localhost:18080/api/auth/login -H "Content-Type: application/json" -d "{\"userId\":\"alice\"}"

# 2) 高危删除聊天 → 拿到审批编号 N
curl.exe -s -X POST http://localhost:18080/api/chat -H "Content-Type: application/json" -H "X-Auth-Token: <token>" -d "{\"sessionId\":14,\"message\":\"帮我删除文档 docId=14\"}"

# 3) 批准（立即返回 QUEUED）
curl.exe -s -X POST http://localhost:18080/api/approvals/9/approve -H "Content-Type: application/json" -H "X-Auth-Token: <token>" -d "{}"

# 4) 轮询直到 SUCCEEDED / FAILED
curl.exe -s http://localhost:18080/api/approvals/9 -H "X-Auth-Token: <token>"
```

---

## 8. 运行态
- 后端新 jar：`backend/target/rag-agent-backend-1.0.0.jar`（2026-10-15 17:18:41）
- 运行 PID：**37288**，端口 18080，日志 `logs/prod-p2-backend.log`
- Flyway：既有库已 baseline=0 并应用 V1/V2；后续 schema 变更一律新增 `V{n}__*.sql`。

## 9. 独立对抗复核结果（2026-10-15）

独立冒烟 sub-agent 黑盒实测（未改代码），全部通过：

| 复核项 | 结果 | 关键证据 |
|---|---|---|
| 审批异步化 | PASS | approve 立即返回 executionState=QUEUED；轮询 GET /api/approvals/{id} 至 SUCCEEDED，文档删除完成 |
| CAS 防重 | PASS | 同单二次 approve → code=3003，目标文档仅删一次 |
| Flyway 迁移 | PASS | flyway_schema_history 三行全 success（Baseline/V1 init/V2 approval async）；重启不重复执行 |
| 数据持久化 | PASS | documents=9/sessions=15/messages=79/approvals=11/users=2 |
| 上下文丢失兜底 | PASS | 删除 Redis agent:ctx 后 approve → executionState=FAILED，errorCode=APPROVAL_CONTEXT_LOST，文档未误删 |
| 知识库回归 | PASS | DECISION(RAG)→SUB_AGENT(RAG)→ANSWER，tokens=2405 |
| 天气工具回归 | PASS | DECISION(WEATHER)→SUB_AGENT(WEATHER)→ANSWER，乌鲁木齐 4.0℃ |
| 认证 | PASS | 无认证头 401；token 鉴权生效 |

运行态：复核期后端 PID=15156（18080）。Ollama serve 需手动拉起，与后端无关。