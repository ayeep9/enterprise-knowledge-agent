# ADR-04：Agent 工具注册中心与调用治理（@RagTool / ToolRegistry / 调用切面）

- 状态：已决策（P11，feature/distributed-agent）
- 日期：2026-11-21
- 决策者：Agent 团队
- 相关代码：`backend/agent-toolkit/`（包根 `com.rag.agent.toolkit`）
- 相关配置：`ai.agent.toolkit.*`（gateway `application.yml`，可由 Nacos `rag-gateway.yaml` 热刷新）
- 前置基线：P8 混合检索、P9 去重+BM25 持久化、P10 SpringAI×LangChain4j 桥接（HEAD `1038ff3`）

## 1. 背景与目标

P10 之后模型接入（Spring AI）与 Agent 编排（LangChain4j）已分层，但「工具」仍散落在各 Agent 内部硬编码：

- 工具定义与 Agent 链耦合，新增工具要改 Agent 代码；
- 没有统一的参数校验、权限、限流、脱敏、埋点；
- 无法按工具粒度启停，出问题只能整体回滚。

P11 的目标是把工具做成**可注册、可发现、可治理**的一等公民，同时满足：

1. 用 LangChain4j 原生 `@Tool` 声明能力，**不重写 function call 解析**；
2. 统一注册中心，Agent 通过 `ToolRegistry.toolMap()` 一次性拿到全部可用工具；
3. 调用前置切面统一做参数校验、脱敏、权限、限流、埋点；
4. 总开关 + 单工具开关全部 Nacos 热生效，关闭即退化为纯文本问答；
5. **不侵入** RAG 检索链路与 ai-bridge 桥接代码，工具是 RAG 之上的增强分支。

## 2. 工具模型

一个工具 = 一个 Spring Bean 的 public 方法 + 两个注解：

| 元素 | 作用 |
| --- | --- |
| `@Tool("描述")` | LangChain4j 原生注解，描述直接进 `ToolSpecification.description`，模型据此选工具 |
| `@P("参数说明")` | LangChain4j 原生参数注解，说明进每个 property 的 description |
| `@RagTool` | 本项目扩展：`name`（覆盖工具名）、`description`、`enabled`、`permission`、`rateLimitKey`、`rateLimitPerMinute`、`allowedUsers`、`redactFields` |
| `@RagToolParam` | 参数级约束：`pattern`、`min`、`max`、`maxLength`、`message` |

运行期由 `ToolDescriptor` 承载元信息：bean、方法、`ToolSpecification`（name/description/`JsonObjectSchema`）、参数名、`ParamRule` 列表、权限标识、限流配置、脱敏字段。

`ToolSpecification` 的 schema 由方法签名推导：`String`→string、`long/int/Integer/Long`→integer(min/max)、`boolean`→boolean、`double/float`→number、对象→string（提示按 JSON 传入）。必填由 `@P(required=true)` 或缺省决定。

## 3. 注册与发现流程

```
Spring 启动
  └─ SmartInitializingSingleton.afterSingletonsInstantiated()
       ├─ 总开关 ai.agent.toolkit.enabled=false → 直接返回（日志「注册中心不加载任何工具」，scannedOnce 保持 false）
       └─ ToolScanner.scan(ctx, props)
            ├─ 遍历 props.scanPackages（默认 com.rag）下所有 Bean
            ├─ AopUtils.getTargetClass(bean) 解包代理
            ├─ 收集 public 且带 @Tool 的方法
            ├─ ToolDescriptor.of(...) 构建 spec + 规则 + 注解元信息
            └─ 双索引注册：byName(name)、bySignature(方法签名)
```

规则：

- **工具名**：`@RagTool.name` 优先，否则 `@Tool.value()[0]`，再否则方法名；
- **同名冲突**：保留先注册者并 WARN，后到者丢弃（日志含 bean 名）；
- **扫描时机**：`afterSingletonsInstantiated` 保证拿到的是代理 Bean，切面才能生效；
- **热开启**：总开关启动时为 false 时 `toolMap()` 发现 `!scannedOnce` 会补扫一次；
- **可见性**：`visibleTools()` 按「总开关 + 单工具 `enabled`」过滤；`all()` 返回全量（诊断用）。

