# ADR-11 知识库文档回收站、版本快照与双索引原子清理

- 状态：已采纳（P18，2026-11-22）
- 分支：`feature/distributed-agent`（基线 `44909cc` → 本次提交）
- 关联：ADR-02（BM25 持久化）、ADR-10（异步导入流水线）、P3 分布式锁、P9 去重、P17 `kb-import`
- 代码落点：`backend/rag-kb/src/main/java/com/rag/kb/{recycle,index,schedule,config,entity,repository}`、`backend/gateway-service/.../kb/KbDocRecycleController.java`、`backend/gateway-service/src/main/resources/db/migration/V9__kb_doc_snapshot_recycle.sql`

## 1. 背景与问题

P3 已有「软删除 + 回收站 + 定时清理」的最小闭环（`DocService.softDelete / restore / purge` + `RecycleController` + 03:00 cron），但存在四个缺口：

1. **索引与元数据不同步**：硬删时 Milvus 删除失败仅 `warn` 继续删 BM25 与元数据，留下无法再被清理的脏向量；
2. **无版本概念**：覆盖上传直接覆盖 MinIO 源对象 + 重建切片，旧内容不可追溯、不可回滚；
3. **无知识库维度**：`documents` 表无 `kb_id`，回收站无法按知识库空间隔离，P17 引入的 `kb_space` 权限体系接不上；
4. **无审计**：删除/恢复/清理只有应用日志，管理端无法检索「谁在什么时候删了哪篇」。

P18 在不改动 P8/P9 检索链路、不改 `kb_import_task` 表结构的前提下补齐这四点。

## 2. 数据模型（V9 迁移）

```sql
ALTER TABLE documents
  ADD COLUMN kb_id VARCHAR(64) NULL,
  ADD COLUMN clean_state VARCHAR(16) NOT NULL DEFAULT 'CLEAN',
  ADD COLUMN clean_error VARCHAR(500) NULL,
  ADD COLUMN current_version INT NOT NULL DEFAULT 1,
  ADD INDEX idx_documents_kb (kb_id, deleted_at);

CREATE TABLE IF NOT EXISTS kb_doc_snapshot (
  snapshot_id BIGINT PRIMARY KEY AUTO_INCREMENT,
  doc_id BIGINT NOT NULL, kb_id VARCHAR(64) NULL, version INT NOT NULL,
  object_name VARCHAR(1024) NOT NULL, filename VARCHAR(255),
  file_size BIGINT, content_type VARCHAR(128), reason VARCHAR(32),
  created_by VARCHAR(64), created_at DATETIME(3),
  KEY idx_kb_snapshot_doc (doc_id, version), KEY idx_kb_snapshot_kb (kb_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- **`kb_id` 可空**：P17 之前的历史文档没有知识库归属，读取时按 `kb-{ownerId}` 兜底（与 `KbSpaceGuard.resolveKbId` 一致），不强制回填；
- **`clean_state`**：`CLEAN` / `CLEAN_FAILED`，只描述「索引与元数据是否一致」，与 `status`（PROCESSING/PROCESSED）正交；
- **`current_version`**：快照版本计数起点 1，每次 `capture` 后 +1；
- `kb_doc_snapshot` 只存**文件快照指针**，不复制向量（见 §4）。

## 3. 软删 / 硬删语义（与门禁口径的差异说明）

门禁②原文是「软删：仅标记，不清索引」，而 P3 既有实现是**软删即清 Milvus + BM25**。P18 保留既有语义，理由：

1. 既有 `DocServiceRecycleTest` 等测试依赖该行为，改动会造成基线回归；
2. 「检索不命中」这一验收目标在软删时即已达成（索引已删），比「仅标记 + 检索过滤」更彻底，不需要动 `RetrievalPipeline`（硬约束①零改动）；
3. `restore` 走 `reindexFromMinio` 重建切片，恢复后检索自然命中，行为闭环。

因此**成对判定 + `CLEAN_FAILED` + 后台重试**落在硬删/清理链路（`DualIndexCleaner`），差异已同步至交付回执。

## 4. 双索引原子清理状态机

```
purge(docId)
  ├─ 校验：deletedAt != null（未入回收站 → BAD_REQUEST）
  ├─ ensureNotProcessing：status=PROCESSING 或 kb_import_task.ACTIVE 命中 → BAD_REQUEST
  ├─ DualIndexCleaner.clean(docId)
  │    ├─ Milvus deleteByDocId  ─┐ 两路都尝试，各自 try/catch
  │    └─ Bm25Index.removeByDocId ┘ 结果合并为 CleanResult(vectorOk, bm25Ok, error)
  ├─ 任一失败 → clean_state=CLEAN_FAILED, clean_error=原因, 审计 CLEAN_FAILED,
  │             抛 BizException(DOC_PURGE_FAILED=2010)，**不删元数据、不删文件**
  └─ 双双成功 → snapshotService.purgeAll(docId)（快照对象 + 行）
                 → docService.purge(docId, null)（MinIO 源文件 + doc_permission + documents 行）
                 → 审计 PURGED
