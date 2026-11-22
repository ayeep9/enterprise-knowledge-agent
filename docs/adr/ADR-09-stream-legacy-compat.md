# ADR-09 前后端流式协议兼容规范（新旧流双路由 + 前端 SDK + 调试面板）

- 状态：已采纳（P16，2026-11-22）
- 分支：`feature/distributed-agent`（基线 `8705307` = P15 收尾）
- 关联：ADR-08（P15 SSE 标准化）、ADR-07（P14 统一 AI 异常码）、ADR-06（P13 会话持久化）

## 1. 背景与问题

P15 交付了标准化 SSE 链路 `GET /internal/agent/stream/chat`（6 事件协议 meta/chunk/tool_call/tool_result/completion/error、节流、断连取消、流式审计），但暴露出四个「最后一公里」问题：

1. **新旧流并存无灰度手段**：旧 `GET /api/chat/stream`（step/delta/done）仍在前端使用，新流上线后无统一开关可灰度/回退，出问题只能改代码。
2. **前端无协议适配层**：meta/chunk/completion/error 的解析、seq 校验、traceId 透传、断连/超时/重连全散落在各页面，重复且易错。
3. **链路不可观测**：出问题时无法按 traceId 复盘「事件序列 / 分片时序 / 节流间隔 / 审计状态 / 断连原因」。
4. **缺并发与断连压测手段**：真实模型流式的并发上限、断连后审计与取消是否生效，只能手工逐条验证。

P16 因此在**不改动 P15 桥接核心与旧接口代码**的前提下，新增「兼容层 + 前端 SDK + 调试面板 + 压测脚本」。

## 2. 设计总览

```
浏览器/前端 SDK (frontend/src/utils/agentStreamClient.ts)
        │  新流：GET /internal/agent/stream/chat（P15 标准协议）
        │  旧流：GET /api/chat/stream（step/delta/done，零改动）
        ▼
StreamLegacyRouteFilter ──(ai.agent.stream.legacy-route.enabled=false → 503 code=6501)
        ▼
SseAgentController → AgentStreamService → SseStreamHandle（P15）
        │                         └─ StreamDebugRecorder.wrap(sink)  ← 旁路采样，不参与业务
        ▼
桥上模型（Spring AI StreamingChatModel）→ Ollama / 云端
        │
        └─ 终端后 noteAudit(traceId, COMPLETED|FAILED|INTERRUPTED)
```

设计原则：

- **旁路**：调试录制是 `SseStreamSink` 的装饰器，异常一律吞掉，绝不影响推流与终态；
- **零改动**：旧 `/api/chat/stream` 的 Controller/Handler 一行未改，兼容层只在过滤器里做「精确路径 + 开关」判定；
- **复用**：断连取消完全复用 P15 `SseDisconnectHandler`，审计复用 `agent_tool_audit`，不新增表、不新增 Flyway；
- **热生效**：所有开关走 `Environment` 实时读（`StreamRouteProperties`），Nacos 发布后 2–3s 生效，无需重启。

## 3. 双路由兼容

### 3.1 开关

| 键 | 默认 | 语义 |
|---|---|---|
| `ai.agent.stream.legacy-route.enabled` | true | true=旧 `/api/chat/stream` 正常；false=旧接口直接 503 + code 6501（提示改走新流） |
| `ai.agent.stream.legacy-route.fallback-message` | 旧流式接口已关闭，请改用 /internal/agent/stream/chat | 503 响应里的提示文案 |
| `ai.agent.stream.debug.enabled` | true | 调试面板与录制总开关；false 时 `/internal/stream-debug/**` 一律 403，且不记录 |
| `ai.agent.stream.debug.max-entries` | 200 | 内存保留的 trace 条数（clamp 10–2000），超出淘汰最旧 |
| `ai.agent.stream.debug.list-limit` | 50 | 列表默认条数（clamp 1–200） |
| `ai.agent.stream.stress.max-concurrency` | 8 | 压测脚本默认并发上限（clamp 1–64），由脚本读取，服务端不做强制 |

