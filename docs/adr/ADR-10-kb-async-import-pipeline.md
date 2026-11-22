# ADR-10 知识库文档异步导入流水线规范

- 状态：已实施（P17，2026-11-22）
- 分支：feature/distributed-agent（main 锁定 b65c475）
- 基线：P16 收尾 commit 12a4eee
- 相关代码：`backend/rag-kb`（包根 `com.rag.kb`）、`backend/gateway-service/src/main/java/com/rag/gateway/kb`

## 1. 背景与问题

P16 之前，文档上传是"同步一条龙"：`DocController.upload()` 在 HTTP 线程里完成 MinIO 落盘、Tika 解析、切片、BGE-M3 向量化、Milvus 写入、BM25 索引更新，才返回 DTO。

问题：

1. **请求超时**：一个 30 页 docx 的嵌入耗时可达 20–60s，网关/浏览器超时后用户重试又产生重复文档。
2. **失败不可恢复**：向量化中途模型超时，客户端只拿到 500，没有任务概念，无法重试也无法查询"卡在哪一步"。
3. **无背压**：并发上传直接把 Ollama/Milvus 打满，没有并发上限。
4. **无死信**：彻底失败的消息（如果有 MQ）会被丢弃，人工无法重推。
5. **无归属**：上传接口只按 `ownerId` 记账，"知识库空间"不存在，A 可以把文件塞进 B 的空间。

P17 的目标：把"上传"拆成 **同步受理 + 异步流水线**，引入任务状态机、重试/死信、空间权限、全链路审计。

## 2. 架构与分层

```
POST /api/kb/import/upload (multipart, kbId?, title?)
  │  KbImportController  → UserContext.currentUserId()
  ▼
KbImportPipelineService.uploadBatch()   @RequireKbOwner("kbId")
  │ ① 开关/批量数/并发数校验
  │ ② KbSpaceGuard.resolveKbId()  (空 → 个人空间 kb-{user})
  │ ③ 逐文件：空/大小/扩展名白名单校验 → 不合法直接 FAILED（不入队）
  │ ④ MinIO putObject  kb/{kbId}/{taskId}/{safeFilename}
  │ ⑤ 任务 UPLOADED + 审计 UPLOADED
  │ ⑥ RabbitTemplate.convertAndSend(rag.kb.import.exchange, rag.kb.import)
  ▼
rag.kb.import.queue
  ▼
ImportDocumentConsumer (@RabbitListener, kbImportListenerContainerFactory)
  │ processor.handle(message) → ImportResult{outcome, backoffMs, errorType}
  ├─ SUCCESS → 结束
  ├─ RETRY   → rag.kb.import.retry.exchange（消息 expiration=backoffMs，TTL 到期回主队列）
  └─ DEAD    → rag.kb.import.dlx（人工重推入口）
  ▼
ImportTaskProcessor.handle()
  PARSING → CHUNKING → EMBEDDING → SUCCESS
  （复用 DocParser / TextChunker / IngestDedupService / EmbeddingClient /
    MilvusVectorStore / Bm25Index，全部来自 rag-service，未复制实现）
```

分层原则：

- **受理层**（gateway）只做鉴权、参数校验、落 MinIO、入队，绝不碰向量库。
- **执行层**（rag-kb）只写不查：复用 rag-service 的写入组件，**不修改任何检索/重排/融合代码**。
- **状态层**（MySQL）是唯一事实来源；MQ 只是"触发器"，消息丢失可由任务表补偿（UPLOADED 卡住即待处理）。

## 3. 数据模型

### 3.1 kb_space（空间）

| 列 | 类型 | 说明 |
|---|---|---|
| kb_id | VARCHAR(64) PK | 空间 ID；个人空间约定 `kb-{userId}` |
| name | VARCHAR(128) | 展示名 |
| owner_id | VARCHAR(64) | 所有者；ADMIN 也可操作 |
| created_at | DATETIME(3) | 创建时间 |

首次上传不传 `kbId` 时，`KbSpaceGuard` 自动创建 `kb-{user}`（name=`{user} 的个人知识库`）。

