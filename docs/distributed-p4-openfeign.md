# 分布式 P4-1：OpenFeign 跨服务调用（阶段一 · 全链路补完）

分支：feature/distributed-agent。日期：2026-10-17。
阶段一目标达成：三进程独立（gateway 18080 / agent 18081 / rag 18082）+ 全链路 Feign 远程化 + e2e 跨进程 10/10。

## 1. 引入与版本
- `spring-cloud-starter-openfeign` + `spring-cloud-starter-loadbalancer`（版本随 Spring Cloud 2025.0.3 BOM）。
- `@EnableFeignClients`：GatewayApplication 扫 `com.rag.gateway.feign` + `com.rag.agent.feign`；AgentApplication 扫 `com.rag.agent.feign`。
- **Feign 重试默认关闭**（`NEVER_RETRY`，高危写操作防重复副作用；显式记录，未改回）。
- 内部鉴权：`/internal/**` 一律校验请求头 `X-Internal-Token`（默认 `rag-internal-2026`，配置键 `rag.internal.token`）；出站由 Feign `RequestInterceptor` 自动注入。生产待办：mTLS / 服务身份签名。

## 2. 条件装配路由（业务逻辑零变更）
三组端口接口，按属性 `@ConditionalOnProperty` 在 local（进程内 Bean）与 openfeign（远程）间切换：

| 端口接口 | local 实现 | openfeign 实现 | 调用方 |
|---|---|---|---|
| `RetrievePort`（agent） | LocalRetrievePort | RemoteRetrievePort | RagSubAgent |
| `AgentChatPort`（gateway） | LocalAgentChatPort | RemoteAgentChatPort | ChatService |
| `ApprovalOpsPort`（gateway） | LocalApprovalOpsPort | RemoteApprovalOpsPort | ApprovalController |
| `DocOpsPort`（gateway） | LocalDocOpsPort | RemoteDocOpsPort | DocController / RecycleController |

开关（默认 local，openfeign 为 P4 验证模式）：
- `agent.call-mode=local|openfeign` —— gateway→agent 的 chat / approval。
- `rag.call-mode=local|openfeign` —— agent→rag 的 retrieve，以及 gateway→rag 的文档 upload/list/soft-delete/recycle/restore/purge。

## 3. REST 契约全表（/internal 前缀，X-Internal-Token 校验）

### rag-service（服务名 rag-rag，端口 18082）—— InternalRagController
| 方法 | 路径 | 请求 | 响应 | 语义 |
|---|---|---|---|---|
| POST | /internal/retrieve | `{query, visibleDocIds:[long]}` | `{hitCount, chunks:[{docId,chunkIndex,title,content,snippet}]}` | 混合检索（vector+BM25+RRF），content 为完整切片正文 |
| POST | /internal/doc/upload | `{owner, filename, base64, size, mime}` | `{docId, chunkCount, status}` | base64 JSON 转发（规避 multipart-over-feign），落 MinIO+Milvus+BM25 |
| GET | /internal/doc/list | query `owner` | `{total, docs:[...]}` | 该用户未删除文档列表 |
| POST | /internal/doc/{id}/soft-delete | — | `{docId, status}` | 软删（入回收站） |
| GET | /internal/doc/recycle | query `owner` | `{docs:[...]}` | 回收站列表 |
| POST | /internal/doc/{id}/restore | — | `{docId, status}` | 回收站恢复 |
| POST | /internal/doc/{id}/purge | — | `{docId}` | 彻底删除（Milvus+MinIO+权限+元数据） |

### agent-service（服务名 rag-agent，端口 18081）—— InternalAgentController
| 方法 | 路径 | 请求 | 响应 | 语义 |
|---|---|---|---|---|
| POST | /internal/agent/chat | `{sessionId,user,message,visibleDocIds}` | `{reply, subAgent, traceId, usage}` | 会话聊天（MainAgent 编排，内部再 Feign 调 rag retrieve） |
| GET | /internal/approval/pending | — | `{approvals:[...]}` | 待审批列表 |
| GET | /internal/approval/{id} | — | `{approval}` | 审批详情 |
| POST | /internal/approval/{id}/approve | `{by}` | `{status, execState, finalAnswer}` | 批准（幂等 approval_id，执行软删） |
| POST | /internal/approval/{id}/reject | `{by}` | `{status}` | 驳回 |

