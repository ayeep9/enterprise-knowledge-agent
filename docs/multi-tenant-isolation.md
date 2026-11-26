# P30 多租户隔离 · 全链路脱敏 · 配额与全局审计：落地说明

> 交付分支：`feature/springai-alibaba-agent-main`（基线 `41c7f08`）。
> 设计决策与取舍见 `docs/adr/ADR-22-multi-tenant-isolation.md`。
> 本文覆盖：数据模型与迁移、代码落地清单、隔离语义、脱敏清单、配额、审计、指标、配置、运维、回滚、门禁证据。

## 1. 目标与范围

| 能力 | 交付形态 |
|---|---|
| 租户顶层隔离 | 25 张业务表 `tenant_id` + Hibernate `@TenantId` 自动过滤 + `TenantGuard` 显式 403 |
| 全链路脱敏 | 日志 appender、SSE chunk、JSONL/CSV 导出、审计导出/工单，统一 `SensitiveMasker` |
| 租户配额 | 文档/分片/会话（总量）+ 导出/模型调用（日频次），超限拦截 + P25 工单 |
| 全局审计大盘 | 工具调用/模型路由/难例挖掘/重索引四类事件聚合，按角色与时间范围检索导出 |
| 灰度与回滚 | 全局开关、租户白名单、租户表标记；关闭后回退空间维度权限 |

## 2. 请求链路

```text
浏览器 ──X-Auth-Token──▶ gateway UserContextFilter
                            │ resolveSession() → tenantId
                            ▼
                     TenantContext(tenantId, enabled, desensitize) + MDC(tenant_id)
                            │
        ┌───────────────────┼────────────────────┐
        ▼                   ▼                    ▼
   JPA(@TenantId 自动过滤)  TenantGuard(入口 403)   SensitiveMasker(出口脱敏)
        │
        ├─ Feign 出站：X-Internal-Token + X-Tenant-Id ──▶ agent-service / rag-service
        │                                                  TenantHeaderFilter 还原上下文
        └─ WebClient(SSE) 出站：同上（线程池前捕获 tenantId）
```

内部头只对 `/internal/**` 生效，外部请求伪造 `X-Tenant-Id` 不会改变上下文。

## 3. 数据模型与迁移

### 3.1 Flyway V17

`backend/gateway-service/src/main/resources/db/migration/V17__multi_tenant_isolation.sql`：

1. 25 张业务表 `ADD COLUMN tenant_id VARCHAR(64) NOT NULL DEFAULT 'tenant-default'`；
2. 每表 `idx_<table>_tenant (tenant_id)`；
3. `users ADD COLUMN tenant_role VARCHAR(32) NOT NULL DEFAULT 'MEMBER'`；
4. 新建 `rag_tenant`（`tenant_id` 唯一键、5 项配额、`grayscale_enabled`）；
5. 预置 `tenant-default`（1000/100000/10000/200/100000）与 `tenant-b`（500/50000/5000/100/50000）；
6. `alice` → `PLATFORM_ADMIN`，`bob` → `MEMBER`。

涉及表：

```text
agent_session, agent_session_message, agent_tool_audit, approvals, bad_cases,
chat_messages, doc_permission, documents, kb_doc_snapshot, kb_import_task,
kb_space, kb_space_member, kb_space_quota, rag_agent_snapshot, rag_alarm_ticket,
rag_annotation_score, rag_annotation_ticket, rag_evaluation_task,
rag_model_route_event, rag_reindex_task, rag_retrieval_sample, recycle_outbox,
sessions, tool_records, users
```

### 3.2 实体改造

除 `RagTenantEntity` 外，全部实体统一：

```java
@TenantId
@Column(name = "tenant_id", nullable = false, length = 64)
private String tenantId;
```

`UserEntity` 额外：`@Column(name = "tenant_role", length = 32) private String tenantRole = "MEMBER";`。

### 3.3 迁移说明（存量数据）

- 存量行由 `DEFAULT 'tenant-default'` 一次性回填，无需停机脚本；
- 存量 token 的 `TokenSession` 无 `tenantId`，反序列化后为 `null` → 运行时按 `tenant-default` 处理，用户重新登录即获得新 token；
- `rag_tenant` 中 `doc_limit/chunk_limit/...` 为 `NULL` 或 `<=0` 时回退 `rag.tenant.quota.*`；
- 旧库若已手工加过 `tenant_id`，需先执行 `ALTER TABLE ... MODIFY` 对齐默认值，否则 V17 会因重复列失败（Flyway 记录在 `schema_history`）；
- 回滚不删列、不删表，重新开启隔离可复用。

