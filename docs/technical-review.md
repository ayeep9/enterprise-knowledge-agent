# 技术复盘：这套知识库 Agent 是怎么长出来的

这份文档记录开发过程中真实遇到的事故、返工和取舍，不是功能清单。有些地方现在的实现也不算漂亮，只是当时在“能回退、能解释、别把数据搞坏”这三个约束下选了相对稳的做法。

## 起点和约束

项目最早是一个单体 Spring Boot 应用，文档上传、切片、向量化、检索、问答都在一个进程里。演示够用，但一上真实文档就暴露三个问题：上传接口同步跑几十秒、检索结果没法评估、模型只有一个本地 Ollama 地址。后面所有的改造基本都围绕这三件事。

开发环境是一台 Windows 机器，7.6 GiB 内存，Docker Desktop 里还跑着姊妹项目。这个条件直接限制了很多选择：不能假设有 K8s，不能随便加中间件，容器端口和数据卷必须和别的项目隔开；Nacos、Seata、Milvus 同时起来内存就紧张。所以架构上一直保留“单进程 local 模式”，远程拆分是能力，不是运行前提。

另一个约束是可回退。新功能基本都带开关，出问题能切回旧路径。这不是为了好看，是因为有几块改造直接动主链路（引擎、租户、SLO），没有开关根本不敢上。

## 双引擎：为什么留两套

最初 Agent 是自己写的状态机：`IDLE -> RUNNING -> TOOL_WAIT -> WAITING_APPROVAL -> COMPLETED/FAILED`，意图识别、工具调用、审批挂起、恢复都在这套状态机里。它的好处是所有分支都看得见，审批被拒、上下文丢失、重复审批这些异常能精确处理。坏处也很明显：ReAct 循环、消息拼装、流式增量、工具参数解析都要自己维护，模型或框架一升级就得跟着改。

后来引入 Spring AI Alibaba 的 `ReactAgent`，把主引擎切过去。原因不是“框架更先进”，而是它已经把 ReAct 循环、工具回调、流式消息这些通用部分做完了，能少维护一大块代码。但自研状态机没有删：一是审批挂起/恢复的行为需要完全可控，二是框架调用出问题时要有回退路径。`AgentFacade` 就是干这个的，按 `rag.agent.engine-mode` 选引擎，Spring AI 异常且允许回退时走自研，`steps` 第一项固定塞一个 `ENGINE` 事件，把实际引擎、是否回退、模型 id 暴露出来。

两套引擎带来的麻烦比预想多。最直接的是 `steps` 结构不一样：自研引擎的步骤是状态机推进出来的，Spring AI 的是框架事件转出来的，前端和测试不能假设字段完全一致。后来统一成“至少有 `ENGINE` 和 `ANSWER`，其余步骤按引擎各自解释”，没有强行抹平。另一个麻烦是审批恢复：Spring AI 的会话状态在 `ReactAgent` 里，进程重启后拿不回来，只能把 query、消息、待执行工具、参数落快照，批准后用“原始 query + 审批结果”重新喂给模型续跑。这个方案不完美，模型可能重复推理，但比把框架内部状态序列化下来可靠。

还有一个实现细节：`ReactAgent.call()` 抛的是受检异常 `GraphRunnerException`，不能直接往外扔，统一包成 `IllegalStateException` 并带上“SpringAI 推理失败”前缀，否则上层没法区分是业务错还是框架错。流式方法 `streamMessages` 在父类 `Agent` 上，不在 `ReactAgent` 上，第一次找的时候在子类里翻了半天。

## 桥接层踩的坑

模型接入没有直接绑死某一家 SDK，而是在 `ai-bridge` 里用 LangChain4j 的 `AiServices` 做桥接，底层再收敛到 Spring AI 的 `ChatModel`。这样换模型只改 `base-url`、`api-key`、`model` 三个配置，不用动业务代码。桥接层的代码量不大，但细节很容易错：

