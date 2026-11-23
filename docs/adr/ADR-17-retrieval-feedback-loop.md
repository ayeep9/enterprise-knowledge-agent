# ADR-17：检索负反馈闭环 + 样本自动回流训练集（P24）

> 状态：已实施并验证（2026-11-23）｜分支 `feature/distributed-agent`｜基线提交 `50fe41d`（P23）
> 范围：`backend/rag-kb`（`com.rag.kb.feedback`）、gateway 反馈接口、`V12__retrieval_feedback.sql`、13 键 Nacos 配置

---

## 1. 背景与目标

P23 建立了「检索质量评估」链路：自动采样 → 人工三维打分 → 报表。但它只有 **自动采样** 一个样本来源，
线上真实用户的「答错了 / 答不全 / 编造」这类信号完全没有进入评估池，导致：

1. 坏样本只能靠人工抽查，发现滞后；
2. 报表的 `badRate` 只反映标注员主观判断，缺少用户侧真实反馈；
3. 无法把「用户点了没用」的查询沉淀成回归测试集。

P24 的目标是补齐 **用户反馈 → 评估样本** 的闭环：

- 用户对单轮问答提交五类反馈之一（含可选备注）；
- 负反馈在满足门槛时 **自动回流** 成 P23 的评估样本（`source=USER_FEEDBACK`），可被建任务、派单、打分、导出 CSV；
- 反馈链路是问答的 **旁路**：DB 阻塞、队列满、落库连续失败都不得影响 `/api/chat`；
- 不新增业务表（复用 `rag_retrieval_sample`），P23 报表/导出/采样行为零回归。

## 2. 反馈模型

`FeedbackTypeEnum` 五类，`negative()` 仅对后四类为 true：

| 类型 | 语义 | 是否回流 |
| --- | --- | --- |
| `THUMB_UP` | 回答有帮助（正向） | 否（`skipReason=positive`） |
| `IRRELEVANT` | 召回内容不相关 | 是 |
| `HALLUCINATION` | 模型编造/无依据 | 是 |
| `INCOMPLETE` | 回答不完整 | 是 |
| `DOC_ERROR` | 文档本身错误/过期 | 是 |

`FeedbackSubmitRequest` 除 `kbId/type/remark` 外还带 `sessionId/messageId/query/traceId/expId/version/strategySig/experimentSig/cacheStatus/latencyMs/chunks`，
用于把反馈样本与 P20 缓存、P21 融合策略、P22 实验、P23 采样口径对齐（离线可复现）。

## 3. 架构与调用链

```text
POST /api/kb/feedback/submit
  └─ KbUserFeedbackController（越权统一 200 + code=1003）
     └─ UserFeedbackService.submit()
        ├─ 开关校验（enabled=false → BizException FEEDBACK_DISABLED，HTTP 200 code=9999 语义）
        ├─ 参数校验（kbId 非空、type 合法 → 否则 FEEDBACK_INVALID 2019）
        ├─ rbac.require(kbId, user, READER, false, "feedback.submit", traceId)
        ├─ 会话归属校验（仅本人会话可提交）
        ├─ 指标 onSubmit + 审计 FEEDBACK_SUBMITTED
        ├─ 回流门槛判定（reflow-enabled / negative / editor-reflow-only / dedupe）
        └─ FeedbackQueueDispatcher.submit(feedback)  ← 非阻塞入队，满则 drop
              └─ 单线程消费：FeedbackReflowWriter.write()
                    ├─ 单空间日上限判定（daily-reflow-limit-per-kb）
                    ├─ INSERT rag_retrieval_sample（source=USER_FEEDBACK）
                    ├─ 失败重试 max-retries / retry-backoff-ms
                    └─ 审计 FEEDBACK_REFLOED / FEEDBACK_RETRY_FAILED
```

同步路径只做校验 + 入队，**不访问样本表**（日上限判定放在写端），因此数据库表锁期间提交接口仍能立即返回
（门禁①实测：表锁 15s 期间提交 2.3s 返回 `reflow=queued`）。

## 4. 存储：复用 P23 样本表（V12 迁移）

`backend/gateway-service/src/main/resources/db/migration/V12__retrieval_feedback.sql` 对 `rag_retrieval_sample` 追加 5 列 + 2 索引：

