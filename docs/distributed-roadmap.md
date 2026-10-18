# 分布式迭代路线图（Distributed Roadmap）— feature/distributed-agent

> 分支：`feature/distributed-agent` ｜ 基线：`main@35e4a5a`
> 定位：feature 分支分布式演进的阶段规划。**仅本分支执行；main 永久单机基线，禁止合并回 main。**
> 触发方式：由用户口令逐阶段触发（如「分布式P1 模块拆分」）。

---

## 阶段总览

| 阶段 | 主题 | 目标 | 依赖 | 状态 |
|---|---|---|---|---|
| P1 | **模块拆分** | 拆为 gateway-service / agent-service / rag-service 三模块 | main 单机闭环（已完成） | ⏳ 待触发 |
| P2 | **配置中心接入** | Nacos 接入（配置中心 + 注册发现），配置外置 + 本地兜底 | P1 | ⏳ 待触发 |
| P3 | **分布式锁** | 多实例并发防护（outbox 补偿 / 回收站 purge / 审批） | P2 | ⏳ 待触发 |
| P4 | **分布式事务** | Seata AT 接入（或发件箱演进），跨服务一致性 | P2 | ⏳ 待触发 |
| P5 | **限流熔断** | Sentinel 接入（gateway 限流 + RPC 熔断） | P2/P3 | ⏳ 待触发 |
| P5-A | **SSE 流式远程化** ✅ | gateway 托管 SSE 长连接，agent 内部流式产出，WebClient 透传 | P4 | ✅ 完成（v0.7） |
| P5-B | **Sentinel 流控** ✅ | gateway 入口限流 + Feign 熔断降级，规则 Nacos 持久化，开关可关 | P5A | ✅ 完成（v0.8） |
| P6 | **链路追踪** | Micrometer Tracing 跨服务 traceId 透传 + 采样 | P2 | ⏳ 待触发 |

## P1 模块拆分（首个落地阶段）

### 目标
把单体 `rag-agent`（backend 单模块）拆为三模块 Maven 工程：`gateway-service` / `agent-service` / `rag-service`，保持编译通过、单机可跑。

### 范围
- Maven 多模块重组（父 pom 聚合；公共代码抽 `rag-common`：错误码、DTO、配置基类）
- 服务职责迁移（见 distributed-design-contract.md §2.1）：controller 按服务归位、Spring 配置拆分
- 服务间通信先用 HTTP（为 ADR-01 RPC 选型留扩展点）
- 部署：三服务容器化 + 服务发现（P2 接入 Nacos 前先用静态地址）

### 门禁
- `mvn clean package` 三服务全部 BUILD SUCCESS；单测全绿（不低于 main 144 基线，公共逻辑零回归）
- 单机模式（静态地址直连）端到端可跑通：上传→提问命中→天气→审批
- **禁止**把任何改动合并回 main

### 交付物
- docs/distributed-p1.md（实施+验证记录）、模块工程结构、启动脚本

## P2 配置中心接入（Nacos）

### 目标
Nacos 配置中心 + 注册中心：`rag.*` 全量配置外置 dataId，服务注册发现，本地 bootstrap 兜底。

### 范围
- Nacos 容器部署（优先 Docker；D:\Nacos\nacos 兜底，端口 18848/18849 实测避让）
- spring-cloud-alibaba 依赖（官方最新稳定版）+ bootstrap 配置
- 三服务注册与发现；密钥类配置加密/环境变量注入，禁止明文

### 门禁
- Nacos 宕机时服务可用本地兜底配置启动（降级验证）
- 配置变更重启生效（本期不热更新，与单体 P5 一致）

## P3 分布式锁

### 范围
- outbox 补偿重扫、回收站过期清理、审批并发等跨实例互斥
- Redisson（生产推荐）或 SETNX+expire（演示）；锁 key/TTL/持有者校验规范

### 门禁
- 双实例同时触发补偿/清理，实测只有一个执行者
- 锁超时/释放异常路径有兜底

## P4 分布式事务（Seata / 发件箱演进）

### 范围
- Seata AT 模式接入（Docker 优先；D:\Seata 兜底），仅跨服务强一致场景
- 现有 recycle_outbox 发件箱作为无 Seata 降级方案保留，双轨对比验证

### 门禁
- 跨服务事务：失败回滚后数据一致性（补偿/回查）实测
- Seata 不可用时不阻塞单机退化路径

## P5 限流熔断（Sentinel）

### 范围
- gateway 入口 QPS 限流、慢调用熔断；agent-service RPC 熔断降级
- 规则文件版本化入库，生产从 Nacos 动态下发

### 门禁
- 超阈值限流/熔断实测返回降级响应，上游不拖垮

## P6 链路追踪

### 范围
- TraceFilter 升级 Micrometer Tracing（W3C traceparent），跨服务透传；采样策略

### 门禁
- 一次端到端请求在三服务日志中 traceId 一致，可串联全链路

---

## 全局纪律（每阶段强制）

1. 所有分布式开发仅在本分支执行；**严禁任何 commit 合并/cherry-pick 回 main**。
2. main 基线保持 35e4a5a 快照 + 后续 bug 修复，持续保证单机一键部署、e2e 开箱可用。
3. 每阶段完成必须：构建全绿 + 单测全绿 + 端到端验证 + docs 阶段报告 + SESSION_STATE 存档。
4. 引入任何新中间件先更新 distributed-design-contract.md 与容器启动计划，端口实测避让。
5. 演示代码/生产推荐注释纪律与单体一致（design-contract.md 规范）。

## 文档版本

| 版本 | 日期 | 变更 |
|---|---|---|
| v0.1 | 2026-10-16 | 分支初始化：阶段规划、门禁、纪律 |
