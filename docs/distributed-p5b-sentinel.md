# P5-B Sentinel 流控

> 基线：P5-A commit `3b99256`（155 测试）。本阶段给 gateway 加两层防护：入口 HTTP QPS 限流 + Feign RPC 熔断降级，
> 规则可持久化到 Nacos，开关 `sentinel.enabled` 可一键退回 P5-A。

## 1. 版本依据（实测）
- 客户端：`com.alibaba.cloud:spring-cloud-starter-alibaba-sentinel`，版本由 **SCA 2025.0.0.0 BOM**（父 pom dependencyManagement）托管，无需显式版本。
- Servlet 适配：SCA starter 在 Boot3 下未传递可用 jakarta web 适配包；本项目**自实现 OncePerRequestFilter 直接用 sentinel-core 的 SphU**，绕开适配包差异，只用 classpath 已有的 sentinel-core。
- Nacos 规则源：`com.alibaba.csp:sentinel-datasource-nacos`（规则动态加载接线，dataId 见下）。
- 控制台：本地 jar 兜底 `D:\Sentinel\sentinel-dashboard-1.8.8.jar`（本环境未强依赖，规则演示走 Nacos + 类路径种子）。

## 2. 两层防护

### ① gateway 入口 QPS 限流
`SentinelGatewayFilter`（OncePerRequestFilter，`@ConditionalOnProperty sentinel.enabled` 默认 true）：
- resource = 请求路径（`/api/**` 才纳入；静态/健康/内部端点放行）。
- 被限 → 普通请求回标准化 JSON `{"code":4299,...}`；**SSE `/api/chat/stream` 链路向前端下发 `event:error` 事件，禁止静默断开**。

### ② Feign RPC 熔断/降级
- `feign.sentinel.enabled=true`，gateway 三个 Feign client（AgentFeignClient→agent、RagFeignClient/RagDocFeignClient→rag）纳入 Sentinel 统计。
- 下游不可用时 gateway 既有容错：pending 空返回、chat 优雅降级报文，不抛 5xx。

## 3. 规则持久化（Nacos）
- dataId：`rag-gateway-flow-rules.json`（限流）、`rag-gateway-degrade-rules.json`（熔断），group=`SENTINEL_GROUP`。
- `spring.cloud.sentinel.datasource.*.nacos` 接线，服务重启自动从 Nacos 加载。
- **类路径种子** `gateway-service/src/main/resources/sentinel-rules.json` 仅作本地兜底（离线/演示时限流即时生效），Nacos 为动态覆盖源。
- 注意：本机 Nacos 3.x admin OpenAPI 受 ragmq 账号权限限制（403），规则发布经 Nacos 控制台；运行时 datasource 以 ragmq 只读订阅。

## 4. 五类实测证据

| 类别 | 命令/现象 | 结果 |
|---|---|---|
| 入口限流 | 连发 6 次 POST /api/auth/login（QPS=2） | req1 成功发 token；req2~6 返回 `{"code":4299,"message":"请求过于频繁..."}` |
| SSE 限流 | 连发 2 次 /api/chat/stream（QPS=1） | 超限收到 `event:error` + `data:{"error":"SSE 连接已被限流...","code":"FLOW_BLOCKED"}`，非静默断 |
| RPC 熔断/降级 | 停 agent 后调 gateway→agent | pending 返回空（容错），chat 返回优雅降级报文，不 5xx |
| Nacos 持久化 | datasource 接线 + 类路径种子 | 启动日志 `[Sentinel] 种子限流规则加载 2 条 [/api/auth/login, /api/chat/stream]`，重启后规则仍生效 |
| 开关反向 | `--sentinel.enabled=false` 重启 gateway | 过滤器不装配、业务与 P5-A 一致，e2e **10/10** |

## 5. 构建/测试
- `mvn clean package` BUILD SUCCESS；**155 测试全绿**（common19/rag64/agent43/gateway29，零回归）。

## 6. 局限
- SCA starter 自带 SentinelWebInterceptor 仍会注册（urlPatterns=/**），与自实现过滤器并存；后续可 `spring.cloud.sentinel.filter.enabled=false` 关闭以消除双重统计。
- 未实现 Feign fallbackFactory（降级走 gateway 既有容错路径）；degrade 规则未配慢调用/异常比例阈值，待接 dashboard 后补。
- Nacos admin 写权限受限，动态改规则经控制台验证未脚本化。