## 4. 代码落地清单

| 层 | 文件 | 职责 |
|---|---|---|
| common-core | `tenant/TenantContext.java` | ThreadLocal 上下文（tenantId/enabled/desensitizeEnabled） |
| common-core | `tenant/TenantIdentifierResolver.java` | Hibernate 租户解析，关闭时回退默认租户 |
| common-core | `tenant/TenantHibernateConfiguration.java` | 注册 `MULTI_TENANT_IDENTIFIER_RESOLVER` |
| common-core | `tenant/TenantProperties.java` | `rag.tenant.*` 绑定 |
| common-core | `tenant/TenantGuard.java` | 入口越权校验 + `rag.tenant.cross_tenant_block` |
| common-core | `tenant/TenantQuotaHook.java` | rag-kb 与 gateway 之间的分片配额桥 |
| common-core | `tenant/TenantHeaders.java` / `tenant/TenantHeaderFilter.java` | 内部头传播与还原 |
| common-core | `tenant/SensitiveMasker.java` | 脱敏规则唯一事实源 |
| common-core | `tenant/MaskingMessageConverter.java` | Logback `%maskedMsg` |
| common-core | `entity/RagTenantEntity.java` / `repository/RagTenantRepository.java` | 租户主表 |
| common-core | `ErrorCode.java` | 1009/1010/1011 |
| common-core | `GlobalExceptionHandler.java` | 1009/1011 → HTTP 403 |
| gateway | `tenant/TenantInterceptor.java` + `TenantWebConfig.java` | MVC 请求埋 MDC |
| gateway | `tenant/Sensitive.java` + `SensitiveDesensitizeAspect.java` | 注解式返回体脱敏 |
| gateway | `tenant/TenantMetrics.java` | 配额/跨租户/隔离指标 |
| gateway | `tenant/TenantQuotaService.java` | 5 类配额校验与日计数 |
| gateway | `tenant/TenantAdminService.java` | 租户 CRUD、大盘、审计聚合 |
| gateway | `tenant/TenantController.java` | `/api/tenant/**` |
| gateway | `tenant/GlobalAuditController.java` | `/api/audit/global`、`/api/audit/export` |
| gateway | `tenant/MaskingSseSink.java` | SSE 分片脱敏 |
| gateway | `tenant/TenantConfigRefresher.java` | 自定义规则热刷新 |
| gateway | `auth/TokenSession.java` / `auth/AuthService.java` | token 携带 tenantId、跨租户登录查询 |
| gateway | `context/UserContextFilter.java` | 解析租户 + MDC + 清理 |
| gateway | `feign/GatewayFeignConfig.java` / `chat/RemoteChatStreamClient.java` | 出站带 `X-Tenant-Id` |
| agent-service | `feign/InternalTokenRequestInterceptor.java` | agent→rag 带 `X-Tenant-Id` |
| agent-service | `metrics/AgentMetricsService.java` | P27 指标追加 `tenant` |
| agent-service | `modelpool/ModelRouteMetrics.java` | P28 指标追加 `tenant` |
| rag-kb | `mining/DatasetExporter.java` | 导出带 tenant + 脱敏 |
| rag-kb | `mining/MiningMetrics.java` | P29 指标追加 `tenant` |
| rag-kb | `pipeline/ImportTaskProcessor.java` | EMBEDDING 前分片配额 |
| rag-kb | `space/rbac/KbRbacService.java` | 知识库入口 TenantGuard |
| rag-kb | `diagnose/AlarmTicketService.java` | 工单视图脱敏 |

## 5. 隔离语义

| 场景 | 结果 |
|---|---|
| JPA 查询漏写 `tenant_id` | 自动追加当前租户条件，查不到他人数据 |
| 直接传他人 `kbId` | `1009 无权访问其他租户的数据`，HTTP 403，计数 +1 |
| 直接传他人 `sessionId` / `docId` | 同上 |
| 传他人 `tenantId`（管理接口） | `1009`，HTTP 403 |
| 平台管理员查全租户审计 | 允许（走显式 SQL） |
| 租户管理员指定其他租户 | `1009 只能查看本租户审计` |
| 普通成员访问管理接口 | `1009 需要平台超级管理员` |
| `rag.tenant.enabled=false` | 上下文统一 `tenant-default`，`TenantGuard` 放行（软回滚） |
| 租户不在 `grayscale-tenants` | 该租户不启用 P30 管控，保持原有空间权限 |

## 6. 全链路脱敏清单