### 3.2 kb_import_task（任务）

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK AUTO | 任务 ID |
| kb_id | VARCHAR(64) | 归属空间 |
| owner_id | VARCHAR(64) | 上传者 |
| filename / title | VARCHAR | 原始文件名 / 展示标题 |
| object_name | VARCHAR(512) | MinIO 对象键 |
| content_type / file_size | VARCHAR(128) / BIGINT | 元信息 |
| trace_id | VARCHAR(64) | 全链路追踪（审计对齐） |
| status | VARCHAR(16) | 状态机枚举 |
| error_type | VARCHAR(64) | 失败分类（PARSE_FAILED / BIZ_5003 / …） |
| error_msg | VARCHAR(1000) | 失败详情 |
| retry_count | INT | 已重试次数 |
| doc_id | BIGINT | 成功后回填的 documents 主键 |
| chunk_total / chunk_done | INT | 分片总数 / 成功分片数 |
| created_at / updated_at / finished_at | DATETIME(3) | 时间轴 |

索引：`idx_kb_task_owner(owner_id)`、`idx_kb_task_status(status)`、`idx_kb_task_trace(trace_id)`、`idx_kb_task_kb(kb_id)`。

### 3.3 状态机

```
PENDING → UPLOADED → PARSING → CHUNKING → EMBEDDING → SUCCESS
              ↑            │          │          │
              │            └──────────┴──────────┘
              │                 可重试失败（RETRY，回 UPLOADED）
              │                        │ 重试耗尽
              │                        ▼
              │                       DEAD ──手动重推──→ UPLOADED
              └── 不可重试失败 ──────→ FAILED（终态）
```

- 终态：`SUCCESS / FAILED / DEAD`（`ImportTaskStatus.terminal()`）。
- 活跃态集合 `ACTIVE = [PENDING, UPLOADED, PARSING, CHUNKING, EMBEDDING]` 用于并发限额统计。
- 终态任务再次收到消息 → `SKIPPED`，不重复写向量（幂等补偿）。

## 4. MQ 拓扑

| 名称 | 常量 | 值 |
|---|---|---|
| 主交换机 | `KbImportMqConstants.EXCHANGE` | `rag.kb.import.exchange`（direct） |
| 主队列 | `MAIN_QUEUE` | `rag.kb.import.queue`（durable，x-dead-letter-exchange=DLX） |
| 主路由键 | `MAIN_ROUTING_KEY` | `rag.kb.import` |
| 重试交换机 | `RETRY_EXCHANGE` | `rag.kb.import.retry.exchange` |
| 重试队列 | `RETRY_QUEUE` | `rag.kb.import.retry.queue`（durable，DLX=主交换机，路由回主队列） |
| 重试路由键 | `RETRY_ROUTING_KEY` | `rag.kb.import.retry` |
| 死信交换机 | `DLX` | `rag.kb.import.dlx` |
| 死信队列 | `DLQ` | `rag.kb.import.dlq`（durable，**不设消费者，消息保留**） |
| 死信路由键 | `DEAD_ROUTING_KEY` | `rag.kb.import.dead` |

消息体 `ImportTaskMessage(taskId, kbId, traceId, attempt, filename)`，JSON 转换器 `Jackson2JsonMessageConverter` 且 `setTrustedPackages("com.rag.kb.mq","java.util","java.lang")`。

**退避实现**：退避值不写进队列 TTL，而是 `messageProperties.setExpiration(backoffMs)`（每条消息自带 TTL），重试队列本身不设 `x-message-ttl`。好处：改 `retry-backoff-ms` 不需要删队列重建；同队列内不同任务可用不同退避。

**死信不自动重投**：`deadLetterEnabled=true` 且重试耗尽才进 DLQ；`deadLetterEnabled=false` 时直接 `FAILED`（不占 DLQ）。DLQ 无消费者，必须人工 `POST /api/kb/import/retry/{taskId}` 重推，重推时 `retryCount=0`、清空 error 字段。

## 5. 流水线编排（ImportTaskProcessor）

```
handle(message):
  task = repo.findById(taskId)          // 不存在 → SKIPPED
  if task.status.terminal() → SKIPPED   // 幂等
  try:
    docId = ensureDoc(task)             // 复用 task.docId，重试不产生多份文档
    → PARSING  + 审计 PARSING
    text = parser.parseToString(minio.getObject(objectName), filename)
        解析异常 → ImportNonRetryableException("PARSE_FAILED")；空文本 → "PARSE_EMPTY"
    → CHUNKING + 审计 CHUNKED
    chunks = dedup.foldChunks(chunker.chunk(text))
    → EMBEDDING
    vectors = embeddingClient.embed(texts)  // 数量不一致 → IllegalStateException（可重试）
    vectorStore.deleteByDocId(docId)        // 清残片，保证重放幂等
    vectorStore.insertChunks(rows)
    bm25Index.indexRows(rows)
    → 审计 EMBEDDED
    grantPermission(docId, owner)           // existsByDocIdAndUserId 判重
    dedup.register(...)                     // P9 去重登记册
    doc.status = PROCESSED; chunkCount = n
    → SUCCESS + 审计 SUCCESS
  catch e:
    fail(task, e)
```

