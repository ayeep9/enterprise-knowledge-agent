# ADR-07：桥接层 URL 路径拼接修复、模型健康探针与统一 AI 异常码

- 状态：已采纳（P14，2026-11-21）
- 决策范围：`backend/ai-bridge`（P10 桥接层）+ `backend/common-core`（公共异常枚举）
- 关联：ADR-03（Spring AI / LangChain4j 分层桥接）、ADR-04（工具注册中心）、ADR-06（会话持久化）

## 1. 背景与问题

P10 桥接层把 Spring AI 的 `OpenAiChatModel` 作为底层模型客户端。Spring AI 1.1.2 的 `OpenAiApi.Builder` 默认：

- `baseUrl = https://api.openai.com`
- `completionsPath = /v1/chat/completions`
- `embeddingsPath = /v1/embeddings`

构造器只做 `Assert.hasText` 校验，**不会裁剪 baseUrl 末尾斜杠，也不会识别 baseUrl 是否已带版本段**。于是 `ai.bridge.model.base-url=http://localhost:11434/v1`（OpenAI 兼容网关常见写法）会被拼成：

```
http://localhost:11434/v1 + /v1/chat/completions = http://localhost:11434/v1/v1/chat/completions
```

真实 Ollama 返回 404，P13 回执将其登记为遗留风险（当时用桩模型取证，未触发该路径）。P14 负责根治。

## 2. 两种配置风格的兼容策略

| 风格 | 示例 | 处理 | 最终 completions URL |
|---|---|---|---|
| A 带版本段 | `http://ollama:11434/v1` | 剥离末尾 `/v1`，再用默认 `/v1/chat/completions` | `http://ollama:11434/v1/chat/completions` |
| A' 完整路径 | `http://gw:8000/v1/chat/completions` | 剥离 `/v1/chat/completions`，回到根再拼默认路径 | `http://gw:8000/v1/chat/completions` |
| B 不带版本段 | `http://ollama:11434` | baseUrl 原样，拼默认 `/v1/chat/completions` | `http://ollama:11434/v1/chat/completions` |
| 末尾斜杠 | `http://ollama:11434/v1/` | 先去尾斜杠再按 A 处理 | 同上 |
| 缺 scheme | `ollama:11434/v1` | 自动补 `http://` | `http://ollama:11434/v1/chat/completions` |

兼容逻辑只认「路径末段是否等于版本段（`/v1`、`/v2` 等 `/v\\d+` 形态）」与「是否已是完整 completions 路径」，**不硬编码 Ollama、不写死端口**，对任意 OpenAI 兼容服务成立。

### 2.1 关键取舍

- **不改 baseUrl 语义**：resolver 返回「归一后的 baseUrl + completionsPath + embeddingsPath」，由 Builder 显式设置，不修改 Spring AI 默认值本身，避免影响非桥接调用方。
- **默认开启兼容**（`ai.bridge.url-compat.enabled=true`）：风格 B 的旧配置行为完全不变（baseUrl 原样 + 默认路径），风格 A 从 404 变可用。
- **关闭开关 = 旧逻辑**（`false`）：baseUrl 原样 + 默认路径，复现双 `/v1` 404，作为回滚/对照手段。
- **不自动改 model 名**：404 也可能是 model 不存在，resolver 只在 URL 层工作，模型名仍由 `ai.bridge.model.name` 决定。

## 3. 实现

### 3.1 OpenAiCompatibleUrlResolver

`backend/ai-bridge/src/main/java/com/rag/bridge/langchain4j/springai/OpenAiCompatibleUrlResolver.java`

```java
public ResolvedUrl resolve(String rawBaseUrl, boolean compatEnabled)
public record ResolvedUrl(String originalBaseUrl, String baseUrl, String completionsPath,
                          String embeddingsPath, boolean compatApplied, boolean v1Stripped,
                          String note)
```

`SpringAiModelConfiguration#springAiChatModel` 注入 resolver，构建时：

