# P4c 方案报告：审批异步执行换 RabbitMQ 持久化

> 编写日期：2026-10-16
> 状态：**已落地（容器部署 + 真实联调完成）**，2026-10-16。
>   - 阶段一（2026-10-16）：代码就绪——pom/条件装配/投递抽象/消费者/测试全部落地，
>     默认 `rag.approval.executor=async` 零 MQ Bean、零连接；143 测试全绿；e2e 10/10。
>   - 阶段二（2026-10-16，本次）：容器落地——本机已缓存 `rabbitmq:3.13-management`（3.13.7），
>     compose 增加 `rag-rabbitmq`，五容器全 healthy；mq 模式真实联调 a-f 全通过；
>     最终切回 async 默认模式运行（e2e 10/10，零 MQ 连接）。
> 关联：承接 `docs/prod-p2.md` 项4（审批异步化），解决其「单实例内存线程池重启丢任务」缺口。

---

## 0.0 容器落地 + 真实联调记录（阶段二，2026-10-16）

**部署**：`docker compose up -d rag-rabbitmq`，镜像 `rabbitmq:3.13-management`
（RepoDigest `rabbitmq@sha256:e582c0bc7766f3342496d8485efb5a1df782b5ce3886ad017e2eaae442311f69`，运行版 3.13.7）。
端口落地前实测 15672/25672 FREE，按既定方案映射：宿主 15672→容器 5672（AMQP）、宿主 25672→容器 15672（Management）；
凭据 ragmq/ragmq2026；卷 rag-rabbitmq-data；网络 rag-agent-net。五容器（mysql/redis/minio/milvus/rabbitmq）全 healthy。

**真实联调证据（a–f）**：
- a. mq 模式启动（命令行 `--rag.approval.executor=mq --spring.rabbitmq.*=localhost:15672/ragmq/ragmq2026`）：
  日志 `[RabbitMqConfig] 连接工厂就绪 localhost:15672` + `Created new connection: amqp://ragmq@127.0.0.1:15672/`，
  队列 `rag.approval.queue`/`rag.approval.dlq` durable、各 1 consumer。
- b. 端到端高危删除：HTTP 线程 `[io-18080-exec-8]` 仅投递消息；消费者线程 `[ntContainer#1-1]` 执行删除，
  approvalId=25 走 QUEUED→SUCCEEDED，doc 被软删（/docs 无、/recycle 有）。**删除发生在消费者线程而非 HTTP 线程**。
- c. 持久化（核心价值）：listener-auto-startup=false 下 approve→消息落 durable 队列（messages=1, consumers=0）；
  **杀掉 JVM 后消息仍在 broker（1 条）**；重启启用消费者后 `[ntContainer#0-1]` 自动捞起 approvalId=26 并执行 ok=true，
  队列排空。证明 @Async 内存线程池重启丢任务的缺口已由 MQ 持久化解决。
- d. 幂等：management API 向 exchange 重发同 approvalId=26（已 SUCCEEDED）消息 →
  `[ApprovalExecutionService] 跳过执行 id=26: 非 APPROVED+QUEUED（execState=SUCCEEDED）`，未重复删文档。
- e. DLQ 留痕（V1 复核后补齐，见下「DLQ 接线修复」）。
- f. 切回 `rag.approval.executor=async`（默认）：日志零 RabbitMqConfig/零 amqp 连接，e2e 10/10。

**DLQ 接线修复（2026-10-16，V1 独立复核发现的真实缺口）**：
- 问题：① stateless 重试耗尽后默认 `dropped on recovery` 静默丢弃，不进 DLQ；② 监听容器未显式
  `defaultRequeueRejected=false`，基础设施异常存在无限 requeue 风险；③ DLQ 监听器复用主队列的
  Jackson 转换器，遇到不可反序列化的毒消息会在 DLQ 上再次失败被丢弃。