## 4. 调用链

```
ToolAgentDemo.chat()
  └─ AiServices.builder(ToolAgent.class)
        .chatModel(桥接模型)              // 来自 P10 的 ChatModel Bean
        .tools(registry.toolMap())        // Map<ToolSpecification, ToolExecutor>
        .maxSequentialToolsInvocations(4)
     └─ 模型返回 tool_calls
          └─ RegistryToolExecutor.execute(request, memoryId)
               └─ DefaultToolExecutor(bean, method)   // lc4j 原生反射调用
                    └─ CGLIB 代理 → ToolInvocationAspect.around()
                         ├─ 总开关/单工具开关   → TOOL_DISABLED
                         ├─ ToolArgumentValidator → INVALID_ARGUMENT
                         ├─ ToolPermissionEvaluator → FORBIDDEN
                         ├─ ToolRateLimiter    → RATE_LIMITED
                         ├─ 计时 + [ToolCall] 结构化日志 + ToolCallRecorder 埋点
                         └─ method.invoke()
```

关键点：

- **工具列表在每次 chat 时由 `registry.toolMap()` 现算**，因此 Nacos 改了单工具开关，下一轮对话立即看不到该工具（无需重建 AiServices）。
- **成功返回值原样透传**给模型（不二次包裹 JSON），满足「入参出参透传」验收；
- **失败**：切面抛 `ToolExecutionException`（含 `ToolErrorType`，中文 message + retryable 标记）。

## 5. 安全边界

### 5.1 参数校验

`required` 非空 → 字符串非空白与 `maxLength` → 正则 `pattern` → 数值 `min/max`。失败统一 `INVALID_ARGUMENT`，message 优先取 `@RagToolParam.message`。

### 5.2 权限

判定顺序（失败关闭原则）：

1. `allowedUsers` = 注解白名单 ∪ Nacos `tools.<name>.allowed-users`（去重、大小写不敏感）；非空则必须命中当前用户（`UserContext.currentUserId()`，缺失回退 alice）；
2. `permission` 为空 → 放行；
3. 已知权限 `doc:read`：入参无 `docId` 视为列表类工具放行；有 `docId` 则查 `doc_permission.findByUserId(user)` 的 docId 集合，或 `documents.findById(docId).ownerId == user`；
4. 未知权限标识 → FORBIDDEN（不猜、不放行）。

### 5.3 限流

单机滑动窗口 60s，key = `(perUser ? user + "|" : "") + (rateLimitKey ?: toolName)`；阈值优先级：Nacos `tools.<name>.rate-limit-per-minute` > `@RagTool.rateLimitPerMinute>0` > `ai.agent.toolkit.rate-limit.default-per-minute`（默认 60）；`<=0` 表示不限流。

> 说明：本地单机限流，多实例部署时各进程独立计数；跨实例限流需接 Redis（本项目已有分布式锁基础设施，可后续扩展）。

### 5.4 日志脱敏

- 值级：手机号 `1[3-9]\d{9}` → `138****1234`；18 位身份证 → `110101********1234`；`password/secret/token/apikey/authorization` 赋值 → `***`；
- 字段级：`@RagTool.redactFields` + Nacos `tools.<name>.redact-fields` 命中字段名整值替换 `***`；
- 摘要截断：`ai.agent.toolkit.log.max-chars`（默认 120）；
- **脱敏只作用于日志与埋点**，传给模型/工具的参数保持原值。

## 6. 降级策略