- `base-url` 有的服务商带 `/v1`，有的不带。代码里如果无脑拼 `/v1/chat/completions`，遇到已经带 `/v1` 的地址就变成 `/v1/v1/chat/completions`，直接 404。后来加了 URL 归一化，先判断尾部再拼。
- 流式响应的 usage 有时在最后一个 chunk，有时完全没有。统计 token 不能假设一定有，拿不到就记 0，不能因为解析失败把整个流断掉。
- LangChain4j 的消息角色和 Spring AI 不完全一一对应，`system`、`user`、`assistant`、`tool` 四种转换要单独测，尤其是工具调用后的 `tool` 消息。

这块的教训是：桥接层不要追求“统一所有差异”，只统一项目实际用到的部分，剩下的显式抛错。越想抹平，越容易在某个模型上出怪问题。

## 流式、断连和停机

SSE 最初只是把最终答案分片发出去，后来改成模型原生逐 token。改完之后问题集中在“连接生命周期”上：浏览器关页面、网络断、网关超时、服务停机，这四种情况如果只靠 `SseEmitter` 的默认行为，会出现上游模型还在生成、线程还占着、注册表里的 session 没人清。

现在的做法是每个 SSE 连接注册一个 `sessionId/traceId`，`onCompletion`、`onTimeout`、`onError` 都走同一个清理逻辑，取消上游订阅、从注册表移除、释放 emitter。停机时 `GracefulShutdownManager` 先把状态置 `DRAINING`，新请求返回 503，然后给所有活跃 SSE 推一个 `finishReason=server_shutdown` 的 completion 帧，等一小段时间再关连接。这个帧不是装饰，前端收到后可以明确告诉用户“服务在重启”，而不是显示一个莫名其妙的网络错误。

脱敏和流式也有冲突。手机号、身份证这些敏感串可能被切在两个 chunk 里，逐块正则匹配会漏。后来的 `StreamingMaskSupport` 采用“尾部保留”：不确定结尾是否完整的部分先不发出，等下一个 chunk 到了再判断，flush 时再补。代价是最后一个 chunk 可能延迟几毫秒，但至少不会把 `13812345678` 拆成两段各自漏过去。这个逻辑写测试时容易想当然，`holdTailLength("abc1381234")` 返回的是整个串长度，因为从 `1` 开始就可能是手机号前缀，不能只保留最后几位。

## 检索：切面顺序和缓存 key 是两次真正的返工

检索链路是“向量召回 + BM25 召回 -> 权限过滤 -> 融合 -> 去重 -> 重排”。融合策略做成了 SPI，RRF、线性加权、原始分三套，配置在 Nacos 里，按请求读，支持灰度关闭。这里踩的第一个坑是缓存 key。

策略从 RRF 切到线性加权后，检索结果变了，但缓存还是命中旧结果。原因是 key 只包含 query 和 `visibleDocIds`，没包含策略参数。后来在 key 里加 `strategySig`（策略名 + 权重 + rrfK + normalize），A/B 实验再加 `experimentSig`。key 变长、命中率略降，但不会读到另一套策略的结果。

第二个坑更隐蔽：评估采样切面的顺序。采样切面一开始放在缓存切面里面，逻辑上没错——只有真正走检索才采样。但缓存命中时根本不进检索方法，采样切面也不执行，结果报表里的缓存命中率永远是 0。后来把采样切面调到 `LOWEST_PRECEDENCE - 10`，放在缓存切面外层，缓存命中也能记一笔“命中但未采样”。这个 bug 不是靠看代码发现的，是对着报表数字觉得不对才反查出来。

缓存本身是 Caffeine + Redis 两级，key 带版本前缀、租户/空间 scope、参数签名、query hash、可见文档 hash、策略签名、实验签名。失效分精准失效和按空间失效，文档删除/恢复/重索引都会发消息。这里没有追求强一致，允许一个很短的窗口读到旧结果；如果要强一致，就得在检索前查版本号，代价是每次多一次 Redis 往返。

还有一个已知边界：缓存切面只在 classpath 含 `rag-kb` 的进程里生效。gateway 单进程 local 模式有缓存，rag-service 独立进程没有。这不是漏配，是当时不想为了缓存把 `rag-kb` 塞进 rag-service 后造成循环依赖。真要补，得把缓存抽到 common 层或者单独做一层代理。