- 修复（`RabbitMqConfig` / `ApprovalMqConsumer`）：
  1. 主队列声明 `x-dead-letter-exchange=rag.approval.dlx` + `x-dead-letter-routing-key=approval.dlq`（broker 实测确认）；
  2. 主监听容器显式 `defaultRequeueRejected=false`，且重试拦截器换 `RejectAndDontRequeueRecoverer`——
     maxAttempts=3 退避耗尽后 nack(requeue=false)，经 DLX 路由进 DLQ（不再静默丢弃/无限 requeue）；
  3. 新增 `dlqListenerContainerFactory`（SimpleMessageConverter、无重试、defaultRequeueRejected=false），
     DLQ 监听器改用它——任何正文（含毒消息）都能原样留痕。
- 语义分层（by-design）：
  - **业务异常**（工具执行失败 / 上下文丢失 APPROVAL_CONTEXT_LOST）由 `ApprovalExecutionService.execute()`
    收敛为 DB 终态（FAILED）后正常 return、消费者 ack，**不进 DLQ**——实测 approvalId=34：
    删 `agent:ctx:*` 后 approve → `上下文丢失，拒绝执行高危工具 id=34` → DB `execState=FAILED / errorCode=APPROVAL_CONTEXT_LOST`，
    消息 ack、DLQ 无新消息。
  - **基础设施/转换异常**（Redis/DB 挂导致 load 抛错、毒消息反序列化失败）逃逸到容器 → 重试耗尽 → DLQ 留痕。
- 复验证据：
  - 毒消息 `POISON4 {{{` → `RejectAndDontRequeueRecoverer: Retries exhausted` → broker 带 `x-death[reason=rejected,queue=rag.approval.queue]` 头路由进 DLQ →
    `[ApprovalMqConsumer][DLQ] 审批任务进入死信... body=POISON4 {{{ | headers={x-death=...}`（与此前「静默丢弃」对照）；
  - mq 模式 e2e 10/10；切回 async 日志零 amqp、e2e 10/10。
- 单测：新增 `mqMode_mainQueueDeclaresDlqArgs`（断言主队列 DLX 参数）；144 测试全绿。

**回滚**：切回 async 即恢复（MQ Bean 整体不加载）；git diff 仅 `docker-compose.yml` + 联调脚本，无 Java/Flyway 变更；
MQ 容器停掉不影响 async 模式（async 不连 broker）。

---

## 0. 代码就绪落地记录（阶段一，2026-10-16）

### 0.1 已确认决策
1. 引入 MQ 容器 `rag-rabbitmq`，保留 `rag.approval.executor=async|mq` 双模式开关与回滚；
2. 端口：AMQP 宿主 **15672→5672**、Management **25672→15672**；凭据 `ragmq/ragmq2026`；
   落地时若端口冲突则调整并同步 compose/README/本文件；
3. DLQ 死信本期仅**完整日志留痕**（approval_id、headers、异常原因），不自动重放（留后续迭代）。

### 0.2 代码改动
- 新增依赖 `spring-boot-starter-amqp`（BOM 托管，实测 **spring-rabbit/spring-amqp 3.2.5 / amqp-client 5.25.0**）；
- **全局排除 `RabbitAutoConfiguration`**（application.yml `spring.autoconfigure.exclude`），
  仅加依赖也不会自动连 MQ；MQ Bean 全由 `config/RabbitMqConfig` 在 `executor=mq` 条件下提供；
- 提炼共享执行 `ApprovalExecutionService.execute(approvalId)`，@Async 与 MQ 消费者共用，杜绝双实现漂移；
- 投递抽象 `ApprovalTaskDispatcher`：`AsyncApprovalTaskDispatcher`（默认/matchIfMissing）与
  `MqApprovalTaskDispatcher`（条件 mq）互斥装配；
- `ApprovalMqConsumer`：主队列按 approvalId 调执行服务（幂等=非 QUEUED 即跳过），DLQ 监听留痕；
- DB schema **零变更**（复用现有 approval 四列，状态机 QUEUED→RUNNING→SUCCEEDED/FAILED 完全对齐）。

### 0.3 验证结果
- `mvn clean package` → BUILD SUCCESS，**Tests run: 135（基线 127 + 新增 8），Failures/Errors=0**；
  新增：RabbitMqConditionConfigTest(2)、ApprovalExecutionServiceTest(4)、ApprovalMqConsumerTest(2)；
- 默认 async 模式启动：日志**无任何 amqp/rabbit/5672 连接字样**（零 MQ Bean 确认），健康 UP；
- `scripts/e2e-demo.ps1` **10/10 PASS**（含异步审批 QUEUED→SUCCEEDED 回归）。

