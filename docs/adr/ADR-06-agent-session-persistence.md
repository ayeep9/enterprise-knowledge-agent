# ADR-06 Agent 会话持久化、记忆隔离与压缩策略（P13）

> 状态：已采纳（2026-11-21）
> 分支：`feature/distributed-agent`（main 锁定 `b65c475`）
> 前置基线：P12 `4b5dca7`（377 单测全绿）
> 模块：`backend/agent-toolkit`，包 `com.rag.agent.toolkit.session`（不新增 Maven 模块）

## 1. 背景与目标

P11/P12 的 Agent 编排（`ToolAgentDemo`）用 `MessageWindowChatMemory` 做进程内记忆：进程重启即丢失、多实例不共享、无法审计「某次会话里调用了哪些工具」。P13 要求：

1. 会话与消息落库（JPA + Flyway），绑定 `sessionId + userId`；
2. 用户之间、会话之间上下文严格隔离；
3. 会话生命周期（创建 / 归档 / 过期 TTL / 软删除）与分页快照；
4. 消息逼近上下文阈值时自动压缩历史（复用 P10 桥接模型），失败不阻断对话；
5. 开关可回退：关持久化即退化为内存临时会话；
6. 审计记录可关联 `sessionId`。

## 2. 会话模型

```
agent_session (id BIGINT AI PK, user_id, title, status, message_count, char_count,
               compressed_count, compress_count, compressed_at,
               created_at, updated_at, expire_at, deleted, deleted_at)
  KEY idx_session_user(user_id, updated_at)
  KEY idx_session_expire(expire_at)
  KEY idx_session_status(status, deleted)

agent_session_message (id BIGINT AI PK, session_id, seq, role, content MEDIUMTEXT,
                       char_count, compressed, created_at)
  KEY idx_msg_session_seq(session_id, seq)
  KEY idx_msg_session_time(session_id, created_at)
```

设计要点：

- **主键刻意选 BIGINT 自增**，与 P12 审计表 `agent_tool_audit.session_id BIGINT` 对齐，工具调用可用于会话维度检索且**不需要改 P12 表结构**；LangChain4j `memoryId` 用其字符串形式。
- `status`：`ACTIVE` / `ARCHIVED` / `EXPIRED` / `DELETED`；软删除 = `deleted=1` + `status=DELETED`。
- `expire_at` 滑动过期：每次追加消息顺延 `ttl-seconds`；`ttl-seconds<=0` 表示永不过期。
- 实体名/仓库名与既有类冲突（`common-core` 已有 `SessionEntity`/`SessionRepository`）→ 实体加 `@Entity(name="AgentSessionEntity")`，仓库命名 `AgentSessionRepository`/`AgentSessionMessageRepository`，控制器 Bean 名 `agentSessionController`（详见 §9 踩坑）。

## 3. 消息序列化方案

- 统一用 LangChain4j 官方序列化：`ChatMessageSerializer.messageToJson` / `ChatMessageDeserializer.messageFromJson`。
- 覆盖 `SystemMessage` / `UserMessage` / `AiMessage`（含 `toolExecutionRequests`）/ `ToolExecutionResultMessage`，结构无损（实测 AI 行保留 `toolExecutionRequests` 字段）。
- `role` 列只是冗余索引（`SYSTEM/USER/AI/TOOL/SUMMARY`），真实结构以 JSON 为准；VO 二次解析时按类型取文本，解析失败降级为原文。

## 4. 记忆压缩策略

触发条件（只在「需要加载上下文」时判定，`loader` 内执行）：

1. 有效消息（`compressed=false`）条数 > `keep-recent-messages + 1`；且
2. 有效消息字符数之和 > `compress-threshold`。

折叠方式：

- 保留最近 `keep-recent-messages` 条；
- 更早的有效消息**标记** `compressed=1`（不物理删除，保留可审计原文）；
- 插入一条 `role=SUMMARY` 的 `SystemMessage`，内容 `[历史摘要] <摘要正文>`，`seq = 首个有效消息 seq - 1`（多次压缩递减，始终排在保留消息之前且不与历史摘要同号）；
- 历史摘要本身在下一轮可再次被折叠（`compressed=1`），避免摘要无限增长。

