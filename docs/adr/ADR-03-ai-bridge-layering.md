# ADR-03：Spring AI × LangChain4j 分层桥接（底层模型接入 / 上层 Agent 编排）

- 状态：已决策（P10，feature/distributed-agent）
- 日期：2026-11-21
- 决策者：Agent 团队
- 相关代码：`backend/ai-bridge/`（包根 `com.rag.bridge.langchain4j`）
- 相关配置：`ai.bridge.*`（gateway `application.yml`，可由 Nacos `rag-gateway.yaml` 热刷新）

## 1. 背景与目标

P1–P9 已把 RAG 主链路（摄入去重、向量+BM25 混合召回、RRF 融合、重排、Nacos 热刷新）做到稳定基线。
P10 要解决的是「模型接入」与「Agent 编排」两件事被混在一起的问题：

- 模型接入（地址、鉴权、超时、重试、参数托管、流式协议、负载）应由一层统一负责；
- Agent 编排（工具调用、记忆、Prompt 模板、多轮会话、RAG 链拼装）应由另一层负责；
- 两层之间需要一个**薄适配桥**：不改两边原生逻辑、可双向适配、可单独关闭。

最终选型：**Spring AI 负责底层，LangChain4j 负责上层，中间由本模块桥接**。

## 2. 分层结构（文字版分层图）

```
┌──────────────────────────────────────────────────────────────┐
│ 上层：LangChain4j                                            │
│   AiServices / Agent / ChatMemory / PromptTemplate / RAG 链   │
│   只依赖 dev.langchain4j.model.chat.ChatModel                │
│   （StreamingChatModel 用于逐 token 场景）                    │
└───────────────────────────┬──────────────────────────────────┘
                            │ 依赖的是 lc4j 接口
┌───────────────────────────▼──────────────────────────────────┐
│ 桥接层：backend/ai-bridge（com.rag.bridge.langchain4j）        │
│   SpringAiToLangChain4jChatModel                              │
│   SpringAiToLangChain4jStreamingChatModel                     │
│   BridgeMessageMapper（消息/参数/usage/上下文裁剪）            │
│   BridgeExceptionTranslator（Spring AI 异常 → lc4j 异常）      │
│   BridgeCircuitBreaker（失败计数/冷却半开/自动降级）           │
│   BridgeRefreshListener（配置变更可观测）                      │
└───────────────────────────┬──────────────────────────────────┘
                            │ 依赖的是 Spring AI 接口
┌───────────────────────────▼──────────────────────────────────┐
│ 底层：Spring AI                                              │
│   OpenAiChatModel（OpenAI 兼容协议：Ollama / 云端兼容端点）    │
│   OpenAiApi（baseUrl / apiKey / 超时 / 重试）                  │
│   OpenAiChatOptions（temperature / topP / maxTokens / model）  │
│   参数由 BridgeProperties 托管，@RefreshScope 支持 Nacos 热改  │
└──────────────────────────────────────────────────────────────┘
```

关键点：**依赖方向单向向下**。上层只认 LangChain4j 接口，底层只认 Spring AI 接口，
桥接层是唯一同时依赖两边的地方；因此关掉桥接层时，上层与底层各自的代码都不需要改。

## 3. 选型边界（谁负责什么）

| 能力 | 归属 | 说明 |
| --- | --- | --- |
| 模型地址/密钥/超时/重试 | Spring AI | `OpenAiApi` + `OpenAiChatModel`，桥接层不重复实现 |
| 采样参数（temperature/topP/maxTokens/上下文窗口） | Spring AI（配置托管） | LangChain4j 侧**只读**，请求级参数可覆盖默认值 |
| 流式协议（SSE/增量解析） | Spring AI | 桥接层只做分片透传，不合并、不重排 |
| 工具调用、记忆、Prompt 模板、RAG 链 | LangChain4j | 桥接层不介入编排逻辑 |
| 多轮上下文裁剪 | 桥接层 | 按 `context-window` 估算 token，保留 SystemMessage、丢最旧消息 |
| 异常语义 | 桥接层 | 超时/限流/连接异常翻译为 lc4j 可识别异常，不吞错 |
| 熔断与降级 | 桥接层 | 连续失败达阈值 → 冷却期内直接走原生 Spring AI 生成 |