| 场景 | 行为 |
| --- | --- |
| 总开关 `ai.agent.toolkit.enabled=false` | 注册中心不加载/不暴露工具；Demo 走 `mode=plain degraded=true`，直接 `model.chat(text)`，不生成 function call |
| 单工具 `tools.<name>.enabled=false` | 该工具不进 `toolMap()`，模型看不到、调不到 |
| 无可见工具 | Demo 同样降级为纯文本 |
| 无 ChatModel Bean（Ollama 停且桥接关闭） | `mode=no-model`，返回明确提示，不抛异常 |
| 工具内部异常 | 包装为 `ToolExecutionException`；经 lc4j `DefaultToolExecutor` 后模型收到中文 message 字符串，可自行决定重试或回复用户 |
| 限流/无权限 | `RATE_LIMITED`/`FORBIDDEN`，`retryable=true`/`false`，提示语明示「请稍后重试」/「无权访问」 |

## 7. 可观测

- 结构化日志（每行一条，便于采集）：

```
[ToolCall] start tool=daysBetween user=alice sessionId=... args=startDate=2026-02-01, endDate=2026-02-28
[ToolCall] end   tool=daysBetween user=alice ok=true  cost=0ms result={"days":27}
[ToolCall] end   tool=daysBetween user=alice ok=false cost=1ms type=RATE_LIMITED message=工具 daysBetween 调用过于频繁（限流 2 次/分钟），请稍后重试 args=...
```

- 内存环形缓冲 `ToolCallRecorder`（容量 200，`GET /internal/tool-agent/status` 返回最近 20 条）；
- 若存在 `TokenUsageRecorder`（P4 起已有），同步落库 `tool_records`（traceId/sessionId/tool/input/output/latencyMs），与既有埋点表同构；
- MDC 键 `toolSessionId` 贯穿一轮 Agent 会话，日志 traceId 来自网关 `TraceIdFilter`。

## 8. 与桥接层（P10）的关系

- 工具执行**不感知模型来源**：`ToolRegistry.toolMap()` 只产出 lc4j 的 `ToolSpecification/ToolExecutor`，模型可以是 P10 桥接出来的 `ChatModel`，也可以是任意原生实现；
- 因此 ai-bridge 代码 **零修改**（门禁⑥），底层模型参数仍由 Spring AI + Nacos 热刷新负责；
- 工具层只接管「生成环节中的 function call」，RAG 检索/融合/去重/BM25 持久化（P8/P9）保持原样。

## 9. 关键实现约束（踩坑记录）

1. **Bean 名冲突**：rag-service 已有 `com.rag.rag.tool.ToolRegistry`（bean 名 `toolRegistry`，注册 delete_doc/knowledge_retrieval/weather_forecast）。本模块 `@Bean` 方法若同名会覆盖它，导致 `HumanApprovalService` 启动失败（`required a bean of type com.rag.rag.tool.ToolRegistry`）。**必须**用 `agentToolRegistry` 作为 `@Bean` 方法名，两个注册中心共存。
2. **配置类不在扫描范围**：gateway 的 `@ConfigurationPropertiesScan` 只含 `com.rag.common.config/com.rag.rag.config/com.rag.agent.config/com.rag.gateway.config`，`com.rag.agent.toolkit.config` 不在其中 —— `ToolkitConfiguration` 必须显式 `@EnableConfigurationProperties(ToolProperties.class)`。
3. **lc4j 吞异常**：`DefaultToolExecutor.execute` 捕获 `InvocationTargetException` 后 `return cause.getMessage()`（1.3.0 字节码实证），所以工具抛的 `ToolExecutionException` 不会到达 `RegistryToolExecutor`，模型看到的是中文 message 文本而非错误 JSON。`/invoke` 的成功与否必须依据埋点记录判定（`lastCallSucceeded`），不能靠 `result.contains("ok":false)`。
4. **切面装配**：`ToolInvocationAspect` 不加 `@Component`，由 `ToolkitConfiguration` 显式 `@Bean`，避免双重代理；切点 `@annotation(dev.langchain4j.agent.tool.Tool)`，靠 `registry.findByMethod` 找回 descriptor。
5. **AOP 依赖**：项目原先没有 aspectjweaver，本模块引入 `spring-boot-starter-aop`（首次构建需联网拉取）。
6. **打包**：gateway fat jar 内嵌 `agent-toolkit` 时，必须先在 backend 根 `mvn install` 再 `-pl gateway-service package`，否则 jar 里是本地仓库的旧模块（症状：新加的 `lastCallSucceeded` 在运行期不存在）。
7. **Nacos 监听停摆**：长跑进程偶发不再收到 `Receive Nacos config change`（本次约 13:32 起），表现为热刷新「无效果」；重启 gateway 恢复。排查热刷新问题前先确认日志确有变更通知。
8. **status 里的 rateLimitPerMinute 是注解值**，不是 Nacos 生效覆盖值；验证覆盖必须实际调用触发限流。

