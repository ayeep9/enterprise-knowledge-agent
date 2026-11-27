# ADR-23：全链路 SLO 阈值管控、慢查询隔离、热点缓存熔断与请求优先级

- 状态：已采纳（2026-11-26，P31）
- 关联：ADR-19（双编排引擎）、ADR-20（模型池路由）、ADR-22（多租户隔离）、P25（告警工单）、P27（Agent 指标）、P30（租户/脱敏）
- 分支：`feature/springai-alibaba-agent-main`，基线 `fdfcc50`（P30 收尾；口令记为 `29c109b`，两者仅文档差异）

## 1. 背景

P31 之前，网关的同步问答链路是「一个请求一个 Tomcat 线程，直接调 `ChatService`」：

- 没有租户/空间/模型/引擎维度的耗时与错误率目标，P95/P99 超标只能靠人工看日志；
- 慢的检索或 Agent 推理会一直占用 Tomcat 工作线程，热点问题（同一个 query 被反复提交）会把检索池打满；
- 平台运维、租户管理员、普通用户共享同一队列，压力下无法保证运维排查通道；
- 超时请求没有采样，事后无法复现；P27 指标只有引擎/模型/租户标签，没有 `priority`、`slow_flag`、`hotkey_flag`。

P31 的目标是：**把 SLO 判定、慢查询隔离、热点熔断、优先级调度做成网关层前置能力，主链路失败不阻塞正常问答，开关关闭后完全回到 P30 基线**。

## 2. 决策

| 决策点 | 选择 | 理由 |
|---|---|---|
| 落点 | 网关层（Spring MVC Filter + 执行器），不改 Agent/RAG 内部 | 口令硬约束「全部作为网关层前置能力」；三服务独立部署时网关是唯一入口 |
| SLO 判定 | 滑动窗口（默认 60s）实时算 P95/P99/错误率/慢占比，阈值按维度合并 | 不引入 Prometheus 反查，避免指标系统故障影响判定；Prometheus 只做长期存储与告警展示 |
| 阈值维度 | `engine < tenant < kb < model` 逐级覆盖，未配置字段沿用上一级 | 与 P28 模型路由、P30 租户模型一致；越具体优先级越高 |
| 线程隔离 | 两个独立 `PriorityThreadPoolExecutor`（normal / slow），core=max 动态热扩 | 慢池堆积不影响正常池；用线程名前缀 `slo-normal-*` / `slo-slow-*` 直接取证 |
| 慢池判定 | `SlowQueryRegistry`（Caffeine，10min）记录「曾经慢过」的 `tenant+query`，同问题第二次起走慢池 | 超时发生前无法预知，只能基于历史；首次慢请求在响应后标记，第二次生效 |
| 热点检测 | 本地 Caffeine 计数 + 可选 Redis `INCR` 共享计数，阈值默认 20 次/60s | 单机也要能用；多实例时 Redis 汇总，Redis 异常自动降级本地 |
| 热点降级 | 优先返回上次成功回复（旁路缓存，TTL 60s），无缓存且 `bypass-enabled=true` 时 1014 拒绝 | 口令要求「可配置旁路返回缓存兜底结果」；缓存 key 含 `tenant+user`，防跨租户/跨用户串答案 |
| 优先级 | `PLATFORM_ADMIN=0`、`TENANT_ADMIN=1`、`MEMBER=2`；池饱和时 `priority<=1` 直通执行，`priority=2` 返回 1012 | 保证运维/管理员在压力下仍能排查；普通用户快速失败而不是无限排队 |
| 超时 | 池内 `future.get(timeoutMs)`，超时取消任务并返回 1015（HTTP 504） | 避免请求永久挂起；取消后线程中断，慢任务自行退出 |
| 慢查询采样 | 响应后按 `duration >= threshold` 异步落库（单线程有界队列，满则丢弃） | 采样绝不能阻塞业务线程；栈快照用于复现「卡在哪」 |
| 回放 | 仅平台超管；高危（删除/删掉/移除）直接 1016；在采样租户上下文内新建会话重放 | 防止回放产生删除副作用；跨租户回放必须显式切换租户 |
| 指标 | 复用 Micrometer，新增 `rag_slo_breach_total` / `rag_slow_query_total` / `rag_hotkey_trigger_total`，请求 Timer 带 7 个标签 | 与 P27/P28/P30 指标体系统一，Prometheus 无需新 exporter |
| 告警 | `@Scheduled` 评估窗口，复用 `AlarmTicketService.createOrMerge`，规则名 `SLO_*` | 不新增 `RootCauseType`（硬约束），规则名前缀区分；冷却去重 |
| 开关 | `rag.slo.enabled` 总闸；`hotkey.enabled`、`slow-sample.enabled`、`priority.enabled`、`pool.enabled` 局部闸 | 软回滚一条配置；局部关闭可灰度 |
| 上下文 | 池线程恢复 `TenantContext.State`（含 P30 灰度开关）+ `UserContext` + MDC，finally 清理 | 线程复用不能串租户；脱敏开关必须跟随原请求，不能强制打开 |

