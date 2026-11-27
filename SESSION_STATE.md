# 工作状态快照 —— 分布式演进 P1–P4 全部闭环（feature/distributed-agent）✅

> 更新时间：2026-10-17（P4-1 OpenFeign + P4-2 Seata 完成并现场核验）
> 状态：**main 锁定单机基线；feature 分支分布式演进 P1 模块拆分 → P2 Nacos+split-package+ADR-01 → P3 分布式锁 → P4-1 OpenFeign 跨服务调用 → P4-2 Seata 分布式事务全部闭环并推送 Gitee**。
> 2026-10-20 追加：**Docker 隔离拆分完成**（业务端口迁移 18180/18181/18182，6 基础设施容器全入 rag-agent-net，零匿名卷，160 测试全绿 + e2e 10/10），详见文末章节与 docs/docker-isolation.md。
> 2026-10-20 再追加：**Nacos 容器化完成**（rag-nacos v3.0.2 + 命名卷 rag-nacos-data，接入 rag-agent-net，替代本地 D:\Nacos 兜底；控制台/配置/规则/注册全链路实测），详见 docs/docker-isolation.md §12 与文末章节。
> 2026-10-21 追加：**P6 Nacos 容器端口规范化 + 双模式开关完成**（容器内 8848/8080 官方默认，宿主仍 18848/18849；`nacos.docker-mode` 或 `NACOS_DOCKER_MODE` 一键切换容器/外部，168 测试全绿，docker 模式 E2E 10/10），详见 docs/nacos-container-guide.md。
> 2026-10-22 追加：**P7 Milvus 容器标准化 + 向量库双模式完成**（命名卷 rag-milvus-data、健康检查/重启策略/限额 2GiB·4CPU、`milvus.docker-mode` 双模式、Nacos 动态下发 rag.milvus.uri 热刷新、182 测试全绿、docker/local 两模式 E2E 各 10/10），详见 docs/docker-isolation.md §13 与 SESSION_STATE 文末章节。
> 2026-10-26 追加：**P8 RAG 混合检索 + 重排链路 + 全参数 Nacos 热刷新完成**（向量+BM25 双路召回 → RRF/加权融合 → 内容去重 → BGE-M3 重排；15 个 `rag.retrieval.*` 参数全部 Nacos 热刷新免重启；三级降级 + 重排熔断；216 测试全绿、E2E 连跑 3 次 10/10；修复「片段只截前缀」导致的间歇性「暂未找到」），详见 docs/docker-isolation.md §14 与 docs/nacos-container-guide.md §12。
> 2026-10-30 追加：**P9 文档摄入哈希去重 + BM25 持久化完成**（文档级 sha256 + 切片级 Jaccard 双级去重、BM25 快照落 `data/bm25/bm25-index.tsv` 重启 17ms 恢复、4 个开关 Nacos 热生效、252 测试全绿、E2E 连跑 3 次 10/10），详见 docs/docker-isolation.md §15 / docs/nacos-container-guide.md §13 / docs/adr/ADR-02-bm25-persistence.md。
> 2026-11-21 追加：**P10 Spring AI 底层接入 + LangChain4j Agent 编排分层桥接完成**（新模块 `backend/ai-bridge`，包根 `com.rag.bridge.langchain4j`；Spring AI 1.1.2 负责模型接入/参数托管/流式，LangChain4j 1.3.0 负责 Agent 编排，中间薄适配器双向桥接；`ai.bridge.enabled` 等 13 键 Nacos 热刷新免重启，熔断 3 次/30s 自动降级回原生 Spring AI；**292 测试全绿**（252 + 40 新增）），详见 docs/adr/ADR-03-ai-bridge-layering.md 与 docs/nacos-container-guide.md §14。
> 2026-11-21 再追加（P11）：**LangChain4j Agent 工具调用标准化 + 工具注册中心完成**（新模块 `backend/agent-toolkit`，包根 `com.rag.agent.toolkit`；`@RagTool` 声明 + `ToolRegistry` 自动扫描注册 + 调用切面（参数校验/脱敏/权限/限流/埋点）+ 总开关与单工具开关 Nacos 热生效 + `ToolAgentDemo` 对接 P10 桥接模型；**334 测试全绿**（292 + 42 新增）），详见 docs/adr/ADR-04-agent-tool-registry.md 与 docs/nacos-container-guide.md §15。
> 2026-11-21 三追加（P12）：**工具调用 Redis 分布式限流 + MySQL 持久化审计闭环**（`RateLimitRouter` 门面 + Redis ZSET/Lua 60s 滑动窗口，多 gateway 实例共享计数、Redis 故障自动降级单机不中断；`agent_tool_audit` 表异步入库 + `GET /internal/tool-audit/list` 查询（SELF/ALL 权限、分页过滤、入库即脱敏）；新增 5 键 Nacos 热生效；**377 测试全绿**（334 + 43 新增）），详见 docs/adr/ADR-05-agent-tool-audit-ratelimit.md 与 docs/nacos-container-guide.md §16。
> 2026-11-21 四追加（P13）：**Agent 会话持久化 + 多轮记忆隔离 + 记忆压缩闭环**（`agent_session`/`agent_session_message` 双表 + Flyway V7；会话绑定 `sessionId+userId`、用户隔离（越权 403）、归档/软删/TTL 滑动过期 + 定时淘汰；消息以 LangChain4j `ChatMessage` JSON 无损落库；逼近阈值自动摘要压缩（复用 P10 桥接模型，8s 超时熔断 + 失败降级截断）；`SessionChatMemory` 适配 LangChain4j `ChatMemory`，关闭开关退回内存会话；审计 `session_id` 关联（`/internal/tool-audit/list?sessionId=`）；13 键 Nacos 热生效；**427 测试全绿**（377 + 50 新增）），详见 docs/adr/ADR-06-agent-session-persistence.md 与 docs/nacos-container-guide.md §17。

> 2026-11-21 五追加（P14）：**桥接层 baseUrl 路径拼接修复 + 模型健康探针 + 统一 AI 异常码闭环**（`OpenAiCompatibleUrlResolver` 兼容 `http://host:11434/v1` 与 `http://host:11434` 两种写法、末尾斜杠与完整 completions 路径；`GET /internal/bridge/health/model` 独立 daemon 线程探测，up→200 / down→503 / 关闭→200 code=6202，返回统一 code+type+category；`AiErrorCodeEnum` 21 码（模型 61xx / 桥接 62xx / 工具 63xx / 会话 64xx / 参数 65xx）+ `AiErrorCodeMapper` 统一翻译；`url-compat.enabled`、`probe.enabled`、`probe.timeout-ms` 等 5 键 Nacos 热刷新；**454 测试全绿**（427 + 27 新增）），详见 docs/adr/ADR-07-bridge-url-fix-and-error-code.md 与 docs/nacos-container-guide.md §18。

> 2026-11-21 六追加（P15）：**Agent SSE 流式输出标准化 + 断连兜底 + 流式会话审计闭环**（固定 6 事件协议 meta/chunk/tool_call/tool_result/completion/error；分片节流 chunk-size/min-interval-ms；断连自动取消桥接模型 Disposable 并审计 STREAM_INTERRUPTED；仅 completion 写 AI 消息保证会话一致性；异常走 P14 统一码（6105 等）；6 键 Nacos 热生效；**494 测试全绿**（454 + 40 新增）），详见 docs/adr/ADR-08-sse-stream-standard.md 与 docs/nacos-container-guide.md §19。

> 2026-11-22 七追加（P16）：**新旧流双路由灰度 + 前端 SSE 订阅 SDK + 流式调试观测面板 + 压测脚本闭环**（旧 `/api/chat/stream` 零改动，`ai.agent.stream.legacy-route.enabled=false` 时旧接口 503+6501 并提示走新流；前端 `frontend/src/utils/agentStreamClient.ts` 解析 meta/chunk/tool_call/tool_result/completion/error、seq 校验、traceId 透传、断线一次重连；`/internal/stream-debug/{status,list,detail,clear}` 按 traceId 复盘事件序列/节流间隔/审计状态，关闭开关 403；`scripts/stream-stress-test.ps1` 并发/断连/热切换 7/7 PASS；顺带修复 P5-B Sentinel 对旧 SSE 双重计数导致的 429（`spring.cloud.sentinel.filter.enabled=false`）；**513 测试全绿**（494 + 19 后端）+ 前端 13 用例），详见 docs/adr/ADR-09-stream-legacy-compat.md 与 docs/nacos-container-guide.md §20。

> 2026-11-22 八追加（P17）：**知识库文档异步导入流水线 + 任务状态机 + RabbitMQ 重试死信 + 导入权限切面 + 审计埋点闭环**（新模块 `backend/rag-kb`（包根 `com.rag.kb`），上传改为「同步受理 + MQ 异步流水线」：MinIO 落盘 → `rag.kb.import.queue` → 解析/切片/向量化 → 状态机 `PENDING/UPLOADED/PARSING/CHUNKING/EMBEDDING/SUCCESS/FAILED/DEAD`；重试队列按消息 TTL 指数退避（3s→6s→12s，封顶 60s），耗尽或不可重试进死信 `rag.kb.import.dlq` 并可 `POST /api/kb/import/retry/{id}` 人工重推；`kb_space` 空间归属 + `RequireKbOwner` 切面（owner/ADMIN，越权 403）；12 键 `ai.kb.import.*` Nacos 热生效；**565 测试全绿**（513 + 52 新增），E2E 10/10），详见 docs/adr/ADR-10-kb-async-import-pipeline.md 与 docs/nacos-container-guide.md §21。

> 2026-11-22 九追加（P18）：**知识库文档回收站 + 版本快照 + Milvus/BM25 双索引原子清理 + TTL 自动清理 + 删除审计闭环**（`documents` 扩 `kb_id/clean_state/clean_error/current_version` 四列 + 新表 `kb_doc_snapshot`（Flyway **V9**）；硬删改走 `DualIndexCleaner` 成对判定——Milvus/BM25 任一失败即 `clean_state=CLEAN_FAILED` + 保留元数据 + `POST /api/kb/recycle/{docId}/clean-retry` 可重试，不再留脏索引；覆盖上传自动生成 MinIO 快照并支持 `rollback`（回滚只换文件快照、复用 P17 流水线增量向量化）；`KbRecycleCleanJob` 按 `ai.kb.recycle.ttl-seconds` 定时硬删到期回收站文档（Redis 锁串行 + `max-batch` 限批）；`@RequireKbDocOwner` + `KbSpaceGuard` 做 owner/ADMIN + 跨库拦截；`ImportAuditStatus` 扩 7 事件、`tool_name=kb-recycle` 落 `agent_tool_audit`（traceId 贯穿）；9 键 `ai.kb.recycle.*` Nacos 热刷新；**610 测试全绿**（565 + 45 新增），软删/恢复/双索引/快照/回滚/TTL/权限/审计门禁①–⑦全过），详见 docs/adr/ADR-11-kb-recycle-snapshot.md 与 docs/nacos-container-guide.md §22。