## 异步导入和索引一致性

最开始上传是同步的：接收文件、解析、切片、调 Embedding、写 Milvus，全在 HTTP 请求里。小文件几秒，大文件 20–60 秒，网关和浏览器都超时；失败之后任务状态也没有，用户只能重传。后来拆成“受理”和“处理”两段：HTTP 只做校验、落 MinIO、写任务表、发 RabbitMQ，消费者慢慢处理。

消费者的状态是 `PARSING -> CHUNKING -> EMBEDDING -> SUCCESS`，失败进重试队列，用 TTL + 死信队列做退避，超过次数进 DLX 人工重推。重复消息按 `taskId` 幂等，处理前先看任务状态，避免重投把同一文档写两遍。

BM25 索引是另一个坑。它原本在内存里，启动时从 Milvus 拉切片重建。有一次重启后检索只剩向量结果，BM25 命中 0，查日志发现重建是异步的，启动完成后还没跑完。后来加了本地文件快照 `data/bm25/bm25-index.tsv`，启动直接加载，143 个切片大约 17ms；快照不存在或损坏再从 Milvus 重建。这个方案很土，但比引入 Elasticsearch 省一个中间件，适合当前万级切片的量。

删除文档时三个存储要一致：MySQL 元数据、Milvus 向量、BM25 倒排。现在的顺序是先软删元数据，再删索引；索引删除失败把 `clean_state` 置 `CLEAN_FAILED`，由重试任务补删。不能只记一条 warn 就返回成功，否则会出现“文档列表里没了，但检索还能召回”的脏数据。

## 多租户：共享库下的逻辑隔离

这个项目没有从单体拆成独立数据库，所有租户共用一个库。租户隔离靠 Hibernate 6 的 `@TenantId` 加 `CurrentTenantIdentifierResolver`，实体上标了 `tenant_id` 的查询会自动带条件。选它是因为项目本来就是 Spring Data JPA，手写切面改 SQL 太容易漏；`@TenantId` 至少在框架层兜了一层。

但 `@TenantId` 不是万能的。平台级的审计总览、租户列表、跨租户统计必须用原生 SQL，这些查询会绕过自动过滤，只能手写 `tenant_id` 条件。代码里对此有注释，也有测试专门覆盖“漏写条件不能返回别的租户数据”。这是共享库方案的固有代价，换成独立库/独立 schema 才能从根上解决。

登录是另一个特殊点。用户输入账号密码时还没有租户上下文，不能用带 `@TenantId` 的查询，否则默认租户下找不到其他租户的用户。这里用 `nativeQuery` 显式跨租户查 `users`，登录成功后再把 `tenantId` 写进 token 和 `TenantContext`。老 token 没有 `tenantId` 字段，反序列化后是 null，统一回退到默认租户，避免升级瞬间所有人掉线。

越权校验分两层：`KbRbacService` 管空间角色（OWNER/ADMIN/EDITOR/READER），`TenantGuard` 管资源归属（这个 session/doc/kb 是不是当前租户的）。只做角色不够，A 租户的 ADMIN 不能操作 B 租户的资源。越权时记 `rag_tenant_cross_tenant_block`，返回 `TENANT_FORBIDDEN`，部分查询接口故意返回 HTTP 200 + `code=1003`，避免通过状态码枚举资源。

脱敏做在四个出口：日志（Logback `%maskedMsg`）、SSE（`MaskingSseSink`）、导出（CSV/JSONL 逐字段）、审计工单（查询时掩码）。数据库里仍是明文，因为检索和审计需要原值；如果连库都加密，密钥管理和查询性能是另一摊事。这个取舍在文档里写清楚了，不算“已做到全链路加密”。

## 模型路由：默认重试把故障切换拖成分钟级

模型池按权重选实例，支持手动指定、粘性、健康度、优先级，熔断粒度是 `(engine, modelId)`。这部分逻辑不复杂，真正的事故在 HTTP 客户端。

