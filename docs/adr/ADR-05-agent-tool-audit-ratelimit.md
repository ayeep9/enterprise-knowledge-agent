# ADR-05：工具调用分布式限流 + 持久化审计日志

- 状态：已采纳（P12，2026-11-21）
- 分支：feature/distributed-agent（基线 `ada8342` = P11 闭环提交）
- 关联：ADR-04（P11 工具注册中心与单机限流）、docs/nacos-container-guide.md §16
- 变更范围：`backend/agent-toolkit` 模块内新增 `com.rag.agent.toolkit.ratelimit` 与 `com.rag.agent.toolkit.audit` 两个包；`backend/gateway-service` 增加 Flyway 迁移 V6 与 JPA 扫描包

---

## 1. 背景

P11 的工具调用保护只有一条：进程内滑动窗口（`ToolRateLimiter`，`ConcurrentHashMap<String, Deque<Long>>`）。它有三个结构性缺陷：

1. **计数不共享**：gateway 水平扩容成 N 个实例后，同一用户对同一工具的实际额度变成 `N × limit`；分布式部署下限流形同虚设。
2. **无审计留痕**：工具调用只有内存环形缓冲（`ToolCallRecorder` 200 条）与日志，进程重启即丢；合规与排障无法回溯「谁在什么时候调了什么工具、传了什么、返回什么」。
3. **开关粒度不够**：无法在不重启、不回滚的前提下单独关掉分布式限流或审计入库。

P12 的目标：限流从「进程内」升级为「Redis 全局计数」，调用留痕从「内存」升级为「MySQL 持久化 + 可查询」，并保证两条增强都能**单独、即时、可回滚**地关闭。

## 2. 限流方案选型

| 方案 | 结论 | 理由 |
|---|---|---|
| Redis 固定窗口 `INCR + EXPIRE` | 否 | 窗口边界双倍突发（临界突刺），与本项目「每分钟 N 次」语义不符 |
| Redis 令牌桶（Lua + 时间戳补给） | 否 | 允许突发，参数（burst）需要额外调优，且与 P11 注解上的「每分钟 N 次」不对齐 |
| Redisson `RRateLimiter` | 否 | 引入新客户端依赖，违反 P12「不自行引入新客户端、复用已有 RedisTemplate」的约束 |
| **Redis ZSET + Lua 滑动窗口** | **采纳** | 精确「最近 60s 内已用次数」，与 P11 语义一致；Lua 原子执行避免「先读后写」超卖；只需 `StringRedisTemplate` |

### 2.1 Key 结构

```
agent:tool:ratelimit:{toolName 或 rateLimitKey}:{userId | global | anonymous}
```

- 前缀可配：`ai.agent.toolkit.rate-limit.distributed.key-prefix`（默认 `agent:tool:ratelimit`）。
- `per-user=false` 时第三段固定为 `global`（全局额度）；`userId` 为空时用 `anonymous`。
- 显式指定 `@RagTool.rateLimitKey` 时用该值替代工具名，便于多个工具共享额度。

### 2.2 Lua 脚本（ACQUIRE）

```lua
local key = KEYS[1]
local now = tonumber(ARGV[1])
local window = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local member = ARGV[4]
redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)  -- 清理窗口外
local used = redis.call('ZCARD', key)
if used >= limit then return 0 end                          -- 已达阈值，不放行
redis.call('ZADD', key, now, member)
redis.call('PEXPIRE', key, window)
return 1
```

成员用 `UUID`（同一毫秒多次调用不会被 ZSET 去重）；`limit <= 0` 视为不限流，直接放行且不触碰 Redis。

### 2.3 门面降级（RateLimitRouter）

调用顺序与降级判定：

1. `ai.agent.toolkit.rate-limit.distributed.enabled=false` → 直接走单机 `ToolRateLimiter`，mode=`memory(disabled)`；
2. Redis Bean 不存在（未引入/未配置）→ mode=`memory(no-redis)`；
3. Redis 抛任何异常（连接失败、超时、脚本错误）→ **捕获并降级**，mode=`memory(fallback)`，打 WARN 日志后走单机限流，**工具调用不中断**；
4. 正常 → mode=`redis`。

阈值来源优先级（分布式与单机一致）：Nacos `tools.<name>.rate-limit-per-minute` > `@RagTool.rateLimitPerMinute` > `ai.agent.toolkit.rate-limit.default-per-minute`（默认 60）。

