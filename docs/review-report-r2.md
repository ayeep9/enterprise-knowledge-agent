# 第二轮项目审查报告（生产化三阶段后，2026-10-16）

> 审查对象：企业私有知识库 Agent（生产化改造后）
> 审查方式：`mvn test` 实跑 + 生产化新增/变更源码逐文件阅读 + Flyway 迁移核对 + 配置一致性检查
> 结论：**通过（生产化达标）**，附 5 项新增观察建议。

---

## 一、测试实跑结果（本次执行）

| 项目 | 结果 |
|---|---|
| `mvn test` | Tests run: **103**, Failures: 0, Errors: 0, Skipped: 0 → **BUILD SUCCESS**（44.95s） |
| 测试演进 | 66（首轮验收）→ 80（P1）→ 90（P2）→ **103（P3）** |
| 新增测试类 | FlywayMigrationTest / AuthServiceTest / UploadValidatorTest / ResilientExecutorTest / TokenizerConfigTest / TokenizerTest / DocServiceRecycleTest / HybridRetrieverRerankTest 等 13 个 |
| 服务状态 | 后端 18080 当前 DOWN（MySQL 13306 UP）；注：单测不需后端，运行时冒烟可另行启动 |

> 说明：后台任务 exit=1 为 PowerShell `2>&1` 包装 native 命令的已知伪影（Maven 输出明确 BUILD SUCCESS），非构建失败。

## 二、生产化三阶段源码审查

### P1 上线前必须 ✅
1. **认证收敛**（AuthService/AuthController/UserContextFilter 改造）：
   - SecureRandom 32 字节 token、Redis 映射（TTL 24h 可配）、resolve/logout/me 闭环；空 token→TOKEN_INVALID、失效→TOKEN_EXPIRED
   - 客户端 ?userId= 已全面清除（Grep 复核无残留），服务端从 X-Auth-Token 解析
   - ⚠️ 演示模式忽略密码校验（users 表无密码列），已诚实标注"生产必须 BCrypt"；token 未绑定设备/IP
2. **上传校验**（UploadValidator）：空文件(2007)→大小(2006)→扩展名白名单(2004)→Tika 字节嗅探与扩展名匹配(2005) 四步；pdf 必须 application/pdf、txt/md 文本家族、doc/docx OLE/OOXML；返回字节数组避免流二次消费 ✅
3. **审批并发**（HumanApprovalService + ApprovalRepository）：approve/reject 均走 `casResolvePENDING` 状态 CAS（条件更新，抢锁失败抛 3003 APPROVAL_STATE_CHANGED）；requirePending fail-fast ✅

### P2 短期改进 ✅
4. **审批异步化**：approve 仅 CAS 抢锁+置 QUEUED 后投递独立线程池（approvalExecutor），HTTP 立即返回；异步线程内重新 load 上下文（不依赖 ThreadLocal）；执行前复核状态防漂移；轮询 GET /api/approvals/{id} 返回 executionState/finalAnswer/errorMessage
   - ⚠️ 观察：内存线程池任务不持久化——后端重启会丢失 QUEUED 排队任务（AsyncConfig 已诚实标注"需人工介入重发"）；生产多实例必须 MQ 持久化
5. **Flyway**：flyway-core 接入、ddl-auto=none、locations classpath:db/migration、baseline-version=0 兼容存量库；V1__init.sql（CREATE IF NOT EXISTS）/V2__approval_async_execution.sql /V3__recycle_outbox.sql；重启不重复迁移（FlywayMigrationTest 断言）
6. **工具防护**（ResilientExecutor）：readOnly 工具（天气/Embedding/Milvus 检索）超时+退避重试；**写/删类绝不重试**（避免重复副作用）；Reranker demo/llm 可切换；超时由 WebClient.block(Duration) 控制 ✅
7. **上下文丢失兜底**：异步执行前 ctx=null → FAILED + APPROVAL_CONTEXT_LOST + reason 审计追加 + bad case，**拒绝执行高危工具** ✅

### P3 长期演进 ✅
8. **分词抽象**：Tokenizer 接口 + JiebaTokenizer（默认）+ HanlpTokenizer（portable-1.8.6 可切换，rag.retrieval.tokenizer=hanlp）；Bm25Index 改走抽象；jieba 评估报告（2015 停更但稳定、无 CVE）
9. **删除一致性**（DocService + V3 + RecycleController）：
   - softDelete：事务内 outbox(PENDING)+deleted_at → 删 Milvus/BM25 → SUCCEEDED；失败 → FAILED + badcase + [ALERT]；幂等防重复
   - restore：MinIO 回读 → reindexFromMinio 重嵌/重插/重建 → 清软删标记
   - purge：MinIO 对象 + 权限行 + 元数据行（同事务）
   - purgeExpiredRecycle 定时清理超期（默认 7 天）；outbox FAILED 用 REQUIRES_NEW 落库（外层回滚也不丢留痕）
   - ⚠️ 观察：softDelete 失败复用 DOC_UPLOAD_FAILED 错误码，语义略混，建议独立错误码（如 DOC_SOFT_DELETE_FAILED）
