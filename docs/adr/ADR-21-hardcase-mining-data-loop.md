# ADR-21：难例挖掘与检索数据闭环（清洗 / 分级 / SFT 导出 / 增量重索引）

- 状态：已采纳（2026-11-26，P29）
- 关联：ADR-16（P23 评估样本）、ADR-17（P24 负反馈）、ADR-18（P25 诊断告警）、ADR-19（P26 双引擎）、ADR-20（P28 模型路由）、P27 指标
- 分支：`feature/springai-alibaba-agent-main`，基线 `cd13b61`

## 1. 背景

P23 已经把在线检索落成 `rag_retrieval_sample`（query、召回/融合分片、strategySig/experimentSig/traceId），P24 又把用户负反馈写回同一张表。样本有了，但缺三件事：

1. **没有质量闸门**：重复 query、超短 query、同一分片重复出现、空融合结果会原样进入后续流程；
2. **没有难例视图**：零召回、人工低分、幻觉负反馈、A/B 分组分化四类问题散落在不同表，无法一眼看出“哪些样本值得进训练集/该重建索引”；
3. **没有数据闭环**：微调数据集靠人工捞数据，坏样本累积后也没有机制触发对应知识库重切分/重向量化。

P29 的目标是补齐 **清洗 → 分级 → 导出 → 触发重索引** 的离线闭环，并保证在线检索、样本写入、反馈回流三条主链路零改动。

## 2. 决策

| 决策点 | 选择 | 理由 |
|---|---|---|
| 运行形态 | 全部离线批处理 + 异步线程池（`miningExecutor` 1 线程） | 在线请求只做 RBAC/参数校验后立即返回；重活不占 Tomcat 线程 |
| 样本来源 | 复用 `rag_retrieval_sample`，不新建采集通道 | P23/P24 已覆盖自动采样与负反馈，重复采集会放大存储与一致性问题 |
| 难例判定 | 规则引擎，四类标签可叠加，规则文本可追溯 | 可解释、可热调阈值；不引入模型打分依赖 |
| 数据集格式 | SFT JSONL（OpenAI `messages`）+ CSV 清单 | JSONL 可直接喂微调框架；CSV 便于人工按批次回查 |
| 导出元信息 | `strategySig/experimentSig/expId/version/traceId` 全量携带 | 离线可复现当时检索上下文，满足口令硬约束 3 |
| 重索引粒度 | 知识库级任务，逐文档执行 `DocService.reindexDocument` | 先删旧 Milvus/BM25 切片再重建，避免新旧切片共存 |
| 幂等键 | `SHA-256(kbId#windowHours#epochBucket)` 前 32 位 | 同一空间同一窗口只有一个活动任务；终态由冷却期防重 |
| 配置 | `rag.mining.*` 22 键，Nacos 热刷新 | 开关/阈值/冷却期免重启；`enabled=false` 即回 P28 行为 |
| 权限 | 报表 READER；导出/触发/撤销 ADMIN；`__all__` 仅平台 ADMIN | 沿用 P19 `KbRbacService`，不新造权限模型 |

## 3. 备选方案与否决理由

### 3.1 在检索主链路同步挖掘（否决）

会直接把 P23 采样切面的尾延迟放大到用户请求上；且挖掘需要跨样本聚合，天然是批处理。

### 3.2 用 LLM 给样本打难例标签（否决）

成本高、结果不稳定、无法解释；本项目已有打分、反馈类型、工单、实验签名四类强信号，规则足够。

### 3.3 重索引直接复用 `reindexFromMinio`（否决）

原方法只追加新切片，不删旧切片，重索引后同一文档会出现重复 chunk。P29 在 `DocService` 新增 `reindexDocument(Long docId)`：先 `vectorStore.deleteByDocId` + `bm25Index.removeByDocId`，再走原解析/切片/向量化。

### 3.4 把幂等键做成“永久唯一”（否决）

失败/成功任务若永久占住指纹，冷却期过后也无法重试。实现改为“活动任务（PENDING/RUNNING）唯一 + 终态冷却期防重”，并保留 `CANCELLED` 可人工立即重试。

## 4. 数据模型（Flyway V16）

`backend/gateway-service/src/main/resources/db/migration/V16__hardcase_mining.sql`：