## 4. 调用链（openfeign 模式，e2e 实测）
```
用户 → gateway:18080
  ├─ chat:  ChatService → RemoteAgentChatPort ──Feign──▶ agent:18081 /internal/agent/chat
  │            agent: MainAgent → RagSubAgent → RemoteRetrievePort ──Feign──▶ rag:18082 /internal/retrieve
  ├─ doc:   DocController → RemoteDocOpsPort ──Feign──▶ rag:18082 /internal/doc/*
  └─ approval: ApprovalController → RemoteApprovalOpsPort ──Feign──▶ agent:18081 /internal/approval/*
```
三跳日志取证（2026-10-17 18:02:25，sessionId=70）：
- gateway→agent：agent 日志 `[InternalAgent] /internal/agent/chat traceId=f55694e1... sessionId=70 user=alice`
- agent→rag：agent 日志 `[RemoteRetrievePort] rag-rag /internal/retrieve query=... 命中5片(远程)`（.536）
- rag 被命中：rag 日志 `[InternalRag] /internal/retrieve ... 命中5片`（.534，同一次跨进程调用）
- gateway→rag 文档：rag 日志 `[InternalRag] /internal/doc/upload owner=alice`、`/internal/doc/list owner=alice 共46条`

## 5. 三模式启动与回滚
JDK：`D:\java_jdk\jdk17.0.19_10\bin\java.exe`。
- **全远程（P4 验证模式，openfeign）**：
  1. rag：`-jar backend\rag-service\target\rag-service-1.0.0-exec.jar --server.port=18082`
  2. agent：`-jar backend\agent-service\target\agent-service-1.0.0-exec.jar --server.port=18081 --rag.call-mode=openfeign`
  3. gateway：`-jar backend\gateway-service\target\gateway-service-1.0.0.jar --server.port=18080 --agent.call-mode=openfeign --rag.call-mode=openfeign`
- **全本地回滚**：只起 gateway（不带任何 call-mode，默认 local），不依赖独立 rag/agent 进程，行为等价阶段一首 commit。
- **混合（灰度）**：gateway 只带 `--rag.call-mode=openfeign`（文档走 rag 远程，chat/approval 仍本地）；或反之。
- 回滚要点：停独立进程即可，gateway local 模式零 RPC。

## 6. 部署与证据
- 三进程 PID：gateway 18080=16236、agent 18081=7488、rag 18082=30896；Nacos 18848=7004。
- Nacos 注册：启动日志服务名 `rag-rag`(30896) / `rag-agent`(7488) / `rag-gateway`(16236)，Nacos 客户端日志 `init new ips(1) service: DEFAULT_GROUP@@rag-rag -> [192.168.59.1:18082 healthy=true]`。
- gateway `/api/health`：status=UP，mysql/redis/milvus/minio/ollama 全 UP。
- e2e-demo.ps1 打 gateway 18080：**10/10 PASS**。
- 测试：**153 全绿**（common 19 / rag 64 / agent 43 / gateway 27，0 Fail / 0 Error）。新增跨服务契约测试：agent RemoteRetrievePortContractTest、gateway RemoteDocOpsPortContractTest。

## 7. 已修复的坑（本轮）
- Feign 经 Nacos 发现缺 loadbalancer → agent/gateway pom 补 `spring-cloud-starter-loadbalancer`。
- 聚合扫描把 agent/rag 启动类当配置类重复触发 @EnableJpaRepositories → application.yml 加 `spring.main.allow-bean-definition-overriding: true`。
- 两个 Feign 拦截器用 @Configuration+@Bean 在 bean 覆盖下工厂方法解析冲突 → 改为直接 `implements feign.RequestInterceptor` 的 @Component。
- InternalRagController 误用 spring-test 的 MockMultipartFile（test-scope 运行期不存在）→ 改内联 record `InMemoryMultipartFile`。

## 8. 已知局限 / P5 待办
- SSE 流式聊天尚未远程化（当前 chat 为同步返回）；agent 18081 无独立对外业务端口（仅 /internal）。
- 内部 token 为静态共享密钥；生产换 mTLS / 服务身份签名。
- 阶段二 Seata 未启动（见 distributed-p4-seata.md）。
- 小模型 qwen3-4b 在 RAG 摘要上偶发保守（曾一次答"资料未提及"），重跑即恢复——属模型波动，非链路缺陷。