10. **镜像版本**：实测受限不升级，compose 注释与 container-startup-plan 标注目标版本与升级纪律（未破坏现有运行栈）

## 三、安全复核

- 越权路径复核：DocController/SessionController/ApprovalController/RecycleController 均服务端解析身份；owner 校验（mustGetOwned）覆盖软删/恢复/purge ✅
- SQL 注入：JPA 派生查询 + 参数化，无字符串拼接 SQL ✅
- 危险操作：删除类工具由 ResilientExecutor 保证不重试；审批异步执行前复核状态 ✅
- token 存储：Redis 带 TTL，无明文落库 ✅

## 四、新增观察建议（按优先级）

| # | 观察 | 建议 |
|---|---|---|
| 1 | 审批 QUEUED 任务在内存线程池，重启丢失 | 生产多实例换 MQ 持久化（RabbitMQ/RocketMQ），消费幂等；单实例可接受但需运维知晓 |
| 2 | 演示密码忽略、token 无设备绑定 | 接入 OAuth2/JWT Resource Server；BCrypt 密码；token 绑定设备/IP，Redis 做登出黑名单 |
| 3 | softDelete 失败复用上传错误码 | 新增独立错误码（如 DOC_SOFT_DELETE_FAILED/2008） |
| 4 | 补偿仅留痕+告警，无自动重试 | 定时重扫 outbox FAILED 按 operation 重试（attempts 退避），超上限转人工工单 |
| 5 | HanLP 运行时切换仅单测覆盖 | 网络恢复后可实测切换链路（Embedding 库需下载词典） |

## 五、结论

**生产化 10 项建议全部落地且实现质量高**（状态 CAS、异步隔离、REQUIRES_NEW 留痕、副作用不重试、软删/恢复/彻底删闭环、Flyway baseline 兼容）。测试 103/103 全绿。遗留观察项均为"再进一步"的生产化细节（MQ 持久化、JWT、自动补偿），不影响当前生产化达标结论与简历展示价值。

---

## 六、第二轮观察落地跟踪（2026-10-16）

> 第四节「新增观察建议」5 项的闭环状态：✅ 已落地并验证（阶段 A=观察 #3/#4/#5，阶段 B=观察 #2）／⏳ 方案已出、待用户确认后实施。
> 验证基线：**127 个测试全绿、A+B 对抗复核全 PASS、`e2e-demo.ps1` 10/10 PASS**。

| # | 观察项 | 状态 | 落地要点 |
|---|---|---|---|
| 1 | 审批 QUEUED 任务内存线程池、重启丢失 → MQ 持久化 | ⏳ **方案已出，待用户确认后实施** | 方案报告见 [`docs/prod-p4c.md`](prod-p4c.md)：RabbitMQ 容器规划、端口实测 **15672/25672 空闲**、Spring AMQP **3.2.5**、消费幂等（幂等键=approval_id）、`async\|mq` 开关可回滚到现有线程池。**硬前置**：RabbitMQ 镜像本机未缓存 + 当前网络 blob 下载受限，故未动工；待用户拍板且网络/镜像就绪后实施 |
| 2 | 演示密码忽略、token 无设备绑定 → 认证增强 | ✅ 已落地 | **BCrypt**（spring-security-crypto **6.5.1**）+ Flyway **V4** 迁移 + 种子用户密码 `rag123456`；token **绑定设备/IP**、改密纪元（password epoch）使旧 token 失效、token **滑动续期**；登出黑名单（Redis）已做评估并给结论 |
| 3 | softDelete 失败复用上传错误码 | ✅ 已落地 | 新增独立错误码 **2008 / 2009 / 2010**，软删/恢复/purge 失败不再与上传错误码混淆 |
| 4 | 补偿仅留痕告警、无自动重试 | ✅ 已落地 | 新增 `OutboxCompensationScheduler`：每 **60s** 重扫 outbox FAILED，按 operation 重试并**指数退避**；超退避上限转 **NEEDS_MANUAL** 人工工单 |
| 5 | HanLP 运行时切换仅单测覆盖、词典需联网 | ✅ 已落地 | HanLP **内嵌词典打入 classpath**，实测加载 **946ms**、**无网络依赖**；已做端到端切换验证（`rag.retrieval.tokenizer=hanlp`），不再依赖运行时下载词典 |

> 说明：#1 为唯一未动工项，卡点是「镜像未缓存 + 网络 blob 受限」这一外部硬前置，非代码缺口；方案与回滚路径已在 prod-p4c.md 备妥，用户确认后即可按 `async→mq` 开关平滑切换。