失败降级（**绝不阻断主对话**）：

- 压缩超时：`compress-timeout-ms`（默认 8000，Nacos 热刷新）；实现用 `FutureTask + executor.execute` + `future.get(timeout)`，超时 `cancel(true)` 并返回失败结果，日志 `[SessionCompress] 压缩超时（Nms）已降级为不压缩（不阻断对话）`；
- 模型异常/空摘要：返回 `CompressResult.fail`，日志 WARN，随后按 `max-message-count` 截断加载（`[Session] 会话 X 有效消息 N 条超过上限 M，已截断保留最近消息`）；
- 压缩走 **P10 桥接 ChatModel**（`dev.langchain4j.model.chat.ChatModel`），不新增模型接入。

## 5. TTL 淘汰

- 读路径惰性判断：加载/追加前若 `expire_at <= now` → 标记 `EXPIRED` 并抛「会话已过期」（HTTP 503）；
- 定时清理：`SessionCleanupScheduler` @Scheduled（`cleanup-fixed-delay-ms`，默认 60000）分批 100 条把过期 ACTIVE 会话标记 `EXPIRED`，日志 `[Session] TTL 淘汰会话 N 个（标记 EXPIRED）`；
- `cleanup-enabled=false` 只关定时任务，读路径惰性过期仍然生效。

## 6. 异步写入

- `appendAsync` 复用既有 `approvalExecutor` 线程池（不新增线程池）；拒绝/异常只 `writeFailures++` + WARN，不影响问答响应；
- `append` 同步版供接口与单测使用；
- 写入后刷新 `message_count/char_count/compressed_count` 与 `expire_at`。

## 7. 权限与审计关联

- 所有会话操作经 `SessionManager.requireEntity(sessionId, userId)`：非本人且非 ADMIN → `SessionAccessDeniedException`（403），`deniedCount++`；
- `GET /internal/session/list` 只返回本人会话；ADMIN 查询他人需显式传 `userId`（当前实现按本人，管理员全量走审计接口）；
- 工具调用审计：`ToolAuditQuery.sessionId` + `GET /internal/tool-audit/list?sessionId=`（普通用户仍强制 `scope=SELF`）；
- 会话 ID 传递：`ToolAgentDemo.chat(sid, ...)` 与 `RegistryToolExecutor.execute(request, memoryId)` 都把会话 ID 写入 MDC `toolSessionId`，切面读取后落 `agent_tool_audit.session_id`。

## 8. 开关与降级矩阵

| 配置 | 默认 | 关闭后行为 |
|---|---|---|
| `ai.agent.toolkit.session.enabled` | true | 会话接口 503；`SessionChatMemoryProvider` 返回内存 `MessageWindowChatMemory`，Agent 对话仍可用（不落库） |
| `ai.agent.toolkit.session.auto-compress` | true | 只截断不压缩 |
| `ai.agent.toolkit.session.cleanup-enabled` | true | 只靠读路径惰性过期 |
| `ai.agent.toolkit.session.async-write` | true | 同步落库（测试/排障用） |
| `ai.agent.toolkit.session.chat-enabled` | true | `/internal/session/chat` 关闭 |

全部键 12 + 1（`compress-timeout-ms`）支持 Nacos 热刷新（`SessionProperties` 实时读 Environment，无需重启）。

## 9. 踩坑记录

