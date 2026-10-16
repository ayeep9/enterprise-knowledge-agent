# 分布式 P2：Nacos 配置中心 + split-package 根包重构 + ADR-01

分支：feature/distributed-agent（基线 P1 = 1fabe53）
日期：2026-10-16

## 1. 版本矩阵（先做，最大风险）

| 组件 | 锁定版本 | 依据 |
|---|---|---|
| Spring Boot | 3.5.3 | 项目基线 |
| Spring Cloud | 2025.0.3 | SCA 2025.0.0.0 ↔ Spring Cloud 2025.0.x ↔ Boot 3.5.x |
| Spring Cloud Alibaba | 2025.0.0.0 | sca.aliyun.com/en/docs/2025.x/overview/version-explain |
| Nacos client | 3.0.3（BOM 携带） | SCA 2025.0.0.0 内置 |
| Nacos Server | v3.0.2（本地兜底运行 v3.x） | 与 client 3.0.x 对齐 |

> 2025.1.x 对应 Boot 4.0，与 3.5.3 不兼容，故未采用。

## 2. split-package 根包迁移清单

P1 同包名物理拆分是过渡态，本期按模块独立根包：

| 模块 | 旧根包 | 新根包 |
|---|---|---|
| common-core | com.rag.agent.common.* | com.rag.common.* |
| rag-service | com.rag.agent.service.{doc,parser,retrieve,embedding,vector,tool} + com.rag.agent.config(RAG) | com.rag.rag.* |
| agent-service | com.rag.agent.service.{agent,eval} + com.rag.agent.config(Async/Rabbit/Approval/Eval) | 保持 com.rag.agent.* |
| gateway-service | com.rag.agent.{controller,context,auth,session,chat} | com.rag.gateway.* |

启动类：
- gateway `com.rag.gateway.GatewayApplication`（scan=common/rag/agent/gateway；@EntityScan/@EnableJpaRepositories=com.rag.common.entity/repository；@ConfigurationPropertiesScan 四个 config 包）
- agent `com.rag.agent.AgentApplication`（scan=common/rag/agent，18081）
- rag `com.rag.rag.RagApplication`（scan=common/rag，18082）

独立复核 Grep：common-core/rag-service 内 com.rag.agent 引用 = 0；gateway 内残留仅为合法跨模块依赖（import agent 的 MainAgent/HumanApprovalService/EvalService + ConfigurationPropertiesScan 指向 com.rag.agent.config）。无 split-package 残留（同一 FQN 不在两个模块出现）。

## 3. Nacos 部署（本地兜底）

docker pull v3.0.2 长时间无进展（网络），切换 D:\Nacos\nacos 本地 standalone：
- `nacos.server.main.port=18848`（SDK/HTTP API），`nacos.console.port=18849`（控制台 UI）；gRPC=19848（main+1000）。
- 启动：`bin\startup.cmd -m standalone`；健康 `GET /nacos/v1/ns/operator/metrics` → `{"status":"UP"}`。
- 容器路径（网络恢复后）：compose 增 rag-nacos，端口 18848→8848 / 18849→9848，卷 rag-nacos-data，网络 rag-agent-net。

dataId 规划（DEFAULT_GROUP，`{service}-{profile}.yaml`）：

| dataId | 内容 |
|---|---|
| rag-gateway.yaml | 非敏感开关（rag.llm.model 等） |
| rag-agent.yaml | agent 域开关 |
| rag-rag.yaml | rag 域开关 |

本期连接串/密钥仍由本地 application.yml + 环境变量注入（禁明文），P3 再全量外置。

## 4. 注册发现与配置导入

- `spring.application.name` = rag-gateway / rag-agent / rag-rag。
- `spring.config.import=optional:nacos:rag-*.yaml`（Nacos 不可达降级本地）。
- `spring.cloud.nacos.discovery.fail-fast=false` + `config.import-check.enabled=false`：Nacos 宕机不阻止启动。
- 启动日志实测：`Success to connect to server [localhost:18848]`、`REGISTER-SERVICE rag-gateway 192.168.59.1:18080 register finished`、`Listening config: dataId=rag-gateway.yaml`。

## 5. 门禁实测

- `mvn clean package` BUILD SUCCESS；144 全绿（common 14 / rag 64 / agent 41 / gateway 25）。
- Nacos 在线：gateway 18080 health UP；e2e 10/10（scripts\e2e-demo.ps1）。
- **Nacos 宕机降级**：停 Nacos → 重启 gateway → health 200 UP（日志仅见 gRPC 19848 connection refused，不阻断启动）；恢复 Nacos 后 gateway 重新注册。
- MQ async 默认：日志零 amqp 连接字样。

## 6. ADR-01

见 docs/adr/ADR-01-rpc-selection.md：选 Spring Cloud OpenFeign（与 Nacos 集成、HTTP/JSON 兼容 SSE、可回滚聚合本地调用）；gRPC 不纳入近期路线。

## 7. 已知局限 / P3 前置

- Nacos 为本地兜底进程（非容器），网络恢复后需按 §3 切容器。
- 配置未热更新（变更重启生效）；dataId 仅承载非敏感开关。
- P3：OpenFeign 跨进程调用、dataId 全量外置、三服务独立部署。