Spring AI 默认的 `RetryTemplate` 会做 10 次指数退避。主模型地址不可达时，一次调用要重试很久，熔断器还没来得及切备用，上游请求已经超时了。表现就是“明明配了备用模型，故障时还是几分钟不可用”。后来把 `RoutingChatModel` 的 `retryTemplate` 改成 `maxAttempts(1)`，连接超时 3 秒，读超时取熔断配置的 `timeout-ms`，失败立刻抛给路由层切备用。切备用只做一次，备用也失败就返回错误并告警，不再无限重试。

监控也踩了一个小坑：`Gauge` 注册时用的是弱引用，`ModelRouteMetrics` 里临时创建的 `Supplier` 被 GC 掉，Prometheus 抓到的值是 `NaN`。后来用 `Map<String, Supplier<Double>>` 强引用住，指标才稳定。这类问题不会报错，只会让看板看起来“坏了”。

## SLO、线程池和热点

SLO 的规则解析顺序是 model > kb > tenant > engine > 默认值，阈值包括 P95/P99、错误率、QPS、慢查询线。入口过滤器做 QPS 预检和优先级判断，正常请求进 normal 池，命中慢查询标记的进 slow 池。慢查询标记不是按 SQL 执行时间实时判断，而是同一个归一化 query 第二次出现才隔离，所以第一次仍然走 normal 池。这是为了不把偶发慢请求误判成慢查询，代价是第一次慢请求保护不到。

线程池用 `PriorityBlockingQueue`，优先级来自租户角色：平台管理员 0，租户管理员 1，普通成员 2。队列满时低优先级返回 `1012`，高优先级直接走调用线程（`pool=direct`），避免管理员也被挡在门外。这里没有做“预留槽位”，高优先级直通会短暂绕过池限制，属于有意的取舍。

热点 Key 用 Caffeine 本地计数 + Redis `INCR`，阈值到了之后旁路缓存：有缓存直接返回，没有缓存返回 `1014`。早期本地和 Redis 各记一次，一次请求算两次，阈值提前触发；后来取 `Math.max(local, redis)`，仍然不是精确值，但至少不会双计。热点检测的 key 是归一化后的 query（压缩空白、截断 200 字符），不做语义聚类，所以同义问法不会合并。

`SloProperties` 的字段绑定也翻过车：YAML 写的是 `slow-sample`，Java 字段叫 `sample`，Spring Boot 宽松绑定对不上，配置一直用默认值。改成 `slowSample` 后正常。这类问题很隐蔽，因为不报错，只是行为不对。

还有一个响应头的问题：`X-Slo-Pool`、`X-Slo-Breach` 一开始在过滤器的 `finally` 里写，但那时响应头已经写出，加不上去。后来移到 `ChatController` 里、在写响应体之前设置。SSE 场景下响应头更早发出，这些头只能放弃。

## 部署：一次差点把基线数据搞没

三套 compose（prod/gray/dev）的目录和端口是分开的，但项目名一开始没分开：prod 和根目录的基础编排都叫 `rag-agent-prod`。`docker compose up` 时 Docker 认为它们是同一个项目，把基础环境的 MySQL 容器重建了，挂载也换成了新卷。发现后立刻停掉新容器，用原来的 `rag-mysql-data` 恢复，逐表比对行数才确认数据没丢。之后把 prod 项目名改成 `rag-agent-prod-env`，和基础环境彻底分开。

这件事之后加了两条规矩：任何 compose 操作前先 `docker compose config` 看项目名和卷名；`reset` 脚本必须显式确认项目前缀，不能按“当前目录”猜。备份脚本也补了 SHA-256 校验，恢复前先验包，避免拿到半截备份。

MinIO 的匿名卷也是类似的问题。镜像里声明了 `VOLUME /data`，不显式挂载时 Docker 会自动建匿名卷，`docker volume ls` 里看着不显眼，删容器就丢。后来加了一个命名卷占位，真实数据仍然在 `/minio_data`。这类“镜像自带 VOLUME”的坑，不看 `docker inspect` 很难发现。

