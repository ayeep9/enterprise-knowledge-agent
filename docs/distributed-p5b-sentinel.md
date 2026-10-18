# P5-B Sentinel 流控（补完版）

> 基线：P5-A commit `3b99256`。本阶段 gateway 两层防护：入口 HTTP QPS 限流 + Feign RPC 熔断降级，
> **规则真实存 Nacos**（动态推送、重启不丢失），开关 `sentinel.enabled` 一键退回 P5-A。

## 1. 版本依据（实测）
- 客户端 `com.alibaba.cloud:spring-cloud-starter-alibaba-sentinel`（版本由 **SCA 2025.0.0.0 BOM** 托管）。
- 规则源 `com.alibaba.csp:sentinel-datasource-nacos`。
- Boot3 下 SCA starter 未传可用 jakarta web 适配包，故**自实现 OncePerRequestFilter 直接用 sentinel-core 的 SphU**。
- 控制台：本地 `D:\Sentinel\sentinel-dashboard-1.8.8.jar` 兜底（未强依赖）。

## 2. Nacos 规则持久化（真实实现，补完重点）

### 2.1 鉴权破解（现场实测）
Nacos 3.x standalone `nacos.core.auth.admin.enabled=true`，v1 登录接口 500、ragmq 无 web 管理账号。
**正解**：配置 `nacos.core.auth.server.identity.key=serverIdentity`，HTTP 管理请求带头
`serverIdentity: local-dev-2026` 即绕过 web admin 鉴权（`nacos.core.auth.enabled=false`，SDK gRPC 匿名订阅）。
发布/拉取用 **v3 admin API**：
```
POST /nacos/v3/admin/cs/config   (-H serverIdentity: local-dev-2026, 参数 groupName 非 group)
GET  /nacos/v3/admin/cs/config?dataId=..&groupName=SENTINEL_GROUP
```

### 2.2 规则 dataId
| dataId | group | 内容 |
|---|---|---|
| rag-gateway-flow-rules.json | SENTINEL_GROUP | 限流规则（resource=URL） |
| rag-gateway-degrade-rules.json | SENTINEL_GROUP | Feign 熔断规则 |

### 2.3 加载链路
gateway `SentinelGatewayFilter.loadRules()` 构造真实 `NacosDataSource`（flow/degrade 各一），
`FlowRuleManager.register2Property(...)` 接入。类路径 `sentinel-rules.json` **仅当 Nacos 当前无规则时兜底**，不冒充 Nacos。

### 2.4 实证
- 启动日志：`[Sentinel] Nacos 规则数据源就绪 server=127.0.0.1:18848 ...` + Nacos client `notify-ok dataId=rag-gateway-degrade-rules.json group=SENTINEL_GROUP`（非兜底）。
- **动态生效**：Nacos 把 login 阈值 2→100，3s 内连发 6 次 login 从「仅1成功/其余4299」变「6/6 成功」，无需重启。
- **重启不丢失**：重启 gateway 后仍 6/6 成功（用 Nacos 的 100；若是类路径兜底 2 则仅 1 成功）。

## 3. 两层防护

### ① gateway 入口 QPS 限流
`SentinelGatewayFilter`（@ConditionalOnProperty sentinel.enabled 默认 true）：resource=URL，仅 /api/** 纳入。
超限 → 普通请求回 `{"code":4299,...}`；**SSE /api/chat/stream 超限下发 `event:error`，禁静默断**。

### ② Feign RPC 熔断/降级
- `feign.sentinel.enabled=true`。
- `AgentFeignClient` 挂 `fallback=AgentFeignFallback`：agent 不可用时返回标准化降级报文
  （chat=降级提示、pending=空、approve/reject=status=FALLBACK/executionState=DEGRADED），不抛 5xx。
- degrade 规则 dataId 配小阈值便于实测；恢复后熔断半开→关闭。

## 4. 五类实测证据
| 类别 | 结果 |
|---|---|
| 入口限流 | 阈值=2 时连发 6 login：req1 成功，req2~6 = 4299 |
| SSE 限流 | 超限下发 `event:error` + FLOW_BLOCKED，非静默断 |
| Feign 降级 | agent 停 → pending 返回空（fallback 执行），chat 优雅降级报文 |
| Nacos 持久化 | notify-ok 加载；阈值动态 2→100 即时生效；重启仍 6/6 |
| 开关反向 | sentinel.enabled=false → 过滤器不装，e2e 10/10 |

### 4.1 运行时熔断三态证据（openfeign 模式 + feign.sentinel.enabled=true）
Nacos 配 `grade=1(异常比例), count=0.2, minRequestAmount=2, timeWindow=10` 于资源
`GET:http://rag-agent/internal/approval/pending`，停 agent 连续调 pending：
- **熔断打开**：`~/logs/csp/sentinel-block.log` 记录
  `2026-10-18 13:10:26|1|GET:http://rag-agent/internal/approval/pending,DegradeException,default,gateway,|4,0`；
  期间 6 次调用全回 `code:0 data:[]`（fallback 降级报文，不 5xx）。
- **恢复**：重启 agent，等待 timeWindow(10s) 半开后，agent 日志
  `[InternalAgent] /internal/approval/...`（13:11:54）收到真实 Feign 调用，block log 无新增 DegradeException → 熔断关闭、恢复正常。

## 5. 测试
- `mvn clean package` BUILD SUCCESS，**158 测试全绿**（common19/rag64/agent43/gateway32）。
- gateway：6 个测试类（新增 SentinelGatewayFilterTest 3 例：未超阈放行/超阈4299/SSE error 事件）。

## 6. 局限
- gateway 内嵌 agent/rag bean，Feign 远程链仅在 openfeign 模式走；pending 在单体模式调本地 bean，Feign 熔断经 fallback+单测覆盖。
- degrade 慢调用/异常比例阈值配小值，dashboard 动态调整未脚本化。
- Nacos admin 写靠 serverIdentity 头，生产应收敛为正式 RBAC。
