# P31 SLO 大盘与慢查询运维手册

> 适用版本：P31（commit 以 `git log --oneline -1` 为准）
> 关联：`docs/adr/ADR-23-slo-and-slow-query-isolation.md`、`docs/nacos-container-guide.md` §35、`docs/observability/agent-metrics.md`

## 1. 能力概览

| 能力 | 接口/入口 | 作用 |
|---|---|---|
| SLO 大盘 | `GET /api/slo/overview` | 各租户/空间窗口 P95/P99/错误率/慢占比、达标判定、慢采样与热点汇总、线程池视图 |
| 慢查询检索 | `GET /api/slo/slow-query/list` | 按租户/traceId/引擎检索采样（平台超管可跨租户） |
| 慢查询回放 | `POST /api/slo/slow-query/replay` | 平台超管按采样 ID 复现链路，自动新建会话并累加 `replay_count` |
| 热点清单 | `GET /api/slo/hotkey/list` | 当前窗口内触发过的热点 query/kb |
| 阈值视图 | `GET /api/slo/rules` | 当前生效的 defaults/租户/空间/引擎/模型阈值 |
| 线程池视图 | `GET /api/slo/pool` | normal/slow 池并发度、活跃数、队列、完成/拒绝计数 |
| Prometheus | `/actuator/prometheus` | `rag_slo_*` / `rag_slow_query_total` / `rag_hotkey_trigger_total` |
| Grafana | `http://127.0.0.1:13000` | `rag-agent-dual-engine` 看板（P27/P28），SLO 面板按指标名查询 |
| 告警工单 | `/api/alarm/tickets` | 规则 `SLO_*`，与 P25 工单同一入口 |

## 2. 大盘接口用法

### 2.1 登录与鉴权

```powershell
$login = Invoke-RestMethod -Method Post -Uri "http://localhost:18180/api/auth/login" `
  -ContentType "application/json" `
  -Body (@{ userId = "alice"; password = "rag123456" } | ConvertTo-Json)
$token = $login.data.token
$headers = @{ "X-Auth-Token" = $token; "X-Device-Fingerprint" = "slo-console" }
```

### 2.2 总览

```powershell
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/overview" -Headers $headers | ConvertTo-Json -Depth 8
```

返回结构：

| 字段 | 说明 |
|---|---|
| `scope` | `ALL`（平台超管）或具体租户 |
| `dimensions[]` | `dimType`(tenant/kb)、`dimId`、`samples`、`errors`、`p95Ms`、`p99Ms`、`avgMs`、`errorRate`、`slowRatio`、`p95TargetMs`、`errorRateTarget`、`breached` |
| `samples/errors/slowSamples/slowRatio` | 汇总值 |
| `slowQuery` | 采样表 `total/lastHour/avgDurationMs` |
| `hotkeys[]` | `keyType/key/tenantId/count/hotAt` |
| `sampler` | `accepted/dropped/failed` |
| `pools` | normal/slow 池实时指标 |
| `rules` | 当前阈值 |

### 2.3 按租户查看（平台超管）

```powershell
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/overview?tenantId=tenant-b" -Headers $headers
```

租户管理员传其他租户会被 `1009` 拒绝（HTTP 403）。

## 3. 指标字典

### 3.1 `rag_slo_breach_total{dim_type,dim_id,reason}`

| reason | 触发点 |
|---|---|
| `P95` | 窗口 P95 > 维度阈值 |
| `ERROR_RATE` | 窗口错误率 > 维度阈值 |
| `SLOW_RATIO` | 慢请求占比 > `slow-ratio-threshold` |
| `QPS` | 租户 1 秒窗口请求数 > `qps` |
| `PRIORITY` | 普通用户池饱和被 1012 拒绝 |
| `HOTKEY` | 热点无缓存被 1014 拒绝 |
| `HOTKEY_BYPASS` | 热点命中旁路缓存直接返回 |
| `TIMEOUT` | 池内等待超时 1015 |

### 3.2 `rag_slo_request_duration_seconds`

标签：`tenant_id`、`kb_id`、`engine_mode`、`model_id`、`priority`(0/1/2)、`slow_flag`、`hotkey_flag`、`outcome`(success/error)。

### 3.3 其它

- `rag_slow_query_total{tenant_id,kb_id,engine_mode}`：响应耗时达到慢阈值（进入慢登记/采样）计数；
- `rag_hotkey_trigger_total{key_type,tenant_id}`：热点触发次数；
- `rag_slo_pool_active{pool}` / `rag_slo_pool_queue{pool}`：线程池活跃/排队。

## 4. 告警与工单

Prometheus 规则文件：`deploy/observability/prometheus/rag-slo-alerts.yml`，加载方式：

```powershell
Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:19090/-/reload"
```

| 规则组 | 规则名 | 工单 `rule` |
|---|---|---|
| rag-slo | `SloP95Breach` | `SLO_P95_BREACH` |
| rag-slo | `SloErrorRateHigh` | `SLO_ERROR_RATE` |
| rag-slo | `SloSlowRatioHigh` | `SLO_SLOW_RATIO` |
| rag-slo | `SloHotkeyStorm` | `SLO_HOTKEY_STORM` |
| rag-slo | `SloPoolSaturation` | `SLO_POOL_SATURATION` |