优雅停机在 Windows 上没法真测 SIGTERM，容器里 `docker stop` 走的是 JVM shutdown hook，本地开发用 `POST /api/ops/deploy/drain` 触发同一套流程。停机顺序是：置 DRAINING、拒新请求、给 SSE 推 close 帧、停 MQ 消费者、等线程池、注销注册、超时强退。测试里出过一次事故：`GracefulShutdownManagerTest` 真的调了 `System.exit(0)`，Surefire 被直接杀掉，表现为“测试跑到某个类就静默结束”，一开始还以为是 OOM。后来加了 `setExitAction(Runnable)` 测试钩子，生产默认仍然是 `System.exit(0)`。

prod 全栈没有在这台 7.6 GiB 的机器上完整跑过。三个业务服务加七个中间件，再加上姊妹项目，内存不够；只做了 `docker compose config` 静态校验、镜像构建和 dev 环境实测。这一点在 README 和部署文档里都写了，不能因为“编排写完了”就说生产验证过了。

## 环境和测试上的零碎坑

- Windows 上运行中的 jar 被 JVM 锁住，`mvn package` 重命名 `.jar.original` 会失败。只能先停进程再打包，或者接受 `clean` 之后重新构建。
- Nacos 发布配置用 `curl` 拼 URL 传 `content`，中文和特殊字符经常返回 HTTP 000；改用 `Invoke-WebRequest -Body @{dataId;group;content}` 表单提交才稳定。删除 dataId 不会让运行中的进程立刻回默认值，空内容刷新会被忽略，要么重启，要么显式发布默认值。
- Mockito 对同一个方法第二次 `when(...)` 会触发第一次的 stub，尤其是带 `any()` 的重载。改成 `doReturn/doThrow` 才符合直觉。
- PowerShell 里函数名 `H` 和内置别名 `h`（Get-History）冲突，定义完调用的是历史记录，不是函数。改成 `Hdr` 解决。
- `docker exec mysql -e` 传中文会 mojibake，查询条件对不上。后来用 `--default-character-set=utf8mb4`，或者把中文转成十六进制再 `CONVERT(0x... USING utf8mb4)`。
- 用 `mvn -pl` 必须在 `backend` 目录下执行；`-Dsurefire.failIfNoSpecifiedTests=false` 在 PowerShell 里要整体加引号，否则被拆成两个参数。

## 如果重做，会改什么

1. 租户隔离如果一开始就知道要支持多租户，会优先考虑独立 schema，而不是共享库 + `@TenantId`。后者开发快，但原生 SQL、跨租户统计、数据迁移都要额外小心。
2. SLO 滑窗现在是单进程内存，多实例部署时每个实例各算各的，Grafana 上看到的是多个局部值。真要跨实例，得把窗口数据放 Redis 或者交给 Prometheus 做聚合。
3. 慢查询隔离目前是“第二次才隔离”，第一次保护不到。如果以后有明确的慢 SQL 名单，可以结合执行计划或表名做前置判断，而不是只靠 query 归一化。
4. 两套引擎的 `steps` 结构差异一直存在，前端做了兼容分支。长期看应该定义一套中立的步骤模型，两个引擎都往这个模型转，而不是让前端理解两套。
5. 审批快照只置终态，没有定时清理。数据量不大时无所谓，时间长了 `rag_agent_snapshot` 会积累，需要加 TTL 或归档任务。

## 边界清单

- 多租户是逻辑隔离，不是物理隔离；共用 MySQL、Redis、Milvus，故障域没有分开。
- 检索缓存只在包含 `rag-kb` 的进程生效，rag-service 独立进程没有。
- SLO 滑窗、热点计数、优先级队列都是进程内状态，不跨实例。
- 模型熔断状态在进程内，重启后清零；没有做集群级熔断。
- BM25 是本地文件快照，适合万级切片，不适合百万级；多实例各一份，更新不保证同时。
- prod 编排没有在真实生产规格上跑过，资源限制值是估算的，需要按实际压测调。
- 脱敏是规则匹配，不是 NLP 识别；姓名、地址这类没有固定格式的敏感信息覆盖不到。
- 审批恢复靠“重新喂 query + 审批结果”，模型可能重复推理，不保证和挂起前的思维链完全一致。

## P29 修复后边界更新