- `rag_retrieval_sample` 追加 `mining_label VARCHAR(128)`、`mining_level VARCHAR(16)`、`export_batch_id VARCHAR(64)`，索引 `idx_sample_mining(mining_label)`、`idx_sample_export(export_batch_id)`；
- 新建 `rag_reindex_task`：`task_id` 主键、`kb_id`、`reason`、`window_fingerprint VARCHAR(128)`、`sample_snapshot LONGTEXT`、`status`、`doc_total/doc_done`、`detail`、`operator`、`cooldown_until`、`create_time/update_time`，索引 `idx_reindex_kb_status(kb_id,status)`、`idx_reindex_fingerprint(window_fingerprint)`。

`init/mysql/init.sql` 已同步同样的列/索引/建表块，保证新库初始化与 Flyway 结果一致。

## 5. 组件与数据流

```text
MiningService.tick()  (@Scheduled fixedDelay=60s, autoMineIntervalMinutes 节流)
  └─ 遍历有样本的 kbId（distinct）
       ├─ windowSamples(kbId, now-windowHours)
       ├─ RetrievalSampleCleaner.clean(samples)      → CleanResult
       ├─ HardCaseMiner.mine(kbId, cleaned, scores)  → MiningResult
       ├─ 回写 mining_label / mining_level（窗口内非难例置 null）
       ├─ MiningMetrics.onMined(type,kbId) + MiningAuditSink.onMining(...)
       └─ ReindexTrigger.evaluate(kbId, operator=system, manual=false)
            ├─ 阈值：样本数 ≥ min-samples、难例数 ≥ min-hard-cases、坏样本率 ≥ bad-rate-threshold
            ├─ 冷却/幂等：cooldownUntil、PENDING/RUNNING 同指纹
            └─ 创建任务 → miningExecutor.execute(execute(taskId))
                 └─ 逐篇 DocService.reindexDocument(docId)（删旧切片 → 重切分 → 重向量化）
```

手工链路：`POST /api/kb/mining/run` → `MiningService.submitMining` 立即返回 `RUNNING`；导出/触发/撤销均同步校验权限后异步或短事务完成。

## 6. 清洗规则（RetrievalSampleCleaner）

| 规则 | 行为 | 计数 |
|---|---|---|
| query 规范化去重 | `trim + lower + 去标点/空白` 后相同只留首条 | `duplicate` |
| 空 query | 丢弃 | `emptyQuery` |
| 过短/过长 | 长度 `< min-query-length` 或 `> max-query-length` 丢弃 | `tooShort` / `tooLong` |
| 融合结果为空或正文全空 | 标记 `lowQuality=true`，**保留**（零召回正是难例信号） | `lowQuality` |
| 同一 `docId+chunkIndex` 重复 | 保留最高分，其余剔除并写 note `DUPLICATE_CHUNK_REMOVED=n` | `duplicateChunks` |

## 7. 难例规则与等级（HardCaseMiner）

| 标签 | 判定 | 规则文本示例 |
|---|---|---|
| `ZERO_RECALL` | 原始召回片数（vector+bm25 去重）< `min-recall-chunks`，或融合为空，或 `hitCount<=0` | `ZERO_RECALL:recall=0,min=3` |
| `LOW_SCORE` | 三维（召回/精确/有用）均分 < `low-score-threshold`，或标注 `badSample=true` | `LOW_SCORE:avgScore=2.0,threshold=3.0` |
| `HALLUCINATION` | 反馈类型 `HALLUCINATION/DOC_ERROR`，或标注 `badType=HALLUCINATION` | `HALLUCINATION:feedback=HALLUCINATION` |
| `AB_DIVERGENCE` | 按 `expId@version` 分组，组样本数 ≥ `ab-min-group-size`，最差组与最好组均分差 ≥ `ab-divergence-delta`；仅最差组样本打标 | `AB_DIVERGENCE:group=exp-p29-ab@variant-B,avg=2.0,best=5.0,delta=3.0` |

等级：`HALLUCINATION` 或 ≥3 个标签 → `CRITICAL`；`ZERO_RECALL` 或 2 个标签 → `HIGH`；其余 → `MEDIUM`。同一样本可命中多标签，`rules` 列表逐条保留命中依据。

