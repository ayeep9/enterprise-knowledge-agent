# P4a 落地记录（审查报告 R2 第四节 观察建议 #3 / #4 / #5，阶段 A 三项）

> 对应 `docs/review-report-r2.md` 第四节表中 #3（软删错误码复用）、#4（补偿仅留痕无自动重试）、#5（HanLP 运行时切换仅单测覆盖）。
> 落地日期：2026-10-16。构建：Spring Boot 3.5.3 / JDK 17（运行用 JDK21 启动 jar）。约束：未引入 LangChain4j / Spring AI；新逻辑均带「演示/生产推荐写法」中文注解。

---

## 一、验收摘要

| 项 | 观察 | 落地 | 验收结果 |
|---|---|---|---|
| A1（#3） | softDelete/restore/purge 失败复用 `DOC_UPLOAD_FAILED(2003)`，语义混淆 | 新增 `2008/2009/2010` 三个独立错误码，失败路径改用各自独立码 | 单测断言错误码；运行时正常软删/恢复/彻底删走通（outbox 全 SUCCEEDED） |
| A2（#4） | FAILED outbox 仅留痕+告警，无自动重试 | 新增 `OutboxCompensationScheduler`：60s 重扫、按 operation 幂等补偿、指数退避、达上限转 `NEEDS_MANUAL` | 运行时注入 FAILED 行 → 60s 内被补偿为 SUCCEEDED（attempts 0→1）；上限/幂等/退避由单测覆盖 |
| A3（#5） | HanLP 切换仅单测覆盖，未实测链路 | `--rag.retrieval.tokenizer=hanlp` 实测启动→上传→提问 | 实测通过：portable jar 内嵌词典（946ms classpath 加载，无网络下载），BM25 用 hanlp 分词建索引，提问命中该文档并答出精确答案；已切回默认 jieba |

构建：`mvn clean package` → **BUILD SUCCESS**；测试 **Tests run: 114, Failures: 0, Errors: 0, Skipped: 0**（基线 103，新增 11）。

---

## 二、改动文件清单

### 主代码
| 文件 | 改动 |
|---|---|
| `common/ErrorCode.java` | 新增 `DOC_SOFT_DELETE_FAILED(2008)` / `DOC_RESTORE_FAILED(2009)` / `DOC_PURGE_FAILED(2010)`，注释说明语义与原复用问题 |
| `service/doc/DocService.java` | softDelete/restore/purge 三个 catch 块改用各自独立错误码；新增 `compensate(OutboxEntity)` 及 `compensateSoftDelete/compensateRestore/compensatePurge` 三个幂等补偿方法 |
| `entity/OutboxEntity.java` | 新增状态常量 `STATE_NEEDS_MANUAL = "NEEDS_MANUAL"`（达上限转人工，不再自动重试） |
| `config/OutboxRescanProperties.java`（新增） | `rag.outbox.rescan.*` 参数：enabled / fixed-delay-ms(60000) / max-attempts(3) / backoff-base-ms(10000) |
| `service/doc/OutboxCompensationScheduler.java`（新增） | 定时重扫 + 退避 + 补偿 + 转人工；单实例 `synchronized` 锁（注释给出生产 Redis SETNX 伪代码） |
| `resources/application.yml` | 新增 `rag.outbox.rescan.*` 默认配置块 |

### 测试
| 文件 | 改动 |
|---|---|
| `service/doc/DocServiceRecycleTest.java` | 原软删失败用例补断言 `DOC_SOFT_DELETE_FAILED`；新增 restore/purge 失败错误码断言、`compensate` 幂等与「已 purge 视为成功」共 5 个用例（7→10） |
| `service/doc/OutboxCompensationSchedulerTest.java`（新增） | 7 个用例：FAILED→SUCCEEDED、失败未达上限保持 FAILED、达上限转 NEEDS_MANUAL、已达上限不再补偿、退避未到跳过、backoffMs 指数计算、开关关闭 |

