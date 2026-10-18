# P5-C SSE 逐 token 真流式

## 1. 设计落点
- **LLM 层**：`common-core/llm/ModelGateway` 新增 `streamChat(messages, Consumer<String> onToken)`（默认降级为 chat 整段推送，老实现零破坏）；`OpenAiCompatModelGateway` 覆盖为真实 SSE：POST `/chat/completions {stream:true}`，WebClient `bodyToFlux(String)` 逐 `data:` 帧解析 `choices[0].delta.content`，逐 token 回调 onToken，`[DONE]` 收尾。
- **qwen3 thinking 取舍**：`delta.reasoning_content`（思考链）一律过滤不外发，仅累积 `delta.content` 作用户可见答案——与 P5-A 对外语义对齐。
- **MainAgent**：新增 `run(..., Consumer<String> onToken)` 重载（原 run 委托 null，零回归）；CHITCHAT 直答与 RAG 合成在 onToken 非空时走 streamChat，逐 token。
- **agent 内部流式接口**：`POST /internal/chat/stream` 在 `llm.stream.enabled=true` 时把 onToken 直接转 SSE `delta`（逐 token）；false 时回退 P5-A 按 20 字分段回放。
- **gateway**：remote 经 WebClient 透传 agent delta（链路不变）；local 新增 `AgentChatPort.runStream`，进程内直调 MainAgent.run(...,onToken)。
- **开关**：`rag.llm.stream-enabled`（默认 true）；sse.mode=remote|local 不变。

## 2. 实测证据
### remote（sse.mode=remote，gateway 2764→agent 12428）
curl -N `GET /api/chat/stream?sessionId=92&message=你好`，逐 token：
```
16:28:04.492 event:delta data:{"text":"你好"}
16:28:04.654 event:delta data:{"text":"！"}
16:28:04.655 event:delta data:{"text":"有什么"}
16:28:04.655 event:delta data:{"text":"问题"}
16:28:04.656 event:delta data:{"text":"可以"}
16:28:04.657 event:delta data:{"text":"问我"}
16:28:04.657 event:delta data:{"text":"哦"}
16:28:04.658 event:delta data:{"text":"~"}
16:28:04.659 event:step DECISION/ANSWER
16:28:04.660 event:done data:{"reply":"你好！有什么问题可以问我哦~"}
16:28:04.661 data:[DONE]
```
token 长度 2/1/3/2/2/1/1/1 字（非固定 20 字），证明 LLM stream=true 原生逐 token。

### local（sse.mode=local，gateway 37348 进程内）
同样逐 token：你好/！/有什么/我可以/帮/你的/吗/？（长度不一），done 带完整 reply/traceId/sessionId。

### e2e
e2e-demo.ps1 合计 PASS=10 FAIL=0（上传/问答/天气/审批/软删全过）。

## 3. 测试
全量 `mvn clean package` BUILD SUCCESS：common19/rag64/agent43/gateway32 = 158 全绿（零回归）。

## 4. 局限
- 流式模式下 step(DECISION/SUB_AGENT) 在最终答案之后补发（MainAgent 编排完才拿到 steps 列表）；不影响前端逐字体验，后续可增量推 step。
- llm.stream.enabled=false 走既有 20 字回放代码路径（P5-A 保留）。
- 未加断连取消传播的额外单测；生产建议补背压/超时调优。

## 5. 补完轮（单测 + 矩阵）
### 5.1 单测（common-core OpenAiCompatModelGatewayTest +2）
- `streamChat_parsesDeltasTokenByToken`：MockWebServer 返回多行 `data:` SSE + `[DONE]`，断言 onToken 序列=[你好,！,有什么]、完整答案拼接、请求体含 `stream:true`。
- `streamChat_filtersReasoningContent`：reasoning_content 不外发，仅 content 累积。
- surefire：common-core 19→**21**，全量 **160**（common21/rag64/agent43/gateway32），0 Fail/0 Error。

### 5.2 配置命名
最终值 **`rag.llm.stream-enabled`**（LlmProperties `rag.llm.*` 块）。理由：与既有 `rag.llm.base-url/model/api-key/temperature/timeout-seconds` 同块一致，配置注入类与 Nacos dataId（`{service}-{profile}.yaml` 的 rag.llm.* 段）无需新建前缀；代码读取处 LlmProperties.isStreamEnabled()。任务书 `llm.stream.enabled` 为语义名，落地沿用 rag.* 块保持一致性。

### 5.3 四组合矩阵实测
| llm.stream | sse.mode | 行为证据 |
|---|---|---|
| true | remote | 9 个 delta 时间戳 27.294→27.326 分散，token 变长（逐 token）|
| true | local | 8 个 delta 变长（你好/！/有什么/我可以/帮/你的/吗/？），时间戳分散 |
| false | remote | agent 日志 `stream=false`，同步跑完按 20 字整块回放（短答案单 delta）|
| false | local | 走 ChatController.streamLocal 的 else 分支，20 字固定块回放（P5A 保留路径）|

### 5.4 断连取消
客户端断开时 delta 回调抛 `RuntimeException("client-disconnect")` 中断后续推送（agent InternalAgentController / gateway ChatController 均有 try-catch）；SseSessionRegistry onTimeout/onCompletion 回收（既有 SseSessionRegistryTest 2 例 active 计数回落已覆盖）。

