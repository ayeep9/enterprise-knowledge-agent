# 项目审查报告（2026-10-15）

> 审查对象：企业私有知识库 Agent（rag-agent-prod）
> 审查方式：源码逐项阅读 + 配置核对 + 测试实跑 + 产物一致性检查
> 结论：**通过（可交付）**，附 10 项生产化建议（P1/P2/P3 分级）。

---

## 一、测试实跑结果（本次执行）

| 项目 | 结果 |
|---|---|
| `mvn test`（首次，后台捕获 Maven 输出） | Tests run: **66**, Failures: 0, Errors: 0, Skipped: 0 → **BUILD SUCCESS** |
| `mvn test`（干净重跑，捕获真实退出码） | **MAVEN_EXIT_CODE=0** |
| 服务运行状态 | 后端 PID 10012 监听 18080；MySQL 13306 正常 |
| 说明 | 首次后台任务 exit=1 系 PowerShell `2>&1` 包装 native 命令的已知伪影（stderr 行被包装为 ErrorRecord），非构建失败；已用干净命令复核 |

## 二、按维度审查结果

### 2.1 架构符合性 ✅
- 四层架构落地：接入层（Controller/Filter）→ 能力层（RAG 混合检索/工具）→ 服务层（LLM/Embedding/Milvus/Redis/MinIO/MySQL）→ 可观测层（TraceFilter/Metrics/BadCase/TokenUsage）
- **自研编排合规**：ReActLoop 为纯手写状态机（IDLE→RUNNING→TOOL_WAIT→RUNNING→COMPLETED/FAILED），`pom.xml` 无 LangChain4j / Spring AI 依赖 ✅
- P3 全链路：MainAgent 意图路由（HIGH_RISK>WEATHER>CHITCHAT>RAG）→ 子代理（RagSubAgent/WeatherSubAgent，上下文隔离 ≤200 字摘要）→ HITL 审批（approve 恢复/reject 终止）✅
- 多模型扩展点：`ModelGateway` 接口 + `OpenAiCompatModelGateway` 实现（Ollama OpenAI 兼容，可换 Qwen/DeepSeek/Gemini 仅改配置）✅
- 插件式工具：`Tool` 接口 + `ToolRegistry` 注册表（isHighRisk/approvalReason 扩展点）✅

### 2.2 依赖与版本 ✅
- Spring Boot 3.5.3（Java 17）、Milvus SDK 2.5.10、MinIO 8.5.17、Tika 3.3.1、springdoc 2.9.1、mysql-connector-j 9.3.0（BOM）—— 均在 pom 注明核实日期 2026-10-14
- POM 强制 UTF-8、surefire forkCount=0 规避 Windows 跨盘符崩溃、Lombok 显式注解处理器 —— 工程化细节到位

### 2.3 容器隔离 ✅
- 独立 project `rag-agent-prod`、网络 `rag-agent-net`（显式 name）、命名卷 rag-*-data、容器名 rag-*；与既有 kb-* 项目零冲突
- 端口全高位且实测：18080/13306/16379/19000/19001/19531/19092；Milvus 19530 冲突已规避为 19531
- 依赖顺序与 healthcheck 齐全；嵌入式 etcd 方案有本机实证依据（ETCD_USE_EMBED）

### 2.4 安全 ✅（含观察项）
- 权限过滤在 Milvus 检索阶段下推（`doc_id in [...]` 标量过滤，物理隔离无权限片段）✅
- ReAct 循环工具执行注入隐藏参数（__visibleDocIds/__userId），模型不可见 ✅
- 高危删除：docId 确定性解析（杜绝 -1 误删）、审批前存在性预校验、级联删除（MySQL/MinIO/Milvus/BM25/权限）✅
- ThreadLocal 用户上下文 finally 清理（防线程复用串号）✅；统一 ApiResponse + 全局异常处理器 ✅
- ⚠️ 观察项（生产必须收敛，见第三节）：客户端可传 ?userId=；上传无类型白名单；X-User-Id 缺省 alice