## 3. 组件与链路

### 3.1 组件清单

| 组件 | 路径 | 职责 |
|---|---|---|
| `SloProperties` | `backend/gateway-service/src/main/java/com/rag/gateway/slo/SloProperties.java` | `rag.slo.*` 绑定，多维度阈值/池/热点/采样/优先级 |
| `SloRuleEvaluator` | 同包 | 按 `engine < tenant < kb < model` 合并出 `EffectiveRule` |
| `SloWindowStats` | 同包 | 滑动窗口 P95/P99/错误率/慢占比；1 秒固定窗口 QPS |
| `SloMetrics` | 同包 | 指标注册（无 `MeterRegistry` 时退化为内存计数） |
| `PriorityThreadPoolExecutor` | 同包 | 优先级队列 + 动态并发/队列上限 + 拒绝计数 |
| `SloThreadPoolManager` | 同包 | 建 normal/slow 两池、发布池 Gauge、热刷新 |
| `SloPriorityService` | 同包 | 角色→优先级，Caffeine 5min 缓存；平台超管校验 |
| `HotKeyDetector` | 同包 | 热点计数、热点清单、本地+Redis 双计数 |
| `SloHotkeyBypassCache` | 同包 | 热点旁路缓存（`tenant+user+query`） |
| `SlowQueryRegistry` | 同包 | 慢问题登记（同 query 下次走慢池） |
| `SlowQuerySampler` | 同包 | 异步采样落库 + 栈快照 + 统计 |
| `SloRequestContext` | 同包 | 单请求上下文（租户/空间/优先级/池/breach/engine/model） |
| `SloExecutionService` | 同包 | 热点判定→选池→排队/超时→执行→慢登记/缓存回填 |
| `SloGatewayFilter` | 同包 | `/api/**` 前置：建上下文、QPS 预检、统一记账、响应头 |
| `SloAdminService` / `SloController` | 同包 | 大盘、慢查询检索、回放、热点、阈值、线程池视图 |
| `SloAlertEvaluator` | 同包 | 定时评估 → P25 工单 |
| `SloConfigRefresher` | 同包 | Nacos `rag.slo*` 变更后重新绑定 + 池热刷新 |
| `SlowQuerySampleEntity` / `SlowQuerySampleRepository` | `backend/common-core` | 采样表实体/仓储（`@TenantId`） |
| `V18__slo_slow_query_sample.sql` | `backend/gateway-service/src/main/resources/db/migration` | 建表与索引 |

### 3.2 同步问答时序（`POST /api/chat`）

```text
Client
  │
  ▼
SloGatewayFilter (@Order(HIGHEST_PRECEDENCE+20))
  ├─ 建 SloRequestContext（租户/用户/traceId/kbId/优先级）
  ├─ QPS 预检：超限 → 429 + code=1013，直接返回（不打业务线程）
  └─ chain.doFilter
        │
        ▼
ChatController.chat → SloExecutionService.chat
  ├─ rag.slo.enabled=false → ChatService.chat（直连）
  ├─ HotKeyDetector.hit
  │    ├─ 热点 + 旁路缓存命中 → BYPASS 响应（steps=[BYPASS]）
  │    └─ 热点 + 无缓存 + bypassEnabled → BizException(1014) → 429
  ├─ SlowQueryRegistry.isSlow → normal / slow 池
  ├─ poolManager.submit(pool, priority, task)
  │    ├─ RejectedExecution + priority<=1 → 直通执行
  │    ├─ RejectedExecution + priority=2 → 1012（429）
  │    └─ future.get(timeoutMs) → 超时 1015（504）
  └─ 执行后：慢登记、指标、热点缓存回填、ENGINE step → engine/model
        │
        ▼
SloGatewayFilter finally
  ├─ 窗口记账（tenant + 可选 kb 维度）
  ├─ Micrometer（7 标签）
  ├─ duration>=采样阈值 → SlowQuerySampler 异步落库
  └─ 响应头 X-Slo-Pool / X-Slo-Priority / X-Slo-Breach / X-Slo-Engine / X-Slo-Thread
```