> 2026-11-22 十追加（P19）：**知识库空间管理 + 成员权限 RBAC + 空间配额 + 空间审计闭环**（`kb_space` 扩 status/description/updated_at/deleted_at/deleted_by + 新表 `kb_space_member`/`kb_space_quota`（Flyway **V10**，存量 owner 自动迁移为 OWNER 成员）；四角色 OWNER/ADMIN/EDITOR/READER 层级判定 + `@RequireKbRole` 注解与 `KbRbacAspect`，P17/P18 旧切面在 `rbac-enabled=true` 时内部委派 RBAC、false 时回退旧 owner 逻辑；空间生命周期 创建/编辑/停用/启用/软删（有未删文档拒删 `code=2015`），停用空间写 403、读按 `read-allowed-when-disabled`；配额三指标（文档数/切片数/存储字节）在上传与恢复入口拦截（超限 `code=2011`），指标由 MySQL+Milvus+MinIO 聚合（`storageSource=minio/task-fallback/none`）；12 键 `ai.kb.space.*` Nacos 热生效（含 `disabled-spaces` 灰度禁用）；空间事件统一 `tool_name=kb-space` 落 `agent_tool_audit`；**681 测试全绿**（610 + 71 新增），E2E 10/10、SSE/工具/检索零回归），详见 docs/adr/ADR-12-kb-space-rbac-quota.md 与 docs/nacos-container-guide.md §23。
> 2026-11-22 十一追加（P20）：**混合检索链路多级缓存（L1 Caffeine + L2 Redis）+ 文档/空间粒度精准失效 + 后台预热 + 命中率指标埋点 + 灰度开关闭环**（`backend/rag-kb` 新增 `retrieval/cache` 包：`RetrievalCacheAspect` 以 `@Around` 切 `HybridRetriever#retrieve`，装饰器包装 L1→L2→回源，检索业务代码零改动；key = `kb:retrieval:v1:{scope}:{paramSig}:{queryHash}:{visibleHash}`，绑定空间、15 个检索参数与**权限可见集**（同问句不同权限不串缓存，避免越权）；缓存只存分片元数据，命中后按 (docId,chunkIndex) 从 BM25/Milvus 重新水合正文；失效走 `rag.kb.cache.invalid.*` MQ 异步（导入成功/覆盖上传/快照回滚/回收站/恢复/硬删/空间停用删除/手动），倒排按全局 docId 建（修正初版按 (scope,docId) 分片导致失效命中 0 条）；预热状态存 Redis 不建表；Micrometer `kb.retrieval.cache.*` 指标 + `/api/kb/retrieval-cache/{status,invalidate,invalidate-all,preheat,preheat/{taskId}}`（RBAC ADMIN/OWNER，READER 403）；18 键 `ai.kb.retrieval.cache.*` Nacos 热生效；**728 测试全绿**（681 + 47 新增），E2E 10/10），详见 docs/adr/ADR-13-kb-retrieval-cache.md 与 docs/nacos-container-guide.md §24。
> 2026-11-23 十二追加（P21）：**检索融合策略 SPI 化（rrf / linear-weight / raw）+ 多策略权重热配置 + 缓存 strategySig 隔离 + 逐分片打分埋点 + 策略灰度与异常降级**（`backend/rag-service` 新增 `retrieve/strategy` 包：`RetrievalFusionStrategy` SPI + `VectorChunk/Bm25Chunk/FusedChunk/FusionParam/FusionOutcome` records + 三策略实现 + `RetrievalFusionStrategyFactory`（implements `FusionSignatureProvider`，未知策略/灰度禁用/策略抛异常 → warn + 基线 RRF 兜底 + `degraded=true`）+ `RetrievalFusionSettings`（每请求现读 Environment，键 `rag.retrieval.fusion.*`）+ `FusionMetrics` + `RetrievalFusionChangeListener`（EnvironmentChangeEvent/RefreshScopeRefreshedEvent → `STRATEGY_CHANGED`/`PARAMS_CHANGED` 审计）+ `config.{RetrievalFusionProperties,RetrievalFusionEnvironmentPostProcessor(order=MIN+36),RetrievalFusionConfiguration}` + `@EnableFusionStrategy`；`HybridRetriever` 仅用 setter 注入工厂、主流程与可见过滤顺序不变；`RetrievalCacheKeyGenerator` key 追加 `strategySig`（无 provider 为 `base`）；gateway `com.rag.gateway.kb.KbFusionStrategyController`（`/api/kb/fusion-strategy/{list,current,switch}`，list/current 需 READER、switch 需平台管理员）；审计 `tool_name=kb-fusion-strategy`；10 键 Nacos 热生效；**772 测试全绿**（728 + 44 新增），E2E 10/10），详见 docs/adr/ADR-14-retrieval-fusion-strategy.md 与 docs/nacos-container-guide.md §25。
> 2026-11-23 十三追加（P22）：**检索 A/B 实验框架 + 按知识库空间流量染色 + 实验指标/审计闭环**（backend/rag-service 新增 retrieve/experiment 包：RetrievalExperimentRouter 按 kbId 分桶染色（sha256(kbId|value|expId) 前 8 hex % 100），ExperimentAspect（order=HIGHEST_PRECEDENCE+10，比 P20 缓存切面更外层）把命中版本写入 ExperimentContext ThreadLocal，RetrievalSettings/RetrievalFusionSettings 在 current() 末尾叠加实验组覆盖（融合策略/权重/rrf-k/topK/重排开关）；实验组切换后缓存 key 追加 experimentSig（9 段），无实验严格保持 8 段（P21 兼容）；ExperimentValidator 校验 percent 越界/重复 expId/variants 超限/同 kbId 冲突（后者整条拒绝并 WARN）；ExperimentMetrics 按 expId+version 记 group/cost/hit/miss；ExperimentAuditPublisher 以 tool_name=kb-experiment 落 agent_tool_audit；gateway KbExperimentController 提供 /api/kb/experiment/{list,current,update,stop,stop-all,reset-overrides}（写接口平台 ADMIN，非管理员 code=1003）；6 键 rag.retrieval.experiment.* Nacos 热生效、无新增 DB 表；**807 测试全绿**（772 + 35 新增），E2E 10/10），详见 docs/adr/ADR-15-retrieval-ab-experiment.md 与 docs/nacos-container-guide.md §26。
> 2026-11-23 十四追加（P23）：**检索质量评估 + 异步采样 + 人工标注工单 + 三维打分看板 + A/B 报表/CSV 导出完成**（backend/rag-kb 新增 `evaluation` 包（sample/service/audit）与 `metric/EvaluationMetrics`、四实体 + 四仓库、Flyway **V11** 四表；采样切面工作在缓存切面外层（`Ordered.LOWEST_PRECEDENCE - 10`），缓存命中/未命中经 `CacheAccessSignal` 随样本落库；三维打分 1–5（召回完整性/精准度/有用性）+ 坏样本标记，多打分自动求均值；报表按 expId+version 分组输出均分/坏样本率/平均与 P95 耗时/缓存命中率；CSV 带 UTF-8 BOM、平台 ADMIN 导出；11 键 `rag.retrieval.evaluation.*` 全部 Nacos 热生效，队列溢出/DB 异常只丢样本；**867 测试全绿**（807 + 60 新增）、E2E 10/10），详见 docs/adr/ADR-16-retrieval-evaluation.md 与 docs/nacos-container-guide.md `27。
> 2026-11-23 十五追加（P24）：**检索负反馈闭环 + 样本自动回流训练集完成**（`backend/rag-kb` 新增 `com.rag.kb.feedback`：五类反馈 THUMB_UP/IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR + 可选备注，绑定 sessionId/messageId/kbId/query/traceId/expId/version/strategySig/experimentSig/cacheStatus/latencyMs；同步受理只做校验+入队（不查样本表），异步消费写 `rag_retrieval_sample`（`source=USER_FEEDBACK`，Flyway **V12** 追加 source/feedback_type/session_id/message_id/feedback_operator 五列，存量回填 AUTO_SAMPLE）；回流门槛 = `reflow-enabled` → 负反馈 → `editor-reflow-only`（EDITOR+）→ 去重窗口 → 单空间日上限；队列满/写库重试耗尽只丢样本、绝不阻塞问答；权限 = 本人会话可提交、空间 ADMIN+ 看汇总、EDITOR+ 看 backlog，越权统一 200+code=1003；13 键 `rag.retrieval.feedback.*` Nacos 热生效；审计 `tool_name=kb-feedback`；**913 测试全绿**（867 + 46 新增），E2E 10/10），详见 docs/adr/ADR-17-retrieval-feedback-loop.md 与 docs/nacos-container-guide.md §28。
> 2026-11-24 十六追加（P25）：**检索异常诊断引擎 + 自动告警工单 + 根因归类完成**（backend/rag-kb 新增 `com.rag.kb.diagnose`：21 类（5 规则实现 / 7 根因 / 聚合 / 工单服务 / 推送门面 / 审计 / 指标 / EPP+配置）+ Flyway **V13** `rag_alarm_ticket`；窗口聚合按 空间×实验组×策略签名 统计召回/负反馈/缓存命中/P95/超时/零召回；规则异常逐条隔离、诊断在 `scheduling-1` 独立线程、DB 表锁期间问答 p95=32ms；去噪合并/静默/上限丢弃、RBAC（READER 只读、写与导出需 ADMIN、全局工单仅平台管理员）、Log/Webhook 推送渠道；`rag.diagnose.*` 28 键 + `rag.alarm.push.*` 5 键 Nacos 热生效（`fixed-delay-ms`/`initial-delay-ms` 需重启）；**986 测试全绿**（913 + 73 新增）、E2E 9/10（唯一 FAIL 为 Open-Meteo 外网不可达），详见 docs/adr/ADR-18-diagnose-alarm-engine.md 与 docs/nacos-container-guide.md §29。
> 2026-11-24 十七追加（P26）：**双编排引擎完成**（默认 Spring AI Alibaba `ReactAgent` 主线 + 自研状态机 `self-built` 可选；`AgentFacade` 门面 + `ToolAdapter` 双向工具适配 + `AgentApprovalAspect`+`rag_agent_snapshot`(V14) HITL 快照续跑 + 流式桥接 + `rag_agent_engine_*{agent_engine}` 双引擎指标；`rag.agent.engine-mode` Nacos 热切换免重启；**1034 测试全绿**（986 + 48），双引擎 E2E 各 11/11（`scripts/e2e-agent-engine.ps1`），详见 docs/adr/ADR-19-dual-agent-engine.md 与 docs/nacos-container-guide.md §30。
> 2026-11-26 十九追加（P28）：**多模型资源池 + 按引擎路由（权重/标签/熔断降级）完成**（`backend/agent-service/src/main/java/com/rag/agent/modelpool`：`ModelPoolRegistry`（健康探测+手动覆盖）、`ModelRouteService`（disabled→manual→sticky→健康+熔断权重→priority 降级）、`ModelCircuitBreaker`（`(engine,modelId)` 粒度，连续失败/窗口失败率/半开探测）、`RoutingChatModel`（Spring AI ChatModel 装饰器）+ `RoutingModelGateway`（自研 ModelGateway 装饰器，@Primary）、`ModelPoolController`（`/internal/model-pool/{list,audit,manual-switch,probe}`）、`rag_model_*` 指标、Flyway **V15** `rag_model_route_event`、网关 `ModelCircuitAlertListener` 联动 P25 工单、Grafana 追加 4 面板、Prometheus `rag-model-pool` 4 条告警；`rag.model.route.*` Nacos 热生效实测 1466ms、开关关闭直连原模型；**1073 测试全绿**（1048 + 25），双引擎 E2E 各 11/11），详见 docs/model-pool-and-routing.md 与 docs/adr/ADR-20-model-pool-routing.md。
> 2026-11-25 十八追加（P27）：**双引擎可观测体系标准化完成**（`backend/agent-service/src/main/java/com/rag/agent/metrics`：`AgentMetricsService`（run/tool/approval/snapshot/engine-switch 七组指标，标签 `engine-mode`/`tool-name`/`approval-status`/`snapshot-status`）+ `AgentMetricsAspect`（门面/工具/审批/快照四处埋点，关闭态零开销短路）+ `AgentTraceTags`（MDC + Micrometer Tracer 动态标签）+ `AgentMetricsConfiguration`（公共标签/直方图/噪声过滤）；`/actuator/prometheus` 导出 + Grafana 预置看板 + Prometheus 告警规则 + 告警联动 P25 工单（`AGENT_*` 规则工单自动附 metrics/dashboard 链接）；`rag.agent.metrics.*` 10 键 Nacos 热生效免重启；**1048 测试全绿**（1035 + 13），双引擎 E2E 各 11/11），详见 docs/observability/agent-metrics.md、docs/adr/ADR-19-dual-agent-engine.md §15、docs/nacos-container-guide.md §31。

> 2026-11-26 二十追加（P30，进行中）：**多租户顶层隔离 + 全链路脱敏 + 租户配额 + 全局审计总览**（25 表追加 `tenant_id`（Flyway **V17**）+ `rag_tenant` + `users.tenant_role`；Hibernate `@TenantId` 自动隔离 + `TenantGuard` 跨租户兜底；`SensitiveMasker` 覆盖日志/SSE/JSONL/CSV/工单；`TenantQuotaService` 5 类额度超限 429 并联动 P25 工单；`/api/tenant/*` 与 `/api/audit/{global,export}`；指标追加 `tenant` 标签与新 `rag_tenant_*`；**1138 单测全绿**（1088 基线 + 50 新增）；**门禁①–⑦全绿、双引擎 E2E 各 10/10、`e2e-demo` 10/10，已提交并推送**，证据见 `docs/multi-tenant-isolation.md` 第 13 节，交接存档 `docs/p30-handoff.md`）。

> 2026-11-27 二十一追加（P31）：**SLO 全链路阈值管控 + 慢查询异步隔离 + 热点 Key 缓存熔断 + 请求优先级队列 + 慢查询采样回放 + SLO 告警/大盘/指标完成**（`backend/gateway-service/src/main/java/com/rag/gateway/slo`：`SloProperties`/`SloRuleEvaluator`（引擎<租户<空间<模型 覆盖合并）、`SloGatewayFilter`（`@Order(HIGHEST_PRECEDENCE+20)`，QPS 预检 + 优先级 + 窗口记账 + 慢采样 + `X-Slo-*` 取证头）、`PriorityThreadPoolExecutor`+`SloThreadPoolManager`（normal/slow 双池动态扩容，线程名 `slo-normal-*`/`slo-slow-*`）、`HotKeyDetector`（Caffeine+Redis 窗口取 max）+`SloHotkeyBypassCache`、`SlowQueryRegistry`/`SlowQuerySampler`/`SloExecutionService`、`SloAdminService`+`SloController`（`/api/slo/overview|slow-query/list|slow-query/replay|hotkey/list|rules|pool`）、`SloAlertEvaluator`（SLO_* 五规则 → P25 工单）、`SloConfigRefresher`（新实例绑定后整拷，撤回不残留）；Flyway **V18** `rag_slow_query_sample`；指标 `rag_slo_breach_total{dim_type,dim_id,reason}`/`rag_slo_request_duration_seconds{tenant_id,kb_id,engine_mode,model_id,priority,slow_flag,hotkey_flag,outcome}`/`rag_slow_query_total`/`rag_hotkey_trigger_total`/`rag_slo_pool_active|queue`；`rag.slo.*` 全键 Nacos 热刷新；**1186 单测全绿**（1138 基线 + 48 新增），门禁①–⑦全过、双引擎 E2E 各 10/10、e2e-demo 9/10（天气外网超时），详见 `docs/adr/ADR-23-slo-and-slow-query-isolation.md`、`docs/slo-operations.md` 与 `docs/nacos-container-guide.md` §35。

> 2026-11-27 二十二追加（P32）：**生产部署编排完成** —— 三套 Compose（prod `rag-agent-prod-env` / gray / dev）+ 每服务 CPU/内存硬限制 + 中间件内网化、多阶段 Dockerfile、8 项启动自检与 `/actuator/health/{liveness,readiness,startup}` 分层探针、优雅停机（SSE `server_shutdown` close 帧 → 停 MQ → 停线程池 → 注销 Nacos → 30s 排空）、容器 JSON 日志（脱敏 + 100MB×10 轮转）、三套 Nacos 配置模板、`deploy/reset-env/backup/restore/import-nacos-config` 五个 PowerShell 脚本；**1206 单测全绿**（1186 基线 + 20 新增），门禁①–⑦全过、双引擎 E2E 各 10/10、e2e-demo 10/10，详见 `docs/adr/ADR-24-production-deployment.md` 与 `docs/production-deploy-guide.md`。

---

## 最终结论

- 测试数演进：**103 → 114（阶段 A）→ 127（阶段 B）**，每阶段构建全绿、独立对抗复核通过、**E2E 10/10 PASS**
- 后端运行中（PID 26532，18080 健康 UP），4 容器 healthy 与 kb-* 零冲突
- 阶段 C（MQ 持久化）：方案报告 docs/prod-p4c.md 已交付，**双前置：用户确认 + rabbitmq 镜像网络恢复**，未确认前不新增容器/依赖

## 阶段 A/B 落地摘要

| 阶段 | 落地内容 | 构建 | 对抗复核 |
|---|---|---|---|
| **A** 快速落地 | ① 独立错误码 2008/2009/2010（弃用 DOC_UPLOAD_FAILED）；② OutboxCompensationScheduler 自动补偿重扫（60s 周期、幂等补偿、指数退避、超限转 NEEDS_MANUAL 告警+bad case，实测 75s 内 FAILED 被补偿为 SUCCEEDED）；③ HanLP 内嵌词典打入 classpath（946ms 加载、无网络依赖），切换端到端实测（BM25 命中 docId=24），已切回默认 jieba | 114/114 | ✅ 全 PASS |
| **B** 认证增强 | ① BCrypt（spring-security-crypto 6.5.1，Flyway V4 password_hash，种子密码 rag123456，错密码/用户不存在同返 1007 防枚举）；② token 结构化（userId/deviceFingerprint/loginIp/issuedAt/ttl/pwdEpoch），换指纹 1008 拒绝、IP 漂移默认告警可切严格；③ 黑名单结论（Redis 服务端 token 天然即时失效，黑名单冗余；换 JWT 再引入）+ 滑动续期 + 新增 change-password（改密后旧 token 全失效） | 127/127 | ✅ 全矩阵 PASS |

## 阶段 C 方案要点（待确认）

- 动机：@Async 内存线程池重启丢 QUEUED/RUNNING 任务，多实例需持久化消息
- 容器：`rag-rabbitmq`（rabbitmq:3.13-management）、卷 rag-rabbitmq-data、复用 rag-agent-net；端口已实测 15672/25672 空闲（AMQP 15672→5672、Management 25672→15672）
- 依赖：spring-boot-starter-amqp（Spring AMQP 3.2.5 / amqp-client 5.25.0）
- 设计：approve 发布持久化消息，消费者以 approval_id 幂等键（非 QUEUED 直接 ack 跳过），状态与现有对齐，有限重试+DLX/DLQ 死信
- 切换/回滚：`rag.approval.executor=async|mq` 配置开关，保留现线程池代码
- 关键前置：本机无 rabbitmq 镜像缓存 + blob 下载网络受限 → 确认后仍需网络恢复先拉镜像
- 待用户拍板：①是否引入 MQ 容器 ②端口 15672/25672 ③管理凭据 ragmq/ragmq2026 ④DLQ 人工重放本期是否需要

## 新增接口与错误码

- 新增接口：`POST /api/auth/change-password`
- 新增错误码：1006 PASSWORD_NOT_SET / 1007 AUTH_FAILED / 1008 TOKEN_DEVICE_MISMATCH；2008 DOC_SOFT_DELETE_FAILED / 2009 DOC_RESTORE_FAILED / 2010 DOC_PURGE_FAILED
- 变更：login password 必填（演示密码 rag123456）；token 可选绑定 X-Device-Fingerprint

## 如何验证（用户视角）

1. `cd backend; mvn clean package` → BUILD SUCCESS 127 测试全绿
2. `POST /api/auth/login {"userId":"alice","password":"rag123456"}` → token
3. `scripts\e2e-demo.ps1` → 10/10 PASS
4. 认证对抗：错密码 1007 / 换指纹 1008 / change-password 后旧 token 401
5. 补偿：手置 outbox FAILED → 60s 内自动补偿 SUCCEEDED
6. 完整断言见 docs/prod-p4a.md / prod-p4b.md / prod-p4c.md / acceptance-summary.md / g1-verification.md

## 恢复接续步骤（下次会话照做）

1. 读本文件恢复上下文（头部为最新总览，正文含 P1→P4-2 各阶段详细记录）。
2. 现场核对（**2026-10-20 Nacos 容器化后新基线；更早基线：隔离期 6 容器 + 本地 Nacos；2026-10-17 为 18080/18081/18082 + 5 容器**）：`git -C D:\C_Userfiles\desktop\DSH\agent status -sb` 应干净；分支 feature/distributed-agent；三服务端口 **18180(gateway)/18181(agent)/18182(rag)**（宿主 jar 进程）；**7 容器** healthy（mysql/redis/minio/milvus/rabbitmq/seata/**nacos**，全部入 rag-agent-net，零匿名卷，8 个命名卷）；Nacos = 容器 **rag-nacos**（宿主 18848 主 / 18849 控制台 / 19848 gRPC，容器内 8848/8080/9848，IP 动态分配（当前 172.20.0.2），admin nacos/nacos；`nacos.docker-mode` 开关默认 true）；未起 Nacos 时用 gateway local 单进程模式仍可跑 e2e。详见 docs/docker-isolation.md §12。
   - **P7 基线（2026-10-22）**：Milvus 持久化为命名卷 **rag-milvus-data**（非裸目录，删容器重建不丢向量），健康检查/重启策略/限额 2GiB·4CPU；`milvus.docker-mode`（默认 true=项目容器 127.0.0.1:19531，false=原本地 19530，可用 `MILVUS_EXTERNAL_URI` 覆盖）；地址优先级 MILVUS_URI > Nacos > yml > 模式默认；Nacos 改 `rag.milvus.uri` 热生效（`@RefreshScope` 重建客户端，日志 `[MilvusConfig] (re)build`）。详见 §13 与 docs/nacos-container-guide.md §11。
   - **P8 基线（2026-10-26）**：检索链路默认 `hybrid=true`（向量 20 + BM25 20 → `rrf` 融合 → 内容去重 → `bge-m3` 重排 topN=5），15 个 `rag.retrieval.*` 键由 Nacos 热刷新（`retrieval-settings` 为 `@RefreshScope`，日志锚点 `[RetrievalConfig] 配置热刷新生效（免重启）` 与 `[RetrievalPipeline] 融合内容去重 …`）；开关 `rag.retrieval.hybrid.enabled=false` 即回退 P7 纯向量；运维脚本 `scripts/rag-retrieval-mode.ps1`（status/hybrid-on/hybrid-off/rerank-on/rerank-off/publish/reset）；测试基线 **216**；gateway 单进程只订阅 `rag-gateway.yaml`。详见 §14 与 docs/nacos-container-guide.md §12。
   - **P9 基线（2026-10-30）**：摄入层双级去重（文档全文 sha256 命中存活文档直接返回既有 DTO，不写 MinIO/不建行/不新增切片；切片级精确 hash 或 3-gram Jaccard≥0.98 折叠并重编号）；BM25 由进程内存改为**本地文件快照** `data/bm25/bm25-index.tsv`（`#BM25PERSIST`，version=内容 sha256 前 12 位，临时文件+ATOMIC_MOVE），启动 `@PostConstruct` 恢复（实测 143 片 17ms），并可 `POST /internal/bm25/rebuild` 从 Milvus 全量反查兜底；去重登记册 `data/ingest/doc-hashes.tsv`（`#INGESTDEDUP`，按 owner+存活校验，软删后自动摘除）；四个开关 `rag.ingest.dedup.enabled`/`force`/`chunk-similarity-threshold`、`rag.bm25.persist.enabled` 全部 Nacos 热生效（实时读 Environment，无懒刷新）；测试基线 **252**；`data/` 已 gitignore。详见 docs/docker-isolation.md §15、docs/nacos-container-guide.md §13、docs/adr/ADR-02-bm25-persistence.md。
   - **P10 基线（2026-11-21）**：新增独立模块 **backend/ai-bridge**（Maven 模块，包根 `com.rag.bridge.langchain4j`，Spring AI **1.1.2** + LangChain4j **1.3.0**），分层：上层 LangChain4j（Agent/记忆/Prompt/RAG 链，只认 `dev.langchain4j.model.chat.ChatModel`/`StreamingChatModel`）← 桥接适配器 ← 底层 Spring AI（`OpenAiChatModel` + `OpenAiApi`，OpenAI 兼容端点）。开关 `ai.bridge.enabled`（默认 true，false 时桥接 Bean 全不加载），参数 13 键 `ai.bridge.*` 由 Nacos 热刷新（`@RefreshScope` 重建 `OpenAiChatModel`，日志锚点 `[SpringAiModel] (re)build` 与 `[Bridge] 检测到配置变更 keys=[...]`）；熔断 `ai.bridge.fallback.failure-threshold=3` + `cooldown-seconds=30`，开启时桥接异常自动降级回原生 Spring AI 生成（流式已产生分片则不重放）；运维端点 `GET /internal/bridge/status`、`POST /internal/bridge/demo`（需 `X-Internal-Token` + `X-Auth-Token`）；**测试基线 292**；Ollama 当前停止（用户决定），门禁不依赖真实模型。详见 docs/adr/ADR-03-ai-bridge-layering.md 与 docs/nacos-container-guide.md §14。
   - **P11 基线（2026-11-21）**：新增独立模块 **backend/agent-toolkit**（包根 `com.rag.agent.toolkit`，langchain4j 1.3.0 + spring-boot-starter-aop）；工具用原生 `@Tool`/`@P` 声明 + `@RagTool` 扩展（enabled/permission/rateLimitKey/rateLimitPerMinute/allowedUsers/redactFields），`ToolRegistry` 在 `SmartInitializingSingleton` 期扫描（scan-packages 默认 com.rag）、byName/bySignature 双索引、同名保留先注册，`toolMap()` 每次现算可见工具（总开关/单工具开关 Nacos 热生效）；调用链 `RegistryToolExecutor → DefaultToolExecutor → CGLIB 代理 → ToolInvocationAspect`（校验→权限→限流→埋点→`[ToolCall]` 结构化日志）；权限复用 doc_permission + documents.owner_id（`doc:read`），未知权限失败关闭；限流单机 60s 滑动窗口（Nacos 覆盖 > 注解 > 默认 60，per-user 默认 true）；异常统一 `ToolExecutionException`（INVALID_ARGUMENT/FORBIDDEN/RATE_LIMITED/TOOL_DISABLED/BUSINESS_ERROR/DOWNSTREAM_TIMEOUT）；Demo `ToolAgentDemo` + `/internal/tool-agent/{status,demo,invoke}`（`X-Internal-Token: rag-internal-2026` + 登录 `X-Auth-Token`）；**测试基线 334**；本模块 `@Bean` 必须命名为 `agentToolRegistry`（避免覆盖 rag-service 的 `toolRegistry`）。详见 docs/adr/ADR-04-agent-tool-registry.md 与 docs/nacos-container-guide.md §15。
   - **P12 基线（2026-11-21）**：工具限流由单机内存滑动窗口升级为 **Redis ZSET + Lua 滑动窗口**（key 结构 `agent:tool:ratelimit:{tool}:{user}`，60s 窗口，Lua 原子执行防超卖），`RateLimitRouter` 门面按「Nacos 开关 / Bean 缺失 / Redis 异常」三态自动降级单机（mode: redis|memory(disabled)|memory(no-redis)|memory(fallback)，降级 WARN `[RateLimit] Redis 分布式限流不可用…`，调用不中断）；工具调用审计落 MySQL 表 **agent_tool_audit**（Flyway V6，索引 user_id/tool_name/create_time），切面异步提交到已有 `approvalExecutor`（拒绝即丢并 WARN，落库失败仅 failed++，绝不阻断工具返回），入库前即脱敏（手机号 139****1111、token→***）并对 VO 二次脱敏；查询接口 `GET /internal/tool-audit/list`（普通用户强制本人 scope=SELF、ADMIN 全量 scope=ALL、分页 size 上限 100、非法时间 400）与 `GET /internal/tool-audit/status`（audit+rateLimit 聚合）；新增 5 键 `ai.agent.toolkit.rate-limit.distributed.enabled/key-prefix`、`ai.agent.toolkit.audit.enabled/query-enabled/max-page-size` 全部 Nacos 热生效；**测试基线 377**（334 + 43）。详见 docs/adr/ADR-05-agent-tool-audit-ratelimit.md 与 docs/nacos-container-guide.md §16。
   - **P13 基线（2026-11-21）**：会话持久化在 `backend/agent-toolkit` 的 `com.rag.agent.toolkit.session` 包（不新增模块）；表 `agent_session`（id BIGINT 自增，对齐 P12 审计 `session_id`；status ACTIVE/ARCHIVED/EXPIRED/DELETED；expire_at 滑动过期）与 `agent_session_message`（role/seq/content MEDIUMTEXT/compressed，`@Lob` 兼容 H2 与 MySQL）；消息体是 LangChain4j `ChatMessageSerializer` JSON（System/User/Ai/Tool 无损）；压缩触发=有效消息 > keep-recent+1 且字符和 > compress-threshold，折叠=标记 `compressed=1` + 插入 `role=SUMMARY` 且 `seq=min(seq)-1` 的系统消息，超时/异常降级为「不压缩 + 按 max-message-count 截断」，超时键 `compress-timeout-ms`（默认 8000）；开关 `ai.agent.toolkit.session.enabled` 关闭时接口 503、`SessionChatMemoryProvider` 退回 `MessageWindowChatMemory`；异步写入复用 `approvalExecutor`，失败只计 `writeFailures`；审计新增 `sessionId` 过滤，`ToolAgentDemo` 与 `RegistryToolExecutor` 把会话 ID 写入 MDC `toolSessionId`；**测试基线 427**（377 + 50）。详见 docs/adr/ADR-06-agent-session-persistence.md、docs/nacos-container-guide.md §17。
    - **P14 基线（2026-11-21）**：桥接 URL 兼容层 `OpenAiCompatibleUrlResolver.resolve(rawBaseUrl, compatEnabled)` → `ResolvedUrl(originalBaseUrl, baseUrl, completionsPath, embeddingsPath, compatApplied, v1Stripped, note)`，规则=去尾斜杠/补 scheme/末段版本段剥离/完整 completions 路径剥离，风格 A `.../v1` 与风格 B 根地址最终都得到单 `/v1/chat/completions`；开关 `ai.bridge.url-compat.enabled`（false 回旧拼接复现双 `/v1` 404）。模型健康探针 `GET /internal/bridge/health/model?timeoutMs=`（`X-Internal-Token` + `X-Auth-Token`），单线程 daemon executor + `Future.get(timeout)` clamp 100–60000ms，超时 cancel，返回 `ModelProbeResult{code,type,category,retryable,alertLevel,latencyMs,finalUrl,counters}`；开关 `ai.bridge.probe.enabled/timeout-ms/prompt/max-echo-chars`。统一异常码在 `backend/common-core` 的 `com.rag.common.error`（`AiErrorCodeEnum` 21 码、`AiErrorCodeException`、`AiErrorCodeMapper.classify`），工具审计 `error_type` 与枚举 `type` 同名可零改表聚合。**注意 Nacos 覆盖不了命令行参数**：以 `--ai.bridge.model.base-url=` 启动时改 baseUrl 需重启，热刷新验证用 `probe.timeout-ms`/`url-compat.enabled`。测试基线 **454**（427 + 27）。详见 docs/adr/ADR-07-bridge-url-fix-and-error-code.md 与 docs/nacos-container-guide.md §18。
- **P15 基线（2026-11-21）**：新增标准流式链路 `GET /internal/agent/stream/chat`（gateway `com.rag.gateway.stream`），协议在 `backend/ai-bridge/.../stream/`（`SseStreamEvent` 六事件、`SseStreamPacket` 统一 DTO、`SseAgentStreamAdapter`、`StreamThrottleHelper`、`CancelableStreamingChatModel`），会话/审计在 `agent-toolkit`（`SessionStreamWriter` 三段式、`StreamAuditStatus/StreamAuditEvent`、`ToolAuditService.publishStream`）；断连链路 `SseEmitter 回调 → SseDisconnectHandler → SseStreamHandle.cancel → 桥接模型 Disposable.dispose`，审计复用 `agent_tool_audit`（toolName=agent-stream，errorType=STREAM_*，不新增列）；开关 `ai.agent.stream.enabled`（运行期判定，false → 单条 error 6501 并提示回退 `/api/chat/stream`）与 5 个节流/超时键由 Nacos 热刷新；**旧 `/api/chat/stream` 完全未改**；测试基线 **494**（454 + 40）。详见 docs/adr/ADR-08-sse-stream-standard.md 与 docs/nacos-container-guide.md §19。
    - **P16 基线（2026-11-22）**：新旧流共存：旧 `GET /api/chat/stream`（step/delta/done）代码零改动，`ai.agent.stream.legacy-route.enabled=false` 时由 `StreamLegacyRouteFilter`（精确路径、order=MIN+20）直接 503 + `code=6501` + `data.fallback=/internal/agent/stream/chat`；新流 `GET /internal/agent/stream/chat` 走 P15 协议。前端 SDK `frontend/src/utils/agentStreamClient.ts`（纯可擦除 TS，`node --test` 直跑）解析 6 事件、`SequenceValidator` 校验 seq 跳号/重复/倒退（告警不中断）、`X-Trace-Id` 透传、空闲超时 6101、断线仅重连一次、错误码原样透传。调试面板 `com.rag.gateway.stream.StreamDebugRecorder`（最多 200 trace / 500 事件每 trace，装饰 `SseStreamSink`、异常全吞）暴露 `/internal/stream-debug/{status,list,detail,clear}`，`debug.enabled=false` 时全部 403；页面 `frontend/debug/stream-debug.html`。6 键 Nacos 热生效（legacy-route.enabled/fallback-message、debug.enabled/max-entries/list-limit、stress.max-concurrency），启动锚点 `[StreamRouteMode] legacyRoute=... debug=...`。压测 `scripts/stream-stress-test.ps1`（并发/断连/热切换，新流会话必须用 `POST /internal/session`，热切换须轮询 `/status` 最长 12s）。**附带修复**：`spring.cloud.sentinel.filter.enabled: false` 消除 P5-B `SentinelGatewayFilter` 与 `SentinelWebInterceptor` 对旧 SSE 的双重计数（否则 count=1 规则 100% 429）。**测试基线 513**（494 + 19）；前端 13 用例。详见 docs/adr/ADR-09-stream-legacy-compat.md 与 docs/nacos-container-guide.md §20。
    - **P17 基线（2026-11-22）**：新增独立模块 **backend/rag-kb**（包根 `com.rag.kb`；包名不能用 `import` 关键字，故流水线包为 `com.rag.kb.pipeline`），依赖 rag-service 的 `DocParser/TextChunker/IngestDedupService/EmbeddingClient/MilvusVectorStore/Bm25Index` 自行编排（**不调用 private 的 DocService.reindexFromMinio、不改检索链路**）。表 `kb_space`（kb_id PK / name / owner_id）与 `kb_import_task`（status/error_type/error_msg/retry_count/doc_id/chunk_total/chunk_done/trace_id，Flyway **V8** 落在 `backend/gateway-service/src/main/resources/db/migration`）。MQ：`rag.kb.import.exchange → rag.kb.import.queue`，重试 `rag.kb.import.retry.exchange/queue`（DLX 回主队列、退避用**消息级 TTL** `expiration`，改退避无需重建队列），死信 `rag.kb.import.dlx/dlq`（无消费者、消息保留、人工重推时 retryCount 归零）。gateway 全局 `exclude RabbitAutoConfiguration`，故 `KbImportMqConfiguration` 必须自建 `EnableRabbit` + `RabbitAdmin`；转换器加 `setTrustedPackages`。异常分类 `ImportExceptionClassifier` **全 cause 链扫描**（任一层 `ImportNonRetryableException` / `BizException(DOC_PARSE_FAILED|BAD_REQUEST|FILE_*)` / `IllegalArgumentException` → 不可重试），退避 `retryBackoffMs << (attempt-1)` 封顶 `maxBackoffMs`。权限：`KbSpaceGuard` + `RequireKbOwner`（参数名定位，rag-kb 单独开 `-parameters`），越权抛 `KbAccessDeniedException`，`KbImportExceptionHandler` 必须 `Order(HIGHEST_PRECEDENCE)` 才不被 `GlobalExceptionHandler` 抢走（403/1003）。审计复用 `agent_tool_audit`（tool_name=`kb-import`，errorType 为 `ImportAuditStatus` 事件名）。12 键 `ai.kb.import.*`（enabled / mq-enabled / listener-auto-startup / allowed-extensions / max-file-size-bytes / max-batch-count / max-concurrent-tasks / max-retry / retry-backoff-ms / max-backoff-ms / dead-letter-enabled / max-page-size）Nacos 热生效，其中 mq-enabled 与 listener-auto-startup 因 `ConditionalOnProperty` 需重启。**测试基线 565**（513 + 52）。详见 docs/adr/ADR-10-kb-async-import-pipeline.md、docs/nacos-container-guide.md §21。
    - **P18 基线（2026-11-22）**：`backend/rag-kb` 新增 `recycle`（KbDocRecycleService / KbDocSnapshotService / audit.RecycleAuditPublisher / aspect.RequireKbDocOwner+KbDocPermissionAspect / dto）、`index.DualIndexCleaner`（Milvus+BM25 成对清理，`CleanResult(vectorOk,bm25Ok,error)`）、`schedule.KbRecycleCleanJob`（`@Scheduled(fixedDelayString="${ai.kb.recycle.clean-fixed-delay-ms:60000}")` + `LockService.callWithLock("rag:lock:kb:recycle:clean")`）、`config.RecycleProperties/RecycleEnvironmentPostProcessor`（order=MIN+30）、`entity.KbDocSnapshotEntity`+`repository.KbDocSnapshotRepository`；gateway `com.rag.gateway.kb.KbDocRecycleController`（`/api/kb/recycle/**`、`/api/kb/docs/{docId}/snapshots`、`/overwrite`）。V9 迁移 `backend/gateway-service/src/main/resources/db/migration/V9__kb_doc_snapshot_recycle.sql`：`documents` ADD `kb_id`/`clean_state DEFAULT 'CLEAN'`/`clean_error`/`current_version DEFAULT 1` + `idx_documents_kb`，建 `kb_doc_snapshot`。**软删语义延续 P3：软删即清 Milvus+BM25**（检索自然不命中，故「软删仅标记」口径以更强语义满足），成对判定与 `CLEAN_FAILED` 落在硬删/清理链路。`KbDocPermissionAspect` 只走 `@Bean` 装配（防双代理）。硬删顺序：`DualIndexCleaner` → `KbDocSnapshotService.purgeAll` → `DocService.purge(docId, null)` → 审计 `PURGED`；TTL 调度每轮 `purgeExpiredBatch()+retryCleanBatch()`。9 键 `ai.kb.recycle.*`（enabled / snapshot-enabled / ttl-seconds / clean-enabled / clean-fixed-delay-ms / clean-initial-delay-ms / max-batch / max-snapshots / lock-ttl-seconds），其中 `clean-initial-delay-ms` 仅启动生效。**测试基线 610**（565 + 45）。详见 docs/adr/ADR-11-kb-recycle-snapshot.md、docs/nacos-container-guide.md §22。
    - **P19 基线（2026-11-22）**：`backend/rag-kb` 新增 `space` 包（`rbac.{KbRole,KbRbacService}`、`KbSpaceService`、`KbQuotaService`、`metric.{KbSpaceUsage,KbSpaceMetricCollector}`、`aspect.{RequireKbRole,KbRbacAspect}`、`audit.{SpaceAuditEvent,SpaceAuditPublisher}`）、`config.{KbSpaceProperties,KbSpaceEnvironmentPostProcessor(order=MIN+32),KbSpaceConfiguration}`、`entity.{KbSpaceMemberEntity,KbSpaceQuotaEntity}`、`repository.{KbSpaceMemberRepository,KbSpaceQuotaRepository}`；gateway `com.rag.gateway.kb.KbSpaceMemberController`（`/api/kb/spaces/**`）。V10 迁移 `backend/gateway-service/src/main/resources/db/migration/V10__kb_space_member_rbac.sql`：`kb_space` ADD `status VARCHAR(16) DEFAULT 'ACTIVE'`/`description`/`updated_at`/`deleted_at`/`deleted_by` + `idx_kb_space_status`，建 `kb_space_member`（`uk_kb_member(kb_id,user_id)`）与 `kb_space_quota`（三列 0=不限），并把存量 `owner_id` INSERT 为 OWNER 成员（`KbSpaceConfiguration#kbSpaceOwnerMigrationRunner` 再幂等补一次）。鉴权链：`@RequireKbRole(required=KbRole, write, kbId/docId/taskId/userId)` → `KbRbacAspect`（docId/taskId 反查 kbId；同时带旧注解时短路）→ `KbRbacService.require()`（DELETED 拒 → DISABLED 或 `disabled-spaces` 写拒/读按开关 → 成员表角色 → owner 行懒迁移 → 平台 ADMIN 旁路）。角色映射：读=READER、写文档=EDITOR、回收站管理=ADMIN、空间管理=ADMIN、删空间=OWNER；授予 ADMIN 仅 OWNER。配额：三指标任一 `当前+增量 > 限额`（0=不限）→ 审计 `QUOTA_EXCEEDED` 并抛 `SPACE_QUOTA_EXCEEDED(2011)`，`allow-queue-when-exceeded=true` 仅告警放行；调用点为 `KbImportPipelineService.uploadBatch` 与 `KbDocRecycleService.restore`（均 setter 注入保持旧构造器）。12 键 `ai.kb.space.*` 全部 Nacos 热生效（enabled/rbac-enabled/quota-enabled/audit-enabled/default-max-documents/chunks/storage-bytes/allow-queue-when-exceeded/read-allowed-when-disabled/allow-platform-admin/disabled-spaces/max-page-size），**注意 Nacos 删键不回落默认值，复原必须显式下发默认值**。**测试基线 681**（610 + 71）。详见 docs/adr/ADR-12-kb-space-rbac-quota.md、docs/nacos-container-guide.md §23。
    - **P20 基线（2026-11-22）**：`backend/rag-kb` 新增 `retrieval/cache` 包（`RetrievalCacheDecorator`、`RetrievalCacheKeyGenerator`、`RetrievalCacheAspect`、`RetrievalCacheEntry/Codec`、`ChunkContentHydrator`、`store/{CacheStringStore,RedisStringStore,InMemoryCacheStringStore}`、`impl/{CaffeineLocalCache,RedisDistributedCache}`、`event/{RetrievalCacheInvalidEvent,CacheInvalidationPublisher}`、`consumer/CacheInvalidConsumer`、`preheat/RetrievalPreheatService`、`metric/RetrievalCacheMetrics`、`audit/CacheAuditPublisher`）与 `config/{RetrievalCacheProperties,RetrievalCacheEnvironmentPostProcessor(order=MIN+34),RetrievalCacheConfiguration}`；gateway `com.rag.gateway.kb.KbRetrievalCacheController`（`/api/kb/retrieval-cache/**`）。装饰器经 Spring AOP 切 `com.rag.rag.retrieve.HybridRetriever#retrieve`，**只在含 rag-kb 的进程生效**（gateway 单进程 OK；`rag.call-mode=remote` 时 rag-service 独立进程无缓存）。key 段：`prefix(默认 kb:retrieval:) + v1 + scope(单空间 kbId / 多空间 multi-sha8 / 空 none) + paramSig(RetrievalParams 15 字段 sha256-12) + queryHash(归一化 sha256-16) + visibleHash(可见集 sha256-12)`。**与口令偏差（已登记 ADR-13 §3）**：口令要求「不同角色共用同 key」，本项目权限过滤在检索过程中（Milvus filter + BM25 visible）完成，共用 key 会越权，故 key 绑定 visibleHash。缓存只存元数据 `(docId,chunkIndex,title,vector/bm25/rrfScore,source,rank)`，命中后 `ChunkContentHydrator` 先 `Bm25Index.chunkOf(docId,chunkIndex)` 再 `MilvusVectorStore.queryChunksByDocIds(docIds)` 水合正文，水合不全按未命中回源。失效事件交换 `rag.kb.cache.invalid.exchange`/队列 `.queue`/rk `cache.invalid`，`mq-enabled=false` 或 MQ 异常时同步本地失效；L1 倒排 `docIndex: Map<docId,Set<key>>`、L2 倒排 `{prefix}docidx:{docId}`（**全局按 docId，不分 scope**，否则空间级事件查不到多空间 key），空间级失效额外按 `findDocIdsByKbIdAndDeletedAtIsNull` 逐文档补清。预热状态存 Redis `{prefix}preheat:task:{taskId}`（TTL 1h，不建表），逐 query 调 HybridRetriever（经切面写缓存），线程复用 `approvalExecutor`。指标 `kb.retrieval.cache.{hits{layer},misses,skipped,invalidations,writes,preheat{result}}`。审计 `tool_name=kb-retrieval-cache`（INVALIDATE_SPACE/INVALIDATE_ALL/PREHEAT_SUBMIT/PREHEAT_FAILED，带 kbId + traceId）。18 键 `ai.kb.retrieval.cache.*` 除 `key-prefix`/`mq-enabled` 外全部热生效；**默认 `cache-reranked=true`**（初版 yml 误写 false，导致 P8 默认 rerank=true 时装饰器一律跳过、缓存形同关闭，已修正）。**测试基线 728**（681 + 47）。详见 docs/adr/ADR-13-kb-retrieval-cache.md、docs/nacos-container-guide.md §24。
    - **P21 基线（2026-11-23）**：`backend/rag-service` 新增 `retrieve/strategy` 包（`RetrievalFusionStrategy` SPI、`VectorChunk`/`Bm25Chunk`/`FusedChunk`/`FusionParam`/`FusionOutcome`、`RrfFusionStrategy`(name=rrf)、`LinearWeightFusionStrategy`(name=linear-weight)、`RawScoreFusionStrategy`(name=raw)、`FusionOrder`、`FusionSignatureProvider`、`RetrievalFusionStrategyFactory`、`RetrievalFusionSettings`、`FusionMetrics`、`FusionAuditSink`、`RetrievalFusionChangeListener`、`config/{RetrievalFusionProperties,RetrievalFusionEnvironmentPostProcessor(order=MIN+36),RetrievalFusionConfiguration}`、`EnableFusionStrategy`）；rag-kb `retrieval/cache/audit/FusionStrategyAuditPublisher`（tool_name=`kb-fusion-strategy`）；gateway `com.rag.gateway.kb.KbFusionStrategyController`（`/api/kb/fusion-strategy/{list,current,switch}`）。融合入口 `HybridRetriever#setFusionFactory(@Autowired(required=false)) + fusionFactory.fuse(pool,vectorIds,bm25Ids,p,baseline)`，**主流程、可见过滤顺序、5 参/7 参构造器签名均未改**，工厂缺失时走 P8 原逻辑。策略公式：rrf=Σ1/(k+rank)；linear-weight=单路召回集内 min-max 归一（缺席一路贡献 0）后 `vw*v+bw*b`，`normalize=false` 直接用原始分；raw=`vw*vw_raw+bw*bm25_raw` 不归一不 RRF。参数键（Nacos 热生效）：`rag.retrieval.fusion.{name,strategy.name(门禁写法),strategy(兼容),rrf-k,vector-weight,bm25-weight,normalize,enabled-strategies,enabled,metrics-enabled}`，兼容旧 `rag.retrieval.rrf-k/fusion.alpha/fusion.beta`；**YAML 只能写 `fusion.name`，`fusion.strategy.name` 仅 Nacos 下发**（`fusion.strategy` 已是标量，同键嵌套会绑定冲突）。`FusionParam.signature()`=sha256-12(f1|name|k|vw|bw|normalize|enabled)，缓存 key 变为 `{prefix}v1:{scope}:{paramSig}:{strategySig}:{queryHash}:{visibleHash}`（无 provider → `base`），切策略/改权重自动 miss、切回可命中。降级：非法策略名/灰度禁用/策略抛 Throwable → WARN + 基线 RRF + `degraded=true`（指标 tag 记 `used(降级:xxx)`）。指标 `kb.retrieval.fusion.{strategy.used(strategy,degraded), cost, score.vector, score.bm25}`，快照经 `GET /api/kb/fusion-strategy/current` 的 `metrics` 字段读（项目未暴露 /actuator/metrics）。**测试基线 772**（728 + 44）。详见 docs/adr/ADR-14-retrieval-fusion-strategy.md、docs/nacos-container-guide.md §25。
    - **P22 基线（2026-11-23）**：backend/rag-service 新增 retrieve/experiment 包（ExperimentSpec/ExperimentGroup/ExperimentRoute/ExperimentContext/ExperimentSignatureProvider/ExperimentOverrides/RetrievalExperimentProperties/ExperimentValidator/ExperimentMetrics/ExperimentAuditSink/RetrievalExperimentRouter/ExperimentAspect/config.{ExperimentConfiguration,ExperimentEnvironmentPostProcessor(order=MIN+38)}），rag-kb 新增 retrieval/cache/audit/ExperimentAuditPublisher，gateway 新增 com.rag.gateway.kb.KbExperimentController。路由只在可见集恰好属于单一 kbId 时生效（多空间/空集一律基线）；分桶维度 bucket-by=query|user|kbId，bucketValue 对 (kbId,value,expId) 稳定，改 trafficPercent 即时生效不重排；experimentSig=sha256(expId|version|group.signature) 前 12 位，缓存 key 有实验 9 段、无实验 8 段；指标 kb.retrieval.experiment.{group,cost,hit,miss} 标签 expId+version（基线记 baseline/baseline），快照从 GET /api/kb/experiment/list 的 metrics 字段读；审计事件 EXPERIMENT_CREATED/UPDATED/STOPPED/STOPPED_ALL/OVERRIDES_RESET。管理接口 update/stop/stop-all 只改进程内 ExperimentOverrides（重启失效，Nacos 为持久真源），reset-overrides 可恢复；框架开关键 rag.retrieval.experiment.enabled（默认 false，运行期判定，无需重启）。**测试基线 807**（772 + 35）。详见 docs/adr/ADR-15-retrieval-ab-experiment.md、docs/nacos-container-guide.md §26。
    - **P23 基线（2026-11-23）**：`backend/rag-kb` 新增 `com.rag.kb.evaluation`（`sample/{RetrievalSampleSampler,RetrievalSampleAspect,SampleQueueDispatcher,SamplePersister,SampleDeduper,SamplePayloadBuilder,RetrievalSamplePayload}`、`service/RetrievalEvaluationService`、`audit/{EvaluationAuditSink,EvaluationAuditPublisher}`）与 `metric/EvaluationMetrics`、`config/{EvaluationProperties,EvaluationEnvironmentPostProcessor(order=MIN+40),EvaluationConfiguration}`、四实体 + 四仓库、`retrieval/cache/CacheAccessSignal`；gateway `com.rag.gateway.kb.KbEvaluationController`（`/api/kb/evaluation/**`）；迁移 **V11__retrieval_evaluation.sql**（`rag_retrieval_sample`/`rag_evaluation_task`/`rag_annotation_ticket`/`rag_annotation_score`，口令写 V8 实为 V11）。采样只在「可见集恰好一个非空 kbId」时生效，多空间/空可见集跳过（agent 全库问答不产生样本）；采样切面 order=`LOWEST_PRECEDENCE-10` 必须在缓存切面（`LOWEST_PRECEDENCE`）外层，否则缓存命中采不到、报表命中率恒 0；缓存命中状态经 ThreadLocal `CacheAccessSignal`（HIT_L1/HIT_L2/MISS/BYPASS）写入 `cache_status`。队列容量用 `IntSupplier` 实时读 `queue-size` 做软上限（构造函数固定容量不热生效），超限 `dropped++` + WARN 不影响检索。打分维度 1–5、`(sample_id,annotator)` 唯一 upsert、派单 `(sample_id,assignee)` 唯一幂等，受派人需空间 EDITOR+；报表按 `expId|version` 分组；导出 CSV 含签名/traceId/分片正文（单分片正文截断 2000、query 1000）。越权在控制器级 `@ExceptionHandler(KbAccessDeniedException)` 统一回 HTTP 200 + code=1003（否则被 `KbImportExceptionHandler` 翻成 403）。**测试基线 867**（807 + 60）。详见 docs/adr/ADR-16-retrieval-evaluation.md、docs/nacos-container-guide.md `27。
     - **P24 基线（2026-11-23）**：`backend/rag-kb` 新增 `com.rag.kb.feedback` 包（`FeedbackTypeEnum`(THUMB_UP/IRRELEVANT/HALLUCINATION/INCOMPLETE/DOC_ERROR，`negative()` 仅后四类为 true)、`FeedbackSubmitRequest`、`UserFeedback`、`UserFeedbackService`、`FeedbackQueueDispatcher`、`FeedbackReflowWriter`、`FeedbackDeduper`、`FeedbackMetrics`、`audit.{FeedbackAuditSink,FeedbackAuditPublisher}`、`config.{FeedbackProperties,FeedbackEnvironmentPostProcessor(order=HIGHEST_PRECEDENCE+42),FeedbackConfiguration}`）；gateway `com.rag.gateway.kb.KbUserFeedbackController`（`/api/kb/feedback/{submit,list,sample-backlog,status}`）；迁移 **V12__retrieval_feedback.sql** 给 `rag_retrieval_sample` 追加 `source`/`feedback_type`/`session_id`/`message_id`/`feedback_operator` 五列 + `idx_sample_source(source,created_at)` / `idx_sample_session(session_id)`，并把存量行回填 `source=AUTO_SAMPLE`（P23 报表/导出零回归）。同步路径只做「开关 → 参数 → RBAC READER → 会话归属 → 指标/审计 → 门槛判定 → 入队」，**不访问样本表**，故 DB 表锁期间提交仍 200；异步单线程消费做「日上限 → INSERT(带全部元数据) → 失败重试」，队列有界（`queue-size` clamp 1–100000），满则 `skipReason=queue-full` 并 `dropped++`。`skipReason` 取值：reflow-disabled / positive / role-below-editor / dedupe / queue-full。空 query 用占位键 `kbId + "|_blank_"` 允许首条回流。审计 `tool_name=kb-feedback`（FEEDBACK_SUBMITTED / FEEDBACK_REFLOED / FEEDBACK_RETRY_FAILED，后者 success=false 便于排查）；指标 `kb.retrieval.feedback.{submit,reflow,dedupe.drop,retry}`；错误码新增 `FEEDBACK_DISABLED` 与 `FEEDBACK_INVALID(2019)`。13 键 `rag.retrieval.feedback.*` 全部 Nacos 热生效（enabled/reflow-enabled/dedupe-window-seconds/daily-reflow-limit-per-kb/queue-size/max-retries/retry-backoff-ms/editor-reflow-only/max-remark-length/sample-top-chunks/audit-enabled/metrics-enabled/max-page-size）；**测试基线 913**（867 + 46）。详见 docs/adr/ADR-17-retrieval-feedback-loop.md、docs/nacos-container-guide.md §28。
    - **P26 基线（2026-11-24）**：分支 `feature/springai-alibaba-agent-main`（自 P25 `f8999a1` 同步）；默认 `rag.agent.engine-mode=spring-ai-alibaba`（Spring AI Alibaba `ReactAgent` 1.1.2.0 + Spring AI 1.1.2），`self-built` 保留原 `MainAgent` 状态机；门面 `AgentFacade` 每请求读 Environment 热切换，`steps[0]=ENGINE{engine,fallback,mode}`；工具仍以 `rag-service ToolRegistry` 为唯一事实源，`ToolAdapter` 双向转换且高危 `delete_doc` 不暴露给模型；HITL 由 `AgentApprovalAspect` 在引擎入口拦截 → `AgentContext + approvals + rag_agent_snapshot(PENDING_APPROVAL)`，审批通过后 `ApprovalExecutionService` 执行工具并回调 `SpringAiAgentResumeHook` 用快照续跑（CAS→RESUMED），拒绝置 REJECTED；流式 `ReactAgent.streamMessages` 增量去重后推原 SSE `delta/step/done`；指标 `rag_agent_engine_runs_total{agent_engine,result}` / `rag_agent_engine_latency{agent_engine}`，运行态 `GET /internal/agent/engine`（X-Internal-Token）；**测试基线 1034**（986 + 48）。软回滚=Nacos `engine-mode=self-built` 或 `spring-ai.enabled=false`。详见 docs/adr/ADR-19-dual-agent-engine.md、docs/nacos-container-guide.md §30、scripts/e2e-agent-engine.ps1。
    - **P25 基线（2026-11-24）**：`backend/rag-kb` 新增 `com.rag.kb.diagnose`（`metric/DiagnoseMetrics`、`rule/{RootCauseType,RuleFinding,GroupMetric,MetricSnapshot,DiagnosisContext,DiagnosisRule,MetricAggregator}`、`rule/impl/{RecallRules,FeedbackRules,PerformanceRules,StrategyRules,ToolCallRule}`、`audit/AlarmAuditPublisher`、`push/{AlarmChannel,LogAlarmChannel,WebhookAlarmChannel,AlarmPushService}`、`AlarmTicketService`、`DiagnosisEngine`、`DiagnosisScheduler`、`config/{DiagnoseProperties,AlarmPushProperties,DiagnoseEnvironmentPostProcessor(order=HIGHEST_PRECEDENCE+42),DiagnoseConfiguration}`）；实体 `com.rag.kb.entity.AlarmTicketEntity` + `repository.AlarmTicketRepository`（放在既有扫描包，免改 GatewayApplication）；gateway `com.rag.gateway.kb.KbDiagnoseController`（`/api/kb/diagnose/{status,tickets,tickets/{id},tickets/{id}/resolve,tickets/{id}/silence,tickets/{id}/suppress,tickets/export,run,root-causes}`）；迁移 **V13__rag_alarm_ticket.sql**（表 `rag_alarm_ticket` + 三索引）。数据流：`rag_retrieval_sample` + `rag_annotation_score` + `agent_tool_audit` → 窗口聚合（尾部 max-samples，按 kb 与 exp|version|strategySig 分组，min-samples 保护）→ 5 个规则实现 → `AlarmTicketService` 去噪/静默/上限 → 落库 + 推送 + 审计（`tool_name=kb-alarm`）。**与口令偏差**：去噪键细化为「空间+根因+规则」（同规则仍严格 dedupe-seconds 一条，避免不同规则被吞），已登记 ADR-18 §6；规则名与根因非一一对应（EXCESSIVE_RECALL/HIGH_SCORE_INVALID/TOOL_CALL_ERROR → UNKNOWN），靠 `trigger_rule` 区分。权限：读 READER、写/导出 ADMIN、全局 `__global__` 仅平台管理员，越权统一 200+code=1003；导出曾误用 READER，已修并加单测。错误码新增 `ALARM_TICKET_NOT_FOUND(2021)`/`ALARM_TICKET_STATE_INVALID(2022)`/`DIAGNOSE_DISABLED(2023)`。**测试基线 986**（913 + 73）。详见 docs/adr/ADR-18-diagnose-alarm-engine.md、docs/nacos-container-guide.md §29。
    - **P29 基线（2026-11-26）**：`backend/rag-kb` 新增 `com.rag.kb.mining`（`RetrievalSampleCleaner`、`HardCaseMiner`、`DatasetExporter`、`ReindexTrigger`、`MiningService`、`MiningProperties`、`MiningMetrics`、`MiningAuditSink/MiningAuditPublisher`、`MiningConfiguration`、`SampleJson`）与 `config/MiningEnvironmentPostProcessor(order=HIGHEST_PRECEDENCE+44)`；实体/仓库 `com.rag.kb.entity.ReindexTaskEntity` + `com.rag.kb.repository.ReindexTaskRepository`（必须放既有扫描包，放 mining 包会 `No qualifying bean`）；gateway `com.rag.gateway.kb.KbMiningController`（`/api/kb/mining/{report,run,export,reindex/trigger,reindex/tasks,reindex/{id}/cancel,status}`）；迁移 **V16__hardcase_mining.sql**（样本表加 `mining_label/mining_level/export_batch_id` + 两索引，建 `rag_reindex_task`）。四类难例 `ZERO_RECALL/LOW_SCORE/HALLUCINATION/AB_DIVERGENCE` 可叠加，等级 `CRITICAL/HIGH/MEDIUM`；SFT JSONL 携带 `strategySig/experimentSig/expId/version/traceId` 与正负例；重索引按 `kbId+窗口指纹` 幂等、终态冷却 24h、可撤销，逐篇 `DocService.reindexDocument`（先删旧 Milvus/BM25 切片再重建）。22 键 `rag.mining.*` Nacos 热生效。**测试基线 1088**（1073 + 15）。详见 docs/adr/ADR-21-hardcase-mining-data-loop.md、docs/nacos-container-guide.md §33。
    - **P30 基线（2026-11-26，已完成）**：`backend/common-core` 新增 `com.rag.common.tenant`（`TenantContext`/`TenantIdentifierResolver`/`TenantHibernateConfiguration`/`TenantProperties`/`TenantGuard`/`TenantHeaders`+`TenantHeaderFilter`/`SensitiveMasker`/`MaskingMessageConverter`/`TenantQuotaHook`），`backend/gateway-service` 新增 `com.rag.gateway.tenant`（`TenantInterceptor`/`TenantWebConfig`/`Sensitive`+`SensitiveDesensitizeAspect`/`MaskingSseSink`/`TenantMetrics`/`TenantQuotaService`/`TenantAdminService`/`TenantController`/`GlobalAuditController`/`TenantConfigRefresher`）；25 个实体加 Hibernate `@TenantId`（自动 SELECT 过滤 + INSERT 填充），Flyway **V17** 为 25 表加 `tenant_id`+索引、新建 `rag_tenant`、`users.tenant_role`；登录 token 带 `tenantId`（老 token 回退默认租户），`/internal/**` 走 `X-Tenant-Id` 透传；脱敏 5 类规则 + `%maskedMsg` 日志 + SSE `mapTexts` + 导出/工单；配额 5 类（文档/分片/会话/导出/模型日额度）超限 `1010`→HTTP 429 + P25 工单；`/api/tenant/{list,save,quota,overview}`、`/api/audit/{global,export}`；指标 `rag_tenant_quota_usage`/`rag_tenant_cross_tenant_block`，P27/P28/P29 指标追加 `tenant` 标签；`rag.tenant.*` 11 键 Nacos 热刷新（开关关闭即回退空间权限）；**1138 单测全绿**（1088 + 50），门禁①–⑦全绿、双引擎 E2E 各 10/10，证据见 `docs/multi-tenant-isolation.md` 第 13 节。
3. 执行 Agent `o_000EMjKVCtT` 可唤醒复用（idle-resumable，P1–P4-2 均已闭环；如任务规模需要直接 send_message 唤醒，或 peek_task_progress 查进度）。
4. 待命口令：P5 收尾项（Seata db 存储+集群 + mTLS、Sentinel 容器化）；Nacos 容器化已于 2026-10-20 闭环；main 分支新任务仅限 bug 修复/文档微调。
5. 用户新指令正常处理；遇需用户决策的分叉先报告。

## 执行架构存档

- 组织型 Agent：`o_000EMjKVCtT`（可唤醒待命；三轮任务均已闭环：完整开发 → 生产化 P1-P3 → 观察建议 A/B，阶段 C 待确认）
- 历史诚实披露：多轮工具桥接环境级挂起均已按止损协议闭环，无工作丢失；Ollama 曾意外退出已重启（建议守护）

## P5 ModelGateway 网关通用化（2026-10-16，main 分支）

- 里程碑：LLM/Embedding 网关 OpenAI 兼容通用化——配置驱动（gateway-type/base-url/api-key/连接与读超时分离）、api-key 环境变量注入（${RAG_LLM_API_KEY:}）、统一异常映射（LLM→5004、Embedding→5003，编号维持现库）、OllamaEmbeddingClient 重命名为 OpenAiCompatEmbeddingClient、条件装配扩展点、上层业务零侵入（Grep 实证无 localhost 硬编码）。
- 门禁：143 测试全绿（135+8 新增网关单测）；默认 Ollama qwen3-4b:latest e2e 10/10；切 qwen3-8b:latest 全链路 10/10；切回回归 10/10；nonexistent-model 404 运行时实测→统一 LLM_UNAVAILABLE；独立复核全 PASS。后端 PID 23444（18080）。
- Git（首次入库）：git init -b main；.gitignore 排除 target/logs/.env/chroma_db/*.log/*.class 等（compose 凭据走 ${VAR} 引用，无硬编码入库）；commit 8b860c9f5979399811acc00e1b18e5fd9bd01db0（feat: ModelGateway LLM/Embedding网关通用化改造，兼容OpenAI协议，上层业务零侵入）；remote origin=https://gitee.com/ayeep/enterprise-knowledge-agent.git（push 结果见下方）。
- 后续：第三方（DeepSeek/通义）实测需用户 api-key（本地 Ollama 忽略 api-key，401 映射由 MockWebServer 单测覆盖）；HealthController ollama 探活为已知禁改项。

- Push 结果：**成功**。git push -u origin main → * [new branch] main -> main；远端 https://gitee.com/ayeep/enterprise-knowledge-agent.git 现 HEAD = 1b61d5bcc261ffdfba9334dc4df5ea41de944959（凭据已由 Windows 凭据管理器提供，无交互）。


## P4c MQ 容器落地（2026-10-16，main 分支）
- 部署：docker compose 增加 rag-rabbitmq（rabbitmq:3.13-management，运行版 3.13.7，digest sha256:e582c0bc...），端口 15672->5672 / 25672->15672，凭据 ragmq/ragmq2026，卷 rag-rabbitmq-data，网络 rag-agent-net；五容器全 healthy。
- 联调 a-f 全通过：mq 连接建立；HTTP 线程投递/消费者线程执行删除；持久化（杀 JVM 后消息在 broker，重启消费者捞起 approvalId=26 SUCCEEDED）；幂等（重复 approval_id 被「非 QUEUED」跳过不重复删）；DLQ 留痕日志完整；切回 async e2e 10/10。
- 回滚：切回 async 即恢复，git diff 仅 compose + 联调脚本，零 Java/Flyway 变更；async 模式零 MQ 连接。
- 后端最终以 async 默认运行（PID 见进程列表，18080）。遗留：凭据轮换建议、生产多实例改 quorum queue。

## P4c DLQ 接线补齐（2026-10-16，V1 复核整改）
- 问题：stateless 重试耗尽默认静默丢弃(dropped on recovery)不进 DLQ；监听容器未显式 defaultRequeueRejected=false；DLQ 监听器复用 Jackson 转换器遇毒消息二次失败被丢。
- 修复：主队列保留 x-dead-letter-*；主容器 defaultRequeueRejected=false + RejectAndDontRequeueRecoverer；新增 dlqListenerContainerFactory(SimpleMessageConverter/无重试)。
- 语义：业务异常(工具失败/上下文丢失)=DB 终态 ack 不进 DLQ(approvalId=34 实测)；基础设施/毒消息=重试耗尽进 DLQ 留痕(POISON4 实测带 x-death 头)。
- 验证：144 测试全绿；mq e2e 10/10；async 零 amqp、e2e 10/10(一次 RAG 问答 LLM 偶发抖动重跑通过)。后端 async 默认运行。

## 分布式 P1 多模块拆分（feature/distributed-agent，2026-10-16）
- 单体 backend 拆为 common-core/rag-service/agent-service/gateway-service 四 Maven 模块；同包名物理迁移、业务逻辑零变更、无 Nacos/Seata/Sentinel/RPC。
- 依赖 DAG：common-core ← rag-service ← agent-service ← gateway-service。
- 测试 144 全量迁移零删减（common 14 + rag 64 + agent 41 + gateway 25）；mvn clean package BUILD SUCCESS。
- 冒烟：gateway 18080 health 五项 UP；agent 18081/rag 18082 独立 health UP（自检后关闭）；e2e 10/10；async 默认零 MQ；5 容器 healthy。
- 仅 gateway 跑 Flyway，agent/rag spring.flyway.enabled=false；DB schema 零变更。
- 文档：distributed-p1.md 新建；design-contract 升 v0.2。

## 分布式 P2 Nacos + split-package + ADR-01（feature/distributed-agent，2026-10-16）
- 版本矩阵：SCA 2025.0.0.0 / Spring Cloud 2025.0.3 / Boot 3.5.3 / Nacos client 3.0.3（sca.aliyun.com 核实）。
- split-package：common->com.rag.common.* / rag->com.rag.rag.* / agent 保持 com.rag.agent.* / gateway->com.rag.gateway.*；独立 Grep 复核无残留。
- Nacos 本地兜底 standalone：SDK 18848 / 控制台 18849（gRPC 19848）；容器路径待网络恢复。
- 注册 rag-gateway:18080；config.import=optional:nacos:；fail-fast=false + import-check=false。
- 门禁：144 全绿；e2e 10/10；Nacos 宕机降级本地启动 health UP（实测）；MQ async 零 amqp。
- ADR-01：选 OpenFeign（docs/adr/）。
- 文档：distributed-p2.md 新建；contract v0.3。

## 分布式 P4-1 OpenFeign 全链路补完（feature/distributed-agent，2026-10-17）
- 三进程独立 UP：gateway 18080(PID 16236, --agent.call-mode=openfeign --rag.call-mode=openfeign) / agent 18081(PID 7488, --rag.call-mode=openfeign) / rag 18082(PID 30896)；Nacos 18848。
- 全链路 Feign 远程化（条件装配 Port，业务零变更）：gateway→agent chat+approval、agent→rag retrieve、gateway→rag doc(upload/list/soft-delete/recycle/restore/purge)。
- 内部鉴权 X-Internal-Token: rag-internal-2026（/internal/** 校验，Feign 出站拦截器自动注入）；Feign 重试 NEVER_RETRY。
- 门禁：mvn clean package BUILD SUCCESS；153 测试全绿（common19/rag64/agent43/gateway27）；e2e-demo.ps1 打 gateway 18080 = 10/10。
- 跨进程证据：agent 日志 [InternalAgent]/[RemoteRetrievePort] 与 rag 日志 [InternalRag]/internal/retrieve 同查询同毫秒对得上（三跳 gateway→agent→rag）。
- 修复坑：补 spring-cloud-starter-loadbalancer；allow-bean-definition-overriding=true；Feign 拦截器改 @Component implements RequestInterceptor（避 @Bean 工厂方法冲突）；内联 InMemoryMultipartFile 替 MockMultipartFile。
- 文档：distributed-p4-openfeign.md 补全；design-contract v0.5。
- 下一步 P5：SSE 流式远程化、agent 对外端口、mTLS、Seata 阶段二。


## P4-2 Seata 分布式事务接入（2026-10-17）
- 版本矩阵：client org.apache.seata:seata-spring-boot-starter:2.5.0（2.x 才支持 Jakarta；SCA BOM 不托管）+ server seataio/seata-server:2.0.0（Docker via 1panel，tag 2.5.0 不存在）。
- 部署：容器 rag-seata，宿主 18091(RPC)/17091(console)，store=file，vgroup=rag-tx-group=default；客户端 seata.service.grouplist.default=127.0.0.1:18091。Nacos 注册不可行（内置 nacos-client1.4.2 vs Nacos3.x 501）。
- undo_log：gateway Flyway V5__seata_undo_log.sql（feature 专属，main 零变更）；先起 gateway 再起 rag/agent。
- 场景：TM=agent SeataDemoService(@GlobalTransactional)；RM1=approvals 本地写，RM2=Feign→rag /internal/seata/mark-deleted 单表 UPDATE documents.deleted_at。XID 出站 TX_XID 头 + 入站 SeataXidFilter RootContext.bind。
- 三组实测：成功 doc94 deleted_at 落库(PhaseTwo_Committed)；回滚 doc94 failAfter=true → 两端 PhaseTwo_Rollbacked，deleted_at 回 NULL，undo_log 清空；降级=seata.enabled=false 走 outbox。
- 踩坑：完整 softDelete 因 outbox 二次写触发 dirty undo log，故演示用单表 UPDATE。
- 门禁：mvn clean package BUILD SUCCESS，153 测试全绿（common19/rag64/agent43/gateway27）；e2e-demo.ps1 openfeign 模式 10/10。
- 运行态：gateway18080=12428 / rag18082=12376 / agent18081=38648 / Nacos18848=7004 / rag-seata Up。
- 下一步 P5：SSE 流式、Sentinel 流控、Seata db 存储集群 + mTLS、容器 Nacos/Seata 切回。

## P5-A SSE 流式远程化（2026-10-17）
- 开关 sse.mode=local(默认)|remote；gateway 唯一维持 SSE 长连接，agent 新增内部 POST /internal/chat/stream（X-Internal-Token 强制，不对外开 SSE）。
- 通道：gateway WebClient Streaming（spring-boot-starter-webflux，仅 WebClient 不切 WebFlux 运行时）逐事件透传 step/delta/done；不用 Feign（不适合长流）。
- 组件：common-core StreamEventType 枚举；agent InternalAgentController.chatStream；gateway SseProperties/SseSessionRegistry(ConcurrentHashMap 断连回收)/RemoteChatStreamClient/ChatController 分支；ChatService 抽 begin/finish 共用。
- 实测：remote curl -N 透传 step*/delta/done/[DONE]，跨进程 traceId c027 两端一致；无 token 401；连接 active1→0 无泄漏（+SseSessionRegistryTest 2 例）；local e2e 10/10。
- 构建：mvn clean package BUILD SUCCESS，155 测试全绿（common19/rag64/agent43/gateway29）。
- 局限：delta 仍同步跑后按20字回放，未接 LLM stream=true；断线续传/mTLS 待 P5-B。
- 运行态：gateway18080(local)/rag18082/agent18081。