### 2.5 可观测与评测 ✅
- TraceFilter 注入 MDC traceId 全链路日志；tool_records/token 用量/bad_cases（零命中、工具异常、LLM 失败）落库；Micrometer + Actuator 指标
- EvalService：demo.json 测试集 → recall@K/MRR/幻觉率实测（recall@K=1.0、MRR=0.438、幻觉率 0.0）

### 2.6 测试与验证 ✅
- 16 个测试类 66 用例：状态机合法性、审批状态机、消息截断、查询改写兜底、BM25/RRF/权限过滤、Tika 解析（txt+pdf）、Embedding Mock、坏例登记等
- 运行时冒烟 G1-G3 + e2e-demo.ps1 8/8 PASS（上传→问答→天气→审批→评测）
- 说明：单测均为 Mock/纯逻辑，真实链路（Milvus/MySQL/LLM）由冒烟与 e2e 补齐

## 三、生产化建议（按优先级）

### P1 上线前必须
1. **身份认证**：X-User-Id/缺省 alice 仅为演示；生产接真实登录态（OAuth2/JWT），服务端解析用户，**禁止客户端传 ?userId=**
2. **上传校验**：文件类型白名单（MIME+扩展名双检）、大小上限、可选病毒扫描；上传走独立审核流
3. **审批并发**：approve 端点当前靠 status=PENDING 判定，两个并发请求可能同时通过；生产加乐观锁（version 字段）或状态 CAS

### P2 短期改进
4. **审批执行异步化**：approve 仅置位，高危工具投递 MQ 异步执行 + WebSocket/邮件通知（当前在 HTTP 线程同步执行）
5. **ddl-auto=update → Flyway/Liquibase** 管理迁移（init.sql 已具备，接入迁移工具即可）
6. **工具执行防护**：工具调用加超时/熔断/重试（当前异常仅捕获转文本）；Reranker 由 jieba 词重叠升级为交叉编码器/LLM 打分
7. **上下文丢失兜底**：approve 时 Redis 上下文缺失（ctx=null）仍执行高危工具但无 __userId 注入——建议改为拒绝执行并要求重发任务

### P3 长期演进
8. **jieba-analysis 1.0.2 已停止维护**：评估 fork（如基于 jieba-analysis 的活跃维护版）或换 HanLP 分词
9. **删除一致性**：级联删除引入事务性发件箱/Saga + 补偿删除；高危删除改软删除+回收站 N 天
10. **镜像版本追赶**：网络恢复后按容器启动计划升级（mysql 8.4 LTS / redis 8.8 / milvus v2.5.27 / minio 2025-09 线），升级前备份卷

## 四、已披露限制（与 README 一致，非隐藏缺陷）

- BM25 索引内存态：后端重启需重传文档重建（有重建接口即重新上传）
- 评测 precision@K=0.292 为 6 篇小样本，建议扩样复测
- 镜像 tag 为网络受限下本机缓存版，升级路径已在 container-startup-plan 给出
- 嵌入式 etcd（非独立 etcd 容器）：数据随 rag-milvus-data 卷持久化

## 五、结论

**构建、测试、冒烟、端到端、交付物五条线全部通过，达到可交付标准。** 遗留项均为"演示→生产"收敛项（第三节），不影响当前演示与简历展示价值；建议按 P1→P2→P3 节奏在生产化迭代中消化。

---

## 六、生产化落地跟踪（2026-10-15）

> 第三节 10 项建议的闭环状态：✅ 已落地（实测通过）／⏳ 已评估、受网络限制待恢复后执行。构建随批次递增至 **Tests run: 103, Failures: 0**。