### 文档
| 文件 | 改动 |
|---|---|
| `docs/api.md` | 错误码表新增 2008/2009/2010 三行 |
| `docs/prod-p4a.md` | 本文件 |

> Postman 集合未受影响：错误码为新增码、未改既有端点路径/入参，无需同步 postman。

---

## 三、新增错误码表（A1）

| code | 常量 | 触发路径 | 含义 |
|---|---|---|---|
| 2008 | `DOC_SOFT_DELETE_FAILED` | `DocService.softDelete` 删 Milvus/BM25 外部清理异常 | 软删(回收站)清理失败；outbox 已置 FAILED 待 A2 补偿 |
| 2009 | `DOC_RESTORE_FAILED` | `DocService.restore` 从 MinIO 回读→重嵌→重插任一步异常 | 回收站恢复失败；outbox FAILED 待补偿 |
| 2010 | `DOC_PURGE_FAILED` | `DocService.purge` 删 MinIO 对象/权限行/元数据行异常 | 彻底删除失败；文档仍在回收站/库中可重试 |

> 编号顺延上传码段（2007 FILE_EMPTY 之后）。原三处 `throw new BizException(ErrorCode.DOC_UPLOAD_FAILED, …)` 已替换。

---

## 四、A2 补偿重扫设计说明

### 4.1 触发与扫描
- `@Scheduled(fixedDelayString = "${rag.outbox.rescan.fixed-delay-ms:60000}")`，默认 60s；
- 查询 `outboxRepo.findByStateOrderByCreatedAtAsc(FAILED)`（最老先补偿）；
- 开关 `rag.outbox.rescan.enabled`（默认 true）。

### 4.2 按 operation 的幂等补偿（委托 `DocService.compensate`）
| operation | 补偿动作 | 幂等保证 |
|---|---|---|
| SOFT_DELETE | 删 Milvus 切片 + 移除 BM25 条目；若 `documents.deleted_at` 未落库则补置 | Milvus 按 doc_id 删 / BM25 removeIf 重复安全；404/不存在视为成功 |
| RESTORE | **先清旧 Milvus/BM25 再** `reindexFromMinio`（重嵌+重插+重建），最后清 `deleted_at` | 先删后插避免重复向量；文档已被 purge 则视为终态成功 |
| PURGE | 删 Milvus + BM25 + MinIO 对象 + 权限行 + 元数据行 | S3 删不存在对象天然幂等；doc 已删则无操作 |

### 4.3 退避 / 上限 / 转人工
- **指数退避**：第 n 次补偿前需距 `updated_at` 满足 `now - updated_at >= backoffBaseMs * 2^attempts`（默认基数 10s：attempts=1 等 10s、=2 等 20s、=3 等 40s）；未到则本轮跳过；
- **成功**：outbox 置 `SUCCEEDED`、清空 error_msg、`attempts+1`；
- **失败未达上限**：保持 `FAILED`、`attempts+1`、更新 error_msg，下轮退避后再试；
- **达上限（attempts >= maxAttempts，默认 3）**：置 `STATE_NEEDS_MANUAL`，写 `[ALERT][NEEDS_MANUAL]` 告警日志，并经 `BadCaseService.recordToolError` 登记坏例（detail 标注 NEEDS_MANUAL）；此后不再被 `findByState(FAILED)` 扫到 = 不再自动重试。
- 生产推荐写法（代码注释已注明）：改延迟队列/死信队列（RabbitMQ delayed-exchange / RocketMQ）驱动，达上限进死信交换机转工单，而非固定轮询扫表。

### 4.4 防并发
- **演示**：单实例 JVM 内 `synchronized(lock)` 保证同一时刻只有一个重扫循环；
- **生产**：多实例每个实例都会触发 `@Scheduled`，必须加分布式锁。注释给出 Redis SETNX 简化伪代码：
  ```java
  Boolean ok = redisTemplate.opsForValue().setIfAbsent("lock:outbox:rescan", "1", Duration.ofMinutes(2));
  if (Boolean.TRUE.equals(ok)) { try { doRescan(); } finally { redisTemplate.delete("lock:outbox:rescan"); } }
  ```