| 出口 | 接入点 | 覆盖字段 | 代码 |
|---|---|---|---|
| 应用日志 | Logback `%maskedMsg`（`MaskingMessageConverter`） | 全部日志正文；行首带 `[tenant=...]` | `backend/gateway-service/src/main/resources/logback-spring.xml`、`backend/agent-service/src/main/resources/logback-spring.xml` |
| SSE 流 | `MaskingSseSink` 包装 `SseEmitterSink` | `message` 与 `data` 内所有字符串（递归 Map/List） | `backend/gateway-service/src/main/java/com/rag/gateway/tenant/MaskingSseSink.java` |
| 难例导出 JSONL | `DatasetExporter.jsonLine` | query、messages、chunk content、`tenantId` 字段 | `backend/rag-kb/src/main/java/com/rag/kb/mining/DatasetExporter.java` |
| 难例导出 CSV | `DatasetExporter.csvRow` | 17 列，query/正负样本文本 | 同上 |
| 全局审计导出 | `GlobalAuditController.export` | 逐字段 `maskObject`，附 `X-Content-Sha256` | `backend/gateway-service/src/main/java/com/rag/gateway/tenant/GlobalAuditController.java` |
| 审计大盘接口 | `@Sensitive` + `SensitiveDesensitizeAspect` | 返回体 Map/List 递归 | `.../tenant/SensitiveDesensitizeAspect.java` |
| 告警工单视图 | `AlarmTicketService.view` | operator、handleNote、metricJson、sampleSnapshot | `backend/rag-kb/src/main/java/com/rag/kb/diagnose/AlarmTicketService.java` |

内置规则（`SensitiveMasker`）：

| 类型 | 样例输入 | 输出 |
|---|---|---|
| 手机号 | `13812345678` | `138****5678` |
| 身份证 | `110101199003071234` | `110101********1234` |
| 邮箱 | `alice@example.com` | `a***@example.com` |
| 银行卡 | `6222021234567890123` | `6222********0123` |
| 自定义 | `EMP-1234`（规则 `EMP-\d{4}`） | `***` |

开关：

- 全局：`rag.tenant.desensitize.enabled`；
- 按租户：`rag.tenant.desensitize.disabled-tenants: [tenant-b]`；
- 热刷新：`TenantConfigRefresher` 监听 `EnvironmentChangeEvent`，`reloadCustom` 整体替换自定义规则（非法正则跳过）。

## 7. 配额管控

| 配额 | 默认 | 计量 | 触发点 | 超限返回 |
|---|---|---|---|---|
| 文档总量 | 1000 | `COUNT(documents)` 未删除 | `DocController.upload` | 1010 |
| 分片总量 | 100000 | `SUM(chunk_count)` + 新增分片 | `ImportTaskProcessor` EMBEDDING 前 | 1010（任务 FAILED） |
| 会话总量 | 10000 | `COUNT(sessions)` | `SessionController.create` | 1010 |
| 每日导出 | 200 | Redis `INCR tenant:quota:export:{tenant}:{date}` | 挖掘导出、审计导出 | 挖掘 429；审计 1010 |
| 每日模型调用 | 100000 | Redis `INCR tenant:quota:model:{tenant}:{date}` | `ChatService.begin` | 1010 |

告警：达到 `alert-ratio`（0.8）或超限时生成/合并 P25 工单（`rootCauseType=TENANT_QUOTA_EXCEEDED`），Redis `tenant:quota:warn:{tenant}:{type}:{date}` 去重；
平台管理员可用 `POST /api/tenant/quota` 调整阈值，无需重启。

## 8. 全局审计与大盘

| 接口 | 权限 | 说明 |
|---|---|---|
| `GET /api/tenant/list` | 平台超管 | 租户 + 5 项配额使用率 |
| `POST /api/tenant/save` | 平台超管 | 新增/更新租户（`@Sensitive`） |
| `POST /api/tenant/quota` | 平台超管 | 仅改配额 |
| `GET /api/tenant/overview?tenantId=` | 平台超管 / 租户管理员 | 文档/分片/会话/模型调用/难例/重索引 + 配额 |
| `GET /api/audit/global?tenantId=&from=&to=&limit=` | 同上 | 四类事件聚合，默认 200 条 |
| `GET /api/audit/export?tenantId=&from=&to=` | 同上 | CSV，最多 1000 行，`X-Content-Sha256` |

事件类型与来源：

| event_type | 来源表 | actor 列 |
|---|---|---|
| `TOOL_CALL` | `agent_tool_audit` | `user_id` |
| `MODEL_ROUTE` | `rag_model_route_event` | `engine_mode` |
| `MINING` | `rag_retrieval_sample` | `feedback_operator` |
| `REINDEX` | `rag_reindex_task` | `operator` |

