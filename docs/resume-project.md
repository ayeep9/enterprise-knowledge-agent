# 简历项目描述

下面两版都按后端实习简历的写法整理。精简版适合一页简历，详细版适合项目经历单独占一块。技术名词保留，但不堆砌；面试时能被追问的点尽量留下。

## 精简版

**企业私有知识库 Agent｜Java / Spring Cloud Alibaba / Spring AI Alibaba**

- 设计双引擎 Agent 架构：Spring AI Alibaba `ReactAgent` 作为主引擎，自研 ReAct 状态机作为可回退实现，通过统一 Facade 做引擎路由、Nacos 热切换和异常降级；用工具适配层把一套工具定义同时暴露给两套引擎，高危工具不进入模型可调用列表。
- 实现混合检索链路：Milvus 向量召回 + BM25 召回，按用户可见文档做权限过滤，支持 RRF、线性加权、原始分三种融合策略的 SPI 扩展与 A/B 实验；检索结果做 Caffeine + Redis 两级缓存，缓存 key 带策略签名和实验签名，避免切策略后读到旧排序。
- 搭建检索质量闭环：异步采样、人工三维标注、五类用户反馈、负反馈回流样本、定时诊断和告警工单，支持难例分级与 SFT 数据导出。
- 完成多租户改造：核心业务表统一 `tenant_id`，基于 Hibernate `@TenantId` 做自动过滤，叠加空间 RBAC 和资源归属校验；日志、SSE、导出、审计工单统一脱敏，按租户做文档/切片/会话/导出/模型调用五类配额。
- 做稳定性治理：模型池加权路由、粘性、熔断和备用接管；入口 SLO 规则、QPS 限流、优先级线程池、慢查询隔离、热点 Key 旁路；启动自检、分层健康探针、优雅停机和三套 Docker Compose 环境编排。

## 详细版

**企业私有知识库 Agent**

**项目描述**：面向企业内网的知识库问答系统，支持文档导入、混合检索、Agent 工具调用、SSE 流式回答、人工审批、检索评估与多租户管理。后端按网关、Agent、RAG 三个服务拆分，同时保留单进程 local 模式，方便在开发机上直接跑通。技术栈为 Java 17、Spring Boot 3.5、Spring Cloud Alibaba、Spring AI Alibaba、LangChain4j、Milvus、MySQL、Redis、RabbitMQ、Nacos、Docker Compose。

**主要工作**：

- **双引擎与工具层**：以 Spring AI Alibaba 的 `ReactAgent` 为主引擎，保留自研 ReAct 状态机作为回退；`AgentFacade` 按配置选择引擎，Spring AI 调用异常时自动降级，并在响应步骤里暴露实际引擎、是否回退和模型 id。实现 `ToolAdapter`，把项目原有的 `Tool` 定义双向适配成 Spring AI `ToolCallback`，统一注入用户 id、可见文档 id，高危工具默认不暴露给模型。
- **审批与流式**：高危意图进入 `WAITING_APPROVAL`，用 CAS + 分布式锁保证审批幂等，落 `rag_agent_snapshot` 快照，批准后重新加载上下文并用“原 query + 审批结果”续跑；拒绝、重复审批、上下文丢失分别走明确错误码。SSE 支持逐 token 输出、事件序号、断连取消和停机 close 帧，流式内容做尾部保留式脱敏，避免敏感串被 chunk 切断后漏掩码。
- **混合检索与缓存**：实现向量 + BM25 双路召回、权限过滤、去重和重排；融合策略做成 SPI，支持 RRF、线性加权、原始分，配置存 Nacos，可灰度关闭，异常自动回退 RRF。检索缓存分 Caffeine 本地和 Redis 共享两级，key 包含参数签名、策略签名、实验签名和可见文档哈希，支持文档/空间级精准失效、预热和命中率指标。
- **评估与难例闭环**：检索后异步采样，不阻塞主链路；提供人工三维评分（召回完整性、结果精准度、答案有用性）和坏样本标记；用户负反馈达到门槛后自动回流为样本；定时任务按窗口聚合指标，规则 SPI 识别零召回、低分、幻觉、A/B 差异，去噪合并后生成告警工单；支持难例分级、SFT JSONL/CSV 导出和坏样本增量重索引。
- **权限、租户与脱敏**：实现空间级 RBAC（OWNER/ADMIN/EDITOR/READER）和租户级资源归属校验；核心表统一加 `tenant_id`，基于 Hibernate `@TenantId` 自动过滤，平台级原生 SQL 显式带租户条件；提供文档数、切片数、会话数、导出频次、模型调用五类配额，超限返回 429 并联动告警；日志、SSE、CSV/JSONL 导出、审计工单统一走脱敏组件，支持按租户开关和 Nacos 热更新自定义规则。
- **稳定性与交付**：模型池支持权重、手动指定、粘性、健康度和优先级路由，熔断粒度为 `(engine, modelId)`，备用模型只接管一次；网关做 SLO 规则解析、QPS 预检、优先级线程池、慢查询隔离和热点 Key 旁路；服务提供启动自检、liveness/readiness/startup 探针、优雅停机和 drain 接口；用三套 Compose 区分 prod/gray/dev，中间件不暴露宿主端口，日志 JSON 化并按 100MB × 10 轮转，配套备份/恢复/重置脚本。
- **工程质量**：Flyway 管理 V1–V18 迁移；RabbitMQ 处理文档导入和审批执行，带 TTL 退避、死信队列和消费幂等；全项目约 1200 个测试用例，覆盖双引擎、审批恢复、缓存切面顺序、租户越权、配额、SLO 隔离、模型熔断和停机流程。

**技术栈**：Java 17、Spring Boot 3.5、Spring Cloud Alibaba、Spring AI Alibaba、LangChain4j、MyBatis/JPA、MySQL、Redis、RabbitMQ、Milvus、MinIO、Nacos、Sentinel、Seata、Prometheus、Grafana、Docker Compose。