### 3.3 为什么不在 Controller 里做全部逻辑

- `Filter` 能覆盖 `/api/chat` 之外的 `/api/**`（知识库、会话、导出），统一记账与 QPS 预检；
- `SloExecutionService` 只处理需要线程池隔离的同步问答，SSE 链路保持原样（P30 `StreamingMaskSupport` 不动），避免破坏逐 token 输出；
- QPS 超限在 Filter 内直接写响应：Servlet Filter 抛出的异常不经过 `@RestControllerAdvice`，必须手写 JSON。

## 4. 多维度阈值合并

```text
defaults(p95=3000, p99=6000, errorRate=0.2, qps=200, slow=800)
  → engines[engine] 覆盖
  → tenants[tenant] 覆盖
  → kbs[kbId] 覆盖
  → models[modelId] 覆盖
```

- 每级只覆盖「配置了的字段」，未配置字段沿用上一级；
- `source` 记录生效来源（如 `defaults>tenants>kbs`），大盘可直接展示；
- 模型维度依赖 P28 在 `ENGINE` step 里回填的 `model`（`ModelRouteInterceptor.MDC_MODEL_ID`），网关在首次请求后即知道本次模型，用于下一次阈值判定与指标标签。

## 5. 快慢池与优先级

- 两池均为 `ThreadPoolExecutor(core=max=c)` + `PriorityBlockingQueue`，任务用 `(priority, seq)` 排序，同优先级 FIFO；
- `maxQueue` 是软上限：入队前检查 `queue.size() >= maxQueue`，满则抛 `RejectedExecutionException`，由执行器决定「高优先级直通 / 低优先级拒绝」；
- `setConcurrency` 处理了 `core <= max` 约束：扩容先抬 max 再抬 core，缩容先降 core 再降 max（否则 `IllegalArgumentException`）；
- 池指标：`rag.slo.pool.active{pool}`、`rag.slo.pool.queue{pool}`（Gauge 强引用 `AtomicLong`，防止被 GC 后导出 NaN）。

## 6. 热点检测与旁路

- key 归一化：`trim + 压缩连续空白 + 限长 200`，避免「多打一个空格」绕过；
- 本地 `Caffeine` `expireAfterWrite=windowSeconds`，每次命中 `AtomicLong.incrementAndGet()`；
- Redis 开启时 `INCR rag:slo:hotkey:{type}:{tenant}:{md5(normalized)}` + `EXPIRE 2*window`，取 `max(local, redis)`；Redis 异常仅 debug 日志，不影响主流程；
- 热点标记进 `hotCache`（TTL 300s），大盘 `/api/slo/hotkey/list` 按租户过滤；
- 旁路缓存 key 必须含 `tenant+user`：否则 A 用户的答案会被 B 用户命中，等同越权。

## 7. 慢查询采样与回放

- 采样在 Filter `finally` 中触发：`duration >= slow-sample.threshold-ms`；
- 单线程 + `ArrayBlockingQueue(200)` + `AbortPolicy`：满则 `dropped++`，绝不阻塞；
- 落库字段：`tenant_id/trace_id/user_id/kb_id/engine_mode/model_id/priority/query_text/duration_ms/status_code/error_type/pool/slow_flag/hotkey_flag/stack_snapshot/replay_count/create_time`；
- 栈快照：`new Throwable()` 截前 30 帧、总长受 `max-stack-chars` 限制；
- 回放：仅 `PLATFORM_ADMIN`；`HIGH_RISK=(删除|删掉|移除)` 直接 1016；其余在 `TenantContext.runAs(sample.tenantId)` 内 `createSession + chat`，成功后 `replay_count+1`；
- 检索接口用 `JdbcTemplate` 显式拼 `tenant_id`（平台超管可跨租户），`query_text` 经 `SensitiveMasker.maskIfEnabled` 脱敏。

## 8. 指标与告警

### 8.1 指标

