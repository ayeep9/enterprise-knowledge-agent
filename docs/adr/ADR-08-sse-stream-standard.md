# ADR-08 流式输出链路标准化（SSE 协议 / 断连兜底 / 会话一致性）

- 状态：已采纳（P15，2026-11-21）
- 分支：feature/distributed-agent（基线 4783cff）
- 关联：P10 桥接分层、P13 会话持久化、P14 统一异常码、P5-C 旧流式（/api/chat/stream）

## 1. 背景与缺口

P5-C 的流式实现（GET /api/chat/stream，事件名 step/delta/done + 裸 [DONE]）服务于 ModelGateway 直连链路，存在四个缺口：

1. 协议自由：事件名与 data 结构随业务代码演进而变，前端需按分支猜测；
2. 无控速：模型逐 token 回调直写 SseEmitter，短分片风暴造成前端高频重排；
3. 无断连取消：客户端关闭连接后底层推理继续跑完，浪费模型配额（P5-A 只做了连接回收，不涉及模型取消）；
4. 无流式审计与一致性约束：审计只在工具调用时记录，LLM 流式应答没有开始/结束/中断记录；会话记忆若在中途写入半截回答，历史上下文会被污染。

P15 在不改动旧链路的前提下，为「桥接模型 + LangChain4j 编排 + 会话记忆」这条新链路补一套标准 SSE 输出层。

## 2. 分层与职责边界

```
gateway-service   com.rag.gateway.stream
  SseAgentController       GET /internal/agent/stream/chat（SSE 入口，开关判定）
  AgentStreamService       会话校验 / 记忆加载 / 审计编排 / 终态处理
  SseDisconnectHandler     onCompletion|onTimeout|onError → cancel
  SseEmitterSink           SseStreamPacket → SseEmitter.send(event)
        ↓ 依赖（gateway 同时依赖两者，方向不变）
ai-bridge         com.rag.bridge.langchain4j.stream
  SseStreamEvent / SseStreamPacket / SseStreamRequest
  SseAgentStreamAdapter    StreamingChatModel → 标准事件流（协议 + 节流 + 分类）
  StreamThrottleHelper     分片合并与最小间隔
  CancelableStreamingChatModel / StreamCancellation  可取消的桥接模型能力
agent-toolkit     com.rag.agent.toolkit.audit / .session
  StreamAuditStatus / StreamAuditEvent / ToolAuditService.publishStream
  SessionStreamWriter      begin/commit/abort（不改 P13 的 SessionManager/SessionChatMemory）
```

依赖方向仍是 gateway → ai-bridge / agent-toolkit，**ai-bridge 不反向依赖 agent-toolkit**（P10 定下的边界），因此协议与节流放 ai-bridge，会话与审计放 agent-toolkit，编排放 gateway。

## 3. SSE 协议规范

每个事件都是标准 SSE 帧：

```
event: chunk
data: {"event":"chunk","traceId":"...","sessionId":21,"seq":3,"data":{"text":"流式","index":2},"timestamp":1795265573191}
```

| event | 时机 | data 关键字段 |
|---|---|---|
| meta | 流开始（首帧，必有） | model、temperature、topP、maxTokens、throttle{enabled,chunkSize,minIntervalMs} |
| chunk | 增量文本 | text、index |
| tool_call | 工具调用开始 | tool、args、callId |
| tool_result | 工具调用结束 | tool、callId、result、latencyMs |
| completion | 正常结束（终态） | reply、chars、durationMs、usage{inputTokens,outputTokens,totalTokens} |
| error | 异常/拒绝（终态） | code、type、category、retryable、alertLevel、detail |

约束：
- seq 从 1 单调递增，同一条流内唯一；
- traceId 贯穿 meta/chunk/completion/error，并与审计记录一致；
- 终态唯一：completion / error / 断连取消三者互斥（SseStreamHandle 用 CAS 保证幂等）；
- 序列化省略 null 字段，前端只按 event 分发，不再解析裸文本。

## 4. 分片节流

StreamThrottleHelper 持有 `StringBuilder buffer`、`lastFlushAt`：