`StreamRouteProperties`（`com.rag.bridge.langchain4j.stream`）与 P15 的 `StreamProperties` **共用前缀但职责分离**：前者只管路由/调试/压测，后者只管协议/节流/超时。

### 3.2 关闭时的响应契约

```http
HTTP/1.1 503 Service Unavailable
Content-Type: application/json;charset=UTF-8
```

```json
{"code":6501,"message":"旧流式接口已关闭（ai.agent.stream.legacy-route.enabled=false），请改用 /internal/agent/stream/chat",
 "data":{"fallback":"/internal/agent/stream/chat","legacyRouteEnabled":false,"retryable":true,"alertLevel":"INFO"}}
```

前端看到 6501 且 `data.fallback` 存在时，应直接把请求切到新流，无需人工干预。

## 4. 前端 SSE 订阅 SDK

位置：`frontend/src/utils/agentStreamClient.ts`（纯可擦除 TypeScript，Node ≥ 22 可直接 `node --test` 跑，无需构建）。

| 能力 | 实现 |
|---|---|
| 帧解析 | `splitSseFrames` 按空行切帧（支持 CRLF、`: 注释心跳`、多行 data 拼接），`parseSseFrame` 解析 `event:`/`data:` 并保留 traceId/sessionId/seq/code/type |
| 序号校验 | `SequenceValidator` 期望从 1 连续；gap/duplicate/backward 记为 `SeqAnomaly` 并回调 `onSeqAnomaly`，**不中断消费** |
| 事件分发 | meta→onMeta；chunk→onChunk（累计 reply/chars/chunks）；tool_call/tool_result→对应回调；completion→status=completed；error→status=failed（透传 code/type/retryable/alertLevel/category） |
| traceId | 生成或复用调用方 traceId，写入 `X-Trace-Id` 请求头；服务端同一值回传；不一致计入 `traceMismatches` |
| 超时 | 空闲超时（默认 120s，测试可调小），超时 abort → status=timeout + code 6101 |
| 断连 | `client.close()` → status=aborted；外部 `AbortSignal` 同样生效 |
| 重连 | 仅「传输层异常且无终态」重连一次（`maxRetries=1`，延迟 500ms），重连回调 `onReconnect`；HTTP 非 2xx 与 error 事件**不重连** |
| 汇总 | `AgentStreamSummary{traceId,sessionId,status,reply,chunks,chars,events,durationMs,firstEventMs,firstChunkMs,seqAnomalies,traceMismatches,retries,error}` |

`start()` 永不抛终态异常，错误统一放 `summary.error`，便于上层统一提示。

## 5. 调试观测面板

后端：`backend/gateway-service/src/main/java/com/rag/gateway/stream/`

| 端点 | 说明 |
|---|---|
| `GET /internal/stream-debug/status` | 运行态：enabled/traces/maxEntries/listLimit/droppedTraces/droppedEvents/lastTraceId/legacyRouteEnabled/stressMaxConcurrency + legacyRejected |
| `GET /internal/stream-debug/list?sessionId=&limit=` | 倒序摘要列表（traceId/session/user/query/status/事件数/字数/耗时/首分片/审计状态） |
| `GET /internal/stream-debug/detail/{traceId}` | 完整事件序列（seq/event/deltaMs/chars/code/type/message/text 预览 200 字符）+ seqAnomalies + seqMonotonic + auditStatus/auditDetail |
| `POST /internal/stream-debug/clear` | 清空内存记录 |

`StreamDebugRecorder` 要点：
- 每个 trace 最多 500 事件，超出 `droppedEvents++`；
- trace 数超 `max-entries` 淘汰最旧并 `droppedTraces++`；
- 终态：completion→COMPLETED、error→FAILED；断连由 `AgentStreamService` 的 `onCancelled` → `noteAudit(INTERRUPTED, reason)` 补写；
- `debug.enabled=false` 时 `wrap` 原样返回委托对象，零开销、零记录。