```java
ResolvedUrl resolved = urlResolver.resolve(model.getBaseUrl(), properties.getUrlCompat().isEnabled());
OpenAiApi.builder()
    .baseUrl(resolved.baseUrl())
    .completionsPath(resolved.completionsPath())
    .embeddingsPath(resolved.embeddingsPath())
    ...
```

启动日志（可作判据）：

```
[SpringAiModel] (re)build OpenAiChatModel baseUrl=http://127.0.0.1:19434/v1 -> http://127.0.0.1:19434
  completionsPath=/v1/chat/completions finalUrl=http://127.0.0.1:19434/v1/chat/completions ...
[SpringAiModel] URL 归一说明=baseUrl 已含 /v1，避免重复拼接：剥离版本段后用默认 /v1 路径 urlCompat=true v1Stripped=true
```

### 3.2 模型健康探针

`GET /internal/bridge/health/model?timeoutMs=`（需 `X-Internal-Token` + `X-Auth-Token`）

- 独立单线程 daemon executor（线程名 `bridge-model-probe`），请求线程只做 `Future.get(timeout)`，**不占用业务线程池、不阻塞 RAG/工具链路**；
- 超时 clamp 100–60000ms；超时即 `cancel(true)`，返回 `MODEL_TIMEOUT(6101)`；
- 返回 `ModelProbeResult`：`enabled/up/status/code/type/category/message/retryable/alertLevel/latencyMs/timeoutMs/finalUrl/counters{total,up,down}/lastError`；
- HTTP 语义：up → 200；down → 503；disabled → 200（`code=6202`，便于监控区分「未开启」与「故障」）；
- 开关 `ai.bridge.probe.enabled=false` 时直接返回 disabled，不发起任何网络调用；`probe.timeout-ms` 支持 Nacos 热刷新（每次探测读当前值）。

### 3.3 统一异常码 AiErrorCodeEnum

`backend/common-core/src/main/java/com/rag/common/error/AiErrorCodeEnum.java`，21 个码，结构 `code + category + type + message + retryable + alertLevel`：

| code | category | type | 说明 |
|---|---|---|---|
| 6101 | MODEL | MODEL_TIMEOUT | 模型调用超时（可重试 WARN） |
| 6102 | MODEL | MODEL_AUTH_FAILED | 鉴权失败（401/403） |
| 6103 | MODEL | MODEL_NOT_FOUND | 模型/路径不存在（404） |
| 6104 | MODEL | MODEL_RATE_LIMITED | 模型侧限流（429） |
| 6105 | MODEL | MODEL_UNAVAILABLE | 服务不可用（连接拒绝/5xx） |
| 6106 | MODEL | MODEL_INVALID_REQUEST | 请求非法（400） |
| 6107 | MODEL | MODEL_RESPONSE_INVALID | 响应体不可解析 |
| 6199 | MODEL | MODEL_UNKNOWN | 未分类兜底 |
| 6201 | BRIDGE | BRIDGE_CIRCUIT_OPEN | 桥接熔断打开 |
| 6202 | BRIDGE | BRIDGE_PROBE_DISABLED | 探针关闭 |
| 6301 | TOOL | INVALID_ARGUMENT | 工具入参非法 |
| 6302 | TOOL | FORBIDDEN | 工具权限不足 |
| 6303 | TOOL | RATE_LIMITED | 工具限流 |
| 6304 | TOOL | TOOL_DISABLED | 工具被关闭 |
| 6305 | TOOL | BUSINESS_ERROR | 工具业务失败 |
| 6306 | TOOL | DOWNSTREAM_TIMEOUT | 工具下游超时 |
| 6401 | SESSION | SESSION_NOT_FOUND | 会话不存在 |
| 6402 | SESSION | SESSION_EXPIRED | 会话过期 |
| 6403 | SESSION | SESSION_FORBIDDEN | 会话越权 |
| 6404 | SESSION | SESSION_COMPRESS_DEGRADED | 压缩降级 |
| 6501 | PARAM | PARAM_INVALID | 通用参数非法 |

配套：