## P5-B Sentinel 流控（2026-10-18）
- 依赖：spring-cloud-starter-alibaba-sentinel（SCA 2025.0.0.0 BOM 托管版本）+ sentinel-datasource-nacos。Boot3 下 SCA starter 未传可用 jakarta web 适配，故自实现 OncePerRequestFilter(SentinelGatewayFilter) 直接用 SphU。
- 两层：① gateway 入口 /api/** QPS 限流（超限回 code:4299 标准 JSON；SSE /api/chat/stream 超限下发 event:error 禁静默断）；② feign.sentinel.enabled，agent/rag Feign 容错降级。
- 规则：Nacos dataId rag-gateway-flow/degrade-rules.json(group SENTINEL_GROUP) + 类路径 sentinel-rules.json 种子兜底。
- 开关：sentinel.enabled 默认 true，@ConditionalOnProperty；false 时过滤器不装、e2e 10/10。
- 实测：入口连发6次 req1成功/req2-6=4299；SSE 超限 event:error；停 agent pending空/chat优雅降级；开关反 e2e 10/10。155 零回归。
- 注意：环境需先起 ollama(11434) 否则 embedding/LLM 不可用致 e2e 上传失败。

## P5-B 补完（2026-10-18）
- Nacos 规则真实持久化：SentinelGatewayFilter 构造真实 NacosDataSource(flow/degrade)；鉴权正解=HTTP 头 serverIdentity: local-dev-2026（v3 admin API，参数 groupName）。
- 实证：启动 notify-ok 加载；阈值 2→100 动态 6/6；重启仍 6/6（不丢失）。
- Feign：AgentFeignClient 挂 fallback=AgentFeignFallback（标准化降级报文，不抛5xx）。
- 新增 SentinelGatewayFilterTest 3 例；gateway 测试 29→32，全量 158 全绿；e2e 10/10。

## P5-B 熔断运行时取证（2026-10-18）
- openfeign 模式 + --feign.sentinel.enabled=true 下，Nacos 配 grade=1/count=0.2/minRequest=2/timeWindow=10 于 GET:http://rag-agent/internal/approval/pending。
- 熔断打开：sentinel-block.log 记 .../approval/pending,DegradeException；期间 6 次 pending 全回 code:0 data:[]（fallback）。
- 恢复：重启 agent 等 10s 半开，agent 日志收到真实 /internal/approval 调用，block log 无新 DegradeException。
- 无代码改动（仅 Nacos 规则值），复用现有 wiring；docs 补三态证据。

## P5-C SSE 逐token真流式（2026-10-18）
- ModelGateway.streamChat + OpenAiCompat stream:true SSE解析（data:帧/[DONE]/reasoning_content过滤）；MainAgent run(onToken)重载；agent /internal/chat/stream 与 gateway local 逐token产出delta。
- rag.llm.stream-enabled 默认true，false回退P5-A 20字回放。
- remote/local curl -N 实测逐token（变长token，时间戳分散非回放）；e2e 10/10；158测试全绿。

## P5-C 补完（2026-10-18）
- common-core OpenAiCompatModelGatewayTest +2（streamChat 逐 token 序列 + reasoning_content 过滤）；common 19→21，全量 160。
- 配置名 rag.llm.stream-enabled（沿用 rag.llm.* 块一致性）。
- 四组合矩阵实测：true×remote/local 逐 token（时间戳分散）；false×remote agent 日志 stream=false 走 20 字回放。


## Docker 隔离拆分（2026-10-20，feature/distributed-agent）

- 目标：彻底隔离姊妹项目（rag-dev-* / kb-* / rag-test）的网络、数据卷、宿主机端口；补齐全套容器编排；数据零丢失。
- 网络：6 容器（mysql/redis/minio/milvus/rabbitmq/seata）全部只挂 rag-agent-net（172.20.0.0/16，无子网重叠），rag-seata 脱离默认 bridge；无新增全局网络。
- 卷：全部命名卷、零匿名卷——rag-mysql-data / rag-redis-data / rag-minio-data / rag-minio-cache-data（新增，占位消除 /data 匿名卷）/ rag-milvus-data / rag-rabbitmq-data / rag-seata-data（新增，seata file sessionStore 持久化）。原匿名卷 dc6323ec…7639b8 已备份后删除。
- 端口：gateway 18080→**18180**（18080 被 rag-dev-backend 硬占，PID 37308）；agent 18081→**18181**；rag 18082→**18182**；基础设施 13306/16379/19000-19001/19531/19092/15672/25672/18091/17091 不变。配置与脚本同步：3 个 application.yml、SseProperties.java:31-32、3 个 pom、6 个 ps1、postman json、README/docs。
- 编排：mysql/minio/milvus/seata 全部纳入 compose（seata 由 docker run 收编），统一 restart: unless-stopped + healthcheck；docker compose config 校验通过，services=6。
- 重建：先备份（docker-compose.yml.bak、MySQL 全库 dump 4.07MB、redis/minio/milvus/rabbitmq 卷 tar.gz、seata sessionStore；目录 logs/docker-isolation-backup-20261020-2040/），compose stop → up -d，6 容器 healthy（seata ~11s、milvus ~17s），未删任何命名卷。
- 数据核验（dump 还原临时库逐表 COUNT 对比）：approvals 58 / bad_cases 30 / chat_messages 450 / doc_permission 99 / documents 111 / flyway_schema_history 6 / recycle_outbox 57 / sessions 98 / tool_records 179 / undo_log 0 / users 2，全部一致；MinIO rag-docs+a-bucket 存在；Milvus rag_chunks 存在；MQ 队列存在（0 条）。
- Seata 持久化实测：写探针到 /seata-server/sessionStore/8091/ → docker restart rag-seata → 文件仍在（root.data 重新生成），探针已清理，容器 healthy。
- 门禁：mvn clean package BUILD SUCCESS，**160 测试全绿**（common21/rag64/agent43/gateway32），与基线一致；gateway local 单进程（18180）跑 scripts/e2e-demo.ps1 = **10/10 PASS**（health 五项 UP 含 mysql/redis/milvus/minio/ollama）。验证后进程已停，18180-18182 恢复空闲。
- 边界：agent/rag 独立进程需 Nacos 18848，本机 Nacos 未运行 → 客户端 22 次重连后退出（既有本地兜底前提，非本次引入）；另 agent/rag 必须用 -exec 分类器 jar（瘦 jar 无 Main-Class）。
- 文档：docs/docker-isolation.md 交付（自检前后对比、网络/卷/端口对照、数据核验、回滚、运维命令）；README/container-startup-plan/design-contract 同步；历史里程碑文档保留 18080 原文。
- 回滚：git revert 本次提交 + 恢复 docker-compose.yml.bak + docker compose up -d（卷未删，数据不受影响）。

## Nacos 容器化（2026-10-20，feature/distributed-agent）

- 目标：把本地 `D:\Nacos\nacos`（standalone，18848 主 / 18849 控制台 / 19848 gRPC）迁入容器 `rag-nacos`，接入 rag-agent-net 与命名卷 `rag-nacos-data`，保留原有端口不变、保留本地兜底路径。
- 编排：docker-compose.yml 新增 `rag-nacos`（image docker.1panel.live/nacos/nacos-server:v3.0.2，MODE=standalone，NACOS_APPLICATION_PORT=18848，NACOS_CONSOLE_PORT=18849，JVM_XMS/XMX=512m，XMN=256m，restart unless-stopped，healthcheck = curl 127.0.0.1:18849/ 200）；端口映射 18848/18849/19848/19849/17848；挂载 rag-nacos-data:/home/nacos/data；仅挂 rag-agent-net（IP 172.20.0.6）。服务数 6→7，命名卷 7→8，匿名卷仍为 0。
- .env：NACOS_AUTH_TOKEN（Base64 ≥32 字节）/ NACOS_AUTH_IDENTITY_KEY=serverIdentity / NACOS_AUTH_IDENTITY_VALUE=local-dev-2026，与 docs/distributed-p5b-sentinel.md 既有约定一致；控制台首个管理员由 POST /v3/auth/user/admin 初始化（nacos/nacos）。
- 配置发布（5 个 dataId，NACOS 控制台/HTTP 均可见）：DEFAULT_GROUP 下 rag-gateway.yaml / rag-agent.yaml / rag-rag.yaml（内容为纯 ASCII，含 rag.meta.config-source: rag-nacos-container）；SENTINEL_GROUP 下 rag-gateway-flow-rules.json（/api/auth/login count=2、/api/chat/stream count=1）与 rag-gateway-degrade-rules.json（[]）。
- 代码适配（最小改动，支持容器名与宿主双地址）：gateway/agent/rag 三个 application.yml 的 spring.cloud.nacos 地址改为 `${NACOS_SERVER_ADDR:localhost:18848}`；gateway application.yml 新增 sentinel.enabled / sentinel.nacos.server-addr: ${NACOS_SERVER_ADDR:localhost:18848}；SentinelGatewayFilter.java:52 默认值同步。容器内访问用 `-DNACOS_SERVER_ADDR=rag-nacos:18848`，宿主/本地兜底保持默认 localhost:18848，可选 Nacos 依赖与回退逻辑未改。
- 门禁与取证：① rag-nacos healthy，控制台 18849 登录成功（admin 初始化 + /v3/auth/user/login 取 accessToken）② gateway 日志 [Nacos Config] Load/Listening rag-gateway.yaml success，Sentinel「Nacos 规则数据源就绪 server=127.0.0.1:18848」；三服务同起实测 SERVICES=rag-gateway,rag-rag,rag-agent 注册成功（192.168.59.1:18180/18181 healthy）③ 动态规则：Nacos 改 count=2→100 后 6 次 /api/auth/login 由 code=4299×5 变全 1001，改回 2 立即恢复（限流时 HTTP 200，须看响应体 code=4299）④ mvn package 160 测试全绿（common21/rag64/agent43/gateway32）⑤ docker stop+rm rag-nacos → compose up -d 后 28s healthy，5 个 dataId 用 GET /nacos/v1/cs/configs 全部 200（252/250/248/219/2 字节），卷文件数 214→229（注册实例为临时态，重启即重新注册）⑥ 只读自检：7 容器均只挂 rag-agent-net、零匿名卷、端口无冲突 ⑦ git 仅 compose + 3 个 yml + 2 份文档变更。
- E2E：重建后的 gateway-service-1.0.0.jar（单进程 local 模式，18180）跑 scripts/e2e-demo.ps1 = **10/10 PASS**（含 RAG 问答 subAgent、天气、上传、高危删除审批 61、软删除 /docs 无 + /recycle 有）。
- 运行环境教训（重要）：宿主 15.7GB / Docker VM 7.62GiB，IDE+Ollama 常驻时 FreeGB 仅 1.3–2.4。gateway 以 -Xmx768m 起会立即静默退出，512m 可起但在 chat 推理时因 `_beginthreadex failed (EACCES)`（线程创建失败）静默消失（无 ERROR、无 hs_err）。可用紧凑参数稳定运行：`-Xmx320m -Xss256k -XX:MaxMetaspaceSize=192m -XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1`；排查时加 `-XX:+HeapDumpOnOutOfMemoryError -Xlog:gc:file=...`。另：前台管道（| Select-Object -First N）会提前关闭 stdout 杀掉 JVM；构建前必须停掉占用 jar 的 java 进程。
- 文档：docs/docker-isolation.md 新增 §12（Nacos 编排/变量/dataId/双地址/验证记录/运维命令/回滚/遗留风险），§3.1、§3.3、§6.1–6.3、§10、§11 同步为 7 容器 / 8 命名卷。
- 回滚：git revert 本提交 + 恢复 docker-compose.yml 备份 → docker compose up -d；本地 D:\Nacos 兜底路径保留，`NACOS_SERVER_ADDR` 不设则回落到 localhost:18848。
- 提交：`Nacos容器化部署，接入rag-agent-net，新增rag-nacos-data持久卷，替代本地Nacos兜底`（仅推送 feature/distributed-agent，main 未动）。

## P6 Nacos 容器端口规范化 + 双模式（2026-10-21，feature/distributed-agent）

- 目标：容器内端口回归官方默认 8848(主)/8080(控制台)/9848(9849 gRPC)/7848(raft)，宿主侧端口保持 18848/18849/19848/19849/17848 不变；新增 `nacos.docker-mode` 双模式开关，同一份 jar 可指向项目容器 Nacos 或任意外部 Nacos；持久化仍 Derby 优先，可选 MySQL。
- 新增代码：`backend/common-core/src/main/java/com/rag/common/config/NacosModeEnvironmentPostProcessor.java`（EnvironmentPostProcessor + Ordered，order=HIGHEST_PRECEDENCE+5；在属性源首位插入 nacosModeProperties：`spring.cloud.nacos.server-addr`、`sentinel.nacos.server-addr`、`nacos.active.addr`；默认 docker=127.0.0.1:18848、external=127.0.0.1:8848；支持 `nacos.docker-mode` 与 `NACOS_DOCKER_MODE`/`NACOS_DOCKER_ADDR`/`NACOS_EXTERNAL_ADDR`；启动打印 `[NacosMode] docker-mode=... server-addr=...`），`META-INF/spring.factories` 注册，`NacosModeEnvironmentPostProcessorTest` 8 用例。
- 编排：docker-compose.yml 的 rag-nacos 改 `NACOS_APPLICATION_PORT=8848`/`NACOS_CONSOLE_PORT=8080`，ports 18848:8848、18849:8080、19848:9848、19849:9849、17848:7848；healthcheck 改 `curl -fsS http://127.0.0.1:8080/`。新增可选 `docker-compose.nacos-mysql.yml`（SPRING_DATASOURCE_PLATFORM=mysql + MYSQL_SERVICE_*，depends_on rag-mysql healthy）。
- 脚本：`scripts/nacos-mode.ps1`（-Mode docker|external|status，-Addr 覆盖；输出可直接点号加载的环境变量）。
- 门禁②③实测：gateway/agent/rag 三进程同时以 `NACOS_DOCKER_MODE=true` 启动，Nacos 服务列表同时出现 rag-gateway(192.168.59.1:18180)/rag-agent/rag-rag（各 healthyInstanceCount=1），三者均 `[add-listener] ok` 读到配置；Sentinel 规则 count 2→100 后 6 次登录全 code=1007，改回 2 后 1007+5×4299（HTTP 200，看响应体），内容已复原。
- 实测：容器 healthy，映射符合预期，`/v3/console/server/state` 报 server_port=8848；`--force-recreate` 后 `/home/nacos/data` 729.8M 保留、5 条配置仍在、admin 登录成功；docker 模式 gateway 注册 rag-gateway 且 E2E 10/10；external 模式指向 8848 临时实例同样注册成功（已删）。
- 文档：新增 docs/nacos-container-guide.md（10 节，含端点表、v3 admin 初始化、双模式用法、备份恢复、排障表、回滚）；docs/docker-isolation.md §12 同步 P6 复核 9–14 条与新运维命令。
- 教训：① Nacos 客户端用「主端口+1000」推导 gRPC，外部 Nacos 只映射 8848 会报 `port 9848 is available`；② Nacos 3.x 移除 v1 接口（410/404），改用 `/v3/admin/*` + accessToken；③ Ollama 不自启，E2E 前必须 `ollama serve`；④ pwsh 的 Start-Process 起的子进程随工具调用结束被杀，需 run_in_background。

## P7 Milvus 容器标准化 + 向量库双模式（2026-10-22，feature/distributed-agent）

- 目标：rag-milvus 编排标准化（命名卷、健康检查、重启策略、资源限额）+ `milvus.docker-mode` 双模式（项目容器 / 原本地实例）+ Nacos 动态下发向量库参数；RAG 检索/分块/召回/重排业务代码零改动。
- 编排（docker-compose.yml rag-milvus 段）：命名卷 `rag-milvus-data:/var/lib/milvus`；healthcheck `curl -f http://localhost:9091/healthz`（30s，start_period 120s）；`restart: unless-stopped`；`deploy.resources.limits` cpus 4.0 / memory 2g、reservations 512m；网络仅 `rag-agent-net`；端口仍 19531:19530、19092:9091。
- 新增 `backend/common-core/src/main/java/com/rag/common/config/MilvusModeEnvironmentPostProcessor.java`（EnvironmentPostProcessor + Ordered，order=HIGHEST_PRECEDENCE+20，**晚于** ConfigDataEnvironmentPostProcessor(+10)，兜底值 `addLast`；`MILVUS_URI` 单独 `addFirst` 强制覆盖；支持 `milvus.docker-mode`/`MILVUS_DOCKER_MODE`/`MILVUS_DOCKER_URI`/`MILVUS_EXTERNAL_URI`；启动打印 `[MilvusMode] docker-mode=... uri=...`），spring.factories 增加第二行注册。
- 配置适配：`MilvusConfig#milvusClient` 加 `@RefreshScope` + `@Bean(destroyMethod="close")`，日志 `[MilvusConfig] (re)build ... uri=`, `database=`, `shardsNum=`；`MilvusProperties` 新增 `database`(default) 与 `shardsNum`(1)；`MilvusCollectionManager` 仅在 CreateCollectionReq 加 `.databaseName(...)`+`.numShards(...)`（仅新建集合生效）。
- 三个 application.yml：删除静态 `rag.milvus.uri`（否则压住 Nacos 下发），新增顶层 `milvus.docker-mode/docker.uri/external.uri` 与 `rag.milvus.database/shards-num`，并显式 `spring.cloud.nacos.config.refresh-enabled: true`。
- 脚本：`scripts/milvus-mode.ps1`（`-Mode status|docker|local|publish`、`-Uri`、`-DataId`、`-NacosAddr`；内置 19531→19092 / 19530→9091 健康端口映射，因为 Milvus gRPC 端口无 /healthz；publish 用 Nacos v1 `POST /nacos/v1/cs/configs`，自动合并到已有 `rag:` 层级）。
- 门禁实测（①–⑧ 全过）：
  - ① `docker compose up -d rag-milvus` 重建后 status=running health=healthy，`mem=2147483648 nanoCpus=4000000000 restart=unless-stopped mounts=rag-milvus-data:/var/lib/milvus nets=rag-agent-net`；项目匿名卷 0（6 个 dangling 全为他人卷，含遗留 `rag-agent-prod_rag-nacos-data`，未删）。
  - ② docker 模式：`[MilvusMode] docker-mode=true (项目容器 rag-milvus, 宿主映射 19531)`，health milvus=UP，E2E **10/10**（docId=132/approvalId=63）；local 模式：`MILVUS_DOCKER_MODE=false` + `MILVUS_EXTERNAL_URI=http://127.0.0.1:19531`，`[MilvusMode] docker-mode=false (原本地 Milvus 实例)`，health milvus=UP，E2E **10/10**（docId=134/approvalId=64）。
  - ③ 热刷新：发布 `rag-gateway.yaml` 加 `rag.milvus.uri: http://localhost:19531` → 13:04:43 `Receive Nacos config change` → 13:04:47 `Refresh keys changed: [rag.milvus.shards-num, milvus.active.uri, rag.milvus.database, rag.milvus.uri]` → 13:06:41 `[MilvusConfig] (re)build ... uri=http://localhost:19531`，检索问答正常；复原配置后 13:07:43 自动 rebuild 回 `127.0.0.1:19531`，全程未重启。
  - ④ 数据完整性：重建前后 rowCount 117→117、count(*) 112→112、collection rag_chunks（dim 1024/COSINE/Loaded/shards 1）、卷 300.4M→300.4M。
  - ⑤ 单测：`mvn -B -q test`（backend 目录）→ **TESTS=182 FAIL=0 ERR=0**（168 基线 + 14 新增：MilvusModeEnvironmentPostProcessorTest 11、MilvusConfigRefreshTest 3）。
  - ⑥ 网络：`rag-milvus → rag-agent-net`，与姊妹项目 `rag-dev-*`（rag-dev-net）无交集。
  - ⑦ 文档：docs/docker-isolation.md §13、docs/nacos-container-guide.md §11、本文件。
  - ⑧ 脚本 status/publish 实测可用。
- 文档：docs/docker-isolation.md 新增 §13（目标结论表/编排/双模式/热刷新/门禁实测/运维命令/回滚/遗留风险）；docs/nacos-container-guide.md 新增 §11（配置项、双 dataId、发布与生效判据、地址优先级、回滚）。
- 回滚：`git revert <P7 提交>` + `docker compose up -d --force-recreate rag-milvus`；不开启 `milvus.docker-mode` 即回落原本地地址；卷保留，向量不丢。
- 教训：① Milvus SDK 方法名是 `ConnectConfig.dbName()` 与 `CreateCollectionReq.numShards()`（不是 databaseName/shardsNum），首个编译即报"找不到符号"；② `@RefreshScope` 懒重建，刷新后必须触发一次真实调用才会打印 `(re)build`，否则误判热刷新失败；③ 后置处理器若像 P6 一样 `addFirst`，模式默认值会压住 Nacos，动态下发永远不生效，必须 `addLast` 兜底；④ BM25 索引是进程内内存结构，新进程 BM25 命中为 0，排查召回先看 `[HybridRetriever] ... BM250片`；⑤ mvn 构建前必须停掉占用 jar 的 java 进程，否则 repackage 重命名 jar 失败。

## P8 RAG 混合检索 + 重排链路 + 全参数 Nacos 热刷新（2026-10-26，feature/distributed-agent）

### 交付范围

| 能力 | 实现 | 开关/回退 |
|---|---|---|
| 双路召回 | 向量（Milvus）+ BM25（进程内），top-k 各 20 | `rag.retrieval.hybrid.enabled=false` → 纯向量 |
| 融合 | `rrf`（k=60，α=β=0.5）与 `weighted` 两种策略 | `fusion.strategy` |
| 内容去重 | 融合后按正文归一化去重，同内容多副本保留最高排名 | 常开（无开关，纯收益） |
| 重排 | `bge-m3` 语义重排，候选上限 20、返回 topN=5 | `rerank.enabled=false` |
| 降级 | 单路异常→单路结果；融合异常→纯向量；重排实现缺失→融合排序 | `fallback.vector-only` |
| 熔断 | 重排连续失败 3 次打开 30s，期间跳过重排 | `breaker-threshold` / `breaker-cooldown-seconds` |
| 热刷新 | 15 参数全部 Nacos 下发，`RetrievalSettings` 为 `RefreshScope`，改参数不重启 | `-Mode reset` 复原 |

### 关键文件

- `backend/rag-service/src/main/java/com/rag/rag/retrieve/HybridRetriever.java` —— 双路召回、融合、去重、重排编排（新增 `dedupeByContent` / `contentKey`）
- `backend/rag-service/src/main/java/com/rag/rag/retrieve/RetrievalSettings.java`、`RetrievalProperties.java`、`RetrievalConfigRefreshListener.java` —— 参数快照 + 热刷新
- `backend/rag-service/src/main/java/com/rag/rag/retrieve/rerank/` —— `RerankProcessor` 抽象、`BgeM3RerankProcessor`、`DemoOverlapRerankProcessor`
- `backend/common-core/src/main/java/com/rag/common/util/TextSnippet.java` —— 关键词窗口摘要（修复前缀截断）
- `backend/rag-service/src/main/java/com/rag/rag/tool/KnowledgeBaseTool.java` —— `snippet()` 改用窗口（240 字）
- `backend/agent-service/src/main/java/com/rag/agent/service/agent/RagSubAgent.java` —— `buildContext(chunks, query)` 改为窗口（300 字）
- `scripts/rag-retrieval-mode.ps1` —— 状态查看 / 模式切换 / 参数发布 / 复原

### 门禁结果

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 链路生效 | ✅ | `[RetrievalPipeline] … 向量20片 BM2512片 融合32片` → `融合内容去重 30 片…剩余2片` → `重排完成 rerank=bge-m3 候选2片` |
| ② Nacos 免重启 | ✅ | `[RetrievalConfig] 配置热刷新生效（免重启）` + `参数变更明细`，进程 PID 未变 |
| ③ 降级/熔断 | ✅ | 发布不存在的 `rerank.model` → WARN「降级为融合排序」且问答正常；熔断路径由 `HybridRetrieverDegradeTest` 覆盖 |
| ④ E2E | ✅ | `scripts/e2e-demo.ps1` 连跑 3 次 `PASS=10 FAIL=0`（docId 145/147/149，approvalId 69/70/…） |
| ⑤ 单测 | ✅ | **216 / 0 fail / 0 error**（P7 基线 182 + P8 新增 34） |
| ⑥ 网络/卷 | ✅ | 7 容器仅挂 `rag-agent-net`；8 命名卷；本项目匿名卷 0 |
| ⑦ 文档 | ✅ | docker-isolation §14、nacos-container-guide §12、本节 |
| ⑧ 脚本 | ✅ | `scripts/rag-retrieval-mode.ps1` 七种模式，`status` 已实测 |

### 本轮踩坑（下次避免）

1. **前缀截断会让召回白干**：`KnowledgeBaseTool` 取 120 字、`RagSubAgent` 取 300 字前缀，员工手册「第三章 请假流程」在第 272 字 → 召回命中但模型看不到证据，表现为间歇「暂未找到」。已用 `TextSnippet.window` 按关键词开窗修复；实测连续 8 次问答稳定。
2. **加扩容反而更差**：给召回加 3 倍 `OVER_FETCH_FACTOR` 后，重复副本被放大，去重后仅剩 2 片且 top1 漂移，连续两次答「暂未找到」→ 已回滚。
3. **`RefreshScope` 是懒重建**：发完 Nacos 配置必须触发一次真实请求（`/api/health` 或问答）才打印生效日志；否则误判热刷新失败。
4. **gateway 单进程只订阅 `rag-gateway.yaml`**：热刷新实验发错 dataId（如 `rag-rag.yaml`）不会生效。
5. **BM25 索引是进程内内存结构**：新进程启动后 BM25 命中 0（日志 `BM250片`），同进程内上传后才预热。
6. **跑 `mvn test` 前必须杀掉 java**：gateway jar 在跑时会出现 `os::commit_memory … error='页面文件太小' (DOS error/errno=1455)` 的 JVM OOM。
7. **PowerShell 传 JVM 参数要加引号**：`java "-Drag.x=true" -jar …`，否则被解析成主类参数报 `ClassNotFoundException`。
8. **E2E 必须用 pwsh 7**：`powershell -File`（5.1）读取 UTF-8 中文脚本会 ParserError。

### 遗留风险

1. 库内 86 份同内容「员工手册」副本（历史 E2E 累积）→ 检索指标饱和、精度对照无法区分策略；建议 ingest 层内容哈希去重（未做）。
2. BM25 索引不持久化、启动冷。
3. 重排依赖 Ollama `bge-m3`，不可用时降级为融合排序。
4. 参数热刷新按 dataId 分进程，分布式部署需三份 dataId 同步。
5. `eval/demo.json` 的 `expectedDocIds` 指向已不存在的历史 docId（1/2/3），`/api/eval/run` 的 KB 指标恒 0，评测集待重建。

### Git

- 提交：`P8: RAG混合检索+重排链路+全参数Nacos热刷新（15参数/rrf融合/内容去重/三级降级/熔断）`
- 分支：`feature/distributed-agent`；`main` 保持 `b65c475` 未动。
---

## P9 文档摄入哈希去重 + BM25 持久化（2026-10-30）

- 动机：P8 遗留风险 1（86 份同内容「员工手册」副本导致指标饱和）与风险 2（BM25 纯进程内、重启归零）。
- 交付：文档级 + 切片级双级去重；BM25 快照持久化 + 启动恢复 + 全量重建接口；4 个 Nacos 热生效开关；运维脚本 5 个新模式。

### 设计要点

| 关注点 | 做法 |
|---|---|
| 文档级去重 | 解析文本 sha256，命中「存活文档 + 同 owner」且未开 force → 直接返回既有 DocDTO（duplicate=true），零副作用 |
| 切片级去重 | chunk 文本精确 hash，或 3-gram Jaccard ≥ 0.98 视为重复；折叠后重编号 0..n-1，未折叠的照常向量化 |
| 登记册 | data/ingest/doc-hashes.tsv（#INGESTDEDUP），查找时校验文档存活，软删/清除自动摘除 → 支持删除后重新上传 |
| BM25 快照 | data/bm25/bm25-index.tsv（#BM25PERSIST + version），只存切片正文，加载时重建倒排；写入原子替换 |
| 兜底 | POST /internal/bm25/rebuild 从 Milvus 分页反查全量重建（实测 143 片 115ms） |
| 开关 | 4 键实时读 Environment，Nacos 下发 1–2 秒内下一次上传即生效，无需重启、无需 @RefreshScope |
| 兼容 | 不动 P8 检索/融合/重排/热刷新代码，不动 Milvus 集合结构，DocDTO 仅新增字段 |

### 门禁核验

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 重复上传拦截 | ✅ | 二次上传「员工手册.txt」→ duplicate=true、duplicateOfDocId=157、Milvus 计数不变；日志「重复文档拦截 … 跳过入库」 |
| ② 切片级折叠 | ✅ | 同段 600 字重复 3 次的文档：原始 4 片 → 入库 2 片，foldedChunks=2 |
| ③ 重启加载一致 | ✅ | 重启前后同问句 top3 与重排结果逐项一致；「索引加载完成…切片数=4 版本=1a05d738d4de 耗时=3ms」；143 片加载 17ms |
| ④ 双开关回退 P8 | ✅ | dedup=false + persist=false → 新 docId=159、Milvus +2、data 文件 mtime 不再变化；重新开启后又变回 duplicate=true |
| ⑤ 单测零回归 | ✅ | mvn -B -o test：**252**（216 + 36），FAIL=0 ERR=0 SKIP=0 |
| ⑥ 网络/匿名卷 | ✅ | 7 容器 healthy 且仅挂 rag-agent-net；rag-milvus 仅挂 rag-milvus-data；本项目匿名卷 0 |
| ⑦ 存量兼容 | ✅ | 存量 143 片向量与集合结构未变；bm25-index-rebuild 后旧文档问句恢复命中，无需重新向量化 |
| ⑧ 运维脚本 | ✅ | status 展示 19 键 + 索引/登记册实况；dedup-off/on、bm25-persist-off/on、bm25-index-rebuild 实测 |
| ⑨ 文档 | ✅ | docker-isolation §15、nacos-container-guide §13、ADR-02、本节 |
| E2E | ✅ | scripts/e2e-demo.ps1 连跑 3 次均 PASS=10 FAIL=0（第 2、3 次走重复命中分支仍返回 PROCESSED） |

### 本轮踩坑（下次避免）

1. **mvn package 前先杀占用 target/*.jar 的 java**，否则 spring-boot repackage 重命名 jar.original 失败。
2. **Start-Process 起的 java 会随父 pwsh 退出被回收**：必须用后台 job 直接跑 java，日志用文件重定向。
3. **PowerShell 7 的 *> 按 UTF-8 解码 native 输出**，而 Java 控制台默认 GBK → 日志中文变 U+FFFD。启动前设 [Console]::OutputEncoding=UTF8 + JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8。
4. **读运行中日志必须 FileStream(FileShare.ReadWrite)**，Get-Content/ReadAllLines 会报「文件被占用」。
5. **Nacos 单机约 1s 读后写延迟**：连续两次下发后立即回读会拿到上一版（曾丢受管键）；脚本已改为发布后回读长度校验（10×300ms）。
6. **/internal/ 接口除 X-Internal-Token 外还需用户态 X-Auth-Token**（网关鉴权在前），否则 code=1002「未携带 X-Auth-Token」。
7. **去重必须放行已软删文档**：登记册查找要做「文档存活」校验，否则 E2E 第 6 步（删除后重新上传同内容一次性文档）会失败。
8. 写文档时避免在 JS 模板串里混三反引号围栏与 ${}，改用 ~~~ 围栏。

