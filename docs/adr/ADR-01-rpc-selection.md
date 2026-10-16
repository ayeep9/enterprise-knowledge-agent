# ADR-01：服务间 RPC 选型

- 状态：已决策（P2，feature/distributed-agent）
- 日期：2026-10-16
- 决策者：Agent 团队

## 背景

P1 已把单体拆为 common-core / rag-service / agent-service / gateway-service 四模块，P2 接入 Nacos 注册发现。P3 起 agent/rag 要从「gateway 聚合单进程」拆为独立进程，需要选定服务间调用方式。本 ADR 在 P2 阶段先行定稿，P3 落地。

## 候选

1. **Spring Cloud OpenFeign**：声明式 HTTP 客户端，与 Nacos/Spring Cloud 生态原生集成，负载均衡（LoadBalancer）、熔断（Resilience4j）开箱。
2. **自研 HTTP（WebClient/RestClient）**：复用现有 WebClient 栈，轻量可控，无额外注解魔法。
3. **gRPC**：基于 HTTP/2 + Protobuf，高性能强契约，但需 IDL、代码生成、调试链长。

## 评估维度

| 维度 | OpenFeign | 自研 WebClient | gRPC |
|---|---|---|---|
| 生态成熟度 | 高（Spring Cloud 标配） | 中 | 中 |
| 与 Nacos 集成 | 原生（@FeignClient + LB） | 需手写 LoadBalancer 取实例 | 需手写 |
| 开发效率 | 高（接口即客户端） | 中 | 低（IDL+生成） |
| 流式（SSE，Agent 回复） | 需 Spring Cloud Stream/WebFlux 变通 | WebClient 原生支持 SSE | 支持但需双向流改造 |
| 调试成本 | 低（普通 HTTP） | 低 | 高 |
| 与「可回滚单机演示」契合 | 高 | 高 | 低 |
| 团队技能（Java/Vue） | 熟悉 Spring | 熟悉 | 陌生 |

## 决策

**选 Spring Cloud OpenFeign（REST 风格）。**

理由：
- 与已接入的 Nacos 注册发现原生集成，P3 注册后直接 `@FeignClient(name="rag-agent")` 跨进程调用，开发效率最高；
- 走 HTTP/JSON，与现有 SSE 流式聊天（Agent 回复）天然兼容（WebFlux/SSE 不依赖 gRPC 双向流）；
- 故障时可一键切回「gateway 聚合本地 Bean 调用」（开关/Profile），满足单机演示可回滚约束；
- 团队熟悉 Spring 栈，调试成本低。

## 后果

- 正向：P3 拆进程时几乎零改造即可跨服务调用；负载均衡交给 Spring Cloud LoadBalancer。
- 折中：性能不如 gRPC，但知识库 Agent 类请求以 LLM 推理为瓶颈（秒级），网络开销可忽略。
- 不引入：Seata（分布式事务）、Sentinel（熔断限流，P3 按需再评）。

## 备选/回退

若 P3 实测 OpenFeign 在 SSE 长连接上有问题，退回自研 WebClient + Nacos 取实例（维度 2）；gRPC 不纳入近期路线。