- 关闭节流（throttle-enabled=false）：收到即发，原样透传（门禁②的对照路径）；
- 开启节流：任意条件满足即 flush —— 缓冲长度 ≥ chunk-size，或距上次 flush ≥ min-interval-ms；
- 结束时 flush 余量，保证不丢尾片。

因此「chunk 长度」不是恒定值：时间窗先到时可能先发一个短片（实测 chunk-size=8 / min-interval=20 时得到 2,8,6），前端不得假设定长。判读节流是否生效看 `meta.throttle` 与日志 `[SseStream] 流完成 chunks=N`。

## 5. 断连取消与资源回收

链路：`SseEmitter.onCompletion/onTimeout/onError → SseDisconnectHandler.cancel(handle) → SseStreamHandle.cancel() → CancelableStreamingChatModel.cancel() → Disposable.dispose()`。

桥接模型 `SpringAiToLangChain4jStreamingChatModel` 实现了 `CancelableStreamingChatModel`（P15 新增接口，继承 StreamingChatModel，只追加 `doChatCancelable`，不改 LangChain4j 原生语义）。

**必须记住的缺陷（本任务实际踩到并修复）**：最初把 `AtomicBoolean cancelled` 与 `Disposable subscription` 做成单例 Bean 的实例字段，导致一次断连后该 Bean 永久处于 cancelled 状态，后续所有流只有 meta 没有 completion（日志 `[Bridge] 流式请求已被取消，跳过模型调用`）。修复方式是每次 `doChatCancelable` 新建内部 `StreamContext`（cancelled + subscription + 返回独立 StreamCancellation），所有回调闭包捕获该 context；并补回归单测 `newStreamWorksAfterPreviousStreamCancelled`。

取消后：`onPartialResponse/onCompleteResponse/onError` 全部先判 context.cancelled 丢弃，避免向已关闭的 emitter 写；`SseEmitterSink.emit` 的 IOException 也会转成 cancel，形成兜底。

## 6. 会话一致性

`SessionStreamWriter` 三段式（不改 P13 代码）：

1. `begin(sessionId,userId,query)` → 立即 `SessionManager.append(UserMessage)`，用户提问即使断连也留痕；
2. `commit(sessionId,userId,reply)` → 只有收到 completion 才写 AiMessage（asyncWrite=true 走 P12 线程池）；
3. `abort(reason)` → 只计数，不写任何消息。

所以断连/报错后重开会话，历史里只有 USER 没有半截 AI 回答；日志 `[SessionStream] 本轮 AI 回复不写入会话 ... reason=...`。P13 的 /internal/session 快照、分页、TTL、压缩全部照旧。

## 7. 流式审计

复用 P12 的 `agent_tool_audit` 表，**不新增列**：

- toolName 固定 `agent-stream`；
- errorType 存状态名：STREAM_STARTED / STREAM_COMPLETED / STREAM_INTERRUPTED / STREAM_FAILED（对应表 error_type 字段，≤32 字符）；
- ok 仅 STREAM_COMPLETED 为 true；sessionId 复用 P12 已有列；
- 入参摘要 = query 前 120 字符（ToolRedactor 脱敏 + 截断），出参摘要 = reply 摘要；
- 异步落库，失败只告警（`ToolAuditService` 既有语义），不影响流。

状态计数可在 `GET /internal/tool-audit/status` 的 `audit.stream` 读到 {started,completed,interrupted,failed}；明细用 `GET /internal/tool-audit/list?toolName=agent-stream`。

## 8. 配置项与热刷新

prefix `ai.agent.stream`（EnvironmentPostProcessor 已接 Nacos 覆盖，order=MIN+26）：

| 键 | 默认 | 说明 |
|---|---|---|
| enabled | true | 总开关；false 时 /chat 立即返回单个 error 事件（6501）并提示回退旧接口 |
| chunk-size | 24 | 节流目标分片字符数 |
| min-interval-ms | 40 | 最小 flush 间隔 |
| throttle-enabled | true | 关闭即原样透传 |
| sse-timeout-seconds | 120 | SseEmitter 超时 |
| tool-events-enabled | true | 是否推送 tool_call/tool_result |