### 遗留风险

1. 登记册与 BM25 快照均为全量重写（143 片 7KB/13ms）；文档上万后需增量/分段方案。
2. 去重按 owner 隔离，跨用户不复用向量。
3. 相似度阈值 0.98 保守，仅折叠近乎逐字相同的切片。
4. 快照存正文而非倒排，加载需重建（143 片 17ms）。
5. 回收站无「恢复」入口，撤销删除不会恢复去重登记。

### Git

- 提交：P9: 文档摄入哈希去重+BM25持久化
- 分支：feature/distributed-agent；main 保持 b65c475 未动。

---

## P10 Spring AI 底层接入 + LangChain4j Agent 编排分层桥接（2026-11-21，feature/distributed-agent）

口令：SpringAI 模型接入底座 + LangChain4j Agent 编排分层桥接适配器（能力隔离、可插拔、兼容双框架）。
基线 HEAD 53aa7f9（P9），main 保持 **b65c475** 未动。

### 分层与模块

| 层 | 技术 | 职责 |
|---|---|---|
| 上层 | LangChain4j 1.3.0 | Agent 编排、工具调用、ChatMemory、Prompt 模板、RAG 链拼装 |
| 桥接 | backend/ai-bridge | 两个适配器 + 消息映射 + 异常翻译 + 熔断降级 + 配置热刷新 |
| 底层 | Spring AI 1.1.2 | OpenAiChatModel/OpenAiApi、参数托管、流式协议、超时重试 |

- 模块独立成 Maven module（**不塞进 common-core**），包根 `com.rag.bridge.langchain4j`，与 RetrievalPipeline / Nacos 后置处理器完全隔离。
- 通过 `META-INF/spring/...AutoConfiguration.imports` 自动装配接入 gateway（宿主 `scanBasePackages` 不含 com.rag.bridge，故不改启动类）。
- 依赖方向单向向下：上层只认 lc4j 接口，底层只认 Spring AI 接口，桥接层是唯一同时依赖两边的模块。

### 交付物对照

| 交付物 | 实现 |
|---|---|
| 1 非流式适配器 | bridge/SpringAiToLangChain4jChatModel.java（implement `dev.langchain4j.model.chat.ChatModel`，钩子 doChat） |
| 2 流式适配器 | bridge/SpringAiToLangChain4jStreamingChatModel.java（implement StreamingChatModel，doChat(request, handler) 分片透传） |
| 3 配置与开关 | config/BridgeConfiguration（@ConditionalOnProperty ai.bridge.enabled）+ BridgeProperties（model/fallback/exception/demo） |
| 4 后置处理器 | config/BridgeEnvironmentPostProcessor（order=HIGHEST_PRECEDENCE+20，环境变量 addFirst、默认值 addLast） |
| 5 Agent 示例链 | demo/BridgeAgentDemo（SystemMessage 含【检索片段】+ MessageWindowChatMemory 多轮）+ web/BridgeController（/internal/bridge/status|demo） |
| 6 单测集 | 8 个测试类 40 用例（见门禁⑤） |
| 7 架构文档 | docs/adr/ADR-03-ai-bridge-layering.md（11 节：分层图/选型边界/禁用场景/回退/实测证据） |

### 门禁核验

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 桥接 Bean 可注入 / 开关关闭不加载 | ✅ | `AI_BRIDGE_ENABLED=false` 启动 gateway：`/internal/bridge/status` 的 `chatModelBean/streamingChatModelBean/circuitBreakerBean/demoBean` 全 false，`POST /demo` 返回 503；日志 `[BridgeMode] enabled=false ... (显式环境变量覆盖 [ai.bridge.enabled])` |
| ② Nacos 改参热刷新免重启 | ✅ | 下发 `ai.bridge.model.temperature: 0.66` → 3.0s 内 `/status` 变 0.66，`Refresh keys changed`，下一次调用 `[SpringAiModel] (re)build ... temperature=0.66`；复原后 2.0s 回到 0.2，全程未重启 |
| ③ 非流式透传与原生一致 | ✅ | 单测 Mock ChatModel：文本/usage/model 映射一致，请求级参数覆盖默认值，上下文窗口裁剪保留 SystemMessage |
| ④ 流式分片顺序内容对齐 | ✅ | 单测：分片逐个 onPartialResponse 不合并不重排、顺序与内容一致；error 时无分片才降级、已有分片则 onError 不重放 |
| ⑤ 异常包装 + 熔断降级 | ✅ | 单测：超时→TimeoutException、4xx/NonTransientAiException→InvalidRequestException、5xx/IOException→RetriableException、passthrough=false 脱敏；熔断阈值打开后走原生路径，成功后 CLOSED 复位 |
| ⑥ 原有 RAG 链路不变 | ✅ | 存量 252 测试全绿；RAG 检索/融合/去重/BM25 链路零改动，P10 仅新增模块 + 三处存量接线 |
| ⑦ 292 单测全绿 | ✅ | `mvn -B test`（backend）：**TESTS=292 FAIL=0 ERR=0**（252 基线 + 40 新增，59 个测试类），零回归 |

E2E 说明：Ollama 按用户要求保持停止，本次门禁**不依赖 Ollama**（全部用 Mock/桩 ChatModel + 配置链路活体验证）；Agent 全流程 E2E 待拉起 Ollama 后补验。

### 本轮踩坑（下次避免）

1. **lc4j 1.3.0 改名**：`ChatLanguageModel`→`dev.langchain4j.model.chat.ChatModel`，`StreamingChatLanguageModel`→`StreamingChatModel`；实现钩子是 `doChat(...)`，不是 `generate(...)`。
2. **`UserMessage` 只有 `singleText()` 没有 `text()`**（System/Ai 有 text()）——编译期才发现。
3. **Spring AI `@RefreshScope` Bean 在容器里有两条定义**（`scopedTarget.xxx` + `xxx`），`hasSingleBean()` 会失败，断言改用 `hasBean(name)`。
4. **@RefreshScope 懒重建**：Nacos 改参后必须触发一次真实调用才出现 `(re)build`，只查日志会误判热刷新失效。
5. **示例链调真实模型在 Ollama 停止时会挂住**（90s 超时被 abort），不要把 demo 返回体作为断言依据。
6. **ops_bash 必须给非空 description**，否则返回 exitCode=null 且无输出（易误判为命令没问题）。
7. 模板串里写 PowerShell `${script:Var}` 会被 JS 当插值 → 需 `\${...}` 转义或用字符串拼接。

### 遗留风险

1. 桥接层为单点：所有 lc4j 调用共享同一适配器与熔断器，熔断按进程统计（多实例各自独立）。
2. 上下文裁剪按 chars/2 估算 token，中英混排极端情况会偏差，必要时调低 `context-window`。
3. 流式部分失败不重放：前端会收到半截内容 + 错误，补全需上层实现。
4. `ai.bridge.enabled` / `ai.bridge.demo.enabled` 是条件装配，热改不生效，需重启。
5. `BridgeAgentDemo` 仅演示分层，生产 Agent 编排仍走既有 `RagSubAgent` 与审批链路。
6. Ollama 当前停止，真实模型链路（含 E2E）待恢复后补验。

### Git

- 提交：P10: SpringAI底层接入+LangChain4j桥接适配（分层/可插拔/熔断降级/全参数Nacos热刷新）
- 分支：feature/distributed-agent；main 保持 b65c475 未动。

---

## P11 LangChain4j Agent 工具调用标准化 + 工具注册中心（2026-11-21）

基线：HEAD `1038ff3`（P10 已闭环）→ 本任务单 commit；分支 feature/distributed-agent，main 保持 b65c475 未动；Ollama 按用户要求保持停止（门禁全部用 Mock 模型 + 配置链路活体验证）。

### 模块与落点

| 交付物 | 落点 |
| --- | --- |
| ToolRegistry 注册中心 | `backend/agent-toolkit/src/main/java/com/rag/agent/toolkit/registry/ToolRegistry.java`（扫描 `ToolScanner`、描述符 `ToolDescriptor`、执行器 `RegistryToolExecutor`、异常映射 `ToolExceptionMapper`） |
| @RagTool 扩展注解 | `.../annotation/RagTool.java`、`RagToolParam.java` |
| ToolInvocationAspect 切面 | `.../invoke/ToolInvocationAspect.java`（校验 `ToolArgumentValidator`、权限 `ToolPermissionEvaluator`、限流 `ToolRateLimiter`、脱敏 `ToolRedactor`） |
| ToolProperties + PostProcessor | `.../config/ToolProperties.java`、`ToolkitEnvironmentPostProcessor.java`（order=HIGHEST_PRECEDENCE+22）、`ToolkitConfiguration.java` |
| 示例工具集 | `.../tools/DocumentMetaTool.java`（queryDocument，`doc:read`，30/min）、`DateCalcTool.java`（daysBetween，60/min，yyyy-MM-dd 校验） |
| ToolAgentDemo + Controller | `.../demo/ToolAgent.java`、`ToolAgentDemo.java`、`.../web/ToolAgentController.java`（`/internal/tool-agent/status`、`/demo`、`/invoke`） |
| 单元测试集 | `backend/agent-toolkit/src/test/java/com/rag/agent/toolkit/**`（8 类 42 用例） |
| ADR 文档 | `docs/adr/ADR-04-agent-tool-registry.md`；`docs/nacos-container-guide.md` §15 |

### 门禁核验（①–⑦ 全过）

| 门禁 | 结果 | 证据 |
| --- | --- | --- |
| ① 自动注册 + 单工具开关 | ✅ | 启动日志 `[ToolRegistry] 工具注册完成 count=2 names=[daysBetween, queryDocument]`；Nacos `tools.queryDocument.enabled=false` → `visible 2→1`、`visibleTools=[daysBetween]`、invoke 返回「工具 queryDocument 已被配置关闭」 |
| ② 总开关降级 | ✅ | `ai.agent.toolkit.enabled=false` → `enabled=false visible=0`，invoke TOOL_DISABLED；单测 `masterSwitchOffDegradesToPlainText` 断言 mode=plain/degraded/toolCalls=0/toolSpecifications 空 |
| ③ 校验 + 脱敏 | ✅ | `startDate=2026/03/01` → 「日期格式必须为 yyyy-MM-dd」type=INVALID_ARGUMENT；`13900001111` → 日志 `138****1234`，工具收到原值 |
| ④ 权限 + 限流 | ✅ | alice 查 doc 157 成功；bob → 「无权访问文档 157（doc_permission 未授权且非 owner）」FORBIDDEN；rpm=2 后第 3 次 RATE_LIMITED |
| ⑤ 对接桥接模型 | ✅ | `ToolAgentDemoTest` 用 `ScriptedChatModel` 两轮 function call：第 2 轮收到 `ToolExecutionResultMessage`（含 `"days":30`），mode=tool-agent |
| ⑥ 存量链路无回归 | ✅ | 仅 3 个存量文件各加依赖/配置（backend/pom.xml、gateway-service/pom.xml、gateway application.yml），ai-bridge 与 P8/P9 检索/去重/BM25 代码零改动 |
| ⑦ 单测全绿 | ✅ | `mvn -B -o test`（backend）：**TESTS=334 FAIL=0 ERR=0**（292 基线 + 42 新增，67 测试类） |

### 本轮踩坑（下次避免）

1. **Bean 名冲突**：rag-service 的 `com.rag.rag.tool.ToolRegistry` bean 名是 `toolRegistry`，本模块同名 `@Bean` 会覆盖它 → `HumanApprovalService` 启动找不到 Bean。`@Bean` 方法必须叫 `agentToolRegistry`。
2. **配置类不在扫描范围**：gateway `@ConfigurationPropertiesScan` 不含 `com.rag.agent.toolkit.config` → 必须 `@EnableConfigurationProperties(ToolProperties.class)`。
3. **lc4j 吞异常**：`DefaultToolExecutor` 捕获 `InvocationTargetException` 后返回 `cause.getMessage()`，工具异常不会到执行器；`/invoke` 成功判定必须靠埋点（`lastCallSucceeded`）。
4. **切面双代理**：`ToolInvocationAspect` 只由配置类 `@Bean` 装配，不要再加 `@Component`。
5. **fat jar 内嵌旧模块**：必须先 `cd backend; mvn -B -o -q -DskipTests install` 再 `-pl gateway-service package`，否则 BOOT-INF/lib 里是本地仓库旧 jar（症状：运行期缺新方法）。
6. **Nacos 监听停摆**：长跑进程偶发不再收到变更通知（本次约 13:32 起），热刷新看似失效；重启 gateway 恢复。排查前先确认日志有 `Receive Nacos config change`。
7. **status 的 rateLimitPerMinute 是注解值**，Nacos 覆盖值必须实际调用触发限流才可见。
8. **bob 演示密码**同为 `rag123456`（与 alice 相同）。

### 遗留风险

1. 限流为单机滑动窗口，多实例各自计数；跨实例需接 Redis。
2. 工具审计仅内存 200 条 + `tool_records` 表，未做合规级归档。
3. 工具元信息（名称/参数 schema）变更需重启（注解在启动期扫描）。
4. `ai.agent.toolkit.scan-packages`、`demo.enabled` 为启动期求值，热改不生效。
5. 真实模型 function call E2E 待 Ollama 恢复后补验（当前 Mock 已覆盖编排逻辑）。
6. `ToolAgentDemo` 仅为示例链，生产 Agent 仍走既有 `RagSubAgent` 与审批链路。

### Git

- 提交：P11: LangChain4j Agent 工具调用标准化+工具注册中心（@RagTool/自动扫描/校验权限限流脱敏切面/双开关Nacos热生效）
- 分支：feature/distributed-agent；main 保持 b65c475 未动。

---

## P12 Agent 工具调用 Redis 分布式限流 + MySQL 持久化审计日志（2026-11-21）

基线：feature/distributed-agent，上一提交 P11 = `ada8342`；main 保持 `b65c475` 未动。

### 目标与交付物

| # | 交付物 | 落点 |
|---|---|---|
| 1 | `RateLimiter` 统一接口 + `RedisSlidingWindowRateLimiter`（Lua 滑动窗口） | `backend/agent-toolkit/src/main/java/com/rag/agent/toolkit/ratelimit/` |
| 2 | `RateLimitRouter` 限流门面（开关/Bean/异常三态降级） | 同上 `ratelimit/RateLimitRouter.java` |
| 3 | `agent_tool_audit` DDL（Flyway V6） | `backend/gateway-service/src/main/resources/db/migration/V6__agent_tool_audit.sql`（`init/mysql/init.sql` 同步） |
| 4 | `ToolAuditEntity/Repository/BO/VO/Query/Service` | `.../toolkit/audit/` |
| 5 | 切面审计埋点（异步、失败隔离） | `.../toolkit/invoke/ToolInvocationAspect.java`（成功/失败均发一条） |
| 6 | `ToolAuditController`：`GET /internal/tool-audit/list`、`GET /internal/tool-audit/status` | `.../toolkit/audit/ToolAuditController.java` |
| 7 | 配置扩展（5 键 + 环境变量兜底） | `ToolProperties` / `ToolkitEnvironmentPostProcessor` / `ToolkitConfiguration` / `application.yml` |
| 8 | 单测 43 个（Mock Redis + H2） | `backend/agent-toolkit/src/test/java/com/rag/agent/toolkit/{ratelimit,audit,invoke}/` |
| 9 | ADR-05 | `docs/adr/ADR-05-agent-tool-audit-ratelimit.md` |

### 关键设计

1. **限流 key**：`agent:tool:ratelimit:{toolName 或 rateLimitKey}:{user|global|anonymous}`；前缀可由 `ai.agent.toolkit.rate-limit.distributed.key-prefix` 覆盖。
2. **Lua 原子窗口**：`ZREMRANGEBYSCORE(-inf, now-60000)` → `ZCARD` → 达阈值返回 0 → `ZADD(now, UUID)` → `PEXPIRE 60000`；成员用 UUID，避免同毫秒去重。
3. **降级四态**：`redis` / `memory(disabled)`（Nacos 关分布式）/ `memory(no-redis)`（Bean 缺失）/ `memory(fallback)`（Redis 抛异常，WARN 后走单机，调用不中断）。
4. **审计异步**：复用 `AsyncConfig` 的 `approvalExecutor`（CallerRunsPolicy），提交失败 `dropped++`、落库异常 `failed++`、仓库缺失 `failed++`，**一律不上抛**。
5. **审计脱敏**：入库前 `ToolRedactor.mask` + 截断（error 500 / input 500 / output 1000 / toolName 64），VO 再脱敏一次；**明文不落库**（相对口令的加固，已在回执备注登记）。
6. **查询权限**：普通用户被服务端强制 `userId=当前用户`（`meta.scope=SELF`），ADMIN 可全量（`scope=ALL`）；`size` clamp 到 `audit.max-page-size`；排序 `create_time DESC, id DESC`。
7. **扫描包**：`GatewayApplication` 的 `@EntityScan` / `@EnableJpaRepositories` 各追加 `com.rag.agent.toolkit.audit`，否则审计实体不被 JPA 接管。

### 门禁实测（2026-11-21，双实例 18180/18190 + 坏 Redis 实例 18191）

| 门禁 | 结果与证据 |
|---|---|---|
| ① 多实例计数互通 | Nacos `tools.daysBetween.rate-limit-per-minute=3`；调用序列 18180→18180→18190→18190：前 3 次 ok=true，第 4 次「工具 daysBetween 调用过于频繁（限流 3 次/分钟）」ok=false；`ZCARD agent:tool:ratelimit:daysBetween:alice`=**3** |
| ② Redis 故障降级 | 18191 用 `SPRING_DATA_REDIS_PORT=16399` 启动，health redis=DOWN；调用仍 ok=true；日志 `WARN ... [RateLimit] Redis 分布式限流不可用，自动降级单机滑动窗口（工具调用不中断） ... err=RedisConnectionFailureException: Unable to connect to Redis`；status `mode=memory(fallback), fallbackCount=1` |
| ③ 异步入库 | `agent_tool_audit` 逐条增长（9→10→…），成功行 `error_type=NULL`，失败行含 `RATE_LIMITED` / `FORBIDDEN` / `INVALID_ARGUMENT`；`latency_ms` 有值 |
| ④ 查询与脱敏 | bob（MEMBER）→ `total=2, scope=SELF`；alice（ADMIN）→ `total=9, scope=ALL`；`toolName=queryDocument&success=false`→1；`page=2&size=3`→`pages=3` 不重叠；手机号显示 `139****1111`；非法时间 400 |
| ⑤ Nacos 热刷新 | `distributed.enabled=false`→`distributedEnabled=false, mode=memory(disabled)` 且调用后 `ZCARD=0`；`audit.enabled=false`→行数 10→10、`skipped=1`、工具仍 ok；`query-enabled=false`→`/list` 503；复原（252 字节与基线 diff 一致）后 `/list` 200、`mode=redis` |
| ⑥ 存量无回归 | `git status` 无 rag-service 检索/去重/BM25 文件；7 个 rag-* 容器 healthy，仅挂 `rag-agent-net` |
| ⑦ 单测全绿 | `mvn -B -o test`：TOTAL_TESTS=**377** FAIL=0 ERR=0 SKIP=0 FILES=73（334 + 43） |

### 踩坑记录

1. **`RedisTemplate.execute` 签名**：只有 `execute(RedisScript<T>, List<K>, Object...)`，ARGV 必须逐个可变参数传，不能传 `List`（首版编译失败）。
2. **项目无 MyBatis-Plus**：全仓持久层是 Spring Data JPA，口令要求的 MyBatis-Plus 无法字面执行，改用 JPA + Flyway（BO/VO 分层保留）；已登记偏差。
3. **启动日志噪音**：`Spring Data Redis - Could not safely identify store assignment for repository candidate interface ...ToolAuditRepository`，INFO 级、无害（JPA 已接管）。
4. **Nacos 读后写延迟约 1s**：连续发布必须回读校验（本次用 `wc -c` + `diff` 确认 252 字节与基线一致）。
5. **`mode` 是懒更新**：门面只在真正发生一次调用时改 `mode`；判读降级/切单机必须「先调用再查 status」。
6. **`/internal/**` 仍要用户态鉴权**：门禁②用 `X-User-Id` 走 `UserContextFilter` 的 @Deprecated 兼容路径（不查 Redis），否则会因 Redis 断连拿不到用户。
7. **登录会被 Sentinel 限流**：连续登录返回 `4299 请求过于频繁，已被限流/熔断降级`，脚本需间隔重试。
8. **`SHOW CREATE TABLE` 中文注释显示 `??`**：mysql 客户端字符集问题，数据本身 UTF-8 正常。

### 遗留风险

1. 审计表未做归档/分区，长期运行会累积；后续可按 `create_time` 分区或定期归档。
2. 入库即脱敏，无法从 DB 还原原始明文（如需溯源依赖应用日志，日志同样脱敏）。
3. Redis 仅单节点（无哨兵/集群），Redis 整体不可用时全部实例降级为单机限流（额度放大 N 倍）。
4. 审计查询为 `JpaSpecificationExecutor` 动态条件，超大表深分页仍需索引/游标优化。
5. 审计异步落库在 `CallerRunsPolicy` 下极端拥塞会回压到调用线程（与既有审批线程池共享）。
6. 真实模型 function call E2E 仍待 Ollama 恢复后补验（Ollama 按用户要求保持停止）。

### Git

- 提交：P12: 工具调用Redis分布式限流+MySQL持久化审计（ZSET/Lua滑动窗口/门面降级/异步入库/脱敏查询/5键Nacos热生效）
- 分支：feature/distributed-agent；main 保持 `b65c475` 未动。

---

## P13 Agent 会话持久化 + 多轮记忆隔离 + 记忆压缩策略（2026-11-21）

### 目标与落点

会话与消息落 MySQL（Flyway `V7__agent_session.sql`），消息体用 LangChain4j `ChatMessageSerializer` JSON 无损存储；`SessionManager` 统一负责创建/追加/加载/归档/软删/过期清理/压缩；`SessionChatMemory` 实现 LangChain4j `ChatMemory` 直接给 Agent 编排用；全部新增代码在 `backend/agent-toolkit` 的 `com.rag.agent.toolkit.session` 包。

### 关键设计

| 主题 | 决策 |
|---|---|
| 主键 | `agent_session.id` BIGINT 自增，与 P12 `agent_tool_audit.session_id` 对齐，审计可零改表关联会话 |
| 隔离 | 每次读写经 `requireEntity(sessionId, userId)`，非本人且非 ADMIN → 403（`deniedCount++`） |
| TTL | `expire_at` 滑动顺延；读路径惰性标记 EXPIRED（503），另有定时任务分批（100/批）淘汰 |
| 压缩 | 有效消息 > keep-recent+1 且字符和 > threshold → 折叠较早消息（标记 compressed=1，不物理删）+ 插入 SUMMARY 系统消息（`seq=min(seq)-1`） |
| 压缩熔断 | `FutureTask + future.get(compress-timeout-ms)`，超时 cancel 并降级为「不压缩 + 截断」，绝不阻塞主对话 |
| 异步写入 | `appendAsync` 复用 `approvalExecutor`，拒绝/失败仅 WARN + `writeFailures++` |
| 开关降级 | `session.enabled=false` → 会话接口 503；`SessionChatMemoryProvider` 返回内存 `MessageWindowChatMemory`，Agent 对话照常 |
| 审计关联 | `ToolAuditQuery.sessionId` + `/internal/tool-audit/list?sessionId=`；`ToolAgentDemo` 与 `RegistryToolExecutor` 写 MDC `toolSessionId` |