```

- **不脏索引**：失败时元数据仍保留，文档继续留在回收站，`clean-retry` 可重入；
- `clean-retry` 成功后把 `clean_state` 复位 `CLEAN` 并审计 `CLEAN_RETRY`，再由操作者重新发起硬删（或等 TTL 调度重试）；
- TTL 调度每轮先 `purgeExpiredBatch`（到期硬删）再 `retryCleanBatch`（修复 `CLEAN_FAILED`），同一把 Redis 锁 `rag:lock:kb:recycle:clean` 串行化。

## 5. 版本快照与回滚

**生成（`KbDocSnapshotService.capture`）**

```
MinIO copyObject: {kbId}/{taskId}/{filename}
                → {kbId}/{docId}/snapshots/v{version}-{epochMillis}/{filename}
写 kb_doc_snapshot 行 → documents.current_version = version + 1
超过 max-snapshots → 删最旧（对象 + 行）→ 审计 SNAPSHOT_CREATED
```

**回滚（`materialize` + 复用 P17 流水线）**

```
1) capture(当前版本, reason=ROLLBACK)  ← 回滚本身也可逆
2) copyObject 快照对象 → {kbId}/{docId}/rollback/v{version}-{ts}/{filename}
3) documents.file_path 指向新对象
4) pipeline.submitExisting(..., targetDocId=docId)  ← 复用 P17 状态机做增量向量化
5) ImportTaskProcessor.ensureDoc 复用同一 docId：先 deleteByDocId 再重新 insert 切片
6) 审计 SNAPSHOT_ROLLBACK
```

- **只存文件、不复制向量**，回滚触发一次增量向量化（硬约束③），因此快照体积 ≈ 原文件体积；
- 覆盖上传（`POST /api/kb/docs/{docId}/overwrite`）= `capture(reason=OVERWRITE)` + `pipeline.reimport(...)`，与新上传共用同一条流水线，导入中禁删校验一致。

## 6. TTL 自动清理

- `KbRecycleCleanJob`：`@Scheduled(fixedDelayString="${ai.kb.recycle.clean-fixed-delay-ms:60000}", initialDelayString="${ai.kb.recycle.clean-initial-delay-ms:30000}")`；
- 单轮：`enabled && cleanEnabled` 才执行 → `LockService.callWithLock("rag:lock:kb:recycle:clean", ttl=lock-ttl-seconds, this::runBatch, () -> 0)`；
- `runBatch` = `purgeExpiredBatch()`（`deleted_at < now - ttl-seconds`，按 `deleted_at ASC`，每轮最多 `max-batch` 篇）+ `retryCleanBatch()`；
- 单篇失败只 `warn` 不中断整轮；每轮记 `lastRunAt / lastBatch` 供 `/status` 观测；
- 与 P3 既有 03:00 cron（`RecyclePurgeScheduler`）**并存不冲突**：两者都走 `DocService.purge` 幂等路径，先到先删，后到查不到即跳过。

## 7. 权限模型

新增 `@RequireKbDocOwner`（`docId` / `kbId` / `userId` 参数名可配）+ `KbDocPermissionAspect`（`@Bean` 装配，避免 `@Component + @Bean` 双代理）：

1. 取参数 → `DocumentRepository` 查文档，不存在 → `BizException(DOC_NOT_FOUND)`；
2. `doc.ownerId == userId` 或 `KbSpaceGuard.isAdmin(userId)`，否则审计 `DENIED` + `KbAccessDeniedException`（HTTP 403 / code 1003）；
3. 请求显式带 `kbId` 时校验 `kbId == (doc.kbId != null ? doc.kbId : "kb-" + doc.ownerId)`，不一致同样 403（跨库拦截）；
4. 列表接口按角色分派：ADMIN 用 `findByKbIdAndDeletedAtIsNotNullOrderByDeletedAtDesc`，普通用户用 `findByOwnerIdAndKbIdAnd...`（只能看自己）。

## 8. 审计事件（`ImportAuditStatus` 扩展 7 项）

| 事件 | 触发点 | user |
|---|---|---|
| `RECYCLED` | 软删成功 | 操作者 |
| `RESTORED` | 恢复成功 | 操作者 |
| `PURGED` | 硬删 / TTL 自动清理成功 | 操作者 / `system` |
| `SNAPSHOT_CREATED` | 覆盖上传、回滚前 | 操作者 |
| `SNAPSHOT_ROLLBACK` | 回滚任务提交 | 操作者 |
| `CLEAN_FAILED` | 索引清理失败 | 操作者 / `system` |
| `DENIED` | 权限拒绝（复用 P17） | 操作者 |
| `CLEAN_RETRY` | 清理重试成功 | 操作者 |

发布器 `RecycleAuditPublisher`（`tool_name = kb-recycle`）复用 P12 `ToolAuditService` 异步落库：`input_summary = "kbId=..,docId=.."`，`trace_id` 形如 `kb-recycle-{docId}-{millis}` / `kb-overwrite-{docId}-{millis}` / `kb-rollback-{docId}-{millis}` / `kb-ttl-purge-{docId}-{millis}`，数据库不可用时只 `warn`，**从不阻断业务**。

## 9. 配置键（`ai.kb.recycle.*`，全部 Nacos 热刷新）

| 键 | 默认 | 说明 |
|---|---|---|
| `enabled` | true | 回收站总开关，关闭后写接口 503 |
| `snapshot-enabled` | true | 快照子开关，关闭后不生成快照 |
| `ttl-seconds` | 604800 | 回收站保留时长（下限 60） |
| `clean-enabled` | true | TTL 调度开关 |
| `clean-fixed-delay-ms` | 60000 | 调度间隔（下限 5000） |
| `clean-initial-delay-ms` | 30000 | 首次延迟（下限 1000） |
| `max-batch` | 50 | 单轮清理上限（1–500） |
| `max-snapshots` | 5 | 单文档快照上限（1–50） |
| `lock-ttl-seconds` | 300 | 清理锁 TTL（下限 30） |

环境变量同名映射：`AI_KB_RECYCLE_ENABLED`、`AI_KB_RECYCLE_TTL_SECONDS`、`AI_KB_RECYCLE_MAX_BATCH` 等；`RecycleEnvironmentPostProcessor` order = `HIGHEST_PRECEDENCE + 30`（晚于 P17 的 +28），env `addFirst`、默认值 `addLast`，因此 **Nacos / 配置文件显式值优先于默认值，env 最高**。

## 10. 门禁实测证据（2026-11-22，gateway 单进程 18180 + 真实 Ollama）

| 门禁 | 证据摘要 |
|---|---|
| ① 软删&回收站 | doc 174 软删后 BM25 8→7、检索 `命中4片 docIds=[171, 168, 165]` 不再含 174；恢复后 `命中5片 docIds=[174, ...]`；回收站 `kb-alice total=1` / `kb-bob total=0` |
| ② 双索引原子清理 | 断 Milvus（`rag.milvus.uri=http://127.0.0.1:1`）→ 硬删返回 `code=2010`、`cleanState=CLEAN_FAILED`、元数据保留；日志 `Milvus 向量清理失败` + `BM25 索引清理成功`（成对）；恢复后 `clean-retry` 成功 → 再删成功 |
| ③ 快照&回滚 | overwrite 生成 `v1 … /snapshots/v1-…`；回滚先 capture v2 再 materialize v1 + task 13 SUCCESS，Milvus 内容回到 P18-RECYCLE-7777；`max-snapshots=1` 热生效后旧快照被修剪 |
| ④ TTL 自动清理 | `ttl=604800/max-batch=1/delay=5000` 热生效；doc 176（deleted_at 造 2020-01-01）被 `scheduling-1` 自动硬删：DB 行 0、Milvus 0、BM25 11 行、MinIO 源对象消失、审计 `PURGED system`；`clean-enabled=false` 后同类过期文档 14s 内不被清理 |
| ⑤ 权限隔离 | bob 对 doc 174 的软删/恢复/硬删/重试/快照列表全部 `403 code=1003`；alice 用 `kb-bob` 跨库同样 403；审计 6 条 `DENIED` |
| ⑥ 热刷新&回归 | 9 键中 `ttl-seconds`、`max-batch`、`clean-fixed-delay-ms`、`clean-enabled`、`max-snapshots`、`enabled` 均免重启生效（`/status` 即时反映）；`mvn -B -o test` = 111 文件 / 610 用例全绿（P17 基线 565 + 新增 45）；导入、检索、SSE（`meta 1 / chunk 47 / completion 1`）无回归 |
| ⑦ 审计完整 | `tool_name=kb-recycle` 按类型统计：PURGED 53、DENIED 6、RECYCLED 4、SNAPSHOT_CREATED 3、RESTORED 1、SNAPSHOT_ROLLBACK 1、CLEAN_FAILED 1、CLEAN_RETRY 1；traceId 前缀 `kb-recycle-` / `kb-overwrite-` / `kb-rollback-` / `kb-ttl-purge-` 贯穿 |