### 0.4 阶段二前置（待办）
- 本机无 rabbitmq 镜像缓存，Docker Hub blob 受限——**网络恢复后先 `docker pull rabbitmq:3.13-management`**；
- compose 增加 `rag-rabbitmq`（见 container-startup-plan.md 端口规划小节）；
- 切 `rag.approval.executor=mq` 并做真实 broker 联调（本期未做，无 broker 可连）。

---

## 1. 现状与动机

### 1.1 当前 @Async 方案（prod-p2 已上线）
- `approve`：先 `casResolvePENDING(PENDING→APPROVED)`，再 `updateExecutionState(QUEUED)`，
  然后 `approvalExecutor.execute(() -> runApprovedTask(id))`，HTTP 立即返回 `QUEUED`。
- `runApprovedTask`：线程池内从 Redis 重载 `AgentContext` → 复核 `APPROVED && QUEUED` →
  `RUNNING` → 执行高危工具 → `SUCCEEDED/FAILED` 落 `approvals` 表。
- 前端轮询 `GET /api/approvals/{id}` 读 `executionState/finalAnswer/errorMessage/errorCode`。

### 1.2 已知缺口（review-report-r2 观察 #1）
- `approvalExecutor` 是 **JVM 内存线程池**，任务队列在进程内存：
  1. **后端重启/崩溃时，`QUEUED`（甚至 `RUNNING` 未完成）的任务直接丢失**，
     审批单永久卡在 `QUEUED/RUNNING`，需人工介入；
  2. **无法水平扩展**：多实例部署时，消息被 approve 所在实例的线程池私有，其他实例无法分担；
  3. 无投递确认、无重试退避、无死信兜底。
- 目标：用 **RabbitMQ** 作为持久化任务队列——approve 只发消息，消费者集群幂等执行，
  重启不丢、多实例可消费、失败有重试与死信。

---

## 2. RabbitMQ 容器规划

### 2.1 命名空间（严格沿用本项目约定）
| 项 | 值 | 说明 |
|---|---|---|
| project | `rag-agent-prod` | 沿用 compose 顶层 name |
| 容器名 | `rag-rabbitmq` | 与 rag-mysql/rag-redis 同风格 |
| 网络 | `rag-agent-net` | **复用现有 bridge 网络**，不新建 |
| 数据卷 | `rag-rabbitmq-data` | 命名卷，与 rag-mysql-data 等并列 |
| 镜像 | `rabbitmq:3.13-management`（建议） | 官方 3.13 LTS 线 management  flavor；网络恢复后可追 4.x |

> ⚠️ **关键前置风险（实测）**：当前本机 `docker images` **未缓存任何 rabbitmq 镜像**。
> 本项目一直走「本机已缓存官方镜像离线启动」路线（Docker Hub 直连 blob 超时被墙，见 compose 头注）。
> 因此新增 rag-rabbitmq 前，**必须先在网络恢复时 `docker pull rabbitmq:3.13-management` 并缓存成功**，
> 否则 `docker compose up` 会因拉不到镜像失败。这是本方案能否落地的硬前置。

### 2.2 端口映射（已实测本机占用）
实测结论（`Get-NetTCPConnection -State Listen`，2026-10-16）：
- 本机已占用：`6379`（kb-redis）、`9091`（kb-milvus）、`19530`（kb-milvus）、
  `13306`（rag-mysql）、`16379`（rag-redis）、`19000/19001`（rag-minio）、`19531/19092`（rag-milvus）、`18080`（后端）。
- RabbitMQ 默认端口 **5672、15672 本机均空闲**；候选 `15672/25672/15673/15682` 实测全部 free。

按本项目「宿主端口 = 容器端口 + 10000」惯例（Redis 16379=6379+10000、MySQL 13306=3306+10000）建议：

| 用途 | 宿主端口 | 容器端口 | 实测 |
|---|---|---|---|
| AMQP 协议 | **15672** | 5672 | free（与既有端口零冲突） |
| Management UI | **25672** | 15672 | free（浏览器访问 `http://localhost:25672`） |