| 列 | 说明 |
| --- | --- |
| `source` | `AUTO_SAMPLE`（P23 自动采样）/ `USER_FEEDBACK`（P24 回流）|
| `feedback_type` | `THUMB_UP/IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR` |
| `session_id` | 反馈所属会话（字符串，兼容内存会话）|
| `message_id` | 反馈所属消息 |
| `feedback_operator` | 提交人（列名避开 MySQL 关键字 `operator`）|

索引 `idx_sample_source(source, created_at)`、`idx_sample_session(session_id)`；迁移末尾 `UPDATE ... SET source='AUTO_SAMPLE' WHERE source IS NULL`，
存量样本全部回填为自动采样，P23 报表与 CSV 导出行为不变（`init/mysql/init.sql` 已同步）。

## 5. 回流门槛

判定顺序（`UserFeedbackService.submit`）与 `skipReason`：

1. `rag.retrieval.feedback.reflow-enabled=false` → `reflow-disabled`；
2. 非负反馈（THUMB_UP）→ `positive`；
3. `editor-reflow-only=true` 且提交人角色低于 EDITOR（且非平台 ADMIN）→ `role-below-editor`；
4. 同 `(kbId, 归一化 query)` 在 `dedupe-window-seconds` 内重复 → `dedupe`（指标 `dedupe.drop`）；
5. 入队被拒（容量满）→ `queue-full`（WARN + `dropped++`，接口仍 200）。

空 query 不是拒绝条件：归一化后为空时使用占位键 `kbId + "|_blank_"`，首条仍可回流、窗口内后续去重。
写端另有单空间日上限：`daily-reflow-limit-per-kb`（默认 20，<=0 不限），超出只 WARN 不报错。

## 6. 权限与数据隔离

- **提交**：需要该空间 READER 及以上（`KbRbacService.require`）；若带 `sessionId`，会话必须属于本人（否则「无权提交或查看他人会话的反馈」）。
- **查看汇总**：空间 ADMIN/OWNER 或平台 ADMIN；普通成员只能看自己提交的（`scope=SELF`）。
- **backlog**：EDITOR 及以上。
- 越权一律 HTTP 200 + `code=1003`（`KbUserFeedbackController` 的 `@ExceptionHandler(KbAccessDeniedException.class)`），
  与 P23 评估接口一致，避免被全局异常处理器翻成 HTTP 403。

## 7. 稳定性设计

| 风险 | 处理 |
| --- | --- |
| DB 慢/锁表 | 同步路径不查表；异步写端阻塞只影响队列深度（门禁①）|
| 队列积压 | 有界队列（`queue-size`，1~100000）+ 满则丢弃 + WARN + `dropped++`（门禁⑥）|
| 写库瞬时失败 | `max-retries`（默认 3）× `retry-backoff-ms`（默认 200ms），日志 `回流失败，200ms 后重试（n/3）` |
| 写库持续失败 | 丢弃 + `failed++` + 审计 `FEEDBACK_RETRY_FAILED`（`success=false`），不影响问答（门禁⑥）|
| 线程占用 | 复用已有 `approvalExecutor`，不新增线程池 |

## 8. 配置（13 键，全部 Nacos 热刷新）

前缀 `rag.retrieval.feedback`，环境变量 `RAG_RETRIEVAL_FEEDBACK_*`：

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `enabled` | true | 总开关；false 时提交 503 |
| `reflow-enabled` | true | 回流开关；false 只收集不回流 |
| `dedupe-window-seconds` | 300 | 同 kb+query 去重窗口（0=不去重）|
| `daily-reflow-limit-per-kb` | 20 | 单空间日回流上限（<=0 不限）|
| `queue-size` | 256 | 异步队列容量 |
| `max-retries` | 3 | 落库重试次数（0~10）|
| `retry-backoff-ms` | 200 | 重试间隔（0~60000）|
| `editor-reflow-only` | true | 仅 EDITOR+ 的负反馈自动回流 |
| `max-remark-length` | 500 | 备注截断（1~2000）|
| `sample-top-chunks` | 5 | 回流样本保存的分片条数（1~50）|
| `audit-enabled` | true | 审计（`tool_name=kb-feedback`）|
| `metrics-enabled` | true | Micrometer 指标 |
| `max-page-size` | 50 | 反馈列表分页上限（1~500）|

`FeedbackEnvironmentPostProcessor`（order = `HIGHEST_PRECEDENCE + 42`）负责环境变量覆盖与默认值兜底；
`FeedbackProperties` 带 clamp 方法（`effectiveQueueSize/effectiveMaxRetries/effectiveDailyLimit/...`），热更新即时生效。

## 9. 可观测