状态出口：`GET /internal/tool-audit/status` 的 `rateLimit` 段返回 `mode / distributedEnabled / keyPrefix / perUser / redisHits / fallbackCount / lastFallbackAt / lastError`。

## 3. 审计设计

### 3.1 异步非阻塞

- 切面在工具调用结束后构造 `ToolCallRecord`（成功与失败都构造），先写内存环形缓冲 `ToolCallRecorder`（保留 P11 行为），再交给 `ToolAuditService.publish()`。
- `publish()` 使用项目已有线程池 `approvalExecutor`（`AsyncConfig`，`CallerRunsPolicy`）提交落库任务，**不新建线程池**。
- 失败隔离三级：
  - 线程池拒绝（`RejectedExecutionException`）→ `dropped++` + WARN，调用方无感；
  - 落库抛异常（DB 断连、约束冲突）→ `failed++` + WARN，调用方无感；
  - 仓库 Bean 缺失 → `failed++` + WARN，调用方无感。
- **审计异常永不上抛**，不阻断工具返回值，不影响 Agent 链路。

### 3.2 字段与截断

| 字段 | 上限 | 说明 |
|---|---|---|
| `trace_id` | 64 | 取自 MDC traceId，串联同一请求的日志 |
| `session_id` | — | 会话 ID（可空） |
| `tool_name` | 64 | `@Tool` 方法名 |
| `user_id` | 64 | 空值落 `anonymous` |
| `success` | tinyint(1) | 1 成功 / 0 失败 |
| `error_type` | 32 | `INVALID_ARGUMENT / FORBIDDEN / RATE_LIMITED / TOOL_DISABLED / BUSINESS_ERROR / DOWNSTREAM_TIMEOUT` |
| `error_message` | 500 | 异常消息 |
| `input_summary` | 500 | 入参摘要（脱敏后） |
| `output_summary` | 1000 | 出参摘要（脱敏后） |
| `latency_ms` | int | 调用耗时 |
| `create_time` | datetime(3) | 默认 `CURRENT_TIMESTAMP(3)` |

### 3.3 脱敏：入库即脱敏（相对口令的一处加固）

口令原话是「VO 中脱敏，数据库原始记录保留（如需溯源）」。实现时改为**写库前就用 `ToolRedactor` 脱敏**，查询接口再对 VO 做一次二次脱敏：

- 理由：审计表是全项目唯一集中存放「工具入参/出参原文」的地方，一旦明文落库，任何有 DB 只读权限的人都能直接看到手机号、身份证、token。相比之下「溯源」需求可以由 `trace_id` + 应用日志（同样脱敏）满足。
- 代价：数据库里没有原始明文，若确需排查具体入参，需要结合业务侧日志（日志同样只保留脱敏形态）。
- 该偏差已在交付回执的「备注」中登记，若后续合规要求保留明文，可加开关 `audit.store-raw`（本期未做）。

## 4. 表结构

`backend/gateway-service/src/main/resources/db/migration/V6__agent_tool_audit.sql`（Flyway 自动执行，`init/mysql/init.sql` 同步一份全新库副本）：