## 9. 指标

| 指标 | 类型 | 标签 |
|---|---|---|
| `rag.tenant.quota.usage` | Gauge | `tenant_id`、`quota_type` |
| `rag.tenant.cross_tenant_block` | Counter | `source`、`target` |
| `rag.tenant.isolation.enabled` | Gauge | `tenant_id` |
| `rag.agent.run*`（P27） | Counter/Timer | 追加 `tenant` |
| `rag.model.route*` / `rag.model.call*`（P28） | Counter/Timer | 追加 `tenant` |
| `rag.mining.*`（P29） | Counter/Timer | 追加 `tenant` |

## 10. 配置项（Nacos `rag-gateway.yaml`）

```yaml
rag:
  tenant:
    enabled: true
    default-tenant: tenant-default
    grayscale-tenants: []          # 非空时仅名单内租户启用 P30 管控
    desensitize:
      enabled: true
      disabled-tenants: []         # 按租户关闭脱敏
      custom-patterns: []          # 自定义脱敏正则
    quota:
      doc-limit: 1000
      chunk-limit: 100000
      session-limit: 10000
      export-daily-limit: 200
      model-daily-limit: 100000
      alert-ratio: 0.8
```

## 11. 运维命令（PowerShell）

```powershell
# 发布/更新租户配置（Nacos 热生效，无需重启）
$body = @{
  dataId  = 'rag-gateway.yaml'
  group   = 'DEFAULT_GROUP'
  content = (Get-Content .\nacos-rag-gateway.yaml -Raw)
  type    = 'yaml'
}
Invoke-WebRequest -UseBasicParsing -Method POST 'http://127.0.0.1:18848/nacos/v1/cs/configs' -Body $body | Select-Object -ExpandProperty Content

# 平台管理员登录（字段是 userId，不是 username）
$login = Invoke-RestMethod -Method POST 'http://127.0.0.1:18180/api/auth/login' -ContentType 'application/json' `
  -Body '{"userId":"alice","password":"rag123456"}'
$h = @{ 'X-Auth-Token' = $login.data.token }

# 租户列表 / 大盘 / 审计
Invoke-RestMethod 'http://127.0.0.1:18180/api/tenant/list' -Headers $h
Invoke-RestMethod 'http://127.0.0.1:18180/api/tenant/overview' -Headers $h
Invoke-RestMethod 'http://127.0.0.1:18180/api/audit/global?limit=20' -Headers $h
```

## 12. 回滚与迁移

```powershell
# 1) 软回滚：关闭租户隔离（保留数据）
#    Nacos rag.tenant.enabled=false → 解析器回退 tenant-default，TenantGuard 放行
# 2) 局部关闭脱敏
#    Nacos rag.tenant.desensitize.enabled=false
# 3) 代码回滚
git revert <P30 commit>
# 4) 数据：tenant_id 列与 rag_tenant 表保留，重新开启即可继续使用
```

## 13. 门禁证据（本机实测，2026-11-26）

对应提交：`3004341`（P30 主体；基线 `41c7f08`）。

运行环境：gateway 单进程 local 模式 `http://127.0.0.1:18180`（pid 2708），Nacos 容器 `18848`，MySQL `13306`，Redis `16379`；账号 alice（PLATFORM_ADMIN/tenant-default）、carol（TENANT_ADMIN/tenant-b）。