网关内评估器 `SloAlertEvaluator` 同样每 15s 评估，规则名前缀 `SLO_`，`RootCauseType=UNKNOWN`（不新增枚举，遵循硬约束），工单详情带 `traceId` 与 `dashboard-url`。

查看工单：

```powershell
Invoke-RestMethod -Uri "http://localhost:18180/api/alarm/tickets?limit=20" -Headers $headers | ConvertTo-Json -Depth 6
```

## 5. 慢查询检索与回放

### 5.1 检索

```powershell
# 按 traceId
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/slow-query/list?traceId=trace-xxx" -Headers $headers
# 按引擎
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/slow-query/list?engineMode=spring-ai-alibaba&limit=50" -Headers $headers
```

`query_text` 已脱敏（手机/身份证/邮箱/银行卡/自定义正则），原始明文只存在数据库。

### 5.2 回放

```powershell
Invoke-RestMethod -Method Post -Uri "http://localhost:18180/api/slo/slow-query/replay" `
  -Headers $headers -ContentType "application/json" -Body (@{ id = 12 } | ConvertTo-Json)
```

- 仅 `PLATFORM_ADMIN`，其他角色 `1009`；
- 问题包含「删除/删掉/移除」→ `1016`（HTTP 403），避免副作用；
- 回放会新建会话并产生真实模型调用，结果中带 `newSessionId/traceId/latencyMs/replayCostMs`；
- 成功后采样表 `replay_count + 1`。

## 6. 热点清单

```powershell
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/hotkey/list" -Headers $headers | ConvertTo-Json -Depth 6
```

字段 `count` 为窗口内命中次数，`hotAt` 为最近触发时间。热点处置：

1. 确认是否为真实业务热点（如统一入口的固定问题）；
2. 可通过 `rag.slo.hotkey.threshold` 调高阈值、或 `bypass-enabled=false` 改为「只记录不拦截」；
3. 旁路缓存命中会返回最近一次成功回复（`steps=[BYPASS]`，响应头 `X-Slo-Pool=bypass`）。

## 7. 线程池视图与取证

```powershell
Invoke-RestMethod -Uri "http://localhost:18180/api/slo/pool" -Headers $headers | ConvertTo-Json -Depth 6
```

单次请求的取证响应头：

| 响应头 | 含义 |
|---|---|
| `X-Slo-Pool` | `normal` / `slow` / `direct` / `bypass` |
| `X-Slo-Priority` | 0/1/2 |
| `X-Slo-Thread` | 实际执行线程名（`slo-normal-1` / `slo-slow-1`） |
| `X-Slo-Breach` | 逗号分隔的违规原因 |
| `X-Slo-Engine` | 本次引擎（来自 `ENGINE` step） |

## 8. 运维 Runbook

### 8.1 调阈值（热生效）

```powershell
# 注意：覆盖式写入，务必带上 dataId/group 与完整 content
$content = @"
rag:
  slo:
    enabled: true
    defaults:
      p95-ms: 2500
    tenants:
      tenant-b:
        p95-ms: 1500
        qps: 50
"@
Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:18848/nacos/v1/cs/configs" `
  -Body @{ dataId = "rag-gateway.yaml"; group = "DEFAULT_GROUP"; content = $content; type = "yaml" }
```

生效判据：`GET /api/slo/rules` 立即返回新阈值，进程 pid 不变。

### 8.2 关闭 SLO（软回滚）

```powershell
# 只改一个键：rag.slo.enabled=false
```

关闭后：Filter 直接放行、`ChatService` 直连、无慢采样、无热点拦截，行为回到 P30 基线。

### 8.3 局部关闭

| 键 | 效果 |
|---|---|
| `rag.slo.hotkey.enabled=false` | 停止热点检测与旁路 |
| `rag.slo.slow-sample.enabled=false` | 停止采样落库 |
| `rag.slo.priority.enabled=false` | 所有请求按优先级 2 处理 |
| `rag.slo.pool.enabled=false` | 执行器直连（不隔离） |
| `rag.slo.alert-enabled=false` | 不再生成 `SLO_*` 工单 |

### 8.4 压力验证（本机）

```powershell
# 正常池并发压测（示例：20 并发 x 5 轮）
1..5 | ForEach-Object -Parallel {
  Invoke-RestMethod -Method Post -Uri "http://localhost:18180/api/chat" `
    -Headers $using:headers -ContentType "application/json" `
    -Body (@{ sessionId = $using:sid; message = "SLO 压测 $_" } | ConvertTo-Json)
} -ThrottleLimit 20
```

观察 `/api/slo/pool` 的 `active/queue` 与 `rag_slo_pool_*`。

## 9. 门禁实测证据（P31）

（实测后由交付回执补充：门禁①–⑦逐条命令与结果）

## 10. 已知限制

- 首次慢请求无法预知，仍走正常池；第二次同问题才进慢池；
- 热点计数为 Caffeine 写后过期近似窗口，与 Prometheus 存在秒级差异；
- 回放会消耗真实模型 token，仅平台超管可用；
- 采样表不自动清理，建议按 `create_time` 归档；
- `@Scheduled` 评估间隔调整需重启，阈值/开关本身热生效。