- Seata 默认关闭；开启时必须显式给 `SEATA_GROUPLIST`，启动前校验 TC 连通性，不可达直接失败。没有 Seata 集群时 AT 事务不可用，这是既定降级路径。
- readiness 依赖探测有 2500ms 总预算，超时直接 DOWN；预算内探测是并发发起的，慢依赖不再拖住整条链路，但极端情况下会牺牲探测精度。
- 优雅停机顺序改为：自研 drain（下发 `server_shutdown` 帧、排空 SSE、停 MQ/线程池、注销 Nacos）→ Tomcat graceful shutdown。`stop_grace_period` 必须 ≥ drain 窗口 + 收尾时间，prod 配 45s。
- Embedding 地址为空默认仅告警，不阻断启动；需要强约束时打开 `RAG_DEPLOY_FAIL_ON_EMBEDDING_MISSING`。
- Flyway V12/V16 已幂等化，存量库存在旧校验和时需要一次性 `flyway repair`，否则启动会 validate 失败。
- 未知路由统一 404/4040，不再落 500 兜底；业务异常原有 200+业务码语义保持不变。

## 审批、工具链和配置审计补齐后的边界（P30）

这轮补的是“接口有、链路不完整”的四件事：审批只有兜底没有业务路由、工具调用没有明细指标、Nacos 配置变更没有审计、工具调用没有 SSE 明细帧。实现上尽量复用已有能力，没有新建角色体系，也没有改 SSE 的既有事件。

- 审批审计放在网关侧，而不是 agent 服务里。原因是 `agent.call-mode` 有 local 和 remote 两种：local 直接调 `HumanApprovalService`，remote 走 Feign，只有在网关出口写 `approval_audit` 才能两条路都留痕，也能拿到 `traceId`、`sessionId`。代价是网关多一次同步 insert，写失败只 `warn`，不回滚审批。审计字段里的操作人取当前登录用户，`traceId` 取 MDC，缺失时留空。
- 审批 RBAC 复用 `SloPriorityService` 的角色解析（平台管理员 / 租户管理员 / 成员），没有单独建角色表。这样不用改用户模型，但角色缓存 5 分钟，管理员变更最坏 5 分钟后才生效；跨租户访问在控制器里先加载审批单再比对 `tenantId`，不依赖 Hibernate 的自动租户条件，避免“查不到”和“无权”混在一起。
- 撤销审批走 CAS 到 `CANCELLED`，不物理删除。审批单是审计证据，删了就说不清谁在什么时候撤过什么。修改只允许 `PENDING`，且只允许申请人本人或管理员。
- 工具指标不把入参/出参放进 tag，基数会爆炸；tag 只保留 `tool_name`、`engine_mode`、`tenant`、`space`、`outcome`、`error-type`，耗时用直方图。入参/出参摘要进结构化日志（`[ToolDetail]`）和 `agent_tool_audit`，排查时按 `traceId` 关联。`space` 先从工具入参取 `spaceId`，没有就退 `kbId`，再没有记 `unknown`。
- `ToolMetricsSink` 接口放在 `common-core`，原因是 `agent-service` 只依赖 `common-core` 和 `rag-service`，不依赖 `agent-toolkit`；放 toolkit 里会形成反向依赖，编译直接过不去。toolkit 侧只依赖接口，不引入 micrometer。
- `tool_detail` 帧是配对 `TOOL_CALL` / `TOOL_RESULT` 生成的，依赖工具串行执行的前提。当前 ReAct 循环同一个 step 内顺序执行工具，没有并发；如果以后改成并发调工具，配对键要加 `callId`，否则同名工具会错配。这也是默认关闭该帧的原因之一：协议新、收益需要前端配合，先小流量开。
- Nacos 监听用 `NacosConfigManager#getConfigService().addListener`，在 `ApplicationReadyEvent` 之后注册，启动时先拉一份全文做基线，之后按内容比较。开源 Nacos 的监听回调不带操作账号，所以 `operator` 记的是 `nacos-listener`，不是真实发布人；要拿真实账号需要带鉴权的 Nacos 或从发布通道透传。`tenant_scope` 固定 `GLOBAL`，因为网关配置是集群级，不应该伪装成租户级。
- 配置 diff 是 YAML 压平后的键级比较，解析失败退化为 `ALL`，不抛异常。复杂锚点、多文档 YAML 不在覆盖范围内，这种配置会记成整体变更。
- V19 迁移新增 `approval_audit`、`nacos_config_audit`，给 `approvals` 加 `session_id`。回滚时先停新功能开关，再按 V19 的反向 SQL 删表/删列；存量审批单的 `session_id` 为空，历史记录不补。

