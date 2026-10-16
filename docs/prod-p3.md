# P3 生产化改造落地记录（项 8 分词器抽象 + 项 9 删除一致性）

> 对应 `docs/review-report.md` 第三节 P3。本文只覆盖项 8、项 9；项 10（镜像追赶）由并行子代理处理，本文不涉及。
> 构建时间：2026-10-15 21:31:33；运行 jar：`backend/target/rag-agent-backend-1.0.0.jar`（168 MB，repackage 可执行）；运行 PID 7032（21:31:44 启动，日志 `logs/prod-p3-backend.log`）。

---

## 一、项 8：jieba-analysis 替代评估与 Tokenizer 抽象落地

### 1.1 联网核实结论（Maven Central，2026-10-15）

| 维度 | `com.huaban:jieba-analysis:1.0.2`（现状） | `com.hankcs:hanlp:portable-1.8.6`（候选） |
|---|---|---|
| 最新发布 | 2015-06（**11 年无更新**，无活跃 fork） | 2024-12-28 |
| 形态 | 纯 Java | 纯 Java（portable 版自带词典，零运行时依赖） |
| jar 体积 | ~300 KB | 8.0 MB（含便携词典） |
| 许可证 | MIT | Apache-2.0 |
| 线程安全 | `JiebaSegmenter` 官方声明线程安全 | `HanLP.segment` 线程安全（词典只读加载一次） |
| 词典加载 | 内置词典，启动即载 | 首次分词懒加载，**实测 234 ms**（并发冒烟后 0 ms 复用） |

### 1.2 决策：风险低 → 实现 `Tokenizer` 抽象，默认仍 jieba，HanLP 可切换

理由：
1. jieba-analysis 虽停更 11 年，但功能稳定、无已知 CVE、BM25 内存索引对分词器无强绑定（只要输出 `List<String>` 词项即可），**无立即替换的必要性**；
2. HanLP portable-1.8.6 活跃维护、Apache-2.0 商业友好、零依赖，作为可切换备选纳入，未来替换只需改配置；
3. 分词器是 BM25/精排的内部依赖，抽象成本低（一个接口 + 两个实现 + 一个配置选择器），不触碰检索主链路。

### 1.3 落地内容

- 新增接口 `service/retrieve/Tokenizer.java`：`List<String> segment(String text)`。
- `JiebaTokenizer`（默认实现，包装原 `JiebaSegmenter`）、`HanlpTokenizer`（包装 `HanLP.segment`，首载日志 234 ms）。
- `config/TokenizerConfig`：`@Configuration` + `@Bean @Primary`，按 `rag.retrieval.tokenizer`（`jieba`/`hanlp`，默认 `jieba`）选择；未知值 warn 回退 jieba。
- `Bm25Index`、`OverlapReranker` 从静态 `JiebaSegmenter` 改为构造注入 `Tokenizer`；BM25 索引构建/查询路径**零改动**，只换分词器。
- 配置：`rag.retrieval.tokenizer=jieba`（`application.yml`）。

### 1.4 实测数据

- HanLP 便携词典首载：**234 ms**（JVM 预热后后续 0 ms）；
- 并发分词冒烟：`TokenizerTest` 4 用例通过（两分词器输出非空、并发 100 线程无异常）；
- 运行时启动日志确认：`[TokenizerConfig] 生效分词器 = jieba`、`[Bm25Index] 分词器 = jieba`。

### 1.5 迁移方案（生产推荐写法）

- 切换：`rag.retrieval.tokenizer=hanlp` 重启即可，无需重建索引（BM25 索引在进程内，重启后随文档重放自动用新分词器）；
- 生产注意：HanLP 8 MB jar 与便携词典打入镜像会增大镜像体积约 8 MB；若词典需自定义，改用 `com.hankcs:hanlp` 标准版 + 外置词典目录；
- 不建议在生产直接换：jieba 已验证效果，切换前应跑 `POST /api/eval/run` 对比 recall@K。

---

## 二、项 9：删除一致性（发件箱 + 软删除回收站）

### 2.1 Flyway 迁移 `V3__recycle_outbox.sql`（已成功应用）

- `documents` 加列：`deleted_at DATETIME NULL`、`deleted_by VARCHAR(64) NULL`、`deleted_reason VARCHAR(128) NULL`；
- 新建 `recycle_outbox` 表：`id` 自增主键、`doc_id`、`operation`（`SOFT_DELETE`/`RESTORE`/`PURGE`）、`state`（`PENDING`/`SUCCEEDED`/`FAILED`）、`error_msg`、`attempts`、`created_at`/`updated_at`。

启动日志：`Migrating schema rag_agent to version "3 - recycle outbox"` → `Successfully applied 1 migration ... now at version v3 (0.319s)`。

### 2.2 删除流程改造（DocService）

**软删除**（`DELETE /api/docs/{id}` 与审批通过后均走此路径），事务内：
1. 写 outbox(`PENDING`) + 置 `documents.deleted_at/deleted_by`；
2. 删 Milvus 切片 + BM25 索引条目（检索不可见）；
3. outbox 置 `SUCCEEDED`。
- 任一步失败：outbox 置 `FAILED`（`REQUIRES_NEW` 独立事务保证落库）+ 写 bad_case + `[ALERT]` 日志。
- **MinIO 原文件保留**（restore 用）。
- 生产推荐写法（注释中已标）：演示为同步内联补偿；生产应加定时任务重扫 `FAILED` outbox 重试，或事件驱动补偿，并给 outbox 加幂等键。