### 门禁核验（2026-11-21，gateway 18180 + 真实 MySQL，Ollama 停止改用本地 OpenAI 兼容桩）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 隔离与持久化 | 通过 | 建会话→追加→重启进程后 `GET /internal/session/1` 仍返回 24 条消息（SUMMARY/AI/USER 齐全）、`compressCount=2`；`/chat` 从 DB 加载 `contextMessages=8` |
| ② TTL 淘汰 | 通过 | `ttl-seconds=5` → 20s 后 `GET` 503「会话已过期: 3」；未读会话由调度器 60s 内标记 EXPIRED，日志 `[Session] TTL 淘汰会话 1 个（标记 EXPIRED）` |
| ③ 压缩与降级 | 通过 | 成功：`{compressed:true, foldedMessages:3, summaryChars:43}`；降级：停模型后 1s 返回 `{degraded:true, error:"压缩超时(1000ms)…"}`，随后 `/chat` 200 且加载截断 6→4 |
| ④ 开关降级 | 通过 | `enabled=false` → 建会话/chat 均 503；`/internal/tool-agent/demo` 仍 200（内存记忆） |
| ⑤ 权限与审计 | 通过 | bob 读 alice 会话 403；alice `/internal/tool-audit/list?sessionId=1` → `total=1` 且 `sessionId=1`；bob 同查询 `scope=SELF, total=0` |
| ⑥ 存量无回归 | 通过 | P8/P9/P10/P11/P12 业务代码零改动（仅审计三件套加 sessionId 过滤） |
| ⑦ 单测全绿 | 通过 | `mvn -B -o test`：FILES 81 / TESTS **427** / FAIL 0 / ERR 0 SKIP 0（377 + 50） |

### 踩坑记录

1. **三重命名冲突**：`sessionController`（gateway 已有 `/api/sessions` 控制器）、`SessionEntity`（common-core）、`sessionRepository`（common-core）→ 分别改 Bean 名 `agentSessionController`、`@Entity(name="AgentSessionEntity")`、仓库改名 `AgentSessionRepository`/`AgentSessionMessageRepository`。
2. **压缩阻塞主对话**：无超时时，Ollama 停止下 Spring AI 默认重试退避让线程挂起 4 分钟（`ThreadWaitSleeper.sleep`），HTTP 30s 超时且事务占用连接 → 增加 `compress-timeout-ms` 熔断。
3. **JPQL 批量更新的一级缓存**：`markCompressed` 后同事务再查仍是旧值 → `@Modifying(clearAutomatically=true, flushAutomatically=true)`。
4. **H2/MySQL DDL 差异**：`columnDefinition="MEDIUMTEXT"` 在 H2 `create-drop` 下建表失败 → 改 `@Lob`，生产仍由 Flyway 建 MEDIUMTEXT。
5. **摘要 seq 冲突**：固定 0 会重复 → 改 `min(seq)-1` 递减。
6. **P10 桥接双 `/v1`（历史缺陷）**：`baseUrl=http://localhost:11434/v1` + 默认 `/v1/chat/completions` → 实际 `/v1/v1/chat/completions`，真实 Ollama 会 404；P13 未改，登记为遗留。
7. **Windows 后台常驻**：`nohup`/`Start-Process` 会随 shell 退出被回收 → Python `Popen(creationflags=DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP)`。
8. **日志中文乱码**：`JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`。

### 遗留风险

1. P10 桥接的 baseUrl 双 `/v1` 未修，真实 Ollama 需把 `ai.bridge.base-url` 指到不带 `/v1` 的根或修 completionsPath；P13 用桩模型取证。
2. 压缩在独立线程执行，超时 cancel 后底层 HTTP 线程仍可能跑到 Spring AI 重试结束（不影响主对话，但浪费连接）。
3. 会话表未分区，长期运行需按 `updated_at` 归档。
4. 单实例 `@Scheduled` 清理；多实例同时清理只会重复 UPDATE，幂等但浪费。
5. E2E（纯真实模型多轮）待 Ollama 恢复后补验。

### Git

- 提交：P13: Agent会话持久化+多轮记忆隔离+记忆压缩(TTL淘汰/异步落库/开关降级)
- 分支：feature/distributed-agent；main 保持 `b65c475` 未动。

---

## P14 桥接层 URL 拼接修复 + 模型健康探针 + 统一 AI 异常码（2026-11-21）

### 背景与根因

P10 桥接层把 `baseUrl` 原样交给 Spring AI 1.1.2 的 `OpenAiApi.Builder`，其默认 `completionsPath=/v1/chat/completions` 且不裁剪 baseUrl。当配置成 `http://host:11434/v1`（OpenAI 兼容网关常见写法）时实际请求 `/v1/v1/chat/completions`，真实 Ollama 404；P13 已登记为遗留风险。

### 交付物

| # | 交付物 | 落点 |
|---|---|---|
| 1 | OpenAiCompatibleUrlResolver | `backend/ai-bridge/src/main/java/com/rag/bridge/langchain4j/springai/OpenAiCompatibleUrlResolver.java` |
| 2 | ChatModel Builder 改造 | `.../springai/SpringAiModelConfiguration.java`（注入 resolver，显式 set baseUrl/completionsPath/embeddingsPath） |
| 3 | 探针 + 端点 | `.../health/BridgeModelHealthProbe.java`、`ModelProbeResult.java`、`.../web/BridgeController.java`（`GET /internal/bridge/health/model`、`GET /internal/bridge/error-codes`） |
| 4 | 统一异常枚举 | `backend/common-core/src/main/java/com/rag/common/error/{AiErrorCodeEnum,AiErrorCodeException,AiErrorCodeMapper}.java` |
| 5 | 异常翻译升级 | `.../bridge/BridgeExceptionTranslator.java`（统一码前缀 `[code=.. type=.. category=..]`） |
| 6 | Properties/PostProcessor | `.../config/BridgeProperties.java`、`BridgeEnvironmentPostProcessor.java`（url-compat、probe.*） |
| 7 | 单测 | resolver 9 / probe 7 / mapper 9 / translator +2 = **27 新增** |
| 8 | ADR-07 | `docs/adr/ADR-07-bridge-url-fix-and-error-code.md` |

### 门禁核验（2026-11-21，gateway 18180 + 本地 OpenAI 兼容桩 19434，Ollama 停止）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 两种 baseUrl | 通过 | A `base-url=.../v1` → `finalUrl=http://127.0.0.1:19434/v1/chat/completions`（单 `/v1`）、探针 `up code=0 latency=234ms`；B `base-url=http://127.0.0.1:19434` → `v1Stripped=false note=不含版本段补默认 /v1`、探针 `up latency=216ms` |
| ② 健康探针 | 通过 | 正常 up；慢模型 5s + 超时 1500ms → `down code=6101 latency=1514ms HTTP 503`；401 → `code=6102`；兼容关闭下 404 → `code=6103`；探测进行中 `/api/health` 55ms 返回 |
| ③ 统一异常码 | 通过 | `/internal/bridge/error-codes` → `total=21`；`?type=FORBIDDEN` → `mapped={code:6302,category:TOOL}`；工具非法入参审计 `errorType=INVALID_ARGUMENT, sessionId=777` |
| ④ 兼容开关降级 | 通过 | `url-compat.enabled=false` → `finalUrl=/v1/v1/chat/completions`、探针 6103、桩日志 404；恢复 true 后 19ms 变 up |
| ⑤ 存量无回归 | 通过 | 改动仅 `backend/ai-bridge`、`common-core/.../error`、`gateway-service/application.yml`；P11/P12/P13 零改动 |
| ⑥ 单测全绿 | 通过 | `mvn -B -o test`：FILES 84 / TESTS **454** / FAIL 0 / ERR 0（427 + 27） |
| ⑦ 热刷新 | 通过 | `probe.timeout-ms` 1500→60000 后同一慢模型由 6101 变 `up latency=5029ms`；`url-compat`、`probe.enabled` 同样免重启（`Refresh keys changed`） |

### 踩坑

1. Nacos 覆盖不了命令行参数：`--ai.bridge.model.base-url=` 启动时 Nacos 同名键无效，改地址必须重启；热刷新取证选 `probe.*`/`url-compat.*`。
2. `@RefreshScope` 懒重建：日志 `[SpringAiModel] (re)build` 出现在真实调用线程（本例探针线程）。
3. Mockito 不能直接抛受检异常 → 包 `RuntimeException(ConnectException)`。
4. `mvn -pl ai-bridge` 必须带 `-am`，否则本地旧 common-core 缺 `AiErrorCodeMapper`。
5. Windows curl 与 MSYS bash 的 `/tmp` 解析不同，Nacos `content@file` 可能读不到文件而静默失败 → 配置文件放项目内相对路径。
6. Nacos 单机读后写延迟约 1s，复原后需重试/等待再校验。
7. 工具审计分页从 0 开始：`page=0` 才是第一页（P12 既有行为）。

### Git

- 提交：P14: 桥接层URL路径拼接修复+模型健康探针+统一AI异常码(两种baseUrl兼容/探针独立线程/21码映射/5键Nacos热刷新)
- 分支：feature/distributed-agent；main 保持 `b65c475` 未动。

---

## P15 SSE 流式输出标准化 + 断连兜底 + 会话流式审计（2026-11-21）

> 口令：P15 Agent SSE流式输出标准化、分片控速、前端断连自动取消、流式会话审计、多轮流式记忆对齐
> 分支：feature/distributed-agent（基线 `4783cff` → 本次提交）；main 锁定 `b65c475` 未动。

### 目标与落地

在 P10 桥接模型 + P13 会话记忆之上补一条标准流式输出链路，旧 `GET /api/chat/stream`（step/delta/done）完全不动：

1. **协议标准化**：固定 6 个 event（meta/chunk/tool_call/tool_result/completion/error），data 统一含 event/traceId/sessionId/seq/code/type/message/data/timestamp，终态唯一（completion/error/取消互斥，CAS 保证幂等）。
2. **分片节流**：`chunk-size` 达量或 `min-interval-ms` 到点即 flush，结束 flush 余量；关闭节流原样透传。
3. **断连取消**：`SseEmitter.onCompletion/onTimeout/onError → SseDisconnectHandler → SseStreamHandle.cancel → CancelableStreamingChatModel.cancel → Disposable.dispose`，底层推理真正停止。
4. **会话一致性**：`SessionStreamWriter` 三段式（begin 写 USER / commit 仅 completion 写 AI / abort 不写），断连或失败不污染历史。
5. **流式审计**：复用 `agent_tool_audit`（不新增列），toolName=`agent-stream`，errorType=STREAM_STARTED/COMPLETED/INTERRUPTED/FAILED，ok 仅 COMPLETED。
6. **异常统一**：流内错误走 P14 `AiErrorCodeEnum`（如 6105 MODEL_UNAVAILABLE），error 事件携带 code/type/category/retryable/alertLevel/detail。
7. **开关回退**：`ai.agent.stream.enabled=false` 运行期立即生效，新接口返回单条 error（6501）并提示回退旧流式。

### 交付物

| # | 交付物 | 落点 |
|---|---|---|
| 1 | SseStreamEvent / SseStreamPacket | `backend/ai-bridge/src/main/java/com/rag/bridge/langchain4j/stream/` |
| 2 | SseAgentStreamAdapter | 同上（协议装配 + 节流 + 错误分类 `classifyStreamError`） |
| 3 | SseDisconnectHandler | `backend/gateway-service/src/main/java/com/rag/gateway/stream/` |
| 4 | StreamThrottleHelper | ai-bridge stream 包 |
| 5 | 流式审计 | `agent-toolkit/.../audit/{StreamAuditStatus,StreamAuditEvent}.java` + `ToolAuditService.publishStream` |
| 6 | 会话流式写入 | `agent-toolkit/.../session/SessionStreamWriter.java` |
| 7 | SseAgentController | gateway stream 包（`GET /internal/agent/stream/chat`、`/status`） |
| 8 | StreamProperties + PostProcessor | ai-bridge（6 键，order=MIN+26） |
| 9 | 单测 | 40 新增（adapter 7 / throttle 6 / env 5 / 桥接 7 / 审计 5 / writer 6 / 断连 5 / service 5） |
| 10 | ADR-08 | `docs/adr/ADR-08-sse-stream-standard.md` |

### 门禁核验（2026-11-21，Mock 桩 19434 + gateway 18180，Ollama 停止）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 报文标准化 | 通过 | events=[meta,chunk,chunk,chunk,completion]；meta 含 model/temperature/topP/maxTokens/throttle；completion chars=16 |
| ② 节流控速 | 通过 | chunk-size 5 / min-interval 1000 → 5,5,5,1；改回 8/20 → 2,8,6，全程免重启 |
| ③ 断连取消 | 通过 | `[Bridge] 流式订阅已取消 disposed=true` → `[SseStream] 断连取消`；审计 interrupted=1；session 仅 1 条 USER |
| ④ 会话一致性 | 通过 | 正常流 messageCount=2；断连/失败 messageCount=1，日志「本轮 AI 回复不写入会话」 |
| ⑤ 异常码透传 | 通过 | error code=6105 type=MODEL_UNAVAILABLE，detail 保留原始上下文；审计 STREAM_FAILED |
| ⑥ 存量无回归 | 通过 | 全量测试 FILES=91 TESTS=**494** FAIL=0 ERR=0（454 + 40） |
| ⑦ 热刷新/开关 | 通过 | enabled=false → 6501；enabled=true → 同 pid 恢复 meta/chunk/completion；chunk-size 热生效 |

### 踩坑

1. **YAML 重复顶层键静默失效**：Nacos 配置里再加一个 `ai:` 顶层节点会被 Spring YAML 丢弃（P15 中 `ai.bridge.fallback.enabled=false` 曾完全不生效），必须合并进同一 `ai:`。
2. **`@ConditionalOnProperty` 只在启动生效**：总开关的运行期判定必须写在 Controller/Service，否则热关闭无效。
3. **单例 Bean 保存取消状态是致命错误**：cancelled/Disposable 做成实例字段会导致一次断连后所有后续流只剩 meta；改为每次调用新建 `StreamContext`，并补回归单测。
4. **SseEmitter 返回类型不能改 `ResponseEntity<?>`**：触发 `HttpMessageNotWritableException: No converter for [class SseEmitter]`，必须 `ResponseEntity<SseEmitter>`。
5. **异常码漏判**：`WebClientResponseException` 5xx 子类 simpleName 是 `InternalServerError`，P14 按 simpleName 判 HTTP 会落到 6199；已改全限定名 + 流内 cause 下钻。
6. **fallback=true 掩盖 error 事件**：降级走原生 Spring AI 时 500 触发指数退避，数十秒无 completion 无 error；验证异常码前先关 fallback。
7. **fat jar repackage 可能不刷新**：改 ai-bridge 后必须 `mvn -pl ai-bridge -am install` + 删旧 jar 重打包，并用 zipfile 校验内嵌 class。
8. **mvn 管道取退出码**：`mvn ... | tail` 后的 `$?` 是 tail 的，必须 `mvn ... > log 2>&1; echo $?`。

### Git

- 提交：P15: SSE流式输出标准化+断连自动取消+流式审计(6事件协议/分片节流/Mock单测/6键Nacos热刷新)
- 分支：feature/distributed-agent；main 保持 `b65c475` 未动；测试基线 **494**（454 + 40）。

## P16 新旧流双路由灰度 + 前端 SSE SDK + 调试面板 + 压测（2026-11-22）

> 口令：P16 SSE新流式协议前端适配、新旧流双路由兼容、trace链路可视化调试面板、流式压测脚本
> 分支：feature/distributed-agent（基线 `8705307` → 本次提交）；main 锁定 `b65c475` 未动。

### 目标与落地

P15 之后新流（`/internal/agent/stream/chat`）已标准化，但缺灰度、缺前端适配、缺观测、缺压测。P16 补齐「最后一公里」，且不动 P15 桥接核心、不动旧接口代码：

1. **双路由灰度**：`StreamLegacyRouteFilter`（`@Order(MIN+20)`，精确匹配 `/api/chat/stream`）在 `ai.agent.stream.legacy-route.enabled=false` 时直接 503 + `code=6501` + `data.fallback`；新流不受影响，两路互不干扰。
2. **前端 SDK**：`frontend/src/utils/agentStreamClient.ts`——6 事件解析、seq 校验、traceId 透传、空闲超时、断线一次重连、错误码原样透传，`start()` 永不抛终态异常。
3. **调试面板**：`StreamDebugRecorder` 以装饰器方式挂在 `SseStreamSink` 上做旁路采样，暴露 `/internal/stream-debug/{status,list,detail,clear}`；页面 `frontend/debug/stream-debug.html` 用 `fetch` 流式读（`EventSource` 带不了鉴权头）。
4. **压测脚本**：`scripts/stream-stress-test.ps1` 覆盖并发 / 主动断连 / Nacos 热切换，`-Mode all` 7/7 PASS。
5. **附带修复**：P5-B `SentinelGatewayFilter` 与 spring-cloud-alibaba `SentinelWebInterceptor` 对旧 SSE **双重计数**，导致 `count=1` 规则 100% 429；`spring.cloud.sentinel.filter.enabled: false` 后恢复。

### 交付物

| # | 交付物 | 落点 |
|---|---|---|
| 1 | 双路由兼容过滤器 | `backend/gateway-service/src/main/java/com/rag/gateway/stream/StreamLegacyRouteFilter.java` |
| 2 | 调试录制器 / 控制器 | 同包 `StreamDebugRecorder.java`、`StreamDebugController.java` |
| 3 | 前端 SSE SDK + 用例 | `frontend/src/utils/agentStreamClient.ts`、`frontend/test/agentStreamClient.test.mjs` |
| 4 | 调试页面 | `frontend/debug/stream-debug.html` |
| 5 | 压测脚本 | `scripts/stream-stress-test.ps1` |
| 6 | 配置类 + PostProcessor | ai-bridge `StreamRouteProperties.java`、`StreamEnvironmentPostProcessor.java`（+6 键） |
| 7 | ADR-09 | `docs/adr/ADR-09-stream-legacy-compat.md` |
| 8 | 文档 | ADR-09 + `docs/nacos-container-guide.md` §20 + 本文件 |

### 门禁核验（2026-11-22，Ollama 真实模型 qwen3-8b + gateway 18180）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 双路由共存 | 通过 | `legacy-route=false` → 旧接口 503 body code=6501 + fallback；恢复 true → 200 text/event-stream（同 pid，未重启）；新流全程正常 |
| ② 前端 SDK | 通过 | `cd frontend && node --test` → 13 pass / 0 fail；真实链路连跑 3 次 completed、chunks 10/12/5、seqAnomalies 0、retries 0、firstEventMs 37–39ms |
| ③ 调试面板 | 通过 | `/list`、`/detail/{traceId}` 返回事件序列/节流间隔/审计状态；断连 trace `auditStatus=INTERRUPTED`；`debug.enabled=false` → 端点全 403 code=6501 |
| ④ Nacos 热刷新 | 通过 | legacy-route 503↔200、debug 403↔200、stress.max-concurrency 3↔8 全部免重启（2–3s 生效） |
| ⑤ Ollama 真实 E2E | 通过 | `meta seq1 → chunk seq2..12 → completion seq13`（reply 51 字），会话 USER+AI 两条；断连会话仅 USER 一条，审计 INTERRUPTED |
| ⑥ 全量回归 | 通过 | `mvn -B -o test` FILES=94 TESTS=**513** FAIL=0 ERR=0（494 + 19）；前端 13 用例全绿 |
| ⑦ 异常对齐 | 通过 | 不存在会话 → error `6401/SESSION_NOT_FOUND`，SDK 透传 code/retryable/alertLevel/category |

压测 `-Mode all` 终态 7/7 PASS（69s）：并发 3/3 completed、断连 811ms 且审计 INTERRUPTED、热切换 503↔200、Nacos 复原 252 字节 sha1 一致。

### 踩坑

1. **新流会话来源**：必须 `POST /internal/session`（P13 `agent_session`）；旧 `POST /api/sessions` 建的是 chat 会话表，拿去请求新流直接 `error:会话不存在`。
2. **热切换判据**：必须轮询 `/internal/stream-debug/status`（最长 12s），固定 sleep 1.5s 读到旧值会误判「开关失效」。
3. **断连审计时点**：服务端只在「下一次向已断连接写分片」时回调 `onCancelled`，冷启动首片 4–5s，断言需轮询最长 20s。
4. **Sentinel 双重计数**：`sentinel.filter.enabled=false` 改的是 yml，必须重打包 gateway 才进 fat jar；重打包前先杀占用 `target/*.jar` 的 java。
5. **旧接口契约**：`GET /api/chat/stream?sessionId=&message=`，且同步跑完 RAG+模型才回头，客户端超时 ≥90s。
6. **常驻进程**：`ops_bash` 里 `nohup ... &` 会随 run_code 结束被回收，用 Python `subprocess.Popen(DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP)`。
7. **SDK 偶发传输中断**：首轮实跑出现一次 status=transport（2 分片后中断 + 一次重连，服务端同 trace 两条流），后续 3 次未复现，已登记遗留风险。

### Git

- 提交：P16: SSE新旧流双路由灰度+前端订阅SDK+流式调试面板+压测脚本(Sentinel双计数修复)
- 分支：feature/distributed-agent；main 保持 `b65c475` 未动；测试基线 **513**（494 + 19）+ 前端 13 用例。


## P17 知识库文档异步导入流水线（2026-11-22）

> 分支 feature/distributed-agent；基线 P16 `12a4eee`；main 保持 `b65c475` 未动；测试基线 **565**（513 + 52）。

### 1. 目标与结论

把「上传即同步向量化」重构为「同步受理 + MQ 异步流水线」：上传只做鉴权/校验/MinIO 落盘/入队，解析→切片→向量化→入库在消费者线程完成，状态可查、失败可重试、耗尽进死信可人工重推。门禁①–⑦全部通过（明细见 `docs/adr/ADR-10-kb-async-import-pipeline.md` §10）。

### 2. 落地清单

- 新模块 `backend/rag-kb`（包根 `com.rag.kb`）：`config/{ImportProperties,ImportEnvironmentPostProcessor,KbImportConfiguration}`、`entity/{KbSpaceEntity,KbImportTaskEntity,ImportTaskStatus}`、`repository/*`、`mq/{KbImportMqConstants,ImportTaskMessage,consumer/ImportDocumentConsumer}`、`pipeline/{KbImportPipelineService,ImportTaskProcessor,ImportTaskQueryService,ImportRetryPolicy,ImportExceptionClassifier,ImportResult,ImportNonRetryableException,KbAccessDeniedException}`、`pipeline/aspect/{RequireKbOwner,KbSpaceGuard,KbImportPermissionAspect}`、`pipeline/audit/ImportAuditPublisher`、`pipeline/dto/ImportTaskVO`。
- gateway：`com/rag/gateway/kb/{KbImportController,KbImportExceptionHandler}`，`GatewayApplication` 四处扫描包（component/entity/repository/properties）追加 `com.rag.kb*`。
- agent-toolkit：`audit/ImportAuditStatus`（10 类导入事件）。
- 迁移：`V8__kb_import_task.sql` + `init/mysql/init.sql` 同步两表。
- 配置：gateway `application.yml` 末尾 `ai.kb.import` 12 键。
- 单测：`backend/rag-kb/src/test/java/com/rag/kb/**` 10 文件 52 用例。

### 3. 关键接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/kb/import/upload` | multipart `files`（+ 可选 `kbId`/`title`），返回逐文件任务 |
| GET | `/api/kb/import/tasks` | 分页 + `kbId/status/traceId` 过滤；非 ADMIN 强制本人（`scope=SELF`） |
| GET | `/api/kb/import/tasks/{taskId}` | 详情（状态/错误/重试次数/分片数/docId） |
| POST | `/api/kb/import/retry/{taskId}` | 仅 `DEAD` 可重推，重置 retryCount |
| GET | `/api/kb/import/status` | 开关与生效参数快照 + 活跃/总任务数 |

### 4. 实测证据（2026-11-22，gateway 18180 + 真实 Ollama bge-m3）

- ① task1：UPLOADED → PARSING(49ms) → CHUNKING(226ms) → EMBEDDING(250ms) → SUCCESS(7134ms)，docId=163、chunkTotal=1；检索 top3 首位 `163:0(both,0.0328)`，问答命中「600/400 元」。
- ② 损坏 PDF → FAILED/PARSE_FAILED/retry=0（不进 MQ）；停 Ollama → RETRY(6000ms) → DEAD(BIZ_5003, retry=2)，`rag.kb.import.dlq=1` 保留。
- ③ `/tasks`、`/tasks/4` 返回全字段；Ollama 恢复后 `POST /retry/4` → DEAD→UPLOADED→SUCCESS docId=166。
- ④ bob：读 alice 任务 403/1003、传 kb-alice 403、重推 403；传 kb-bob 200；列表 scope=SELF total=0；审计 DENIED 6 条。
- ⑤ 白名单/文件上限(clamp 1024)/批量=1/并发=1/死信开关 false 全部免重启生效，pid 28932 未变。
- ⑥ `mvn -B -o test` → 565/0/0/104 文件；`scripts/e2e-demo.ps1`（pwsh 7）10/10；新流 SSE meta×1 + chunk×66 + completion×1。
- ⑦ `agent_tool_audit` 中 `tool_name='kb-import'`：UPLOADED 8、PARSING 11、CHUNKED 10、EMBEDDED 5、SUCCESS 5、RETRY 3、DEAD 1、RETRY_REPUSH 1、FAILED 4、DENIED 6。

### 5. 踩坑（可复用）

1. 包名 `com.rag.kb.import` 非法（`import` 是关键字）→ `com.rag.kb.pipeline`。
2. gateway 全局 `exclude RabbitAutoConfiguration` → 必须自建 `EnableRabbit` + `RabbitAdmin`，否则队列永不声明、`RabbitListener` 不生效。
3. `KbImportExceptionHandler` 被 `GlobalExceptionHandler` 抢先 → `Order(HIGHEST_PRECEDENCE)` 才拿到 403。
4. `RabbitListener(autoStartup=...)` 占位符要指向配置键，写死 true 会让热开关失效。
5. 异常分类必须扫全 cause 链：只看最内层会把「损坏文件包 IOException」误判为可重试。
6. `MinioClient.getObject` 返回 `GetObjectResponse`（非 InputStream）；`convertAndSend` 4 参 Mockito 需 `any(MessagePostProcessor.class)`。
7. `MethodSignature.getParameterNames()` 依赖 `-parameters`，父 POM 未开 → rag-kb 单独开。
8. Nacos YAML 顶层 `ai:` 重复会静默丢弃 → 下发必须合并进同一棵树。

### 6. 回滚

- 即时：`ai.kb.import.enabled=false`（入口 503）或 `listener-auto-startup=false`（停止消费）。
- 配置：`scripts/rag-retrieval-mode.ps1 -Mode reset` / P17 受管块 reset（`rag-gateway.yaml` 回 252 字节）。
- 代码：`git revert <P17 commit>` → 回 P16 `12a4eee`；V8 两表可保留，队列按需 purge。

### 7. 遗留风险

1. `mq-enabled`/`listener-auto-startup` 因 `ConditionalOnProperty` 仍需重启（其余 10 键热生效）。
2. 同步降级模式（`mq-enabled=false`）无重试/无死信，且占用 HTTP 线程。
3. DLQ 无自动清理与可视化面板，长时间运行需人工巡检 `rabbitmqctl list_queues`。
4. 失败任务不自动回收 MinIO 对象（保留原文件便于重推），需按 `object_name` 定期清理策略。
5. `max-concurrent-tasks` 为 DB ACTIVE 计数，多 gateway 实例并发下发时存在轻微竞态。

## P18 知识库文档回收站 + 版本快照 + 双索引原子清理（2026-11-22）

> 口令：P18 知识库文档删除、软删除回收站、文档版本快照、Milvus+BM25 分片原子清理、删除审计、权限切面、过期自动清理
> 分支：`feature/distributed-agent`（基线 `44909cc` → 本次提交）；main 保持 `b65c475`
> 详细设计：`docs/adr/ADR-11-kb-recycle-snapshot.md`；配置：`docs/nacos-container-guide.md` §22

### 1. 交付物清单

| # | 交付物 | 落点 |
|---|---|---|
| 1 | Flyway 迁移 | `backend/gateway-service/src/main/resources/db/migration/V9__kb_doc_snapshot_recycle.sql` |
| 2 | 回收站/版本 Controller | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbDocRecycleController.java` |
| 3 | 回收站主服务 + 快照服务 | `backend/rag-kb/src/main/java/com/rag/kb/recycle/{KbDocRecycleService,KbDocSnapshotService}.java` |
| 4 | 双索引原子清理 | `backend/rag-kb/src/main/java/com/rag/kb/index/DualIndexCleaner.java` |
| 5 | TTL 调度 | `backend/rag-kb/src/main/java/com/rag/kb/schedule/KbRecycleCleanJob.java` |
| 6 | 权限切面 | `recycle/aspect/{RequireKbDocOwner,KbDocPermissionAspect}.java`（复用 `KbSpaceGuard`） |
| 7 | 审计 | `ImportAuditStatus` +7 事件；`recycle/audit/RecycleAuditPublisher.java` |
| 8 | 配置 | `config/{RecycleProperties,RecycleEnvironmentPostProcessor}.java` |
| 9 | 单测 45 例 | `backend/rag-kb/src/test/java/com/rag/kb/{config,index,recycle,schedule}` |
| 10 | ADR | `docs/adr/ADR-11-kb-recycle-snapshot.md` |
| 11 | 文档 | 本文件 + `docs/nacos-container-guide.md` §22 |

### 2. 关键设计

- **软删**：`POST /api/kb/recycle/{docId}` → `DocService.softDelete`（P3 语义：软删即清 Milvus+BM25）→ `clean_state=CLEAN` + 审计 `RECYCLED`；失败则 `CLEAN_FAILED` + 审计 `CLEAN_FAILED` 并上抛。
- **硬删**：`DELETE /api/kb/recycle/{docId}` → 必须先入回收站 → `DualIndexCleaner.clean`（两路都尝试、成对判定）→ 失败 `CLEAN_FAILED` 且**不删元数据**；成功 → 快照清理 → `DocService.purge(docId, null)` → 审计 `PURGED`。
- **快照**：`capture` copyObject 到 `{kbId}/{docId}/snapshots/v{ver}-{ts}/{file}`，超 `max-snapshots` 删最旧；`rollback` 先 capture 当前版本，再 `materialize` + `pipeline.submitExisting(targetDocId)` 走 P17 增量向量化。
- **TTL**：`KbRecycleCleanJob` 固定延迟调度 + Redis 锁串行 + `max-batch` 限批，每轮「到期硬删 + CLEAN_FAILED 修复」。
- **权限**：`@RequireKbDocOwner` 按参数名取 `docId/kbId/userId`，owner 或 ADMIN 放行，跨库 403。
- **导入中禁删**：`status=PROCESSING` 或 `kb_import_task` 处于 ACTIVE 状态集 → `BAD_REQUEST`。

### 3. 门禁实测（2026-11-22，gateway 单进程 18180 + 真实 Ollama bge-m3）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 软删&回收站 | ✅ | doc 174 软删后 BM25 8→7、检索 `命中4片 docIds=[171, 168, 165]` 不再含 174；恢复后 `命中5片 docIds=[174, 171, 168, 165]`；回收站 `kb-alice total=1` / `kb-bob total=0` |
| ② 双索引原子清理 | ✅ | 断 Milvus（`rag.milvus.uri=http://127.0.0.1:1`）→ 硬删 `code=2010`、`cleanState=CLEAN_FAILED`、文档仍在回收站；日志「Milvus 清理失败 + BM25 清理成功」成对；恢复后 `clean-retry` 成功 → 再删成功 |
| ③ 快照&回滚 | ✅ | overwrite 生成 v1 快照 → rollback 先 capture v2 再回滚 v1，task 13 SUCCESS，Milvus 内容回到 `P18-RECYCLE-7777`；`max-snapshots=1` 热生效后旧快照被修剪 |
| ④ TTL 自动清理 | ✅ | `ttl-seconds=604800 / max-batch=1 / clean-fixed-delay-ms=5000` 免重启生效；doc 176 到期后被 `scheduling-1` 自动硬删（DB 行 0、Milvus 0、BM25 11 行、MinIO 源对象消失、审计 `PURGED system`）；`clean-enabled=false` 后过期文档 14s 内不被清理 |
| ⑤ 权限隔离 | ✅ | bob 对 doc 174 的软删/恢复/硬删/重试/快照列表全部 `403 code=1003`；alice 跨库 `kb-bob` 同样 403；审计 6 条 `DENIED` |
| ⑥ 热刷新&回归 | ✅ | 6/9 键热生效（initial-delay 需重启）；`mvn -B -o test` = 111 文件 / **610 用例全绿**；导入、检索、SSE（`meta 1 / chunk 47 / completion 1`）无回归 |
| ⑦ 审计完整 | ✅ | `kb-recycle` 事件统计 PURGED 53 / DENIED 6 / RECYCLED 4 / SNAPSHOT_CREATED 3 / RESTORED 1 / SNAPSHOT_ROLLBACK 1 / CLEAN_FAILED 1 / CLEAN_RETRY 1；traceId `kb-recycle-`/`kb-overwrite-`/`kb-rollback-`/`kb-ttl-purge-` 贯穿 |