关键设计：

- **重试幂等**：先 `deleteByDocId` 再插入，避免重试后 Milvus 出现同一 docId 的重复切片；`docId` 复用保证文档行只有一条。
- **零业务改动**：不调用 `DocService.reindexFromMinio`（private），而是注入 rag-service 的组件自行编排，P8 检索 / P9 去重代码**一行未改**（只给 `DocPermissionRepository` 加了一个 `existsByDocIdAndUserId`）。
- **MQ 关闭降级**：`ai.kb.import.mq-enabled=false` 时 `dispatch` 直接同步调用 `processor.handle`（单机可用、无重试）。

## 6. 异常分类与重试策略

`ImportExceptionClassifier.retryable(Throwable)`：沿 cause 链（深度 ≤16）逐层判断，**任一层命中不可重试即判不可重试**：

| 命中 | retryable |
|---|---|
| `ImportNonRetryableException` | false（`errorType` 取链上第一个的 type） |
| `BizException` 且 code ∈ {DOC_PARSE_FAILED, BAD_REQUEST, FILE_*} | false |
| `IllegalArgumentException` | false |
| 其它（Timeout / IOException / `BIZ_5003` Embedding 不可用 / Milvus 临时不可用 / IllegalStateException） | true |

> 早期实现只看最内层 cause，导致"损坏 PDF + PARSE_FAILED 包装 IOException"被判可重试而反复重试（门禁②失败），已改为全链扫描——这是本 ADR 记录的第一个真实缺陷。

`ImportRetryPolicy`：

- `backoffMillis(attempt) = retryBackoffMs << (attempt-1)`，封顶 `maxBackoffMs`（默认 3000 → 6000 → 12000 … 封顶 60000）。
- `canRetry(attempt) = attempt + 1 < effectiveMaxRetry`（默认 maxRetry=3 → 最多 2 次重试）。

判定顺序（`fail()`）：

1. 任务 `FAILED` + 审计 `FAILED`，若不可重试 → 结束；
2. 可重试 且 `deadLetterEnabled` 且 `canRetry` → 状态回 `UPLOADED`、`retryCount=attempt+1`、审计 `RETRY`、返回 `RETRY(backoffMs)`；
3. 可重试 且 `deadLetterEnabled` 且不可再重试 → `DEAD` + 审计 `DEAD` + 返回 `DEAD`（消费者投 DLQ）；
4. 其它（死信开关关闭）→ `FAILED`，errorMsg 追加"死信开关关闭，不再重试"。

## 7. 权限模型

- 空间归属：`kb_space.owner_id`。操作允许 = `owner` 或 `ADMIN`（`UserRepository.role=ADMIN`）。
- 切面 `KbImportPermissionAspect`（`@Aspect`，不标 `@Component`，由 `KbImportConfiguration` 以 `@Bean` 装配），拦截 `@RequireKbOwner`：
  - 注解 `value` 指向 **String** 参数 → 视为 kbId，`KbSpaceGuard.ensureAccess`；
  - 指向 **Long** 参数 → 视为 taskId，加载任务后 `ensureTaskOwner`。
  - 依赖 `MethodSignature.getParameterNames()`，因此 **rag-kb/pom.xml 单独开启了 `-parameters`**（父 POM 未开）。
- 越权统一抛 `KbAccessDeniedException`，由 `KbImportExceptionHandler` 返回 **HTTP 403 + code=1003**，并落审计 `DENIED`。
  - **坑**：common-core 的 `GlobalExceptionHandler(Exception)` 会先接管 → 返回 200/9999，必须给新的 Advice 加 `@Order(Ordered.HIGHEST_PRECEDENCE)`。
- 查询侧：`ImportTaskQueryService.list` 对非 ADMIN 强制 `ownerId=当前用户`（`meta.scope=SELF`），ADMIN 为 `ALL`。

## 8. 审计

复用 P12 的 `agent_tool_audit` 表（不新增表/列），`tool_name='kb-import'`，`error_type` 存事件名：

```
ImportAuditStatus: UPLOADED(true) PARSING(false) CHUNKED(false) EMBEDDED(false) SUCCESS(true)
                   RETRY(false) RETRY_REPUSH(false) DEAD(false) FAILED(false) DENIED(false)
```