> 备选：若不希望宿主 AMQP 占用 15672（个别软件会默认探测该端口），可改为宿主 `25672→5672`、`15682→15672`，
> 二者均已实测空闲，待拍板。

### 2.3 凭据与账号（.env 新增，沿用 rag-* 前缀）
- compose 环境变量：`RABBITMQ_DEFAULT_USER=ragmq`、`RABBITMQ_DEFAULT_PASS=<强随机，写入 .env>`。
- 业务 vhost：建议 `/rag`（隔离演示/生产），管理端只开给内网。

### 2.4 compose 依赖顺序与 healthcheck
- `rag-backend` 的 `depends_on` 增加 `rag-rabbitmq: condition: service_healthy`；
- RabbitMQ 先于后端就绪（等待 AMQP 端口可用），避免后端启动连不上 broker；
- healthcheck 建议（management flavor 自带 rabbitmqctl）：
  ```yaml
  healthcheck:
    test: ["CMD", "rabbitmq-diagnostics", "-q", "ping"]
    interval: 15s
    timeout: 10s
    retries: 10
    start_period: 30s
  ```
- `restart: unless-stopped`、`pull_policy: missing`（与现有服务一致）。

---

## 3. pom 依赖

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-amqp</artifactId>
</dependency>
```
- 版本**由 spring-boot-dependencies 3.5.3 BOM 托管**，不写死版本号。
- 实测 BOM（`spring-boot-dependencies-3.5.3.pom`）：
  - `spring-amqp.version = 3.2.5`（spring-amqp-bom）
  - `rabbit-amqp-client.version = 5.25.0`（底层 amqp-client）
- 连接参数走 `spring.rabbitmq.*`（host/port/username/password/vhost），容器模式指向 `rag-rabbitmq:5672`。

---

## 4. 投递与消费设计

### 4.1 拓扑
- Exchange：`rag.approval.exchange`（direct）；
- Routing key：`approval.execute`；Queue：`rag.approval.queue`；
- DLX：`rag.approval.dlx`（direct），死信队列：`rag.approval.dlq`；
  消费失败超阈值 → 拒绝且不重回主队列 → 进入 DLQ 待人工/重试。

### 4.2 投递（approve 路径改造）
`approve` 流程保持「先 CAS 抢锁」：
1. `casResolvePENDING(PENDING→APPROVED)`；抢锁失败仍抛 `APPROVAL_STATE_CHANGED`；
2. `updateExecutionState(QUEUED)`；
3. **发消息**（而非 `approvalExecutor.execute`）：消息体 `{approvalId, docId, taskId, userId, ctxId}`，
   `deliveryMode=Persistent`（消息落盘，broker 重启不丢）。
   - 开关 `rag.approval.executor=mq` 时走此分支；`=async` 时维持现有线程池分支（见 §5）。

### 4.3 消费与幂等（关键）
消费者 `@RabbitListener(queues="rag.approval.queue")`：
1. 按 `approvalId` **重新从 DB 加载审批单**；
2. **幂等键 = approval_id**：仅当 `status=APPROVED && executionState=QUEUED` 才继续；
   否则（已 RUNNING/SUCCEEDED/FAILED，或重复投递）直接 `ack` 跳过——**多实例/重投绝不重复执行删除**；
3. `updateExecutionState(RUNNING)` → 从 Redis 重载 `AgentContext`（ctx=null 仍走现有
   `APPROVAL_CONTEXT_LOST` 拒绝逻辑）→ 注入 `__userId` → 执行高危工具；
4. 成功 `SUCCEEDED + finalAnswer`，失败 `FAILED + errorMessage/errorCode`，写会话与 bad case。

### 4.4 状态流转（与现有 executionState 对齐）
`QUEUED(broker 投递) → RUNNING(消费者取件) → SUCCEEDED / FAILED`。
状态机语义不变，仅「队列载体」从内存线程池换成 MQ。

### 4.5 失败重试与死信
- 消费异常（瞬态，如 MinIO/Milvus 短暂不可用）：**有限重试 2–3 次**（spring-retry 或
  消费者内退避后 `nack(requeue=true)`，固定/指数退避）；
- 超过阈值仍失败：`nack(requeue=false)` → 消息进 **DLX/DLQ**，审批单落 `FAILED` + errorMessage，
  由人工在 Management UI 查 DLQ 后决定重放或丢弃；
- **删除类操作幂等**：即便 DLQ 重放，消费者第 2 步的「非 QUEUED 即跳过」保证不会二次删除。

### 4.6 多实例保证
- 队列持久化 + 消息持久化：broker 重启不丢；
- 消费者天然负载均衡（多实例同 queue 竞争消费）；
- DB 状态机 + approval_id 幂等键 = 至少一次投递下的恰好一次执行效果。

---

## 5. 替换路径与回滚方案

### 5.1 渐进切换（配置开关）
新增 `rag.approval.executor = async | mq`（默认 `async`，保持现状）：
- `async`：走现有 `approvalExecutor`（**代码保留，不删**）；
- `mq`：approve 发 MQ，由新消费者执行（执行体复用现有 `runApprovedTask` 核心逻辑，仅替换「投递方式」）。
- 落地顺序：①加依赖与 MQ 配置（默认 async，不影响运行）→ ②加生产者/消费者（开关默认关）→
  ③灰度切 `mq` 观察 → ④稳定后默认 `mq`。

### 5.2 回滚
- 回滚 = 把 `rag.approval.executor` 切回 `async`，重启即恢复内存线程池执行；
- RabbitMQ 容器下线/不启动**不影响 async 模式**运行（mq 分支仅在开关打开时才连 broker）；
- DB schema 不变（复用现有 executionState 四列），无数据迁移负担。

### 5.3 对现有测试/文档影响
- `HumanApprovalServiceTest`：现有用例用同步执行器断言 QUEUED→SUCCEEDED/FAILED，
  **保留 async 路径不破坏**；mq 路径新增独立测试（用 `@MockBean AmqpTemplate` 验证 approve 发消息、
  消费者幂等跳过非 QUEUED）。
- `docs/api.md`：接口不变（仍是 approve + 轮询详情），仅在 prod-p4c 注明实现换 MQ；
- `docs/prod-p2.md`：补一段「生产多实例已迁移 MQ（见 prod-p4c）」。

---

## 6. 风险与待确认项

### 6.1 风险
| 风险 | 说明 | 缓解 |
|---|---|---|
| **镜像拉取（硬前置）** | 本机无 rabbitmq 缓存，Docker Hub blob 被墙 | 网络恢复后先 `docker pull rabbitmq:3.13-management` 并缓存；否则本方案无法容器化落地 |
| 端口冲突 | 已实测 15672/25672 空闲 | 上线前再 `Get-NetTCPConnection` 复核一次 |
| 运维面 +1 | 多一个容器/卷/监控/凭据 | healthcheck + restart 策略；管理 UI 仅内网 |
| 消息积压/重启 | broker 自身持久化 | `disk persistence`（默认）；生产高可用再考虑镜像队列/quorum queue |
| 重复消费 | 至少一次语义 | approval_id 幂等键（§4.3）兜底 |

### 6.2 需要用户拍板
1. **是否接受新增一个容器** `rag-rabbitmq`（约 150MB+ 镜像）？当前规模是否真的需要 MQ，
   还是「重启时扫描 stuck QUEUED 任务重投」的轻量方案已够？
2. **端口方案**：AMQP `15672→5672` + Mgmt `25672→15672`，还是改用 `25672→5672` + `15682→15672`？
3. **凭据**：`RABBITMQ_DEFAULT_USER=ragmq` + 随机密码写入 `.env` 是否可接受？
4. **镜像 tag**：`rabbitmq:3.13-management` 还是等网络恢复追 4.x-management？
5. 是否要 DLQ + 人工重放流程，还是失败即落 `FAILED` 由审批人重新发起任务即可。

---

## 7. 版本号与实测结论汇总
- spring-boot-starter-amqp：BOM 托管 **Spring AMQP 3.2.5** / amqp-client **5.25.0**（已从 BOM pom 核实）。
- 本机端口实测空闲：AMQP 15672、Mgmt 25672（其余候选 5672/15673/15682 亦空闲）。
- 本机未缓存 rabbitmq 镜像（容器化落地前需先拉取缓存）。
- 本文档**未实施任何变更**。