指标（Micrometer，`FeedbackMetrics`）：

- `kb.retrieval.feedback.submit{kbId,expId,feedbackType}`
- `kb.retrieval.feedback.reflow`
- `kb.retrieval.feedback.dedupe.drop`
- `kb.retrieval.feedback.retry`

审计（复用 `agent_tool_audit`，`tool_name=kb-feedback`）：`FEEDBACK_SUBMITTED`、`FEEDBACK_REFLOED`、`FEEDBACK_RETRY_FAILED`；
后者以 `success=false` + `errorType=FEEDBACK_RETRY_FAILED` 记录，可直接 `GET /internal/tool-audit/list?success=false&toolName=kb-feedback` 排查。

接口：`POST /api/kb/feedback/submit`、`GET /api/kb/feedback/list`、`GET /api/kb/feedback/sample-backlog`、`GET /api/kb/feedback/status`。

## 10. 门禁实测证据（2026-11-23，gateway 18180 + 真实 Ollama bge-m3）

| 门禁 | 实测 |
| --- | --- |
| ① DB 阻塞不阻塞 | 表锁 15s 期间提交 HALLUCINATION → 200 `reflow=queued`；解锁后 sampleId=122 入库 |
| ② 元数据完整 | sample 122：source/feedback_type/session_id/message_id/operator/exp_id/version/strategy_sig/experiment_sig/cache_status/latency/trace_id 全非空 |
| ③ 来源区分 | THUMB_UP→`positive`；DOC_ERROR→sample 123；taskId=3 导出 73 行，AUTO_SAMPLE=71/USER_FEEDBACK=2 |
| ④ 去重与日上限 | 重复 query→`dedupe`；上限 4 后第 5 条 WARN 且行数不变；backlog remainingToday=0 |
| ⑤ 权限隔离 | bob 汇总/他人会话/backlog 全 1003；alice scope=ALL total=4；bob 本人 scope=SELF total=0 |
| ⑥ 热生效与降级 | reflow=false→`reflow-disabled`；窗口 1s→间隔 3.4s 两条均入库；queue-size=1→`queue-full`；改表名→3 次重试 + `FEEDBACK_RETRY_FAILED` 审计 |
| ⑦ 回归 | `mvn -B -o test` 913 全绿（867+46）；E2E 10/10；关回流后 AUTO_SAMPLE/USER_FEEDBACK 计数不变 |

## 11. 踩坑记录

1. `FeedbackDeduper` 初版对空 query 直接拒绝，导致「无问句的负反馈永远进不了池」→ 改为占位键 `_blank_`。
2. `FeedbackTypeEnum.from` 不应抛异常（非法输入由服务层转 `FEEDBACK_INVALID`），否则单测与接口错误码不一致。
3. `remainingToday` 因 `Math.max(0, limit - today)` 提升为 `long`，断言必须用 `18L`。
4. 控制器测试必须放 gateway 模块（`rag-kb` 编译期看不到 `com.rag.gateway.kb`），并挂 `GlobalExceptionHandler` 才能断言 200+业务码。
5. 打包前必须杀掉占用 `target/*.jar` 的 java，否则 fat jar 会被覆盖成 178KB 瘦 jar。
6. `RENAME TABLE` 是最省事的「写库持续失败」造景方式，恢复后行数无损。

## 12. 限制与禁用场景

- 反馈只覆盖「单轮问答」，多轮整段对话的满意度不在本 ADR 范围；
- 回流样本的 `chunks` 来自客户端回传，若不回传则为空（打分时无分片上下文）；
- `editor-reflow-only=true` 时 READER 的负反馈只落审计不进池，适合生产灰度；
- 反馈不改变检索结果，也不触发缓存失效（它只是标注数据）。

## 13. 回滚

```powershell
# 1) 关闭回流（立即生效，不重启）
#    rag.retrieval.feedback.reflow-enabled=false
# 2) 关闭反馈入口
#    rag.retrieval.feedback.enabled=false
# 3) 代码回滚
git revert <P24 commit>
# 4) 数据库（可选，会丢反馈样本）
#    ALTER TABLE rag_retrieval_sample DROP COLUMN source, DROP COLUMN feedback_type,
#      DROP COLUMN session_id, DROP COLUMN message_id, DROP COLUMN feedback_operator;
docker compose up -d --force-recreate rag-mysql
```

关闭 `enabled` 后提交接口 503，P23 采样/评估/报表与检索链路完全不受影响。