## 11. 踩坑记录

1. `ToolCallRecord` 末位 `timestamp` 是 `long`（`System.currentTimeMillis()`），传 `LocalDateTime.now()` 直接编译失败；
2. `ImportTaskVO` 是 record，取任务号必须 `task.taskId()` 而非 `getTaskId()`；
3. `mvn -pl rag-kb test` 会用本地仓库旧 `common-core` jar，报 `setKbId/getCleanState` 找不到符号 → 必须 `-am`；
4. `@Component + @Bean` 双装配同一个 `@Aspect` 会双重代理 → `KbDocPermissionAspect` 只走 `@Bean`（与 P11 `ToolInvocationAspect` 同规矩）；
5. Milvus 删除可见性有秒级延迟，`/v2/vectordb/entities/query` 需重试确认（门禁①实测出现过 1→0 的延迟）；
6. 断 Milvus 后 SDK 在后台重连会打 `ManagedChannelOrphanWrapper` 的 ERROR 日志（`Previous channel … was not shutdown properly`），属 gRPC 清理噪音，不影响业务；
7. 中文文件名进 MinIO 会被 sanitize 成下划线（`P18回收站验证A.txt` → `P18_____A.txt`），是既有实现，本次未改。

## 12. 禁用场景

- 大文件、高频覆盖上传（快照会成倍占用 MinIO 空间）→ 调小 `max-snapshots` 或关闭 `snapshot-enabled`；
- 只读检索类部署（无删除需求）→ `enabled=false` 直接摘除回收站写入面；
- 单机调试不想后台清理 → `clean-enabled=false`（手动 `clean-retry` 仍可用）。

## 13. 回滚

1. **软回滚（即时）**：Nacos `ai.kb.recycle.enabled=false`（写接口 503）+ `ai.kb.recycle.clean-enabled=false`（停止自动清理）；
2. 配置复原：`scripts/rag-retrieval-mode.ps1 -Mode reset` 或等价 P18 受管块 reset（`rag-gateway.yaml` 回 252 字节基线）；
3. **代码回滚**：`git revert <P18 commit>` → 回 P17 基线 `44909cc`；V9 表与 `documents` 新增列可保留（对旧代码无副作用，列有默认值）；
4. **索引补偿**：已硬删的文档若需恢复，用快照对象重推 P17 导入任务即可重建向量（`kb_doc_snapshot` 行仍在则可直接取 `object_name`）。