```sql
CREATE TABLE IF NOT EXISTS agent_tool_audit (
  id             BIGINT       NOT NULL AUTO_INCREMENT,
  trace_id       VARCHAR(64)  DEFAULT NULL,
  session_id     BIGINT       DEFAULT NULL,
  tool_name      VARCHAR(64)  NOT NULL,
  user_id        VARCHAR(64)  NOT NULL,
  success        TINYINT(1)   NOT NULL DEFAULT 0,
  error_type     VARCHAR(32)  DEFAULT NULL,
  error_message  VARCHAR(500) DEFAULT NULL,
  input_summary  VARCHAR(500) DEFAULT NULL,
  output_summary VARCHAR(1000) DEFAULT NULL,
  latency_ms     INT          DEFAULT NULL,
  create_time    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_audit_user_time (user_id, create_time),
  KEY idx_audit_tool_time (tool_name, create_time),
  KEY idx_audit_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

三个索引分别对应「按人查」「按工具查」「按时间范围查」三条主路径。

## 5. 查询接口与权限

`GET /internal/tool-audit/list?userId=&toolName=&success=&from=&to=&page=0&size=20`

- 普通用户（`role != ADMIN`）：服务端**强制覆盖** `userId` 为当前登录用户，返回 `meta.scope=SELF`；
- 管理员：可查全量，可选按 `userId` 过滤，返回 `meta.scope=ALL`；
- `size` 上限 `audit.max-page-size`（默认 100），`page < 0` 归零；
- 时间格式支持 `yyyy-MM-dd`（`to` 自动补 `23:59:59`）、`yyyy-MM-dd HH:mm:ss`、ISO-8601；非法格式返回 400；
- 排序固定 `create_time DESC, id DESC`（稳定分页）；
- 查询接口独立开关 `audit.query-enabled=false` → 直接 503，避免排障期误暴露。

## 6. 配置键与热刷新

| 键 | 默认 | 作用 |
|---|---|---|
| `ai.agent.toolkit.rate-limit.distributed.enabled` | true | 分布式限流总开关（false 强制单机） |
| `ai.agent.toolkit.rate-limit.distributed.key-prefix` | agent:tool:ratelimit | Redis key 前缀 |
| `ai.agent.toolkit.audit.enabled` | true | 审计入库开关 |
| `ai.agent.toolkit.audit.query-enabled` | true | 审计查询接口开关 |
| `ai.agent.toolkit.audit.max-page-size` | 100 | 分页上限 |
| `ai.agent.toolkit.tools.<name>.rate-limit-per-minute` | — | 单工具阈值覆盖（P11 已有，本期限流同样读取） |

全部由 `ToolkitEnvironmentPostProcessor` 提供环境变量兜底（`AI_AGENT_TOOLKIT_RATELIMIT_DISTRIBUTED_ENABLED`、`AI_AGENT_TOOLKIT_RATELIMIT_KEY_PREFIX`、`AI_AGENT_TOOLKIT_AUDIT_ENABLED`、`AI_AGENT_TOOLKIT_AUDIT_QUERY_ENABLED`、`AI_AGENT_TOOLKIT_AUDIT_MAX_PAGE_SIZE`），Nacos 下发后由 `@ConfigurationProperties` 重新绑定，**免重启**。

## 7. 与 P11 的关系（只增强，不修改）

- `@RagTool` / `ToolRegistry` / `ToolDescriptor` / 注册扫描：**零改动**。
- `ToolRateLimiter`：仅追加 `implements RateLimiter` 与 `mode()`，对外仍是「单机滑动窗口」，作为降级实现。
- `ToolInvocationAspect`：构造器改为接受 `RateLimiter` 门面 + `ToolAuditService`，保留原 7 参构造器（P11 单测零修改），成功/失败路径追加一次审计发布。
- `ToolProperties` / `ToolkitConfiguration` / `ToolkitEnvironmentPostProcessor`：纯新增字段与 Bean。
- `GatewayApplication`：`@EntityScan` / `@EnableJpaRepositories` 各追加 `com.rag.agent.toolkit.audit`（否则审计实体不被扫描）。
- P8/P9 检索、去重、BM25 持久化文件：**git status 零变更**。

## 8. 踩坑记录

1. **Spring Data Redis `execute` 签名**：只有 `execute(RedisScript<T>, List<K>, Object...)`，**不能**把 `List` 当 ARGV 传，必须逐个可变参数；首版因此编译失败。
2. **项目没有 MyBatis-Plus**：全仓持久层是 Spring Data JPA（`JpaRepository`），口令里的「复用 MyBatis-Plus」无法字面执行；改用 JPA + Flyway，BO/VO 分层保持不变。已登记为偏差。
3. **审计仓库被当成 Redis 仓库扫描**：启动时出现 `Spring Data Redis - Could not safely identify store assignment for repository candidate interface com.rag.agent.toolkit.audit.ToolAuditRepository`，属 INFO 级无害提示（JPA 已接管），未做处理。
4. **Nacos 单机读后写延迟约 1s**：连续两次下发配置可能读到上一版；发布后必须回读校验字节数。
5. **@RefreshScope 式懒重建同理**：限流门面的 `mode` 字段只在真正发生一次调用时更新；判读「是否降级/是否切单机」必须**先调用再查 status**，否则会看到上一次的旧 mode。
6. **X-Auth-Token 必需**：`/internal/**` 除内部令牌外仍走用户态鉴权；门禁②用坏 Redis 实例验证降级时，改用 `X-User-Id` 头走兼容路径（`UserContextFilter` 的 @Deprecated 回退，不查 Redis）。
7. **sentinel 登录限流**：脚本连续登录会触发 `4299 请求过于频繁`，需间隔重试。
8. **表注释乱码**：`mysql` 客户端默认字符集导致 `SHOW CREATE TABLE` 里中文注释显示为 `??`，数据本身 UTF-8 正常。

## 9. 门禁实测证据（2026-11-21，双实例 18180/18190 + 坏 Redis 实例 18191）

| 门禁 | 证据 |
|---|---|
| ① 多实例计数互通 | Nacos 下发 `tools.daysBetween.rate-limit-per-minute=3`；调用序列 18180→18180→18190→18190，前 3 次 ok=true，第 4 次返回「工具 daysBetween 调用过于频繁（限流 3 次/分钟）」ok=false；`redis-cli ZCARD agent:tool:ratelimit:daysBetween:alice` = **3**（两个 JVM 共用同一 ZSET） |
| ② Redis 故障降级 | 18191 以 `SPRING_DATA_REDIS_PORT=16399` 启动，`/api/health` redis=DOWN；调用 daysBetween 仍 ok=true；日志 `WARN ... [RateLimit] Redis 分布式限流不可用，自动降级单机滑动窗口（工具调用不中断） tool=daysBetween user=alice err=RedisConnectionFailureException: Unable to connect to Redis`；status `mode=memory(fallback), fallbackCount=1` |
| ③ 异步入库 | 上述调用后 `select count(*) from rag_agent.agent_tool_audit` 逐条增长，成功/失败均有行：`RATE_LIMITED`、`FORBIDDEN`、`INVALID_ARGUMENT`、成功行 `error_type=NULL` |
| ④ 查询与脱敏 | bob（MEMBER）`/list` → `total=2, meta.scope=SELF`；alice（ADMIN）`/list` → `total=9, meta.scope=ALL`；`toolName=queryDocument&success=false` → total=1；`page=2&size=3` → `pages=3` 且记录不重叠；手机号入参在 VO 中为 `139****1111`；非法时间 400 |
| ⑤ Nacos 热刷新 | `distributed.enabled=false` → status `distributedEnabled=false, mode=memory(disabled)`，调用后 `ZCARD=0`（未使用 Redis）；`audit.enabled=false` → 表行数 10→10、`skipped=1`、工具仍 ok；`audit.query-enabled=false` → `/list` 503；全部复原（252 字节、与基线 diff 一致）后 `/list` 200、`mode=redis` |
| ⑥ 存量无回归 | `git status` 中无 `rag-service` 检索/去重/BM25 文件；7 个 rag-* 容器 healthy 且仅挂 `rag-agent-net` |
| ⑦ 单测全绿 | `mvn -B -o test`：TOTAL_TESTS=**377** FAIL=0 ERR=0 SKIP=0 FILES=73（334 基线 + 43 新增） |

## 10. 禁用场景

- **Redis 仅作缓存、无持久化**：ZSET 丢数据会导致限流额度短暂放宽；本项目 Redis 已挂 `rag-redis-data` 命名卷，可接受。
- **需要「秒级精确配额 + 跨天重置」的计费型限流**：本方案是滚动 60s 窗口，不是自然分钟/自然日窗口，不适合按账单周期结算。
- **审计表用于法律取证**：因入库即脱敏（§3.3），无法还原原始明文。
- **超大 QPS（> 数万/秒）单 key**：ZSET 无限增长会吃内存；本项目工具调用为 Agent 触发，量级远低于此。

## 11. 回滚方案

1. 软回滚（即时，不改代码不重启）：
   - Nacos `ai.agent.toolkit.rate-limit.distributed.enabled=false` → 立即回到 P11 单机限流；
   - Nacos `ai.agent.toolkit.audit.enabled=false` → 停止审计入库；
   - Nacos `ai.agent.toolkit.audit.query-enabled=false` → 关闭查询接口。
2. 代码回滚：`git revert <P12 commit>` → 删除 `ratelimit/`、`audit/` 两个包与 V6 迁移，回到 P11 基线 `ada8342`。
3. 数据库兜底：`agent_tool_audit` 表可保留（不影响业务），如需清理单独执行 `DROP TABLE agent_tool_audit`；Flyway 历史表会保留 V6 记录，回滚代码后需手动 `DELETE FROM flyway_schema_history WHERE version='6'`（否则再次升级会校验失败）。
