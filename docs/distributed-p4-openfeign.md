# 分布式 P4-1：OpenFeign 跨服务调用（阶段一）

分支：feature/distributed-agent（基线 b72ff9e，P3）。日期：2026-10-17。

## 1. 引入与版本
- `spring-cloud-starter-openfeign`（版本随 Spring Cloud 2025.0.3 BOM，SCA BOM 2025.0.0.0 已锁）。
- `@EnableFeignClients(basePackages="com.rag.gateway.feign")` 置于 GatewayApplication。
- **重试默认关闭**（防高危副作用重复）；超时分级与内部 token/mTLS 列生产待办（Demo 内网不鉴权）。

## 2. REST 契约清单（/internal 前缀，服务内部）
| 方法 | 路径 | 提供方 | 语义 |
|---|---|---|---|
| POST | /internal/retrieve | rag-service | 混合检索（query + visibleDocIds → chunks） |
预留（P5 增量）：/internal/doc/{id}/soft-delete、/internal/agent/chat、/internal/approval/*。

## 3. 改动文件
- gateway pom：+openfeign starter；GatewayApplication：+@EnableFeignClients。
- rag-service：InternalRagController（/internal/retrieve，调 HybridRetriever）；pom +spring-boot-maven-plugin（独立可执行 jar）；RagApplication +EntityScan/@EnableJpaRepositories。
- gateway：feign/RagFeignClient（@FeignClient(name="rag-rag", path="/internal")）。

## 4. 部署与冒烟证据
- Nacos standalone UP（18848 metrics）；rag 独立 18082 health UP；gateway 聚合 18080 UP。
- 远程端点实测：`POST http://localhost:18082/internal/retrieve {"query":"请假流程"}` → **HTTP 200** `{"chunks":[],"hitCount":0}`。
- e2e-demo.ps1 打 gateway 18080：**10/10 PASS**。
- 149 测试全绿（聚合上下文未破坏）。

## 5. call-mode 与回滚
- `rag.call-mode=local`（默认）：gateway 聚合本地注入 rag/agent Bean，无 RPC，零降级依赖。
- `openfeign`：经 Nacos 发现 rag-rag 远程调用（本期仅 retrieve 边界打通，其余本地）。
- 回滚：去掉 --server.port=18082 独立 rag，gateway 仍聚合本地运行。

## 6. 已知局限 / P5 待办
- 完整工具链远程化（文档上传/删除/审批经 Feign）、SSE 流式、agent 18081 独立对外契约列 P5。
- Nacos 3.x service/list API 路径已变（501），注册实证改用 metrics + rag 日志 `[rag-rag]` 服务名。
- 阶段二 Seata 未启动（见分布式-p4-seata.md 待办）。