**明确不做**（防止分层被侵蚀）：

- 不在桥接层做 RAG 检索、分块、召回、重排（这些属既有 RetrievalPipeline，P8/P9 链路零改动）；
- 不在桥接层新建线程池（流式直接订阅 Spring AI 的 Reactor Flux，复用共享调度）；
- 不在 LangChain4j 侧再建一套模型 HTTP 客户端（模型实例统一来自 Spring AI）；
- 不改 `spring.factories` 之外的历史后置处理器与 Nacos 双模式逻辑。

## 4. 模块与包结构

```
backend/ai-bridge/
├─ pom.xml                       # spring-ai-openai + langchain4j(+core) + spring-cloud-context
└─ src/main/
   ├─ java/com/rag/bridge/langchain4j/
   │  ├─ config/
   │  │  ├─ BridgeProperties.java              # ai.bridge.* 全部参数（model/fallback/exception/demo）
   │  │  ├─ BridgeEnvironmentPostProcessor.java# 环境变量显式覆盖(addFirst) + 兜底(addLast)
   │  │  ├─ BridgeAutoConfiguration.java       # 自动装配入口（不改宿主启动类扫描路径）
   │  │  ├─ BridgeConfiguration.java           # 开关控制：桥接 Bean 全有/全无
   │  │  └─ BridgeWebConfiguration.java        # 运维端点（无条件，便于关闭后自检）
   │  ├─ springai/SpringAiModelConfiguration.java  # OpenAiChatModel（@RefreshScope）
   │  ├─ bridge/  (mapper / translator / breaker / 两个适配器 / 刷新监听)
   │  ├─ demo/BridgeAgentDemo.java             # 交付物 5：Agent 示例链
   │  └─ web/BridgeController.java             # /internal/bridge/status|demo
   └─ resources/META-INF/
      ├─ spring.factories                       # EnvironmentPostProcessor 注册
      └─ spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

装配方式说明：gateway 的 `scanBasePackages` 只含 `com.rag.common/rag/agent/gateway`，
本模块用 **Spring Boot 自动装配**（`AutoConfiguration.imports`）接入，避免修改宿主启动类，
也保证「删除依赖即彻底下线」。

## 5. 配置项与优先级

| 键 | 默认 | 说明 |
| --- | --- | --- |
| ai.bridge.enabled | true | 总开关；false = 桥接 Bean 全不加载（回退「只用 Spring AI」） |
| ai.bridge.model.name | qwen3-4b:latest | 模型名 |
| ai.bridge.model.base-url | http://localhost:11434/v1 | OpenAI 兼容端点（Ollama 默认 /v1） |
| ai.bridge.model.api-key | ollama | 兼容云端时替换 |
| ai.bridge.model.temperature | 0.2 | 采样温度（Nacos 热刷新） |
| ai.bridge.model.top-p | 0.9 | 核采样 |
| ai.bridge.model.max-tokens | 512 | 最大输出 |
| ai.bridge.model.context-window | 4096 | 上下文窗口（桥接层裁剪预算） |
| ai.bridge.fallback.enabled | true | 桥接异常/熔断时是否降级回原生 Spring AI 生成 |
| ai.bridge.fallback.failure-threshold | 3 | 连续失败阈值 |
| ai.bridge.fallback.cooldown-seconds | 30 | 熔断冷却时间（过后半开放行一次） |
| ai.bridge.exception.passthrough | true | false 时屏蔽异常详情但保留异常类型 |
| ai.bridge.demo.enabled | true | Agent 示例链开关（独立于总开关） |
| ai.bridge.demo.max-context-chars | 2000 | 示例链检索片段拼接上限 |
| ai.bridge.demo.max-memory-messages | 10 | 示例链 ChatMemory 窗口 |

优先级（高 → 低）：

1. 环境变量 `AI_BRIDGE_ENABLED / AI_BRIDGE_MODEL / AI_BRIDGE_BASE_URL / AI_BRIDGE_API_KEY /
   AI_BRIDGE_TEMPERATURE / AI_BRIDGE_TOP_P / AI_BRIDGE_MAX_TOKENS / AI_BRIDGE_CONTEXT_WINDOW /
   AI_BRIDGE_FALLBACK_ENABLED / AI_BRIDGE_PASSTHROUGH`（后置处理器 addFirst 强制覆盖）；
2. Nacos 远端配置（`rag-gateway.yaml`）与本地 `application.yml`；
3. 后置处理器内置默认值（addLast，仅补缺失键）。

执行顺序：`BridgeEnvironmentPostProcessor` order = `HIGHEST_PRECEDENCE + 20`，
晚于 `ConfigDataEnvironmentPostProcessor(ORDER=+10)`，因此 yml/Nacos 已导入，兜底不会盖住远端配置。

## 6. 热刷新链路

```
Nacos 发布 rag-gateway.yaml（如 ai.bridge.model.temperature: 0.66）
  → NacosContextRefresher：[Nacos Config] Receive Nacos config change
  → RefreshEventListener：Refresh keys changed: [ai.bridge.model.temperature]
  → ConfigurationPropertiesRebinder 重绑 BridgeProperties（BridgeController /status 立刻可见新值）
  → BridgeRefreshListener：[Bridge] 检测到配置变更 keys=[...] → 打印当前生效值
  → 下一次真实调用解析 @RefreshScope 的 OpenAiChatModel → [SpringAiModel] (re)build ... temperature=0.66