## 8. 数据集导出（DatasetExporter）

JSONL 每行一条：

```json
{"messages":[{"role":"system","content":"你是企业知识库问答助手…"},{"role":"user","content":"<query>"},{"role":"assistant","content":"<最高分片段正文>"}],"metadata":{"kbId":"kb-alice","sampleId":9001,"expId":"exp-p29-ab","version":"variant-A","strategySig":"...","experimentSig":"...","traceId":"...","hardCaseType":["LOW_SCORE","AB_DIVERGENCE"],"hardCaseLevel":"HIGH","positive":{"docId":10,"chunkIndex":0,"title":"...","score":0.9,"content":"..."},"negative":{"docId":299,"chunkIndex":0,"title":"...","score":0.1,"content":"..."}}}
```

- 正例 = 融合结果最高分片段；负例 = 最低分的不同片段（无则 `null`）；零召回样本没有正例，不导出；
- CSV 清单表头固定：`sampleId,query,kbId,expId,version,strategySig,experimentSig,traceId,miningLabel,miningLevel,positiveDocId,positiveChunkIndex,negativeDocId,negativeChunkIndex,exportBatchId,exportedAt`；
- 批次号 `batch-yyyyMMddHHmmss-6hex`，导出后按 `sampleId` 回写 `export_batch_id`；响应头带 `X-Export-Batch/X-Export-Rows/X-Export-Sha256`，内容 SHA-256 可校验。

## 9. 重索引状态机与幂等

状态：`PENDING → RUNNING → SUCCESS | FAILED`，人工可 `PENDING/RUNNING → CANCELLED`。

- 触发前置：`reindex-enabled=true`、样本数/难例数/坏样本率三阈值同时满足、无冷却、无同指纹活动任务；
- 去重条件：`countActiveByFingerprint` 只统计 `status in ('PENDING','RUNNING')`；终态后由 `cooldownUntil` 防重；
- 执行：逐篇 `DocService.reindexDocument`，每篇前重查任务状态，`CANCELLED` 立即停止；单篇失败 → 任务 `FAILED` + `detail` 记录 docId 与原因 + 联动 P25 `MINING_REINDEX_FAILED` 工单；
- 撤销：`cancel(taskId,kbId,operator,reason)` 先校验 kbId 归属，避免跨空间撤销；`detail=手动撤销：...`，冷却置当前时间便于重新触发；
- 样本快照：任务落库时写 `sample_snapshot={sampleCount,hardCases,badRate,windowHours}`，便于事后解释“为什么触发”。

## 10. 接口与权限

| 方法/路径 | 权限 | 说明 |
|---|---|---|
| `GET /api/kb/mining/report` | READER | 清洗统计、难例分布、等级、前 100 条案例、近期任务、阈值、指标快照 |
| `POST /api/kb/mining/run` | ADMIN | 手工触发一次挖掘，立即返回 `RUNNING`；`enabled=false` 返回 9999 |
| `GET /api/kb/mining/export` | ADMIN | `format=jsonl|csv`；`kbId=__all__` 仅平台 ADMIN；禁用返回 1001 |
| `POST /api/kb/mining/reindex/trigger` | ADMIN | 手动触发，返回 `CREATED/DUPLICATE/COOLDOWN/SKIP/DISABLED` |
| `GET /api/kb/mining/reindex/tasks` | READER | 任务列表（limit 1..200） |
| `POST /api/kb/mining/reindex/{taskId}/cancel` | ADMIN | 撤销，校验 kbId 归属 |
| `GET /api/kb/mining/status` | READER | 开关/阈值快照，用于确认 Nacos 是否生效 |

越权统一由控制器本地 `@ExceptionHandler(KbAccessDeniedException)` 转 HTTP 200 + `code=1003`（与 P23/P25 一致，避免被全局异常处理翻成 403）。

## 11. 指标与审计

| 指标 | 标签 | 说明 |
|---|---|---|
| `rag_mining_mined_total` | `hard_case_type,kbId` | 每类难例命中数 |
| `rag_dataset_export_total` | `format,kbId` | 导出批次/行数 |
| `rag_reindex_trigger_total` | `kbId,reason` | 触发原因（AUTO_BAD_RATE/MANUAL/DISABLED/…） |
| `rag_mining_duration_seconds` / `rag_dataset_export_duration_seconds` / `rag_reindex_duration_seconds` | `kbId` | 批处理耗时 |