### 4. 接口一览

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/kb/recycle/{docId}?kbId=` | 移入回收站 |
| GET | `/api/kb/recycle?kbId=&page=&size=` | 回收站分页（ADMIN 全量 / 普通用户本人） |
| POST | `/api/kb/recycle/{docId}/restore` | 恢复 |
| DELETE | `/api/kb/recycle/{docId}` | 彻底删除（双索引成对清理） |
| POST | `/api/kb/recycle/{docId}/clean-retry` | 索引清理重试 |
| GET | `/api/kb/recycle/status` | 9 键生效值 + 计数 |
| GET | `/api/kb/docs/{docId}/snapshots` | 快照列表 |
| POST | `/api/kb/docs/{docId}/overwrite` | 覆盖上传（先快照） |
| POST | `/api/kb/docs/{docId}/snapshots/{snapshotId}/rollback` | 回滚到指定快照 |

### 5. 踩坑

1. `ToolCallRecord` 末位 `timestamp` 是 `long`，传 `LocalDateTime.now()` 编译失败；
2. `ImportTaskVO` 是 record，取任务号用 `task.taskId()`；
3. `mvn -pl rag-kb test` 会用旧 `common-core` jar → 必须 `-am`；
4. `@Component + @Bean` 双装配 `@Aspect` 会双重代理 → `KbDocPermissionAspect` 只 `@Bean`；
5. Milvus 删除有秒级可见性延迟，计数断言需重试；
6. 断 Milvus 后 gRPC 打 `ManagedChannelOrphanWrapper` ERROR（`Previous channel … was not shutdown properly`）属噪音；
7. 中文文件名进 MinIO 被 sanitize 成下划线（既有行为）。

### 6. 回滚

- 即时：`ai.kb.recycle.enabled=false`（写接口 503）+ `ai.kb.recycle.clean-enabled=false`（停止自动清理）。
- 配置：`scripts/rag-retrieval-mode.ps1 -Mode reset` / P18 受管块 reset（`rag-gateway.yaml` 回 252 字节）。
- 代码：`git revert <P18 commit>` → 回 P17 `44909cc`；V9 表与新增列可保留（`clean_state` 有默认值）。
- 索引补偿：用 `kb_doc_snapshot.object_name` 重推 P17 导入任务。

### 7. 遗留风险

1. 软删语义延续 P3「软删即清索引」，与门禁②「软删仅标记」表述有差异（更强的清理语义，已在 ADR-11 §3 说明）。
2. 快照只保留文件，回滚需重跑一次向量化（大文档有耗时）。
3. TTL 首轮默认参数（7 天/50 篇）会立即清理历史过期回收站数据——首次上线需评估存量。
4. `clean-initial-delay-ms` 仅启动生效；`clean-fixed-delay-ms` 的 `@Scheduled` 周期在启动时固定，热刷新只影响 `/status` 展示值。
5. 回收站列表按 `deleted_at DESC` 分页，无全文搜索与批量操作。
6. `kb_id` 对 P17 之前的历史文档为空，按 `kb-{owner}` 兜底判定归属。


## P19 知识库空间 RBAC + 配额 + 审计（2026-11-22）

### 交付内容

| 层 | 落点 |
|---|---|
| 迁移 | `backend/gateway-service/src/main/resources/db/migration/V10__kb_space_member_rbac.sql`（+ `init/mysql/init.sql` 同步两表） |
| 角色/鉴权 | `backend/rag-kb/src/main/java/com/rag/kb/space/rbac/{KbRole,KbRbacService}.java`、`space/aspect/{RequireKbRole,KbRbacAspect}.java` |
| 空间/配额 | `space/KbSpaceService.java`、`space/KbQuotaService.java`、`space/metric/{KbSpaceUsage,KbSpaceMetricCollector}.java` |
| 审计 | `space/audit/{SpaceAuditEvent,SpaceAuditPublisher}.java`（`tool_name=kb-space`） |
| 配置 | `config/{KbSpaceProperties,KbSpaceEnvironmentPostProcessor,KbSpaceConfiguration}.java`（12 键，order=MIN+32） |
| 端点 | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbSpaceMemberController.java`（`/api/kb/spaces/**`） |
| 存量改造 | `KbImportPermissionAspect`/`KbDocPermissionAspect` 重载构造器委派 RBAC；`KbImportPipelineService`/`KbDocRecycleService` 加注解与配额 hook；`ErrorCode` +5 码（2011–2015）；`DocumentRepository` +3 查询 |
| 测试 | 8 类 71 例：`rag-kb/space/{KbSpaceServiceTest,KbRbacAspectTest,metric/KbSpaceMetricCollectorTest,rbac/*,config/KbSpacePropertiesTest}` + `gateway-service/kb/KbSpaceMemberControllerTest` |
| 文档 | `docs/adr/ADR-12-kb-space-rbac-quota.md`、`docs/nacos-container-guide.md` §23 |

### 门禁实测（gateway 18180 单进程 + 真实 Ollama bge-m3，2026-11-22）

- ① 生命周期：`kb-alice-bd0e6a` 创建→编辑→上传 doc 179→有文档时删除被拦 `2015 空间内存在 1 篇未删除文档`→停用后上传 403「空间已停用，禁止写操作」→启用→doc 179 进回收站→删空间 `status=DELETED`（文档仍留回收站）。
- ② RBAC：READER 读 200 / 写全 403；EDITOR 上传 SUCCESS / 删文档 403；ADMIN 删文档与改配额 200、删空间 403、自授 ADMIN 403、改 OWNER 角色 `2014`；跨空间 403「无成员身份」；V10 迁移后 `kb_space_member` 存量 owner 均 OWNER。
- ③ 配额：doc 上限 2 时第二次上传 `2011 空间文档数配额已满（上限 2，当前 2，本次 +1）`，上调后放行；存储上限 1024B、切片上限 1 同样 `2011`；指标对齐 documents=4=DB 未删行、chunks=5=Milvus 行数、storageBytes=17469=MinIO 前缀合计。
- ④ 收敛：13 处 `@RequireKbRole` 覆盖导入/重推/回收站/快照/回滚/空间管理；READER 重推死信 403、EDITOR 重推 DEAD→SUCCESS；覆盖上传生成快照 v1，回滚再生成 v2（reason=ROLLBACK）；`rbac-enabled=false` 回旧文案「仅空间所有者或管理员可操作该知识库」。
- ⑤ 灰度：`disabled-spaces=[kb-alice-c019c7]` 7s 生效（写 403 / 读 200）；`read-allowed-when-disabled=false` 读也 403；复原后恢复。
- ⑥ 回归：`mvn -B -o test` FILES 119 / TESTS **681** / FAIL 0；E2E 10/10；SSE meta1+chunk81+completion1；工具 daysBetween=30；检索 `重排完成 rerank=bge-m3 候选7片`。
- ⑦ 审计：`/internal/tool-audit/list?toolName=kb-space` total=51（SPACE_DENIED 23、ROLE_CHANGED 5、QUOTA_UPDATED 6、QUOTA_EXCEEDED 3、OWNER_MIGRATED 3、SPACE_CREATED 3、SPACE_UPDATED 2、MEMBER_ADDED 2、MEMBER_REMOVED 1、SPACE_DELETED 1、SPACE_ENABLED 1、SPACE_DISABLED 1）。

### 踩坑

1. **Nacos 删键不回落默认值**：环境里消失的键在 `@ConfigurationProperties` 重绑定时保留旧值，复原必须显式下发默认值或重启（本次 `read-allowed-when-disabled=false` 滞留导致读一直 403）。
2. **Nacos YAML 重复顶层 `ai:` 被静默丢弃**：每次发布必须从 252 字节基线整块拼装，不能追加第二段。
3. **旧切面加注解会双校验**：`KbRbacAspect` 对同时带 `@RequireKbOwner`/`@RequireKbDocOwner` 的方法直接放行，由旧切面内部委派，避免两次 DENIED 审计。
4. **`@Aspect` 不可既 `@Component` 又 `@Bean`**：`KbRbacAspect` 只在 `KbSpaceConfiguration` 以 `@Bean` 装配。
5. **Mockito 基本类型**：`countByKbId` 返回 `long`，`thenReturn(1)` 编译失败，必须 `1L`；视图 `memberCount` 是 `Long`。
6. **Mock 要精确匹配 traceId**：`rbac.require(...,traceId)` 的 stub 不匹配会返回 null → service NPE。
7. **覆盖上传后立刻回滚 1001**（覆盖任务进行中守卫），稍后重试成功。
8. **`docker exec mysql -e` 在 MSYS 被吞参数** → SQL 写文件后 `docker exec -i ... --table < logs/qNN.sql`。
9. **中文输出需 `PYTHONIOENCODING=utf-8`**，否则回执/日志乱码。
10. **会话 VO 字段是 `data.id`**（不是 sessionId）。

### 回滚

- 灰度：`ai.kb.space.rbac-enabled=false` / `quota-enabled=false` / `enabled=false`（均免重启）；
- 配置：`scripts/rag-retrieval-mode.ps1 -Mode reset`（rag-gateway.yaml 回 252 字节基线 sha1 `e7b743cd35e3`）；
- 代码：`git revert <P19 commit>` → 回 P18 基线 `1cde06e`，V10 表保留（旧代码忽略成员表，`kb_space.status` 有默认值）。

### 遗留

1. 导入任务列表仍走 P17 `KbSpaceGuard`（停用空间 + 只读关闭时任务列表仍可读）；
2. 配额判定为受理时快照，并发无锁可瞬时超限；
3. 存储指标依赖 MinIO 列举，与 task-fallback 在对象被手工删除时短暂不一致；
4. `allow-platform-admin=false` 后运维需先把自己加为成员；
5. 被移除成员的在跑导入任务不会中断；
6. V10 建表在 gateway-service 迁移目录（单进程口径）。
---

## P20 混合检索多级缓存（L1 Caffeine + L2 Redis）+ 精准失效 + 预热 + 命中率观测（2026-11-22）

> 分支 feature/distributed-agent；基线 P19 `4dfba8d`；main 保持 `b65c475` 未动。

### 落点