| 指标 | 类型 | 标签 |
|---|---|---|
| `rag_slo_breach_total` | Counter | `dim_type`(tenant/kb)、`dim_id`、`reason`(P95/ERROR_RATE/SLOW_RATIO/QPS/PRIORITY/HOTKEY/TIMEOUT) |
| `rag_slo_request_duration_seconds` | Timer | `tenant_id`、`kb_id`、`engine_mode`、`model_id`、`priority`、`slow_flag`、`hotkey_flag`、`outcome` |
| `rag_slow_query_total` | Counter | `tenant_id`、`kb_id`、`engine_mode` |
| `rag_hotkey_trigger_total` | Counter | `key_type`、`tenant_id` |
| `rag_slo_pool_active` / `rag_slo_pool_queue` | Gauge | `pool`(normal/slow) |

### 8.2 告警规则（`deploy/observability/prometheus/rag-slo-alerts.yml`）

| 规则 | 条件 | 工单规则名 |
|---|---|---|
| `SloP95Breach` | 5 分钟 P95 > 3s 且请求量足够 | `SLO_P95_BREACH` |
| `SloErrorRateHigh` | 5 分钟 5xx/业务错误率 > 20% | `SLO_ERROR_RATE` |
| `SloSlowRatioHigh` | 慢请求占比 > 30% | `SLO_SLOW_RATIO` |
| `SloHotkeyStorm` | 热点触发速率持续 > 1/s | `SLO_HOTKEY_STORM` |
| `SloPoolSaturation` | 池队列 >= 80% 上限 | `SLO_POOL_SATURATION` |

网关内 `SloAlertEvaluator` 每 15s 评估一次，按 `alert-cooldown-seconds` 冷却后调用 P25 `createOrMerge`；告警详情带 `traceId` 与大盘地址，便于跳转。

## 9. 配置与热刷新

- 全部键位见 `docs/nacos-container-guide.md` §35；
- `SloConfigRefresher` 监听 `EnvironmentChangeEvent`，命中 `rag.slo` 前缀时 `Binder.bind` 回 `SloProperties` 并 `poolManager.refresh()`；
- 阈值、开关、热点窗口、采样阈值实时生效；线程池并发度/队列上限热调整；`@Scheduled` 的评估间隔需重启（Spring 限制），但评估开关 `alert-enabled` 实时生效。

## 10. 兼容与回归

- 默认全开，但**不改变** `ChatService` / `AgentFacade` / `MainAgent` 的编排语义：仅在其外层加执行器；
- SSE 链路完全未改（`ChatController.streamLocal/streamRemote`）；
- 多租户：Filter 在 `UserContextFilter` 之后执行，租户上下文已就绪；池线程显式恢复 `TenantContext.State`；
- 脱敏：慢查询检索与回放回复均走 `SensitiveMasker`；
- 模型路由 / 难例挖掘 / A-B 染色：指标标签与 `ENGINE` step 透传，逻辑未改；
- 关闭 `rag.slo.enabled` 时 Filter 直接放行、执行器直连 `ChatService`，行为等价 P30。

## 11. 验证记录

> 门禁①–⑦实测证据见 `docs/slo-operations.md` 第 9 节与本文件 §11.1（提交前由 P31 实测填写）。

### 11.1 门禁证据（实测）

