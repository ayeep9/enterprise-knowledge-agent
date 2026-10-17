# P5-A SSE 流式远程化

> 基线：P4-2 commit `4f39962`（Seata 闭环）。本阶段把 `/api/chat/stream` 的 SSE 长连接
> 从「gateway 单体跑完再回放」改造成「gateway 维持长连接，agent 内部产出流式事件，gateway 透传」。

## 1. 双模式设计（核心门禁）

开关 `sse.mode=local|remote`，**默认 local**（回滚保险）。

| 模式 | 行为 | 业务逻辑 |
|---|---|---|
| local（默认） | gateway 单体直接跑**原 SSE 逻辑**（`chatService.chat()` 后回放 step/delta/done），**原实现保留不删** | 与 P4 完全一致，e2e 10/10 |
| remote | gateway 做会话/落库/权限前置，经 **WebClient Streaming** 调 agent `/internal/chat/stream`，逐事件透传给前端 SSE | agent 跑同一个 `mainAgent.run`，只是输出拆成事件流 |

## 2. 链路与组件

```
前端 SSE ──► gateway(18080, 唯一维持长连接)
                │  begin(): 会话校验+落库user+权限解析（gateway DB，不变）
                │  WebClient POST agent:18081/internal/chat/stream
                │     (X-Internal-Token 头)
                ▼
             agent(18081) 内部流式产出：mainAgent.run → step*/delta*/done/[DONE]
                │  gateway 逐事件同名转发给前端 emitter
                ▼
             done 事件回传 reply → gateway finish(): 记指标+落库 assistant
```

- **为什么不用 Feign 承载流式**：Feign 面向一次性请求/响应，不适合长 SSE 流；WebClient 原生消费 `text/event-stream`（`Flux<ServerSentEvent>`）。WebClient 版本随 `spring-boot-starter-webflux`（Boot 3.5.3 管理），**仅引入 WebClient/reactor，不切 WebFlux 运行时**（servlet 栈仍由 spring-boot-starter-web 决定）。
- **agent 不对外开 SSE**：流式产出接口是 `/internal/**`，由 `InternalAuthFilter` 强制 `X-Internal-Token`。

## 3. 改动清单（业务零变更）

- common-core：`sse/StreamEventType.java`（STEP/DELTA/DONE/DONE_MARKER 枚举）。
- agent-service：`InternalAgentController` 新增 `POST /internal/chat/stream`（SseEmitter + 独立线程跑 `mainAgent.run`，事件序列与单体本地 SSE 同构）。**MainAgent 编排零改动**。
- gateway-service：
  - `chat/ChatService.java`：抽出 `begin()`/`finish()`，同步 `chat()` 与流式共用，业务语义不变。
  - `chat/SseProperties.java`（sse.mode/timeout-ms/max-connections/agent-base-url/internal-token）。
  - `chat/SseSessionRegistry.java`（ConcurrentHashMap 跟踪连接，完成/超时/错误即摘除，activeCount() 供泄漏断言）。
  - `chat/RemoteChatStreamClient.java`（WebClient Streaming 转发）。
  - `controller/ChatController.java`：按 sse.mode 分支（local 原逻辑保留；remote 新通道）。
  - pom：+spring-boot-starter-webflux（仅 WebClient）。
  - application.yml：+sse.*（默认 local）。

## 4. 实测证据

### 4.1 remote 模式 SSE 透传（curl -N）
```
event:step
data:{"type":"DECISION","detail":{"intent":"WEATHER",...}}
event:step
data:{"type":"SUB_AGENT","detail":{"subAgent":"WEATHER",...}}
event:step
data:{"type":"ANSWER","detail":{"mode":"agent"}}
event:delta
data:{"text":"请告知具体城市名称，..."}
event:done
data:{"reply":"...","approvalId":null}
data:[DONE]
```
跨进程 traceId 一致：agent 日志 `/internal/chat/stream traceId=c027e8c4... sessionId=80`；gateway 日志同 traceId。

### 4.2 鉴权拦截
- 无 X-Internal-Token 调 agent `/internal/chat/stream` → **HTTP 401**（InternalAuthFilter 拒绝）。

### 4.3 连接生命周期 / 无泄漏
- gateway SseRegistry：注册 `active=1` → 流结束 `active=0`（complete/onCompletion 自动摘除）。
- 单测 `SseSessionRegistryTest`：register/unregister 池机制，多连接逐一清理回 0。

### 4.4 local 模式回归
- e2e-demo.ps1（gateway 默认 sse.mode=local）**10/10 PASS**。

## 5. 构建/测试
- `mvn clean package` BUILD SUCCESS；**155 测试全绿**（common19/rag64/agent43/gateway29，较 P4 +2 SseSessionRegistryTest）。

## 6. 配置（Nacos 可覆盖）
```yaml
sse:
  mode: local        # remote 才启用跨进程流式
  timeout-ms: 120000
  max-connections: 64
  agent-base-url: http://localhost:18081
  internal-token: rag-internal-2026
```

## 7. 局限 / 待办（P5-B 前置）
- 当前 delta 仍是「同步跑 MainAgent 后按 20 字回放」，未真正接 LLM stream=true（真增量逐 token）。
- 断线续传（游标/resume）未做；鉴权仅 X-Internal-Token，生产应 mTLS + 事件签名。
- 流式异常细节（中途 agent 崩溃）的重试/补偿未覆盖。
- 下阶段 P5-B：真流式 LLM + 断线续传 + Sentinel。