- `AiErrorCodeException`：携带枚举，`message` 前置 `[code=.. type=.. category=..]`，便于日志/告警按码检索；
- `AiErrorCodeMapper`：`classify(Throwable)` 统一翻译，顺序 = 已包装异常 → 工具异常（反射 `errorType()`/`code()`，失败再按消息）→ 会话消息 → 超时 → HTTP 状态（401/403/404/429/5xx/4xx，从类名 + 消息三位码识别）→ 网络（Connect/UnknownHost/IOException）→ 6199；
- `fromType(String)`：把 P11 旧 `ToolErrorType.code()`、审计 `error_type` 反查为统一码。

工具审计 `agent_tool_audit.error_type` 继续存 `INVALID_ARGUMENT/FORBIDDEN/...`（与枚举 type 同名），因此**不改表结构即可按统一 type 聚合告警**。

## 4. 配置项（Nacos 热刷新）

| 键 | 默认 | 说明 |
|---|---|---|
| `ai.bridge.url-compat.enabled` | true | 路径兼容总开关；false = 旧拼接逻辑 |
| `ai.bridge.probe.enabled` | true | 模型健康探针开关 |
| `ai.bridge.probe.timeout-ms` | 3000 | 探测超时（clamp 100–60000） |
| `ai.bridge.probe.prompt` | ping | 探测用 prompt |
| `ai.bridge.probe.max-echo-chars` | 120 | 探测回显截断 |

环境变量：`AI_BRIDGE_URL_COMPAT_ENABLED`、`AI_BRIDGE_PROBE_ENABLED`、`AI_BRIDGE_PROBE_TIMEOUT_MS`。均由 `BridgeEnvironmentPostProcessor` 兜底，Nacos 下发后无需重启（`@RefreshScope` 重建模型 + 探针每次读 Environment）。

## 5. 门禁实测（2026-11-21，gateway 单进程 18180 + 本地 OpenAI 兼容桩 19434，Ollama 停止）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 两种 baseUrl | 通过 | A：`base-url=.../v1` → `finalUrl=http://127.0.0.1:19434/v1/chat/completions`（单 `/v1`），探针 `up code=0 latency=234ms`；B：`base-url=http://127.0.0.1:19434` → `v1Stripped=false note=不含版本段补默认 /v1`，探针 `up` |
| ② 健康探针 | 通过 | 正常 `up=true code=0`；慢模型（5s）+ 超时 1500ms → `down code=6101 MODEL_TIMEOUT latency=1514ms HTTP 503`；401 → `code=6102 MODEL_AUTH_FAILED`；404（兼容关闭）→ `code=6103 MODEL_NOT_FOUND`；探测期间 `/api/health` 55ms 返回（不阻塞业务） |
| ③ 统一异常码 | 通过 | `GET /internal/bridge/error-codes` → `total=21`；`?type=FORBIDDEN` → `mapped={code:6302,category:TOOL,type:FORBIDDEN}`；探针故障体均含 `code/type/category/retryable/alertLevel`；工具非法入参审计 `errorType=INVALID_ARGUMENT, sessionId=777` |
| ④ 兼容开关降级 | 通过 | Nacos `url-compat.enabled=false` → `finalUrl=.../v1/v1/chat/completions`、`v1Stripped=false`、探针 `down code=6103`、桩日志 `POST /v1/v1/chat/completions 404`；改回 true 后 19ms 恢复 up |
| ⑤ 存量链路无回归 | 通过 | git diff 仅 `backend/ai-bridge`、`backend/common-core/.../error`、`gateway-service/application.yml`；P11/P12/P13 代码零改动 |
| ⑥ 单测全绿 | 通过 | `mvn -B -o test`：FILES 84 / TESTS **454** / FAIL 0 / ERR 0（427 + 27 新增） |
| ⑦ 热刷新生效 | 通过 | Nacos 改 `probe.timeout-ms` 1500→60000：`Refresh keys changed` 后同一慢模型探针从 1500ms 超时变 `up latency=5029ms`；`url-compat` 与 `probe.enabled` 同样免重启（`Refresh keys changed: [ai.bridge.url-compat.enabled]`） |