| 门禁 | 结论 | 实测证据（2026-11-27，网关 pid 17120，18180） |
|---|---|---|
| ① 多维阈值 + 热刷新 | ✅ | Nacos 发布 `rag.slo` 后 `GET /api/slo/rules` 同时读回 `tenants.tenant-default.p95Ms=3000/qps=1000`、`kbs.kb-alice.p95Ms=500`、`models.sa-main.p99Ms=9000`、`engines.self-built.qps=5`；`slowThresholdMs` 800→1 立即生效；pid 17120 全程不变。撤回 `rag.slo` 后 `rules.defaults.p95Ms=3000/qps=200`、`tenants={}`、`pool.normalConcurrency=32`（`SloConfigRefresher` 改为新实例绑定后整拷，修复撤回残留） |
| ② 快慢池隔离 | ✅ | 同一 query 首跳 `X-Slo-Pool=normal`、`X-Slo-Thread=slo-normal-1`；第二次 `X-Slo-Pool=slow`、`X-Slo-Thread=slo-slow-1`；Prometheus `rag_slo_pool_active/queue{pool=normal}`、`{pool=slow}` 可观测 |
| ③ 热点熔断 | ✅ | `hotkey.threshold=2`：首跳 normal，第二跳 `pool=bypass`、`steps=BYPASS`、`X-Slo-Breach=HOTKEY_BYPASS`、`code=0`；`rag_hotkey_trigger_total{key_type="query",tenant_id="tenant-default"} 1.0`；`/api/slo/hotkey/list` 返回 key/count/hotAt |
| ④ 优先级调度 | ✅ | QPS=1 时并发请求收 `429/1013`；`pool.normal-concurrency=1 + queue-capacity=1` 热生效后 4 并发（alice prio0 + 3×bob prio2）：2×`200`、2×**`429 code=1012`**（`breach=PRIORITY_REJECTED`）；`rag_slo_breach_total{reason="PRIORITY"} 2.0` |
| ⑤ 慢采样 + 回放 | ✅ | 采样入库 28→36 行；`GET /api/slo/slow-query/list` 返回驼峰字段且 `queryText` 已脱敏（`138****5678`）；平台超管 `POST /api/slo/slow-query/replay` → `200 code=0` 且 `replay_count` +1；bob 回放 → `403/1009`；高危 query「删除文档 3」→ `403/1016` |
| ⑥ 存量兼容 | ✅ | carol（tenant-b）`/api/slo/slow-query/list` total=0、跨租户 chat `403/1009`；`ENGINE.detail.model=sa-main/sa-backup`；`rag_slo_request_duration_seconds_count` 标签含 `tenant_id/engine_mode/model_id/priority/slow_flag/hotkey_flag/outcome`；P30 脱敏、P28 路由、P22/P29 逻辑未改 |
| ⑦ 回归稳定 | ✅ | `mvn -B -o test` BUILD SUCCESS **1186**（common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 188；基线 1138 + 48）；双引擎 E2E `scripts/e2e-agent-engine.ps1 -SkipDemo` 各 **10/10**（pid 不变）；`scripts/e2e-demo.ps1` **9/10**（仅天气用例因 Open-Meteo 外网超时失败，实测 `Invoke-WebRequest https://api.open-meteo.com/...` 12s 超时，非本次改动引入） |

复现命令（PowerShell，详见 `docs/slo-operations.md` §9）：
```powershell
# 1) 多维阈值：Nacos 发布 rag.slo 后读回
$h = @{"X-Auth-Token"=$token; "X-Device-Fingerprint"="p31-gate"}
(Invoke-RestMethod "http://127.0.0.1:18180/api/slo/rules" -Headers $h).data
# 2) 快慢池：同一问题连发两次，观察响应头
#    X-Slo-Pool: normal -> slow；X-Slo-Thread: slo-normal-* -> slo-slow-*
# 3) 热点：rag.slo.hotkey.threshold=2，第二次应得 pool=bypass + steps=BYPASS
# 4) 优先级：rag.slo.pool.normal-concurrency=1 / queue-capacity=1 后 >3 并发
# 5) 采样回放：GET /api/slo/slow-query/list?traceId=.. ; POST /api/slo/slow-query/replay
# 6) 指标：curl http://127.0.0.1:18180/actuator/prometheus | findstr rag_slo rag_hotkey rag_slow_query
```

原始证据：`logs/p31-gate-final.json`、`logs/p31-gate-{b,c,d,e,f}.json`、`logs/p31-full-test-final.log`、`logs/p31-e2e-{springai,selfbuilt,demo}.log`（`logs/` 已 gitignore）。

## 12. 回滚

1. **软回滚**：Nacos `rag.slo.enabled=false` → 网关不拦截、不进池、不采样，业务无感知；
2. **局部关闭**：`rag.slo.hotkey.enabled=false`（热点）、`rag.slo.slow-sample.enabled=false`（采样）、`rag.slo.priority.enabled=false`（优先级退化为 2）、`rag.slo.pool.enabled=false`（执行器直连）；
3. **代码回滚**：`git revert <P31 commit>` → 回到 P30 基线；
4. **数据**：`TRUNCATE rag_slow_query_sample` 不影响业务表。

## 13. 风险与遗留

- 慢池判定基于历史：首次慢请求仍走正常池（否则无法预知），第二次起隔离；
- 池饱和直通执行会让高优先级请求占用 Tomcat 线程，属于「保运维可用」的取舍；
- 热点统计为近似窗口（Caffeine 写后过期），与 Prometheus 的滑动窗口存在秒级差异；
- 回放会产生真实模型调用与 token 消耗，仅平台超管可用；
- `rag_slo_request_duration_seconds` 标签基数受 `kb_id`、`model_id` 影响，需在 Grafana 侧限制租户/空间数量；
- 采样表未做自动清理（与 P26 快照一致），建议按 `create_time` 定期归档。