## 10. 禁用场景

- 需要跨实例精确限流的场景（当前单机窗口）；
- 需要工具级审计合规留存的场景（当前仅内存 200 条 + `tool_records`，未做不可篡改归档）；
- 高风险写操作（删除/审批）**不建议**直接暴露给模型：应走既有「高危操作 → 审批任务」链路，工具只做只读查询或计算；
- 工具元信息（名称/参数 schema）变更必须重启（类注解在启动期扫描），RAG 类高频变更请走 Nacos 数据而非改注解。

## 11. 实测证据（2026-11-21，gateway 18180 单进程）

| 门禁 | 证据 |
| --- | --- |
| ① 自动注册 + 单工具开关 | 启动日志 `[ToolRegistry] 工具注册完成 count=2 names=[daysBetween, queryDocument]`；Nacos 下发 `tools.queryDocument.enabled=false` → `Refresh keys changed: [...]`，status `registered=2 visible=1 visibleTools=[daysBetween]`，invoke 返回「工具 queryDocument 已被配置关闭」 |
| ② 总开关降级 | 下发 `ai.agent.toolkit.enabled=false` → status `enabled=false visible=0 visibleTools=[]`，invoke 任意工具 TOOL_DISABLED；单测 `masterSwitchOffDegradesToPlainText` 断言 mode=plain/degraded/toolCalls=0 |
| ③ 校验 + 脱敏 | `startDate=2026/03/01` → 「日期格式必须为 yyyy-MM-dd」，日志 type=INVALID_ARGUMENT；`startDate=13900001111` → 日志 `args=startDate=138****1234`，工具仍收到原值 |
| ④ 权限 + 限流 | alice 查 doc 157 成功（ownerId=alice）；bob 同调用「无权访问文档 157（doc_permission 未授权且非 owner）」type=FORBIDDEN；Nacos 下发 rpm=2 后连调 3 次，第 3 次 RATE_LIMITED |
| ⑤ 对接桥接模型 | `ToolAgentDemoTest` 用 `ScriptedChatModel` 两轮：第 1 轮返回 `daysBetween` tool_call，第 2 轮收到 `ToolExecutionResultMessage`（含 `"days":30`）后回文本；断言 mode=tool-agent、requests=2、answer 正确 |
| ⑥ 存量无回归 | `git status` 仅 3 个存量文件各加依赖/配置，ai-bridge、RAG 检索/去重/BM25 代码零改动；存量 292 测试全绿 |
| ⑦ 单测全绿 | `mvn -B -o test`（backend）：**TESTS=334 FAIL=0 ERR=0**（292 基线 + 42 新增，67 个测试类） |

## 12. 回滚

```powershell
# 1) 软回滚：关闭全部工具（即时，Nacos 热生效，无需重启）
#    ai.agent.toolkit.enabled: false
# 2) 单工具关停
#    ai.agent.toolkit.tools.<name>.enabled: false
# 3) 代码回滚
git revert <P11 commit>
cd backend; mvn -B -o -q -DskipTests install; mvn -B -o -q -pl gateway-service -DskipTests package
```

本模块全部为新增代码（3 个存量文件仅各加依赖/配置），revert 后回到 P10 基线 `1038ff3`，无残留副作用。
