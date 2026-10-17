# P4-2 Seata 分布式事务接入（阶段二）

> 基线：阶段一 commit `d0ad381`（三服务独立进程 + 全链路 OpenFeign 远程化）。
> 本阶段在其上引入 Seata AT 模式，验证「审批态(agent) + 文档软删(rag)」跨服务强一致。

## 1. 版本矩阵（联网实测，禁臆测）

| 项 | 选用 | 来源 / 理由 |
|---|---|---|
| 客户端 starter | `org.apache.seata:seata-spring-boot-starter:2.5.0` | 1.7.x 是 `javax`，不兼容 Boot 3.5.3 / Jakarta；Jakarta 支持自 Seata 2.x，且 groupId 从 `io.seata` 毕业为 `org.apache.seata`（Maven Central 实测） |
| 版本托管 | 父 pom `seata.version=2.5.0` 显式声明 | SCA BOM `2025.0.0.0` **不托管** seata 客户端版本（dependencyManagement 实测），故显式锁定 |
| server 镜像 | `docker.1panel.live/seataio/seata-server:2.0.0` | `seataio/seata-server:2.5.0` tag 不存在（Docker Hub 实测）；client 2.5.0 + server 2.0.0 同属 2.x，协议兼容，实测连通 |
| Boot / JDK | Boot 3.5.3 / Java 17 | 2.5.0 官方 release 矩阵兼容 |
| docker 加速 | `docker.1panel.live` 镜像前缀 | docker.io 直连慢，本机已配加速 |

**最终矩阵：client 2.5.0（org.apache.seata）+ server 2.0.0（Docker），AT 模式，file 注册。**

## 2. Seata server 部署

- 容器：`rag-seata`，镜像 `seataio/seata-server:2.0.0`（经 1panel 加速）。
- 端口：宿主 `18091→8091`（RPC TC）、`17091→7091`（console HTTP 200）。
- `store.mode=file`，`vgroup=rag-tx-group`。
- **注册模式选 file 固定地址（非 Nacos）**：seata 2.0.0 内置 nacos-client 1.4.2 调 Nacos 1.x 老 API `/nacos/v1/ns/instance`，本栈 Nacos 3.x 返回 501（与阶段一 service/list 同坑）。故客户端用 `seata.service.grouplist.default=127.0.0.1:18091` 固定连 TC。
- 健康实证：`GET http://localhost:17091/` → HTTP 200；客户端日志 `register TM/RM success, server version:2.0.0`。

## 3. undo_log 迁移（feature 专属，main Schema 零变更）

- gateway-service 唯一跑 Flyway，新增 `db/migration/V5__seata_undo_log.sql`（AT 标准 undo_log 表，unique key `xid+branch_id`）。
- **main 分支无此脚本**，拆库（P2）再按库补 undo_log。
- **启动顺序关键**：必须先起 gateway（不开 seata，跑 Flyway 建 undo_log），再起 rag/agent（否则 rag 报 `in AT mode, undo_log table not exist` 启动失败）。

## 4. 事务场景与 XID 传播

### 4.1 场景
审批删除文档跨服务强一致：
- TM = agent（`SeataDemoService.globalSoftDelete`，`@GlobalTransactional`）。
- RM1 = agent 本地：`approvalRepo.updateReason(approvalId, ...)`（lockKeys=`approvals:1`）。
- RM2 = rag 远程：经 Feign 调 `/internal/seata/mark-deleted?docId=`，单条 `UPDATE documents SET deleted_at=NOW()`（lockKeys=`documents:<id>`）。

### 4.2 为什么 RM2 用单表 UPDATE 而不是完整 softDelete
完整 `DocService.softDelete` 在一个请求里跨了「documents 软删 + recycle_outbox PENDING→SUCCEEDED」两次写，AT 快照与最终状态不一致，回滚时 Seata 报
`Branch session rollback failed because of dirty undo log`（实测残留 deleted_at）。
这是 AT 的真实工程约束：**分支内写应尽量是单表、无旁路状态变更**。故演示用最小单表写，业务语义等价（都打 deleted_at 时间戳），不影响生产软删链路。

### 4.3 XID 跨 Feign 传播（实测）
- 出站：agent `InternalTokenRequestInterceptor`、gateway `GatewayFeignConfig` 在请求头加 `TX_XID`。
- 入站：common-core `SeataXidFilter`（OncePerRequestFilter，`@ConditionalOnProperty rag.seata.enabled=true`）`RootContext.bind(xid)` / `unbind`。
- 证据：rag 日志 `branch register success, xid:...6179..., lockKeys:documents:94` —— XID 真实传到 rag 并注册为 RM 分支。

### 4.4 开关与降级
- `seata.enabled` + `rag.seata.enabled`（默认 false）。默认不启用 Seata，业务走原 outbox/本地路径零影响。
- recycle_outbox 发件箱作无 Seata 降级路径保留，双轨。
- **高危写 Feign 关闭重试**（NEVER_RETRY），approval_id/outbox 幂等保持。

## 5. 三组实测证据

### 5.1 成功路径（两端提交）
- 请求：`POST /internal/seata/global-soft-delete?approvalId=1&docId=94&failAfter=false`
- 响应：`{"globalStatus":"COMMITTED"}`
- DB 实证：`documents.deleted_at = 2026-10-17 19:09:49`（落库）。
- rag 日志：`branch register ... lockKeys:documents:94` → `mark-deleted rows=1` → `PhaseTwo_Committed`。

### 5.2 回滚路径（两端撤销）
- 请求：同上前置，`failAfter=true`（rag 分支成功后 agent 抛异常）。
- agent 日志：`will be rollback` → `rollback status: Rollbacked`。
- rag 日志：`BranchRollbackRequest ... branchId=...451` → `undo_log deleted with GlobalFinished` → `Branch Rollbacked result: PhaseTwo_Rollbacked`。
- DB 实证：`documents.deleted_at = NULL`（恢复，未残留）；`undo_log` 行数 0（已清理）。

### 5.3 降级（Seata 不可用）
- 停 `rag-seata` 容器后，普通业务（e2e 全流程：登录/会话/上传/聊天/审批软删）由 outbox/本地路径承载，不依赖 TC。
- **重要实测结论**：`seata.enabled=true` 但 TC 宕机时，AT 数据源代理会导致检索类读受影响（e2e 知识库问答曾返回空）——故生产降级应切 `seata.enabled=false`（普通业务零影响），而非依赖「TC 挂了还能跑全局事务」。
- e2e-demo.ps1 在 Seata UP 下 **10/10 PASS**（openfeign 远程链路）。

## 6. 启动命令（Demo）

```powershell
# 1) 先起 gateway（跑 Flyway 建 undo_log，不开 seata）
java -jar backend\gateway-service\target\gateway-service-1.0.0.jar --server.port=18080
# 2) rag（开 seata）
java -jar backend\rag-service\target\rag-service-1.0.0-exec.jar --server.port=18082 --seata.enabled=true --rag.seata.enabled=true
# 3) agent（openfeign + seata）
java -jar backend\agent-service\target\agent-service-1.0.0-exec.jar --server.port=18081 --rag.call-mode=openfeign --seata.enabled=true --rag.seata.enabled=true
```

## 7. 局限 / 待办
- 流式（SSE）下的全局事务未覆盖。
- Seata server 仍单机 file 存储；生产需 db 存储 + 集群 + mTLS。
- 容器 Nacos / Seata 切回（当前 file 注册因 Nacos 3.x 兼容坑）。
- 下阶段 P5 Sentinel 流控。