| 门禁 | 实测结论 | 关键证据 |
|---|---|---|
| ① 租户数据隔离 | 通过 | alice `/api/sessions` 200/263 条；carol 200/`[]`（@TenantId 自动过滤，未写 SQL 也不跨租户）；carol 查 tenant-default 会话/文档/KB 全部 `code=1009`（`session=266`、`doc=206`、`kb=kb-alice`），配套 `rag_tenant_cross_tenant_block_total{source="tenant-b",target="tenant-default"}=3`；carol `/api/tenant/list`、跨租户 `/api/audit/global` 均 403 |
| ② 全链路脱敏 | 通过 | 日志：`query=…手机 138****5678，邮箱 z***@example.com，身份证 110101********1234，卡号 6222********0123`，行首 `[tenant=tenant-default]`；SSE 开：`sse_has_masked_phone=True plain=False`，delta 分片 `138****5678`、done.reply 全掩码；导出 JSONL/CSV：`masked_phone=True plain=False`、`masked_mail=True`；审计 CSV 掩码 + `X-Content-Sha256`；DB 仍为明文（`db_plain_rows=2`）；`disabled-tenants:[tenant-default]` 热发布后 SSE/导出转明文，恢复后立即回掩码，进程不重启 |
| ③ 配额拦截 | 通过 | Nacos 热改 `session-limit=1` 后 carol 建会话 `code=1010 session used=3 limit=1`；导出 `HTTP 429 code=1010 export used=6 limit=1`；模型调用 `code=1010 model used=6 limit=1`；P25 工单 `rag_alarm_ticket` #34（tenant-b，repeat 1）/ #35（tenant-default，repeat 2）；指标 `rag_tenant_quota_usage{quota_type=session,tenant_id=tenant-b}=3`；热改 `session-limit=5` 后同一进程立即建会话成功 |
| ④ 全局审计 | 通过 | alice `/api/audit/global?limit=200` 200，聚合到 `tenant-b,tenant-default` 两类事件；carol 仅见 tenant-b，跨租户 403；时间过滤 `from/to` 生效；CSV 导出 3 行、同范围同 SHA-256（`67010677…5ab5480`），tenant-b 明细 `139****2222` 无明文 |
| ⑤ P22/P28/P29 兼容 | 通过 | `/api/kb/spaces` 3 个空间；P29 `/api/kb/mining/report?kbId=kb-alice` code=0（14 个字段齐全），carol 跨租户 `code=1009`；指标自动带租户：`rag_agent_run_total{tenant=…}`、`rag_model_call_total{tenant=…,model_id=sb-main/sa-backup}`、`rag_mining_mined_total{tenant=…,kbId=kb-alice}` |
| ⑥ 热刷新与灰度 | 通过 | Nacos 改 `rag.tenant.enabled=false` → 刷新日志 `enabled=false`，新会话落入 `tenant-default`（#272，软回滚等价旧单租户）；改回 true → 新会话 `tenant-b`（#273）；`disabled-tenants` 单租户脱敏开关、`quota.*` 均热生效，gateway 进程未重启 |
| ⑦ 回归 | 通过 | `mvn -B -o test`：**1138** 用例全绿（common 76 / ai-bridge 85 / agent-toolkit 146 / rag-service 189 / rag-kb 377 / agent-service 125 / gateway 140；基线 1088 + 新增 50）；双引擎 E2E `scripts/e2e-agent-engine.ps1 -SkipDemo` 各 10/10（spring-ai-alibaba / self-built，pid 2708 未重启）；`scripts/e2e-demo.ps1` 10/10 |

### 13.1 门禁过程中修复的缺陷

1. `TenantAdminService.audit` 的 UNION 报 `Illegal mix of collations`（`agent_tool_audit` 是 `utf8mb4_general_ci`）：对 5 个字符串列显式 `COLLATE utf8mb4_0900_ai_ci`；
2. local 流式路径 `ChatController.streamLocal` 绕过 `MaskingSseSink` 且逐 token 会切断手机号：新增 `StreamingMaskSupport`（边界安全缓冲，`MAX_PENDING=64`），SSE/remote 转发/done 全接线，开关在请求线程固化；
3. `@Sensitive` 切面对 `ApiResponse` 未解包，审计列表 detail 仍明文：切面改为只对 `data` 递归掩码并保留 code/message；
4. `TenantConfigRefresher` 只刷新自定义正则，未回绑 `TenantProperties`，导致开关/配额热更新不生效：`Binder.bind("rag.tenant", Bindable.ofInstance(properties))` + 单测断言。

### 13.2 复核命令

```powershell
# 审计（平台视角）
Invoke-RestMethod 'http://127.0.0.1:18180/api/audit/global?limit=200' -Headers @{ 'X-Auth-Token' = $aliceToken }
# 配额指标
(Invoke-WebRequest 'http://127.0.0.1:18180/actuator/prometheus' -UseBasicParsing).Content -split "`n" | Select-String 'rag_tenant_quota_usage|rag_tenant_cross_tenant_block_total'
# 单测
mvn -B -o test
```


## 14. 风险与遗留

1. `@TenantId` 只覆盖 JPA；任何新增 `JdbcTemplate`/原生 SQL 必须显式带 `tenant_id`；
2. 逻辑隔离共用库表，未做物理分库；超大租户需评估独立实例；
3. 自定义脱敏正则为“命中整体替换”，不做分组保留；规则需在发布前自测；
4. 日频次配额依赖 Redis，Redis 不可用时 `consumeExport/consumeModel` 会降级放行（仅记日志），需靠 P25 监控补位；
5. 全局审计为实时 UNION 查询，数据量增长后需物化视图或按时间分区。