---

## 五、A3 HanLP 运行时切换实测记录

### 5.1 词典核实
`com.hankcs:hanlp:portable-1.8.6`（Maven 中央仓库，Apache-2.0）portable 变体内嵌简体词典，**首词调用时从 classpath 加载，无需联网下载**。启动日志实测：
```
main dict load finished, time elapsed 946 ms
model load finished, time elapsed 31 ms.
[TokenizerConfig] 生效分词器 = hanlp
[Bm25Index] 分词器 = hanlp，BM25 内存索引就绪
```
946ms 为 classpath 读词典耗时，全程无外网请求。

### 5.2 切换实测步骤与结果
1. 以 `java -jar rag-agent-backend-1.0.0.jar --rag.retrieval.tokenizer=hanlp` 启动（PID 32708）；
2. 上传 `sample-docs/运维规范.txt` → docId=24，chunkCount=2，日志：Milvus 写 2 片 docId=24、`[HanlpTokenizer] 词典首次加载完成`、`[Bm25Index] 增量索引 2 片, 当前总量=2`；
3. 提问「生产环境的发布窗口是每周几的什么时间？」→
   - 链路：`DECISION(RAG) → SUB_AGENT(RAG) → ANSWER`，traceId `57003dd0…`，latency 6.7s；
   - 回答：**「生产环境的发布窗口固定为每周三 22:00-24:00。」** —— 与文档原文完全一致，证明向量+BM25（hanlp 分词）混合检索命中该文档 docId=24。
4. 实测通过后已停 hanlp 实例，**以默认配置（jieba）重启**（PID 12556，日志 `[TokenizerConfig] 生效分词器 = jieba`，health=UP）。

> 结论：无需「待网络恢复实测」——portable jar 内嵌词典，运行时切换链路已端到端打通并留痕。

---

## 六、构建与运行时验证记录

### 6.1 构建
- 命令：`cd backend; mvn clean package`
- 结果：**BUILD SUCCESS**；`Tests run: 114, Failures: 0, Errors: 0, Skipped: 0`（基线 103 + 新增 11）
- jar：`backend/target/rag-agent-backend-1.0.0.jar`，大小 ~168 MB，时间戳 **2026-10-16 14:17:00**
- 完整日志：`logs/build-r2a.log`

### 6.2 运行时验证（默认 jieba 实例）
- **A1 正常路径**：上传 docId=22 → 软删 → 恢复 → 再软删 → 彻底删，MySQL 查 `recycle_outbox`：4 行依次 `SOFT_DELETE/RESTORE/SOFT_DELETE/PURGE` 全部 `SUCCEEDED`。错误码失败路径由单测覆盖（2008/2009/2010）。
- **A2 补偿路径**：手动 `INSERT` 一条 `doc_id=23, operation=SOFT_DELETE, state=FAILED, attempts=0, updated_at=NOW()-5min` 的 outbox 行；约 60s 后定时任务日志：
  ```
  [OutboxCompensationScheduler] 发现 1 条 FAILED outbox，开始补偿
  [OutboxCompensationScheduler] 补偿成功 id=13, docId=23, op=SOFT_DELETE, attempts=0->1
  ```
  DB 复查：该行 `state=SUCCEEDED, attempts=1, error_msg=NULL`，且 `documents.deleted_at` 已被补偿补置。上限转人工 / 幂等 / 退避计算由单测覆盖。
- **A3**：见第五节。

### 6.3 当前运行状态
- 后端以**默认配置（jieba）**运行，PID = **12556**，端口 18080，`/actuator/health` = UP；
- 日志：`logs/prod-p4a-backend.log`；hanlp 实测日志：`logs/prod-p4a-hanlp.log`。