## T03 三个缺陷的根因与取舍（P31）

T03 复测报了三个缺陷：审批/审计的 `session_id` 为空、工具指标 `space` 恒为 `unknown`、恢复脚本 `-Services` 逗号传参解析异常。三个都不是“功能没写”，而是链路上少传了一段上下文，修的时候尽量只补上下文，不改行为。

### session_id 丢失：SpringAI 高危路径漏传

- 根因在 `HighRiskApprovalCoordinator.suspend`：方法签名里有 `sessionId`，也写进了 `AgentContext`，但创建审批单时调的是 6 参 `createRequest`，`sessionId` 没带过去。自研 `MainAgent` 路径一直是 7 参，所以这个问题只在 SpringAI 引擎命中高危工具时出现。
- 修复就是补一个参数，不新增字段、不改审批状态机。审计表的 `session_id` 是网关在状态流转时从审批单上读的，审批单补上之后审计自然有值；历史空值不回溯补齐，避免把“当时确实没有会话”的记录伪造成有会话。
- 测试改的是 mock 的 `verify`：断言 `createRequest` 第 2 参为 `9L`，防止以后又退化成 6 参。

### space 恒为 unknown：工具入参里根本没有空间

- P30 的 `space` 只从工具入参取 `spaceId`/`kbId`。实际工具只有 `DateCalcTool` 和 `DocumentMetaTool`，前者没有空间概念，后者只收 `docId`，所以线上 tag 全是 `unknown`，Grafana 按空间筛不出来。
- 修复没有往 toolkit 里塞业务查询，而是把“解析空间”放回 agent-service：`ToolSpaceResolver` 依次看入参显式字段、请求头 `X-Kb-Id` 写入的 MDC、`docId` 反查 `documents.kb_id`、可见文档集合（只有全部同一个 kb 才采用），最后兜底 `unknown`。toolkit 只把入参原样透传给 `ToolMetricsSink`，不依赖 `DocumentRepository`，依赖方向没有反转。
- 代价：`docId` 反查是一次主键查询，走的是同一进程的 `DocumentRepository`；高频工具调用会多一次 DB 读。当前工具调用量不大，先不引入缓存；如果后面 QPS 上来，再加一个短 TTL 的本地缓存即可。
- 请求头到 MDC 的传递用了一个 `SpaceMdcFilter`（`X-Kb-Id`），remote 模式则在内部请求体里带 `kbId`，由 agent 的流式线程写入 MDC 并在 `finally` 清理。线程池复用，不清理会串味。
- 边界：不经过空间上下文的调用（直连工具、独立审批）仍然是 `unknown`；`__visibleDocIds` 跨空间时也记 `unknown`，不猜一个“主空间”。

### restore 脚本逗号传参：PowerShell 的两种调用形态

- `pwsh -File restore.ps1 -Services a,b` 时，逗号参数会作为一个字符串 `"a,b"` 进入 `[string[]]`，再 splat 给 `docker compose up -d` 就变成单个非法服务名；进程内 `& ./restore.ps1 -Services @("a","b")` 则是正常数组。原脚本只覆盖了后者。
- 修复是在参数入口统一归一化：按逗号拆分、`Trim`、去空项，两种调用形态都得到干净的 `string[]`；不传时仍是空数组，行为不变。`DryRun` 会把解析后的服务名打出来，方便先验证再执行。
- 没有用 `$MyInvocation` 判断调用形态：`-File` 和 `&` 的 `$MyInvocation` 差异不稳定，按内容归一化更简单，也更容易测。