热刷新判据：Nacos 改值 → 日志 `Refresh keys changed: [ai.agent.stream.*]` → 同进程下一条流 meta 即反映新值。/internal/agent/stream/status 可读 adapter.enabled 等实时值。

注意 `@ConditionalOnProperty` 只在启动生效，因此总开关的运行期判定必须写在 Controller/Service 里（P15 已实现），否则热关闭无效。

## 9. 踩坑与判读

1. **YAML 重复顶层键**：往 Nacos 配置追加 `ai:` 段时若文件已有 `ai:`，Spring 的 YAML 解析静默丢弃后一个块（P15 中 ai.bridge.fallback.enabled=false 曾完全不生效）。下发前必须合并进同一节点。
2. **fallback=true 会掩盖 error 事件**：桥接降级后走原生 Spring AI，500 触发 RetryUtils 指数退避，数十秒内既无 completion 也无 error。验证异常码要先 `ai.bridge.fallback.enabled=false`。
3. **异常码漏判**：WebClientResponseException 的 5xx 子类 simpleName 是 InternalServerError，P14 的 httpCode() 按 simpleName 判定曾漏判成 6199；已改为全限定名判定 + 流内二次下钻（classifyStreamError）。
4. **SseEmitter 返回类型**：改为 `ResponseEntity<?>` 会触发 `HttpMessageNotWritableException: No converter for [class SseEmitter] with preset Content-Type 'text/event-stream'`，必须保留 `ResponseEntity<SseEmitter>`。
5. **fat jar 不刷新**：gateway 的 repackage 在旧 jar 存在时可能跳过；改 ai-bridge 后必须 `mvn -pl ai-bridge -am install` 再删 jar 重打包，并用 zipfile 检查内嵌 class。
6. **grep 日志**：Java 输出 GBK 时中文会乱码，启动加 `JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`，读取用 `grep -a`。

## 10. 禁用场景与回滚

不建议使用标准化 SSE 的场景：极低延迟内网直连、前端已有旧 delta 协议且短期不能改、模型供应商不提供流式。

回滚：
1. 软回滚（免重启）：Nacos `ai.agent.stream.enabled=false`，前端改调 /api/chat/stream；
2. 代码回滚：`git revert <P15 commit>` 回到 4783cff，仅移除 stream 包、流式审计增强、SessionStreamWriter、controller；
3. 无 Flyway/表结构变更，无需数据清理。

## 11. 门禁实测证据（2026-11-21，Mock 桩 19434 + gateway 18180）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 报文标准化 | 通过 | events=[meta,chunk,chunk,chunk,completion]，meta 含 model/temperature/topP/maxTokens/throttle，completion chars=16 |
| ② 节流控速 | 通过 | 热改 chunk-size 5/min-interval 1000 → chunk 长度 5,5,5,1；改回 8/20 即时生效 |
| ③ 断连取消 | 通过 | curl -m 2 → `[Bridge] 流式订阅已取消 disposed=true` → `[SseStream] 断连取消`，审计 interrupted=1 |
| ④ 会话一致性 | 通过 | 正常流 messageCount=2；断连/失败 messageCount=1 |
| ⑤ 异常码透传 | 通过 | 6105 MODEL_UNAVAILABLE + detail 原始上下文；审计 STREAM_STARTED/STREAM_FAILED |
| ⑥ 存量无回归 | 通过 | 全量 mvn test：FILES=91 TESTS=494 FAIL=0 ERR=0（454 基线 + 40 新增） |
| ⑦ 热刷新与开关 | 通过 | enabled=false → error 事件 6501；enabled=true → 同 pid 恢复 events=[meta,chunk,chunk,completion] |

Mock 桩特性：body 含 FAIL → 500；user 文本含 SLOW → 每片 sleep 0.6s（用于制造断连窗口）；流式请求为 Transfer-Encoding: chunked，桩必须自行解析 chunk。