- `input_summary = "kbId=...,taskId=..."`，`output_summary` 如"导入成功 docId=163 分片=1"。
- `trace_id` 贯穿受理→执行→重试→死信；`latency_ms` 记录阶段耗时。
- 发布走 `ImportAuditPublisher`（`ObjectProvider<ToolAuditService>` 缺省静默），异步、失败不影响导入。

## 9. 配置项（12 键，全部 Nacos 热刷新）

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.kb.import.enabled` | true | 导入总开关；false 时上传/重推 503，查询仍可用 |
| `ai.kb.import.mq-enabled` | true | false 时同步执行（无重试、无死信） |
| `ai.kb.import.listener-auto-startup` | true | 消费者自启；false 停止消费（积压在队列） |
| `ai.kb.import.allowed-extensions` | pdf,md,docx,txt | 扩展名白名单（大小写不敏感） |
| `ai.kb.import.max-file-size-bytes` | 52428800 | 单文件上限；生效值下限 clamp 1024 |
| `ai.kb.import.max-batch-count` | 10 | 单次批量上传文件数上限 |
| `ai.kb.import.max-concurrent-tasks` | 4 | 活跃任务上限（ACTIVE 状态计数） |
| `ai.kb.import.max-retry` | 3 | 最大尝试次数（含首次） |
| `ai.kb.import.retry-backoff-ms` | 3000 | 首次退避，指数翻倍 |
| `ai.kb.import.max-backoff-ms` | 60000 | 退避上限 |
| `ai.kb.import.dead-letter-enabled` | true | false 时耗尽直接 FAILED，不进 DLQ |
| `ai.kb.import.max-page-size` | 100 | 查询分页 size clamp |

环境变量：`AI_KB_IMPORT_*`（`ImportEnvironmentPostProcessor`，order=`HIGHEST_PRECEDENCE+28`，env addFirst / 默认值 addLast，与 P6/P7/P10/P11 模式一致）。

## 10. 实测证据（2026-11-22，gateway 单进程 18180 + 真实 Ollama bge-m3）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 完整流转 | ✅ | task1：UPLOADED → PARSING(49ms) → CHUNKING(226ms) → EMBEDDING(250ms) → SUCCESS(7134ms)，docId=163 chunkTotal=1；检索 top3 首位 `163:0(both,0.0328)`，回答命中"600/400 元" |
| ② 重试+死信 | ✅ | 损坏 PDF → FAILED/PARSE_FAILED/retry=0（不重试）；停 Ollama → RETRY(6000ms) → DEAD(BIZ_5003, retry=2)；`rag.kb.import.dlq=1` 保留 |
| ③ 状态可观测 | ✅ | 查询返回 status/errorType/errorMsg/retryCount/chunkTotal/chunkDone/docId/dead/success/finishedAt；`POST /retry/4` DEAD→UPLOADED→SUCCESS docId=166 |
| ④ 权限隔离 | ✅ | bob 读 alice 任务 403/1003、传 kb-alice 403、重推 403；传 kb-bob 200；scope=SELF total=0；审计 DENIED 6 条 |
| ⑤ Nacos 热刷新 | ✅ | 白名单改 3 项后 .txt 立即 FILE_TYPE_NOT_ALLOWED；max-file-size=200 → clamp 1024；批量=1 → 1001；死信开关 false → 直接 FAILED；并发=1 → 第二单 1001；全程 pid 28932 未重启 |
| ⑥ 全量回归 | ✅ | `mvn -B -o test` → **565 / FAIL 0 / ERR 0 / 104 文件**（513 基线 + 52 新增）；E2E 10/10；SSE meta×1 + chunk×66 + completion×1 |
| ⑦ 审计完整 | ✅ | `tool_name='kb-import'`：UPLOADED 8、PARSING 11、CHUNKED 10、EMBEDDED 5、SUCCESS 5、RETRY 3、DEAD 1、RETRY_REPUSH 1、FAILED 4、DENIED 6；input 带 kbId/taskId，trace_id 贯穿 |

## 11. 踩坑记录

1. **包名 `com.rag.kb.import` 非法**：`import` 是 Java 关键字，javac 在包声明处直接报"需要<标识符>"（几十个文件同时红）。全目录改名 `com/rag/kb/pipeline`，`sed` 替换 16 个文件。
2. **gateway 全局 `exclude: RabbitAutoConfiguration`**（P5-C 遗留，为避免无 MQ 环境启动失败）导致 `@RabbitListener` 不被处理、队列永不创建。必须在 `KbImportMqConfiguration` 上加 `@EnableRabbit` 并显式定义 `RabbitAdmin`（`setAutoStartup(true)`）。
3. **`Jackson2JsonMessageConverter` 默认类型白名单**拒绝反序列化自定义消息 → `setTrustedPackages`。
4. **`KbImportExceptionHandler` 被 `GlobalExceptionHandler` 抢先**（Spring 按 `@Order` 选 Advice，`Exception` 比自定义异常"更宽"但优先级按 Advice 顺序决定）→ `@Order(HIGHEST_PRECEDENCE)`。
5. **`MinioClient.getObject` 返回 `GetObjectResponse`** 而非 `InputStream`，单测 stub 错类型会 ClassCastException。
6. **`RabbitTemplate.convertAndSend` 4 参重载歧义**：Mockito `any()` 必须写成 `any(org.springframework.amqp.core.MessagePostProcessor.class)`。
7. **`@RabbitListener(autoStartup=...)` 占位符**需指向 `ai.kb.import.listener-auto-startup`，写成固定 `"true"` 会让热开关失效。
8. **Nacos YAML 顶层重复 key 静默丢弃**：脚本下发时若已存在 `ai:` 段必须合并进同一棵 `ai:`，不能追加第二个 `ai:`（P15 踩过同样坑）。
9. **`mvn ... | tail` 吞退出码**：用 `echo ${PIPESTATUS[0]}`；Windows MSYS 下后台进程用 Python `Popen(DETACHED_PROCESS)`，`nohup` 会挂住调用。
10. **`MethodSignature.getParameterNames()` 需要 `-parameters`**，父 POM 未开 → 在 rag-kb 的 `maven-compiler-plugin` 单独开启，否则切面拿不到参数名、注解定位失败。

## 12. 禁用场景与回滚

**不适用**：
- 需要"上传即返回切片结果"的强同步场景（前端需改造为轮询任务）。
- MQ 不可用的极简单机部署（可 `mq-enabled=false` 退化，但失去重试/死信）。
- 超过 50MB 的超大文件（先切分或走离线批处理）。

**回滚**：
1. 软回滚（即时，不改代码不重启）：Nacos `ai.kb.import.enabled=false`（上传/重推 503）或 `listener-auto-startup=false`（停止消费，任务留在队列）。
2. 配置复原：`scripts/rag-retrieval-mode.ps1 -Mode reset`（若用该脚本下发）或 P17 受管块脚本 reset。
3. 代码回滚：`git revert <P17 commit>` → 回到 P16 基线 12a4eee；`backend/rag-kb` 整体为新增模块，删除不影响 rag-service。
4. 数据侧：`kb_space`/`kb_import_task` 两表可保留（不影响其他业务表）；`documents`/`doc_permission`/`rag_chunks` 中已导入的数据按原 P9 软删流程处理；MQ 清理：`rabbitmqctl purge_queue rag.kb.import.queue`、`rag.kb.import.retry.queue`、`rag.kb.import.dlq`。

## 13. 交付物清单

| # | 交付物 | 落点 |
|---|---|---|
| 1 | 任务表迁移 | `backend/gateway-service/src/main/resources/db/migration/V8__kb_import_task.sql`（+ `init/mysql/init.sql`） |
| 2 | 导入 Controller | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbImportController.java`、`KbImportExceptionHandler.java` |
| 3 | 消息模型 + 拓扑 | `backend/rag-kb/src/main/java/com/rag/kb/mq/{KbImportMqConstants,ImportTaskMessage}.java`、`config/KbImportConfiguration.java` |
| 4 | 流水线编排 | `.../pipeline/{KbImportPipelineService,ImportTaskProcessor}.java` |
| 5 | 重试/死信/消费者 | `.../pipeline/{ImportRetryPolicy,ImportExceptionClassifier,ImportResult}.java`、`.../mq/consumer/ImportDocumentConsumer.java` |
| 6 | 权限切面 | `.../pipeline/aspect/{RequireKbOwner,KbSpaceGuard,KbImportPermissionAspect}.java` |
| 7 | 审计 | `backend/agent-toolkit/.../audit/ImportAuditStatus.java`、`.../pipeline/audit/ImportAuditPublisher.java` |
| 8 | 配置 | `.../config/{ImportProperties,ImportEnvironmentPostProcessor}.java` + `META-INF/spring.factories` |
| 9 | 单测 | `backend/rag-kb/src/test/java/com/rag/kb/**`（10 文件 52 用例） |
| 10 | 本 ADR | `docs/adr/ADR-10-kb-async-import-pipeline.md` |
| 11 | 文档 | `docs/nacos-container-guide.md` §21、`SESSION_STATE.md` |