前端页面：`frontend/debug/stream-debug.html`（纯静态、内联 CSS/JS，可直接双击或用 `python -m http.server 18090` 打开）。页面用 `fetch` 流式读而非 `EventSource`，因为 `EventSource` 无法携带 `X-Internal-Token`/`X-Auth-Token` 鉴权头。

## 6. 压测脚本

`scripts/stream-stress-test.ps1`，参数：`BaseUrl/InternalToken/User/Password/DeviceFingerprint/Mode/Concurrency/Query/TimeoutSeconds/DisconnectAfterMs/NacosAddr/DataId/Json`。

| Mode | 内容 |
|---|---|
| `concurrent` | 并发 N 条新流，统计 completed/failed、首分片时延、字符数 |
| `disconnect` | 指定毫秒后取消订阅，再轮询 `/detail/{traceId}` 断言 `auditStatus=INTERRUPTED` |
| `hotswitch` | Nacos 发布 `legacy-route.enabled` 并**轮询 `/status` 直到与期望一致**（最长 12s），再探测旧接口 |
| `all` | 以上全部 + 基线健康检查 |

两个关键约束（踩坑产物）：
1. **新流会话必须用 `POST /internal/session`**（P13 `agent_session` 表）；旧 `POST /api/sessions` 建的是 chat 会话表，拿去请求新流会直接 `error:会话不存在`。
2. **热切换必须轮询状态**，固定 `sleep 1.5s` 会读到旧值（Nacos 推送 + 绑定生效约 2–3s），从而误判「开关不生效」并破坏复核结论。

## 7. 附带修复：Sentinel 对旧 SSE 的双重计数

压测首次运行时旧 `/api/chat/stream` 100% 返回 `429 Blocked by Sentinel (flow limiting)`。根因不是规则错，而是**同一请求被计数两次**：

- P5-B 的 `SentinelGatewayFilter` 先 `SphU.entry(resource)`；
- spring-cloud-alibaba 2025.1.0.0 自带的 `SentinelWebInterceptor` 又对同一 web 资源 entry 一次；
- 而 Nacos 规则里 `/api/chat/stream` 是 `count=1` QPS → 一次请求计两次，必然被拦。

修复：`application.yml` 增 `spring.cloud.sentinel.filter.enabled: false`，保留 P5-B 自己的过滤器统一限流（它负责返回规范 JSON 与 SSE 规则），避免重复计数。该键改动后必须重新打包 gateway 才能生效。

## 8. 门禁实测（2026-11-22，Ollama 真实模型 + gateway 18180）

| 门禁 | 结果 | 证据 |
|---|---|---|
| ① 双路由共存 | 通过 | `legacy-route=false` → 旧接口 HTTP 503 body code=6501 + fallback；恢复 true → 同一 pid 返回 200 text/event-stream（未重启）；新接口全程独立正常 |
| ② 前端 SDK | 通过 | 13 个 `node --test` 用例全绿（帧解析/CRLF/多行 data/seq 跳号/超时/断连/重连一次/非 2xx 不重连/错误码透传/traceId 不匹配）；真实链路连跑 3 次 status=completed、chunks 10/12/5、seqAnomalies 0、retries 0 |
| ③ 调试面板 | 通过 | `/list`、`/detail/{traceId}` 返回事件序列与节流间隔；断连 trace `auditStatus=INTERRUPTED`、`auditDetail=SSE 连接异常: IOException`；`debug.enabled=false` → 三个端点全部 403 code=6501 |
| ④ Nacos 热刷新 | 通过 | `legacy-route.enabled` 双向生效（503↔200，未重启）；`debug.enabled` 403↔200；`stress.max-concurrency` 3↔8 在 `/status` 即时可见 |
| ⑤ Ollama 真实 E2E | 通过 | `meta seq1 → chunk seq2..12 → completion seq13`（reply 51 字），traceId 原样回传；会话落库 USER+AI 两条；断连会话仅 1 条 USER（不写 AI），审计 INTERRUPTED |
| ⑥ 全量回归 | 通过 | `mvn -B -o test`：FILES=94 TESTS=**513** FAIL=0 ERR=0（494 + 19 新增）；前端 13 用例全绿 |
| ⑦ 异常对齐 | 通过 | 不存在会话 → `event:error` `{"code":6401,"type":"SESSION_NOT_FOUND","data":{"category":"SESSION","retryable":false,"alertLevel":"WARN"}}`；SDK 原样透传 code/retryable/alertLevel |