## 6. 踩坑

1. **Nacos 不能覆盖命令行参数**：以 `--ai.bridge.model.base-url=...` 启动时，Nacos 下发同名键无效（command line 优先级最高）。热刷新验证必须选「未被 CLI/env 覆盖」的键（`probe.timeout-ms`、`url-compat.enabled`）；改 baseUrl 需重启。
2. **`@RefreshScope` 懒重建**：配置刷新只发事件，Bean 在下次真实调用（探针/检索）时才重建，日志 `[SpringAiModel] (re)build` 出现在调用线程（本例 `bridge-model-probe`）而非 Nacos 监听线程。
3. **Mockito 不能直接抛受检异常**：`thenThrow(new ConnectException(...))` 报 "Checked exception is invalid for this method!"，需包成 `new RuntimeException(new ConnectException(...))`。
4. **`-pl ai-bridge` 必须带 `-am`**：本地仓库 common-core 为旧版，否则 `NoClassDefFoundError: com/rag/common/error/AiErrorCodeMapper`。
5. **curl 读 `/tmp` 路径**：MSYS bash 与 Windows curl 对 `/tmp` 解析不同，Nacos `--data-urlencode content@file` 可能读不到文件而静默失败（POST 无输出、配置未变）。配置文件放项目内相对路径最稳。
6. **Nacos 单机读后写延迟 ~1s**：发布后立即 GET 可能拿到上一版，复原校验需重试或 sleep。
7. **工具调用审计的分页从 0 开始**：`/internal/tool-audit/list?page=0` 才是第一页；`page=1` 是第二页（P12 既有行为，本次未改）。

## 7. 禁用 / 不适用场景

- 模型服务本身要求 baseUrl 带非版本段前缀（如 `/openai/deployments/x`）且该前缀不应被视作根：resolver 会保留整段路径，仅在末段为 `/v\\d+` 或完整 completions 路径时裁剪，通常安全；极端定制网关可用 `url-compat.enabled=false` 并自行给全路径。
- 需要走非 OpenAI 协议的模型（如原生 Ollama `/api/chat`）：桥接层不覆盖，应关闭 `ai.bridge.enabled`。
- 探针会真实调用一次模型（默认 prompt `ping`，maxTokens 很小），按调用计费的云端模型请降低探测频率或关闭探针。

## 8. 回滚

1. 运行期（免重启）：Nacos `ai.bridge.url-compat.enabled=false` 回到旧拼接；`ai.bridge.probe.enabled=false` 关闭探针与告警。
2. 代码：`git revert <P14 commit>` → 回 P13 基线 `46d5af7`；仅删除 URL resolver、探针、异常枚举与翻译升级，P10–P13 业务不受影响。
3. 异常码兼容：旧调用方若按字符串匹配错误信息，可继续用 `ToolErrorType.code()`（枚举 type 与旧值同名）。

## 9. 交付物对照

| # | 交付物 | 落点 |
|---|---|---|
| 1 | OpenAiCompatibleUrlResolver | `backend/ai-bridge/.../springai/OpenAiCompatibleUrlResolver.java` |
| 2 | ChatModel Builder 改造 | `.../springai/SpringAiModelConfiguration.java` |
| 3 | 探针 + Controller | `.../health/BridgeModelHealthProbe.java`、`ModelProbeResult.java`、`.../web/BridgeController.java` |
| 4 | AiErrorCodeEnum | `backend/common-core/.../error/AiErrorCodeEnum.java`（+ AiErrorCodeException、AiErrorCodeMapper） |
| 5 | 异常翻译升级 | `.../bridge/BridgeExceptionTranslator.java` |
| 6 | Properties + PostProcessor | `.../config/BridgeProperties.java`、`BridgeEnvironmentPostProcessor.java` |
| 7 | 单测 | 4 个测试类 27 用例（resolver 9 / probe 7 / mapper 9 / translator +2） |
| 8 | ADR-07 | 本文件 |