| # | 建议 | 状态 | 实现要点 | 对应文档 |
|---|---|---|---|---|
| 1 | P1 身份认证收敛 | ✅ 已落地 | `POST /api/auth/login` 签发 64 位 token（Redis `auth:token:*`，TTL 24h）、`/logout`、`/me`；受保护端点认 `X-Auth-Token`；全部 `?userId=`/body `userId` 入口移除；`X-User-Id` 降级为 deprecated 兼容回退（打 warn）；无 token → HTTP 401(1002/1004/1005) | [prod-p1.md](prod-p1.md) |
| 2 | P1 上传校验 | ✅ 已落地 | `UploadValidator`：扩展名白名单 `pdf,txt,md,doc,docx` + Tika 字节嗅探 MIME 双检（防伪装扩展名）+ 50MB 上限 + 空文件拦截；错误码 2004/2005/2006/2007 | [prod-p1.md](prod-p1.md) |
| 3 | P1 审批并发 CAS | ✅ 已落地 | `ApprovalEntity` 加 `@Version` 乐观锁 + `casResolvePENDING`（`UPDATE ... WHERE status='PENDING'`）；重复/并发 approve/reject → `code=3003`，且不执行高危工具、不写会话消息 | [prod-p1.md](prod-p1.md) |
| 4 | P2 审批执行异步化 | ✅ 已落地 | `@EnableAsync` + 独立 `approvalExecutor` 线程池；approve 仅 CAS 置位并立即返回 `executionState=QUEUED`，后台异步执行；新增 `GET /api/approvals/{id}` 轮询（QUEUED/RUNNING/SUCCEEDED/FAILED）；代码注释预留多实例迁 MQ（幂等键=approval_id）路径 | [prod-p2.md](prod-p2.md) |
| 5 | P2 Flyway 迁移 | ✅ 已落地 | 引入 `flyway-core` + `flyway-mysql`（BOM 托管 11.7.2）；`ddl-auto=none`；V1 基线（8 表+种子）/ V2 审批异步列 / V3 回收站+outbox；`baseline-on-migrate` 兼容既有库 | [prod-p2.md](prod-p2.md) |
| 6 | P2 工具防护 + Reranker | ✅ 已落地 | `ResilientExecutor`：`rag.tool.timeout-seconds=15`、只读瞬态失败重试 2 次（退避 300ms）、删除类绝不重试；Reranker 支持 `demo↔llm` 切换，llm 精排异常自动回退 demo 不阻断主链路 | [prod-p2.md](prod-p2.md) |
| 7 | P2 上下文丢失兜底 | ✅ 已落地 | 异步执行前从 Redis 重载 ctx；`ctx==null` 时**拒绝执行高危工具**，置 `executionState=FAILED`、`errorCode=3004 APPROVAL_CONTEXT_LOST`，绝不无权限注入删除 | [prod-p2.md](prod-p2.md) |
| 8 | P3 jieba 停维护替代 | ✅ 已落地 | 抽象 `Tokenizer` 接口（`JiebaTokenizer` 默认 / `HanlpTokenizer`），`rag.retrieval.tokenizer=jieba\|hanlp` 切换；引入 `com.hankcs:hanlp:portable-1.8.6`（Apache-2.0），BM25 主链路零改动 | [prod-p3.md](prod-p3.md) |
| 9 | P3 删除一致性 / 软删除 | ✅ 已落地 | `recycle_outbox` 发件箱（SOFT_DELETE/RESTORE/PURGE，PENDING/SUCCEEDED/FAILED）；`DELETE /api/docs/{id}` 改软删除进回收站（保留 7 天）；`/api/recycle`、`restore`、`purge`；每日 03:00 auto-purge 过期；MinIO 原文件保留供恢复 | [prod-p3.md](prod-p3.md) |
| 10 | P3 镜像版本追赶 | ⏳ 已评估受限、待网络恢复执行 | 2026-10-15 复测：mysql:8.4 / redis:8.8.3-alpine / milvus v2.5.27 / minio 2025-09 线 metadata 全部可达，但 blob 下载链 ~40 分钟零进展；运行栈维持缓存版（mysql:8.0 / redis:7.4-alpine / milvus v2.5.4 / minio 2025-04 线）全部 healthy；受控升级顺序、卷备份与回滚纪律已列清单 | [prod-p3-images.md](prod-p3-images.md) |

> 备注：LLM 默认模型已随本机 Ollama 漂移对齐为 `qwen3-4b:latest`（原 `qwen2.5-3b-instruct` 已移除，见 prod-p1.md 环境漂移说明）；接口变更（认证头、审批轮询、回收站、软删除语义）与最新错误码以 [`api.md`](api.md) 与 Postman 集合为准。