```

注意：`@RefreshScope` 是**懒重建**，刷新后必须触发一次真实调用（demo 或任意消费 `ChatModel` 的链），
才会打印 `(re)build`；只看日志不触发会误判为「热刷新失效」。

## 7. 异常与降级

1. 桥接调用异常 → 失败计数 +1；
2. `ai.bridge.fallback.enabled=true`：立即用原生 Spring AI 再生成一次（绕过桥接增强，仅保留模型访问）；
3. 连续失败达 `failure-threshold` → 熔断打开，冷却期内所有调用直接走原生路径（日志 `[BridgeCircuit] 熔断打开为 OPEN`）；
4. 降级仍失败，或 `fallback.enabled=false`：异常经 `BridgeExceptionTranslator` 翻译后抛出，
   类型映射：超时→`TimeoutException`、4xx/配置错→`InvalidRequestException`、5xx/连接/IO→`RetriableException`、其余→`LangChain4jException`；
5. `exception.passthrough=false`：message 改为固定文案、cause 置空（避免把上游响应体透给终端用户），异常类型不变，便于上层按类型重试。

流式特殊约定：**已产生分片后不重放**（否则前端会看到重复内容），直接 `onError` 抛翻译后的异常；
只有「一个分片都没产生」时才允许降级为原生非流式生成，再一次性回吐。

## 8. 启用与回退

| 场景 | 操作 | 效果 |
| --- | --- | --- |
| 运行时关桥接 | Nacos 下发 `ai.bridge.enabled: false` | 桥接 Bean 不加载；上层若强依赖 lc4j ChatModel 会在启动/注入时报缺失（预期，属显式选择） |
| 启动时关桥接 | `AI_BRIDGE_ENABLED=false` | 同上，且在启动日志 `[BridgeMode] enabled=false (显式环境变量覆盖 ...)` 可见 |
| 只关示例链 | `ai.bridge.demo.enabled=false` | 不影响适配器与 Spring AI 模型 |
| 只关降级 | `ai.bridge.fallback.enabled=false` | 异常直接翻译抛出，不自动切原生 |
| 代码级回退 | `git revert <P10 commit>` + 重打包 | 删除 `backend/ai-bridge` 与 gateway 依赖/POM 模块项，回到 P9 基线 53aa7f9 |

回退安全性：P10 **全部为新增代码**，存量文件仅三处改动（backend/pom.xml 加模块与依赖管理、
gateway-service/pom.xml 加依赖、gateway application.yml 追加 `ai.bridge.*` 段），
RAG 检索/重排/去重/BM25 持久化链路零改动，回退不影响 P1–P9 任何能力。

## 9. 禁用场景（不建议启用桥接的情况）

1. **仅需一次性直连模型**：直接注入 Spring AI `ChatModel` 更简单，桥接层只增加一跳。
2. **需要 LangChain4j 原生模型实现的特有能力**（如 lc4j 的 `OpenAiStreamingChatModel` 特有参数）：
   桥接只暴露 Spring AI 已托管的能力，未覆盖的参数需在 Spring AI 侧扩展。
3. **模型供应商协议不兼容 OpenAI 格式**：需先在 Spring AI 侧接入对应 Model 实现，桥接层不承担协议适配。
4. **强一致计费/审计要求逐请求原始报文**：桥接层会做消息重写与上下文裁剪，原始报文需在 Spring AI 侧埋点。
5. **团队只维护一套框架**：分层的收益来自「两层各自演进」，单框架团队引入桥接只增加复杂度。

## 10. 实测证据（2026-11-21）

- 单测：`mvn -B test`（backend）→ **292 tests / 0 fail / 0 error**（P9 基线 252 + 新增 40），零回归。
  新增用例覆盖：消息与参数映射、上下文裁剪、非流式透传与 usage、流式分片顺序无丢片、
  异常翻译（超时/4xx/5xx/IO/脱敏）、熔断状态机、开关关闭时 Bean 不加载、示例链记忆累积、后置处理器优先级。
- 门禁①（活体）：`AI_BRIDGE_ENABLED=false` 启动 gateway → `/internal/bridge/status` 返回
  `enabled=false`、`chatModelBean/streamingChatModelBean/circuitBreakerBean/demoBean=false`，
  `POST /internal/bridge/demo` 返回 503；启动日志 `[BridgeMode] enabled=false ... (显式环境变量覆盖 [ai.bridge.enabled])`。
- 门禁②（活体，免重启）：Nacos 下发 `ai.bridge.model.temperature: 0.66` →
  3.0s 内 `/status` 显示 0.66、`Refresh keys changed: [ai.bridge.model.temperature]`、
  下一次调用打印 `[SpringAiModel] (re)build ... temperature=0.66`；下发复原后 2.0s 内回到 0.2 并再次 rebuild。
  全程未重启进程，配置最终复原为 252 字节原始内容。
- 门禁③④⑤⑦：由 Mock/桩模型单测覆盖（Ollama 按用户要求保持停止，单测不依赖真实模型）。
- 门禁⑥：RAG 主链路零改动，存量 252 测试全绿；gateway 启动 `/api/health` 正常（ollama=DOWN 属预期，Ollama 未启动）。

## 11. 风险与遗留

1. **@RefreshScope 懒重建**：刷新后需一次真实调用才生效，运维判据必须包含「触发一次调用」。
2. **流式部分失败**：已产生分片后出错不重放，前端会收到半截内容 + 错误；如需「补全」需上层实现重试与去重。
3. **上下文裁剪是估算**：按 chars/2 估算 token，极端中英混排会偏差，必要时下调 `context-window` 预留余量。
4. **桥接层单点**：所有 lc4j 调用经过同一适配器与熔断器；熔断按进程维度统计，多实例各自独立。
5. **示例链非生产编排**：`BridgeAgentDemo` 仅演示分层，生产 Agent 编排仍走既有 `RagSubAgent` 与审批链路。
6. **Ollama 当前停止**（用户决定）：P10 门禁不依赖真实模型；后续若要跑 Agent 全流程 E2E，需先拉起 Ollama 的 bge-m3/qwen3。