压测脚本 `-Mode all` 终态 **7/7 PASS**（并发 3/3 completed、断连 INTERRUPTED、热切换 503↔200、Nacos 逐字节复原 252 字节 sha1 一致）。

## 9. 踩坑

1. **旧接口契约**：是 `GET /api/chat/stream?sessionId=&message=`（不是 `query`），且在 handler 内同步跑完 RAG+模型才返回响应头，客户端超时须 ≥90s。
2. **新流会话来源**：必须 `POST /internal/session`（P13 表），不能用旧 `POST /api/sessions`。
3. **热切换判据**：Nacos 发布后要轮询 `/internal/stream-debug/status`，固定 sleep 会读到旧值。
4. **断连审计时点**：服务端只在「下一次向已断连接写分片」时才回调 `onCancelled`，冷启动首片可能 4–5s，断言需轮询最长 20s。
5. **Sentinel 双重计数**：`sentinel.filter.enabled=false` 后必须重新打包 gateway，否则 fat jar 里仍是旧配置。
6. **打包前置**：先杀占用 `target/*.jar` 的 java，否则 `repackage` 报 `Unable to rename ... .jar to .jar.original`。
7. **后台进程**：`ops_bash` 里 `nohup ... &` 会随 run_code 结束被回收，常驻进程用 Python `subprocess.Popen(DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP)`。
8. **SDK 偶发传输中断**：首轮实跑出现一次 status=transport（2 分片后中断、触发一次重连、同 trace 服务端有两条流），后续 3 次未复现；已登记为遗留风险，SDK 已内置一次重连兜底。

## 10. 禁用场景与回滚

不适用 P16 的场景：
- 需要服务端推送文件/二进制流（SSE 只适合文本事件）；
- 客户端不支持 `fetch` 流式读取（旧浏览器）→ 保持旧 `/api/chat/stream`；
- 生产环境不需要调试面板 → `ai.agent.stream.debug.enabled=false`（403 + 零记录）。

回滚：
1. 软回滚（首选，无需重启）：Nacos `ai.agent.stream.legacy-route.enabled=true` 恢复旧流；`debug.enabled=false` 关闭面板；
2. 配置复原：`\scripts\rag-retrieval-mode.ps1 -Mode reset`（受管块移除，`rag-gateway.yaml` 回 252 字节基线）；
3. 代码回滚：`git revert <P16 commit>` → 回 P15 `8705307`；无 Flyway/表结构变更，无需清理数据；
4. 只回滚 Sentinel 修复：删除 `spring.cloud.sentinel.filter.enabled: false` 并重打包（旧 SSE 会恢复 429）。

## 11. 交付物对照

| # | 交付物 | 落点 |
|---|---|---|
| 1 | 双路由兼容过滤器 | `backend/gateway-service/src/main/java/com/rag/gateway/stream/StreamLegacyRouteFilter.java` |
| 2 | 前端 SSE SDK | `frontend/src/utils/agentStreamClient.ts` + `frontend/test/agentStreamClient.test.mjs` |
| 3 | 调试面板 | `StreamDebugRecorder.java`、`StreamDebugController.java`、`frontend/debug/stream-debug.html` |
| 4 | 压测脚本 | `scripts/stream-stress-test.ps1` |
| 5 | 配置类 + PostProcessor | `StreamRouteProperties.java`、`StreamEnvironmentPostProcessor.java`（+5 键） |
| 6 | ADR-09 | 本文件 |
| 7 | 单测 | 19 个后端新增 + 13 个前端用例 |
| 8 | 文档 | 本文件、`docs/nacos-container-guide.md` §20、`SESSION_STATE.md` |