**恢复** `POST /api/recycle/{docId}/restore`：从 MinIO 回读原文件 → 重新解析分片 → embedding → 重插 Milvus → 重建 BM25 → 清 `deleted_at` → outbox 记 `RESTORE`。

**彻底删除** `POST /api/recycle/{docId}/purge`：删 MinIO 对象 + MySQL 行（含 `doc_permission` 权限行）+ outbox 记 `PURGE`，不可恢复。

**保留期**：默认 7 天（`rag.recycle.retention-days=7`）；`rag.recycle.auto-purge-enabled=true`（默认开）时 `RecyclePurgeScheduler` 每日 03:00（cron `0 0 3 * * ?`）清理过期软删文档。演示为进程内 `@Scheduled`；生产推荐：多实例下加分布式锁或独立运维任务。

**可见性过滤**：`DocService.list` 与 `ChatService`（`findNonDeletedDocIds`）均过滤 `deleted_at IS NULL`。

### 2.3 新增/变更接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/recycle?page=0&limit=20` | 当前用户软删文档分页列表 |
| POST | `/api/recycle/{docId}/restore` | 恢复（重 embedding + 重插） |
| POST | `/api/recycle/{docId}/purge` | 彻底删除（不可恢复） |
| DELETE | `/api/docs/{docId}` | **语义变更**：直接删除 → 软删除（移入回收站） |

全部回收站接口需 `X-Auth-Token`，无 token 返回 401 / code=1002。详见 `docs/api.md` §3.2 与 postman 集合 Recycle 文件夹。

`DeleteDocTool` finalAnswer 话术已改为「已移入回收站（保留 7 天，可恢复或彻底删除）」，不再出现「已彻底删除」。

### 2.4 改动文件清单

**新增**：
- `backend/src/main/resources/db/migration/V3__recycle_outbox.sql`
- `service/retrieve/Tokenizer.java`、`JiebaTokenizer.java`、`HanlpTokenizer.java`、`config/TokenizerConfig.java`
- `config/RecycleProperties.java`
- `entity/OutboxEntity.java`、`repository/OutboxRepository.java`
- `controller/RecycleController.java`、`dto/response/RecycleDTO.java`
- `service/doc/RecyclePurgeScheduler.java`
- 测试：`retrieve/TokenizerTest.java`、`retrieve/TokenizerConfigTest.java`、`service/doc/DocServiceRecycleTest.java`
- `scripts/verify-p3-recycle.ps1`、`scripts/verify-p3-chat.ps1`

**修改**：
- `pom.xml`（+`com.hankcs:hanlp:portable-1.8.6`）、`application.yml`（tokenizer/recycle 配置）
- `entity/DocEntity.java`（+软删三字段）、`repository/DocumentRepository.java`（重写查询）
- `service/retrieve/Bm25Index.java`、`OverlapReranker.java`（注入 Tokenizer）、`config/RetrievalProperties.java`（+tokenizer）
- `service/doc/DocService.java`（softDelete/restore/purge/purgeExpiredRecycle/listRecycle）
- `controller/DocController.java`（DELETE→softDelete）、`service/chat/ChatService.java`（过滤软删）、`service/tool/DeleteDocTool.java`（话术）
- 测试：`Bm25IndexTest.java`、`DeleteDocToolTest.java`、`db/FlywayMigrationTest.java`（+V3 断言）
- `scripts/e2e-demo.ps1`（步骤 8 改软删语义断言）、`docs/api.md`、`postman/rag-agent.postman_collection.json`

---

## 三、构建统计

- `mvn clean package` → **BUILD SUCCESS**（32.2 s）；
- **Tests run: 103, Failures: 0, Errors: 0, Skipped: 0**（原 90 + 新增 TokenizerTest 4 + TokenizerConfigTest 3 + DocServiceRecycleTest 6 + FlywayMigrationTest V3 断言 1 − DeleteDocToolTest 由 3 调整为 2 = 103）；
- 新依赖：`com.hankcs:hanlp:portable-1.8.6`（2024-12-28，Apache-2.0，8.0 MB，Maven Central 核实）。

## 四、运行时验证记录（2026-10-15 21:32–21:36）

1. 健康检查：`/api/health` 全 UP（mysql/redis/milvus/minio/ollama）；
2. Flyway：schema v2 → v3，0.319 s 成功；
3. 上传 `产品手册V3.txt`（docId=18，PROCESSED，2 片）→ DELETE 软删 → 日志：Milvus 删除 + BM25 移除 +「文档已移入回收站，保留 7 天」；
4. 断言：`/api/docs` 无 docId=18、`/api/recycle` 有（deletedAt=21:34:26, by=alice）✓；
5. restore → 日志：Milvus 重写 2 片（从 MinIO 回读重 embedding）+「已从回收站恢复」；断言 `/api/docs` 有、`/api/recycle` 无 ✓；
6. 再软删 → purge → 日志「文档已彻底删除」；断言 `/api/recycle` 无 ✓（MinIO 对象随 purge 删除）；
7. 聊天回归：知识库问答「请假的流程」code=0，RAG 命中手册内容（OA 申请/主管批准/病假证明/年假/调休）；天气问答 code=0，agentSteps 完整；
8. 鉴权：无 token 访问 `/api/recycle` → HTTP 401 / code=1002 ✓。

## 五、运行信息

- jar：`D:\C_Userfiles\desktop\DSH\agent\backend\target\rag-agent-backend-1.0.0.jar`（2026-10-15 21:31:33，168 MB）
- 后端 PID：**7032**（运行中）；旧进程 PID 15156 已停
- 日志：`logs/prod-p3-backend.log`（stdout）、`logs/prod-p3-backend.err.log`