1. **Bean/实体/仓库三重命名冲突**：`sessionController`（gateway 已有）、`SessionEntity`（common-core）、`sessionRepository`（common-core）→ 分别改 Bean 名、`@Entity(name=...)`、仓库重命名；症状分别是 `ConflictingBeanDefinitionException`、`share the entity name`、`required a bean of type ...SessionRepository that could not be found`。
2. **压缩阻塞主对话（真实缺陷）**：Ollama 停止时 Spring AI 默认重试退避让压缩线程挂起 4 分钟以上（`ThreadWaitSleeper.sleep`），HTTP 30s 超时、事务长期占用连接 → 必须加超时熔断（§4）。
3. **JPQL 批量更新与一级缓存**：`markCompressed` 后同事务再查仍见 `compressed=false` → `@Modifying(clearAutomatically=true, flushAutomatically=true)`。
4. **H2 与 MySQL 的 DDL 差异**：实体 `columnDefinition="MEDIUMTEXT"` 在 H2 `ddl-auto=create-drop` 下不可用 → 改 `@Lob`，生产由 Flyway 建 `MEDIUMTEXT`，两侧兼容。
5. **摘要 seq 冲突**：固定 `seq=0` 会在二次压缩后出现两条 0 → 改 `min(seq)-1` 递减。
6. **P10 桥接双 `/v1`**：`baseUrl=http://localhost:11434/v1` + 默认 `completionsPath=/v1/chat/completions` → 实际请求 `/v1/v1/chat/completions`，真实 Ollama 会 404；属 P10 历史配置问题，P13 未改（见遗留风险）。
7. **Windows 后台启动**：`nohup`/`Start-Process` 在 shell 退出时被回收 → 用 Python `subprocess.Popen(creationflags=DETACHED_PROCESS|CREATE_NEW_PROCESS_GROUP)` 常驻。
8. **日志中文乱码**：Java 控制台默认 GBK → 启动前 `JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`。

## 10. 禁用场景

- 单实例、纯内存会话可接受的演示环境：`session.enabled=false` 省掉 DB 写入；
- 强合规场景要求「原文永不摘要」：`auto-compress=false`（只截断）；
- 多实例共享会话：需保证 `agent_session` 使用同一 MySQL 且负载均衡不粘滞（当前按 sessionId 路由到任意实例即可，因为状态在 DB）。

## 11. 实测证据（2026-11-21，gateway 单进程 18180 + 真实 MySQL，桩模型替代 Ollama）

| 门禁 | 证据 |
|---|---|
| ① 会话隔离与持久化 | 建会话 → 追加 → 重启进程后 `GET /internal/session/1` 仍返回 24 条消息（含 SUMMARY/AI/USER），`compressCount=2`；`chat` 上下文从 DB 加载（`contextMessages=8`） |
| ② TTL 淘汰 | `ttl-seconds=5` 建会话 → 20s 后 `GET` 返回 503「会话已过期: 3」；另一会话不读，60s 内被调度器标记 `EXPIRED`（日志 `[Session] TTL 淘汰会话 1 个（标记 EXPIRED）`） |
| ③ 压缩触发与降级 | 成功：`POST /compress` → `{compressed:true, foldedMessages:3, summaryChars:43}`，日志 `[SessionCompress] 压缩完成`；降级：停模型后 `compress-timeout-ms=1000` → 1s 返回 `{degraded:true, error:"压缩超时(1000ms)…"}`，随后 `chat` 正常 200（`contextMessages=5`，加载时截断 6→4） |
| ④ 开关降级 | `enabled=false` → `POST /internal/session` 与 `/chat` 均 503「会话持久化已关闭」；`POST /internal/tool-agent/demo` 仍 200（内存 ChatMemory） |
| ⑤ 权限与审计 | bob 读 alice 会话 → 403「无权访问会话 1」；`/internal/tool-audit/list?sessionId=1`（alice ADMIN）→ `total=1` 且行内 `sessionId=1`；bob 同查询 → `scope=SELF, total=0` |
| ⑥ 存量无回归 | P8/P9/P10/P11/P12 代码零改动（仅 3 处新增式小改：ToolAuditQuery/Service/Controller 加 sessionId 过滤） |
| ⑦ 单测全绿 | `mvn -B -o test`：FILES 81 / **TESTS 427** / FAIL 0 / ERR 0（377 + 50 新增） |

## 12. 回滚

1. 软回滚（免重启）：Nacos `ai.agent.toolkit.session.enabled=false` + `auto-compress=false`；
2. 代码回滚：`git revert <P13 commit>` → 回到 P12 `4b5dca7`；全部为新增代码；
3. 数据库兜底：`agent_session`/`agent_session_message` 可保留；若需重跑 Flyway，删除 `flyway_schema_history` 中 `version=7` 的记录。