审计统一 `tool_name=kb-mining`，事件 `MINING_BATCH/EXPORT/REINDEX_TRIGGER/REINDEX_CANCEL/REINDEX_FINISH`，携带 traceId、operator、kbId；导出额外记录批次号、行数、SHA-256。

## 12. 门禁验证记录（2026-11-26）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 离线异步不阻塞 | ✅ | `/run` 连续 10 次响应 18–27ms（均值 20.6ms）；队列积压时 `/api/chat` 仍 `code=0`（9.4s，模型已热）、`/report` 31ms；重索引失败任务生成 P25 工单 `#32 MINING_REINDEX_FAILED`，在线链路未中断 |
| ② 难例分级准确 | ✅ | 24 条夹具 → `hard=15`，`ZERO_RECALL=4/LOW_SCORE=8/HALLUCINATION=4/AB_DIVERGENCE=5`，`CRITICAL=4/HIGH=8/MEDIUM=3`；9006–9010 同时命中 `LOW_SCORE+AB_DIVERGENCE`，规则文本含组名/均分/阈值 |
| ③ 数据集导出合规 | ✅ | JSONL 11 行、3 条 messages、元信息五件套齐全；5 行含 negative(docId=299)；CSV 表头与配对列正确；`X-Export-Batch=batch-20261126202239-38a30b`、`X-Export-Rows=11`、SHA-256 返回 |
| ④ 增量索引幂等 | ✅ | task1 失败 → task2 手动撤销 → task3 `SUCCESS 2/2`，指纹 `47166d897c2242514e4aa12bdd42a9e6`；重复触发 `DUPLICATE`、冷却期 `COOLDOWN`、撤销后 15s 可重建 |
| ⑤ 权限隔离 | ✅ | bob（READER）report 正常、export/trigger/cancel 均 `1003`；bob 在另一空间为 EDITOR 仍不可导出；非成员 report `1003`；alice 平台 ADMIN `__all__` 导出 11 行 |
| ⑥ 热生效 + 降级 | ✅ | Nacos 改 `auto-mine-interval-minutes=1` 立即生效；`enabled=false` 后 status=false、run 9999、report 只读；`reindex-enabled=false` 返回 DISABLED；`low-score-threshold=1.5` 后 LOW_SCORE 8→3；恢复默认后全部回正，gateway pid 24756 未变 |
| ⑦ 回归稳定 | ✅ | 全量 **1088** 单测（基线 1073 + 15）全绿；E2E 双引擎通过；P23/P24/P25/P28 链路无回归 |

## 13. 回滚

1. **软回滚（优先）**：Nacos `rag.mining.enabled=false`，停止调度与手动挖掘；存量标签/导出批次/任务记录可读；
2. **局部关闭**：`rag.mining.reindex-enabled=false`（保留挖掘/导出，不重建）；`rag.mining.export-enabled=false`（导出返回 1001，其余正常）；
3. **代码回滚**：`git revert <P29 commit>` → 回到 P28 `cd13b61`；在线链路无依赖；
4. **数据侧**：`rag_reindex_task` 可导出后清空；`rag_retrieval_sample` 的 `mining_label/mining_level/export_batch_id` 可置空，不影响样本本体。

## 14. 风险与边界

- 挖掘是单线程批处理，超大空间（> `max-samples`）只处理窗口内前 N 条，可能漏掉尾部样本；
- 难例标签是规则结果，阈值调极端会放大/缩小难例量；报表提供 `thresholds` 便于对齐；
- 重索引会短暂删除并重建单文档切片，期间该文档检索可能缺失；任务限 `max-docs`，建议低峰执行；
- `DocService.reindexDocument` 依赖 MinIO 原文件；文件丢失会失败并告警，不会自动回滚旧切片；
- 导出内容含分片正文（截断 2000 字符）与 query，属于敏感数据，仅 ADMIN 可下载，文件不落服务端磁盘；
- P25 工单去噪窗口内同类失败会合并，不会每条失败都新开单。