| 层 | 落点 |
|---|---|
| 装饰器/切面 | `backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/{RetrievalCacheDecorator,RetrievalCacheAspect,RetrievalCacheKeyGenerator,RetrievalCacheEntry,RetrievalCacheCodec,ChunkContentHydrator}.java` |
| L1/L2 | `.../cache/impl/{CaffeineLocalCache,RedisDistributedCache}.java`、`.../cache/store/{CacheStringStore,RedisStringStore,InMemoryCacheStringStore}.java` |
| 失效 | `.../cache/event/{RetrievalCacheInvalidEvent,CacheInvalidationPublisher}.java`、`.../cache/consumer/CacheInvalidConsumer.java`、`.../cache/RetrievalCacheMqConstants.java` |
| 预热 | `.../cache/preheat/RetrievalPreheatService.java` |
| 指标/审计 | `.../cache/metric/RetrievalCacheMetrics.java`、`.../cache/audit/CacheAuditPublisher.java` |
| 配置 | `backend/rag-kb/src/main/java/com/rag/kb/config/{RetrievalCacheProperties,RetrievalCacheEnvironmentPostProcessor,RetrievalCacheConfiguration}.java`（18 键，order=MIN+34） |
| 端点 | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbRetrievalCacheController.java`（`/api/kb/retrieval-cache/**`） |
| 存量 API 扩展 | `Bm25Index.chunkOf`、`MilvusVectorStore.queryChunksByDocIds`、`DocumentRepository.findDistinctKbIdsByDocIdIn/findDocIdsByKbIdAndDeletedAtIsNull` |
| 失效埋点 | `KbDocRecycleService`（覆盖/回滚/软删/恢复/硬删）、`ImportTaskProcessor`（导入成功）、`KbSpaceService`（停用/删除空间） |
| 测试 | 8 类 47 例：`rag-kb/src/test/java/com/rag/kb/retrieval/cache/{RetrievalCacheKeyGeneratorTest,CaffeineLocalCacheTest,RedisDistributedCacheTest,RetrievalCacheDecoratorTest,RetrievalPreheatServiceTest,CacheInvalidationPublisherTest,RetrievalCacheCodecTest}` |
| 文档 | `docs/adr/ADR-13-kb-retrieval-cache.md`、`docs/nacos-container-guide.md` §24 |

### 门禁实测（gateway 18180 单进程 + 真实 Ollama bge-m3，2026-11-22）

- ① 命中隔离：首次 `未命中已回源并写缓存 key=kb:retrieval:v1:multi-72ea2c6e:f76bc54f8303:8f768df0b5e7e950:a25b01934fac 片数=5 检索6038ms` → 二次 `L1 命中 ... 耗时88ms`；Nacos `rag.retrieval.vector.top-k` 20→6 → paramSig `f76bc54f8303`→`2e66176ddd21`（换 key 不命中）；bob 同问句 key 为 `...:kb-alice-c019c7:...:e41c48127340`，未复用 alice 缓存。
- ② 自动失效：覆盖上传 `失效事件已入队 reason=DOC_OVERWRITE` → `文档级失效 scope=kb-alice docId=157 L1=1 L2=1` → 再查 `未命中已回源 ... 检索490ms`；回收站 `DOC_RECYCLED L1=1 L2=1`、恢复 `DOC_RESTORED`、快照回滚 `DOC_ROLLBACK`、导入成功 `IMPORT_SUCCESS`、空间停用 `SPACE_DISABLED → 空间级失效 ... 文档级补充 L1=1 L2=1（空间文档 2 篇）`。
- ③ 多级联动：L1 TTL 过期后 `L2 命中 41ms`；重启进程后先 `L2 命中 90ms` 再 `L1 命中 11ms`；`l1-enabled=false` → `L2 命中 2ms`；`l1-enabled=false + l2-enabled=false` → `未命中已回源（L1/L2 均已关闭，未写缓存） 检索379ms`。
- ④ 预热：`POST /preheat?kbId=kb-alice` body 2 问句 → `taskId=ph-c20b15f2 total=2 visibleDocs=2` → `state=DONE done=2 ok=2 fail=0`；metrics `preheatSuccess=2`；重复预热同空间同问句 → `L1 命中 ... 耗时1ms`。
- ⑤ 指标/管理：`/status` 返回 `l1Hits/l2Hits/misses/skipped/writes/invalidations/hitRate`（实测 0.3 → 1.0）；`/invalidate?kbId=kb-alice-c019c7` → `removedKeys=2`；`/invalidate-all` → `removedKeys=14` 且 Redis 剩余 `kb:retrieval:v1:*` = 0；READER 调 invalidate/preheat → `code=1003 需要 ADMIN，当前 READER`，非平台管理员调 invalidate-all → `1003 清空全局检索缓存需要平台管理员权限`。
- ⑥ 灰度/回归：热生效 `skipped 0→2`（长 query > `long-query-max-chars=10` + 黑名单「报销标准是什么？」）；`max-result-size=1` 时同 query 两次 `misses 1→3`、`skipped 2→4`、`writes` 不变（超大结果不缓存）；`enabled=false` → 管理接口 503 code 9999、chat 200 且无任何 `[RetrievalCache]` 日志、计数不变；`mvn -B -o test` FILES 126 / TESTS **728** / FAIL 0；E2E 10/10（首轮天气用例因 Open-Meteo 外部服务瞬时不可达 FAIL，重跑 10/10）。
- ⑦ 审计：`/internal/tool-audit/list?toolName=kb-retrieval-cache` total=6：INVALIDATE_ALL（`清空全局缓存 removedKeys=14`）、INVALIDATE_SPACE（`removedKeys=2`）、PREHEAT_SUBMIT×3、PREHEAT_FAILED（空空间 kb-bob），均含 kbId + traceId。

### 踩坑

1. **倒排按 (scope,docId) 分片 → 失效永远 0 条**：缓存 key 的 scope 是多空间 `multi-xxxx`，事件带的是文档所属空间 `kb-alice`；改成全局 `docId` 倒排 + 空间级逐文档补清后才生效（`L1=1 L2=1`）。
2. **RabbitTemplate / MessageConverter 二义**：P20 新增 `kbCacheRabbitTemplate`、`kbCacheMessageConverter` 后，P17 `ImportDocumentConsumer` 与 `KbImportPipelineService` 按类型注入失败；必须给 P17/P20 各自的模板与转换器加 `@Qualifier`。
3. **预热线程池二义**：注入 `AsyncTaskExecutor` 若不加 `@Qualifier("approvalExecutor")` 会报 `found 2: approvalExecutor,taskScheduler`。
4. **默认 `cache-reranked` 写成 false** → P8 默认 rerank=true 时装饰器一律跳过，缓存形同关闭；yml 默认必须为 true 与属性默认一致。
5. **预热 key 与多空间用户不匹配**：预热用「空间全部未删文档」做可见集，多空间用户可见集不同 → 不同 key；命中只对单空间用户成立（实测 bob 的 visibleHash 与全集不同）。
6. **`@Aspect` 只能 `@Bean` 装配**（`RetrievalCacheConfiguration.retrievalCacheAspect`），`@Component`+`@Bean` 会双代理。
7. **Nacos 传中文**：命令行 argv 编码会坏，必须「UTF-8 文件整块 publish + 回读校验」；控制台显示乱码不代表存储乱码（`'报销' in content` 判定）。
8. **P17/P18 yml 缩进缺陷**：`ai:` 下 `kb:` 写成 4 空格导致 `ai.kb.*` 从未从 yml 生效（此前全靠 EPP 默认值兜住），P20 一并修正为 2 空格。
9. **gateway fat jar 需先 `install` rag-kb**：否则内嵌旧 rag-kb 缺新类；重打包前先杀占用 target jar 的 java。

### 回滚

- 灰度（优先）：`ai.kb.retrieval.cache.enabled=false` → 装饰器 bypass，检索回 P19（免重启，已实测）；
- 单层：`l1-enabled=false` / `l2-enabled=false` / `cache-reranked=false`；
- 配置：`scripts/rag-retrieval-mode.ps1 -Mode reset`（rag-gateway.yaml 回 252 字节基线 sha1 `e7b743cd35e3`）；
- 代码：`git revert <P20 commit>` → 回 P19 基线 `4dfba8d`；无新增 DB 表；
- 缓存清理：`/invalidate-all` 或 Redis SCAN+DEL `kb:retrieval:*`。

### 遗留

1. `rag.call-mode=remote` 时 rag-service 独立进程无缓存（切面所在 rag-kb 不在该进程）；
2. 预热只覆盖「空间全集可见集」的 key，多空间用户不会命中预热结果；
3. 直接改库（绕过服务层）不会触发失效，旧缓存最长存活 `l2-ttl-seconds`；
4. L2 倒排集合与 key 的清理依赖 TTL（`keys:`/`docidx:` 集合随 TTL 过期，非即时删除），status 的 `l2Keys` 含倒排 key；
5. `key-prefix`、`mq-enabled` 变更需重启（其余 16 键热生效）。

## P21 检索融合策略 SPI 化 + 多策略权重热配置 + 缓存 strategySig 隔离（2026-11-23）

> 口令：P21 检索结果排序策略扩展 + 多策略权重热配置 + 检索质量评估埋点。分支 `feature/distributed-agent`，基线 `46203e9`（P20），main 锁 `b65c475`。

### 目标与边界

- 把 P8 写死的融合逻辑抽成 **SPI 多策略**（`rrf` / `linear-weight` / `raw`），新增策略可插拔，基线 RRF 默认保留。
- 权重、RRF k、归一化开关、灰度启用列表全部 **Nacos 热刷新（免重启）**。
- 缓存 key 追加 `strategySig`，切策略/改权重自动隔离缓存，切回可命中旧缓存。
- 每分片打印原始分与融合分，采集 Micrometer 指标，供检索质量分析。
- **不改** `HybridRetriever` 主流程、可见性过滤顺序（`PermissionFilter` 仍在召回/融合之前）、P8 重排/去重链路、P20 缓存开关/预热/失效逻辑。
- 策略非法 / 灰度禁用 / 策略抛异常 → **自动降级基线 RRF**，WARN 告警，检索不中断。

### 分层与关键类

| 层 | 类 | 说明 |
|---|---|---|
| SPI | `retrieve/strategy/RetrievalFusionStrategy` | `String name(); List<FusedChunk> fusion(List<VectorChunk>, List<Bm25Chunk>, FusionParam)` |
| 数据 | `VectorChunk` / `Bm25Chunk` / `FusedChunk` / `FusionParam` / `FusionOutcome` | `id()=docId:chunkIndex`；`FusionParam.signature()`=sha256-12 |
| 内置策略 | `RrfFusionStrategy`(rrf) / `LinearWeightFusionStrategy`(linear-weight) / `RawScoreFusionStrategy`(raw) | 公式见下 |
| 工厂 | `RetrievalFusionStrategyFactory` implements `FusionSignatureProvider` | 别名注册、灰度判定、降级兜底、逐分片打分日志、指标上报 |
| 参数 | `RetrievalFusionSettings` | 每请求现读 `Environment`（无懒刷新），键 `rag.retrieval.fusion.*` + 旧键兼容 |
| 配置 | `config/RetrievalFusionProperties` + `RetrievalFusionEnvironmentPostProcessor`(order=MIN+36) + `RetrievalFusionConfiguration` + `@EnableFusionStrategy` | env `RAG_RETRIEVAL_FUSION_*` 覆盖 |
| 观测 | `FusionMetrics` / `FusionAuditSink` / `RetrievalFusionChangeListener` / rag-kb `FusionStrategyAuditPublisher` | 指标 + 审计 |
| 接入 | `HybridRetriever#setFusionFactory`（`@Autowired(required=false)`）+ `RetrievalCacheKeyGenerator` 2 参构造 | 工厂缺失走 P8 原逻辑 |

**策略公式**

- `rrf`：`Σ 1/(k + rank)`（两路各自累加，rank 从 1 起；`k=rag.retrieval.fusion.rrf-k`，默认 60）。
- `linear-weight`：`normalize=true` 时在**单路召回集内**做 min-max（该路 max==min 取 1.0），缺席一路贡献 0；`score = vw*归一向量 + bw*归一BM25`；`normalize=false` 直接用原始分加权。
- `raw`：`score = vw*向量原始分 + bw*BM25原始分`（不归一、不做 RRF）。
- 排序统一 `FusionOrder.DESC`（`fusedScore` 降序，同分按 `docId:chunkIndex` 稳定）。

**别名**：`rrf`/`reciprocal-rank`/`reciprocal-rank-fusion` → rrf；`weighted`/`linear`/`linearweight`/`linear-weight` → linear-weight；`raw`/`raw-score`/`rawscore` → raw。

**参数键（Nacos 热生效）**：`rag.retrieval.fusion.name`（yml 默认）、`rag.retrieval.fusion.strategy.name`（门禁写法，**仅 Nacos 下发**，因 `rag.retrieval.fusion.strategy` 已是 P8 标量）、`rag.retrieval.fusion.strategy`（兼容）、`rrf-k`（兼容旧 `rag.retrieval.rrf-k`）、`vector-weight`（兼容 `fusion.alpha`）、`bm25-weight`（兼容 `fusion.beta`）、`normalize`、`enabled-strategies`（灰度白名单，空=全开）、`enabled`、`metrics-enabled`。

**缓存 key**：`{prefix}v1:{scope}:{paramSig}:{strategySig}:{queryHash}:{visibleHash}`，`strategySig` 来自 `FusionSignatureProvider.strategySignature()`（无 Bean/异常 → `base`）。切策略、改权重/k/归一化/灰度都会改签名 → miss 回源；复原配置 → 命中旧 key。

### 门禁实测（gateway 单进程 18180 + 真实 Ollama bge-m3，2026-11-23）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 多策略可切换生效 | ✅ | Nacos `strategy.name=raw` → `[FusionStrategy] 生效策略=raw 参数=raw(k=60,...) signature=01429d0804bb`；`name=no-such-strategy` → `WARN 策略 no-such-strategy 不存在（可用=[rrf, linear-weight, raw]），自动降级基线 RRF` + `生效策略=rrf(降级:no-such-strategy) degraded=true signature=d79cab8ebfea`，检索正常 |
| ② 参数热生效 | ✅ | `name=linear-weight rrf-k=30 vector-weight=0.8 bm25-weight=0.2 normalize=false` 免重启生效；分片校验 `排名=1 157:0 向量=0.7560 bm25=3.8886 融合=1.3825`（=0.8×0.756+0.2×3.8886）、`排名=2 171:0 融合=0.6403`（=0.2×3.2017） |
| ③ 缓存隔离正确 | ✅ | 首查 `key=...:49514a3244fa:...` `未命中已回源并写缓存` → 再查 `L2 命中`/`L1 命中`；切 raw 后 key 段变 `01429d0804bb` 且回源；`reset` 复原后同 query `L2 命中 key=...:49514a3244fa:...` |
| ④ 打分与埋点完整 | ✅ | 逐分片 `[FusionStrategy] 策略=rrf 排名=1..29 分片=docId:chunkIndex 向量=0.6946 bm25=0.0000 融合=0.0156 源=vector`（最多 60 行）；`/current.metrics` → `strategyUsed={rrf:1,raw:1}`、`cost=[{rrf,9.885ms},{raw,2.319ms}]`、`scoreVector={count:42,mean:0.5059}`、`scoreBm25={count:42,mean:0.4432}`；降级后 `strategyDegraded={rrf:1}` |
| ⑤ 权限顺序不变 | ✅ | alice `向量20片 BM2511片 融合29片`（含 157:0）；bob `向量6片 BM254片 融合6片`（仅 183/186/185/167/181/188，无 157），key scope `kb-alice-c019c7` 且 visibleHash `e41c48127340` ≠ alice `a25b01934fac`，回复「暂未找到相关资料」 |
| ⑥ 灰度&降级稳定 | ✅ | `enabled-strategies=rrf` + `name=linear-weight` → `WARN 策略 linear-weight 已被灰度禁用（enabled-strategies=[rrf]），降级基线 RRF`，`degraded=true signature=7523a53bef26`；策略抛异常同样降级（单测 + 工厂 catch Throwable） |
| ⑦ 回归&单测 | ✅ | `mvn -B -o test` → FILES 135 / TESTS **772** / FAIL 0；`scripts/e2e-demo.ps1` 10/10（sessionId=208、docId=171、approvalId=83）；`ai.kb.retrieval.cache.enabled=false` 时同问句两次检索均打印 `[FusionStrategy] 生效策略=rrf ... 融合27片` 且无 `[RetrievalCache]` 行 → 缓存关闭时策略独立可用 |

**审计（交付物 10）**：`GET /internal/tool-audit/list?toolName=kb-fusion-strategy` total=10，事件 `STRATEGY_CHANGED` / `PARAMS_CHANGED` / `SWITCH_REQUESTED`，行内 `traceId=fusion-<millis>`、`userId=nacos`（或操作人）、`inputSummary=old=..,new=..`、`outputSummary=event=...,param=<describe>,scope=all`。

### 管理接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/kb/fusion-strategy/list` | 登录即可（READER） | `{spiEnabled,available,enabled,aliases,current}` |
| GET | `/api/kb/fusion-strategy/current` | 登录即可（READER） | 当前策略、参数、`signature`、`baseline` 公式、`metrics` 快照 |
| POST | `/api/kb/fusion-strategy/switch?name=&reason=` | 平台管理员 | 校验后写审计 `SWITCH_REQUESTED`，返回 `nacosKey=nacosValue` 提示（**不直接改 Nacos**，配置仍走配置中心） |

### 踩坑

1. **SPI 别名与 P8 Bean 名冲突**：rag-service 已有 `@Component com.rag.rag.retrieve.RrfFusionStrategy`（P8 `FusionStrategy`），P21 同名类若再 `@Component` 会撞名；新策略 Bean 分别命名 `rrfFusionSpi`/`linearWeightFusionSpi`/`rawScoreFusionSpi`，`@Bean` 方法名与类名解耦。
2. **YAML 不能写 `fusion.strategy.name`**：`rag.retrieval.fusion.strategy` 是 P8 标量，同键再嵌套会绑定失败；yml 只放 `fusion.name`，`strategy.name` 只允许 Nacos 下发（`RetrievalFusionSettings` 经 Environment 读取，不走 `@ConfigurationProperties` 绑定）。
3. **`FusionOutcome` 误写成 `List<FusedChunk>`**：工厂要回填正文并兼容 P8 主流程，正确形态是 `record FusionOutcome(List<HybridChunk> chunks, String strategyName, boolean degraded, String signature)`，位于 `strategy` 包顶层（不是工厂内部类）。
4. **`@RefreshScope` 懒重建**：环境刷新只是发布事件，`[MilvusConfig]`/`[SpringAiModel]` 类重建日志在真实调用线程才出现；策略参数因为是每请求现读 Environment，反而无此问题（改完下一次检索立即生效）。
5. **降级不记指标样本**：降级路径原先 `fusedOut==null` 就跳过 `score.*`，导致 `scoreVector` 样本数偏少；改为用 `toFusedChunks(chunks)` 回填原始分（`rrfScore>0 ? rrfScore : vector+bm25`）后再记分布。
6. **`/actuator/metrics` 未暴露**：项目默认只开 `health`，直接 GET 会落到全局 `ApiResponse(9999)`；指标快照改由 `GET /api/kb/fusion-strategy/current` 的 `metrics` 字段返回，接 Prometheus 需在 yml 打开 `management.endpoints.web.exposure.include`。
7. **Nacos 覆盖不了命令行参数**：若以 `--rag.retrieval.fusion.name=` 启动，Nacos 同名键不生效；热刷新取证不要用 CLI/env 覆盖过的键。
8. **Nacos 单机读后写延迟约 1s**：连续两次下发会读到上一版，必须「发布 → sleep 1.5s → 回读校验」（`logs/p21_nacos.py` 内置）。
9. **gateway fat jar 需先 `install` rag-service/rag-kb**：否则内嵌旧 jar 缺 `strategy/*.class`；重打包前先杀占用 target jar 的 java。

### 回滚

- 软回滚（免重启）：Nacos 下发 `rag.retrieval.fusion.strategy.name: rrf`（或 `enabled: false`）→ 下次检索立即回基线 RRF。
- 配置复原：`scripts/rag-retrieval-mode.ps1 -Mode reset`（rag-gateway.yaml 回 252 字节基线）。
- 缓存清理：`POST /api/kb/retrieval-cache/invalidate-all` 或 Redis 清 `kb:retrieval:*`，消除旧 strategySig 残留。
- 代码回滚：`git revert <P21 commit>` → 回 P20 基线 `46203e9`；无新增 DB 表、无数据变更。

### 遗留

1. 融合策略是**进程内全局配置**，不是按空间/租户维度；多租户差异化排序需另做（当前 `/switch` 也仅平台管理员可调）。
2. `rag.call-mode=remote` 时 rag-service 独立进程无 P20 缓存，但**策略 SPI 本身仍生效**（strategySig 仅在有缓存时体现）。
3. `/switch` 只校验 + 审计 + 返回 Nacos 键值提示，不直接改配置（避免业务接口绕过配置中心）；真实切换仍需下发 Nacos。
4. `enabled-strategies` 只做白名单禁用，无按流量比例的灰度（A/B 权重分流未实现）。
5. 逐分片日志最多 60 行、分数保留 4 位，超长融合池的尾部只打省略行。

## P22 检索 A/B 实验框架 + 按空间流量染色 + 实验指标（2026-11-23）

**目标**：在 P21 融合策略 SPI 之上做按知识库空间的 A/B 灰度——同一 kbId 按百分比切流到实验版本，实验组独立覆盖融合策略/权重/rrf-k/topK/重排开关；实验之间缓存隔离；配置非法或关闭自动回落基线；实验变更可审计、指标按 expId+version 聚合。

**落地清单**

| 类型 | 文件 |
|---|---|
| 配置模型 | backend/rag-service/src/main/java/com/rag/rag/retrieve/experiment/model/ExperimentSpec.java、ExperimentGroup.java、RetrievalExperimentProperties.java |
| 路由核心 | backend/rag-service/src/main/java/com/rag/rag/retrieve/experiment/RetrievalExperimentRouter.java（253 行）、ExperimentRoute.java、ExperimentContext.java、ExperimentOverrides.java、ExperimentSignatureProvider.java |
| 校验/指标/审计口 | backend/rag-service/src/main/java/com/rag/rag/retrieve/experiment/ExperimentValidator.java、ExperimentMetrics.java、ExperimentAuditSink.java |
| 切面与装配 | backend/rag-service/src/main/java/com/rag/rag/retrieve/experiment/ExperimentAspect.java、config/ExperimentConfiguration.java、config/ExperimentEnvironmentPostProcessor.java |
| 审计落地 | backend/rag-kb/src/main/java/com/rag/kb/retrieval/cache/audit/ExperimentAuditPublisher.java（tool_name=kb-experiment） |
| 管理接口 | backend/gateway-service/src/main/java/com/rag/gateway/kb/KbExperimentController.java（349 行） |
| 存量最小改动 | RetrievalCacheKeyGenerator（3 参构造 + 仅非空追加 experimentSig）、RetrievalSettings/RetrievalFusionSettings（current() 叠加覆盖）、RetrievalCacheDecorator（实验命中/未命中指标）、RetrievalCacheConfiguration（setter 注入）、rag-service/pom.xml（spring-boot-starter-aop）、rag-service/META-INF/spring.factories（EPP）、gateway application.yml（experiment 块） |

**关键设计**

1. 切面顺序：ExperimentAspect（HIGHEST_PRECEDENCE+10）必须比 P20 RetrievalCacheAspect（默认 LOWEST）更外层，否则缓存先算 key 时 ThreadLocal 还没有实验版本。
2. 染色只认单空间：findDistinctKbIdsByDocIdIn 返回多个 kbId（或空）时直接 baseline，跨空间检索不参与实验；预览接口 /current?kbId= 与真实检索（按可见集推导）可能不一致，已登记偏差。
3. 缓存隔离：experimentSig 只取 12 位 hex 作为第 9 段，空则 8 段；实验组参数变更 → group.signature 变 → 新 sig → 自动 miss，无需手工清缓存。
4. 冲突校验：ExperimentValidator 先做规则校验（expId 空/重复、percent 越界、enabled 但 variants 空、variants 超 max-variants），再做 kbId 归属校验，冲突实验整条拒绝（不部分加载）。
5. 降级：路由任何异常 catch 后返回 ExperimentRoute.baselineRoute()，检索继续；指标/审计失败均不抛出。

**门禁实测（2026-11-23，gateway 18180 pid 15228 + 真实 Ollama bge-m3）**

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 流量染色 | 通过 | 300 个不同 query 走 /current → variant 80 次（26.7%，配置 30%）；kb-bob 20/20 全 baseline |
| ② 参数覆盖 | 通过 | [Experiment] 路由 kb=kb-alice exp=exp1 version=variant-A baseline=false percent=30 bucket=27 signature=42d09a5e92ee；[FusionStrategy] 生效策略=linear-weight 参数=linear-weight(k=30,vw=0.9,bw=0.1,norm=true)；基线仍 rrf(k=60,vw=0.5,bw=0.5) |
| ③ 缓存隔离 | 通过 | variant key 9 段（末段 42d09a5e92ee）miss→L1 命中；同 query 基线 key 8 段（queryHash 93f231d626583c2f）miss→L1 命中；/stop 后变 8 段（queryHash 5aa2a8c9a143cafb）miss→L1 命中；恢复到 100% 后重命中 9 段 key 0ms |
| ④ 多实验互斥 | 通过 | 发布 exp1+exp2 同 kb-alice → WARN [Experiment] 实验 exp2 与实验 exp1 冲突（kb-alice 已归属 exp1），拒绝加载；/list.rejected=[{expId:exp2,reason:与实验 exp1 冲突（kb-alice 已归属 exp1）}] |
| ⑤ 热生效/降级 | 通过 | Nacos 依次下发 100% / enabled=false / traffic-percent=200：/current 分别 variant→baseline→baseline，rejected=[{exp1,流量占比 200 越界（0-100）}]，/internal/retrieve 均 200 且 hitCount=2，pid 未变 |
| ⑥ 指标/审计/权限 | 通过 | metrics group={baseline/baseline:4, exp1/baseline:2, exp1/variant-A:3}、hit/miss 同维度、hitRate=0.5556；审计 4 条（OVERRIDES_RESET/UPDATED/OVERRIDES_RESET/STOPPED）；bob 调 update/stop-all → code=1003 检索实验管理需要平台管理员权限 |
| ⑦ 回归 | 通过 | mvn -B -o test = FILES 144 / TESTS 807 / FAIL 0（772+35）；scripts/e2e-demo.ps1 10/10（sessionId=213、docId=171/193、approvalId=84）；框架关闭时检查 key 8 段、无 [Experiment] 路由日志 |

**踩坑**

1. record 组件名与静态工厂冲突：ExperimentRoute 有 boolean baseline 组件，静态工厂 baseline() 签名冲突，编译报记录存取方法无效并连带 ExperimentContext 报 || 操作数类型错误；工厂改名 baselineRoute()。
2. Integer 三元拆箱 NPE：KbExperimentController.update 里 Integer oldPercent = cond ? spec.effectivePercent() : overrides.percentOf(expId) 会按 int 提升，percentOf 返回 null 时 NPE（KbExperimentController.java:217）；改 Integer.valueOf(...)。
3. linear-weight 不能经 RetrievalParams 覆盖：P8 的 fusionStrategy 只接受 rrf|weighted，实验组的 linear-weight 必须经 applyToFusion(FusionParam)，否则日志仍是 rrf。
4. rag-service 原先没有 aop：新增切面前必须补 spring-boot-starter-aop，否则 @Aspect 静默不生效。
5. @Aspect 只能 @Bean 装配（同 P18/P19/P20）：@Component + @Bean 双代理。
6. 切面顺序错会让缓存永不命中实验段（见关键设计 1）。
7. Nacos 单机读后写延迟约 1s：连续发布 100%→off→invalid 时 /list 可能仍读到上一版，取证需 >3s 等待并回读 Nacos 内容。
8. 真实聊天多为多空间可见集：/api/chat 首次实测 key 为 multi-72ea2c6e 且策略 rrf，门禁②③改用 POST /internal/retrieve 显式只传 kb-alice 的 doc 157/174 取证。
9. 空 ExperimentGroup 的 effectiveVersion() 返回 unknown（不是 v1），单测按实际值断言。

**偏差**

1. 多空间可见集不参与实验（§关键设计 2）：这是设计约束，跨空间无法定义实验归属。
2. 管理接口权限失败是 HTTP 200 + code=1003（项目统一约定），不是 HTTP 403；门禁按业务码判定（与 P20/P21 一致）。
3. /stop 后路由为纯基线 baseline/baseline（实验被 override 关闭后不再参与匹配），指标记到基线组。
4. ExperimentOverrides 仅进程内，重启失效；持久化必须改 Nacos。

**回滚**

- 软回滚：Nacos 下发 rag.retrieval.experiment.enabled=false（或整块还原 252 字节基线）→ 立即回 P21 行为，检索 key 恢复 8 段。
- 单实验：POST /api/kb/experiment/stop?expId=exp1。
- 缓存：POST /api/kb/retrieval-cache/invalidate-all（平台管理员）。
- 代码：git revert <P22 commit> → 回 677cab7，无 DB 迁移。

**遗留**

1. 实验报表未落库长期留存（仅内存 Micrometer + 审计表）。
2. bucketBy=user 时同空间不同用户可落不同组，但无跨空间一致哈希。
3. 管理接口的 online 覆盖重启即失效，运维需以 Nacos 为真源。
4. 预览 /current 与真实多空间检索可能不一致。
5. 实验组覆盖未包含 cache-reranked、cache 开关等 P20 参数（只覆盖融合/召回/重排）。

## P23 检索质量评估 + 异步采样 + 标注工单 + 三维打分看板（2026-11-23）

**口令**：P23 RAG 检索质量评估报表、标注工单、检索样本采样、人工打分（召回/精准/有用性）、评估指标聚合、标注权限、评估快照导出、和 A/B 实验联动。
**提交**：见本次 commit（父提交 `2eea881` = P22）；分支 `feature/distributed-agent`；main 保持 `b65c475` 未动。

### 交付内容

1. **异步采样**：`RetrievalSampleAspect`（`LOWEST_PRECEDENCE - 10`）包 `HybridRetriever#retrieve`，在缓存切面外层；`RetrievalSampleSampler` 判开关/比例/单空间/去重窗口后组装 `RetrievalSamplePayload`（query、strategySig、experimentSig、cacheStatus、traceId、latencyMs、hitCount、recallJson、fusedJson），经单线程 `SampleQueueDispatcher` → `SamplePersister` 落 `rag_retrieval_sample`。异常全吞，采样失败只 WARN。
2. **四表（Flyway V11）**：`rag_retrieval_sample`（样本，task_id 可空、后绑定）、`rag_evaluation_task`（ACTIVE/STOPPED）、`rag_annotation_ticket`（PENDING/SUBMITTED，uk sample+assignee）、`rag_annotation_score`（三维 1–5、remark、bad_sample/bad_type，uk sample+annotator）；`init/mysql/init.sql` 同步。
3. **标注工单**：平台 ADMIN 建任务（绑定该空间最近 N 条未绑定样本，N≤5000）→ 空间 ADMIN+ 派单（受派人 EDITOR+，幂等）→ EDITOR+ 打分（平台 ADMIN 可无工单直评）→ 三维均值 `sampleAvg` + 人数 `annotators`。
4. **报表/导出**：`GET /api/kb/evaluation/report` 按 `expId|version` 分组（samples/annotatedSamples/annotationCount/avgRecall/avgPrecision/avgUsefulness/badSampleRate/avgLatencyMs/p95LatencyMs/cacheHitRate）；`GET /api/kb/evaluation/export`（平台 ADMIN）输出 UTF-8 BOM CSV，含全部签名、traceId、分片正文。
5. **权限**：复用 P19 `KbRbacService`；建任务/导出=平台 ADMIN，派单=空间 ADMIN+，打分=空间 EDITOR+，看样本/报表=空间 READER+；越权统一 200+1003。
6. **降级/热刷新**：11 键 `rag.retrieval.evaluation.*` 全部 Nacos 热生效；`enabled=false` 零采样、写接口 503/9999；队列满与 DB 写失败只丢样本。
7. **指标/审计**：`kb.retrieval.evaluation.{sampled,annotation.score,bad_sample,queue.delay,queue.drop,write.failed,dedup}`；审计 `tool_name=kb-evaluation`（TASK_CREATED/TASK_STOPPED/TICKET_ASSIGNED/SCORE_SUBMITTED/EXPORTED）。
8. **接口**：`/api/kb/evaluation/{status,task/create,task/list,task/stop,task/samples,ticket/assign,ticket/submit,ticket/mine,report,export}`。

### 门禁实测证据（gateway 18180 + 真实 Ollama bge-m3）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 异步采样不阻塞 | ✅ | OFF p50=135ms / ON p50=147ms；`LOCK TABLES` 卡住写线程 + queue-size=1 → 20 并发检索全 200、submitted=2 written=0 dropped=18，日志「采样队列已满，丢弃样本（不阻塞检索）」 |
| ② 样本元信息完整 | ✅ | sample_id=1：kb-alice、baseline/baseline、strategy_sig=49514a3244fa、cache_status=MISS、latency 13414ms、hit 4、traceId、recall_json 301B、fused_json 4096B；切面修复后 sample_id=121 cache_status=HIT_L1 latency=2ms |
| ③ 工单+多人打分 | ✅ | taskId=1 boundSamples=50 → bob assigned=2 → bob 4/5/3、alice 2/3/4+bad → sampleAvg={3.0,4.0,3.5} annotators=2 |
| ④ A/B 分组报表 | ✅ | totalSamples=118 groupCount=2：baseline n=110 avg 3.00/4.00/3.50 badRate 0.009 avg 2015ms p95 5112ms；exp-p23/variant-A n=8 avg 136ms p95 262ms |
| ⑤ 权限隔离 | ✅ | bob(READER) submit/assign → 200 code=1003；跨空间 samples → 1003；alice 导出 229607 字节/51 行 CSV 含 BOM |
| ⑥ 热开关+降级 | ✅ | `enabled=false` 热生效（样本 121→121、无 [Evaluation] 日志、检索正常），恢复即续采；queue-size/dedup-window/sample-rate 均免重启；DB 卡住只丢样本 |
| ⑦ 回归稳定 | ✅ | `mvn -B -o test` FILES 153 / TESTS 867 / FAIL 0；`scripts/e2e-demo.ps1` 10/10；关闭采样后缓存 key 回 8 段、无实验/采样日志 |

### 偏差与限制

1. 迁移版本：口令写 V8，实际 **V11**（V8–V10 已占用）。
2. 采样要求「可见集恰好一个非空 kbId」：agent/chat 对平台 ADMIN 传空可见集 → 不采样（E2E 期间样本 121→121 即此原因）。
3. 报表 P95 为组内线性插值近似；样本量小时参考意义有限。
4. 无独立「标注员」角色，标注人须先是空间 EDITOR+。
5. 样本正文截断（分片 2000 / query 1000），无法 100% 还原超长原文。
6. 任务绑定「建任务时刻最近 N 条未绑定样本」，非时间区间。
7. `TaskId=2`（临时空间 kb-third）在空间删除后无法停用（返回 1003「知识库空间已删除」），随空间一起遗留。

### 踩坑

1. **切面顺序**：采样切面必须在缓存外层，否则命中采不到（报表 cacheHitRate 恒 0）。修复：采样 `LOWEST_PRECEDENCE-10` + 缓存显式 `LOWEST_PRECEDENCE`。
2. **队列容量**固化在构造参数 → Nacos 改 queue-size 不生效（实测 depth 19 > size 1）；改 `IntSupplier` 实时软上限。
3. **拒绝策略双计**：handler 里计数会吞掉 `RejectedExecutionException` 导致 submit 恒 true；改为 handler 抛异常、submit 统一计数。
4. **越权 403**：`KbImportExceptionHandler` 抢先处理 `KbAccessDeniedException`；须控制器级 handler 才回 200+1003。
5. **Nacos YAML 重复顶层键被静默丢弃**：evaluation 与 experiment 必须同一次下发。
6. **登录触发 Sentinel 限流**（data=null），脚本须缓存 token。
7. **`docker exec` MySQL** 需 `sh -c 'mysql -uroot -p$MYSQL_ROOT_PASSWORD rag_agent'`，库名 `rag_agent`；GBK 控制台中文显示 `?` 属显示问题。
8. **`documents.kb_id` 为 NULL 的存量文档**（158/165/168/171/193）会让可见集变「多空间」而静默回落基线。

### 回滚

1. 软回滚：Nacos `rag.retrieval.evaluation.enabled=false` → 停采样，工单/样本只读，检索回 P22。
2. 任务级：`POST /api/kb/evaluation/task/stop`。
3. 代码：`git revert <P23 commit>` → 回 `2eea881`。
4. 数据：`TRUNCATE rag_annotation_score, rag_annotation_ticket, rag_retrieval_sample, rag_evaluation_task`（独立表，不影响业务）。

## P24 检索负反馈闭环 + 样本自动回流训练集（2026-11-23）

### 目标与边界

- 用户对单轮问答提交五类反馈之一（`THUMB_UP` / `IRRELEVANT` / `HALLUCINATION` / `INCOMPLETE` / `DOC_ERROR`）+ 可选备注；
- 负反馈满足门槛后自动回流成 P23 评估样本（`source=USER_FEEDBACK`），可被建任务、派单、三维打分、导出 CSV；
- 反馈是问答旁路：DB 阻塞、队列满、落库连续失败都不得影响 `/api/chat`；
- 不新增业务表，复用 `rag_retrieval_sample`，P23 采样/报表/导出零回归。

### 实施落点

- 新包 `backend/rag-kb/src/main/java/com/rag/kb/feedback/`：`UserFeedbackService`、`FeedbackQueueDispatcher`、`FeedbackReflowWriter`、`FeedbackDeduper`、`FeedbackMetrics`、`model.{FeedbackTypeEnum,FeedbackSubmitRequest,UserFeedback}`、`audit/*`、`config/*`；
- gateway 接口 `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbUserFeedbackController.java`；
- 迁移 `backend/gateway-service/src/main/resources/db/migration/V12__retrieval_feedback.sql`（5 列 + 2 索引 + 存量回填）；`init/mysql/init.sql` 同步；
- `backend/common-core/.../ErrorCode.java` 新增 `FEEDBACK_DISABLED`、`FEEDBACK_INVALID(2019)`；gateway `application.yml` 新增 13 键与环境变量映射；
- 单测 6 类 46 例：`FeedbackDeduperTest`、`FeedbackPropertiesTest`、`FeedbackQueueDispatcherTest`、`FeedbackReflowWriterTest`、`FeedbackTypeEnumTest`、`UserFeedbackServiceTest`，外加 gateway 模块 `KbUserFeedbackControllerTest`（MockMvc）。

### 门禁实测（gateway 18180 + 真实 Ollama bge-m3）

| 门禁 | 证据 |
| --- | --- |
| ① DB 阻塞不阻塞会话 | `LOCK TABLES rag_retrieval_sample WRITE; SELECT SLEEP(15)` 期间提交 HALLUCINATION → HTTP 200 `reflow=queued`（2.3s），解锁后 sampleId=122 入库 |
| ② 元数据完整 | sample 122：source=USER_FEEDBACK、feedback_type=HALLUCINATION、session_id=52、message_id=msg-hallucination、operator=alice、exp_id=exp-p24、version=variant-A、strategy_sig=49514a3244fa、experiment_sig=42d09a5e92ee、cache_status=MISS、latency_ms=42、trace_id=trace-p24-HALLUCINATION |
| ③ 来源区分 | THUMB_UP→`positive`；DOC_ERROR→sample 123；taskId=3 导出 CSV 73 行，AUTO_SAMPLE=71 / USER_FEEDBACK=2 |
| ④ 去重与日上限 | 重复 query→`dedupe`（日志 window=300s）；日上限 4 后第 5 条 WARN 且行数不变；backlog `remainingToday=0` |
| ⑤ 权限隔离 | bob 汇总/他人会话/backlog 全 1003；alice `scope=ALL total=4`；bob 本人 `scope=SELF total=0` |
| ⑥ 热生效与降级 | reflow=false→`reflow-disabled`；窗口 1s→间隔 3.4s 两条均入库；queue-size=1→`queue-full`；改表名→3 次重试 + `FEEDBACK_RETRY_FAILED` 审计（行数 129 无损） |
| ⑦ 回归 | `mvn -B -o test` FILES=160 / TESTS=913 / FAIL=0；E2E 10/10（sessionId=215、docId=171、approvalId=86）；关回流后 AUTO_SAMPLE/USER_FEEDBACK 计数不变 |

### 踩坑与教训

1. `FeedbackDeduper` 初版对空 query 直接拒绝，导致「无问句负反馈永远进不了池」→ 改为占位键 `_blank_`，仅 kbId 为空才拒绝。
2. `FeedbackTypeEnum.from` 对非法/空返回 null（不抛异常），由服务层抛 `FEEDBACK_INVALID`；否则接口错误码与单测不一致。
3. `backlog.remainingToday` 因 `Math.max(0, limit - today)` 提升为 `long`，断言必须 `18L`。
4. 控制器测试必须放 gateway 模块（rag-kb 编译期看不到 `com.rag.gateway.kb`），并 `setControllerAdvice(new GlobalExceptionHandler())` 才能断言 200+业务码。
5. 打包前必须 `MSYS_NO_PATHCONV=1 taskkill /F /PID <java>`，否则 fat jar 被覆盖成 178KB 瘦 jar。
6. `RENAME TABLE` 是造「写库持续失败」最省事的方式，改回后行数无损。
7. Nacos 下发用 `logs/p24-nacos.py`（基于 252 字节基线渲染整块 YAML），避免顶层重复键被静默丢弃；每轮结束 `reset` 并比对 sha1 `e7b743cd35e3`。

### 回滚

1. `rag.retrieval.feedback.reflow-enabled=false`（只收集不回流）→ `enabled=false`（提交 503），检索/评估链路不受影响，均免重启。
2. Nacos 恢复 252 字节基线 → 13 键回默认值。
3. `git revert <P24 commit>` → 回 `50fe41d`；数据回滚可选 `ALTER TABLE rag_retrieval_sample DROP COLUMN ...`（会丢反馈样本）。

### 遗留

- 反馈只覆盖单轮问答，多轮整段满意度不在范围；
- 回流样本的 `chunks` 依赖客户端回传，缺省为空（打分缺分片上下文）；
- `editor-reflow-only=true` 时 READER 负反馈只落审计，生产灰度需按需放开；
- 反馈不触发缓存失效（纯标注数据），也不改变检索结果。

---

# P25 检索异常诊断引擎 + 自动告警工单 + 根因归类（2026-11-24）

## 交付内容

- **模块**：`backend/rag-kb/src/main/java/com/rag/kb/diagnose/**`（21 类）+ 实体/仓库 `com.rag.kb.entity.AlarmTicketEntity` / `com.rag.kb.repository.AlarmTicketRepository`。
- **接口**：gateway `com.rag.gateway.kb.KbDiagnoseController`：
  `GET /api/kb/diagnose/status`、`GET /tickets`（spaceId/status/rootCause/page/size）、`GET /tickets/{id}`、`POST /tickets/{id}/resolve`、`/silence`、`/suppress`、`GET /tickets/export`（CSV，ADMIN）、`POST /run`（平台 ADMIN）、`GET /root-causes`。
- **表**：Flyway **V13__rag_alarm_ticket.sql**，`rag_alarm_ticket`（ticket_id/space_id/exp_id/exp_version/strategy_sig/root_cause_type/trigger_rule/threshold_value/current_value/metric_json/sample_snapshot/status/operator/create_time/last_seen_time/update_time/silence_until/resolved_at/handle_note/repeat_count/push_state + 三索引），`init/mysql/init.sql` 同步。
- **规则**：`LOW_RECALL`、`EXCESSIVE_RECALL`、`NEG_FEEDBACK_SPIKE`、`HIGH_SCORE_INVALID`、`CACHE_HIT_DROP`、`TIMEOUT_SPIKE`、`INDEX_ABNORMAL`、`STRATEGY_DIVERGENCE`、`AB_GROUP_DIVERGENCE`、`TOOL_CALL_ERROR`。
- **推送**：`AlarmChannel` SPI + `LogAlarmChannel` + `WebhookAlarmChannel` + `AlarmPushService`（失败只审计不抛）。
- **指标/审计**：`rag_alarm_trigger_total{root_cause}`、`rag_diagnose_run_duration`、created/merged/dropped/suppressed/push_failed；审计 `tool_name=kb-alarm`。
- **配置**：`rag.diagnose.*` 28 键 + `rules` 5 子键 + `rag.alarm.push.*` 5 键（Nacos 热生效；调度两参数需重启）。

## 关键设计

1. 规则 SPI：`DiagnosisRule#evaluate(DiagnosisContext)`，单规则异常只累加 `ruleErrors`，不影响其他规则与后续轮次。
2. 去噪键 = 空间 + 根因 + 规则（比口令的「空间+根因」更细，避免不同规则互相吞并；同规则仍严格窗口内一条）。
3. 静默优先于去噪：命中未过期 SILENCED 工单直接 `suppressed`，不开新单。
4. 上限：OPEN 达 `max-open-tickets` 后只落审计 `ALARM_DROPPED`，不写表。
5. 全局工单 `__global__` 仅平台管理员可见；`links` 对全局只给 `toolAudit`，对空间给 evaluation/feedback/sampleBacklog。
6. 权限：读 READER、写/导出 ADMIN、跨空间 1003；控制器内 `@ExceptionHandler(KbAccessDeniedException)` 统一 200+1003。

## 门禁证据（摘要）

- ① 15 次检索 p50=24ms/p95=32ms，同期诊断被 DB 表锁阻塞 6897ms；调度线程 `scheduling-1`。
- ② 构造样本后 `findings=4 created=4`，工单 16–19 根因/规则/样本快照/traceId 全部落库。
- ③ 立即重跑 `merged=4`；静默后 `suppressed=1`；`max-open-tickets=1` 时 `dropped=3` 且表行数不变。
- ④ bob（READER）读 200，写/导出全 1003；全局工单 1003；跨空间 1003。
- ⑤ 阈值/dedupe/max-open/push 开关热生效；`enabled` true↔false 免重启（503 code=2023 / 200）。
- ⑥ P23 报表与 P24 反馈列表联动 200，工单 `scope/abGroup/links` 可区分全局与单组漂移。
- ⑦ `mvn -B -o test` FILES=172 / TESTS=986 / FAIL=0；E2E 9/10（天气用例 Open-Meteo 外网不可达，`curl http=000`）；`enabled=false` 时无新增工单、P23/P24 接口 200。

## 踩坑

1. **Nacos YAML 缩进**：子键缩进不一致 → `Refresh keys changed: []` 且静默不生效；统一 2 空格后正常。
2. **env/CLI 压过 Nacos**：以 `RAG_DIAGNOSE_ENABLED=true` 启动时 Nacos 改 `enabled` 无效；热刷新验证必须用未覆盖的进程。
3. **导出权限**：`export()` 曾用 READER，已改 ADMIN 并加单测。
4. **无效链接**：P23 `/task/samples` 强制 `taskId`，静态链接 500；改指 `sample-backlog`。
5. **指标同名覆盖**：`rag_alarm_trigger_total` 改带 `root_cause` tag。
6. **JPA 派生查询**：去噪方法名缺失会在启动期抛 `PropertyReferenceException`，必须显式声明。
7. **规则名 ≠ 根因**：三个规则归 UNKNOWN，去重与展示都靠 `trigger_rule`。

## 遗留

- 诊断只看样本窗口，不直接探活 Milvus/BM25；索引连通性仍以 `/api/health` 为准。
- 历史样本不补开告警；首次开启只覆盖当前窗口。
- 全局工具告警空间 OWNER 不可见（仅平台管理员）。
- Webhook 无重试队列与签名；失败只审计。
- 状态机仅 OPEN/SILENCED/RESOLVED。
- `fixed-delay-ms`/`initial-delay-ms` 需重启生效。

---

## P26 双编排引擎（2026-11-24，feature/springai-alibaba-agent-main）

> 提交：见本次 commit（父提交 `f8999a1` = P25）；main 保持 `b65c475` 未动。

**目标**：默认 Spring AI Alibaba `ReactAgent` 主线，自研状态机保留为可选引擎；Nacos 热切换；工具一套定义双向适配；HITL 快照审批；SSE/接口/错误码不变。

### 交付物落地

| # | 交付物 | 实现位置 |
|---|---|---|
| 1 | AgentFacade 统一门面 | `backend/agent-service/src/main/java/com/rag/agent/engine/AgentFacade.java`（4 级路由 + ENGINE step + self-built 埋点） |
| 2 | SpringAiAlibabaAgentEngine | 同包 `SpringAiAlibabaAgentEngine.java`（ReactAgent + ChatModel + ToolCallback） |
| 3 | SelfBuiltReActAgentEngine | 同包 `SelfBuiltReActAgentEngine.java`（包装 `MainAgent`） |
| 4 | ToolAdapter 双向适配 | 同包 `ToolAdapter.java`（rag `Tool` ↔ Spring AI `ToolCallback`，注入 `__userId/__visibleDocIds`，跳过 `isHighRisk`） |
| 5 | 会话快照 + V14 | `backend/common-core/.../entity/AgentSnapshotEntity.java`、`repository/AgentSnapshotRepository.java`、`backend/gateway-service/src/main/resources/db/migration/V14__rag_agent_snapshot.sql` |
| 6 | ApprovalAspect + 协调器 | `AgentApprovalAspect.java`、`HighRiskApprovalCoordinator.java`、`AgentSnapshotService.java` |
| 7 | 流式桥接 | `SpringAiAlibabaAgentEngine#stream`（`streamMessages` 增量去重 → `onToken`；超时/异常回退非流式） |
| 8 | Nacos/ADR/README | `docs/adr/ADR-19-dual-agent-engine.md`、`docs/nacos-container-guide.md` §30、`README.md` 双编排引擎章节 |
| 9 | 双引擎 E2E | `scripts/e2e-agent-engine.ps1`（`-Engine spring-ai-alibaba|self-built`） |

### 关键实现事实

- 路由：`AgentEngineSettings` 每请求读 `Environment`，键 `rag.agent.engine-mode`（默认 `spring-ai-alibaba`，别名 self/legacy→self-built、springai/alibaba→spring-ai-alibaba）、`rag.agent.spring-ai.enabled`（默认 true）、`rag.agent.spring-ai.fallback-enabled`（默认 true）；主线不可用或异常 → 自研并打 `fallback=true`；关闭回退时返回「Agent 推理失败（SpringAI 引擎）：…」。
- 工具：唯一事实源仍是 `rag-service com.rag.rag.tool.ToolRegistry`；`ToolAdapter` 把 `Tool.parameters()` 转 `DefaultToolDefinition`（`inputSchema` JSON），`call()` 注入上下文并复用 `ToolInvocationAspect` 的权限/限流/审计；输出按 `rag.agent.tool-output-max-chars` 截断并追加 `…(truncated)`；`delete_doc` 不暴露给模型。
- HITL：`AgentApprovalAspect` 以 `execution(* SpringAiAlibabaAgentEngine.run(..))` + `pjp.getArgs()` 解析入参（**不可用 `args()` 命名绑定**，CGLIB 六参重载会报 `Required to bind 6 arguments, but only bound 1`）；命中高危 → `HighRiskApprovalCoordinator.suspend` 依次 `RUNNING→TOOL_WAIT→WAITING_APPROVAL`、`approvalService.createRequest(...)` 落 `approvals`、`AgentSnapshotService.savePending` 落 `rag_agent_snapshot`。
- 续跑：`ApprovalExecutionService.doExecute` 执行工具后遍历 `List<AgentResumeHook>`；`SpringAiAgentResumeHook.onApproved` 读快照（仅 `PENDING_APPROVAL`）→ `SpringAiAlibabaAgentEngine.resume` 用原 query + 审批结果继续推理 → `casResume(... RESUMED ...)`；钩子异常只 WARN，不影响「工具已执行」终态。拒绝时 `HumanApprovalService.reject` 调 `onRejected` 置 `REJECTED`。
- 快照表 `rag_agent_snapshot`：`snapshot_id/task_id(uk)/session_id/user_id/engine/status/query_text/messages_json/pending_tool/pending_args/approval_id/resume_count/final_answer/create_time/update_time/version`。
- 指标：`AgentEngineMetrics` 同时写 Micrometer（`rag_agent_engine_runs_total{agent_engine,result}`、`rag_agent_engine_latency{agent_engine}`）与内存快照；主线在引擎内埋点，自研在门面 `runSelfBuilt` 埋点，续跑桶名 `spring-ai-alibaba-resume`；运行态读取 `GET /internal/agent/engine`（需 `X-Internal-Token: rag-internal-2026` + 登录 `X-Auth-Token` + `X-Device-Fingerprint`）。
- 流式：SSE 帧名/结构零改动（`delta/step/done` + `[DONE]`），`InternalAgentController` 只把 `MainAgent` 换成 `AgentFacade`。

### 门禁证据

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 默认引擎 | ✅ | `/api/chat` `agentSteps[0]={engine:spring-ai-alibaba,fallback:false}`，RAG 工具调用 tools=2，指标分桶 |
| ② 热切换 | ✅ | Nacos 发布 `engine-mode: self-built` → 下一请求 `ENGINE.engine=self-built`；切回 `spring-ai-alibaba` 正常；网关 pid 全程 2272 未重启；删除 dataId 回到默认。`scripts/e2e-agent-engine.ps1` 两模式各 11/11 |
| ③ 工具双向 | ✅ | `ToolAdapterTest` 6 例（schema/注入/截断/异常/反向适配）；main 引擎 RAG 工具实测 tools=2 |
| ④ HITL 闭环 | ✅ | 审批 90/91/92/202 通过后 `finalAnswer` 为续跑文本；`rag_agent_snapshot` `status=RESUMED, approval_id=90, resume_count=1`；e2e 软删除语义 PASS |
| ⑤ 子代理隔离 | ✅ | RAG/天气以 ToolCallback 只回摘要（`summary-max-chars`），主上下文无原始文档 JSON |
| ⑥ 接口/前端兼容 | ✅ | `/api/chat`、`/api/chat/stream`、`/internal/agent/chat` 契约不变；SSE 逐 token delta 实测；E2E 10/10 |
| ⑦ 回归&可观测 | ✅ | 单测 **1035**（986+49）；双引擎 E2E 各 11/11；`/internal/agent/engine` 实测两桶：self-built runs=1 / spring-ai-alibaba runs=1，failures=0 |

### 配置键（Nacos `rag-gateway.yaml`/`rag-agent.yaml` 热生效）

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.agent.engine-mode` | `spring-ai-alibaba` | 引擎路由，别名归一 |
| `rag.agent.spring-ai.enabled` | `true` | 主线总开关（false=全量自研） |
| `rag.agent.spring-ai.fallback-enabled` | `true` | 主线异常是否自动回退 |
| `rag.agent.spring-ai.tools-enabled` | `true` | 是否向模型暴露工具 |
| `rag.agent.spring-ai.summary-max-chars` | `2000` | 子代理摘要上限 |
| `rag.agent.spring-ai.stream-timeout-seconds` | `120` | 流式整体超时 |

### 坑

1. Spring AOP `@Around("args(...)")` 在 CGLIB 代理 + 六参重载下运行期绑定失败（`JoinPointMatch was NOT bound`），一律改 `pjp.getArgs()` 解析。
2. `ReactAgent.call(...)` 抛受检 `GraphRunnerException`，必须 try/catch 包装；`streamMessages` 在父类 `Agent` 上，不在 `ReactAgent`。
3. Nacos 用 `curl.exe` 拼 URL 传 content 会 HTTP 000；必须 `Invoke-WebRequest -Body @{...}`。PS5.1 加 `-UseBasicParsing`。
4. Nacos **删除** dataId 不会把运行中进程的值回退到默认（空内容刷新被忽略）；要让运行时回到默认需重启进程，或先显式发布默认值再删除。
5. Windows 上 jar 被运行进程锁住，`mvn package` 报 `Unable to rename ... .jar.original`，必须先停进程。
6. 自研分支原先没有埋点（只有主线引擎内部记录），门禁⑦要求两套引擎都有指标 → 在门面 `runSelfBuilt` 补齐，避免双计。
7. `mvn -pl agent-service` 必须在 `backend` 目录执行；`-Dsurefire.failIfNoSpecifiedTests=false` 必须整体加引号。

### 遗留 / 风险

- 快照行只置终态不自动清理（可按 `create_time` 归档，未实现）。
- actuator 仅暴露 `health`，Micrometer 指标未走 HTTP；验收依赖单测 + `/internal/agent/engine` 内存快照 + 日志。**（P27 已解决：暴露 health,info,prometheus,metrics，见 ADR-19 §15）**
- 双引擎 `steps` 结构不同（主线工具选择交给模型），但 `reply`/审批/审计契约一致。
- `spring-ai-alibaba-agent-framework` 升级需复核 `ReactAgent.call/streamMessages` 签名（已集中封装）。
- 回滚：Nacos 切 `self-built` 或 `spring-ai.enabled=false`（免重启）；`git revert` 回 P25 `f8999a1`；清表 `DROP TABLE rag_agent_snapshot`（不影响业务表）。

---

## P27 双引擎可观测体系标准化（2026-11-25）

**分支** `feature/springai-alibaba-agent-main`，基线 `b3a06f7`（P26）→ 本次提交；`main` 仍 `b65c475`。

### 交付物

| 交付物 | 路径 |
|---|---|
| 指标枚举/服务 | `backend/agent-service/src/main/java/com/rag/agent/metrics/AgentMetricsService.java` |
| 埋点切面 | `backend/agent-service/src/main/java/com/rag/agent/metrics/AgentMetricsAspect.java` |
| 链路标签 | `backend/agent-service/src/main/java/com/rag/agent/metrics/AgentTraceTags.java` |
| 开关与导出配置 | `backend/agent-service/src/main/java/com/rag/agent/metrics/AgentMetricsSettings.java`、`AgentMetricsConfiguration.java` |
| 告警评估/入口 | `backend/gateway-service/src/main/java/com/rag/gateway/obs/AgentMetricsAlertEvaluator.java`、`AgentMetricsController.java` |
| Grafana 看板 | `deploy/observability/grafana/rag-agent-dual-engine-dashboard.json`（uid `rag-agent-dual-engine`） |
| Prometheus 规则 | `deploy/observability/prometheus/rag-agent-alerts.yml`、`prometheus.yml` |
| 观测栈编排 | `deploy/observability/docker-compose.observability.yml` |
| 文档 | `docs/observability/agent-metrics.md`（指标字典 10 节）、ADR-19 §15、nacos-guide §31 |

### 指标字典（Micrometer → Prometheus）

| Micrometer | Prometheus | 标签 |
|---|---|---|
| `rag.agent.run` | `rag_agent_run_total` | `engine_mode`、`mode`、`outcome` |
| `rag.agent.run.duration` | `rag_agent_run_duration_seconds`（含 `_bucket`） | `engine_mode`、`mode` |
| `rag.agent.tool.calls` | `rag_agent_tool_calls_total` | `tool_name`、`engine_mode`、`outcome` |
| `rag.agent.tool.duration` | `rag_agent_tool_duration_seconds` | `tool_name`、`engine_mode` |
| `rag.agent.approval` | `rag_agent_approval_total` | `approval_status`（created/approved/rejected/error） |
| `rag.agent.snapshot` | `rag_agent_snapshot_total` | `snapshot_status`（pending/resumed/rejected） |
| `rag.agent.engine.switch` | `rag_agent_engine_switch_total` | `from_engine`、`to_engine` |

### 配置键（Nacos `rag-gateway.yaml`，热生效）

| 键 | 默认 | 说明 |
|---|---|---|
| `rag.agent.metrics.enabled` | `true` | 总开关，false 时不产生 meter、切面直接短路 |
| `rag.agent.metrics.alert-enabled` | `true` | 告警评估开关 |
| `rag.agent.metrics.window-seconds` | `300` | 内存窗口长度（最小 30） |
| `rag.agent.metrics.min-samples` | `5` | 触发告警最小样本（最小 1） |
| `rag.agent.metrics.error-rate-threshold` | `0.2` | 错误率阈值（0~1） |
| `rag.agent.metrics.p95-threshold-ms` | `5000` | P95 阈值 |
| `rag.agent.metrics.evaluate-interval-ms` | `30000` | 评估周期（≥5000） |
| `rag.agent.metrics.alert-cooldown-seconds` | `300` | 同引擎同规则冷却 |
| `rag.agent.metrics.dashboard-url` | `/grafana/d/rag-agent-dual-engine` | 工单/详情里回链 |

### 门禁证据

| 门禁 | 结果 | 实测 |
|---|---|---|
| ① 指标导出 | ✅ | `GET /actuator/prometheus` 含 `rag_agent_run_total{engine_mode="spring-ai-alibaba",…}`、tool/approval/snapshot/switch 全组；`application="rag-gateway"`、`component="agent-engine"` 公共标签 |
| ② 开关热生效 | ✅ | Nacos 发布 `enabled=false` → 4s 后 `/internal/agent/metrics` 返回 `enabled=false`、pid 20044 不变、计数停增（1.0 → 1.0）；发布 `true` 后计数恢复（→2.0），业务答复长度 54/48/42 |
| ③ 链路标签 | ✅ | 日志行 `[traceId] [eng=spring-ai-alibaba tool=weather_forecast appr= snap=]`、`appr=created`/`appr=approved`、`snap=pending`；MDC 与 Tracer span 同时打标签 |
| ④ 双引擎隔离 | ✅ | `rag_agent_run_total` 两条序列：`spring-ai-alibaba`=6、`self-built`=4；`tool_calls_total` 按引擎分桶；`engine_switch_total{from=spring-ai-alibaba,to=self-built}`=1；E2E 两方向各 11/11 |
| ⑤ 看板可用 | ✅ | rag-prometheus healthy（19090）、rag-grafana 11.2.0（13000）；targets `host.docker.internal:18180` health=up；规则组 3 条加载；看板 uid 可查，8 个面板表达式经 `/api/ds/query` 实测 1/2/4/8 有数据、3/5/6/7 为 0（无失败/无切换时符合预期） |
| ⑥ 告警联动 P25 | ✅ | 评估器自动开工单 #25 `AGENT_P95_LATENCY`（`links.metrics=/actuator/prometheus`、`links.dashboard=/grafana/d/rag-agent-dual-engine`、detail 含 engine/窗口/样本）；Alertmanager 载荷 POST `/internal/agent/metrics/alerts` 开工单 #26（`engine=self-built`） |
| ⑦ 回归稳定 | ✅ | 全量单测 **1048**（common 55 / ai-bridge 83 / agent-toolkit 146 / rag-service 189 / rag-kb 367 / agent-service 100 / gateway 108），BUILD SUCCESS；双引擎 E2E 各 11/11 |

### 运维命令

```powershell
# 起观测栈（项目外挂命名卷，不碰业务容器）
docker compose -f deploy/observability/docker-compose.observability.yml up -d
# 抓取与规则
Invoke-RestMethod http://127.0.0.1:19090/api/v1/targets
Invoke-RestMethod http://127.0.0.1:19090/api/v1/rules
# 看板与指标状态
Start-Process http://127.0.0.1:13000/d/rag-agent-dual-engine   # Grafana admin/ragadmin2026
Invoke-RestMethod http://127.0.0.1:18180/internal/agent/metrics -Headers @{ 'X-Internal-Token'='rag-internal-2026' }
# 手动触发一次评估 / 接收 Alertmanager 回调
Invoke-RestMethod -Method Post http://127.0.0.1:18180/internal/agent/metrics/evaluate -Headers @{ 'X-Internal-Token'='rag-internal-2026' }
```

### 坑

1. `run_code` 里用 `Start-Process` 起的 java 会随程序结束被杀 → 长驻进程必须 `tools.pwsh run_in_background`；`job_kill` 不会杀 java 子进程，需 `Stop-Process -Id`。
2. 只打包 gateway（`-pl gateway-service`）会用本地仓库旧 agent-service jar，报「程序包 com.rag.agent.metrics 不存在」→ 必须 `-am`。
3. jar 被运行进程锁定时 repackage 失败（无法 rename `.jar.original`）→ 先停进程再打包。
4. `UserContextFilter` 白名单前缀写成 `/internal/agent/metrics/`（带尾斜杠）会拦掉 `GET /internal/agent/metrics`（controller 映射 `""`）→ 两个前缀都要加（§31 已记录）。
5. Prometheus 抓取用 `host.docker.internal:18180`（容器在 `rag-agent-net`，`extra_hosts` 映射 host-gateway）；`/actuator` 已在 UserContextFilter 白名单，鉴权由 InternalAuthFilter 兜底。

### 回滚

1. 软回滚：Nacos 发布 `rag.agent.metrics.enabled=false`（免重启，零埋点）。
2. 局部回退：删 `management.endpoints.web.exposure.include` 中的 `prometheus,metrics`，业务不受影响。
3. 代码回滚：`git revert` 本次提交 → 回到 P26 `b3a06f7`，双引擎能力保留。
4. 数据侧：无 DDL、无业务表变更；观测栈 `docker compose down`（命名卷保留）。

---

## P28 多模型资源池 + 按引擎路由（2026-11-26，feature/springai-alibaba-agent-main）

### 目标

在双编排引擎之上增加模型路由桥接层：多模型池化、双引擎隔离、权重/标签分流、熔断降级、健康探测、Nacos 热配置、模型维度可观测，且**不改 `AgentFacade` 签名**。

### 交付物

| 类别 | 文件 |
|---|---|
| 核心 | `backend/agent-service/src/main/java/com/rag/agent/modelpool/{ModelPoolProperties,ModelRouteSettings,ModelRouteContext,ModelRouteService,ModelRouter…,ModelCircuitBreaker,ModelPoolRegistry,ModelRouteMetrics,ModelRouteInterceptor,ModelRouteAuditService,ModelRouteAuditListener,RouteDecision}.java` |
| 桥接 | `modelpool/RoutingChatModel.java`（Spring AI `ChatModel` 装饰器）、`modelpool/RoutingModelGateway.java`（自研 `ModelGateway` 装饰器，`@Primary`） |
| 接线 | `engine/SpringAiChatModelProvider.java`（按开关返回路由/原模型）、`engine/AgentFacade.java`（入口写 `ModelRouteContext`，finally 清理） |
| 接口 | `internal/ModelPoolController.java`：`GET /internal/model-pool/list`、`GET /audit`、`POST /manual-switch`、`POST /probe` |
| 持久化 | `common-core` `ModelRouteEventEntity` + `ModelRouteEventRepository`；Flyway **V15** `rag_model_route_event` |
| 告警联动 | `backend/gateway-service/src/main/java/com/rag/gateway/obs/ModelCircuitAlertListener.java`（`MODEL_CIRCUIT_OPEN` → P25 工单，附 metrics/dashboard 链接） |
| 观测 | `deploy/observability/prometheus/rag-agent-alerts.yml` 新增 `rag-model-pool` 组；`deploy/observability/grafana/rag-agent-dual-engine-dashboard.json` 追加 4 面板 |
| 文档 | `docs/model-pool-and-routing.md`、`docs/adr/ADR-20-model-pool-routing.md` |
| 单测 | `backend/agent-service/src/test/java/com/rag/agent/modelpool/{ModelCircuitBreakerTest,ModelRouteServiceTest,ModelRouteSettingsTest,ModelRouteInterceptorTest}.java`（25 例） |

### 配置（Nacos `rag-gateway.yaml`）

`rag.model.route.enabled`（总开关）、`health-interval-seconds`、`breaker.{failure-threshold,failure-rate-threshold,window-size,open-seconds,half-open-probes,timeout-ms}`、`pools.<engine>[]`（id/provider/base-url/model/weight/priority/health-check/temperature）、`sticky[]`（model-id + user-ids/session-ids/spaces）。`ModelRouteSettings` 每秒重绑 + 1s 缓存。

### 门禁证据

| 门禁 | 结果 | 实测 |
|---|---|---|
| ① 配置热生效 | ✅ | 新增模型 1466ms 生效；`enabled=false` 后聊天正常且日志 `mdl= rte=` 为空（绕开路由），恢复后 `mdl=sa-main rte=ok` |
| ② 双引擎隔离 | ✅ | `engine-mode=self-built` + 手动切 `sb-flaky`：连续 3 次失败后 `rag_model_circuit_state{sb-flaky}=2`，同一时刻 `sa-flaky/sa-main/sb-main` 均 `0` |
| ③ 权重分流 | ✅ | `sa-main:70 / sa-backup:30`，10 次串行问答 `sa-main=7 / sa-backup=3`；sticky（alice→sa-backup）命中 `route_status=sticky` |
| ④ 熔断+降级 | ✅ | `sa-flaky`（死端口 11999）3 次失败 → OPEN → 请求由 `sa-main` 以 `route_status=fallback` 接管；审计 `CIRCUIT_OPEN`；P25 工单 `#28 MODEL_CIRCUIT_OPEN`；改回地址后半开→`CIRCUIT_CLOSE` 自动回切 |
| ⑤ 指标/链路 | ✅ | `/actuator/prometheus` 暴露 `rag_model_route_total{mode_id,model_provider,engine_mode,route_status}`、`rag_model_call_total{outcome}`、`rag_model_call_duration_seconds_bucket`、`rag_model_circuit_state`、`rag_model_health`；日志 `[eng=spring-ai-alibaba ... mdl=sa-main rte=ok]` |
| ⑥ 正交兼容 | ✅ | E2E demo 覆盖登录/会话/上传/RAG/工具/审批/回收站，SSE 与缓存无回归 |
| ⑦ 单测+E2E | ✅ | 全量 **1073**（common 55 / ai-bridge 83 / agent-toolkit 146 / rag-service 189 / rag-kb 367 / agent-service 125 / gateway 108）；双引擎 E2E 各 11/11 |

### 运维命令

```powershell
$h = @{ 'X-Internal-Token' = 'rag-internal-2026' }
Invoke-RestMethod 'http://127.0.0.1:18180/internal/model-pool/list' -Headers $h | ConvertTo-Json -Depth 6
Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/internal/model-pool/manual-switch' -Headers $h -ContentType 'application/json' `
  -Body (@{engine='spring-ai-alibaba';modelId='sa-backup';operator='ops';reason='incident'} | ConvertTo-Json)
Invoke-RestMethod -Method POST 'http://127.0.0.1:19090/-/reload'   # 重载 Prometheus 规则
```

### 坑

1. Spring AI `OpenAiChatModel` 默认 `RetryTemplate` 10 次指数退避，会把“切备用”拖到分钟级 → `RoutingChatModel.build()` 必须显式 `maxAttempts(1)` + `JdkClientHttpRequestFactory`（连接 3s / 读 `breaker.timeout-ms`）。
2. Micrometer `Gauge` 对 lambda 只持弱引用，被 GC 后导出 NaN → 健康 Gauge 的 `Supplier` 必须用 Map 强引用保活。
3. 熔断器窗口失败率分支会被历史失败触发 → 单测里测“连续失败清零”需把 `window-size` 调大、`failure-rate-threshold=1.0`。
4. Nacos 删除 dataId 不会让运行进程回退默认值（空内容刷新被忽略），要么发布显式默认值，要么重启。
5. Prometheus 规则文件变更后需 `POST /-/reload`（容器启动参数含 `--web.enable-lifecycle`），否则只加载旧组。

### 回滚

1. 软回滚：Nacos `rag.model.route.enabled=false`（4s 内生效，直连原单模型）。
2. 清空 `pools` / 删除路由 Bean。
3. `git revert <P28 commit>` 回 `f92847d`。
4. 观测侧删除 `rag-model-pool` 告警组与 4 个面板；`rag_model_route_event` 表可保留（无业务依赖）。

### 风险

- 熔断为进程内状态，集群多节点不共享；
- 手动覆盖不持久（重启丢失）；
- 健康探测依赖 `GET {base}/models`，不支持该端点的云端服务需 `health-check: false`；
- 审计表无自动清理。

---

## P29 难例挖掘与检索数据闭环（2026-11-26，feature/springai-alibaba-agent-main）

### 目标

复用 P23/P24 的 `rag_retrieval_sample`，补「清洗 → 四类难例分级 → SFT JSONL/CSV 导出 → 坏样本触发增量重索引」的离线闭环，在线检索/问答/反馈链路零改动。

### 交付物

| 类别 | 文件 |
|---|---|
| 清洗/挖掘/导出 | `backend/rag-kb/src/main/java/com/rag/kb/mining/{RetrievalSampleCleaner,HardCaseMiner,DatasetExporter,SampleJson}.java` |
| 重索引/编排 | `mining/{ReindexTrigger,MiningService,MiningConfiguration,MiningProperties,MiningMetrics,MiningAuditSink,MiningAuditPublisher}.java` |
| 实体/仓库 | `com.rag.kb.entity.ReindexTaskEntity`、`com.rag.kb.repository.ReindexTaskRepository` |
| 配置 | `backend/rag-kb/src/main/java/com/rag/kb/config/MiningEnvironmentPostProcessor.java`（`META-INF/spring.factories` 已注册） |
| 迁移 | `backend/gateway-service/src/main/resources/db/migration/V16__hardcase_mining.sql`、`init/mysql/init.sql` |
| 接口 | `backend/gateway-service/src/main/java/com/rag/gateway/kb/KbMiningController.java` |
| 检索侧 | `backend/rag-service/src/main/java/com/rag/rag/doc/DocService.java#reindexDocument`（先删 Milvus/BM25 旧切片） |
| 单测 | `backend/rag-kb/src/test/java/com/rag/kb/mining/{RetrievalSampleCleanerTest,HardCaseMinerTest,DatasetExporterTest,ReindexTriggerTest}.java`、`backend/gateway-service/src/test/java/com/rag/gateway/kb/KbMiningControllerTest.java`（15 例） |
| 文档 | `docs/adr/ADR-21-hardcase-mining-data-loop.md`、`docs/nacos-container-guide.md` §33 |

### 关键实现

- **清洗**：规范化去重、空/过短/过长过滤、空融合标 `lowQuality` 但保留、同 `docId+chunkIndex` 留最高分。
- **分级**：`ZERO_RECALL`（召回 < min-recall-chunks / 融合空 / hitCount<=0）、`LOW_SCORE`（三维均分 < 阈值或 badSample）、`HALLUCINATION`（反馈或标注）、`AB_DIVERGENCE`（`expId@version` 分组，最差组打标）。等级 `CRITICAL`（幻觉或 ≥3 标签）/`HIGH`（零召回或 2 标签）/`MEDIUM`。
- **导出**：JSONL `messages[system,user,assistant]` + `metadata`（含 strategySig/experimentSig/expId/version/traceId、positive/negative）；CSV 清单 16 列；批次号回写 `export_batch_id`，内容 SHA-256。零召回无正例不导出。
- **重索引**：`PENDING→RUNNING→SUCCESS|FAILED`，人工 `CANCELLED`；幂等键 `SHA-256(kbId#windowHours#epochBucket)` 前 32 位；活动任务仅 `PENDING/RUNNING` 去重，终态靠 `cooldownUntil` 防重；逐篇重查状态支持撤销；失败联动 P25 `MINING_REINDEX_FAILED` 工单。
- **异步**：`miningExecutor` 单线程（1/1/queue200），`/run` 只提交不等待；`@Scheduled(fixedDelay=60s)` + `autoMineIntervalMinutes` 节流。

### 门禁证据

| 门禁 | 结果 | 实测 |
|---|---|---|
| ① 离线异步不阻塞 | ✅ | `/run` 10 次 18–27ms（均值 20.6ms）；挖掘队列积压时 `/api/chat` `code=0`（9.4s，模型热）、`/report` 31ms；task1 失败生成工单 #32，在线不中断 |
| ② 难例分级准确 | ✅ | 24 条夹具 → hard=15，`ZERO_RECALL=4/LOW_SCORE=8/HALLUCINATION=4/AB_DIVERGENCE=5`，`CRITICAL=4/HIGH=8/MEDIUM=3`；9006–9010 双标签，规则文本含 `avg=2.0,best=5.0,delta=3.0` |
| ③ 导出合规 | ✅ | JSONL 11 行 3 messages，元信息齐全，5 行含 negative(docId=299)；CSV 表头 16 列；`X-Export-Batch=batch-20261126202239-38a30b`、Rows=11、SHA-256 返回 |
| ④ 幂等 | ✅ | task1 FAILED → task2 CANCELLED → task3 SUCCESS 2/2；重复触发 DUPLICATE、冷却期 COOLDOWN、撤销 15s 后可重建 |
| ⑤ 权限 | ✅ | bob READER report OK，export/trigger/cancel 全 1003；EDITOR 仍不可导出；非成员 report 1003；alice `__all__` 导出 11 行 |
| ⑥ 热生效+降级 | ✅ | interval 60→1 立即生效；enabled=false 后 run 9999/report 只读；reindex=false 返回 DISABLED；low-score 1.5 时 LOW_SCORE 8→3；恢复后回正，pid 24756 未变 |
| ⑦ 回归 | ✅ | 全量 **1088**（common 55 / ai-bridge 83 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 113）；双引擎 E2E `-SkipDemo` 各 **10/10**；`e2e-demo` 9/10，唯一失败为天气（Open-Meteo 外网不可达，非 P29 回归） |

### 运维命令

```powershell
$t=(Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/auth/login' -ContentType 'application/json' -Body (@{userId='alice';password='rag123456'}|ConvertTo-Json)).data.token
$h=@{'X-Auth-Token'=$t;'X-Device-Fingerprint'='ops'}
Invoke-RestMethod 'http://127.0.0.1:18180/api/kb/mining/report?kbId=kb-alice' -Headers $h | ConvertTo-Json -Depth 5
Invoke-RestMethod -Method Post 'http://127.0.0.1:18180/api/kb/mining/run' -Headers $h -ContentType 'application/json' -Body (@{kbId='kb-alice'}|ConvertTo-Json)
Invoke-WebRequest 'http://127.0.0.1:18180/api/kb/mining/export?kbId=kb-alice&format=jsonl' -Headers $h -OutFile '.\mining.jsonl'
```

### 坑

1. `ReindexTaskEntity/Repository` 放 `com.rag.kb.mining` 会因 `GatewayApplication` 只扫 `com.rag.kb.entity / com.rag.kb.repository` 启动失败 → 必须移到既有扫描包。
2. `countActiveByFingerprint` 若用 `status <> 'CANCELLED'`，FAILED/SUCCESS 会永久占指纹导致冷却后无法重试 → 只统计 `PENDING/RUNNING`。
3. `DatasetExporter` 行数上限若用 `lines.size()`，CSV 模式恒 0 不生效 → 用 `exported.size()`。
4. `KbRbacService.require(...)` 返回 `KbSpaceEntity`，Mockito 不能 `doNothing()`，要 `thenReturn(mock(KbSpaceEntity.class))`；READER 拒绝用 `doThrow`。
5. Docker MySQL 客户端必须用长选项 `--host=127.0.0.1`，短选项 `-h127.0.0.1` 会被 PowerShell 拆坏。
6. 中文路径写库必须走 `.sql` 文件 `docker cp` + `source`，直接在 `-e` 里传中文会被控制台编码替换成 `?`。
7. Nacos 覆盖式发布，改 `rag.mining.*` 时要保留整份 `rag-gateway.yaml`；删除 dataId 不会让运行进程回落默认值。

### 提交与数据清理

- commit **d49c424**（30 files，+3260 / −5），已 push `cd13b61..d49c424` 到 `origin/feature/springai-alibaba-agent-main`；main 保持 `b65c475`。
- 验证夹具（样本 9001–9024、10 条标注、任务 1–3、告警工单 #32）已清理，`rag_retrieval_sample` 回到 129 条、`mining_level` 非空 0 条、`rag_reindex_task` 0 条。
- 网关最终进程 pid 6276（`p29-gateway-final.log`），18180 健康 UP，Nacos 无 `engine-mode` 残留。

### 回滚

1. 软回滚：Nacos `rag.mining.enabled=false`（免重启）。
2. 局部关闭：`reindex-enabled=false` / `export-enabled=false`。
3. 代码回滚：`git revert <P29 commit>` → 回 P28 `cd13b61`。
4. 数据侧：`rag_reindex_task` 可导出后清空；样本表三列可置空，不动样本本体。

### 风险

- 单线程批处理，超大空间只处理窗口内前 `max-samples` 条；
- 重索引期间单文档切片短暂缺失，建议低峰执行；
- 导出含 query 与分片正文（≤2000 字符），仅 ADMIN 可下载；
- 规则阈值极端配置会放大/缩小难例量，报表 `thresholds` 可用于对齐。

## P30 多租户隔离 + 全链路脱敏 + 配额 + 全局审计总览（2026-11-26，已完成）

### 状态

| 项 | 结果 |
|---|---|
| 分支 / 基线 | `feature/springai-alibaba-agent-main`，基线 `41c7f08`；`main`=`b65c475` 未动 |
| 代码 | 完成（隔离 / 脱敏 / 配额 / 审计 / 指标 / V17 / 40 个新单测 / 文档） |
| 编译打包 | `mvn -B -o -DskipTests package` EXIT=0（8 模块 SUCCESS，jar 已最新） |
| 单测 | `mvn -B -o test` **BUILD SUCCESS，1138 全绿**（common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 140） |
| 运行态门禁①–⑦ | **全部通过**（证据见 `docs/multi-tenant-isolation.md` 第 13 节） |
| 双引擎 E2E | `-SkipDemo` 各 10/10（spring-ai-alibaba / self-built）；`e2e-demo` 10/10 |
| Git | P30 提交 **`3004341`** 已 push `origin/feature/springai-alibaba-agent-main`（基线 `41c7f08`） |
| 运行进程 | gateway 单进程 local（18180，pid 2708）；Ollama 运行中 |

### 已落地能力

1. **租户上下文**：`TenantContext`（ThreadLocal）+ `UserContextFilter` 从 token 注入 + MDC `tenant_id`；`TokenSession` 第 7 参 `tenantId`，老 token 回退 `tenant-default`；内部服务间用 `X-Tenant-Id`（`TenantHeaderFilter` 仅消费 `/internal/**`）。
2. **自动隔离**：25 实体 `@TenantId` + `TenantIdentifierResolver`（Hibernate 自动拼 `tenant_id` 条件）；`TenantGuard` 对 kb/会话/文档做兜底校验，命中计 `rag.tenant.cross_tenant_block{source,target}` 并抛 `TENANT_FORBIDDEN(1009)`→HTTP 403。
3. **脱敏**：`SensitiveMasker`（手机/身份证/邮箱/银行卡/自定义正则）覆盖日志（`%maskedMsg`）、SSE（`SseStreamPacket.mapTexts` + `MaskingSseSink`）、SFT 导出（JSONL/CSV，CSV 17 列含 `tenantId`）、审计 CSV、P25 工单；`rag.tenant.desensitize.*` 热刷新，支持按租户关闭。
4. **配额**：`TenantQuotaService` 5 类（文档/分片/会话/导出日/模型日），阈值取 `rag_tenant` 列、回退 Nacos；超限 `TENANT_QUOTA_EXCEEDED(1010)`→429，达 `alert-ratio` 生成/合并 P25 工单（Redis 按日去重）；入口接线：上传、建会话、聊天、两处导出、导入切片（`TenantQuotaHook`）。
5. **审计**：`GET /api/audit/global`（工具/模型路由/挖掘/重索引 4 类事件 UNION + 租户/时间过滤）、`GET /api/audit/export`（CSV + `X-Content-Sha256`）；`GET /api/tenant/overview` 租户大盘；平台超管看全租户、租户管理员仅本租户（越权 1009）。
6. **指标**：`rag_tenant_quota_usage{tenant_id,quota_type}`、`rag_tenant_cross_tenant_block{source,target}`、`rag_tenant_isolation_enabled`；P27/P28/P29 全部指标追加 `tenant` 标签。
7. **数据迁移**：Flyway **V17** — 25 表加 `tenant_id` + 索引 + 默认租户回填、新表 `rag_tenant`（默认 + tenant-b）、`users.tenant_role`。

### 已实测（早期运行态）

- alice（PLATFORM_ADMIN）`/api/tenant/list`、`/api/tenant/overview` 200，scope=ALL；
- carol（tenant-b / TENANT_ADMIN）越权三连：`/api/tenant/list` 1009、`/api/audit/global?tenantId=tenant-default` 1009、`/api/sessions` 空集（@TenantId 生效）；`/api/tenant/overview` 200 scope=tenant-b；
- 修复：审计聚合 MINING 段 `operator`→`feedback_operator`（原 `Unknown column 'operator'`）。

### 验证结果

- 门禁①–⑦全部通过：跨租户 403/1009 + `rag_tenant_cross_tenant_block_total=3`；日志/SSE/JSONL/CSV/审计 CSV 全掩码（DB 明文保留），`disabled-tenants` 热开关生效；配额 5 类拦截（会话 1010、导出 429、模型 1010）并生成 P25 工单 #34/#35；平台审计聚合与租户视角隔离；P22/P28/P29 指标自动带 `tenant` 标签；`rag.tenant.enabled` 热切换落库租户正确（#272 默认 / #273 tenant-b）。
- 过程中修复 4 个缺陷：审计 UNION collation、local SSE 绕过脱敏且切词漏掩（新增 `StreamingMaskSupport`）、`@Sensitive` 未解包 `ApiResponse`、`TenantConfigRefresher` 未回绑 `TenantProperties`。
- 复核命令与逐条证据见 `docs/multi-tenant-isolation.md` 第 13 节；坑位与启动步骤见 `docs/p30-handoff.md`。

### 回滚

1. `rag.tenant.enabled=false`（免重启回退空间权限）；2. `rag.tenant.desensitize.enabled=false`；3. `git checkout -- .` 丢弃未提交代码回 `41c7f08`（V17 数据保留）。

---

## P31 SLO 管控 + 慢查询隔离 + 热点熔断 + 优先级队列 + 采样回放（2026-11-27，已完成）

### 状态

| 项 | 结果 |
|---|---|
| 分支 / 基线 | `feature/springai-alibaba-agent-main`，口令基线 `29c109b`（实际起点 `fdfcc50`，仅 P30 文档差异）；`main`=`b65c475` 本地/远端未动 |
| 代码 | 完成（slo 包 19 类 + V18 + 48 新单测 + 文档） |
| 编译打包 | `mvn -B -o -DskipTests package` EXIT=0（8 模块 SUCCESS） |
| 单测 | `mvn -B -o test` **BUILD SUCCESS，1186 全绿**（common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 188；基线 1138 + 48） |
| 运行态门禁①–⑦ | **全部通过**（证据见 `docs/adr/ADR-23-slo-and-slow-query-isolation.md` §11.1 与 `docs/slo-operations.md` §9） |
| 双引擎 E2E | `-SkipDemo` 各 10/10（spring-ai-alibaba / self-built，pid 17120 未重启）；`e2e-demo` 9/10（唯一 FAIL 为天气 Open-Meteo 外网 12s 超时） |
| Git | P31 提交 **`1db53a5`**（42 files，+4201/−111）已 push `origin/feature/springai-alibaba-agent-main`；交接存档 `docs/p31-handoff.md` |
| 运行进程 | gateway 单进程 local（18180，pid 17120，health 全 UP）；Ollama 运行中 |

### 已落地能力

1. **多维度 SLO 阈值**：`SloRuleEvaluator` 按 `engine < tenant < kb < model` 覆盖合并（P95/P99/错误率/QPS/慢阈值），默认 3000/6000/0.2/200/800；`rag.slo.*` 全键 Nacos 热刷新，`SloConfigRefresher` 用「新实例绑定 + 整拷」确保撤回键不残留。
2. **快慢线程池隔离**：`PriorityThreadPoolExecutor`（PriorityBlockingQueue，`slo-normal-*`/`slo-slow-*`）+ `SloThreadPoolManager` 动态扩容；命中 `SlowQueryRegistry` 的请求走慢池，慢池堆积不挤占正常吞吐。
3. **热点 Key 熔断**：`HotKeyDetector` Caffeine 本地 + Redis 计数取 `Math.max`（修双计），超阈值走 `SloHotkeyBypassCache` 旁路（`steps=BYPASS`）或 `1014` 拒绝，产出 `rag_hotkey_trigger_total`。
4. **请求优先级**：`SloPriorityService` PLATFORM_ADMIN=0 / TENANT_ADMIN=1 / MEMBER=2；池满时低优先级 `1012`→429，高优先级直通 `pool=direct`。
5. **慢查询采样+回放**：`SlowQuerySampler` 有界队列异步落 `rag_slow_query_sample`（V18，含 traceId/入参/上下文/栈/耗时）；`/api/slo/slow-query/list|replay`，回放仅平台 ADMIN、高危 query `1016`、返回 `replayCount`。
6. **SLO 大盘与告警**：`/api/slo/{overview,rules,pool,hotkey/list}`；`SloAlertEvaluator` 15s 评估 P95/错误率/慢占比/热点风暴/池饱和 → P25 工单；指标 `rag_slo_breach_total`/`rag_slo_request_duration_seconds`/`rag_slow_query_total`/`rag_hotkey_trigger_total`/`rag_slo_pool_active|queue`，标签含 `tenant_id/kb_id/engine_mode/model_id/priority/slow_flag/hotkey_flag`。
7. **回退**：`rag.slo.enabled=false` 全关（直连 ChatService），可再单关 `rag.slo.hotkey.enabled` / `rag.slo.slow-sample.enabled`；代码 `git revert 1db53a5`；`rag_slow_query_sample` 可清空。

### 验证结果（门禁①–⑦）

- ① 热改 `tenants.tenant-default.p95Ms=1` / 多维阈值立即反映于 `/api/slo/rules`，pid 17120 不变；撤回后默认值 3000/200/{} 与池 32 全复原。
- ② 同 query 首跳 `pool=normal thread=slo-normal-1`，二跳 `pool=slow thread=slo-slow-1`。
- ③ `threshold=2` 二跳 `pool=bypass steps=BYPASS breach=HOTKEY_BYPASS code=0`，`rag_hotkey_trigger_total=1`。
- ④ QPS=1 → 429/1013；pool 1/1 并发 4 条 = 2×200 + 2×429 `code=1012`，`breach=PRIORITY_REJECTED`。
- ⑤ 采样入库、alice 回放 200、bob 403/1009、高危 403/1016、手机号 `138****5678`。
- ⑥ 多租户/脱敏/A-B/模型路由/难例挖掘零回归；carol 越权 403/1009；`ENGINE` detail 带 `model=sa-main/sa-backup`。
- ⑦ 1186 单测全绿、双引擎 E2E 各 10/10、demo 9/10（天气外网）。

### 偏差与遗留

- 慢池为「登记式」隔离：慢请求由 `SlowQueryRegistry` 标记后分流，非按耗时实时抢占；
- 宿主本轮曾发生容器集体丢失（7 个 rag-* 消失、8 命名卷与网络完好），已 `docker compose up -d` 恢复并核对数据（sessions 284/documents 144）；
- 采样队列有界，溢出丢弃并计数，不阻塞主链路；
- `e2e-demo` 天气用例依赖公网 Open-Meteo，内网环境会稳定 FAIL，属环境限制。

---

## P32 生产部署编排 + 优雅停机 + 分层探针 + 三套环境（2026-11-27，已完成）

### 状态

| 项 | 结果 |
|---|---|
| 分支 / 基线 | `feature/springai-alibaba-agent-main`，起点 `f468136`；`main`=`b65c475` 本地/远端未动 |
| 代码 | 完成（gateway `ops` 包 8 类 + `GracefulSseRegistry` + `MaskedJsonEncoder` + 3 Dockerfile + 3 Compose + 3 Nacos 模板 + 5 脚本 + 3 profile yml） |
| 单测 | `mvn -B -o test` **1206 tests / 0 failures / 0 errors**（基线 1186 + 新增 20：启动自检 5、startup 探针 4、聚合健康 3、SSE 注册表 5、停机编排 3） |
| 门禁①–⑦ | **全部通过**（证据见 `docs/production-deploy-guide.md` §11、`docs/adr/ADR-24-production-deployment.md` §7） |
| 双引擎 E2E | `-SkipDemo` 各 10/10（pid 12932 未重启）；`e2e-demo` **10/10**（含天气、RAG、审批、软删除） |
| Git | **cb1f630**「P32: 三套生产编排/优雅停机/分层探针/启动自检/JSON日志」；`main` 未动 |
| 运行进程 | gateway 单进程 local（18180，pid 12932，profile dev）验证后已停止；18180–18182 空闲 |

### 已落地能力

1. **三套隔离编排**：`rag-agent-prod-env` / `rag-agent-gray` / `rag-agent-dev`，各自 12 服务、12 组 `resources.limits`、独立网络与命名卷；prod 仅 gateway:18180 暴露，中间件全内网。
2. **镜像**：`deploy/docker/Dockerfile.{gateway,agent,rag}` 多阶段构建，JRE 17 + curl 健康检查 + `MaxRAMPercentage=75`；`.dockerignore` 排除 target/logs/docs。
3. **启动自检**：`DependencyProber` 8 项（MySQL/Redis/Milvus/MinIO/RabbitMQ/Nacos/Flyway/配置），每项 3s 超时；`fail-fast` 拒绝启动，非 fail-fast 仅 readiness DOWN。
4. **分层探针**：`/actuator/health/{liveness,readiness,startup}`；liveness 不依赖中间件避免重启风暴；readiness 聚合自检并 5s 缓存。
5. **优雅停机**：`GracefulShutdownManager` 状态机 RUNNING→DRAINING→TERMINATED；SSE 收 `finishReason=server_shutdown` completion 帧，停 MQ/线程池、注销 Nacos、30s 排空；DRAINING 新请求 503/5030。
6. **JSON 日志**：`MaskedJsonEncoder` 继承 Logback `JsonEncoder`，动态代理 `ILoggingEvent` 复用 `SensitiveMasker`；100MB×10、总 2GB。
7. **Nacos 模板与脚本**：三套 `rag-{env}.yaml` 覆盖 P26–P31 全部 `rag.*` 键；`deploy/reset-env/backup/restore/import-nacos-config` 均 PowerShell，备份带 SHA-256 manifest，恢复前校验。
8. **回退**：`rag.deploy.startup-check.enabled=false`、`rag.deploy.graceful-shutdown.enabled=false`、`deploy.ps1 -Action down`、`git revert`、`restore.ps1`。

### 验证结果（门禁①–⑦）

- ① 三套 `compose config --quiet` exit=0；prod 12 服务/12 limits/仅 18180；项目名与基线 `rag-agent-prod` 不重名。
- ② 正常实例 8 项全 UP（350ms）；RabbitMQ 断开实例 startup DOWN、readiness DOWN `down=["rabbitmq"]`，恢复后 ~9s 自动 UP；fail-fast 与 Flyway=99 实例 exit 1。
- ③ 活跃 SSE=1 时 drain：客户端收到 `server_shutdown` 帧，新请求 503，6 步耗时 0/4/1832/511/21/0ms。
- ④ JSON 逐行可解析，MDC 含 traceId/tenant_id/model-provider/route-status/model-id/engine-mode。
- ⑤ backup 37KB SQL + 5.8MB 卷包 + manifest；reset 删卷；restore 校验/恢复/导入/命中 marker；`-KeepData` 保留卷；篡改备份 exit=1。
- ⑥ 1206 单测全绿，P26–P31 零回归。
- ⑦ 双引擎 E2E 各 10/10、e2e-demo 10/10。

### 偏差与遗留

- prod 全栈 12 服务未在本机实跑（7.6GiB 内存 + 姊妹项目并发），门禁①以静态断言为主，prod 仅实测 MySQL 单服务备份/恢复；运行时探针/停机/日志在 dev 单进程网关上取证。
- Docker 镜像未在门禁内实际构建（多阶段 Maven 首次需联网拉依赖）。
- 100MB 日志轮转配置生效但未生成 100MB 文件验证滚动。
- Windows 宿主无 SIGTERM，本机用 `POST /api/ops/deploy/drain` 模拟；容器 `docker stop` 走 JVM shutdown hook。
- **事故与修复**：prod Compose 初版项目名与基线同为 `rag-agent-prod`，`deploy.ps1 -Env prod -Action up -Services rag-mysql` 重建了基线 MySQL 容器；已删除误建容器、用根 `docker-compose.yml` 恢复原容器与 `rag-mysql-data`，核对 users/sessions/documents 非空；prod 项目名固定为 `rag-agent-prod-env`。
- `GracefulSseRegistry` 与 P5-A 的 `SseSessionRegistry` Bean 名冲突，已改名，旧类未动。
